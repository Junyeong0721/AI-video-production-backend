package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record UpdateProposalSceneItemDto(
        @Min(1) @Max(12) int sceneNo,
        @NotBlank @Size(max = 500) String narrationKo,
        @Size(max = 2000) String visualPromptEn,
        @Size(max = 64) String photoId
) {}