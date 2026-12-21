package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * S03 Step 3 시안 편집({@link UpdateProposalRequestDto#scenes()}) 내 개별 장면(컷) 수정 항목 DTO.
 *
 * <p>{@code sceneNo}로 대상 컷을 식별해 한국어 내레이션, 영문 영상 프롬프트, 참조 사진 ID를 갱신합니다.
 *
 * @param sceneNo        수정 대상 장면 번호 (1~12)
 * @param narrationKo    수정된 한국어 내레이션 대사 (필수, 최대 500자)
 * @param visualPromptEn 수정된 영문 비주얼 연출 프롬프트 (선택, 최대 2,000자)
 * @param photoId        해당 컷에 연결할 첨부 사진 ID (선택, 최대 64자)
 */
public record UpdateProposalSceneItemDto(
        @Min(1) @Max(12) int sceneNo,
        @NotBlank @Size(max = 500) String narrationKo,
        @Size(max = 2000) String visualPromptEn,
        @Size(max = 64) String photoId
) {}