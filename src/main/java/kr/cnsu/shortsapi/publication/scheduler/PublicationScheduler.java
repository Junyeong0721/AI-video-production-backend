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
 * S07 예약 배포 자동 게시 스케줄러 (WBS A5 / S07 완성).
 * - QA Round 7 보강: TransactionTemplate으로 SKIP LOCKED 트랜잭션 유지 및
 *   조건부 UPDATE(AND status = 'SCHEDULED' / 'PUBLISH_SCHEDULED')로 cancel() 경합 시 부활 차단.
 */
@Service
public class PublicationScheduler {

    private static final Logger log = LoggerFactory.getLogger(PublicationScheduler.class);

    private final JdbcTemplate jdbcTemplate;
    private final AuditLogService auditLogService;
    private final NotificationService notificationService;
    private final TransactionTemplate txTemplate;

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

        String normalizedBase = publicationBaseUrl.replaceAll("/+$", "");
        int count = 0;
        for (DuePublication item : candidates) {
            try {
                Boolean published = txTemplate.execute(status -> {
                    // PublicationService와 동일하게 content_requests -> publications 순으로 락 획득 (AB-BA 데드락 차단 — v2.24)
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
                    int updatedReq = jdbcTemplate.update(
                            "UPDATE content_requests SET status = 'PUBLISHED', updated_at = NOW() "
                                    + "WHERE id = ? AND status = 'PUBLISH_SCHEDULED'",
                            item.requestId());
                    if (updatedReq == 0) {
                        return false;
                    }
                    String externalUrl = normalizedBase + "/" + item.requestId();
                    int updatedPub = jdbcTemplate.update(
                            "UPDATE publications SET status = 'PUBLISHED', published_at = ?, external_url = ?, updated_at = NOW() "
                                    + "WHERE id = ? AND status = 'SCHEDULED'",
                            Timestamp.from(now), externalUrl, item.id());
                    if (updatedPub == 0) {
                        status.setRollbackOnly();
                        return false;
                    }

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

    private record DuePublication(Long id, Long requestId, String requestTitle, Long requesterId) {}
}
