package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.constraints.NotNull;
import kr.cnsu.shortsapi.common.enums.RejectReasonCode;
import kr.cnsu.shortsapi.common.enums.ReviewDecision;

public record SubmitReviewRequestDto(
        @NotNull ReviewDecision decision,
        RejectReasonCode reasonCode,
        String comment
) {}