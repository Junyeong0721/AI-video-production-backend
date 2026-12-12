package kr.cnsu.shortsapi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

@SpringBootTest(properties = {
        "app.scheduler.enabled=false",
        "app.ai.mode=stub",
        "app.ai.llm.mode=stub",
        "app.storage.local-dir=${java.io.tmpdir}/cnsu-shortsapi-test-uploads"
})
class ShortsapiApplicationTests {

    private static final List<String> EXPECTED_TABLES = List.of(
            "users",
            "system_policies",
            "admission_schedules",
            "auto_triggers",
            "content_requests",
            "request_documents",
            "request_assets",
            "request_proposals",
            "proposal_scenes",
            "pipeline_jobs",
            "job_steps",
            "job_cut_tasks",
            "video_versions",
            "reviews",
            "publications",
            "notifications",
            "audit_logs"
    );

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private WebApplicationContext webApplicationContext;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        this.mockMvc = MockMvcBuilders.webAppContextSetup(webApplicationContext)
                .apply(springSecurity())
                .build();
    }

    @Test
    void flywayAppliesAll17TablesAndDefaultSeeds() {
        List<String> actualTables = jdbcTemplate.queryForList(
                "SELECT table_name FROM information_schema.tables "
                        + "WHERE table_schema = 'public' AND table_type = 'BASE TABLE'",
                String.class
        );
        assertThat(actualTables).containsAll(EXPECTED_TABLES);

        Integer policyCount = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM system_policies", Integer.class);
        Integer scheduleCount = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM admission_schedules", Integer.class);
        assertThat(policyCount).isEqualTo(1);
        assertThat(scheduleCount).isEqualTo(4);
    }

    @Test
    void healthEndpointIsPublicAndProtectedEndpointReturnsJson401() throws Exception {
        mockMvc.perform(get("/api/v1/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(jsonPath("$.service").value("shortsapi"));

        mockMvc.perform(get("/api/v1/requests"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }
}
