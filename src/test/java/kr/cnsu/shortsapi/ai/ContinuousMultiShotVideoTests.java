package kr.cnsu.shortsapi.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import kr.cnsu.shortsapi.ai.adapter.LiveVideoGeneratorAdapter;
import kr.cnsu.shortsapi.ai.adapter.VideoGeneratorAdapter;
import kr.cnsu.shortsapi.ai.config.AiPipelineProperties;
import kr.cnsu.shortsapi.ai.worker.PipelineJobWorker;
import kr.cnsu.shortsapi.common.enums.AspectRatioCode;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.common.enums.VideoResolution;
import kr.cnsu.shortsapi.request.dto.ProposalSceneDto;
import kr.cnsu.shortsapi.storage.service.LocalFileStorageService;
import kr.cnsu.shortsapi.support.ApiTestSupport;
import kr.cnsu.shortsapi.user.entity.User;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * v2.17 Kling 4.0 연속 멀티샷 생성(5초 끊김 해소) · V7 원본 추적 · $0 구간별 부분 재생성 · 스토리 시나리오 통합 테스트.
 */
class ContinuousMultiShotVideoTests extends ApiTestSupport {

    @Autowired
    private PipelineJobWorker pipelineJobWorker;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void partitionScenesSplitsBalancedForFlashAndSinglePassForFlagship() {
        List<ProposalSceneDto> threeCuts = buildMockScenes(3);
        List<ProposalSceneDto> fourCuts = buildMockScenes(4);
        List<ProposalSceneDto> sixCuts = buildMockScenes(6);

        // kling-4.0 (max 30s): 15s / 20s / 30s 모두 1회 연속 패스(5초 끊김 0회)
        assertThat(PipelineJobWorker.partitionScenesIntoContinuousSegments(threeCuts, 30))
                .hasSize(1)
                .first().asList().hasSize(3);
        assertThat(PipelineJobWorker.partitionScenesIntoContinuousSegments(fourCuts, 30))
                .hasSize(1)
                .first().asList().hasSize(4);
        assertThat(PipelineJobWorker.partitionScenesIntoContinuousSegments(sixCuts, 30))
                .hasSize(1)
                .first().asList().hasSize(6);

        // kling-4.0-flash (max 20s): 15s/20s는 1회 연속, 30s는 균등 15초×2막(전환 단 1회)
        assertThat(PipelineJobWorker.partitionScenesIntoContinuousSegments(threeCuts, 20)).hasSize(1);
        assertThat(PipelineJobWorker.partitionScenesIntoContinuousSegments(fourCuts, 20)).hasSize(1);
        List<List<ProposalSceneDto>> flash30 = PipelineJobWorker.partitionScenesIntoContinuousSegments(sixCuts, 20);
        assertThat(flash30).hasSize(2);
        assertThat(flash30.get(0)).hasSize(3);
        assertThat(flash30.get(1)).hasSize(3);
    }

