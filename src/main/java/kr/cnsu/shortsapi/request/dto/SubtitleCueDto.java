package kr.cnsu.shortsapi.request.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 자막 타임코드 항목 (v2.18 실수 초 지원 · v2.31 V8 화자별 speaker 선택 필드 완전 호환).
 * - speaker는 비어 있으면 null로 정규화하여 V8 ck_video_versions_cues 제약을 항상 만족합니다.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record SubtitleCueDto(
        @Min(1) @Max(60) int index,
        @DecimalMin("0.0") @DecimalMax("3600.0") double startSec,
        @DecimalMin("0.1") @DecimalMax("3600.0") double endSec,
        @Size(max = 60) String sceneLabel,
        @NotBlank @Size(max = 120) String text,
        @Size(max = 30) String speaker
) {
    public SubtitleCueDto(int index, double startSec, double endSec, String sceneLabel, String text) {
        this(index, startSec, endSec, sceneLabel, text, null);
    }

    public static String normalizeSpeaker(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() > 30 ? trimmed.substring(0, 30) : trimmed;
    }
}