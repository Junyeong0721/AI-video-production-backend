package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;

public record SubtitleCueDto(
        @Min(1) int index,
        @Min(0) int startSec,
        @Min(1) int endSec,
        String sceneLabel,
        @NotBlank String text
) {}