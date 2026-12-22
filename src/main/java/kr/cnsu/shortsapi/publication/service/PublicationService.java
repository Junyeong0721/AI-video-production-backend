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
 * S07 배포 관리 핵심 비즈니스 서비스 (목록 조회 · 즉시 배포 · 예약 배포 · 예약 취소 · 긴급 게시 내리기).
 *
 * <p>시스템 내 역할 및 연결 구조:
 * <ul>
 *   <li>{@link kr.cnsu.shortsapi.publication.controller.PublicationController}에서 호출되며,
 *       DB {@code publications} 테이블과 {@code content_requests} 테이블의 상태를 하나의 트랜잭션으로 원자적 동기화합니다.</li>
 *   <li>예약 배포로 등록된 건은 미래 시각 도래 시 {@link kr.cnsu.shortsapi.publication.scheduler.PublicationScheduler}가
 *       자동으로 {@code PUBLISHED} 상태로 전환합니다.</li>
 *   <li>모든 배포 변경 작업은 {@link AuditLogService}에 감사 로그를 남기고 {@link NotificationService}로 요청자에게 알림을 보냅니다.</li>
 * </ul>
 *
 * <p>핵심 상태 전이 및 동시성 규칙:
 * <ul>
 *   <li>상태 동기화: {@code PUBLISH_PENDING ↔ PUBLISH_SCHEDULED / PUBLISHED} (중복 활성 배포 금지).</li>
 *   <li>데드락 방지: {@link #create}, {@link #cancel}, {@link #unpublish} 및 {@code PublicationScheduler}가
 *       모두 {@code content_requests → publications} 순으로 {@code FOR UPDATE} 행 락을 획득해 AB-BA 데드락을 차단합니다.</li>
 *   <li>긴급 비공개 철회({@link #unpublish}) 시에는 트랜잭션 커밋 완료 직후({@code afterCommit}) 해당 영상 및 썸네일의
 *       서명 URL 키를 {@link MediaUrlSigner#revokeMediaKey}로 즉시 무효화합니다.</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class PublicationService {

    // ==========================================================================
    // 1. 상수 · 포맷터 · 의존성
    // ==========================================================================

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    /** 응답 DTO용 KST 분 단위 포맷터 ({@code yyyy-MM-dd HH:mm}) */
    private static final DateTimeFormatter KST_MINUTE =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(KST);
    /** 타임존 없는 예약 일시(분 단위) 엄격 파서 — 2월 30일 같은 존재하지 않는 날짜를 거부하기 위해 {@code STRICT} + {@code uuuu} 사용 */
    private static final DateTimeFormatter LOCAL_MINUTE =
            DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm").withResolverStyle(ResolverStyle.STRICT);
    /** 타임존 없는 예약 일시(초 단위) 엄격 파서 */
    private static final DateTimeFormatter LOCAL_SECOND =
            DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss").withResolverStyle(ResolverStyle.STRICT);
    /** 타임존 표기가 없는 로컬 KST 입력 형식({@code YYYY-MM-DD HH:mm[:ss]} 또는 {@code YYYY-MM-DDTHH:mm[:ss]}) 검증 정규식 */
    private static final Pattern NAIVE_KST_PATTERN =
            Pattern.compile("^\\d{4}-\\d{2}-\\d{2}[ T]\\d{2}:\\d{2}(:\\d{2})?$");
    /** 과도한 페이지 크기 요청으로 인한 대량 스캔 방지 상한 */
    private static final int MAX_PAGE_SIZE = 200;

    private final JdbcTemplate jdbcTemplate;
    private final AdminGuard adminGuard;
    private final AdminPolicyService policyService;
    private final AuditLogService auditLogService;
    private final NotificationService notificationService;
    private final MediaUrlSigner mediaUrlSigner;

    @Value("${app.publication.base-url:https://ipsi.cnsu.ac.kr/shorts}")
    private String publicationBaseUrl;

    // ==========================================================================
    // 2. 배포 현황 조회 (ADMIN + 검수 권한 REVIEWER)
    // ==========================================================================

    /**
     * 배포 이력 목록을 최신순으로 조회합니다.
     *
     * <p>권한 규칙: 관리자({@code ADMIN}) 또는 동적 정책에서 영상 검수 권한({@code reviewVideo})이 부여된
     * 활성 검수자({@code REVIEWER})만 열람할 수 있습니다.
     * 검색어({@code q})의 LIKE 와일드카드({@code %}, {@code _}, {@code \})를 이스케이프하고 NUL 바이트를 사전 차단합니다.
     */
    @Transactional(readOnly = true)
    public List<PublicationResponseDto> list(Long actorId, String q, Integer page, Integer size) {
        User actor = adminGuard.requireActiveUser(actorId);
        // URL 보안 단계에서는 authenticated()로 열어두었으므로 서비스 계층에서 동적 역할 권한까지 엄격히 검증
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
            // 쿼리 파라미터는 Jackson 역직렬화를 거치지 않으므로 PostgreSQL NUL 문자를 여기서 직접 차단
            if (q.indexOf('\u0000') >= 0) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_CHARACTER",
                        "검색어에 허용되지 않는 제어 문자(NUL)가 포함되어 있습니다.");
            }
            String trimmedQ = q.trim();
            if (trimmedQ.length() > 100) {
                trimmedQ = trimmedQ.substring(0, 100);
            }
            sql.append(" WHERE request_title ILIKE ? ESCAPE '\\' OR dept ILIKE ? ESCAPE '\\'");
            // 사용자 입력의 %, _, \가 SQL LIKE 패턴 와일드카드로 오해석되지 않도록 이스케이프
            String like = "%" + trimmedQ.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
            args.add(like);
            args.add(like);
        }
        sql.append(" ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?");
        args.add(pageSize);
        args.add((long) pageNo * pageSize);

        return jdbcTemplate.query(sql.toString(), (rs, rowNum) -> toDto(rs), args.toArray());
    }

    // ==========================================================================
    // 3. 배포 생성 (즉시 공개 · 예약 등록)
    // ==========================================================================

    /**
     * 검수 승인 완료({@code PUBLISH_PENDING}) 상태의 요청을 즉시 공개하거나 미래 시각으로 예약 배포합니다.
     *
     * <p>{@code content_requests} 행에 {@code FOR UPDATE} 락을 걸어 동시 중복 배포 요청을 직렬화하고,
     * 이미 활성 배포({@code SCHEDULED}/{@code PUBLISHED})가 존재하면 {@code 409 ALREADY_PUBLISHED}로 차단합니다.
     */
    @Transactional
    public PublicationResponseDto create(Long actorId, CreatePublicationRequestDto dto) {
        User admin = adminGuard.requireActiveAdmin(actorId);

        // 대상 요청 행을 먼저 배타 잠금(FOR UPDATE)해 동시 배포 등록 경합을 원천 차단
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
        // 요청 상태 검사와 별개로 publications 테이블에도 진행 중/공개 중 이력이 없는지 이중 확인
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

        // 예약 배포는 미래 KST 일시 검증 후 SCHEDULED, 즉시 배포는 공개 시각·외부 URL 확정 후 PUBLISHED로 분기
        if (dto.mode() == PublicationMode.SCHEDULED) {
            scheduledAt = parseFutureKstDateTime(dto.scheduledAt());
            pubStatus = PublicationStatus.SCHEDULED;
            nextReqStatus = RequestStatus.PUBLISH_SCHEDULED;
        } else {
            publishedAt = now;
            pubStatus = PublicationStatus.PUBLISHED;
            nextReqStatus = RequestStatus.PUBLISHED;
            String safeBase = (publicationBaseUrl == null || publicationBaseUrl.isBlank())
                    ? "https://ipsi.cnsu.ac.kr/shorts"
                    : publicationBaseUrl.trim().replaceAll("/+$", "");
            externalUrl = safeBase + "/" + target.id();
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
        // 배포 이력 생성과 동일 트랜잭션 안에서 요청 상태를 PUBLISH_SCHEDULED 또는 PUBLISHED로 동기화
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

    // ==========================================================================
    // 4. 예약 취소(cancel) 및 공개 게시 긴급 내리기(unpublish)
    // ==========================================================================

    /**
     * 예약 대기({@code SCHEDULED}) 상태의 배포를 취소({@code CANCELED})하고 요청을 {@code PUBLISH_PENDING}으로 복원합니다.
     *
     * <p>{@code PublicationScheduler}와의 동시 실행 시 교착 상태를 피하기 위해
     * 반드시 {@code content_requests}를 먼저 잠근 뒤 {@code publications}를 잠급니다.
     */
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

    /**
     * 배포 완료({@code PUBLISHED}) 영상을 즉시 비공개 철회(게시 내리기)하고 배포 대기({@code PUBLISH_PENDING}) 상태로 복원합니다 (QA11 P2-5).
     *
     * <p>트랜잭션이 성공적으로 커밋된 직후({@code afterCommit}), 이미 외부에 배포된 2시간 유효기간 서명 미디어 URL(영상·썸네일)을
     * {@link MediaUrlSigner#revokeMediaKey}로 일괄 무효화하여 철회된 영상이 링크로 계속 재생되는 것을 차단합니다.
     */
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
                // DB 롤백이 발생하면 서명 URL이 잘못 무효화되지 않도록 커밋 완료 콜백에 등록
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

    // ==========================================================================
    // 5. 단건 조회 · 예약 일시 검증/파싱 · ResultSet/KeyHolder 변환 헬퍼
    // ==========================================================================

    /** 배포 이력 ID로 단건 {@link PublicationResponseDto}를 재조회합니다 (변경 직후 최신 상태 반환용). */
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

    /**
     * 예약 배포 일시 문자열을 파싱하고 유효성(현재 이후 ~ 5년 이내)을 검증합니다.
     *
     * <p>지원 입력 형식:
     * <ul>
     *   <li>타임존/오프셋 포함 ISO-8601 (예: {@code 2026-05-01T10:00:00+09:00}, {@code ...Z}, {@code ...+0900})</li>
     *   <li>타임존 미지정 로컬 KST 형식 (예: {@code 2026-05-01 10:00}, {@code 2026-05-01T10:00:00}) → {@code Asia/Seoul} 기준으로 해석</li>
     * </ul>
     */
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
                    // 콜론 없는 오프셋(+0900)은 OffsetDateTime.parse 표준 형식(+09:00)으로 보정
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
        // 오타(예: 연도 9999 입력)로 인한 영구 예약 대기 방지 상한 (최대 5년)
        Instant maxAllowed = ZonedDateTime.now(KST).plusYears(5).toInstant();
        if (target.isAfter(maxAllowed)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_SCHEDULED_AT",
                    "예약 배포 일시는 현재로부터 5년 이내로 지정해 주세요.");
        }
        return target;
    }

    /** {@code publications} 테이블 {@code ResultSet} 한 행을 {@link PublicationResponseDto}로 변환합니다. */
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

    /** PostgreSQL JDBC 드라이버(다중 반환 컬럼 Map)와 H2 등(단일 키) 양쪽에서 안전하게 생성된 PK ID를 추출합니다. */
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

    /** 배포 생성 시 배타 잠금 조회한 {@code content_requests} 대상 행 정보를 담는 내부 레코드 */
    private record RequestTarget(
            Long id,
            String title,
            String dept,
            Long requesterId,
            RequestStatus status
    ) {}
}
