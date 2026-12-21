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
 * 입시 일정 기반 D-n 자동 영상 제작 요청(초안) 생성 스케줄러(WBS A5)입니다.
 *
 * <p>연결 구성요소:
 * <ul>
 *   <li>기준 데이터: {@code auto_triggers} + {@code admission_schedules} ({@code base_date - offset_days = 오늘(KST)})</li>
 *   <li>생성 대상 테이블: {@code content_requests}({@code status='DRAFT'}) 및 5단계 {@code job_steps}({@code SCRIPT -> TTS -> CLIPS -> SUBTITLE -> COMPOSE})</li>
 *   <li>연계 서비스: {@link AdminPolicyService}(AI 워터마크 정책), {@link AuditLogService}(자동 생성 감사 로그), {@link NotificationService}(편집 화면 이동 알림)</li>
 * </ul>
 *
 * <p>핵심 설계 및 장애 격리 규칙:
 * <ul>
 *   <li>매시 정각(KST) 멱등 폴링: 하루 1회 고정 실행 대신 매시 정각 실행하고 {@code last_triggered_at}(KST 날짜)을 검사하여,
 *       특정 시각(예: 09:00) 서버 재시작이나 일시 장애가 발생해도 다음 정각에 누락 없이 복구되며 당일 중복 생성도 막습니다.</li>
 *   <li>건별 독립 트랜잭션({@link TransactionTemplate}): {@code @Transactional} 내부 자기호출 우회 문제를 원천 차단하고,
 *       규칙 1건의 실패가 같은 날 다른 규칙의 생성까지 롤백시키지 않도록 격리합니다.</li>
 *   <li>다중 인스턴스 중복 방지: 각 규칙 실행 시 {@code FOR UPDATE OF t SKIP LOCKED}로 행 락을 잡아 여러 워커가 동시에 같은 규칙을 처리하는 경합을 차단합니다.</li>
 *   <li>결정적 소유자 선택: 활성 {@code ADMIN} 최우선, 없으면 활성 {@code REQUESTER} 중 {@code id ASC} 첫 번째 사용자를 소유자로 배정합니다({@code REVIEWER}는 요청 생성 권한이 없으므로 제외).</li>
 * </ul>
 */
@Service
public class AutoTriggerScheduler {

    // ==========================================================================
    // 1. 상수, 의존성 및 생성자
    // ==========================================================================

    private static final Logger log = LoggerFactory.getLogger(AutoTriggerScheduler.class);
    /** 입시 일정 D-n 날짜 비교와 당일 실행 여부 판정에 사용하는 한국 표준시(KST) */
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    /** 자동 생성된 DRAFT 요청에 미리 초기화할 AI 영상 파이프라인 5단계 순서 */
    private static final List<PipelineStep> ORDERED_STEPS = List.of(
            PipelineStep.SCRIPT, PipelineStep.TTS, PipelineStep.CLIPS,
            PipelineStep.SUBTITLE, PipelineStep.COMPOSE);

    private final JdbcTemplate jdbcTemplate;
    private final UserRepository userRepository;
    private final AdminPolicyService policyService;
    private final AuditLogService auditLogService;
    private final NotificationService notificationService;
    /** AOP 프록시 자기호출 문제를 피하고 규칙 1건당 독립 트랜잭션 경계를 명시하기 위한 프로그래매틱 트랜잭션 템플릿 */
    private final TransactionTemplate txTemplate;

    /**
     * 자동 트리거 스케줄러 의존성을 주입하고 건별 트랜잭션 실행용 {@link TransactionTemplate}을 초기화합니다.
     */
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

    // ==========================================================================
    // 2. 스케줄 진입점 및 당일 대상 규칙 배치 실행
    // ==========================================================================

    /**
     * 매시 정각(KST, 기본 cron {@code 0 0 * * * *}) 실행되는 정기 스케줄러 엔트리포인트입니다.
     * 예외를 내부에서 잡아 로그만 남겨 스케줄러 스레드 풀이 중단되지 않도록 보호합니다.
     */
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

