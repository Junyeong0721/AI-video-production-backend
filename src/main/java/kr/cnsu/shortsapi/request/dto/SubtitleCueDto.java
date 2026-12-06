package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record SubtitleCueDto(
        @Min(1) @Max(60) int index,
        @Min(0) @Max(3600) int startSec,
        @Min(1) @Max(3600) int endSec,
        @Size(max = 60) String sceneLabel,
        @NotBlank @Size(max = 120) String text
) {}