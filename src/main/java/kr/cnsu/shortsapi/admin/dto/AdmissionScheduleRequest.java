package kr.cnsu.shortsapi.admin.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record AdmissionScheduleRequest(
        @NotBlank @Size(max = 120) String name,
        @NotBlank String baseDate
) {}