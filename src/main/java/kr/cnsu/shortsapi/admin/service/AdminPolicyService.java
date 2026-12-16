package kr.cnsu.shortsapi.admin.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import kr.cnsu.shortsapi.admin.dto.RolePermissionsDto;
import kr.cnsu.shortsapi.admin.dto.SystemPolicyDto;
import kr.cnsu.shortsapi.audit.service.AuditLogService;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.common.exception.ApiException;
import kr.cnsu.shortsapi.user.entity.User;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/**
 * S08 시스템 정책 (system_policies 테이블의 id=1 한 줄).
 * - 요청당 비용 상한 $2~$50, 월 예산 $20~$2,000 (DTO 검증), 상한 ≤ 월 예산
 * - AI 표기 강제가 켜지면 표기도 항상 켜짐, 표기가 켜지면 문구 필수
 * - v2.14: 역할별 기능 권한 플래그(role_permissions_json) DB 영속화 및 백엔드 권한 가드 연동
 */
@Service
@RequiredArgsConstructor
public class AdminPolicyService {

    private static final Logger log = LoggerFactory.getLogger(AdminPolicyService.class);

    private final JdbcTemplate jdbcTemplate;
    private final AdminGuard adminGuard;
    private final AuditLogService auditLogService;
    private final ObjectMapper objectMapper;

    @Transactional(readOnly = true)
    public SystemPolicyDto get() {
        return jdbcTemplate.queryForObject(
                "SELECT cost_limit_usd, monthly_budget_usd, ai_watermark_enabled, enforce_ai_watermark, "
                        + "ai_watermark_text, role_permissions_json::text AS role_permissions_json "
                        + "FROM system_policies WHERE id = 1",
                (rs, rowNum) -> new SystemPolicyDto(
                        rs.getBigDecimal("cost_limit_usd"),
                        rs.getBigDecimal("monthly_budget_usd"),
                        rs.getBoolean("ai_watermark_enabled"),
                        rs.getBoolean("enforce_ai_watermark"),
                        rs.getString("ai_watermark_text"),
                        parseRolePermissions(rs.getString("role_permissions_json"))
                ));
    }

    @Transactional(readOnly = true)
    public boolean hasPermission(UserRole role, String feature) {
        if (role == null || feature == null) {
            return false;
        }
        if (role == UserRole.ADMIN) {
            return true;
        }
        SystemPolicyDto policy = get();
        RolePermissionsDto perms = policy.rolePermissions() != null
                ? policy.rolePermissions()
                : RolePermissionsDto.defaults();
        return perms.allows(role, feature);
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

        if (request.rolePermissions() != null) {
            String currentPermsJson = jdbcTemplate.queryForObject(
                    "SELECT role_permissions_json::text FROM system_policies WHERE id = 1 FOR UPDATE",
                    String.class);
            RolePermissionsDto currentPerms = parseRolePermissions(currentPermsJson);
            RolePermissionsDto safePerms = request.rolePermissions().mergeOnto(currentPerms).sanitize();
            String permsJson = objectMapper.writeValueAsString(safePerms);
            jdbcTemplate.update(
                    "UPDATE system_policies SET cost_limit_usd = ?, monthly_budget_usd = ?, ai_watermark_enabled = ?, "
                            + "enforce_ai_watermark = ?, ai_watermark_text = ?, role_permissions_json = ?::jsonb, "
                            + "updated_by = ?, updated_at = NOW() WHERE id = 1",
                    costLimit, monthlyBudget, enabled, enforce, text, permsJson, actor.getId());
            auditLogService.record(actor.getId(), actor.getName(), "운영 정책 · 권한 저장",
                    "상한 $" + costLimit + " · 월 $" + monthlyBudget
                            + " · MP4(요청자=" + (Boolean.TRUE.equals(safePerms.requester().downloadMp4()) ? "허용" : "제한")
                            + ", 검수자=" + (Boolean.TRUE.equals(safePerms.reviewer().downloadMp4()) ? "허용" : "제한") + ")");
        } else {
            jdbcTemplate.update(
                    "UPDATE system_policies SET cost_limit_usd = ?, monthly_budget_usd = ?, ai_watermark_enabled = ?, "
                            + "enforce_ai_watermark = ?, ai_watermark_text = ?, updated_by = ?, updated_at = NOW() WHERE id = 1",
                    costLimit, monthlyBudget, enabled, enforce, text, actor.getId());
            auditLogService.record(actor.getId(), actor.getName(), "운영 정책 저장",
                    "상한 $" + costLimit + " · 월 $" + monthlyBudget);
        }
        return get();
    }

    private RolePermissionsDto parseRolePermissions(String json) {
        if (json == null || json.isBlank()) {
            return RolePermissionsDto.defaults();
        }
        try {
            RolePermissionsDto parsed = objectMapper.readValue(json, RolePermissionsDto.class);
            return parsed == null ? RolePermissionsDto.defaults() : parsed.sanitize();
        } catch (Exception e) {
            log.warn("Failed to parse role_permissions_json; falling back to defaults: {}", e.getMessage());
            return RolePermissionsDto.defaults();
        }
    }
}
