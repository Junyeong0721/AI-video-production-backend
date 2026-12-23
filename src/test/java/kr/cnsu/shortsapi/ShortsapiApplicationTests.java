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

/**
 * Spring Boot 애플리케이션 기동, Flyway DB 마이그레이션 무결성, 기본 시드 데이터 및
 * Spring Security 공개/보호 API 경계를 검증하는 최상위 스모크 테스트.
 *
 * <p>연결 구성요소:
 * <ul>
 *   <li>Flyway 스키마 마이그레이션 및 PostgreSQL {@code public} 스키마 핵심 17개 테이블</li>
 *   <li>초기 시드 데이터({@code system_policies} 1건, {@code admission_schedules} 4건)</li>
 *   <li>{@code SecurityConfig} 인증 필터 체인 및 {@code GET /api/v1/health} 공개 헬스체크</li>
 * </ul>
 */
@SpringBootTest(properties = {
        "app.scheduler.enabled=false",
        "app.ai.mode=stub",
        "app.ai.llm.mode=stub",
        "app.storage.local-dir=${java.io.tmpdir}/cnsu-shortsapi-test-uploads"
})
class ShortsapiApplicationTests {

    /** Flyway 초기 마이그레이션 완료 시 PostgreSQL {@code public} 스키마에 반드시 존재해야 하는 핵심 테이블 목록 */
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
            "campus_media_assets",
            "notifications",
            "audit_logs"
    );

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private WebApplicationContext webApplicationContext;

    private MockMvc mockMvc;

    /**
     * 각 테스트 실행 전 Spring Security 필터 체인이 적용된 {@link MockMvc} 인스턴스를 초기화한다.
     */
    @BeforeEach
    void setUp() {
        this.mockMvc = MockMvcBuilders.webAppContextSetup(webApplicationContext)
                .apply(springSecurity())
                .build();
    }

    /**
     * 방어 대상 장애 모드: 마이그레이션 스크립트 누락이나 시드 SQL 오류로 필수 테이블 또는
     * 기본 시스템 정책(1건)·입시 일정(4건)이 비어 기동 직후 서비스가 오작동하는 상황을 조기 감지한다.
     */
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

    /**
     * 방어 대상 보안/운영 결함: 로드밸런서·모니터링용 {@code /api/v1/health} 엔드포인트가 인증으로 막히거나,
     * 반대로 보호된 API({@code /api/v1/requests})가 비인증 접근을 허용하거나 HTML 로그인 페이지로 리다이렉트하지 않고
     * 일관된 JSON 401({@code UNAUTHORIZED})을 반환하는지 검증한다.
     */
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