    @Test
    void liveContinuousMultiShotSendsSingle30sOmniRequestWithRefsAndResumesWithoutDoubleBilling() throws Exception {
        AtomicInteger postCount = new AtomicInteger();
        AtomicReference<String> lastBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        byte[] mp4Bytes = new byte[] {
                0x00, 0x00, 0x00, 0x18, 'f', 't', 'y', 'p',
                'i', 's', 'o', 'm', 0x00, 0x00, 0x02, 0x00,
                'i', 's', 'o', 'm', 'i', 's', 'o', '2'
        };

        server.createContext("/omni-video/kling-4.0", exchange -> {
            postCount.incrementAndGet();
            lastBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] resp = "{\"code\":0,\"data\":{\"id\":\"k4-cont-task-1\"}}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
        });
        server.createContext("/tasks", exchange -> {
            String json = """
                    {
                      "code": 0,
                      "data": [{
                        "id": "k4-cont-task-1",
                        "status": "completed",
                        "outputs": [{"url": "http://127.0.0.1:%d/clip-30s.mp4"}],
                        "billing": [{"units": 30.0}]
                      }]
                    }
                    """.formatted(port);
            byte[] resp = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
        });
        server.createContext("/clip-30s.mp4", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "video/mp4");
            exchange.sendResponseHeaders(200, mp4Bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(mp4Bytes);
            }
        });
        server.start();

        Path tempDir = Files.createTempDirectory("cnsu-cont-test-");
        try {
            AiPipelineProperties props = new AiPipelineProperties();
            props.setMode("live");
            props.getKling().setApiKey("test-bearer-key");
            props.getKling().setBaseUrl("http://127.0.0.1:" + port);
            props.getKling().setModel("kling-4.0");
            props.getKling().setPollIntervalMs(20);
            props.getKling().setAllowPrivateDownloadUrls(true);

            LocalFileStorageService storage = new LocalFileStorageService(tempDir.toString(), jdbcTemplate);
            LiveVideoGeneratorAdapter adapter = new LiveVideoGeneratorAdapter(props, storage, objectMapper);

            List<ProposalSceneDto> scenes = buildMockScenes(6);
            List<VideoGeneratorAdapter.MultiShotRefImage> refs = List.of(
                    new VideoGeneratorAdapter.MultiShotRefImage("ref_1", "/samples/campus/cnsu-campus-summer.jpg", "CAMPUS_AERIAL", "충남도립대 본관 여름 항공샷"),
                    new VideoGeneratorAdapter.MultiShotRefImage("ref_2", "/samples/campus/cnsu-game-lab.jpg", "CLASSROOM_LAB", "게임 3D 실습실"),
                    new VideoGeneratorAdapter.MultiShotRefImage("ref_3", "/samples/campus/cnsu-iot-lab.jpg", "CLASSROOM_LAB", "예지관 IoT 실습실")
            );
            Map<Integer, String> sceneRefMap = Map.of(1, "ref_1", 3, "ref_2", 4, "ref_3", 6, "ref_1");
            VideoGeneratorAdapter.ContinuousGenerationCommand cmd = new VideoGeneratorAdapter.ContinuousGenerationCommand(
                    901L, 1, 1, 30, VideoResolution.P720, AspectRatioCode.LANDSCAPE_16_9,
                    scenes, refs, sceneRefMap, null, "kling-native", true, true
            );

            AtomicReference<String> submittedId = new AtomicReference<>();
            VideoGeneratorAdapter.CutGenerationResult res = adapter.generateContinuous(cmd, new VideoGeneratorAdapter.CutTaskTracker() {
                @Override
                public void onTaskSubmitted(String taskId) {
                    submittedId.set(taskId);
                }
            });

            assertThat(postCount.get()).isEqualTo(1);
            assertThat(submittedId.get()).isEqualTo("k4-cont-task-1");
            assertThat(res.interactionId()).isEqualTo("k4-cont-task-1");
            assertThat(res.costUsd()).isEqualByComparingTo(new BigDecimal("4.7100"));
            assertThat(res.providerSummary()).contains("kling-continuous").contains("omni-multishot-3ref").contains("30s");

            JsonNode sent = objectMapper.readTree(lastBody.get());
            assertThat(sent.path("settings").path("duration").asInt()).isEqualTo(30);
            assertThat(sent.path("settings").path("audio").asText()).isEqualTo("native");
            assertThat(sent.path("contents")).hasSize(4); // 1 prompt + 3 refer_images
            String promptText = sent.path("contents").get(0).path("text").asText();
            assertThat(promptText).contains("[Asset Roles]").contains("@ref_1").contains("@ref_2").contains("@ref_3");
            assertThat(promptText).contains("[Continuous Story Film — 30s");
            assertThat(promptText).contains("0-5s:").contains("5-10s:").contains("25-30s:");
            assertThat(promptText).contains("no background music").contains("\"충남도립대학교\"");
            assertThat(promptText.length()).isLessThanOrEqualTo(2400);

            // 재시도 이어받기: resumableTaskId가 있으면 새 POST 제출 없이(postCount 유지=1) 결과만 수령
            VideoGeneratorAdapter.CutGenerationResult resumed = adapter.generateContinuous(cmd, new VideoGeneratorAdapter.CutTaskTracker() {
                @Override
                public String resumableTaskId() {
                    return "k4-cont-task-1";
                }
            });
            assertThat(postCount.get()).isEqualTo(1);
            assertThat(resumed.interactionId()).isEqualTo("k4-cont-task-1");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void continuousFullJobPersistsV7SourceColumnsAndSupportsZeroCostPartialRegen() throws Exception {
        User requester = createUser(UserRole.REQUESTER);
        User reviewer = createUser(UserRole.REVIEWER);

        MvcResult created = mockMvc.perform(post("/api/v1/requests")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "title": "2027 컴퓨터공학과 캠퍼스 스토리 시나리오",
                                  "dept": "컴퓨터공학과",
                                  "purpose": "고3 수험생이 충남도립대 캠퍼스와 실습실을 체험하며 꿈을 확신하는 기승전결 스토리",
                                  "durationSec": 30,
                                  "resolution": "720p",
                                  "aspectRatio": "16:9",
                                  "bgmPreset": "campus_bright",
                                  "scriptMode": "AI",
                                  "scriptText": "",
                                  "ttsVoice": "ko_female_bright",
                                  "subtitleStyle": "clean_white",
                                  "showAiWatermark": true,
                                  "desiredPublishDate": "2027-01-20",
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
                                  "title": "2027 컴퓨터공학과 캠퍼스 스토리 시나리오",
                                  "dept": "컴퓨터공학과",
                                  "purpose": "고3 수험생이 충남도립대 캠퍼스와 실습실을 체험하며 꿈을 확신하는 기승전결 스토리",
                                  "durationSec": 30,
                                  "resolution": "720p",
                                  "aspectRatio": "16:9",
                                  "bgmPreset": "campus_bright",
                                  "scriptMode": "AI",
                                  "scriptText": "",
                                  "selectedFacts": ["전액장학금", "취업 지원"],
                                  "clarifyAnswers": {}
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.proposals[1].name").value("스토리 시나리오 · 드라마형"))
                .andReturn();

        String storyPropId = JsonPath.read(propRes.getResponse().getContentAsString(), "$.proposals[1].id");
        mockMvc.perform(post("/api/v1/requests/" + reqId + "/proposals/" + storyPropId + "/select")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"resolution\":\"720p\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("QUEUED"));

        assertThat(pipelineJobWorker.processNextQueuedJob()).isTrue();

        // V7 pipeline_jobs 원본 추적 컬럼(source_task_id, source_video_key, source_duration_sec) 확인
        Map<String, Object> jobRow = jdbcTemplate.queryForMap(
                "SELECT status, source_task_id, source_video_key, source_duration_sec FROM pipeline_jobs WHERE request_id = ? AND target_version = 1",
                reqId);
        assertThat(jobRow.get("status")).isEqualTo("DONE");
        assertThat((String) jobRow.get("source_task_id")).startsWith("stub-kling-cont-");
        assertThat((String) jobRow.get("source_video_key")).startsWith("videos/");
        assertThat(((Number) jobRow.get("source_duration_sec")).intValue()).isEqualTo(30);

        String clipsPreview = jdbcTemplate.queryForObject(
                "SELECT preview_text FROM job_steps WHERE request_id = ? AND step = 'CLIPS'",
                String.class, reqId);
        assertThat(clipsPreview).contains("30초 연속 멀티샷 1편");

        // 6개 컷 행 모두 DONE 및 총 비용 정확히 $4.7100(30초 × $0.157) 일치 확인
        Integer doneCuts = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM job_cut_tasks WHERE request_id = ? AND version = 1 AND status = 'DONE'",
                Integer.class, reqId);
        assertThat(doneCuts).isEqualTo(6);
        BigDecimal v1CutSum = jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(cost_usd), 0) FROM job_cut_tasks WHERE request_id = ? AND version = 1",
                BigDecimal.class, reqId);
        assertThat(v1CutSum).isEqualByComparingTo(new BigDecimal("4.7100"));

        // S06 3번 컷만 부분 재생성 -> 1·2·4·5·6번은 $0 재사용, 3번만 5초($0.7850) 신규 과금
        String v1Cut3Id = jdbcTemplate.queryForObject(
                "SELECT interaction_id FROM job_cut_tasks WHERE request_id = ? AND version = 1 AND scene_no = 3",
                String.class, reqId);
        mockMvc.perform(post("/api/v1/requests/" + reqId + "/regenerate")
                        .header("Authorization", bearer(reviewer))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"target\":\"CLIPS\",\"sceneNos\":[3],\"resolution\":\"720p\",\"comment\":\"3번 구간 실습실 보강\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currentVersion").value(2));

        assertThat(pipelineJobWorker.processNextQueuedJob()).isTrue();

        BigDecimal v2ReusedCost = jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(cost_usd), 0) FROM job_cut_tasks WHERE request_id = ? AND version = 2 AND scene_no <> 3",
                BigDecimal.class, reqId);
        Map<String, Object> v2Cut3 = jdbcTemplate.queryForMap(
                "SELECT interaction_id, cost_usd FROM job_cut_tasks WHERE request_id = ? AND version = 2 AND scene_no = 3",
                reqId);
        assertThat(v2ReusedCost).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(v2Cut3.get("interaction_id")).isNotEqualTo(v1Cut3Id);
        assertThat((BigDecimal) v2Cut3.get("cost_usd")).isEqualByComparingTo(new BigDecimal("0.7850"));
    }

    private static List<ProposalSceneDto> buildMockScenes(int count) {
        List<ProposalSceneDto> list = new ArrayList<>();
        for (int i = 1; i <= count; i++) {
            int start = (i - 1) * 5;
            list.add(new ProposalSceneDto(
                    i,
                    5,
                    String.format("00:%02d~00:%02d", start, start + 5),
                    "장면 " + i,
                    "#1B365D",
                    null,
                    "충남도립대학교 컴퓨터공학과 " + i + "번째 이야기!",
                    "Cinematic shot of Korean university campus scene " + i + ", widescreen 16:9, golden hour lighting",
                    null
            ));
        }
        return list;
    }
}
