package kr.cnsu.shortsapi.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import kr.cnsu.shortsapi.ai.adapter.VideoGeneratorAdapter;
import kr.cnsu.shortsapi.ai.worker.PipelineJobWorker;
import kr.cnsu.shortsapi.auth.service.JwtTokenService;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.common.enums.UserStatus;
import kr.cnsu.shortsapi.user.entity.User;
import kr.cnsu.shortsapi.user.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

/**
 * 운영과 같이 커밋된 데이터로 컷 병렬 생성을 검증합니다 (롤백 테스트 트랜잭션은 다른 스레드에서 보이지 않아 사용하지 않음).
 * 테스트가 만든 요청·사용자는 끝날 때 직접 지웁니다.
 */
@SpringBootTest(properties = {
        "app.scheduler.enabled=false",
        "app.ai.mode=stub",
        "app.ai.llm.mode=stub",
        "app.ai.kling.model=kling-4.0",
        "app.ai.kling.api-key=",
        "app.ai.kling.access-key=",
        "app.ai.kling.secret-key=",
        "app.ai.kling.max-parallel-cuts=3",
        "app.ai.kling.continuous-mode=false",
        "app.storage.local-dir=${java.io.tmpdir}/cnsu-shortsapi-test-uploads",
        "app.security.rate-limit.login-per-minute=500",
        "app.security.rate-limit.clarify-per-minute=500",
        "app.security.rate-limit.proposals-per-minute=500"
})
class ParallelCutGenerationTests {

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
    @Autowired
    private PipelineJobWorker pipelineJobWorker;

    @MockitoSpyBean
    private VideoGeneratorAdapter videoGeneratorAdapter;

