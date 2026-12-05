package kr.cnsu.shortsapi.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.util.UUID;
import kr.cnsu.shortsapi.auth.service.JwtTokenService;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.common.enums.UserStatus;
import kr.cnsu.shortsapi.user.entity.User;
import kr.cnsu.shortsapi.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.WebApplicationContext;

@SpringBootTest
@Transactional
class AdminScheduleApiTests {

    @Autowired
    private WebApplicationContext webApplicationContext;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private JwtTokenService jwtTokenService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private MockMvc mockMvc;
    private String adminToken;
    private String requesterToken;

    @BeforeEach
    void setUp() {
        this.mockMvc = MockMvcBuilders.webAppContextSetup(webApplicationContext)
                .apply(springSecurity())
                .build();
        this.adminToken = bearer(createUser(UserRole.ADMIN));
        this.requesterToken = bearer(createUser(UserRole.REQUESTER));
    }

    @Test
    void anyLoggedInUserCanListSchedules() throws Exception {
        mockMvc.perform(get("/api/v1/admin/schedules").header("Authorization", requesterToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.name == '2027 수시 1차 원서접수')].baseDate").value("2026-12-10"));
    }

    @Test
    void listWithoutLoginIs401() throws Exception {
        mockMvc.perform(get("/api/v1/admin/schedules"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void nonAdminCannotCreate() throws Exception {
        mockMvc.perform(post("/api/v1/admin/schedules").header("Authorization", requesterToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json("새 일정", "2027-03-01")))
                .andExpect(status().isForbidden());
    }

    @Test
    void adminCanCreateUpdateDelete() throws Exception {
        String body = mockMvc.perform(post("/api/v1/admin/schedules").header("Authorization", adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json("  2027 추가모집  ", "2027-02-20")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.name").value("2027 추가모집"))
                .andExpect(jsonPath("$.baseDate").value("2027-02-20"))
                .andReturn().getResponse().getContentAsString();
        Integer id = JsonPath.read(body, "$.id");

        mockMvc.perform(put("/api/v1/admin/schedules/" + id).header("Authorization", adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json("2027 추가모집(변경)", "2027-02-25")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.baseDate").value("2027-02-25"));

        mockMvc.perform(delete("/api/v1/admin/schedules/" + id).header("Authorization", adminToken))
                .andExpect(status().isNoContent());

        Integer audits = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM audit_logs WHERE action LIKE '입시 일정%' AND target LIKE '2027 추가모집%'",
                Integer.class);
        assertThat(audits).isEqualTo(3);
    }

    @Test
    void invalidDateIs400() throws Exception {
        mockMvc.perform(post("/api/v1/admin/schedules").header("Authorization", adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json("잘못된 날짜", "2027/02/30")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_DATE"));
    }

    @Test
    void scheduleWithTriggerCannotBeDeleted() throws Exception {
        Long scheduleId = jdbcTemplate.queryForObject(
                "INSERT INTO admission_schedules (name, base_date) VALUES ('규칙 연결 일정', DATE '2027-01-30') RETURNING id",
                Long.class);
        jdbcTemplate.update("INSERT INTO auto_triggers (name, schedule_id) VALUES ('D-7 자동 생성', ?)", scheduleId);

        mockMvc.perform(delete("/api/v1/admin/schedules/" + scheduleId).header("Authorization", adminToken))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SCHEDULE_HAS_TRIGGERS"));
    }

    @Test
    void unknownScheduleIs404() throws Exception {
        mockMvc.perform(put("/api/v1/admin/schedules/999999999").header("Authorization", adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json("없는 일정", "2027-01-01")))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SCHEDULE_NOT_FOUND"));
    }

    private User createUser(UserRole role) {
        return userRepository.saveAndFlush(User.create(
                "테스트", "입학홍보처", "schedule-test-" + UUID.randomUUID() + "@cnsu.ac.kr",
                passwordEncoder.encode("Passw0rd!"), role, UserStatus.ACTIVE, false));
    }

    private String bearer(User user) {
        return "Bearer " + jwtTokenService.issue(user, false);
    }

    private static String json(String name, String baseDate) {
        return "{\"name\":\"" + name + "\",\"baseDate\":\"" + baseDate + "\"}";
    }
}
