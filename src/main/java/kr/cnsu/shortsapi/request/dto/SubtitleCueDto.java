package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 자막 타임코드 항목 (v2.18: 0.1초/밀리초 단위 음성 싱크 정렬을 위해 실수 초 지원, 기존 정수 호출과 완전 호환).
 */
public record SubtitleCueDto(
        @Min(1) @Max(60) int index,
        @DecimalMin("0.0") @DecimalMax("3600.0") double startSec,
        @DecimalMin("0.1") @DecimalMax("3600.0") double endSec,
        @Size(max = 60) String sceneLabel,
        @NotBlank @Size(max = 120) String text
) {}