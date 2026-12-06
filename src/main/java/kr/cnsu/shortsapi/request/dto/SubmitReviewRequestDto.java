package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import kr.cnsu.shortsapi.common.enums.RejectReasonCode;
import kr.cnsu.shortsapi.common.enums.ReviewDecision;

public record SubmitReviewRequestDto(
        @NotNull ReviewDecision decision,
        RejectReasonCode reasonCode,
        @Size(max = 2000) String comment
) {}