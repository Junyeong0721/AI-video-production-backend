package kr.cnsu.shortsapi.admin.dto;

import jakarta.validation.constraints.NotNull;
import kr.cnsu.shortsapi.common.enums.UserStatus;

public record UpdateUserStatusRequest(
        @NotNull UserStatus status
) {}