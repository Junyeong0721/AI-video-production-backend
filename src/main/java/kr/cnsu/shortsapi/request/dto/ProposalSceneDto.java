package kr.cnsu.shortsapi.request.dto;

public record ProposalSceneDto(
        int sceneNo,
        Integer durationSec,
        String timeRangeLabel,
        String label,
        String bg,
        String imageUrl,
        String narrationKo,
        String visualPromptEn,
        String photoId
) {}