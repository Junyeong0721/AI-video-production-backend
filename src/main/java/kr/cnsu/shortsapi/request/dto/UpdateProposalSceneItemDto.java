package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;

public record UpdateProposalSceneItemDto(
        @Min(1) int sceneNo,
        @NotBlank String narrationKo,
        String visualPromptEn,
        String photoId
) {}