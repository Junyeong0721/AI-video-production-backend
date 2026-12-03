package kr.cnsu.shortsapi.publication.dto;

import jakarta.validation.constraints.NotNull;
import kr.cnsu.shortsapi.common.enums.PublicationMode;

public record CreatePublicationRequest(
        @NotNull Long requestId,
        @NotNull PublicationMode mode,
        String scheduledAt
) {}