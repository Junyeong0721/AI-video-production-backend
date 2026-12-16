package kr.cnsu.shortsapi.auth.dto;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.common.enums.UserStatus;
import kr.cnsu.shortsapi.user.entity.User;

public record UserSummaryResponseDto(
        Long id,
        String name,
        String dept,
        String email,
        UserRole role,
        UserStatus status,
        int failedLoginCount,
        String lastLoginAt,
        boolean mustChangePassword
) {

    private static final DateTimeFormatter KST_MINUTE =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.of("Asia/Seoul"));

    /**
     * User 엔티티 → 프론트엔드 UserSummary.
     * lastLoginAt은 "YYYY-MM-DD HH:mm"(KST), 로그인 기록이 없으면 "-"입니다.
     */
    public static UserSummaryResponseDto from(User user) {
        boolean expiredAutoLock = user.getStatus() == UserStatus.LOCKED
                && user.getLockedUntil() != null
                && !java.time.Instant.now().isBefore(user.getLockedUntil());
        return new UserSummaryResponseDto(
                user.getId(),
                user.getName(),
                user.getDept(),
                user.getEmail(),
                user.getRole(),
                expiredAutoLock ? UserStatus.ACTIVE : user.getStatus(),
                expiredAutoLock ? 0 : user.getFailedLoginCount(),
                user.getLastLoginAt() == null ? "-" : KST_MINUTE.format(user.getLastLoginAt()),
                user.isMustChangePassword()
        );
    }
}
