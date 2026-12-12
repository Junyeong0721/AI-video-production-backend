package kr.cnsu.shortsapi.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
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
class AdminUserApiTests {

    private static final String PASSWORD = "Passw0rd!";

    @Autowired
    private WebApplicationContext webApplicationContext;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private JwtTokenService jwtTokenService;

    @Autowired
    private kr.cnsu.shortsapi.auth.service.TokenRevocationService tokenRevocationService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private MockMvc mockMvc;
    private User admin;
    private String adminToken;

    @BeforeEach
    void setUp() {
        this.mockMvc = MockMvcBuilders.webAppContextSetup(webApplicationContext)
                .apply(springSecurity())
                .build();
        this.admin = createUser(UserRole.ADMIN, UserStatus.ACTIVE);
        this.adminToken = bearer(admin);
    }

    @Test
    void nonAdminGets403() throws Exception {
        User requester = createUser(UserRole.REQUESTER, UserStatus.ACTIVE);

        mockMvc.perform(get("/api/v1/admin/users").header("Authorization", bearer(requester)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }

    @Test
    void listReturnsUsers() throws Exception {
        mockMvc.perform(get("/api/v1/admin/users").header("Authorization", adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.email == '" + admin.getEmail() + "')].role").value("ADMIN"));
    }

    @Test
    void createUserRequiresCampusEmailAndUniqueness() throws Exception {
        String email = "new-" + UUID.randomUUID().toString().substring(0, 8) + "@cnsu.ac.kr";

        mockMvc.perform(post("/api/v1/admin/users").header("Authorization", adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createJson("신규", email, "REQUESTER")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.email").value(email))
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.mustChangePassword").value(true));

        mockMvc.perform(post("/api/v1/admin/users").header("Authorization", adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createJson("중복", email.toUpperCase(), "REQUESTER")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("EMAIL_ALREADY_EXISTS"));

        mockMvc.perform(post("/api/v1/admin/users").header("Authorization", adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createJson("외부", "someone@gmail.com", "REQUESTER")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_EMAIL_DOMAIN"));
    }

    @Test
    void createdUsersGetDistinctOneTimePasswordsInsteadOfSharedDefault() throws Exception {
        String emailA = "new-a-" + UUID.randomUUID().toString().substring(0, 8) + "@cnsu.ac.kr";
        String emailB = "new-b-" + UUID.randomUUID().toString().substring(0, 8) + "@cnsu.ac.kr";

        String bodyA = mockMvc.perform(post("/api/v1/admin/users").header("Authorization", adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createJson("임시A", emailA, "REQUESTER")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.mustChangePassword").value(true))
                .andReturn().getResponse().getContentAsString();
        String bodyB = mockMvc.perform(post("/api/v1/admin/users").header("Authorization", adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createJson("임시B", emailB, "REQUESTER")))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();

        String pwA = JsonPath.read(bodyA, "$.tempPassword");
        String pwB = JsonPath.read(bodyB, "$.tempPassword");
        assertThat(pwA).matches("^Cnsu![A-Za-z2-9]{8}$");
        assertThat(pwB).matches("^Cnsu![A-Za-z2-9]{8}$");
        assertThat(pwA).isNotEqualTo(pwB);

        User createdA = userRepository.findByEmailIgnoreCase(emailA).orElseThrow();
        assertThat(passwordEncoder.matches(pwA, createdA.getPasswordHash())).isTrue();
        // 예전 공용 초기 비밀번호로는 더 이상 로그인할 수 없음
        assertThat(passwordEncoder.matches("cnsu2027!", createdA.getPasswordHash())).isFalse();
    }

    @Test
    void cannotChangeOwnRole() throws Exception {
        mockMvc.perform(patch("/api/v1/admin/users/" + admin.getId()).header("Authorization", adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"관리자\",\"dept\":\"입학홍보처\",\"role\":\"REVIEWER\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CANNOT_CHANGE_OWN_ROLE"));
    }

    @Test
    void updateUserProfileAndRole() throws Exception {
        User requester = createUser(UserRole.REQUESTER, UserStatus.ACTIVE);

        mockMvc.perform(patch("/api/v1/admin/users/" + requester.getId()).header("Authorization", adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"바뀐이름\",\"dept\":\"홍보전략팀\",\"role\":\"REVIEWER\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("바뀐이름"))
                .andExpect(jsonPath("$.role").value("REVIEWER"));
    }

    @Test
    void cannotDeactivateSelf() throws Exception {
        mockMvc.perform(patch("/api/v1/admin/users/" + admin.getId() + "/status")
                        .header("Authorization", adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"INACTIVE\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CANNOT_DEACTIVATE_SELF"));
    }

    @Test
    void deactivatedAdminTokenIsRejected() throws Exception {
        User otherAdmin = createUser(UserRole.ADMIN, UserStatus.ACTIVE);
        String otherToken = bearer(otherAdmin);

        mockMvc.perform(patch("/api/v1/admin/users/" + otherAdmin.getId() + "/status")
                        .header("Authorization", adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"INACTIVE\"}"))
                .andExpect(status().isOk());

        // 비활성화 즉시 기존 JWT가 폐기되어 관리자 API 호출이 401 UNAUTHORIZED로 차단되어야 함
        mockMvc.perform(get("/api/v1/admin/users").header("Authorization", otherToken))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void deactivateAndReactivateUser() throws Exception {
        User requester = createUser(UserRole.REQUESTER, UserStatus.ACTIVE);

        mockMvc.perform(patch("/api/v1/admin/users/" + requester.getId() + "/status")
                        .header("Authorization", adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"INACTIVE\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("INACTIVE"));

        mockMvc.perform(patch("/api/v1/admin/users/" + requester.getId() + "/status")
                        .header("Authorization", adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"LOCKED\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_STATUS"));

        mockMvc.perform(patch("/api/v1/admin/users/" + requester.getId() + "/status")
                        .header("Authorization", adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACTIVE\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"));
    }

    @Test
    void unlockLockedUser() throws Exception {
        User locked = createUser(UserRole.REQUESTER, UserStatus.LOCKED);

        mockMvc.perform(post("/api/v1/admin/users/" + locked.getId() + "/unlock")
                        .header("Authorization", adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.failedLoginCount").value(0));

        mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + locked.getEmail() + "\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isOk());
    }

    @Test
    void resetPasswordReturnsWorkingTempPasswordOnce() throws Exception {
        User locked = createUser(UserRole.REQUESTER, UserStatus.LOCKED);

        String body = mockMvc.perform(post("/api/v1/admin/users/" + locked.getId() + "/reset-password")
                        .header("Authorization", adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value(locked.getEmail()))
                .andReturn().getResponse().getContentAsString();
        String tempPassword = JsonPath.read(body, "$.tempPassword");
        assertThat(tempPassword).startsWith("Cnsu!").hasSize(13);

        mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + locked.getEmail() + "\",\"password\":\"" + tempPassword + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user.mustChangePassword").value(true))
                .andExpect(jsonPath("$.user.status").value("ACTIVE"));

        Integer audits = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM audit_logs WHERE action = '임시 비밀번호 발급' AND target LIKE ?",
                Integer.class, "%" + locked.getEmail() + "%");
        assertThat(audits).isEqualTo(1);
    }

    @Test
    void unknownUserIs404() throws Exception {
        mockMvc.perform(post("/api/v1/admin/users/999999999/unlock").header("Authorization", adminToken))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("USER_NOT_FOUND"));
    }

    @Test
    void cannotResetOwnPassword() throws Exception {
        mockMvc.perform(post("/api/v1/admin/users/" + admin.getId() + "/reset-password")
                        .header("Authorization", adminToken))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CANNOT_RESET_OWN_PASSWORD"));
    }

    @Test
    void invalidPathParamAndUnknownPathReturnJsonErrors() throws Exception {
        mockMvc.perform(post("/api/v1/admin/users/not-a-number/unlock").header("Authorization", adminToken))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));

        mockMvc.perform(get("/api/v1/non-existent-endpoint").header("Authorization", adminToken))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
    }

    @Test
    void resetPasswordRevocationSurvivesServerRestart() throws Exception {
        User victim = createUser(UserRole.REQUESTER, UserStatus.ACTIVE);
        String stolenToken = bearer(victim);

        mockMvc.perform(post("/api/v1/admin/users/" + victim.getId() + "/reset-password")
                        .header("Authorization", adminToken))
                .andExpect(status().isOk());

        // 서버 재시작 직후처럼 메모리 캐시를 비워도 DB에 저장된 기준 시각으로 계속 차단
        tokenRevocationService.clearInMemoryCache();
        mockMvc.perform(get("/api/v1/auth/me").header("Authorization", stolenToken))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        // 기준 시각 이후 새로 발급된 토큰은 정상
        mockMvc.perform(get("/api/v1/auth/me").header("Authorization", bearer(victim)))
                .andExpect(status().isOk());
    }

    @Test
    void resetPasswordRevokesPreResetTokensEvenAfterUserChangesPassword() throws Exception {
        User victim = createUser(UserRole.REQUESTER, UserStatus.ACTIVE);
        String stolenToken = bearer(victim);

        mockMvc.perform(get("/api/v1/auth/me").header("Authorization", stolenToken))
                .andExpect(status().isOk());

        String resetBody = mockMvc.perform(post("/api/v1/admin/users/" + victim.getId() + "/reset-password")
                        .header("Authorization", adminToken))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String tempPassword = JsonPath.read(resetBody, "$.tempPassword");

        // 초기화 즉시 기존 탈취 토큰 차단
        mockMvc.perform(get("/api/v1/auth/me").header("Authorization", stolenToken))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        // 임시 비밀번호 로그인 후 비밀번호를 변경해 mustChangePassword=false가 되어도 구 토큰은 계속 차단
        String loginBody = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + victim.getEmail() + "\",\"password\":\"" + tempPassword + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String freshToken = "Bearer " + JsonPath.read(loginBody, "$.accessToken");

        mockMvc.perform(post("/api/v1/auth/change-password")
                        .header("Authorization", freshToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"currentPassword\":\"" + tempPassword + "\",\"newPassword\":\"Recovered1!\"}"))
                .andExpect(status().isNoContent());

        mockMvc.perform(get("/api/v1/auth/me").header("Authorization", freshToken))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/auth/me").header("Authorization", stolenToken))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        // 120자 초과 이메일은 DB 예외(409)가 아닌 400 VALIDATION_FAILED 반환
        String tooLongEmail = "a".repeat(115) + "@cnsu.ac.kr";
        mockMvc.perform(post("/api/v1/admin/users").header("Authorization", adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createJson("긴이메일", tooLongEmail, "REQUESTER")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    @Test
    void deactivateRevokesExistingTokenEvenAfterReactivation() throws Exception {
        User target = createUser(UserRole.REQUESTER, UserStatus.ACTIVE);
        String oldToken = bearer(target);

        mockMvc.perform(get("/api/v1/auth/me").header("Authorization", oldToken))
                .andExpect(status().isOk());

        mockMvc.perform(patch("/api/v1/admin/users/" + target.getId() + "/status")
                        .header("Authorization", adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"INACTIVE\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("INACTIVE"));

        mockMvc.perform(patch("/api/v1/admin/users/" + target.getId() + "/status")
                        .header("Authorization", adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACTIVE\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"));

        // 비활성화 시점 이전에 발급된 기존 JWT는 재활성화 후에도 계속 차단되어야 함
        mockMvc.perform(get("/api/v1/auth/me").header("Authorization", oldToken))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    private User createUser(UserRole role, UserStatus status) {
        return userRepository.saveAndFlush(User.create(
                "테스트", "입학홍보처", "admin-test-" + UUID.randomUUID() + "@cnsu.ac.kr",
                passwordEncoder.encode(PASSWORD), role, status, false));
    }

    private String bearer(User user) {
        return "Bearer " + jwtTokenService.issue(user, false);
    }

    private static String createJson(String name, String email, String role) {
        return "{\"name\":\"" + name + "\",\"dept\":\"입학홍보처\",\"email\":\"" + email + "\",\"role\":\"" + role + "\"}";
    }
}
