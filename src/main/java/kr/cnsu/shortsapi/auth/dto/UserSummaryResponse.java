package kr.cnsu.shortsapi.auth.dto;

import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.common.enums.UserStatus;

public record UserSummaryResponse(
        Long id,
        String name,
        String dept,
        String email,
        UserRole role,
        UserStatus status,
        int failedLoginCount,
        String lastLoginAt,
        boolean mustChangePassword
) {}