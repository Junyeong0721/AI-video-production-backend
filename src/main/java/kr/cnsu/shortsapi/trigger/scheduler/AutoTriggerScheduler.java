package kr.cnsu.shortsapi.trigger.scheduler;

import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Comparator;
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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 입시 일정 기반 D-n 자동 영상 요청 생성 스케줄러 (WBS A5).
 * - QA Round 7 보강:
 *   1. TransactionTemplate으로 감싸 AOP 자기호출 @Transactional 우회(FOR UPDATE SKIP LOCKED 조기 해제) 차단
 *   2. 매시 정각(KST) 멱등 폴링으로 09:00 순간 재시작 시 당일 트리거 누락 방지
 *   3. 소유자 선택 시 ADMIN/REQUESTER만 허용 (REVIEWER 제외, id 오름차순 결정적 선택)
 */
@Service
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
    private final TransactionTemplate txTemplate;

    public AutoTriggerScheduler(
            JdbcTemplate jdbcTemplate,
            UserRepository userRepository,
            AdminPolicyService policyService,
            AuditLogService auditLogService,
            NotificationService notificationService,
            PlatformTransactionManager transactionManager
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.userRepository = userRepository;
        this.policyService = policyService;
        this.auditLogService = auditLogService;
        this.notificationService = notificationService;
        this.txTemplate = new TransactionTemplate(transactionManager);
    }

    @Scheduled(cron = "${app.scheduler.auto-trigger-cron:0 0 * * * *}", zone = "Asia/Seoul")
    public void runHourly() {
        try {
            int created = triggerDueRules(LocalDate.now(KST));
            if (created > 0) {
                log.info("AutoTriggerScheduler created {} scheduled draft request(s)", created);
            }
        } catch (Exception e) {
            log.error("AutoTriggerScheduler run failed: {}", e.getMessage(), e);
        }
    }

    public int triggerDueRules(LocalDate todayKst) {
        // 후보 트리거 ID 조회 후 건별 독립 트랜잭션으로 실행해 1건 실패가 형제 규칙을 롤백하지 않도록 격리 (v2.27)
        List<Long> candidateIds = jdbcTemplate.queryForList(
                "SELECT t.id "
                        + "FROM auto_triggers t "
                        + "JOIN admission_schedules s ON s.id = t.schedule_id "
                        + "WHERE t.active = TRUE "
                        + "  AND (s.base_date - t.offset_days) = ? "
                        + "  AND (t.last_triggered_at IS NULL OR (t.last_triggered_at AT TIME ZONE 'Asia/Seoul')::date < ?) "
                        + "ORDER BY t.id ASC",
                Long.class,
                Date.valueOf(todayKst),
                Date.valueOf(todayKst));

        if (candidateIds.isEmpty()) {
            return 0;
        }

        User owner = resolveSystemOwner();
        if (owner == null) {
            log.warn("AutoTriggerScheduler skipped: no active ADMIN/REQUESTER user found");
            return 0;
        }

        SystemPolicyDto policy = policyService.get();
        Instant triggeredInstant = todayKst.equals(LocalDate.now(KST))
                ? Instant.now()
                : todayKst.atStartOfDay(KST).plusHours(9).toInstant();
        java.sql.Timestamp triggeredAt = java.sql.Timestamp.from(triggeredInstant);
        int count = 0;
        for (Long triggerId : candidateIds) {
            try {
                Boolean created = txTemplate.execute(
                        status -> triggerSingleRule(triggerId, todayKst, owner, policy, triggeredAt));
                if (Boolean.TRUE.equals(created)) {
                    count++;
                }
            } catch (Exception e) {
                log.error("AutoTriggerScheduler failed for trigger #{}: {}", triggerId, e.getMessage(), e);
            }
        }
        return count;
    }

    private boolean triggerSingleRule(
            Long triggerId,
            LocalDate todayKst,
            User owner,
            SystemPolicyDto policy,
            java.sql.Timestamp triggeredAt
    ) {
        List<DueTrigger> locked = jdbcTemplate.query(
                "SELECT t.id, t.name, t.offset_days, t.duration_sec, t.tts_voice, "
                        + "s.name AS schedule_name, s.base_date "
                        + "FROM auto_triggers t "
                        + "JOIN admission_schedules s ON s.id = t.schedule_id "
                        + "WHERE t.id = ? "
                        + "  AND t.active = TRUE "
                        + "  AND (s.base_date - t.offset_days) = ? "
                        + "  AND (t.last_triggered_at IS NULL OR (t.last_triggered_at AT TIME ZONE 'Asia/Seoul')::date < ?) "
                        + "FOR UPDATE OF t SKIP LOCKED",
                (rs, rowNum) -> new DueTrigger(
                        rs.getLong("id"),
                        rs.getString("name"),
                        rs.getInt("offset_days"),
                        rs.getShort("duration_sec"),
                        rs.getString("tts_voice"),
                        rs.getString("schedule_name"),
                        rs.getDate("base_date").toLocalDate()),
                triggerId,
                Date.valueOf(todayKst),
                Date.valueOf(todayKst));

        if (locked.isEmpty()) {
            return false;
        }

        DueTrigger trigger = locked.get(0);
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
                "UPDATE auto_triggers SET last_triggered_at = ?, updated_at = NOW() WHERE id = ?",
                triggeredAt, trigger.id());

        auditLogService.record(owner.getId(), "자동 스케줄러", "D-n 자동 요청 생성",
                "#" + requestId + " " + title);
        if (owner.getRole() == UserRole.ADMIN) {
            notificationService.notifyRoles(
                    List.of(UserRole.ADMIN),
                    "입시일정 자동 규칙으로 ‘" + title + "’ 초안이 생성되었습니다.",
                    "/requests/" + requestId + "/edit");
        } else {
            notificationService.notifyUser(
                    owner.getId(),
                    "입시일정 자동 규칙으로 ‘" + title + "’ 초안이 생성되었습니다.",
                    "/requests/" + requestId + "/edit");
        }
        return true;
    }

    private User resolveSystemOwner() {
        List<Long> ownerIds = jdbcTemplate.query(
                "SELECT id FROM users "
                        + "WHERE role IN ('ADMIN', 'REQUESTER') "
                        + "AND (status = 'ACTIVE' OR (status = 'LOCKED' AND locked_until IS NOT NULL AND locked_until <= NOW())) "
                        + "ORDER BY CASE WHEN role = 'ADMIN' THEN 0 ELSE 1 END, id ASC LIMIT 1",
                (rs, rowNum) -> rs.getLong("id"));
        if (ownerIds.isEmpty()) {
            return null;
        }
        return userRepository.findById(ownerIds.get(0)).orElse(null);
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
