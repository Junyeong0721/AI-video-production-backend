package kr.cnsu.shortsapi.admin.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import kr.cnsu.shortsapi.admin.dto.SystemPolicyDto;
import kr.cnsu.shortsapi.audit.service.AuditLogService;
import kr.cnsu.shortsapi.common.exception.ApiException;
import kr.cnsu.shortsapi.user.entity.User;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * S08 시스템 정책 (system_policies 테이블의 id=1 한 줄).
 * - 요청당 비용 상한 $2~$50, 월 예산 $20~$2,000 (DTO 검증), 상한 ≤ 월 예산
 * - AI 표기 강제가 켜지면 표기도 항상 켜짐, 표기가 켜지면 문구 필수
 */
@Service
@RequiredArgsConstructor
public class AdminPolicyService {

    private final JdbcTemplate jdbcTemplate;
    private final AdminGuard adminGuard;
    private final AuditLogService auditLogService;

    @Transactional(readOnly = true)
    public SystemPolicyDto get() {
        return jdbcTemplate.queryForObject(
                "SELECT cost_limit_usd, monthly_budget_usd, ai_watermark_enabled, enforce_ai_watermark, ai_watermark_text "
                        + "FROM system_policies WHERE id = 1",
                (rs, rowNum) -> new SystemPolicyDto(
                        rs.getBigDecimal("cost_limit_usd"),
                        rs.getBigDecimal("monthly_budget_usd"),
                        rs.getBoolean("ai_watermark_enabled"),
                        rs.getBoolean("enforce_ai_watermark"),
                        rs.getString("ai_watermark_text")
                ));
    }

    @Transactional
    public SystemPolicyDto update(Long actorId, SystemPolicyDto request) {
        User actor = adminGuard.requireActiveAdmin(actorId);

        BigDecimal costLimit = request.costLimitUsd().setScale(2, RoundingMode.HALF_UP);
        BigDecimal monthlyBudget = request.monthlyBudgetUsd().setScale(2, RoundingMode.HALF_UP);
        if (costLimit.compareTo(monthlyBudget) > 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "COST_LIMIT_OVER_BUDGET",
                    "요청당 상한은 월 전체 예산보다 클 수 없습니다.");
        }
        boolean enforce = request.enforceAiWatermark();
        boolean enabled = enforce || request.aiWatermarkEnabled();
        String text = request.aiWatermarkText()
                .replaceAll("[\\r\\n\\u0000-\\u001F\\u007F]+", " ")
                .trim();
        if (enabled && text.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "WATERMARK_TEXT_REQUIRED",
                    "AI 기본법 표기가 켜져 있을 때는 표기 문구를 반드시 입력해 주세요.");
        }

        jdbcTemplate.update(
                "UPDATE system_policies SET cost_limit_usd = ?, monthly_budget_usd = ?, ai_watermark_enabled = ?, "
                        + "enforce_ai_watermark = ?, ai_watermark_text = ?, updated_by = ?, updated_at = NOW() WHERE id = 1",
                costLimit, monthlyBudget, enabled, enforce, text, actor.getId());

        auditLogService.record(actor.getId(), actor.getName(), "운영 정책 저장",
                "상한 $" + costLimit + " · 월 $" + monthlyBudget);
        return get();
    }
}
