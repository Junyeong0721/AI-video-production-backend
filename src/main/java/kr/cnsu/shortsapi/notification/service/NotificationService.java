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
 * 상단 알림함. 프론트 목업과 같은 범위 규칙으로 "내가 볼 수 있는 알림"만 돌려줍니다.
 * - target_user_id가 있으면 그 사용자에게만
 * - 없으면 audience_roles_json에 내 현재 DB 역할이 있을 때 (빈 배열이면 모두에게)
 *
 * 참고: 읽음 표시(is_read)는 알림 한 건에 하나라서, 역할 전체에게 보낸 알림은
 * 같은 역할의 누군가 읽으면 모두에게 읽음으로 보입니다. (V1 스키마 구조)
 */
@Service
@RequiredArgsConstructor
public class NotificationService {

    private static final int LIST_LIMIT = 100;
    private static final DateTimeFormatter KST_MINUTE =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.of("Asia/Seoul"));
    private static final Pattern QUOTED = Pattern.compile("\"([A-Z_]+)\"");

    /** 내가 볼 수 있는 알림 조건 (파라미터: userId, ["ROLE"]) */
    private static final String VISIBLE_TO_ME =
            "(target_user_id = ? OR (target_user_id IS NULL AND "
                    + "(audience_roles_json = '[]'::jsonb OR audience_roles_json @> ?::jsonb)))";

    private final JdbcTemplate jdbcTemplate;
    private final UserRepository userRepository;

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

    @Transactional
    public void markRead(Long userId, Long notificationId) {
        User user = loadActiveUser(userId);
        int updated = jdbcTemplate.update(
                "UPDATE notifications SET is_read = TRUE WHERE id = ? AND " + VISIBLE_TO_ME,
                notificationId, user.getId(), roleJson(user.getRole()));
        if (updated == 0) {
            throw new ApiException(HttpStatus.NOT_FOUND, "NOTIFICATION_NOT_FOUND",
                    "알림을 찾을 수 없습니다.");
        }
    }

    @Transactional
    public void markAllRead(Long userId) {
        User user = loadActiveUser(userId);
        jdbcTemplate.update(
                "UPDATE notifications SET is_read = TRUE WHERE is_read = FALSE AND " + VISIBLE_TO_ME,
                user.getId(), roleJson(user.getRole()));
    }

    /** 특정 사용자 1명에게 알림 발송 */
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

    /** 특정 역할(예: ADMIN, REVIEWER) 전체에게 알림 발송 */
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

    /** 프로토콜 상대 URL(//evil.com), 제어문자 우회(/\t/evil.com), 길이 초과를 차단하는 알림 대상 경로 정규화 (v2.24 · v2.28) */
    public static String sanitizeTargetUrl(String targetUrl) {
        if (targetUrl == null) {
            return "/";
        }
        String cleaned = targetUrl.replaceAll("[\\u0000-\\u001F\\u007F]+", "").trim();
        if (!cleaned.startsWith("/") || cleaned.startsWith("//") || cleaned.startsWith("/\\")) {
            return "/";
        }
        return truncate(cleaned, 255);
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }

    private User loadActiveUser(Long userId) {
        return userRepository.findById(userId)
                .filter(User::isActive)
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED",
                        "로그인이 필요합니다."));
    }

    private static String roleJson(UserRole role) {
        return "[\"" + role.name() + "\"]";
    }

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
