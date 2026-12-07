package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.constraints.Size;

public record ProposalSceneDto(
        int sceneNo,
        Integer durationSec,
        @Size(max = 32) String timeRangeLabel,
        @Size(max = 120) String label,
        @Size(max = 16) String bg,
        @Size(max = 2048) String imageUrl,
        @Size(max = 500) String narrationKo,
        @Size(max = 2000) String visualPromptEn,
        @Size(max = 64) String photoId
) {}
