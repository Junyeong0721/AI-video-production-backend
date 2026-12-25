package kr.cnsu.shortsapi.admin.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;

/**
 * S08 관리자 시나리오 프리셋 등록·수정 요청 DTO (v5.0, V16 스튜디오 풀번들 확장).
 */
public record ScenarioPresetRequestDto(
        @NotBlank(message = "프리셋 이름을 입력해 주세요.")
        @Size(max = 60, message = "프리셋 이름은 60자 이내로 입력해 주세요.")
        String label,

        @Size(max = 30, message = "분류는 30자 이내로 입력해 주세요.")
        String category,

        @NotBlank(message = "담당 학과·부서를 입력해 주세요.")
        @Size(max = 80, message = "학과·부서명은 80자 이내로 입력해 주세요.")
        String dept,

        @NotBlank(message = "영상 제목 예시를 입력해 주세요.")
        @Size(max = 120, message = "영상 제목은 120자 이내로 입력해 주세요.")
        String title,

        @NotBlank(message = "기획 의도·시나리오 구성을 입력해 주세요.")
        @Size(max = 2000, message = "기획 의도는 2,000자 이내로 입력해 주세요.")
        String purpose,

        @NotNull(message = "영상 길이를 선택해 주세요.")
        @Min(value = 10, message = "영상 길이는 10, 15, 20, 25, 30초 중 하나여야 합니다.")
        @Max(value = 30, message = "영상 길이는 10, 15, 20, 25, 30초 중 하나여야 합니다.")
        Integer durationSec,

        @Size(max = 2000, message = "추천 대본은 2,000자 이내로 입력해 주세요.")
        String scriptText,

        @Size(max = 160, message = "말투·화자 안내는 160자 이내로 입력해 주세요.")
        String voicePreset,

        @Size(max = 160, message = "등장인물·복장 안내는 160자 이내로 입력해 주세요.")
        String charPreset,

        Boolean autoOfficialPhotos,

        @Size(max = 6, message = "프리셋 사진은 최대 6장까지 등록할 수 있습니다.")
        List<@Valid ScenarioPresetPhotoDto> photos,

        @Min(value = 0, message = "정렬 순서는 0 이상이어야 합니다.")
        @Max(value = 9999, message = "정렬 순서는 9999 이하로 입력해 주세요.")
        Integer sortOrder,

        Boolean active,

        @Size(max = 32) String tvcfTemplate,
        @Size(max = 32) String subtitleStyle,
        @Size(max = 16) String aspectRatio,
        @Size(max = 32) String bgmPreset,
        @Size(max = 32) String colorLook
) {
    /** 기존 12-인자 호환 생성자. */
    public ScenarioPresetRequestDto(
            String label, String category, String dept, String title, String purpose,
            Integer durationSec, String scriptText, String voicePreset, String charPreset,
            Boolean autoOfficialPhotos, Integer sortOrder, Boolean active
    ) {
        this(label, category, dept, title, purpose, durationSec, scriptText, voicePreset,
                charPreset, autoOfficialPhotos, null, sortOrder, active,
                null, null, null, null, null);
    }

    /** 기존 13-인자 호환 생성자. */
    public ScenarioPresetRequestDto(
            String label, String category, String dept, String title, String purpose,
            Integer durationSec, String scriptText, String voicePreset, String charPreset,
            Boolean autoOfficialPhotos, List<ScenarioPresetPhotoDto> photos, Integer sortOrder, Boolean active
    ) {
        this(label, category, dept, title, purpose, durationSec, scriptText, voicePreset,
                charPreset, autoOfficialPhotos, photos, sortOrder, active,
                null, null, null, null, null);
    }
}
