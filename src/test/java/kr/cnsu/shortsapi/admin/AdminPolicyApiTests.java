package kr.cnsu.shortsapi.admin;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.support.ApiTestSupport;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

/**
 * 시스템 운영 정책 API({@code GET/PUT /api/v1/admin/policy}) 통합 테스트.
 *
 * <p>비용 상한, 월간 예산, AI 워터마크 강제 여부 등 전역 운영 정책({@code system_policies})의
 * 권한 경계 및 입력값 검증 규칙을 확인한다:
 * <ul>
 *   <li>조회({@code GET}): 로그인한 모든 역할({@code REQUESTER} 포함) 허용 — 요청 작성 UI에서 예산/워터마크 표시용</li>
 *   <li>수정({@code PUT}): 관리자({@code ADMIN}) 전용, 비관리자 403 차단</li>
 *   <li>정규화/검증: 워터마크 강제 시 자동 활성화, 문구 공백 제거, 비용 상한·예산 관계 및 필수 문구 검증</li>
 * </ul>
 */
class AdminPolicyApiTests extends ApiTestSupport {

    /**
     * 일반 요청자({@code REQUESTER})도 현재 운영 정책(건당 비용 상한, 월 예산, 워터마크 문구)을 조회할 수 있는지 검증한다.
     */
    @Test
    void anyLoggedInUserCanReadPolicy() throws Exception {
        mockMvc.perform(get("/api/v1/admin/policy").header("Authorization", bearer(createUser(UserRole.REQUESTER))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.costLimitUsd").isNumber())
                .andExpect(jsonPath("$.monthlyBudgetUsd").isNumber())
                .andExpect(jsonPath("$.aiWatermarkText").isString());
    }

    /**
     * 비관리자({@code REQUESTER})가 운영 정책 수정을 시도하면 {@code 403 Forbidden}으로 거부되는지 검증한다.
     */
    @Test
    void requesterCannotUpdatePolicy() throws Exception {
        mockMvc.perform(put("/api/v1/admin/policy").header("Authorization", bearer(createUser(UserRole.REQUESTER)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(10, 150, true, true, "AI 제작")))
                .andExpect(status().isForbidden());
    }

    /**
     * 관리자가 {@code enforceAiWatermark=true}로 정책을 저장하면 {@code aiWatermarkEnabled=false}로 보내더라도
     * 서버가 워터마크 활성화를 강제({@code true})하고 문구 앞뒤 공백을 정리해 저장하는지 검증한다.
     */
    @Test
    void adminUpdatesPolicyAndEnforceTurnsWatermarkOn() throws Exception {
        String admin = bearer(createUser(UserRole.ADMIN));

        mockMvc.perform(put("/api/v1/admin/policy").header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(12.5, 300, false, true, "  AI로 만든 영상입니다  ")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.costLimitUsd").value(12.5))
                .andExpect(jsonPath("$.monthlyBudgetUsd").value(300.0))
                .andExpect(jsonPath("$.aiWatermarkEnabled").value(true))
                .andExpect(jsonPath("$.aiWatermarkText").value("AI로 만든 영상입니다"));
    }

    /**
     * 운영 정책 수정 시 3가지 비즈니스·유효성 제약을 검증한다:
     * 1) 건당 비용 상한이 DTO 허용 최대치 초과 -> {@code VALIDATION_FAILED}
     * 2) 건당 비용 상한이 월 예산보다 큼 -> {@code COST_LIMIT_OVER_BUDGET}
     * 3) 워터마크가 켜진 상태에서 문구가 공백뿐임 -> {@code WATERMARK_TEXT_REQUIRED}
     */
    @Test
    void validationRules() throws Exception {
        String admin = bearer(createUser(UserRole.ADMIN));

        // 1) 건당 비용 상한 허용 범위 초과 (Bean Validation)
        mockMvc.perform(put("/api/v1/admin/policy").header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(60, 150, true, true, "AI")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        // 2) 건당 비용 상한(40) > 월간 예산(30) 역전 불가
        mockMvc.perform(put("/api/v1/admin/policy").header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(40, 30, true, true, "AI")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("COST_LIMIT_OVER_BUDGET"));

        // 3) 워터마크 사용 시 공백만 있는 문구 불가
        mockMvc.perform(put("/api/v1/admin/policy").header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(10, 150, true, false, "   ")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("WATERMARK_TEXT_REQUIRED"));
    }

    /** 운영 정책 수정 요청 본문 JSON 문자열을 조립하는 테스트 헬퍼. */
    private static String json(double cost, double budget, boolean enabled, boolean enforce, String text) {
        return "{\"costLimitUsd\":" + cost + ",\"monthlyBudgetUsd\":" + budget
                + ",\"aiWatermarkEnabled\":" + enabled + ",\"enforceAiWatermark\":" + enforce
                + ",\"aiWatermarkText\":\"" + text + "\"}";
    }
}
