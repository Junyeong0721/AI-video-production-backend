package kr.cnsu.shortsapi.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import kr.cnsu.shortsapi.ai.adapter.VideoGeneratorAdapter;
import kr.cnsu.shortsapi.ai.worker.PipelineJobWorker;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.support.ApiTestSupport;
import kr.cnsu.shortsapi.user.entity.User;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MvcResult;

/**
 * 컷별 영상 생성 도중 외부 Kling 작업 ID는 이미 발급(과금 개시)되었으나 폴링 대기 시간 초과 등으로 실패했을 때,
 * 관리자 재시도(Retry) 시 새 작업을 중복 제출하지 않고 저장된 작업 ID를 이어받아(Resume)
 * 이중 과금을 원천 차단하는지 검증하는 회귀 통합 테스트.
 *
 * <p><b>검증 대상 계약</b>: {@link PipelineJobWorker}의 컷 단위 상태 복구({@code job_cut_tasks.interaction_id} 기반 이어받기) 및
 * 이미 {@code DONE} 처리된 앞선 컷의 재사용 동작.
 * <p><b>유료 API 격리 ($0)</b>: 테스트 프로필의 stub {@link VideoGeneratorAdapter}를 {@link MockitoSpyBean}으로 감싸
 * 2번 컷 최초 실행에서만 타임아웃 예외를 모의 발생시키므로 실제 Kling API는 단 한 번도 호출되지 않습니다.
 * (단일 컷별 동작을 독립 검증하기 위해 {@code continuous-mode=false}로 실행합니다.)
 */
@TestPropertySource(properties = "app.ai.kling.continuous-mode=false")
class CutTaskResumeTests extends ApiTestSupport {

    @Autowired
    private PipelineJobWorker pipelineJobWorker;

    @MockitoSpyBean
    private VideoGeneratorAdapter videoGeneratorAdapter;

    /**
     * 15초(3컷) 파이프라인에서 2번 컷이 작업 ID("kling-task-cut2") 제출 직후 타임아웃 실패했을 때,
     * 재시도 흐름이 다음 불변 조건을 만족하는지 검증한다.
     *
     * <p>불변 조건:
     * <ol>
     *   <li>1차 실패 직후 2번 컷은 {@code RUNNING} 상태와 {@code interaction_id=kling-task-cut2}를 DB에 보존</li>
     *   <li>관리자 {@code /retry} 후 재실행 시 1번 컷은 재호출 없이 재사용, 2번 컷은 {@code resumableTaskId="kling-task-cut2"}로 이어받기,
     *       아직 미실행된 3번 컷은 신규 제출({@code resumableTaskId=null})로 진행</li>
     *   <li>최종적으로 2번 컷이 {@code DONE}이 되고 요청 상태가 {@code FAILED}에서 정상 복구</li>
     * </ol>
     */
    @Test
    void retryResumesSubmittedCutTaskInsteadOfSubmittingAgain() throws Exception {
        User requester = createUser(UserRole.REQUESTER);
        User admin = createUser(UserRole.ADMIN);

        AtomicBoolean failCut2Once = new AtomicBoolean(true);
        Map<Integer, String> resumableSeen = new ConcurrentHashMap<>();
        doAnswer(inv -> {
            VideoGeneratorAdapter.CutGenerationCommand cmd = inv.getArgument(0);
            VideoGeneratorAdapter.CutTaskTracker tracker = inv.getArgument(1);
            resumableSeen.put(cmd.sceneNo(), String.valueOf(tracker.resumableTaskId()));
            if (cmd.sceneNo() == 2 && failCut2Once.getAndSet(false)) {
                // 제출은 성공(작업 ID 기록)했지만 결과를 기다리다 대기 시간을 넘긴 상황
                tracker.onTaskSubmitted("kling-task-cut2");
                throw new IllegalStateException("Kling 영상 생성 대기 시간을 초과했습니다. (taskId=kling-task-cut2)");
            }
            return inv.callRealMethod();
        }).when(videoGeneratorAdapter).generateCut(any(), any());

        MvcResult created = mockMvc.perform(post("/api/v1/requests")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "title": "작업 이어받기 회귀 테스트",
                                  "dept": "컴퓨터공학과",
                                  "purpose": "대기 시간 초과 후 재시도 이중 과금 방지",
                                  "durationSec": 15,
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
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        Long reqId = ((Number) JsonPath.read(created.getResponse().getContentAsString(), "$.id")).longValue();

        MvcResult propRes = mockMvc.perform(post("/api/v1/requests/" + reqId + "/proposals")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "title": "작업 이어받기 회귀 테스트",
                                  "dept": "컴퓨터공학과",
                                  "purpose": "대기 시간 초과 후 재시도 이중 과금 방지",
                                  "durationSec": 15,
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

        // 1차 실행: 1번 컷 완료, 2번 컷은 제출 후 대기 시간 초과로 실패
        assertThat(pipelineJobWorker.processNextQueuedJob()).isTrue();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM content_requests WHERE id = ?", String.class, reqId)).isEqualTo("FAILED");
        List<Map<String, Object>> cut2 = jdbcTemplate.queryForList(
                "SELECT status, interaction_id, cost_usd FROM job_cut_tasks WHERE request_id = ? AND version = 1 AND scene_no = 2",
                reqId);
        assertThat(cut2).hasSize(1);
        assertThat(cut2.get(0).get("status")).isEqualTo("RUNNING");
        assertThat(cut2.get(0).get("interaction_id")).isEqualTo("kling-task-cut2");
        assertThat(resumableSeen.get(2)).isEqualTo("null");

        // 재시도: 1번 컷은 그대로 재사용, 2번 컷은 저장된 작업 ID를 넘겨받아 이어받기
        resumableSeen.clear();
        mockMvc.perform(post("/api/v1/requests/" + reqId + "/retry")
                        .header("Authorization", bearer(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("QUEUED"));
        assertThat(pipelineJobWorker.processNextQueuedJob()).isTrue();

        assertThat(resumableSeen).doesNotContainKey(1);
        assertThat(resumableSeen.get(2)).isEqualTo("kling-task-cut2");
        assertThat(resumableSeen.get(3)).isEqualTo("null");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM job_cut_tasks WHERE request_id = ? AND version = 1 AND scene_no = 2",
                String.class, reqId)).isEqualTo("DONE");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM content_requests WHERE id = ?", String.class, reqId)).isNotEqualTo("FAILED");
    }
}
