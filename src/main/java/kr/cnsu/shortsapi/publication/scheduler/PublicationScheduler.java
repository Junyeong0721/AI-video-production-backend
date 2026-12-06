package kr.cnsu.shortsapi.publication.scheduler;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import kr.cnsu.shortsapi.audit.service.AuditLogService;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.notification.service.NotificationService;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * S07 예약 배포 자동 게시 스케줄러 (WBS A5 / S07 완성).
 * - 예약 시각(scheduled_at <= now)에 도달한 SCHEDULED 배포 건을 자동으로 PUBLISHED 상태로 전환하고
 *   홈페이지 공유 URL 발급, 요청 상태(PUBLISHED) 동기화, 알림·감사로그 기록을 수행합니다.
 */
@Service
@RequiredArgsConstructor
public class PublicationScheduler {

    private static final Logger log = LoggerFactory.getLogger(PublicationScheduler.class);

    private final JdbcTemplate jdbcTemplate;
    private final AuditLogService auditLogService;
    private final NotificationService notificationService;

    @Value("${app.publication.base-url:https://ipsi.cnsu.ac.kr/shorts}")
    private String publicationBaseUrl;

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

    @Transactional
    public int publishDueScheduled(Instant now) {
        List<DuePublication> due = jdbcTemplate.query(
                "SELECT p.id, p.request_id, p.request_title, r.requester_id "
                        + "FROM publications p "
                        + "JOIN content_requests r ON r.id = p.request_id "
                        + "WHERE p.status = 'SCHEDULED' AND p.scheduled_at IS NOT NULL AND p.scheduled_at <= ? "
                        + "ORDER BY p.scheduled_at ASC, p.id ASC FOR UPDATE OF p SKIP LOCKED",
                (rs, rowNum) -> new DuePublication(
                        rs.getLong("id"),
                        rs.getLong("request_id"),
                        rs.getString("request_title"),
                        rs.getLong("requester_id")),
                Timestamp.from(now));

        if (due.isEmpty()) {
            return 0;
        }

        String normalizedBase = publicationBaseUrl.replaceAll("/+$", "");
        int count = 0;
        for (DuePublication item : due) {
            String externalUrl = normalizedBase + "/" + item.requestId();
            jdbcTemplate.update(
                    "UPDATE publications SET status = 'PUBLISHED', published_at = ?, external_url = ?, updated_at = NOW() "
                            + "WHERE id = ?",
                    Timestamp.from(now), externalUrl, item.id());
            jdbcTemplate.update(
                    "UPDATE content_requests SET status = 'PUBLISHED', updated_at = NOW() WHERE id = ?",
                    item.requestId());

            auditLogService.record(null, "배포 스케줄러", "예약 배포 자동 게시",
                    "#" + item.requestId() + " " + item.requestTitle() + " → " + externalUrl);
            notificationService.notifyUser(
                    item.requesterId(),
                    "예약하신 ‘" + item.requestTitle() + "’ 영상이 홈페이지에 자동 게시되었습니다.",
                    "/publications");
            notificationService.notifyRoles(
                    List.of(UserRole.ADMIN),
                    "예약 배포 완료: ‘" + item.requestTitle() + "’ 영상이 자동 게시되었습니다.",
                    "/publications");
            count++;
        }
        return count;
    }

    private record DuePublication(Long id, Long requestId, String requestTitle, Long requesterId) {}
}
