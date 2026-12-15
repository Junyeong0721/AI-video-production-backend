package kr.cnsu.shortsapi.admin.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record AdmissionScheduleRequestDto(
        @NotBlank @Size(max = 120) String name,
        @NotBlank @Size(max = 32) String baseDate
) {}