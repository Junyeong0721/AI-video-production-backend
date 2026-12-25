package kr.cnsu.shortsapi.admin.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

/**
 * S03 스튜디오 · S08 관리자 시나리오 프리셋 응답 DTO (v5.0, V16 스튜디오 풀번들 확장).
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
        List<ScenarioPresetPhotoDto> photos,
        int sortOrder,
        boolean active,
        String updatedAt,
        String tvcfTemplate,
        String subtitleStyle,
        String aspectRatio,
        String bgmPreset,
        String colorLook
) {
    /** 기존 15-인자 호환 생성자. */
    public ScenarioPresetDto(
            Long id, String code, String label, String category, String dept,
            String title, String purpose, int durationSec, String scriptText,
            String voicePreset, String charPreset, boolean autoOfficialPhotos,
            int sortOrder, boolean active, String updatedAt
    ) {
        this(id, code, label, category, dept, title, purpose, durationSec, scriptText,
                voicePreset, charPreset, autoOfficialPhotos, List.of(), sortOrder, active, updatedAt,
                "studio_frame", "cinema_gradient", "16:9", "none", "auto");
    }

    /** 기존 16-인자 호환 생성자. */
    public ScenarioPresetDto(
            Long id, String code, String label, String category, String dept,
            String title, String purpose, int durationSec, String scriptText,
            String voicePreset, String charPreset, boolean autoOfficialPhotos,
            List<ScenarioPresetPhotoDto> photos, int sortOrder, boolean active, String updatedAt
    ) {
        this(id, code, label, category, dept, title, purpose, durationSec, scriptText,
                voicePreset, charPreset, autoOfficialPhotos, photos, sortOrder, active, updatedAt,
                "studio_frame", "cinema_gradient", "16:9", "none", "auto");
    }
}
