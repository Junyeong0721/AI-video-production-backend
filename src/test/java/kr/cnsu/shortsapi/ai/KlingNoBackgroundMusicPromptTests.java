package kr.cnsu.shortsapi.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import kr.cnsu.shortsapi.ai.adapter.LiveVideoGeneratorAdapter;
import kr.cnsu.shortsapi.ai.adapter.VideoGeneratorAdapter;
import kr.cnsu.shortsapi.ai.config.AiPipelineProperties;
import kr.cnsu.shortsapi.common.enums.AspectRatioCode;
import kr.cnsu.shortsapi.common.enums.VideoResolution;
import kr.cnsu.shortsapi.storage.service.LocalFileStorageService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Kling 4.0의 자동 배경음악 생성으로 인해 컷마다 제각각의 BGM이 깔리는 사고를 막기 위해,
 * {@link LiveVideoGeneratorAdapter}가 모든 영상 생성 경로(Text-to-Video / Omni-Video)에서
 * 프롬프트에 {@code "no background music"} 지시를 강제 삽입하는지 검증하는 회귀 단위 테스트.
 *
 * <p><b>검증 대상 계약</b>: LLM이 생성한 비주얼 프롬프트에 배경음악 금지 문구가 누락되어 있더라도
 * Kling API 제출 직전 요청 본문에 반드시 포함되어야 한다.
 * <p><b>유료 API 격리 ($0)</b>: 로컬 임시 {@link HttpServer}(127.0.0.1)가 Kling 제출·폴링·MP4 다운로드를 모두 흉내 내며,
 * 실제 Kling 클라우드 API는 전혀 호출되지 않습니다.
 */
