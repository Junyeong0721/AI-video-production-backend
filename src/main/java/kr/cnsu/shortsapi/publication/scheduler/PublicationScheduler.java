package kr.cnsu.shortsapi.publication.scheduler;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import kr.cnsu.shortsapi.audit.service.AuditLogService;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.notification.service.NotificationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * S07 예약 배포 자동 게시 백그라운드 스케줄러 (WBS A5 / S07 완성).
 *
 * <p>시스템 내 역할 및 연결 구조:
 * <ul>
 *   <li>{@link kr.cnsu.shortsapi.common.config.SchedulingConfig}에 의해 운영/개발 환경에서 주기적으로 실행되며,
 *       예약 시각({@code scheduled_at})이 도래한 {@code SCHEDULED} 건을 자동으로 {@code PUBLISHED}로 전환합니다.</li>
 *   <li>게시 성공 시 {@link AuditLogService}에 시스템 감사 로그를 남기고,
 *       {@link NotificationService}로 요청자와 모든 관리자({@code ADMIN})에게 자동 게시 알림을 발송합니다.</li>
 * </ul>
 *
 * <p>동시성 · 데드락 · 장애 격리 설계:
 * <ul>
 *   <li>후보 조회 후 건별 독립 트랜잭션({@link TransactionTemplate})으로 실행하여 1건의 오류가 다른 예약 게시를 롤백하지 않게 격리합니다.</li>
 *   <li>{@link kr.cnsu.shortsapi.publication.service.PublicationService}와 동일하게
 *       {@code content_requests → publications} 순서로 행 락({@code FOR UPDATE SKIP LOCKED})을 획득해 AB-BA 데드락을 원천 차단합니다.</li>
 *   <li>조건부 {@code UPDATE (AND status = 'SCHEDULED' / 'PUBLISH_SCHEDULED')}를 이중 적용하여,
 *       관리자가 동시에 {@code cancel()}을 호출한 경합 상황에서 취소된 예약이 부활하는 문제를 막습니다.</li>
 * </ul>
 */
@Service
public class PublicationScheduler {

    // ==========================================================================
    // 1. 의존성 · 설정 · 생성자
    // ==========================================================================

    private static final Logger log = LoggerFactory.getLogger(PublicationScheduler.class);

    private final JdbcTemplate jdbcTemplate;
    private final AuditLogService auditLogService;
    private final NotificationService notificationService;
    /** 예약 건마다 독립 트랜잭션을 열고 {@code FOR UPDATE SKIP LOCKED} 락 범위를 명확히 제어하기 위한 템플릿 */
    private final TransactionTemplate txTemplate;

    /** 자동 게시 완료 시 {@code external_url} 생성에 사용할 공개 쇼츠 기본 URL */
    @Value("${app.publication.base-url:https://ipsi.cnsu.ac.kr/shorts}")
    private String publicationBaseUrl;

    public PublicationScheduler(
            JdbcTemplate jdbcTemplate,
            AuditLogService auditLogService,
            NotificationService notificationService,
            PlatformTransactionManager transactionManager
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.auditLogService = auditLogService;
        this.notificationService = notificationService;
        this.txTemplate = new TransactionTemplate(transactionManager);
    }

    // ==========================================================================
    // 2. 주기적 폴링 트리거 및 예약 도래 건 일괄 자동 게시 처리
    // ==========================================================================

    /**
     * 설정된 주기(기본 60초)마다 예약 시각이 도래한 배포 건을 조회해 자동 게시합니다.
     * 예외가 발생해도 스케줄러 스레드가 중단되지 않도록 최상위에서 로깅 후 흡수합니다.
     */
    @Scheduled(fixedDelayString = "${app.scheduler.publication-poll-ms:60000}")
    public void pollScheduledPublications() {
        try {
            int published = publishDueScheduled(Instant.now());
            if (published > 0) {
                log.info("PublicationScheduler auto-published {} scheduled item(s)", published);
            }
        } catch (Exception e) {
            log.error("PublicationScheduler poll failed: {}", e.getMessage(), e);
        }
    }

