package kr.cnsu.shortsapi.support;

import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;

import java.util.UUID;
import kr.cnsu.shortsapi.auth.service.JwtTokenService;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.common.enums.UserStatus;
import kr.cnsu.shortsapi.user.entity.User;
import kr.cnsu.shortsapi.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.WebApplicationContext;

/**
 * 백엔드 API 통합 테스트 클래스들이 상속하는 공통 추상 픽스처 기반 클래스.
 *
 * <p>제공 환경 및 격리 전략:
 * <ul>
 *   <li>실제 PostgreSQL + Spring Security가 적용된 {@link MockMvc} 통합 테스트 환경 구성</li>
 *   <li>클래스 레벨 {@code @Transactional}을 통해 각 테스트 종료 시 DB 변경사항 자동 롤백(테스트 간 격리)</li>
 *   <li>외부 유료 AI/LLM/Kling 호출을 스텁({@code stub}) 모드로 전환해 결정적·무비용 파이프라인 실행</li>
 *   <li>백그라운드 스케줄러 비활성화({@code app.scheduler.enabled=false}) 및 임시 업로드 디렉터리 분리</li>
 *   <li>일반 기능 테스트가 속도 제한(429)으로 오탐 실패하지 않도록 Rate Limit 한도를 500/분으로 완화
 *       (속도 제한 자체는 전용 보안 테스트에서 낮은 임계치로 별도 검증)</li>
 * </ul>
 */
@SpringBootTest(properties = {
        "app.scheduler.enabled=false",
        "app.ai.mode=stub",
        "app.ai.llm.mode=stub",
        "app.ai.kling.model=kling-4.0",
        "app.ai.kling.api-key=",
        "app.ai.kling.access-key=",
        "app.ai.kling.secret-key=",
        // 테스트 트랜잭션(롤백) 안의 데이터는 다른 스레드에서 보이지 않으므로 컷은 순서대로 생성
        "app.ai.kling.max-parallel-cuts=1",
        "app.storage.local-dir=${java.io.tmpdir}/cnsu-shortsapi-test-uploads",
        "app.security.rate-limit.login-per-minute=500",
        "app.security.rate-limit.reset-per-minute=500",
        "app.security.rate-limit.clarify-per-minute=500",
        "app.security.rate-limit.proposals-per-minute=500",
        "app.security.rate-limit.uploads-per-minute=500",
        "app.security.rate-limit.public-per-minute=500"
})
@Transactional
public abstract class ApiTestSupport {

    @Autowired
    protected WebApplicationContext webApplicationContext;

    @Autowired
    protected UserRepository userRepository;

    @Autowired
    protected PasswordEncoder passwordEncoder;

    @Autowired
    protected JwtTokenService jwtTokenService;

    @Autowired
    protected JdbcTemplate jdbcTemplate;

    protected MockMvc mockMvc;

    /**
     * 각 테스트 메서드 실행 전 Spring Security 필터 체인이 결합된 {@link MockMvc}를 구성한다.
     */
    @BeforeEach
    void setUpMockMvc() {
        this.mockMvc = MockMvcBuilders.webAppContextSetup(webApplicationContext)
                .apply(springSecurity())
                .build();
    }

    /**
     * 지정한 역할({@link UserRole})을 가진 활성({@code ACTIVE}) 테스트 사용자를 즉시 DB에 저장(flush)하고 반환한다.
     * UUID 기반 고유 이메일을 생성해 병렬·반복 테스트에서도 유니크 제약 충돌을 방지한다.
     *
     * @param role 생성할 사용자의 권한 역할({@code REQUESTER}, {@code REVIEWER}, {@code ADMIN})
     * @return DB에 영속화된 테스트 사용자 엔티티
     */
    protected User createUser(UserRole role) {
        return userRepository.saveAndFlush(User.create(
                "테스트", "입학홍보처", "test-" + UUID.randomUUID() + "@cnsu.ac.kr",
                passwordEncoder.encode("Passw0rd!"), role, UserStatus.ACTIVE, false));
    }

    /**
     * 지정한 사용자의 액세스 JWT를 발급해 {@code Authorization} 요청 헤더용 {@code "Bearer ..."} 문자열로 반환한다.
     *
     * @param user 토큰을 발급할 테스트 사용자
     * @return HTTP {@code Authorization} 헤더에 바로 넣을 수 있는 Bearer 토큰 문자열
     */
    protected String bearer(User user) {
        return "Bearer " + jwtTokenService.issue(user, false);
    }
}
