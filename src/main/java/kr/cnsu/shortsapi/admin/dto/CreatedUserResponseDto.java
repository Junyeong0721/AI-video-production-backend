package kr.cnsu.shortsapi.admin.dto;

import kr.cnsu.shortsapi.auth.dto.UserSummaryResponseDto;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.common.enums.UserStatus;

/**
 * 사용자 추가 응답. 기존 UserSummary 필드에 1회용 임시 비밀번호(tempPassword)를 더해 돌려줍니다.
 * - 임시 비밀번호는 이 응답에서만 한 번 보여 주며 서버에는 해시만 저장합니다.
 * - 사용자는 첫 로그인 후 비밀번호를 반드시 바꿔야 합니다(mustChangePassword = true).
 */
public record CreatedUserResponseDto(
        Long id,
        String name,
        String dept,
        String email,
        UserRole role,
        UserStatus status,
        int failedLoginCount,
        String lastLoginAt,
        boolean mustChangePassword,
        String tempPassword
) {

    public static CreatedUserResponseDto of(UserSummaryResponseDto user, String tempPassword) {
        return new CreatedUserResponseDto(
                user.id(),
                user.name(),
                user.dept(),
                user.email(),
                user.role(),
                user.status(),
                user.failedLoginCount(),
                user.lastLoginAt(),
                user.mustChangePassword(),
                tempPassword
        );
    }
}
