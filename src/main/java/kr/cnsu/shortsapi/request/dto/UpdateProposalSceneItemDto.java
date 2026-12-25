package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * S03 Step 3 시안 편집({@link UpdateProposalRequestDto#scenes()}) 내 개별 장면(컷) 수정 항목 DTO (v5.0).
 *
 * <p>{@code sceneNo}로 대상 컷을 식별해 한국어 내레이션, 영문 영상 프롬프트, 참조 사진 ID,
 * 그리고 화자 모드({@code NARRATOR}=몰입 액션 L-Cut / {@code A}/{@code B}=정면 발화)를 갱신합니다.
 */
public record UpdateProposalSceneItemDto(
        @Min(1) @Max(12) int sceneNo,
        @NotBlank @Size(max = 500) String narrationKo,
        @Size(max = 2000) String visualPromptEn,
        @Size(max = 64) String photoId,
        @Size(max = 20) String speaker,
        @Size(max = 32) String speakerLabel
) {
    /** 기존 4-인자 호환 생성자. */
    public UpdateProposalSceneItemDto(int sceneNo, String narrationKo, String visualPromptEn, String photoId) {
        this(sceneNo, narrationKo, visualPromptEn, photoId, null, null);
    }
}
