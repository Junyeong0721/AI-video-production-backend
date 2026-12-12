package kr.cnsu.shortsapi.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.util.UUID;
import kr.cnsu.shortsapi.auth.service.AuthService;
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
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.WebApplicationContext;

@SpringBootTest
@Transactional
class AuthApiTests {

    private static final String PASSWORD = "Passw0rd!";

    @Autowired
    private WebApplicationContext webApplicationContext;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private jakarta.persistence.EntityManager entityManager;

    @Autowired
    private kr.cnsu.shortsapi.auth.service.TokenRevocationService tokenRevocationService;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        this.mockMvc = MockMvcBuilders.webAppContextSetup(webApplicationContext)
                .apply(springSecurity())
                .build();
    }

    @Test
    void loginReturnsUserAndTokenAndMeUsesThatToken() throws Exception {
        User user = createUser(UserRole.ADMIN, UserStatus.ACTIVE);

        String body = login(user.getEmail(), PASSWORD)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user.email").value(user.getEmail()))
                .andExpect(jsonPath("$.user.role").value("ADMIN"))
                .andExpect(jsonPath("$.user.failedLoginCount").value(0))
                .andExpect(jsonPath("$.user.mustChangePassword").value(false))
                .andExpect(jsonPath("$.accessToken").isNotEmpty())
                .andReturn().getResponse().getContentAsString();
        String token = JsonPath.read(body, "$.accessToken");

        mockMvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(user.getId()))
                .andExpect(jsonPath("$.name").value(user.getName()))
                .andExpect(jsonPath("$.lastLoginAt").isNotEmpty());
    }

    @Test
    void emailIsCaseInsensitive() throws Exception {
        User user = createUser(UserRole.REQUESTER, UserStatus.ACTIVE);

        login(user.getEmail().toUpperCase(), PASSWORD)
                .andExpect(status().isOk());
    }

    @Test
    void unknownEmailAndWrongPasswordGetTheSameAnswer() throws Exception {
        User user = createUser(UserRole.REQUESTER, UserStatus.ACTIVE);

        login("nobody-" + UUID.randomUUID() + "@cnsu.ac.kr", PASSWORD)
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));

        login(user.getEmail(), "wrong-password1")
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));
    }

    @Test
    void fiveWrongPasswordsLockTheAccount() throws Exception {
        User user = createUser(UserRole.REQUESTER, UserStatus.ACTIVE);

        for (int i = 1; i < AuthService.MAX_FAILED_ATTEMPTS; i++) {
            login(user.getEmail(), "wrong-password1").andExpect(status().isUnauthorized());
        }
        login(user.getEmail(), "wrong-password1")
                .andExpect(status().isLocked())
                .andExpect(jsonPath("$.code").value("ACCOUNT_LOCKED"));

        // 잠긴 뒤에는 맞는 비밀번호도 거절
        login(user.getEmail(), PASSWORD)
                .andExpect(status().isLocked())
                .andExpect(jsonPath("$.code").value("ACCOUNT_LOCKED"));

        User reloaded = userRepository.findById(user.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(UserStatus.LOCKED);
        assertThat(reloaded.getFailedLoginCount()).isEqualTo(AuthService.MAX_FAILED_ATTEMPTS);
    }

    @Test
    void autoLockFromFailedLoginsExpiresButAdminLockStays() throws Exception {
        User user = createUser(UserRole.REQUESTER, UserStatus.ACTIVE);
        for (int i = 0; i < AuthService.MAX_FAILED_ATTEMPTS; i++) {
            loginFrom(user.getEmail(), "wrong-password1");
        }
        User locked = userRepository.findById(user.getId()).orElseThrow();
        assertThat(locked.getStatus()).isEqualTo(UserStatus.LOCKED);
        assertThat(locked.getLockedUntil()).isNotNull();

        // 잠금 시간이 남아 있으면 남은 시간을 안내하며 거절
        loginFrom(user.getEmail(), PASSWORD)
                .andExpect(status().isLocked())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("분 뒤")));

        // 잠금 시간이 지나면 다음 로그인 때 자동으로 풀리고 실패 횟수도 초기화
        jdbcTemplate.update("UPDATE users SET locked_until = NOW() - INTERVAL '1 minute' WHERE id = ?", user.getId());
        userRepository.flush();
        entityManager.clear();
        loginFrom(user.getEmail(), PASSWORD).andExpect(status().isOk());
        User released = userRepository.findById(user.getId()).orElseThrow();
        assertThat(released.getStatus()).isEqualTo(UserStatus.ACTIVE);
        assertThat(released.getFailedLoginCount()).isZero();
        assertThat(released.getLockedUntil()).isNull();

        // 관리자가 직접 잠근 계정(locked_until 없음)은 시간이 지나도 자동으로 풀리지 않음
        User adminLocked = createUser(UserRole.REQUESTER, UserStatus.LOCKED);
        loginFrom(adminLocked.getEmail(), PASSWORD)
                .andExpect(status().isLocked())
                .andExpect(jsonPath("$.code").value("ACCOUNT_LOCKED"));
    }

    @Test
    void successfulLoginResetsFailedCount() throws Exception {
        User user = createUser(UserRole.REQUESTER, UserStatus.ACTIVE);
        login(user.getEmail(), "wrong-password1").andExpect(status().isUnauthorized());
        login(user.getEmail(), "wrong-password1").andExpect(status().isUnauthorized());

        login(user.getEmail(), PASSWORD)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user.failedLoginCount").value(0));
    }

    @Test
    void inactiveAccountCannotLogIn() throws Exception {
        User user = createUser(UserRole.REQUESTER, UserStatus.INACTIVE);

        login(user.getEmail(), PASSWORD)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACCOUNT_INACTIVE"));
    }

    @Test
    void loginStillWorksWhenAnExpiredTokenIsAttached() throws Exception {
        User user = createUser(UserRole.REQUESTER, UserStatus.ACTIVE);

        mockMvc.perform(post("/api/v1/auth/login")
                        .header("Authorization", "Bearer not-a-valid-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginJson(user.getEmail(), PASSWORD)))
                .andExpect(status().isOk());
    }

    @Test
    void meWithoutOrWithBadTokenIs401() throws Exception {
        mockMvc.perform(get("/api/v1/auth/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        mockMvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer not-a-valid-token"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void changePasswordClearsMustChangeFlag() throws Exception {
        User user = userRepository.saveAndFlush(User.create(
                "비번변경", "입학홍보처", uniqueEmail(), passwordEncoder.encode(PASSWORD),
                UserRole.REQUESTER, UserStatus.ACTIVE, true));
        String token = tokenFor(user.getEmail(), PASSWORD);

        mockMvc.perform(post("/api/v1/auth/change-password")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"currentPassword\":\"wrong-pass1\",\"newPassword\":\"NewPassw0rd!\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_CURRENT_PASSWORD"));

        mockMvc.perform(post("/api/v1/auth/change-password")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"currentPassword\":\"" + PASSWORD + "\",\"newPassword\":\"onlyletters\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("WEAK_PASSWORD"));

        // mustChangePassword=true 상태에서는 일반 API 호출이 차단되고 /me·/change-password만 허용
        mockMvc.perform(get("/api/v1/notifications").header("Authorization", "Bearer " + token))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("PASSWORD_CHANGE_REQUIRED"));

        // 공백 포함 비밀번호는 거절, 언더스코어(_) 등 일반 특수문자는 허용
        mockMvc.perform(post("/api/v1/auth/change-password")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"currentPassword\":\"" + PASSWORD + "\",\"newPassword\":\"Bad Pass1!\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("WEAK_PASSWORD"));

        mockMvc.perform(post("/api/v1/auth/change-password")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"currentPassword\":\"" + PASSWORD + "\",\"newPassword\":\"NewPass_word\"}"))
                .andExpect(status().isNoContent());

        mockMvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mustChangePassword").value(false));

        mockMvc.perform(get("/api/v1/notifications").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());

        login(user.getEmail(), "NewPass_word").andExpect(status().isOk());
    }

    @Test
    void passwordResetRequestNotifiesAdminsOnlyForRealAccounts() throws Exception {
        User user = createUser(UserRole.REQUESTER, UserStatus.LOCKED);
        Integer before = countResetNotifications();

        mockMvc.perform(post("/api/v1/auth/password-reset-request")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + user.getEmail() + "\"}"))
                .andExpect(status().isNoContent());
        // 동일 이메일 연속 요청은 15분 쿨다운으로 관리자 알림 중복 발송 차단
        mockMvc.perform(post("/api/v1/auth/password-reset-request")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + user.getEmail() + "\"}"))
                .andExpect(status().isNoContent());
        mockMvc.perform(post("/api/v1/auth/password-reset-request")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"nobody-" + UUID.randomUUID() + "@cnsu.ac.kr\"}"))
                .andExpect(status().isNoContent());

        assertThat(countResetNotifications()).isEqualTo(before + 1);
    }

    @Test
    void logoutIsAlwaysNoContentAndRevokesIssuedToken() throws Exception {
        mockMvc.perform(post("/api/v1/auth/logout").header("Authorization", "Bearer expired-token"))
                .andExpect(status().isNoContent());

        User user = createUser(UserRole.REQUESTER, UserStatus.ACTIVE);
        String token = tokenFor(user.getEmail(), PASSWORD);

        mockMvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/v1/auth/logout").header("Authorization", "Bearer " + token))
                .andExpect(status().isNoContent());

        mockMvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void changePasswordRevokesOtherPreChangeSessionsWhileKeepingCurrentToken() throws Exception {
        User user = createUser(UserRole.REQUESTER, UserStatus.ACTIVE);
        String stolenToken = tokenFor(user.getEmail(), PASSWORD);
        String currentToken = tokenFor(user.getEmail(), PASSWORD);

        mockMvc.perform(post("/api/v1/auth/change-password")
                        .header("Authorization", "Bearer " + currentToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"currentPassword\":\"" + PASSWORD + "\",\"newPassword\":\"Secur3Pass!\"}"))
                .andExpect(status().isNoContent());

        // 변경을 수행한 현재 세션은 유지되고, 변경 전에 발급된 타 세션 토큰은 즉시 폐기
        mockMvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + currentToken))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + stolenToken))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void changePasswordRevocationSurvivesServerRestartAndKeepsCurrentSession() throws Exception {
        User user = createUser(UserRole.REQUESTER, UserStatus.ACTIVE);
        String stolenToken = tokenForFrom(user.getEmail(), PASSWORD);
        String currentToken = tokenForFrom(user.getEmail(), PASSWORD);

        mockMvc.perform(post("/api/v1/auth/change-password")
                        .header("Authorization", "Bearer " + currentToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"currentPassword\":\"" + PASSWORD + "\",\"newPassword\":\"Secur3Pass!\"}"))
                .andExpect(status().isNoContent());

        // 서버 재시작 직후처럼 메모리 캐시를 비워도: 바꾼 세션은 유지, 이전 세션은 계속 차단
        tokenRevocationService.clearInMemoryCache();
        mockMvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + currentToken))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + stolenToken))
                .andExpect(status().isUnauthorized());
    }

    private ResultActions login(String email, String password) throws Exception {
        return mockMvc.perform(post("/api/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content(loginJson(email, password)));
    }

    /** 다른 테스트의 로그인 횟수 제한(IP당 분당 30회)과 섞이지 않도록 별도 IP에서 로그인 */
    private ResultActions loginFrom(String email, String password) throws Exception {
        return mockMvc.perform(post("/api/v1/auth/login")
                .with(req -> {
                    req.setRemoteAddr("192.0.2.150");
                    return req;
                })
                .contentType(MediaType.APPLICATION_JSON)
                .content(loginJson(email, password)));
    }

    private String tokenForFrom(String email, String password) throws Exception {
        String body = loginFrom(email, password)
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.accessToken");
    }

    private String tokenFor(String email, String password) throws Exception {
        String body = login(email, password)
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.accessToken");
    }

    private static String loginJson(String email, String password) {
        return "{\"email\":\"" + email + "\",\"password\":\"" + password + "\",\"remember\":false}";
    }

    private User createUser(UserRole role, UserStatus status) {
        return userRepository.saveAndFlush(User.create(
                "테스트", "입학홍보처", uniqueEmail(), passwordEncoder.encode(PASSWORD),
                role, status, false));
    }

    private static String uniqueEmail() {
        return "test-" + UUID.randomUUID() + "@cnsu.ac.kr";
    }

    private Integer countResetNotifications() {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM notifications WHERE message LIKE '[비밀번호 초기화 요청]%'",
                Integer.class);
    }
}
