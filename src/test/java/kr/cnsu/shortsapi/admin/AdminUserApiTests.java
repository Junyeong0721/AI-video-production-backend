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

/**
 * 관리자 사용자 계정 관리 API({@code /api/v1/admin/users}) 통합 테스트.
 *
 * <p>관리자 화면의 계정 생성·수정·비활성화·잠금 해제·임시 비밀번호 초기화 기능과
 * 핵심 보안 경계를 종단간 검증한다:
 * <ul>
 *   <li>RBAC: 비관리자 접근 403 차단</li>
 *   <li>계정 생성 규칙: {@code @cnsu.ac.kr} 교내 도메인 필수, 대소문자 무시 이메일 중복 409,
 *       120자 초과 이메일 400, 계정별 무작위 일회용 초기 비밀번호 발급</li>
 *   <li>자기 보호 규칙: 관리자 본인의 역할 변경·비활성화·비밀번호 초기화 금지</li>
 *   <li>세션 폐기 보안: 비활성화 또는 비밀번호 초기화 즉시 기존 JWT 무효화
 *       (재활성화·비밀번호 변경·서버 재시작 이후에도 구 탈취 토큰 영구 차단)</li>
 * </ul>
 */
@SpringBootTest
@Transactional
class AdminUserApiTests {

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
    private JwtTokenService jwtTokenService;

    @Autowired
    private kr.cnsu.shortsapi.auth.service.TokenRevocationService tokenRevocationService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private MockMvc mockMvc;
    private User admin;
    private String adminToken;

    /** 각 테스트 실행 전 Spring Security가 연결된 MockMvc와 기본 관리자 계정·토큰을 초기화한다. */
    @BeforeEach
    void setUp() {
        this.mockMvc = MockMvcBuilders.webAppContextSetup(webApplicationContext)
                .apply(springSecurity())
                .build();
        this.admin = createUser(UserRole.ADMIN, UserStatus.ACTIVE);
        this.adminToken = bearer(admin);
    }

    // ==========================================================================
    // 2. 사용자 목록 조회 및 신규 계정 생성 규칙 검증
    // ==========================================================================

