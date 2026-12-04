package kr.cnsu.shortsapi.request.dto;

import java.math.BigDecimal;
import java.util.List;
import kr.cnsu.shortsapi.common.enums.RequestStatus;

public record RequestProgressResponseDto(
        Long id,
        RequestStatus status,
        BigDecimal totalCostUsd,
        Integer currentVersion,
        String updatedAt,
        List<StepStateDto> steps
) {}