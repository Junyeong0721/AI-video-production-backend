package kr.cnsu.shortsapi.admin.dto;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;

public record SystemPolicyDto(
        @NotNull @DecimalMin("2.0") @DecimalMax("50.0") BigDecimal costLimitUsd,
        @NotNull @DecimalMin("20.0") @DecimalMax("2000.0") BigDecimal monthlyBudgetUsd,
        boolean aiWatermarkEnabled,
        boolean enforceAiWatermark,
        @NotNull @Size(max = 120) String aiWatermarkText,
        RolePermissionsDto rolePermissions
) {
    public SystemPolicyDto(
            BigDecimal costLimitUsd,
            BigDecimal monthlyBudgetUsd,
            boolean aiWatermarkEnabled,
            boolean enforceAiWatermark,
            String aiWatermarkText
    ) {
        this(costLimitUsd, monthlyBudgetUsd, aiWatermarkEnabled, enforceAiWatermark, aiWatermarkText, null);
    }
}