package kr.cnsu.shortsapi.admin;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.support.ApiTestSupport;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

class AdminPolicyApiTests extends ApiTestSupport {

    @Test
    void anyLoggedInUserCanReadPolicy() throws Exception {
        mockMvc.perform(get("/api/v1/admin/policy").header("Authorization", bearer(createUser(UserRole.REQUESTER))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.costLimitUsd").isNumber())
                .andExpect(jsonPath("$.monthlyBudgetUsd").isNumber())
                .andExpect(jsonPath("$.aiWatermarkText").isString());
    }

    @Test
    void requesterCannotUpdatePolicy() throws Exception {
        mockMvc.perform(put("/api/v1/admin/policy").header("Authorization", bearer(createUser(UserRole.REQUESTER)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(10, 150, true, true, "AI 제작")))
                .andExpect(status().isForbidden());
    }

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

    @Test
    void validationRules() throws Exception {
        String admin = bearer(createUser(UserRole.ADMIN));

        mockMvc.perform(put("/api/v1/admin/policy").header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(60, 150, true, true, "AI")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        mockMvc.perform(put("/api/v1/admin/policy").header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(40, 30, true, true, "AI")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("COST_LIMIT_OVER_BUDGET"));

        mockMvc.perform(put("/api/v1/admin/policy").header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(10, 150, true, false, "   ")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("WATERMARK_TEXT_REQUIRED"));
    }

    private static String json(double cost, double budget, boolean enabled, boolean enforce, String text) {
        return "{\"costLimitUsd\":" + cost + ",\"monthlyBudgetUsd\":" + budget
                + ",\"aiWatermarkEnabled\":" + enabled + ",\"enforceAiWatermark\":" + enforce
                + ",\"aiWatermarkText\":\"" + text + "\"}";
    }
}
