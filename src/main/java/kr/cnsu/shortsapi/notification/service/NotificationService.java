package kr.cnsu.shortsapi.notification.service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import kr.cnsu.shortsapi.admin.dto.NotificationResponseDto;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.common.exception.ApiException;
import kr.cnsu.shortsapi.user.entity.User;
import kr.cnsu.shortsapi.user.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 포털 상단 알림함 조회·읽음 처리 및 내부 알림 발송을 담당하는 서비스입니다.
 *
 * <p>연결 구성요소:
 * <ul>
 *   <li>조회·읽음 호출 측: {@link kr.cnsu.shortsapi.notification.controller.NotificationController} (상단 알림 드롭다운)</li>
 *   <li>발송 호출 측: {@code AuthService}(비밀번호 초기화 요청), {@code AutoTriggerScheduler}(D-n 자동 초안 생성),
 *       제작 요청·검토 승인/반려·배포 서비스 등</li>
 *   <li>DB 테이블: PostgreSQL {@code notifications} ({@code jsonb} 컬럼 {@code audience_roles_json} 포함) 및 {@code users}</li>
 * </ul>
 *
 * <p>열람 범위 및 보안 규칙:
 * <ul>
 *   <li>수신 대상 판별: (1) {@code target_user_id}가 내 ID와 같거나, (2) {@code target_user_id IS NULL}이면서
 *       {@code audience_roles_json}이 빈 배열(전체 공지)이거나 내 최신 DB 역할을 포함할 때만 노출·읽음 처리를 허용합니다.</li>
 *   <li>오픈 리다이렉트 방어: {@link #sanitizeTargetUrl(String)}으로 프로토콜 상대 URL({@code //evil.com}),
 *       역슬래시 우회({@code /\evil.com}), 제어 문자 삽입을 차단하고 내부 상대 경로({@code /...})만 허용합니다.</li>
 *   <li>스키마 참고: {@code is_read}는 알림 1건당 단일 불리언 컬럼(V1 스키마)이므로, 역할 전체 대상 알림은
 *       해당 역할 중 한 명이 읽으면 동일 역할 사용자 모두에게 읽음으로 표시됩니다.</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class NotificationService {

    // ==========================================================================
    // 1. 조회 상수, SQL 열람 조건 및 의존성
    // ==========================================================================

    /** 알림 드롭다운 1회 조회 최대 건수 */
    private static final int LIST_LIMIT = 100;
    /** 알림 생성 시각 표시용 한국 표준시(KST) 분 단위 포맷터 */
    private static final DateTimeFormatter KST_MINUTE =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.of("Asia/Seoul"));
    /** JSON 배열 문자열(예: {@code ["ADMIN","REVIEWER"]})에서 역할 코드를 추출하기 위한 패턴 */
    private static final Pattern QUOTED = Pattern.compile("\"([A-Z_]+)\"");

    /**
     * 현재 사용자가 볼 수 있는 알림만 선별하는 공통 SQL WHERE 조각 (바인드 파라미터 순서: {@code userId}, {@code ["ROLE"]}).
     * PostgreSQL JSONB 포함 연산자({@code @>})로 역할 배열 포함 여부를 인덱싱 가능하게 검사합니다.
     */
    private static final String VISIBLE_TO_ME =
            "(target_user_id = ? OR (target_user_id IS NULL AND "
                    + "(audience_roles_json = '[]'::jsonb OR audience_roles_json @> ?::jsonb)))";

    private final JdbcTemplate jdbcTemplate;
    private final UserRepository userRepository;

    // ==========================================================================
    // 2. 사용자 알림 조회 및 읽음 처리
    // ==========================================================================

    /**
     * 현재 활성 사용자가 볼 수 있는 최신 알림을 최대 {@value #LIST_LIMIT}건 조회합니다.
     *
     * @param userId 조회 요청 사용자 ID
     * @return 최신순({@code created_at DESC, id DESC}) 알림 DTO 목록
     */
    @Transactional(readOnly = true)
    public List<NotificationResponseDto> listMine(Long userId) {
        User user = loadActiveUser(userId);
        return jdbcTemplate.query(
                "SELECT id, message, target_url, is_read, audience_roles_json::text AS roles, target_user_id, created_at "
                        + "FROM notifications WHERE " + VISIBLE_TO_ME
                        + " ORDER BY created_at DESC, id DESC LIMIT " + LIST_LIMIT,
                (rs, rowNum) -> toDto(rs),
                user.getId(), roleJson(user.getRole()));
    }

    /**
     * 특정 알림 1건을 읽음 처리합니다.
     * UPDATE 조건에 {@link #VISIBLE_TO_ME}를 함께 걸어 타인·타 역할 알림에 대한 IDOR 조작을 차단합니다.
     *
     * @param userId         요청 사용자 ID
     * @param notificationId 읽음 처리할 알림 ID
     */
    @Transactional
    public void markRead(Long userId, Long notificationId) {
        User user = loadActiveUser(userId);
        int updated = jdbcTemplate.update(
                "UPDATE notifications SET is_read = TRUE WHERE id = ? AND " + VISIBLE_TO_ME,
                notificationId, user.getId(), roleJson(user.getRole()));
        if (updated == 0) {
            // 존재하지 않는 ID와 권한 없는 ID를 동일하게 404로 응답해 알림 ID 존재 여부 노출 방지
            throw new ApiException(HttpStatus.NOT_FOUND, "NOTIFICATION_NOT_FOUND",
                    "알림을 찾을 수 없습니다.");
        }
    }

    /**
     * 현재 사용자가 열람할 수 있는 모든 미읽음 알림을 한 번에 읽음 상태로 전환합니다.
     *
     * @param userId 요청 사용자 ID
     */
    @Transactional
    public void markAllRead(Long userId) {
        User user = loadActiveUser(userId);
        jdbcTemplate.update(
                "UPDATE notifications SET is_read = TRUE WHERE is_read = FALSE AND " + VISIBLE_TO_ME,
                user.getId(), roleJson(user.getRole()));
    }

    // ==========================================================================
    // 3. 도메인 이벤트 알림 발송 (개인 대상 / 역할 대상)
    // ==========================================================================

    /**
     * 특정 사용자 1명에게 개인 알림을 발송합니다.
     *
     * @param targetUserId 수신 사용자 ID (null이면 발송 생략)
     * @param message      알림 본문 (앞뒤 공백 제거 후 최대 300자 저장)
     * @param targetUrl    알림 클릭 시 이동할 포털 내부 경로 (안전 정규화 적용)
     */
    @Transactional
    public void notifyUser(Long targetUserId, String message, String targetUrl) {
        if (targetUserId == null || message == null || message.isBlank()) {
            return;
        }
        String safeUrl = sanitizeTargetUrl(targetUrl);
        jdbcTemplate.update(
                "INSERT INTO notifications (message, target_url, is_read, audience_roles_json, target_user_id) "
                        + "VALUES (?, ?, FALSE, '[]'::jsonb, ?)",
                truncate(message.trim(), 300), safeUrl, targetUserId);
    }

    /**
     * 지정된 역할 목록(예: {@code ADMIN}, {@code REVIEWER}) 전체에게 역할 알림을 발송합니다.
     * {@code roles}가 null이거나 비어 있으면 {@code []}로 저장되어 모든 로그인 사용자에게 노출됩니다.
     *
     * @param roles     수신 대상 역할 목록
     * @param message   알림 본문 (최대 300자)
     * @param targetUrl 알림 클릭 시 이동할 포털 내부 경로
     */
    @Transactional
    public void notifyRoles(List<UserRole> roles, String message, String targetUrl) {
        if (message == null || message.isBlank()) {
            return;
        }
        String safeUrl = sanitizeTargetUrl(targetUrl);
        String rolesJson = roles == null || roles.isEmpty()
                ? "[]"
                : "[" + roles.stream()
                        .filter(java.util.Objects::nonNull)
                        .map(r -> "\"" + r.name() + "\"")
                        .reduce((a, b) -> a + "," + b)
                        .orElse("") + "]";
        jdbcTemplate.update(
                "INSERT INTO notifications (message, target_url, is_read, audience_roles_json, target_user_id) "
                        + "VALUES (?, ?, FALSE, ?::jsonb, NULL)",
                truncate(message.trim(), 300), safeUrl, rolesJson);
    }

    // ==========================================================================
    // 4. URL 보안 정규화 및 ResultSet 매핑 헬퍼
    // ==========================================================================

    /**
     * 알림 클릭 이동 경로를 포털 내부 상대 경로로 정규화합니다 (v2.24 · v2.28).
     * 프로토콜 상대 URL({@code //evil.com}), 역슬래시 경로({@code /\evil.com}), 제어 문자 우회({@code /\t/evil.com}),
     * 외부 URL({@code https://...}) 및 컬럼 길이 초과(255자)를 차단하고, 안전하지 않으면 루트({@code "/"})로 폴백합니다.
     *
     * @param targetUrl 원본 이동 경로
     * @return 안전이 보장된 내부 경로 문자열
     */
    public static String sanitizeTargetUrl(String targetUrl) {
        if (targetUrl == null) {
            return "/";
        }
        // 제어 문자(\u0000-\u001F, \u007F)를 먼저 제거해야 "/\t/evil.com" 같은 필터 우회 패턴이 "//"로 드러남
        String cleaned = targetUrl.replaceAll("[\\u0000-\\u001F\\u007F]+", "").trim();
        if (!cleaned.startsWith("/") || cleaned.startsWith("//") || cleaned.startsWith("/\\")) {
            return "/";
        }
        return truncate(cleaned, 255);
    }

    /** null을 빈 문자열로 처리하고 DB 컬럼 최대 길이를 초과하지 않도록 절단합니다. */
    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }

    /** DB에서 최신 사용자 상태와 역할을 로드하며, 비활성·미존재 계정이면 401을 던집니다. */
    private User loadActiveUser(Long userId) {
        return userRepository.findById(userId)
                .filter(User::isActive)
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED",
                        "로그인이 필요합니다."));
    }

    /** PostgreSQL JSONB 포함 연산자({@code @>})에 바인딩할 단일 요소 JSON 배열 문자열을 만듭니다. */
    private static String roleJson(UserRole role) {
        return "[\"" + role.name() + "\"]";
    }

    /** {@code notifications} 조회 결과 행을 프론트엔드 {@link NotificationResponseDto}로 매핑합니다. */
    private static NotificationResponseDto toDto(ResultSet rs) throws SQLException {
        Timestamp createdAt = rs.getTimestamp("created_at");
        long targetUserId = rs.getLong("target_user_id");
        boolean noTarget = rs.wasNull();
        return new NotificationResponseDto(
                rs.getLong("id"),
                rs.getString("message"),
                rs.getString("target_url"),
                createdAt == null ? "-" : KST_MINUTE.format(createdAt.toInstant()),
                rs.getBoolean("is_read"),
                parseRoles(rs.getString("roles")),
                noTarget ? null : targetUserId
        );
    }

    /** {@code audience_roles_json::text} 문자열에서 유효한 {@link UserRole} 열거형 목록을 파싱합니다. */
    private static List<UserRole> parseRoles(String json) {
        List<UserRole> roles = new ArrayList<>();
        if (json == null) {
            return roles;
        }
        Matcher m = QUOTED.matcher(json);
        while (m.find()) {
            try {
                roles.add(UserRole.valueOf(m.group(1)));
            } catch (IllegalArgumentException ignored) {
                // 알 수 없는 역할 코드는 건너뜀
            }
        }
        return roles;
    }
}
