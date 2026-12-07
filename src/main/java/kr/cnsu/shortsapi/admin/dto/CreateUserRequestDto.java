package kr.cnsu.shortsapi.admin.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import kr.cnsu.shortsapi.common.enums.UserRole;

public record CreateUserRequestDto(
        @NotBlank @Size(max = 60) String name,
        @NotBlank @Size(max = 80) String dept,
        @NotBlank @Email @Size(max = 120) String email,
        @NotNull UserRole role
) {}