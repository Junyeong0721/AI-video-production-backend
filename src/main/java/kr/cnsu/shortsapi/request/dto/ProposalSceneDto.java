package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.constraints.Size;

/**
 * AI 시안({@link ProposalVariantDto})을 구성하는 개별 장면(컷) 스토리보드 DTO.
 *
 * <p>V13에서 2인 대화 오인식을 제거하기 위해 {@code speaker}(A/B/NARRATOR)와 {@code speakerLabel}(수험생/선배/교수님 등)을
 * 구조화 필드로 추가했습니다.
 */
public record ProposalSceneDto(
        int sceneNo,
        Integer durationSec,
        @Size(max = 32) String timeRangeLabel,
        @Size(max = 120) String label,
        @Size(max = 16) String bg,
        @Size(max = 2048) String imageUrl,
        @Size(max = 500) String narrationKo,
        @Size(max = 2000) String visualPromptEn,
        @Size(max = 64) String photoId,
        @Size(max = 32) String speaker,
        @Size(max = 40) String speakerLabel
) {
    /** 하위 호환용 9-인자 생성자 (화자 필드 미지정) */
    public ProposalSceneDto(
            int sceneNo,
            Integer durationSec,
            String timeRangeLabel,
            String label,
            String bg,
            String imageUrl,
            String narrationKo,
            String visualPromptEn,
            String photoId
    ) {
        this(sceneNo, durationSec, timeRangeLabel, label, bg, imageUrl, narrationKo, visualPromptEn, photoId, null, null);
    }
}