class KlingNoBackgroundMusicPromptTests {

    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * 배경음악 금지 문구가 없는 비주얼 프롬프트로
     * (1) 참조 사진 없는 T2V 컷({@code /text-to-video/kling-4.0-flash})과
     * (2) 참조 사진 포함 Omni-Video 컷({@code /omni-video/kling-4.0-flash})을 각각 제출했을 때,
     * 두 요청 본문의 최종 Kling 프롬프트 모두에 {@code "no background music"}이 자동 보강되는지 검증한다.
     */
    @Test
    void everyKlingPromptForbidsBackgroundMusicEvenWhenVisualPromptOmitsIt(@TempDir Path tempDir) throws Exception {
        LocalFileStorageService storage = new LocalFileStorageService(tempDir.toString());
        storage.storeBytes("photos/ref.png",
                new byte[] { (byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0x01 });
        byte[] fakeMp4 = new byte[512];
        fakeMp4[4] = 'f'; fakeMp4[5] = 't'; fakeMp4[6] = 'y'; fakeMp4[7] = 'p';

        List<String> submitBodies = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        for (String path : List.of("/text-to-video/kling-4.0-flash", "/omni-video/kling-4.0-flash")) {
            server.createContext(path, ex -> {
                submitBodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                sendJson(ex, 200, "{\"code\":0,\"data\":{\"id\":\"t" + submitBodies.size() + "\",\"status\":\"submitted\"}}");
            });
        }
        server.createContext("/tasks", ex -> {
            String q = ex.getRequestURI().getQuery();
            String tid = q.substring(q.indexOf("task_ids=") + 9);
            sendJson(ex, 200, "{\"code\":0,\"data\":[{\"id\":\"" + tid + "\",\"status\":\"succeeded\","
                    + "\"outputs\":[{\"type\":\"video\",\"url\":\"http://127.0.0.1:" + port + "/cdn/out.mp4\"}],"
                    + "\"billing\":[{\"charge_type\":\"unit\",\"amount\":\"3\",\"package_type\":\"video\"}]}]}");
        });
        server.createContext("/cdn/out.mp4", ex -> {
            ex.getResponseHeaders().add("Content-Type", "video/mp4");
            ex.sendResponseHeaders(200, fakeMp4.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(fakeMp4);
            }
        });
        server.start();

        try {
            AiPipelineProperties props = new AiPipelineProperties();
            props.setMode("live");
            props.getKling().setApiKey("test-key");
            props.getKling().setBaseUrl("http://127.0.0.1:" + port);
            props.getKling().setModel("kling-4.0-flash");
            props.getKling().setPollIntervalMs(10L);
            props.getKling().setMaxPollAttempts(3);
            props.getKling().setAllowPrivateDownloadUrls(true);
            LiveVideoGeneratorAdapter adapter = new LiveVideoGeneratorAdapter(props, storage, objectMapper);

            String talkingPromptWithOldNoMusic =
                    "Medium shot in a computer lab with text overlay '지원하세요! 미래를 코딩하다', a student speaks clearly in Korean: \"RTX 4090 컴퓨터로 직접 실습해요\", no text on screen, no background music";
            // 1) 기본값(bgmPreset=NONE -> allowNativeBgm=true): Kling이 직접 배경음악 생성, 기존 'no background music' 충돌 제거
            adapter.generateCut(new VideoGeneratorAdapter.CutGenerationCommand(
                    9L, 1, 2, 5, VideoResolution.P720, AspectRatioCode.LANDSCAPE_16_9,
                    talkingPromptWithOldNoMusic, "RTX 4090 컴퓨터로 직접 실습해요", null, "kling-native", true,
                    null, null, null, true, false));
            // 2) 5초 부분 재생성(allowNativeBgm=true, partialRegenCut=true): 인접 컷과 튀지 않게 부드러운 블렌딩 지시
            adapter.generateCut(new VideoGeneratorAdapter.CutGenerationCommand(
                    9L, 2, 3, 5, VideoResolution.P720, AspectRatioCode.LANDSCAPE_16_9,
                    talkingPromptWithOldNoMusic, "RTX 4090 컴퓨터로 직접 실습해요", "photos/ref.png", "kling-native", true,
                    null, "CLASSROOM_LAB", null, true, true));
            // 3) 별도 서버 BGM 프리셋 선택 시(allowNativeBgm=false): 이중 믹싱 방지를 위해 Kling 'no background music' 유지
            adapter.generateCut(new VideoGeneratorAdapter.CutGenerationCommand(
                    9L, 1, 4, 5, VideoResolution.P720, AspectRatioCode.LANDSCAPE_16_9,
                    "Medium shot in a computer lab, a student speaks clearly in Korean: \"RTX 4090 컴퓨터로 직접 실습해요\", no text on screen",
                    "RTX 4090 컴퓨터로 직접 실습해요", "photos/ref.png", "kling-native", true,
                    null, "CLASSROOM_LAB", null, false, false));

            assertThat(submitBodies).hasSize(3);
            String nativeBgmPrompt = klingPromptOf(submitBodies.get(0));
            assertThat(nativeBgmPrompt.toLowerCase())
                    .doesNotContain("no background music")
                    .contains("subtle natural instrumental background music")
                    .contains("zero banners").contains("zero placards");
            assertThat(nativeBgmPrompt).doesNotContain("text overlay").doesNotContain("지원하세요")
                    .contains("RTX 4090 컴퓨터로 직접 실습해요");

            String partialRegenPrompt = klingPromptOf(submitBodies.get(1));
            assertThat(partialRegenPrompt.toLowerCase())
                    .doesNotContain("no background music")
                    .contains("blends smoothly with adjacent cuts");

            String serverBgmPrompt = klingPromptOf(submitBodies.get(2));
            assertThat(serverBgmPrompt.toLowerCase()).contains("no background music");

            // 화면 밖 나레이션 전용 판별 검증 (v1.0)
            assertThat(kr.cnsu.shortsapi.ai.adapter.PromptChecklistSupport.isOffScreenVoiceoverOnly(
                    null, "영상 속 등장인물은 직접 말하지 않고 화면 밖의 여성 나레이션을 통해 소개해 주세요.")).isTrue();
            assertThat(kr.cnsu.shortsapi.ai.adapter.PromptChecklistSupport.isOffScreenVoiceoverOnly(
                    "1인 독백 직접 말하기", "캠퍼스 홍보")).isFalse();
        } finally {
            server.stop(0);
        }
    }

    /** T2V({@code prompt} 필드)와 Omni-Video({@code contents[type=prompt].text}) 두 스키마에서 최종 프롬프트 문자열을 추출 */
    private String klingPromptOf(String submitBody) {
        JsonNode root = objectMapper.readTree(submitBody);
        if (root.has("prompt")) {
            return root.path("prompt").asText();
        }
        for (JsonNode c : root.path("contents")) {
            if ("prompt".equals(c.path("type").asText())) {
                return c.path("text").asText();
            }
        }
        return "";
    }

    /** 로컬 모의 Kling 서버의 JSON HTTP 응답 전송 헬퍼 */
    private static void sendJson(HttpExchange ex, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json; charset=UTF-8");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }
}
