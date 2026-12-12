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
 * API 통합 테스트 공통 준비: 실제 PostgreSQL + MockMvc, 테스트마다 롤백.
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

    @BeforeEach
    void setUpMockMvc() {
        this.mockMvc = MockMvcBuilders.webAppContextSetup(webApplicationContext)
                .apply(springSecurity())
                .build();
    }

    protected User createUser(UserRole role) {
        return userRepository.saveAndFlush(User.create(
                "테스트", "입학홍보처", "test-" + UUID.randomUUID() + "@cnsu.ac.kr",
                passwordEncoder.encode("Passw0rd!"), role, UserStatus.ACTIVE, false));
    }

    protected String bearer(User user) {
        return "Bearer " + jwtTokenService.issue(user, false);
    }
}
