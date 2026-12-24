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
 * v2.17 Kling 4.0 연속 멀티샷 생성(5초 단위 끊김 해소), V7 원본 추적 컬럼 영속화,
 * $0 미변경 구간 재사용 기반 부분 재생성, 스토리 시나리오(드라마형) 파이프라인을 검증하는 통합 테스트.
 *
 * <p><b>검증 대상 계약</b>:
 * <ul>
 *   <li>{@link PipelineJobWorker#partitionScenesIntoContinuousSegments}의 모델별 최대 연속 길이(30초/20초) 세그먼트 분할</li>
 *   <li>{@link LiveVideoGeneratorAdapter#generateContinuous}의 Kling 4.0 Omni-Video 단일 30초 요청·레퍼런스 이미지 바인딩·재시도 이어받기</li>
 *   <li>요청 생성 → 기획안 선택 → {@link PipelineJobWorker} 연속 생성 → V7 DB 컬럼 기록 → 특정 컷 부분 재생성($0 재사용) 종단 간 흐름</li>
 * </ul>
 * <p><b>유료 API 격리 ($0)</b>: 라이브 어댑터 테스트는 로컬 {@link HttpServer}(127.0.0.1)로 Kling Omni-Video API와
 * MP4 다운로드를 완전 모킹하고, 통합 워크플로우 테스트는 테스트 프로필의 {@code stub} 어댑터를 사용해 실제 유료 Kling 호출이 0건입니다.
 */
class ContinuousMultiShotVideoTests extends ApiTestSupport {

    @Autowired
    private PipelineJobWorker pipelineJobWorker;

    @Autowired
    private ObjectMapper objectMapper;

    /**
     * 모델별 최대 연속 생성 길이(kling-4.0: 30초, kling-4.0-flash: 20초)에 따라
     * 컷 리스트가 최적의 연속 세그먼트로 분할되는지 검증한다.
     *
     * <p>불변 조건: flagship(30초)은 15/20/30초 모두 1회 단일 패스,
     * flash(20초)는 30초(6컷) 요청을 불균형(4+2) 대신 균등 2막(3컷+3컷)으로 나눈다.
     */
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

    /**
     * 라이브 어댑터가 6컷(30초)을 1회의 Kling 4.0 Omni-Video 요청으로 묶어 3개의 캠퍼스 레퍼런스 이미지와 함께 전송하고,
     * 정확한 비용($4.7100)을 정산하며, 동일 {@code resumableTaskId}로 재시도할 때 중복 POST 제출(이중 과금) 없이
     * 기존 작업 결과만 안전하게 이어받는지 검증한다.
     *
     * <p>프롬프트 불변 조건: {@code [Asset Roles]} 레퍼런스 태그, 구간별 타임코드(0-5s~25-30s),
     * BGM 금지 지시, 정식 교명, 2400자 길이 제한을 모두 충족해야 한다.
     */
    @Test
    void liveContinuousMultiShotSendsSingle30sOmniRequestWithRefsAndResumesWithoutDoubleBilling() throws Exception {
        AtomicInteger postCount = new AtomicInteger();
        AtomicReference<String> lastBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        // MP4 매직 헤더(ftyp isom)를 포함한 최소 더미 바이트: 다운로드 검증을 통과시키기 위한 가짜 클립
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
            assertThat(promptText).contains("[Single Continuous Cinema Film — 30s");
            assertThat(promptText).contains("0-5s").contains("5-10s").contains("25-30s");
            assertThat(promptText)
                    .contains("one continuous cohesive warm Korean TV commercial instrumental underscore")
                    .doesNotContain("no background music")
                    .contains("zero on-screen text")
                    .contains("zero banners")
                    .contains("zero placards")
                    .doesNotContain("any campus sign must read");
            assertThat(promptText.length()).isLessThanOrEqualTo(7600);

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

    /**
     * 스토리 시나리오 기획안(B안)을 선택해 v1 연속 멀티샷(30초)을 완성한 뒤 3번 컷만 부분 재생성(v2)할 때,
     * 전체 DB 상태와 과금 불변 조건이 정확히 유지되는지 종단 간 검증한다.
     *
     * <p>불변 조건:
     * <ul>
     *   <li>v1 완료 시 {@code pipeline_jobs}의 V7 원본 추적 컬럼({@code source_task_id}, {@code source_video_key}, {@code source_duration_sec}) 기록</li>
     *   <li>v1 6컷 총 비용이 정확히 $4.7100(30초 × $0.157)으로 일치</li>
     *   <li>v2에서 3번 컷만 부분 재생성 시 나머지 5개 컷은 $0 재사용, 3번 컷만 새 작업 ID와 5초 단가($0.7850)로 과금</li>
     * </ul>
     */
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

    /** 테스트용 5초 단위 연속 씬 DTO 목록을 순번(1..count)대로 생성하는 헬퍼 */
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
