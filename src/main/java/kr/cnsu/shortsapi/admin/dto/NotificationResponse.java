package kr.cnsu.shortsapi.admin.dto;

import java.util.List;
import kr.cnsu.shortsapi.common.enums.UserRole;

public record NotificationResponse(
        Long id,
        String message,
        String targetUrl,
        String createdAt,
        boolean read,
        List<UserRole> audienceRoles,
        Long targetUserId
) {}