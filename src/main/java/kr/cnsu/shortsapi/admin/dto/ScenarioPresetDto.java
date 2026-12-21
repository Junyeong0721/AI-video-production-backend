package kr.cnsu.shortsapi.admin.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * S03 스튜디오 · S08 관리자 시나리오 프리셋 응답 DTO (v2.31, V9 scenario_presets).
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ScenarioPresetDto(
        Long id,
        String code,
        String label,
        String category,
        String dept,
        String title,
        String purpose,
        int durationSec,
        String scriptText,
        String voicePreset,
        String charPreset,
        boolean autoOfficialPhotos,
        int sortOrder,
        boolean active,
        String updatedAt
) {}
