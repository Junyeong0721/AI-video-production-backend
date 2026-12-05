package kr.cnsu.shortsapi.admin;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.support.ApiTestSupport;
import org.junit.jupiter.api.Test;

class AdminAuditLogApiTests extends ApiTestSupport {

    @Test
    void adminSearchesAuditLogsNewestFirst() throws Exception {
        String marker = "감사-" + UUID.randomUUID().toString().substring(0, 8);
        jdbcTemplate.update("INSERT INTO audit_logs (actor, action, target, created_at) VALUES ('관리자', '옛 작업', ?, NOW() - INTERVAL '1 hour')", marker);
        jdbcTemplate.update("INSERT INTO audit_logs (actor, action, target) VALUES ('관리자', '새 작업', ?)", marker);

        mockMvc.perform(get("/api/v1/admin/audit-logs").param("q", marker)
                        .header("Authorization", bearer(createUser(UserRole.ADMIN))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].action").value("새 작업"))
                .andExpect(jsonPath("$[1].action").value("옛 작업"))
                .andExpect(jsonPath("$[0].createdAt").isString());
    }

    @Test
    void pageAndSizeWork() throws Exception {
        String marker = "페이지-" + UUID.randomUUID().toString().substring(0, 8);
        for (int i = 0; i < 3; i++) {
            jdbcTemplate.update("INSERT INTO audit_logs (actor, action, target) VALUES ('관리자', '작업', ?)", marker);
        }

        mockMvc.perform(get("/api/v1/admin/audit-logs").param("q", marker).param("page", "1").param("size", "2")
                        .header("Authorization", bearer(createUser(UserRole.ADMIN))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1));
    }

    @Test
    void reviewerCannotReadAuditLogs() throws Exception {
        mockMvc.perform(get("/api/v1/admin/audit-logs").header("Authorization", bearer(createUser(UserRole.REVIEWER))))
                .andExpect(status().isForbidden());
    }
}
