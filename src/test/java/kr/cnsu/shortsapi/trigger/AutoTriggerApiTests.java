package kr.cnsu.shortsapi.trigger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.support.ApiTestSupport;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

class AutoTriggerApiTests extends ApiTestSupport {

    @Test
    void adminCreatesUpdatesTogglesAndDeletesTrigger() throws Exception {
        String admin = bearer(createUser(UserRole.ADMIN));
        Long scheduleId = anySchedule();

        String body = mockMvc.perform(post("/api/v1/triggers").header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json("수시 1차 D-7", scheduleId, 7, 20)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.scheduleId").value(scheduleId))
                .andExpect(jsonPath("$.durationSec").value(20))
                .andExpect(jsonPath("$.active").value(true))
                .andExpect(jsonPath("$.lastTriggeredAt").doesNotExist())
                .andReturn().getResponse().getContentAsString();
        Integer id = JsonPath.read(body, "$.id");

        mockMvc.perform(put("/api/v1/triggers/" + id).header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json("수시 1차 D-3", scheduleId, 3, 30)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.offsetDays").value(3))
                .andExpect(jsonPath("$.durationSec").value(30));

        mockMvc.perform(patch("/api/v1/triggers/" + id + "/toggle").header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"active\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(false));

        mockMvc.perform(get("/api/v1/triggers").header("Authorization", admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(id));

        mockMvc.perform(delete("/api/v1/triggers/" + id).header("Authorization", admin))
                .andExpect(status().isNoContent());

        Integer audits = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM audit_logs WHERE action LIKE '자동 생성 규칙%' AND target LIKE '수시 1차 D-%'",
                Integer.class);
        assertThat(audits).isGreaterThanOrEqualTo(4);
    }

    @Test
    void validation() throws Exception {
        String admin = bearer(createUser(UserRole.ADMIN));

        mockMvc.perform(post("/api/v1/triggers").header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json("길이 오류", anySchedule(), 7, 25)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_DURATION"));

        mockMvc.perform(post("/api/v1/triggers").header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json("일정 없음", 999999999L, 7, 20)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SCHEDULE_NOT_FOUND"));

        mockMvc.perform(post("/api/v1/triggers").header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json("D-100", anySchedule(), 100, 20)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    @Test
    void nonAdminCannotUseTriggers() throws Exception {
        mockMvc.perform(get("/api/v1/triggers").header("Authorization", bearer(createUser(UserRole.REQUESTER))))
                .andExpect(status().isForbidden());
    }

    @Test
    void unknownTriggerIs404() throws Exception {
        mockMvc.perform(delete("/api/v1/triggers/999999999").header("Authorization", bearer(createUser(UserRole.ADMIN))))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("TRIGGER_NOT_FOUND"));
    }

    private Long anySchedule() {
        return jdbcTemplate.queryForObject(
                "INSERT INTO admission_schedules (name, base_date) VALUES ('테스트 일정', DATE '2027-03-01') RETURNING id",
                Long.class);
    }

    private static String json(String name, Long scheduleId, int offsetDays, int durationSec) {
        return "{\"name\":\"" + name + "\",\"scheduleId\":" + scheduleId + ",\"offsetDays\":" + offsetDays
                + ",\"durationSec\":" + durationSec + ",\"ttsVoice\":\"ko_female_bright\",\"active\":true}";
    }
}
