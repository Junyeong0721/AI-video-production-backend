package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;

/**
 * S03 Step 2 다중 턴 프롬프트 보완 인터뷰 요청 DTO (v2.13 — 하위 호환 유지).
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
        Integer photoCount,
        Boolean autoFillRemaining,
        @Size(max = 20) Map<@NotBlank @Size(max = 40) String, @Size(max = 400) String> currentSlots,
        @Size(max = 16) List<@NotNull @Valid PromptInterviewTurnDto> conversation
) {}
