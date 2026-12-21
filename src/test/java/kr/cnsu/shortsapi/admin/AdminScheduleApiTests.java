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

/**
 * 입시 일정 관리 API({@code /api/v1/admin/schedules}) 통합 테스트.
 *
 * <p>입시 주요 일정({@code admission_schedules})의 목록 조회 및 관리자 CRUD, 그리고
 * 자동 생성 트리거({@code auto_triggers})·감사 로그({@code audit_logs})와의 연동을 검증한다:
 * <ul>
 *   <li>인증·권한 경계: 미인증 401, 목록 조회는 로그인 사용자 전원 허용, 생성·수정·삭제는 {@code ADMIN} 전용</li>
 *   <li>CRUD 및 감사 로그: 일정명 공백 정리 후 생성·수정·삭제 시 각각 감사 로그 총 3건 기록</li>
 *   <li>무결성/예외 처리: 잘못된 날짜(400), 자동 트리거에 묶인 일정 삭제 차단(409), 미존재 ID(404)</li>
 * </ul>
 */
@SpringBootTest
@Transactional
class AdminScheduleApiTests {

    // ==========================================================================
    // 1. 테스트 의존성 및 공통 픽스처 초기화
    // ==========================================================================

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

    /** 각 테스트 실행 전 Spring Security 필터가 적용된 MockMvc와 관리자·요청자 JWT 토큰을 준비한다. */
    @BeforeEach
    void setUp() {
        this.mockMvc = MockMvcBuilders.webAppContextSetup(webApplicationContext)
                .apply(springSecurity())
                .build();
        this.adminToken = bearer(createUser(UserRole.ADMIN));
        this.requesterToken = bearer(createUser(UserRole.REQUESTER));
    }

    // ==========================================================================
    // 2. 조회 및 인증·인가(RBAC) 경계 검증
    // ==========================================================================

    /**
     * 로그인한 일반 요청자({@code REQUESTER})도 입시 일정 목록을 열람할 수 있으며
     * 기본 시드 일정({@code 2027 수시 1차 원서접수})이 정상 반환되는지 검증한다.
     */
    @Test
    void anyLoggedInUserCanListSchedules() throws Exception {
        mockMvc.perform(get("/api/v1/admin/schedules").header("Authorization", requesterToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.name == '2027 수시 1차 원서접수')].baseDate").value("2026-12-10"));
    }

    /**
     * 인증 헤더 없이 입시 일정 목록을 요청하면 {@code 401 Unauthorized}로 차단되는지 검증한다.
     */
    @Test
    void listWithoutLoginIs401() throws Exception {
        mockMvc.perform(get("/api/v1/admin/schedules"))
                .andExpect(status().isUnauthorized());
    }

    /**
     * 비관리자({@code REQUESTER})가 입시 일정 등록을 시도하면 {@code 403 Forbidden}으로 차단되는지 검증한다.
     */
    @Test
    void nonAdminCannotCreate() throws Exception {
        mockMvc.perform(post("/api/v1/admin/schedules").header("Authorization", requesterToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json("새 일정", "2027-03-01")))
                .andExpect(status().isForbidden());
    }

    // ==========================================================================
    // 3. 관리자 CRUD, 감사 로그 및 예외·무결성 규칙 검증
    // ==========================================================================

    /**
     * 관리자의 입시 일정 생성(이름 앞뒤 공백 trim 포함)·수정·삭제 전체 흐름과
     * 각 변경 작업이 {@code audit_logs}에 3건(생성/수정/삭제) 모두 기록되는지 검증한다.
     */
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

        // 생성·수정·삭제 3개 작업 모두 감사 로그에 누락 없이 남았는지 DB에서 직접 확인
        Integer audits = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM audit_logs WHERE action LIKE '입시 일정%' AND target LIKE '2027 추가모집%'",
                Integer.class);
        assertThat(audits).isEqualTo(3);
    }

    /**
     * ISO 날짜 형식이 아니거나 존재하지 않는 날짜({@code 2027/02/30}) 입력 시
     * {@code 400 Bad Request}와 {@code INVALID_DATE} 에러 코드를 반환하는지 검증한다.
     */
    @Test
    void invalidDateIs400() throws Exception {
        mockMvc.perform(post("/api/v1/admin/schedules").header("Authorization", adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json("잘못된 날짜", "2027/02/30")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_DATE"));
    }

    /**
     * 자동 생성 트리거({@code auto_triggers})가 참조 중인 입시 일정은 삭제할 수 없으며
     * {@code 409 Conflict}({@code SCHEDULE_HAS_TRIGGERS})로 차단되는지 검증한다.
     */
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

    /**
     * 존재하지 않는 일정 ID를 수정하려 할 때 {@code 404 Not Found}({@code SCHEDULE_NOT_FOUND})가 반환되는지 검증한다.
     */
    @Test
    void unknownScheduleIs404() throws Exception {
        mockMvc.perform(put("/api/v1/admin/schedules/999999999").header("Authorization", adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json("없는 일정", "2027-01-01")))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SCHEDULE_NOT_FOUND"));
    }

    // ==========================================================================
    // 4. 테스트 픽스처 헬퍼
    // ==========================================================================

    /** 지정한 역할의 활성 테스트 계정을 DB에 생성한다. */
    private User createUser(UserRole role) {
        return userRepository.saveAndFlush(User.create(
                "테스트", "입학홍보처", "schedule-test-" + UUID.randomUUID() + "@cnsu.ac.kr",
                passwordEncoder.encode("Passw0rd!"), role, UserStatus.ACTIVE, false));
    }

    /** 테스트 계정의 {@code Authorization: Bearer ...} 헤더 값을 발급한다. */
    private String bearer(User user) {
        return "Bearer " + jwtTokenService.issue(user, false);
    }

    /** 입시 일정 등록·수정 요청 JSON을 생성한다. */
    private static String json(String name, String baseDate) {
        return "{\"name\":\"" + name + "\",\"baseDate\":\"" + baseDate + "\"}";
    }
}
