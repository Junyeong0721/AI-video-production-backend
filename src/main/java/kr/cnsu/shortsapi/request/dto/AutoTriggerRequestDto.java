package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public record AutoTriggerRequestDto(
        @NotBlank @Size(max = 120) String name,
        @NotNull Long scheduleId,
        @Min(0) @Max(90) int offsetDays,
        @NotNull Integer durationSec,
        @NotBlank @Size(max = 50) String ttsVoice,
        boolean active
) {}