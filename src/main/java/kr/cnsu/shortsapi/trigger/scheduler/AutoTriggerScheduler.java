package kr.cnsu.shortsapi.trigger.scheduler;

import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import kr.cnsu.shortsapi.admin.dto.SystemPolicyDto;
import kr.cnsu.shortsapi.admin.service.AdminPolicyService;
import kr.cnsu.shortsapi.audit.service.AuditLogService;
import kr.cnsu.shortsapi.common.enums.PipelineStep;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.common.enums.UserStatus;
import kr.cnsu.shortsapi.notification.service.NotificationService;
import kr.cnsu.shortsapi.user.entity.User;
import kr.cnsu.shortsapi.user.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 입시 일정 기반 D-n 자동 영상 요청 생성 스케줄러 (WBS A5).
 * - 매일 KST 오전 9시(설정 가능)에 (admission_schedules.base_date - offset_days == today)인
 *   활성 자동 규칙을 찾아 당일 중복 실행을 방지하며 DRAFT 영상 요청을 자동 생성합니다.
 */
@Service
@RequiredArgsConstructor
public class AutoTriggerScheduler {

    private static final Logger log = LoggerFactory.getLogger(AutoTriggerScheduler.class);
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final List<PipelineStep> ORDERED_STEPS = List.of(
            PipelineStep.SCRIPT, PipelineStep.TTS, PipelineStep.CLIPS,
            PipelineStep.SUBTITLE, PipelineStep.COMPOSE);

    private final JdbcTemplate jdbcTemplate;
    private final UserRepository userRepository;
    private final AdminPolicyService policyService;
    private final AuditLogService auditLogService;
    private final NotificationService notificationService;

    @Scheduled(cron = "${app.scheduler.auto-trigger-cron:0 0 9 * * *}", zone = "Asia/Seoul")
    public void runDaily() {
        try {
            int created = triggerDueRules(LocalDate.now(KST));
            if (created > 0) {
                log.info("AutoTriggerScheduler created {} scheduled draft request(s)", created);
            }
        } catch (Exception e) {
            log.error("AutoTriggerScheduler run failed: {}", e.getMessage(), e);
        }
    }

    @Transactional
    public int triggerDueRules(LocalDate todayKst) {
        List<DueTrigger> due = jdbcTemplate.query(
                "SELECT t.id, t.name, t.offset_days, t.duration_sec, t.tts_voice, "
                        + "s.name AS schedule_name, s.base_date "
                        + "FROM auto_triggers t "
                        + "JOIN admission_schedules s ON s.id = t.schedule_id "
                        + "WHERE t.active = TRUE "
                        + "  AND (s.base_date - t.offset_days) = ? "
                        + "  AND (t.last_triggered_at IS NULL OR (t.last_triggered_at AT TIME ZONE 'Asia/Seoul')::date < ?) "
                        + "ORDER BY t.id ASC FOR UPDATE OF t SKIP LOCKED",
                (rs, rowNum) -> new DueTrigger(
                        rs.getLong("id"),
                        rs.getString("name"),
                        rs.getInt("offset_days"),
                        rs.getShort("duration_sec"),
                        rs.getString("tts_voice"),
                        rs.getString("schedule_name"),
                        rs.getDate("base_date").toLocalDate()),
                Date.valueOf(todayKst),
                Date.valueOf(todayKst));

        if (due.isEmpty()) {
            return 0;
        }

        User owner = resolveSystemOwner();
        if (owner == null) {
            log.warn("AutoTriggerScheduler skipped: no active ADMIN/REQUESTER user found");
            return 0;
        }

        SystemPolicyDto policy = policyService.get();
        int count = 0;
        for (DueTrigger trigger : due) {
            String title = truncate("[자동생성] " + trigger.name() + " (D-" + trigger.offsetDays() + ")", 160);
            String purpose = trigger.scheduleName() + " (" + trigger.baseDate()
                    + ") D-" + trigger.offsetDays() + " 자동 생성 규칙에 의해 생성된 홍보영상 초안";
            LocalDate publishDate = trigger.baseDate().isBefore(todayKst) ? todayKst.plusDays(1) : trigger.baseDate();

            KeyHolder keyHolder = new GeneratedKeyHolder();
            jdbcTemplate.update(con -> {
                PreparedStatement ps = con.prepareStatement(
                        "INSERT INTO content_requests ("
                                + "title, dept, requester_id, requester_name, purpose, duration_sec, "
                                + "resolution, aspect_ratio, bgm_preset, script_mode, script_text, "
                                + "tts_voice, subtitle_style, show_ai_watermark, desired_publish_date, "
                                + "status, current_version, total_cost_usd, thumb_color"
                                + ") VALUES (?, ?, ?, ?, ?, ?, '720p', '16:9', 'campus_bright', 'AI', '', "
                                + "?, 'clean_white', ?, ?, 'DRAFT', 1, 0.0000, '#1B365D')",
                        Statement.RETURN_GENERATED_KEYS);
                ps.setString(1, title);
                ps.setString(2, "입학홍보처");
                ps.setLong(3, owner.getId());
                ps.setString(4, owner.getName());
                ps.setString(5, purpose);
                ps.setShort(6, (short) trigger.durationSec());
                ps.setString(7, trigger.ttsVoice());
                ps.setBoolean(8, policy.enforceAiWatermark() || policy.aiWatermarkEnabled());
                ps.setDate(9, Date.valueOf(publishDate));
                return ps;
            }, keyHolder);

            Long requestId = extractId(keyHolder);
            for (PipelineStep step : ORDERED_STEPS) {
                jdbcTemplate.update(
                        "INSERT INTO job_steps (request_id, step, status, attempts, cost_usd, log) "
                                + "VALUES (?, ?, 'PENDING', 0, 0.0000, '자동 규칙 생성 · 검토 대기') "
                                + "ON CONFLICT (request_id, step) DO NOTHING",
                        requestId, step.name());
            }

            jdbcTemplate.update(
                    "UPDATE auto_triggers SET last_triggered_at = NOW(), updated_at = NOW() WHERE id = ?",
                    trigger.id());

            auditLogService.record(owner.getId(), "자동 스케줄러", "D-n 자동 요청 생성",
                    "#" + requestId + " " + title);
            notificationService.notifyRoles(
                    List.of(UserRole.ADMIN, UserRole.REQUESTER),
                    "입시일정 자동 규칙으로 ‘" + title + "’ 초안이 생성되었습니다.",
                    "/requests/" + requestId + "/edit");
            count++;
        }
        return count;
    }

    private User resolveSystemOwner() {
        List<User> admins = userRepository.findAll().stream()
                .filter(u -> u.getStatus() == UserStatus.ACTIVE && u.getRole() == UserRole.ADMIN)
                .toList();
        if (!admins.isEmpty()) {
            return admins.get(0);
        }
        return userRepository.findAll().stream()
                .filter(u -> u.getStatus() == UserStatus.ACTIVE)
                .findFirst()
                .orElse(null);
    }

    private static Long extractId(KeyHolder kh) {
        Map<String, Object> keys = kh.getKeys();
        if (keys != null && keys.get("id") instanceof Number num) {
            return num.longValue();
        }
        Number key = kh.getKey();
        return key == null ? null : key.longValue();
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    private record DueTrigger(
            Long id,
            String name,
            int offsetDays,
            int durationSec,
            String ttsVoice,
            String scheduleName,
            LocalDate baseDate
    ) {}
}
