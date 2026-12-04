package kr.cnsu.shortsapi.publication.dto;

import kr.cnsu.shortsapi.common.enums.PublicationChannel;
import kr.cnsu.shortsapi.common.enums.PublicationMode;
import kr.cnsu.shortsapi.common.enums.PublicationStatus;

public record PublicationResponseDto(
        Long id,
        Long requestId,
        String requestTitle,
        String dept,
        PublicationChannel channel,
        PublicationMode mode,
        String scheduledAt,
        String publishedAt,
        PublicationStatus status,
        String externalUrl
) {}