    /**
     * 지정된 KST 날짜({@code todayKst})에 실행 도래한 활성 규칙들을 찾아 각각 독립 트랜잭션으로 초안 요청을 생성합니다.
     * 통합 테스트나 수동 백필(특정 날짜 시뮬레이션)에서도 직접 호출할 수 있도록 {@code public}으로 공개합니다.
     *
     * @param todayKst 평가 기준 한국 표준시 날짜
     * @return 이번 실행에서 실제로 새로 생성된 {@code DRAFT} 제작 요청 건수
     */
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
        // 실제 당일 실행이면 현재 시각을, 과거/미래 날짜 시뮬레이션 실행이면 해당 날짜 KST 09:00을 기록해 멱등 날짜 비교 일관성 유지
        Instant triggeredInstant = todayKst.equals(LocalDate.now(KST))
                ? Instant.now()
                : todayKst.atStartOfDay(KST).plusHours(9).toInstant();
        java.sql.Timestamp triggeredAt = java.sql.Timestamp.from(triggeredInstant);
        int count = 0;
        for (Long triggerId : candidateIds) {
            try {
                // TransactionTemplate으로 건별 트랜잭션을 열어 FOR UPDATE 락이 커밋 시점까지 정확히 유지되도록 보장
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

    // ==========================================================================
    // 3. 단건 규칙 잠금 · 초안 요청/파이프라인 생성 · 감사/알림 발행
    // ==========================================================================

    /**
     * 단일 자동 생성 규칙을 비관적 락({@code FOR UPDATE OF t SKIP LOCKED})으로 재검증한 뒤,
     * {@code DRAFT} 제작 요청 1건과 5개 파이프라인 단계를 생성하고 {@code last_triggered_at}·감사 로그·알림을 기록합니다.
     *
     * @return 실제 요청을 생성했으면 {@code true}, 이미 다른 워커가 잠갔거나 조건이 바뀌어 건너뛰었으면 {@code false}
     */
    private boolean triggerSingleRule(
            Long triggerId,
            LocalDate todayKst,
            User owner,
            SystemPolicyDto policy,
            java.sql.Timestamp triggeredAt
    ) {
        // 후보 조회 이후 사이에 비활성화·삭제·타 인스턴스 실행이 일어났을 수 있으므로 행 락과 함께 조건을 재확인
        // SKIP LOCKED를 사용해 다른 워커가 처리 중인 규칙은 대기 없이 즉시 건너뜀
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
        // 기준일이 이미 지난 예외적 경우(예: 음수/보정 케이스)에도 희망 게시일이 과거가 되지 않도록 익일로 보정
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
            // 강제 정책(enforceAiWatermark) 또는 기본 활성 정책(aiWatermarkEnabled) 중 하나라도 켜져 있으면 워터마크 표시
            ps.setBoolean(8, policy.enforceAiWatermark() || policy.aiWatermarkEnabled());
            ps.setDate(9, Date.valueOf(publishDate));
            return ps;
        }, keyHolder);

        Long requestId = extractId(keyHolder);
        // 초안 요청도 S05 상세/진행률 화면에서 5단계 파이프라인이 바로 보이도록 PENDING 행을 선삽입
        for (PipelineStep step : ORDERED_STEPS) {
            jdbcTemplate.update(
                    "INSERT INTO job_steps (request_id, step, status, attempts, cost_usd, log) "
                            + "VALUES (?, ?, 'PENDING', 0, 0.0000, '자동 규칙 생성 · 검토 대기') "
                            + "ON CONFLICT (request_id, step) DO NOTHING",
                    requestId, step.name());
        }

        // 당일 재실행 방지를 위해 동일 트랜잭션 안에서 최종 트리거 시각을 갱신
        jdbcTemplate.update(
                "UPDATE auto_triggers SET last_triggered_at = ?, updated_at = NOW() WHERE id = ?",
                triggeredAt, trigger.id());

        auditLogService.record(owner.getId(), "자동 스케줄러", "D-n 자동 요청 생성",
                "#" + requestId + " " + title);
        // 소유자가 ADMIN이면 모든 관리자가 바로 검토·편집할 수 있게 역할 알림, REQUESTER면 해당 소유자에게 개인 알림 발송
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

    // ==========================================================================
    // 4. 소유자 선택 및 JDBC 유틸리티
    // ==========================================================================

    /**
     * 자동 생성된 초안 요청의 소유자({@code requester_id})를 결정적으로 1명 선택합니다.
     *
     * <p>선택 우선순위: 실질적 활성 상태({@code ACTIVE} 또는 자동 잠금 만료 {@code LOCKED})인 사용자 중
     * {@code ADMIN} 최우선 → {@code REQUESTER} 차선, 동률이면 {@code id ASC}.
     * ({@code REVIEWER}는 영상 제작 요청 작성 권한이 없으므로 의도적으로 제외합니다.)
     */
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

    /** PostgreSQL JDBC 드라이버가 여러 컬럼을 반환할 수 있는 {@link KeyHolder}에서 생성된 {@code id} PK를 안전하게 추출합니다. */
    private static Long extractId(KeyHolder kh) {
        Map<String, Object> keys = kh.getKeys();
        if (keys != null && keys.get("id") instanceof Number num) {
            return num.longValue();
        }
        Number key = kh.getKey();
        return key == null ? null : key.longValue();
    }

    /** 문자열이 DB 컬럼 최대 길이를 초과하지 않도록 절단합니다. */
    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    /** 잠금이 확보된 당일 실행 대상 트리거와 조인된 입시 일정 정보를 담는 내부 투영 레코드 */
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
