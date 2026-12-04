package kr.cnsu.shortsapi.admin.dto;

import jakarta.validation.constraints.NotNull;
import kr.cnsu.shortsapi.common.enums.UserStatus;

public record UpdateUserStatusRequestDto(
        @NotNull UserStatus status
) {}