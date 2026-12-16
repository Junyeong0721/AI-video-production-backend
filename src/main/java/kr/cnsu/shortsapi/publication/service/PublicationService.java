package kr.cnsu.shortsapi.publication.service;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.regex.Pattern;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import kr.cnsu.shortsapi.admin.dto.RolePermissionsDto;
import kr.cnsu.shortsapi.admin.service.AdminGuard;
import kr.cnsu.shortsapi.admin.service.AdminPolicyService;
import kr.cnsu.shortsapi.ai.service.FfmpegVideoComposerService;
import kr.cnsu.shortsapi.audit.service.AuditLogService;
import kr.cnsu.shortsapi.common.enums.PublicationChannel;
import kr.cnsu.shortsapi.common.enums.PublicationMode;
import kr.cnsu.shortsapi.common.enums.PublicationStatus;
import kr.cnsu.shortsapi.common.enums.RequestStatus;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.common.exception.ApiException;
import kr.cnsu.shortsapi.notification.service.NotificationService;
import kr.cnsu.shortsapi.publication.dto.CreatePublicationRequestDto;
import kr.cnsu.shortsapi.publication.dto.PublicationResponseDto;
import kr.cnsu.shortsapi.storage.service.MediaUrlSigner;
import kr.cnsu.shortsapi.user.entity.User;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * S07 배포 관리 (즉시 배포 · 예약 배포 · 예약 취소).
 * 관리자(ADMIN) 전용이며, 배포 이력과 요청 상태(PUBLISH_PENDING ↔ PUBLISH_SCHEDULED / PUBLISHED)를 원자적으로 동기화합니다.
 */
@Service
@RequiredArgsConstructor
public class PublicationService {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final DateTimeFormatter KST_MINUTE =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(KST);
    private static final DateTimeFormatter LOCAL_MINUTE =
            DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm").withResolverStyle(ResolverStyle.STRICT);
    private static final DateTimeFormatter LOCAL_SECOND =
            DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss").withResolverStyle(ResolverStyle.STRICT);
    private static final Pattern NAIVE_KST_PATTERN =
            Pattern.compile("^\\d{4}-\\d{2}-\\d{2}[ T]\\d{2}:\\d{2}(:\\d{2})?$");
    private static final int MAX_PAGE_SIZE = 200;

    private final JdbcTemplate jdbcTemplate;
    private final AdminGuard adminGuard;
    private final AdminPolicyService policyService;
    private final AuditLogService auditLogService;
    private final NotificationService notificationService;
    private final MediaUrlSigner mediaUrlSigner;

    @Value("${app.publication.base-url:https://ipsi.cnsu.ac.kr/shorts}")
    private String publicationBaseUrl;

