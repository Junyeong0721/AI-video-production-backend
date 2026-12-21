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

/**
 * 인증·세션 API({@code /api/v1/auth}) 통합 테스트.
 *
 * <p>대상 엔드포인트:
 * {@code POST /api/v1/auth/login}, {@code GET /api/v1/auth/me},
 * {@code POST /api/v1/auth/change-password}, {@code POST /api/v1/auth/password-reset-request},
 * {@code POST /api/v1/auth/logout}
 *
 * <p>핵심 보안 및 비즈니스 규칙 검증 항목:
 * <ul>
 *   <li>로그인 인증: 대소문자 무시 이메일, 계정 열거 방지(미존재/오류 동일 에러), 성공 시 실패 횟수 초기화</li>
 *   <li>계정 잠금/비활성: 5회 실패 시 자동 잠금 및 만료 후 자동 해제(관리자 수동 잠금은 유지), 비활성 계정 403 차단</li>
 *   <li>초기 비밀번호 강제 변경: {@code mustChangePassword=true} 상태에서는 일반 API 403 차단 및 비밀번호 복잡도 검증</li>
 *   <li>세션 폐기 보안: 로그아웃·비밀번호 변경 시 타 세션 JWT 즉시 무효화(DB 영속화로 서버 재시작 후에도 유지)</li>
 * </ul>
 */
@SpringBootTest
@Transactional
class AuthApiTests {

    // ==========================================================================
    // 1. 테스트 의존성 및 공통 픽스처 초기화
    // ==========================================================================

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

    /** 각 테스트 실행 전 Spring Security 필터 체인이 적용된 MockMvc를 초기화한다. */
    @BeforeEach
    void setUp() {
        this.mockMvc = MockMvcBuilders.webAppContextSetup(webApplicationContext)
                .apply(springSecurity())
                .build();
    }

    // ==========================================================================
    // 2. 로그인 인증, 실패 누적 잠금 및 비활성 계정 정책 검증
    // ==========================================================================

    /**
     * 정상 로그인 시 사용자 메타 정보와 JWT {@code accessToken}이 발급되고,
     * 해당 토큰으로 {@code GET /api/v1/auth/me} 조회 시 마지막 로그인 시각이 기록되어 반환되는지 검증한다.
     */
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

    /**
     * 로그인 이메일을 대문자로 입력하더라도 대소문자를 구분하지 않고 정상 인증되는지 검증한다.
     */
    @Test
    void emailIsCaseInsensitive() throws Exception {
        User user = createUser(UserRole.REQUESTER, UserStatus.ACTIVE);

        login(user.getEmail().toUpperCase(), PASSWORD)
                .andExpect(status().isOk());
    }

    /**
     * 계정 존재 여부 유추(Account Enumeration)를 막기 위해
     * 미등록 이메일과 비밀번호 불일치 모두 동일한 {@code 401 INVALID_CREDENTIALS}로 응답하는지 검증한다.
     */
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

    /**
     * 비밀번호를 {@link AuthService#MAX_FAILED_ATTEMPTS}(5회) 연속 틀리면 계정이 {@code LOCKED}로 전환되며,
     * 잠긴 직후에는 올바른 비밀번호를 입력해도 {@code 423 ACCOUNT_LOCKED}로 거절되는지 검증한다.
     */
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

    /**
     * 로그인 실패 누적으로 자동 잠긴 계정({@code locked_until} 존재)은 잠금 만료 후 로그인 시 자동 해제되지만,
     * 관리자가 수동으로 잠근 계정({@code locked_until IS NULL})은 시간이 지나도 자동 해제되지 않음을 검증한다.
     */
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

    /**
     * 잠금 임계치 미만으로 몇 차례 로그인 실패한 뒤 정상 로그인에 성공하면
     * 누적된 {@code failedLoginCount}가 {@code 0}으로 초기화되는지 검증한다.
     */
    @Test
    void successfulLoginResetsFailedCount() throws Exception {
        User user = createUser(UserRole.REQUESTER, UserStatus.ACTIVE);
        login(user.getEmail(), "wrong-password1").andExpect(status().isUnauthorized());
        login(user.getEmail(), "wrong-password1").andExpect(status().isUnauthorized());

        login(user.getEmail(), PASSWORD)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user.failedLoginCount").value(0));
    }

    /**
     * 비활성({@code INACTIVE}) 계정은 올바른 비밀번호를 입력해도 {@code 403 ACCOUNT_INACTIVE}로 차단되는지 검증한다.
     */
    @Test
    void inactiveAccountCannotLogIn() throws Exception {
        User user = createUser(UserRole.REQUESTER, UserStatus.INACTIVE);

        login(user.getEmail(), PASSWORD)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACCOUNT_INACTIVE"));
    }

