package kr.cnsu.shortsapi.publication.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import kr.cnsu.shortsapi.common.enums.PublicationMode;

public record CreatePublicationRequestDto(
        @NotNull Long requestId,
        @NotNull PublicationMode mode,
        @Size(max = 64) String scheduledAt
) {}