    private MockMvc mockMvc;
    private final List<Long> createdUserIds = new ArrayList<>();
    private final List<Long> createdRequestIds = new ArrayList<>();

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(webApplicationContext).apply(springSecurity()).build();
    }

    @AfterEach
    void cleanUp() {
        for (Long id : createdRequestIds) {
            jdbcTemplate.update("DELETE FROM ai_cost_ledger WHERE request_id = ?", id);
            jdbcTemplate.update("DELETE FROM content_requests WHERE id = ?", id);
        }
        for (Long id : createdUserIds) {
            jdbcTemplate.update("DELETE FROM audit_logs WHERE actor_id = ?", id);
            jdbcTemplate.update("DELETE FROM users WHERE id = ?", id);
        }
        createdRequestIds.clear();
        createdUserIds.clear();
    }

    @Test
    void cutsAreGeneratedConcurrentlyWithinLimit() throws Exception {
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger maxInFlight = new AtomicInteger();
        doAnswer(inv -> {
            int now = inFlight.incrementAndGet();
            maxInFlight.accumulateAndGet(now, Math::max);
            try {
                Thread.sleep(300);
                return inv.callRealMethod();
            } finally {
                inFlight.decrementAndGet();
            }
        }).when(videoGeneratorAdapter).generateCut(any(), any());

        User requester = user(UserRole.REQUESTER);
        Long reqId = queue30SecondRequest(requester);

        assertThat(pipelineJobWorker.processNextQueuedJob()).isTrue();

        assertThat(maxInFlight.get()).isBetween(2, 3);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM job_cut_tasks WHERE request_id = ? AND version = 1 AND status = 'DONE'",
                Integer.class, reqId)).isEqualTo(6);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM content_requests WHERE id = ?", String.class, reqId)).isNotEqualTo("FAILED");
    }

    @Test
    void failedCutStopsUnstartedCutsAndRetryReusesFinishedOnes() throws Exception {
        AtomicBoolean failCut2 = new AtomicBoolean(true);
        Set<Integer> calledScenes = ConcurrentHashMap.newKeySet();
        doAnswer(inv -> {
            VideoGeneratorAdapter.CutGenerationCommand cmd = inv.getArgument(0);
            calledScenes.add(cmd.sceneNo());
            if (cmd.sceneNo() == 2 && failCut2.get()) {
                Thread.sleep(300);
                throw new IllegalStateException("Kling 영상 생성 실패 (테스트, taskId=t2)");
            }
            Thread.sleep(800);
            return inv.callRealMethod();
        }).when(videoGeneratorAdapter).generateCut(any(), any());

        User requester = user(UserRole.REQUESTER);
        User admin = user(UserRole.ADMIN);
        Long reqId = queue30SecondRequest(requester);

        assertThat(pipelineJobWorker.processNextQueuedJob()).isTrue();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM content_requests WHERE id = ?", String.class, reqId)).isEqualTo("FAILED");
        // 동시에 시작한 1·3번 컷은 끝까지 받아 저장, 실패 뒤의 4~6번 컷은 Kling에 보내지 않음
        assertThat(calledScenes).containsExactlyInAnyOrder(1, 2, 3);
        assertThat(jdbcTemplate.queryForList(
                "SELECT scene_no FROM job_cut_tasks WHERE request_id = ? AND version = 1 AND status = 'DONE' ORDER BY scene_no",
                Integer.class, reqId)).containsExactly(1, 3);

        // 재시도: 이미 끝난 1·3번은 재사용, 나머지만 생성
        failCut2.set(false);
        calledScenes.clear();
        mockMvc.perform(post("/api/v1/requests/" + reqId + "/retry")
                        .header("Authorization", bearer(admin)))
                .andExpect(status().isOk());
        assertThat(pipelineJobWorker.processNextQueuedJob()).isTrue();
        assertThat(calledScenes).containsExactlyInAnyOrder(2, 4, 5, 6);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM job_cut_tasks WHERE request_id = ? AND version = 1 AND status = 'DONE'",
                Integer.class, reqId)).isEqualTo(6);
    }

    private User user(UserRole role) {
        User u = userRepository.saveAndFlush(User.create(
                "병렬테스트", "입학홍보처", "parallel-" + UUID.randomUUID() + "@cnsu.ac.kr",
                passwordEncoder.encode("Passw0rd!"), role, UserStatus.ACTIVE, false));
        createdUserIds.add(u.getId());
        return u;
    }

    private String bearer(User user) {
        return "Bearer " + jwtTokenService.issue(user, false);
    }

    private Long queue30SecondRequest(User requester) throws Exception {
        String payload = """
                {
                  "title": "병렬 컷 생성 테스트",
                  "dept": "컴퓨터공학과",
                  "purpose": "6컷 동시 생성 검증",
                  "durationSec": 30,
                  "resolution": "720p",
                  "aspectRatio": "16:9",
                  "bgmPreset": "campus_bright",
                  "scriptMode": "AI",
                  "scriptText": "",
                  "ttsVoice": "ko_female_bright",
                  "subtitleStyle": "clean_white",
                  "showAiWatermark": true,
                  "desiredPublishDate": "2026-12-25",
                  "status": "DRAFT"
                }
                """;
        MvcResult created = mockMvc.perform(post("/api/v1/requests")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isCreated())
                .andReturn();
        Long reqId = ((Number) JsonPath.read(created.getResponse().getContentAsString(), "$.id")).longValue();
        createdRequestIds.add(reqId);

        MvcResult propRes = mockMvc.perform(post("/api/v1/requests/" + reqId + "/proposals")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "title": "병렬 컷 생성 테스트",
                                  "dept": "컴퓨터공학과",
                                  "purpose": "6컷 동시 생성 검증",
                                  "durationSec": 30,
                                  "resolution": "720p",
                                  "aspectRatio": "16:9",
                                  "bgmPreset": "campus_bright",
                                  "scriptMode": "AI",
                                  "scriptText": "",
                                  "selectedFacts": [],
                                  "clarifyAnswers": {}
                                }
                                """))
                .andExpect(status().isOk())
                .andReturn();
        String propId = JsonPath.read(propRes.getResponse().getContentAsString(), "$.proposals[0].id");
        mockMvc.perform(post("/api/v1/requests/" + reqId + "/proposals/" + propId + "/select")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"resolution\":\"720p\"}"))
                .andExpect(status().isOk());
        return reqId;
    }
}
