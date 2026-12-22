package kr.cnsu.shortsapi.admin.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;

/**
 * S08 관리자 시나리오 프리셋 등록·수정 요청 DTO (v2.31).
 *
 * <ul>
 *   <li>연결 화면/API: S08 시나리오 프리셋 등록/수정 모달 → {@code POST/PUT /api/v1/admin/scenario-presets}</li>
 *   <li>연결 서비스/DB: {@code AdminScenarioPresetService} → {@code scenario_presets} 테이블</li>
 *   <li>유효성 규칙:
 *     <ul>
 *       <li>Bean Validation 외에 서비스 계층에서 허용 카테고리({@code STORY/DEPT/ADMISSION/CUSTOM}),
 *           정확한 길이 단위(10/15/20/25/30초), 제어 문자·유니코드 양방향(Bidi) 오버라이드 문자를 추가 검증합니다.</li>
 *       <li>{@code autoOfficialPhotos}, {@code sortOrder}, {@code active}는 생략(null) 시 서비스 기본값이 적용됩니다.</li>
 *     </ul>
 *   </li>
 * </ul>
 *
 * @param label              프리셋 표시 이름 (필수, 최대 60자)
 * @param category           분류 코드 (선택, 생략 시 {@code CUSTOM})
 * @param dept               담당 학과·부서명 (필수, 최대 80자)
 * @param title              영상 제목 예시 (필수, 최대 120자)
 * @param purpose            기획 의도·시나리오 구성 (필수, 최대 2,000자, 줄바꿈 허용)
 * @param durationSec        영상 길이(초: 10, 15, 20, 25, 30 중 하나)
 * @param scriptText         추천 대본 예시 (선택, 최대 2,000자, 줄바꿈 허용)
 * @param voicePreset        말투·화자 안내 (선택, 최대 160자)
 * @param charPreset         등장인물·복장 안내 (선택, 최대 160자)
 * @param autoOfficialPhotos 교내 공식 사진 자동 첨부 여부 (선택, 기본 false)
 * @param sortOrder          노출 정렬 순서 (선택, 0~9999, 기본 100)
 * @param active             활성화 여부 (선택, 기본 true)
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

        Boolean active
) {
    /** 기존 12-인자 호환 생성자 (기존 테스트·호출부 호환 유지). */
    public ScenarioPresetRequestDto(
            String label, String category, String dept, String title, String purpose,
            Integer durationSec, String scriptText, String voicePreset, String charPreset,
            Boolean autoOfficialPhotos, Integer sortOrder, Boolean active
    ) {
        this(label, category, dept, title, purpose, durationSec, scriptText, voicePreset,
                charPreset, autoOfficialPhotos, null, sortOrder, active);
    }
}