    @Transactional(readOnly = true)
    public List<PublicationResponseDto> list(Long actorId, String q, Integer page, Integer size) {
        User actor = adminGuard.requireActiveUser(actorId);
        if (actor.getRole() != UserRole.ADMIN
                && !(actor.getRole() == UserRole.REVIEWER
                        && policyService.hasPermission(actor.getRole(), RolePermissionsDto.FEATURE_REVIEW_VIDEO))) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "배포 현황 열람 권한이 없습니다.");
        }
        int pageSize = size == null || size < 1 ? 100 : Math.min(size, MAX_PAGE_SIZE);
        int pageNo = page == null || page < 0 ? 0 : Math.min(page, 500);

        StringBuilder sql = new StringBuilder(
                "SELECT id, request_id, request_title, dept, channel, mode, scheduled_at, published_at, status, external_url "
                        + "FROM publications");
        List<Object> args = new ArrayList<>();
        if (q != null && !q.isBlank()) {
            if (q.indexOf('\u0000') >= 0) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_CHARACTER",
                        "검색어에 허용되지 않는 제어 문자(NUL)가 포함되어 있습니다.");
            }
            String trimmedQ = q.trim();
            if (trimmedQ.length() > 100) {
                trimmedQ = trimmedQ.substring(0, 100);
            }
            sql.append(" WHERE request_title ILIKE ? ESCAPE '\\' OR dept ILIKE ? ESCAPE '\\'");
            String like = "%" + trimmedQ.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
            args.add(like);
            args.add(like);
        }
        sql.append(" ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?");
        args.add(pageSize);
        args.add((long) pageNo * pageSize);

        return jdbcTemplate.query(sql.toString(), (rs, rowNum) -> toDto(rs), args.toArray());
    }

    @Transactional
    public PublicationResponseDto create(Long actorId, CreatePublicationRequestDto dto) {
        User admin = adminGuard.requireActiveAdmin(actorId);

        List<RequestTarget> targets = jdbcTemplate.query(
                "SELECT id, title, dept, requester_id, status FROM content_requests WHERE id = ? FOR UPDATE",
                (rs, rowNum) -> new RequestTarget(
                        rs.getLong("id"),
                        rs.getString("title"),
                        rs.getString("dept"),
                        rs.getLong("requester_id"),
                        RequestStatus.valueOf(rs.getString("status"))),
                dto.requestId());
        if (targets.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "REQUEST_NOT_FOUND",
                    "배포할 영상 요청을 찾을 수 없습니다.");
        }
        RequestTarget target = targets.get(0);
        if (target.status() != RequestStatus.PUBLISH_PENDING) {
            throw new ApiException(HttpStatus.CONFLICT, "REQUEST_NOT_PUBLISHABLE",
                    "배포 대기(PUBLISH_PENDING) 상태의 승인된 영상만 배포할 수 있습니다.");
        }
        Integer activePubs = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM publications WHERE request_id = ? AND status IN ('SCHEDULED', 'PUBLISHED')",
                Integer.class, target.id());
        if (activePubs != null && activePubs > 0) {
            throw new ApiException(HttpStatus.CONFLICT, "ALREADY_PUBLISHED",
                    "이미 배포 예약 또는 배포 완료된 요청입니다.");
        }

        Instant now = Instant.now();
        Instant scheduledAt = null;
        Instant publishedAt = null;
        PublicationStatus pubStatus;
        RequestStatus nextReqStatus;
        String externalUrl = null;

        if (dto.mode() == PublicationMode.SCHEDULED) {
            scheduledAt = parseFutureKstDateTime(dto.scheduledAt());
            pubStatus = PublicationStatus.SCHEDULED;
            nextReqStatus = RequestStatus.PUBLISH_SCHEDULED;
        } else {
            publishedAt = now;
            pubStatus = PublicationStatus.PUBLISHED;
            nextReqStatus = RequestStatus.PUBLISHED;
            externalUrl = publicationBaseUrl.replaceAll("/+$", "") + "/" + target.id();
        }

        final Timestamp scheduledTs = scheduledAt == null ? null : Timestamp.from(scheduledAt);
        final Timestamp publishedTs = publishedAt == null ? null : Timestamp.from(publishedAt);
        final String finalExternalUrl = externalUrl;

        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO publications ("
                            + "request_id, request_title, dept, channel, mode, scheduled_at, published_at, "
                            + "status, external_url, created_by"
                            + ") VALUES (?, ?, ?, 'HOMEPAGE', ?, ?, ?, ?, ?, ?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, target.id());
            ps.setString(2, target.title());
            ps.setString(3, target.dept());
            ps.setString(4, dto.mode().name());
            ps.setTimestamp(5, scheduledTs);
            ps.setTimestamp(6, publishedTs);
            ps.setString(7, pubStatus.name());
            ps.setString(8, finalExternalUrl);
            ps.setLong(9, admin.getId());
            return ps;
        }, keyHolder);

        Long pubId = extractGeneratedId(keyHolder);
        jdbcTemplate.update(
                "UPDATE content_requests SET status = ?, updated_at = NOW() WHERE id = ?",
                nextReqStatus.name(), target.id());

        if (dto.mode() == PublicationMode.IMMEDIATE) {
            auditLogService.record(admin.getId(), admin.getName(), "홈페이지 즉시 배포",
                    "#" + target.id() + " " + target.title());
            notificationService.notifyUser(
                    target.requesterId(),
                    "‘" + target.title() + "’ 영상이 대학 홈페이지에 배포 완료되었습니다.",
                    "/requests/" + target.id() + "/review");
        } else {
            String formattedSchedule = KST_MINUTE.format(scheduledAt);
            auditLogService.record(admin.getId(), admin.getName(), "홈페이지 예약 배포 등록",
                    "#" + target.id() + " " + target.title() + " (" + formattedSchedule + ")");
            notificationService.notifyUser(
                    target.requesterId(),
                    "‘" + target.title() + "’ 영상의 배포가 " + formattedSchedule + "에 예약되었습니다.",
                    "/requests/" + target.id() + "/review");
        }

        return findById(pubId);
    }

    @Transactional
    public PublicationResponseDto cancel(Long actorId, Long publicationId) {
        User admin = adminGuard.requireActiveAdmin(actorId);
        // create()/PublicationScheduler와 락 순서를 content_requests -> publications로 통일해 AB-BA 데드락 방지 (v2.24)
        List<Long> reqIds = jdbcTemplate.queryForList(
                "SELECT request_id FROM publications WHERE id = ?", Long.class, publicationId);
        if (reqIds.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "PUBLICATION_NOT_FOUND",
                    "배포 이력을 찾을 수 없습니다.");
        }
        jdbcTemplate.queryForList(
                "SELECT id FROM content_requests WHERE id = ? FOR UPDATE", Long.class, reqIds.get(0));
        List<PublicationResponseDto> locked = jdbcTemplate.query(
                "SELECT id, request_id, request_title, dept, channel, mode, scheduled_at, published_at, status, external_url "
                        + "FROM publications WHERE id = ? FOR UPDATE",
                (rs, rowNum) -> toDto(rs),
                publicationId);
        if (locked.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "PUBLICATION_NOT_FOUND",
                    "배포 이력을 찾을 수 없습니다.");
        }
        PublicationResponseDto existing = locked.get(0);
        if (existing.status() != PublicationStatus.SCHEDULED) {
            throw new ApiException(HttpStatus.CONFLICT, "PUBLICATION_NOT_CANCELABLE",
                    "예약(SCHEDULED) 상태의 배포만 취소할 수 있습니다.");
        }

        int updated = jdbcTemplate.update(
                "UPDATE publications SET status = 'CANCELED', updated_at = NOW() WHERE id = ? AND status = 'SCHEDULED'",
                publicationId);
        if (updated == 0) {
            throw new ApiException(HttpStatus.CONFLICT, "PUBLICATION_NOT_CANCELABLE",
                    "이미 게시 완료되었거나 취소된 배포입니다.");
        }
        jdbcTemplate.update(
                "UPDATE content_requests SET status = 'PUBLISH_PENDING', updated_at = NOW() "
                        + "WHERE id = ? AND status = 'PUBLISH_SCHEDULED'",
                existing.requestId());

        auditLogService.record(admin.getId(), admin.getName(), "예약 배포 취소",
                "#" + existing.requestId() + " " + existing.requestTitle());
        return findById(publicationId);
    }

    /** 배포 완료(PUBLISHED) 영상을 즉시 비공개 철회(게시 내리기)하고 배포 대기 상태로 복원 (QA11 P2-5) */
    @Transactional
    public PublicationResponseDto unpublish(Long actorId, Long publicationId) {
        User admin = adminGuard.requireActiveAdmin(actorId);
        // create()/PublicationScheduler와 락 순서를 content_requests -> publications로 통일해 AB-BA 데드락 방지 (v2.24)
        List<Long> reqIds = jdbcTemplate.queryForList(
                "SELECT request_id FROM publications WHERE id = ?", Long.class, publicationId);
        if (reqIds.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "PUBLICATION_NOT_FOUND",
                    "배포 이력을 찾을 수 없습니다.");
        }
        jdbcTemplate.queryForList(
                "SELECT id FROM content_requests WHERE id = ? FOR UPDATE", Long.class, reqIds.get(0));
        List<PublicationResponseDto> locked = jdbcTemplate.query(
                "SELECT id, request_id, request_title, dept, channel, mode, scheduled_at, published_at, status, external_url "
                        + "FROM publications WHERE id = ? FOR UPDATE",
                (rs, rowNum) -> toDto(rs),
                publicationId);
        if (locked.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "PUBLICATION_NOT_FOUND",
                    "배포 이력을 찾을 수 없습니다.");
        }
        PublicationResponseDto existing = locked.get(0);
        if (existing.status() != PublicationStatus.PUBLISHED) {
            throw new ApiException(HttpStatus.CONFLICT, "PUBLICATION_NOT_UNPUBLISHABLE",
                    "배포 완료(PUBLISHED) 상태의 게시물만 내릴 수 있습니다.");
        }

        int updated = jdbcTemplate.update(
                "UPDATE publications SET status = 'CANCELED', updated_at = NOW() WHERE id = ? AND status = 'PUBLISHED'",
                publicationId);
        if (updated == 0) {
            throw new ApiException(HttpStatus.CONFLICT, "PUBLICATION_NOT_UNPUBLISHABLE",
                    "이미 비공개 처리된 게시물입니다.");
        }
        jdbcTemplate.update(
                "UPDATE content_requests SET status = 'PUBLISH_PENDING', updated_at = NOW() "
                        + "WHERE id = ? AND status = 'PUBLISHED'",
                existing.requestId());

        // 긴급 게시 철회 시 트랜잭션 커밋 후 기존 2시간 서명 URL을 즉시 무효화 (롤백 시 오무효화 방지 — v2.22)
        List<String> keysToRevoke = new java.util.ArrayList<>();
        List<String> videoKeys = jdbcTemplate.queryForList(
                "SELECT video_s3_key FROM video_versions WHERE request_id = ? AND video_s3_key IS NOT NULL",
                String.class, existing.requestId());
        for (String vKey : videoKeys) {
            keysToRevoke.add(vKey);
            String thumbKey = FfmpegVideoComposerService.extractThumbnailKey(vKey);
            if (thumbKey != null) {
                keysToRevoke.add(thumbKey);
            }
        }
        if (!keysToRevoke.isEmpty()) {
            if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
                org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                        new org.springframework.transaction.support.TransactionSynchronization() {
                            @Override
                            public void afterCommit() {
                                for (String key : keysToRevoke) {
                                    mediaUrlSigner.revokeMediaKey(key);
                                }
                            }
                        });
            } else {
                for (String key : keysToRevoke) {
                    mediaUrlSigner.revokeMediaKey(key);
                }
            }
        }

        List<Long> reqOwners = jdbcTemplate.queryForList(
                "SELECT requester_id FROM content_requests WHERE id = ?", Long.class, existing.requestId());
        if (!reqOwners.isEmpty() && reqOwners.get(0) != null) {
            notificationService.notifyUser(
                    reqOwners.get(0),
                    "‘" + existing.requestTitle() + "’ 영상의 홈페이지 공개 게시가 중지되어 배포 대기 상태로 전환되었습니다.",
                    "/requests/" + existing.requestId() + "/review");
        }
        auditLogService.record(admin.getId(), admin.getName(), "배포 게시 내리기",
                "#" + existing.requestId() + " " + existing.requestTitle());
        return findById(publicationId);
    }

    private PublicationResponseDto findById(Long publicationId) {
        List<PublicationResponseDto> list = jdbcTemplate.query(
                "SELECT id, request_id, request_title, dept, channel, mode, scheduled_at, published_at, status, external_url "
                        + "FROM publications WHERE id = ?",
                (rs, rowNum) -> toDto(rs),
                publicationId);
        if (list.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "PUBLICATION_NOT_FOUND",
                    "배포 이력을 찾을 수 없습니다.");
        }
        return list.get(0);
    }

    private static Instant parseFutureKstDateTime(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "SCHEDULED_AT_REQUIRED",
                    "예약 배포 일시(YYYY-MM-DD HH:mm)를 입력해 주세요.");
        }
        String trimmed = raw.trim();
        Instant target;
        try {
            if (trimmed.endsWith("Z") || trimmed.endsWith("z") || trimmed.matches(".*[+-]\\d{2}:?\\d{2}$")) {
                String isoNormalized = trimmed;
                if (isoNormalized.endsWith("z")) {
                    isoNormalized = isoNormalized.substring(0, isoNormalized.length() - 1) + "Z";
                } else if (isoNormalized.matches(".*[+-]\\d{4}$")) {
                    int n = isoNormalized.length();
                    isoNormalized = isoNormalized.substring(0, n - 2) + ":" + isoNormalized.substring(n - 2);
                }
                target = OffsetDateTime.parse(isoNormalized).toInstant();
            } else if (NAIVE_KST_PATTERN.matcher(trimmed).matches()) {
                String normalized = trimmed.replace('T', ' ');
                LocalDateTime ldt = normalized.length() == 19
                        ? LocalDateTime.parse(normalized, LOCAL_SECOND)
                        : LocalDateTime.parse(normalized, LOCAL_MINUTE);
                target = ZonedDateTime.of(ldt, KST).toInstant();
            } else {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_SCHEDULED_AT",
                        "예약 배포 일시는 YYYY-MM-DD HH:mm 또는 ISO-8601 형식으로 입력해 주세요.");
            }
        } catch (DateTimeParseException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_SCHEDULED_AT",
                    "예약 배포 일시는 YYYY-MM-DD HH:mm 또는 ISO-8601 형식으로 입력해 주세요.");
        }
        Instant now = Instant.now();
        if (!target.isAfter(now)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "SCHEDULED_AT_IN_PAST",
                    "예약 배포 일시는 현재 시각 이후로 지정해 주세요.");
        }
        Instant maxAllowed = ZonedDateTime.now(KST).plusYears(5).toInstant();
        if (target.isAfter(maxAllowed)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_SCHEDULED_AT",
                    "예약 배포 일시는 현재로부터 5년 이내로 지정해 주세요.");
        }
        return target;
    }

    private static PublicationResponseDto toDto(ResultSet rs) throws SQLException {
        Timestamp scheduledAt = rs.getTimestamp("scheduled_at");
        Timestamp publishedAt = rs.getTimestamp("published_at");
        return new PublicationResponseDto(
                rs.getLong("id"),
                rs.getLong("request_id"),
                rs.getString("request_title"),
                rs.getString("dept"),
                PublicationChannel.valueOf(rs.getString("channel")),
                PublicationMode.valueOf(rs.getString("mode")),
                scheduledAt == null ? null : KST_MINUTE.format(scheduledAt.toInstant()),
                publishedAt == null ? null : KST_MINUTE.format(publishedAt.toInstant()),
                PublicationStatus.valueOf(rs.getString("status")),
                rs.getString("external_url")
        );
    }

    private static Long extractGeneratedId(KeyHolder keyHolder) {
        Map<String, Object> keys = keyHolder.getKeys();
        if (keys != null && keys.get("id") instanceof Number num) {
            return num.longValue();
        }
        Number key = keyHolder.getKey();
        if (key != null) {
            return key.longValue();
        }
        throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "ID_GENERATION_FAILED",
                "배포 ID 생성에 실패했습니다.");
    }

    private record RequestTarget(
            Long id,
            String title,
            String dept,
            Long requesterId,
            RequestStatus status
    ) {}
}
