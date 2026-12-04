package kr.cnsu.shortsapi.request.dto;

import java.math.BigDecimal;
import java.util.List;

public record DashboardSummaryResponseDto(
        long generating,
        long reviewPending,
        long publishPending,
        long published,
        long failed,
        BigDecimal monthlySpentUsd,
        BigDecimal monthlyBudgetUsd,
        List<ContentRequestResponseDto> recentRequests
) {}