    /**
     * 기준 시각({@code now}) 이하로 예약된 모든 유효 배포 건을 건별 트랜잭션으로 공개 처리하고 성공 건수를 반환합니다.
     * 통합 테스트에서는 임의의 기준 시각을 주입해 스케줄러 로직을 결정적으로 검증할 수 있습니다.
     */
    public int publishDueScheduled(Instant now) {
        // 후보 목록 조회 후 건별 독립 트랜잭션으로 처리해 1건 실패가 형제 예약 게시를 롤백하지 않도록 격리 (v2.27)
        List<DuePublication> candidates = jdbcTemplate.query(
                "SELECT p.id, p.request_id, p.request_title, r.requester_id "
                        + "FROM publications p "
                        + "JOIN content_requests r ON r.id = p.request_id "
                        + "WHERE p.status = 'SCHEDULED' AND r.status = 'PUBLISH_SCHEDULED' "
                        + "AND p.scheduled_at IS NOT NULL AND p.scheduled_at <= ? "
                        + "ORDER BY p.request_id ASC, p.id ASC",
                (rs, rowNum) -> new DuePublication(
                        rs.getLong("id"),
                        rs.getLong("request_id"),
                        rs.getString("request_title"),
                        rs.getLong("requester_id")),
                Timestamp.from(now));

        if (candidates.isEmpty()) {
            return 0;
        }

        String normalizedBase = (publicationBaseUrl == null || publicationBaseUrl.isBlank())
                ? "https://ipsi.cnsu.ac.kr/shorts"
                : publicationBaseUrl.trim().replaceAll("/+$", "");
        int count = 0;
        for (DuePublication item : candidates) {
            try {
                Boolean published = txTemplate.execute(status -> {
                    // PublicationService와 동일하게 content_requests -> publications 순으로 락 획득 (AB-BA 데드락 차단 — v2.24)
                    // SKIP LOCKED를 사용해 다중 인스턴스나 cancel() 트랜잭션과 겹치는 건은 대기 없이 건너뜀
                    List<Long> lockedReq = jdbcTemplate.queryForList(
                            "SELECT id FROM content_requests WHERE id = ? AND status = 'PUBLISH_SCHEDULED' "
                                    + "FOR UPDATE SKIP LOCKED",
                            Long.class, item.requestId());
                    if (lockedReq.isEmpty()) {
                        return false;
                    }
                    List<Long> lockedPub = jdbcTemplate.queryForList(
                            "SELECT id FROM publications WHERE id = ? AND status = 'SCHEDULED' "
                                    + "AND scheduled_at IS NOT NULL AND scheduled_at <= ? "
                                    + "FOR UPDATE SKIP LOCKED",
                            Long.class, item.id(), Timestamp.from(now));
                    if (lockedPub.isEmpty()) {
                        return false;
                    }
                    // 요청 상태를 먼저 PUBLISHED로 조건부 전환
                    int updatedReq = jdbcTemplate.update(
                            "UPDATE content_requests SET status = 'PUBLISHED', updated_at = NOW() "
                                    + "WHERE id = ? AND status = 'PUBLISH_SCHEDULED'",
                            item.requestId());
                    if (updatedReq == 0) {
                        return false;
                    }
                    String externalUrl = normalizedBase + "/" + item.requestId();
                    // 배포 이력 상태도 조건부 전환 — 실패 시 요청 상태만 PUBLISHED로 남지 않도록 트랜잭션 롤백 마킹
                    int updatedPub = jdbcTemplate.update(
                            "UPDATE publications SET status = 'PUBLISHED', published_at = ?, external_url = ?, updated_at = NOW() "
                                    + "WHERE id = ? AND status = 'SCHEDULED'",
                            Timestamp.from(now), externalUrl, item.id());
                    if (updatedPub == 0) {
                        status.setRollbackOnly();
                        return false;
                    }

                    // 감사 로그 기록 및 요청자·관리자 알림 발송
                    auditLogService.record(null, "배포 스케줄러", "예약 배포 자동 게시",
                            "#" + item.requestId() + " " + item.requestTitle() + " → " + externalUrl);
                    notificationService.notifyUser(
                            item.requesterId(),
                            "예약하신 ‘" + item.requestTitle() + "’ 영상이 홈페이지에 자동 게시되었습니다.",
                            "/requests/" + item.requestId() + "/review");
                    notificationService.notifyRoles(
                            List.of(UserRole.ADMIN),
                            "예약 배포 완료: ‘" + item.requestTitle() + "’ 영상이 자동 게시되었습니다.",
                            "/publications");
                    return true;
                });
                if (Boolean.TRUE.equals(published)) {
                    count++;
                }
            } catch (Exception e) {
                log.error("PublicationScheduler failed for publication #{} (request #{}): {}",
                        item.id(), item.requestId(), e.getMessage(), e);
            }
        }
        return count;
    }

    /** 자동 게시 후보 조회 결과를 전달하는 내부 레코드 */
    private record DuePublication(Long id, Long requestId, String requestTitle, Long requesterId) {}
}
