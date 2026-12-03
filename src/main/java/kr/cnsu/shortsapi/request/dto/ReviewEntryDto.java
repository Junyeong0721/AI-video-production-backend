package kr.cnsu.shortsapi.request.dto;

import kr.cnsu.shortsapi.common.enums.RejectReasonCode;
import kr.cnsu.shortsapi.common.enums.ReviewDecision;

public record ReviewEntryDto(
        String id,
        int version,
        String reviewerName,
        ReviewDecision decision,
        RejectReasonCode reasonCode,
        String comment,
        String createdAt
) {}