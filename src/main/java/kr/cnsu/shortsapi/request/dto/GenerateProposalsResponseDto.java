package kr.cnsu.shortsapi.request.dto;

import java.math.BigDecimal;
import java.util.List;
import kr.cnsu.shortsapi.common.enums.RequestStatus;

public record GenerateProposalsResponseDto(
        RequestStatus status,
        List<ProposalVariantDto> proposals,
        BigDecimal generationCostUsd
) {}