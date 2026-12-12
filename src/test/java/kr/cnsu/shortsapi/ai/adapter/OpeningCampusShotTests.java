package kr.cnsu.shortsapi.ai.adapter;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import kr.cnsu.shortsapi.ai.config.AiPipelineProperties;
import kr.cnsu.shortsapi.common.enums.AspectRatioCode;
import kr.cnsu.shortsapi.common.enums.BgmPresetCode;
import kr.cnsu.shortsapi.common.enums.ScriptMode;
import kr.cnsu.shortsapi.common.enums.VideoResolution;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

/** 1컷(오프닝)은 사람 없이 캠퍼스 전경만 보여야 합니다(학생 뒷모습 등장 방지). */
class OpeningCampusShotTests {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void openingCutSafetyTagsDoNotInvitePeople() {
        String out = LiveScriptPlannerAdapter.enforceVisualPromptSafety(
                "Cinematic aerial drone shot rising over the campus", AspectRatioCode.LANDSCAPE_16_9,
                false, false, "He", null, "저는 충남도립대학교 컴퓨터공학과 학생이에요");
        assertThat(out).doesNotContain("college students");
        assertThat(out).contains("no people in the foreground");
        assertThat(out).contains("no high school uniforms");
    }

    @Test
    void klingOpeningCutIsCampusScenerOnly() {
        String llm = "Cinematic aerial drone shot over campus, a student with a backpack stands looking at the campus, "
                + "college students in casual clothes or college varsity jackets, no high school uniforms";
        String out = LiveVideoGeneratorAdapter.enforceOpeningCampusOnly(llm, 1);
        assertThat(out).doesNotContain("college students");
        assertThat(out).contains("no people in the foreground").contains("no person seen from behind");

        assertThat(LiveVideoGeneratorAdapter.enforceOpeningCampusOnly(llm, 2)).isEqualTo(llm);
    }

    @Test
    void scriptPromptTellsLlmOpeningHasNoPeople() throws Exception {
        List<String> bodies = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", ex -> {
            bodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String content = """
                    {"proposals":[{"code":"A","name":"A안 · 직구형","tone":"밝은 톤","scenes":[
                      {"sceneNo":1,"label":"캠퍼스 오프닝","narrationKo":"충남도립대학교 컴퓨터공학과예요!","visualPromptEn":"Aerial drone shot over campus"},
                      {"sceneNo":2,"label":"실습실","narrationKo":"최신 컴퓨터로 직접 실습해요","visualPromptEn":"Student in lab"},
                      {"sceneNo":3,"label":"엔딩","narrationKo":"충남도립대에서 만나요!","visualPromptEn":"Student waving"}
                    ]}]}
                    """;
            byte[] bytes = objectMapper.writeValueAsString(Map.of(
                    "choices", List.of(Map.of("message", Map.of("role", "assistant", "content", content)))))
                    .getBytes(StandardCharsets.UTF_8);
            send(ex, bytes);
        });
        server.start();
        try {
            AiPipelineProperties props = new AiPipelineProperties();
            props.setMode("stub");
            props.getLlm().setMode("live");
            props.getLlm().setProvider("ollama");
            props.getLlm().setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
            var plan = new LiveScriptPlannerAdapter(props, objectMapper).generateProposals(
                    new ScriptPlannerAdapter.ProposalCommand(
                            4L, "컴공과 홍보", "컴퓨터공학과", "입시 홍보", 15,
                            VideoResolution.P720, AspectRatioCode.LANDSCAPE_16_9, BgmPresetCode.CAMPUS_BRIGHT,
                            ScriptMode.AI, "", List.of(),
                            Map.of("voiceAndDialogueStyle", List.of("주인공이 직접 말하기")), "kling-native"));

            assertThat(bodies.get(0)).contains("1번 컷은 사람 없이");
            assertThat(plan.proposals().get(0).scenes().get(0).visualPromptEn()).doesNotContain("college students");
        } finally {
            server.stop(0);
        }
    }

    private static void send(HttpExchange ex, byte[] bytes) throws IOException {
        ex.getResponseHeaders().add("Content-Type", "application/json; charset=UTF-8");
        ex.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }
}
