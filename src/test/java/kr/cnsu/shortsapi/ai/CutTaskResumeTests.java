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
 * 컷 생성 중 외부 작업을 제출한 뒤 결과를 받기 전에 실패하면, 재시도 때 같은 작업을 이어받아
 * 같은 컷이 두 번 과금되지 않는지 검증합니다.
 */
@TestPropertySource(properties = "app.ai.kling.continuous-mode=false")
class CutTaskResumeTests extends ApiTestSupport {

    @Autowired
    private PipelineJobWorker pipelineJobWorker;

    @MockitoSpyBean
    private VideoGeneratorAdapter videoGeneratorAdapter;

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