    // ==========================================================================
    // 3. JWT 필터 경계 및 비밀번호 강제 변경·복잡도 정책 검증
    // ==========================================================================

    /**
     * 브라우저가 만료·손상된 이전 Bearer 토큰을 헤더에 실어 보내더라도
     * {@code POST /api/v1/auth/login} 자체는 JWT 필터에 막히지 않고 정상 로그인되는지 검증한다.
     */
    @Test
    void loginStillWorksWhenAnExpiredTokenIsAttached() throws Exception {
        User user = createUser(UserRole.REQUESTER, UserStatus.ACTIVE);

        mockMvc.perform(post("/api/v1/auth/login")
                        .header("Authorization", "Bearer not-a-valid-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginJson(user.getEmail(), PASSWORD)))
                .andExpect(status().isOk());
    }

    /**
     * 토큰 누락 또는 위·변조된 토큰으로 {@code GET /api/v1/auth/me}를 호출하면
     * {@code 401 UNAUTHORIZED}를 반환하는지 검증한다.
     */
    @Test
    void meWithoutOrWithBadTokenIs401() throws Exception {
        mockMvc.perform(get("/api/v1/auth/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        mockMvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer not-a-valid-token"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    /**
     * {@code mustChangePassword=true} 계정의 비밀번호 변경 흐름을 종합 검증한다:
     * 현재 비밀번호 불일치({@code INVALID_CURRENT_PASSWORD}), 복잡도 미달·공백 포함({@code WEAK_PASSWORD}),
     * 변경 전 일반 API 접근 차단({@code PASSWORD_CHANGE_REQUIRED}),
     * 변경 완료 후 플래그 해제 및 일반 API·새 비밀번호 로그인 정상화.
     */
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

    // ==========================================================================
    // 4. 비밀번호 초기화 요청 쿨다운 및 로그아웃·세션 폐기 보안 검증
    // ==========================================================================

    /**
     * 비밀번호 초기화 요청 API가 계정 존재 여부를 외부에 노출하지 않도록 항상 {@code 204 No Content}를 반환하면서,
     * 실제로 존재하는 계정에 대해서만 15분 쿨다운을 적용해 관리자 알림을 정확히 1건 생성하는지 검증한다.
     */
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

    /**
     * 로그아웃 API가 만료·무효 토큰에도 멱등하게 {@code 204 No Content}를 반환하고,
     * 유효 토큰으로 로그아웃 시 해당 JWT를 즉시 블랙리스트에 등록해 재사용을 {@code 401}로 차단하는지 검증한다.
     */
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

    /**
     * 사용자가 비밀번호를 변경할 때 현재 요청을 보낸 세션 토큰은 유지하되,
     * 그 이전에 다른 기기·브라우저에서 발급된 탈취 세션 토큰은 즉시 폐기되는지 검증한다.
     */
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

    /**
     * 비밀번호 변경에 따른 타 세션 폐기와 현재 세션 예외 허용 정보가 DB에 저장되어,
     * 서버 재시작(인메모리 캐시 초기화) 이후에도 동일한 차단·허용 정책이 유지되는지 검증한다.
     */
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

    // ==========================================================================
    // 5. 테스트 요청 및 픽스처 헬퍼
    // ==========================================================================

    /** 기본 테스트 IP로 {@code POST /api/v1/auth/login} 요청을 수행한다. */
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

    /** 격리된 테스트 IP로 로그인하여 {@code accessToken} 문자열을 추출한다. */
    private String tokenForFrom(String email, String password) throws Exception {
        String body = loginFrom(email, password)
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.accessToken");
    }

    /** 기본 로그인 후 응답 JSON에서 {@code accessToken}을 추출한다. */
    private String tokenFor(String email, String password) throws Exception {
        String body = login(email, password)
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.accessToken");
    }

    /** 로그인 요청 JSON 본문을 조립한다. */
    private static String loginJson(String email, String password) {
        return "{\"email\":\"" + email + "\",\"password\":\"" + password + "\",\"remember\":false}";
    }

    /** 지정한 역할·상태의 테스트 사용자를 DB에 생성한다. */
    private User createUser(UserRole role, UserStatus status) {
        return userRepository.saveAndFlush(User.create(
                "테스트", "입학홍보처", uniqueEmail(), passwordEncoder.encode(PASSWORD),
                role, status, false));
    }

    /** 테스트 간 충돌을 방지하는 고유 교내 이메일 주소를 생성한다. */
    private static String uniqueEmail() {
        return "test-" + UUID.randomUUID() + "@cnsu.ac.kr";
    }

    /** 현재 DB에 쌓인 비밀번호 초기화 요청 관리자 알림 건수를 조회한다. */
    private Integer countResetNotifications() {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM notifications WHERE message LIKE '[비밀번호 초기화 요청]%'",
                Integer.class);
    }
}