    /**
     * 비관리자({@code REQUESTER})가 관리자 사용자 목록 API 호출 시 {@code 403 FORBIDDEN}으로 차단되는지 검증한다.
     */
    @Test
    void nonAdminGets403() throws Exception {
        User requester = createUser(UserRole.REQUESTER, UserStatus.ACTIVE);

        mockMvc.perform(get("/api/v1/admin/users").header("Authorization", bearer(requester)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }

    /**
     * 관리자가 전체 사용자 목록을 조회하면 등록된 관리자 계정이 역할 정보와 함께 반환되는지 검증한다.
     */
    @Test
    void listReturnsUsers() throws Exception {
        mockMvc.perform(get("/api/v1/admin/users").header("Authorization", adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.email == '" + admin.getEmail() + "')].role").value("ADMIN"));
    }

    /**
     * 신규 계정 생성 시 교내 이메일({@code @cnsu.ac.kr}) 필수, 대소문자 무시 이메일 유일성({@code 409}),
     * 외부 도메인 거절({@code 400}) 및 초기 {@code mustChangePassword=true} 설정을 검증한다.
     */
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

        // 대소문자만 다른 동일 이메일 중복 생성 -> 409 Conflict
        mockMvc.perform(post("/api/v1/admin/users").header("Authorization", adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createJson("중복", email.toUpperCase(), "REQUESTER")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("EMAIL_ALREADY_EXISTS"));

        // 교내 도메인(@cnsu.ac.kr)이 아닌 외부 이메일 -> 400 Bad Request
        mockMvc.perform(post("/api/v1/admin/users").header("Authorization", adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createJson("외부", "someone@gmail.com", "REQUESTER")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_EMAIL_DOMAIN"));
    }

    /**
     * 신규 생성되는 각 계정이 고정 공용 비밀번호 대신 서로 다른 무작위 1회용 임시 비밀번호
     * ({@code Cnsu! + 8자리})를 발급받아 해시 저장되는지 검증한다.
     */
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

    // ==========================================================================
    // 3. 프로필·역할 수정 및 계정 활성/비활성 상태 제어 검증
    // ==========================================================================

    /**
     * 관리자가 자기 자신의 역할을 강등·변경하려 하면 {@code CANNOT_CHANGE_OWN_ROLE}(400)으로 차단되는지 검증한다.
     */
    @Test
    void cannotChangeOwnRole() throws Exception {
        mockMvc.perform(patch("/api/v1/admin/users/" + admin.getId()).header("Authorization", adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"관리자\",\"dept\":\"입학홍보처\",\"role\":\"REVIEWER\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CANNOT_CHANGE_OWN_ROLE"));
    }

    /**
     * 관리자가 다른 사용자의 이름·부서·역할({@code REQUESTER -> REVIEWER})을 정상 수정할 수 있는지 검증한다.
     */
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

    /**
     * 관리자가 자기 자신의 계정을 비활성화하려 하면 {@code CANNOT_DEACTIVATE_SELF}(400)로 방지되는지 검증한다.
     */
    @Test
    void cannotDeactivateSelf() throws Exception {
        mockMvc.perform(patch("/api/v1/admin/users/" + admin.getId() + "/status")
                        .header("Authorization", adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"INACTIVE\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CANNOT_DEACTIVATE_SELF"));
    }

    /**
     * 다른 관리자를 비활성화하는 즉시 그 관리자가 보유하던 기존 JWT 토큰이 폐기되어
     * 이후 API 호출이 {@code 401 UNAUTHORIZED}로 차단되는지 검증한다.
     */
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

    /**
     * 사용자 상태 전환 API가 {@code ACTIVE <-> INACTIVE}만 허용하고,
     * 로그인 실패 전용 상태인 {@code LOCKED} 직접 설정 시 {@code 400 INVALID_STATUS}를 반환하는지 검증한다.
     */
    @Test
    void deactivateAndReactivateUser() throws Exception {
        User requester = createUser(UserRole.REQUESTER, UserStatus.ACTIVE);

        mockMvc.perform(patch("/api/v1/admin/users/" + requester.getId() + "/status")
                        .header("Authorization", adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"INACTIVE\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("INACTIVE"));

        // LOCKED 상태는 수동 상태 변경 API로 지정 불가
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

    // ==========================================================================
    // 4. 잠금 해제·임시 비밀번호 발급 및 공통 예외 응답 검증
    // ==========================================================================

    /**
     * 잠긴({@code LOCKED}) 계정을 관리자가 잠금 해제하면 상태가 {@code ACTIVE}로,
     * 실패 횟수가 {@code 0}으로 초기화되어 기존 비밀번호로 다시 로그인할 수 있음을 검증한다.
     */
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

    /**
     * 관리자의 비밀번호 초기화가 13자리 임시 비밀번호({@code Cnsu!...})를 1회 반환하고,
     * 잠김을 해제하면서 {@code mustChangePassword=true}로 로그인 가능하게 만들며 감사 로그를 남기는지 검증한다.
     */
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

    /**
     * 존재하지 않는 사용자 ID에 대한 잠금 해제 시도 시 {@code 404 USER_NOT_FOUND}를 반환하는지 검증한다.
     */
    @Test
    void unknownUserIs404() throws Exception {
        mockMvc.perform(post("/api/v1/admin/users/999999999/unlock").header("Authorization", adminToken))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("USER_NOT_FOUND"));
    }

    /**
     * 관리자가 자기 자신의 비밀번호 초기화를 호출하면 {@code 400 CANNOT_RESET_OWN_PASSWORD}로 차단되는지 검증한다.
     */
    @Test
    void cannotResetOwnPassword() throws Exception {
        mockMvc.perform(post("/api/v1/admin/users/" + admin.getId() + "/reset-password")
                        .header("Authorization", adminToken))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CANNOT_RESET_OWN_PASSWORD"));
    }

    /**
     * 숫자가 아닌 경로 변수({@code 400 BAD_REQUEST}) 및 미존재 엔드포인트({@code 404 NOT_FOUND}) 요청이
     * HTML 에러 페이지 대신 일관된 JSON 에러 규격으로 반환되는지 검증한다.
     */
    @Test
    void invalidPathParamAndUnknownPathReturnJsonErrors() throws Exception {
        mockMvc.perform(post("/api/v1/admin/users/not-a-number/unlock").header("Authorization", adminToken))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));

        mockMvc.perform(get("/api/v1/non-existent-endpoint").header("Authorization", adminToken))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
    }

    // ==========================================================================
    // 5. JWT 토큰 폐기 영속성 및 세션 무효화 보안 검증
    // ==========================================================================

    /**
     * 비밀번호 초기화로 기록된 토큰 폐기 기준 시각이 DB에 영속화되어,
     * 서버 재시작(인메모리 캐시 소실) 이후에도 초기화 이전 탈취 토큰이 계속 차단되는지 검증한다.
     */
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

    /**
     * 비밀번호 초기화 후 사용자가 임시 비밀번호로 로그인해 새 비밀번호로 변경하더라도
     * 초기화 이전에 발급된 탈취 토큰이 되살아나지 않고 영구 차단되는지 검증한다.
     * 아울러 DB 컬럼 한도(120자)를 초과하는 이메일이 400 {@code VALIDATION_FAILED}로 처리되는지도 함께 확인한다.
     */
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

    /**
     * 계정을 비활성화({@code INACTIVE})한 뒤 다시 활성화({@code ACTIVE})하더라도,
     * 비활성화 시점 이전에 발급된 기존 JWT 토큰은 복구되지 않고 계속 {@code 401}로 차단되는지 검증한다.
     */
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

    // ==========================================================================
    // 6. 테스트 픽스처 헬퍼
    // ==========================================================================

    /** 지정한 역할·상태의 테스트 사용자를 DB에 생성한다. */
    private User createUser(UserRole role, UserStatus status) {
        return userRepository.saveAndFlush(User.create(
                "테스트", "입학홍보처", "admin-test-" + UUID.randomUUID() + "@cnsu.ac.kr",
                passwordEncoder.encode(PASSWORD), role, status, false));
    }

    /** 테스트 사용자의 Bearer 인증 헤더 문자열을 발급한다. */
    private String bearer(User user) {
        return "Bearer " + jwtTokenService.issue(user, false);
    }

    /** 신규 사용자 생성 요청 JSON 본문을 조립한다. */
    private static String createJson(String name, String email, String role) {
        return "{\"name\":\"" + name + "\",\"dept\":\"입학홍보처\",\"email\":\"" + email + "\",\"role\":\"" + role + "\"}";
    }
}
