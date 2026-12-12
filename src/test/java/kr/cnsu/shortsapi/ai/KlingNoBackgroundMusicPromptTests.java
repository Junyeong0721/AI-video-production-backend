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
 * Kling 4.0은 기본으로 배경음악을 넣을 수 있고, 끄는 방법은 프롬프트의 "no background music"뿐입니다.
 * 컷마다 서로 다른 음악이 깔리지 않도록, LLM이 그 문구를 빠뜨려도 Kling 요청 프롬프트에 항상 들어가는지 검증합니다.
 */
class KlingNoBackgroundMusicPromptTests {

    private final ObjectMapper objectMapper = new ObjectMapper();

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

            String talkingPromptWithoutMusicRule =
                    "Medium shot in a computer lab, a student speaks clearly in Korean: \"RTX 4090 컴퓨터로 직접 실습해요\", no text on screen";
            // 사진 없는 컷(text-to-video)
            adapter.generateCut(new VideoGeneratorAdapter.CutGenerationCommand(
                    9L, 1, 2, 5, VideoResolution.P720, AspectRatioCode.LANDSCAPE_16_9,
                    talkingPromptWithoutMusicRule, "RTX 4090 컴퓨터로 직접 실습해요", null, "kling-native", true));
            // 사진 참조 컷(omni-video)
            adapter.generateCut(new VideoGeneratorAdapter.CutGenerationCommand(
                    9L, 1, 3, 5, VideoResolution.P720, AspectRatioCode.LANDSCAPE_16_9,
                    talkingPromptWithoutMusicRule, "RTX 4090 컴퓨터로 직접 실습해요", "photos/ref.png", "kling-native", true));

            assertThat(submitBodies).hasSize(2);
            for (String body : submitBodies) {
                assertThat(klingPromptOf(body).toLowerCase()).contains("no background music");
            }
        } finally {
            server.stop(0);
        }
    }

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

    private static void sendJson(HttpExchange ex, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json; charset=UTF-8");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }
}
