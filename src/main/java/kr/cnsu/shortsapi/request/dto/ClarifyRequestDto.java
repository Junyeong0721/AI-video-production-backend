package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;

/**
 * S03 Step 2 다중 턴 프롬프트 보완 인터뷰 요청 DTO (v2.16 — 첨부 사진 역할·설명 연동 + 하위 호환 유지).
 */
public record ClarifyRequestDto(
        @NotBlank @Size(max = 160) String title,
        @NotBlank @Size(max = 80) String dept,
        @Size(max = 2000) String purpose,
        @NotNull Integer durationSec,
        @Size(max = 10) List<@NotNull @Size(max = 64) String> documentIds,
        @Size(max = 2000) String draftPrompt,
        @Size(max = 16) String aspectRatio,
        @Size(max = 16) String resolution,
        @Size(max = 32) String bgmPreset,
        @Size(max = 32) String subtitleStyle,
        @Min(0) @Max(6) Integer photoCount,
        Boolean autoFillRemaining,
        @Size(max = 20) Map<@NotBlank @Size(max = 40) String, @Size(max = 400) String> currentSlots,
        @Size(max = 16) List<@NotNull @Valid PromptInterviewTurnDto> conversation,
        @Size(max = 6) List<@NotNull @Valid RequestPhotoDto> photos
) {
    /** 기존 14-인자 호환 생성자 */
    public ClarifyRequestDto(
            String title,
            String dept,
            String purpose,
            Integer durationSec,
            List<String> documentIds,
            String draftPrompt,
            String aspectRatio,
            String resolution,
            String bgmPreset,
            String subtitleStyle,
            Integer photoCount,
            Boolean autoFillRemaining,
            Map<String, String> currentSlots,
            List<PromptInterviewTurnDto> conversation
    ) {
        this(title, dept, purpose, durationSec, documentIds, draftPrompt, aspectRatio, resolution,
                bgmPreset, subtitleStyle, photoCount, autoFillRemaining, currentSlots, conversation, null);
    }
}
