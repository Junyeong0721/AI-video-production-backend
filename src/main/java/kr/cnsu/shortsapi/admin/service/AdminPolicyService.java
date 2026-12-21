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
 * S08 시스템 운영 정책 및 역할별 기능 권한 매트릭스 관리 서비스.
 *
 * <ul>
 *   <li>연결 화면/API: {@code AdminPolicyController} ({@code GET/PUT /api/v1/admin/policy}) 및 백엔드 전역 권한 검사({@link #hasPermission})</li>
 *   <li>연결 DB: {@code system_policies} 테이블의 단일 설정 레코드({@code id = 1}, JSONB 컬럼 {@code role_permissions_json} 포함)</li>
 *   <li>핵심 정책·보안 규칙:
 *     <ul>
 *       <li>요청당 비용 상한($2~$50) ≤ 월 전체 예산($20~$2,000) 불변식 검증</li>
 *       <li>AI 기본법 표기 강제({@code enforceAiWatermark})가 켜지면 표기({@code aiWatermarkEnabled})도 강제 활성화, 문구 필수</li>
 *       <li>역할별 기능 권한 수정 시 {@code SELECT ... FOR UPDATE} 행 잠금으로 동시 부분 업데이트 유실(Lost Update) 방지</li>
 *       <li>저장 직전 {@link RolePermissionsDto#sanitize()}로 관리자 잠금 및 비관리자 권한 상승을 차단하고 감사 로그 기록</li>
 *     </ul>
 *   </li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class AdminPolicyService {

    private static final Logger log = LoggerFactory.getLogger(AdminPolicyService.class);

    private final JdbcTemplate jdbcTemplate;
    private final AdminGuard adminGuard;
    private final AuditLogService auditLogService;
    private final ObjectMapper objectMapper;

    // ==========================================================================
    // 1. 정책 조회 및 역할별 기능 권한 판정
    // ==========================================================================

    /**
     * {@code system_policies (id = 1)}에서 현재 운영 정책과 정규화된 역할 권한 매트릭스를 조회합니다.
     */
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

    /**
     * 백엔드 서비스 계층에서 특정 역할({@code role})의 기능({@code feature}) 실행 권한을 검사합니다.
     *
     * <p>{@code ADMIN} 역할은 DB 조회 없이 즉시 {@code true}를 반환해 최고 관리자가 어떤 경우에도
     * 권한 테이블 오류로 잠기지 않도록 보장합니다.
     */
    @Transactional(readOnly = true)
    public boolean hasPermission(UserRole role, String feature) {
        if (role == null || feature == null) {
            return false;
        }
        // ADMIN은 항상 전 권한 허용(단락 평가로 불필요한 DB 왕복 및 관리자 잠금 방지)
        if (role == UserRole.ADMIN) {
            return true;
        }
        SystemPolicyDto policy = get();
        RolePermissionsDto perms = policy.rolePermissions() != null
                ? policy.rolePermissions()
                : RolePermissionsDto.defaults();
        return perms.allows(role, feature);
    }

    // ==========================================================================
    // 2. 운영 정책·권한 저장 (트랜잭션 + 동시성 행 잠금)
    // ==========================================================================

    /**
     * 운영 정책과 선택적으로 전달된 역할별 기능 권한을 검증·정규화해 저장하고 감사 로그를 남깁니다. (관리자 전용)
     */
    @Transactional
    public SystemPolicyDto update(Long actorId, SystemPolicyDto request) {
        User actor = adminGuard.requireActiveAdmin(actorId);

        // 금액은 USD 센트 단위(소수 둘째 자리)로 통일해 비교·저장 오차를 방지합니다.
        BigDecimal costLimit = request.costLimitUsd().setScale(2, RoundingMode.HALF_UP);
        BigDecimal monthlyBudget = request.monthlyBudgetUsd().setScale(2, RoundingMode.HALF_UP);
        if (costLimit.compareTo(monthlyBudget) > 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "COST_LIMIT_OVER_BUDGET",
                    "요청당 상한은 월 전체 예산보다 클 수 없습니다.");
        }
        // AI 표기 강제가 활성화되면 개별 표기 토글이 false로 들어와도 강제로 켭니다.
        boolean enforce = request.enforceAiWatermark();
        boolean enabled = enforce || request.aiWatermarkEnabled();
        // FFmpeg drawtext 오버레이 깨짐 및 제어 문자 삽입을 막기 위해 개행·ASCII 제어 문자를 공백으로 치환합니다.
        String text = request.aiWatermarkText()
                .replaceAll("[\\r\\n\\u0000-\\u001F\\u007F]+", " ")
                .trim();
        if (enabled && text.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "WATERMARK_TEXT_REQUIRED",
                    "AI 기본법 표기가 켜져 있을 때는 표기 문구를 반드시 입력해 주세요.");
        }

        if (request.rolePermissions() != null) {
            // 두 관리자가 동시에 부분 권한 패치를 저장할 때 직전 변경이 덮어쓰이지 않도록 id=1 행을 배타 잠금(FOR UPDATE)합니다.
            String currentPermsJson = jdbcTemplate.queryForObject(
                    "SELECT role_permissions_json::text FROM system_policies WHERE id = 1 FOR UPDATE",
                    String.class);
            RolePermissionsDto currentPerms = parseRolePermissions(currentPermsJson);
            // 누락 필드는 기존 DB 값과 병합(mergeOnto)한 뒤 RBAC 가드레일(sanitize)을 최종 적용합니다.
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
            // rolePermissions가 요청에 없으면 기존 JSONB 컬럼을 그대로 보존합니다(하위 호환·정책 단독 수정 지원).
            jdbcTemplate.update(
                    "UPDATE system_policies SET cost_limit_usd = ?, monthly_budget_usd = ?, ai_watermark_enabled = ?, "
                            + "enforce_ai_watermark = ?, ai_watermark_text = ?, updated_by = ?, updated_at = NOW() WHERE id = 1",
                    costLimit, monthlyBudget, enabled, enforce, text, actor.getId());
            auditLogService.record(actor.getId(), actor.getName(), "운영 정책 저장",
                    "상한 $" + costLimit + " · 월 $" + monthlyBudget);
        }
        return get();
    }

    // ==========================================================================
    // 3. 내부 JSON 파싱 헬퍼
    // ==========================================================================

    /**
     * DB의 {@code role_permissions_json} 문자열을 DTO로 역직렬화하고 {@link RolePermissionsDto#sanitize()}를 적용합니다.
     *
     * <p>DB 값이 비어 있거나 파싱에 실패하더라도 전체 서비스 장애로 번지지 않도록 안전한 기본값으로 폴백합니다.
     */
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
