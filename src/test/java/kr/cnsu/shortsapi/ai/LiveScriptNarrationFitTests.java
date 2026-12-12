package kr.cnsu.shortsapi.ai;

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
import java.util.function.Function;
import kr.cnsu.shortsapi.ai.adapter.LiveScriptPlannerAdapter;
import kr.cnsu.shortsapi.ai.adapter.ScriptPlannerAdapter;
import kr.cnsu.shortsapi.ai.config.AiPipelineProperties;
import kr.cnsu.shortsapi.common.enums.AspectRatioCode;
import kr.cnsu.shortsapi.common.enums.BgmPresetCode;
import kr.cnsu.shortsapi.common.enums.ScriptMode;
import kr.cnsu.shortsapi.common.enums.VideoResolution;
import kr.cnsu.shortsapi.request.dto.ProposalSceneDto;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

/**
 * 로컬 LLM이 컷 대사를 21자보다 길게 쓰거나 다음 컷으로 이어지는 미완성 문장으로 쓰면,
 * 잘라서 "…공부할 수"처럼 끝내지 않고 해당 컷만 LLM에게 다시 쓰게 하는지 검증합니다.
 */
class LiveScriptNarrationFitTests {

    private final ObjectMapper objectMapper = new ObjectMapper();

    private static final String PROPOSAL_JSON = """
            {"proposals":[
              {"code":"A","name":"A안 · 컴공 직구형","tone":"밝은 쇼츠 톤","scenes":[
                {"sceneNo":1,"label":"캠퍼스 오프닝","narrationKo":"안녕하세요, 저는 충남도립대학교 컴퓨터공학과 학생입니다.","visualPromptEn":"Aerial drone shot over campus."},
                {"sceneNo":2,"label":"기숙사 생활","narrationKo":"편안한 기숙사에서 휴식을 취하며 공부할 수","visualPromptEn":"Student studying in a dorm room."},
                {"sceneNo":3,"label":"지원 엔딩","narrationKo":"충남도립대 컴퓨터공학과에서 만나요!","visualPromptEn":"Student waving on campus lawn."}
              ]}
            ]}
            """;

    @Test
    void detectsTooLongAndUnfinishedNarration() {
        assertThat(LiveScriptPlannerAdapter.needsNarrationRewrite("편안한 기숙사에서 휴식을 취하며 공부할 수", 21)).isTrue();
        assertThat(LiveScriptPlannerAdapter.needsNarrationRewrite("등록금 걱정 없이 전액 장학금으로 공부하고", 21)).isTrue();
        assertThat(LiveScriptPlannerAdapter.needsNarrationRewrite("4090 그래픽카드로 최신 기술을 직접", 21)).isTrue();
        assertThat(LiveScriptPlannerAdapter.needsNarrationRewrite(
                "안녕하세요, 저는 충남도립대학교 컴퓨터공학과 학생입니다.", 21)).isTrue();

        assertThat(LiveScriptPlannerAdapter.needsNarrationRewrite("충남도립대 컴퓨터공학과에서 만나요!", 21)).isFalse();
        assertThat(LiveScriptPlannerAdapter.needsNarrationRewrite("C학점 이상이면 등록금 전액 장학금이에요", 21)).isFalse();
        assertThat(LiveScriptPlannerAdapter.needsNarrationRewrite("등록금 0원, 호텔조리제빵학과!", 21)).isFalse();
        assertThat(LiveScriptPlannerAdapter.needsNarrationRewrite("취업률 73.6%를 기록했습니다.", 21)).isFalse();
    }

    @Test
    void rewritesOnlyOffendingCutsWithLlmInsteadOfCuttingMidSentence() throws Exception {
        List<String> bodies = new CopyOnWriteArrayList<>();
        HttpServer server = startLlm(bodies, n -> n == 1 ? PROPOSAL_JSON : """
                {"lines":[
                  {"id":"A-1","text":"저는 충남도립대학교 컴퓨터공학과 학생이에요"},
                  {"id":"A-2","text":"편안한 기숙사에서 공부에 집중해요"}
                ]}
                """);
        try {
            var plan = adapter(server).generateProposals(command());
            List<ProposalSceneDto> a = plan.proposals().get(0).scenes();

            assertThat(bodies).hasSize(2);
            assertThat(bodies.get(0)).contains("다음 컷으로 이어지는 문장");
            // 말하는 컷은 손·풍경 클로즈업으로 시작하지 말고 첫 1초부터 인물이 말하게 지시
            assertThat(bodies.get(0)).contains("첫 1초부터");
            assertThat(bodies.get(1)).contains("A-1 | ").contains("A-2 | ").doesNotContain("A-3 | ");

            assertThat(a.get(0).narrationKo()).isEqualTo("저는 충남도립대학교 컴퓨터공학과 학생이에요");
            assertThat(a.get(1).narrationKo()).isEqualTo("편안한 기숙사에서 공부에 집중해요");
            assertThat(a.get(2).narrationKo()).isEqualTo("충남도립대 컴퓨터공학과에서 만나요!");
            // 말하는 영상이면 Kling 음성 지시에도 고친 대사가 들어가야 함
            assertThat(a.get(1).visualPromptEn()).contains("편안한 기숙사에서 공부에 집중해요")
                    .doesNotContain("공부할 수\"");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void retriesStillBadLinesOnceMoreThenFallsBackWithoutFailing() throws Exception {
        List<String> bodies = new CopyOnWriteArrayList<>();
        HttpServer server = startLlm(bodies, n -> switch (n) {
            case 1 -> PROPOSAL_JSON;
            case 2 -> """
                    {"lines":[
                      {"id":"A-1","text":"저는 충남도립대학교 컴퓨터공학과 학생이에요"},
                      {"id":"A-2","text":"기숙사에서 편하게 쉬면서 공부도 할 수"}
                    ]}
                    """;
            default -> "{\"oops\":true}";
        });
        try {
            var plan = adapter(server).generateProposals(command());
            List<ProposalSceneDto> a = plan.proposals().get(0).scenes();

            assertThat(bodies).hasSize(3);
            assertThat(bodies.get(2)).contains("A-2 | ").doesNotContain("A-1 | ");
            assertThat(a.get(0).narrationKo()).isEqualTo("저는 충남도립대학교 컴퓨터공학과 학생이에요");
            long nonSpace = a.get(1).narrationKo().chars().filter(ch -> !Character.isWhitespace(ch)).count();
            assertThat(nonSpace).isLessThanOrEqualTo(21);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rewriteCallFailureKeepsProposalsWorking() throws Exception {
        List<String> bodies = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", ex -> {
            bodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            if (bodies.size() == 1) {
                sendJson(ex, 200, wrap(PROPOSAL_JSON));
            } else {
                sendJson(ex, 500, "{\"error\":\"boom\"}");
            }
        });
        server.start();
        try {
            var plan = adapter(server).generateProposals(command());
            assertThat(plan.proposals()).hasSize(3);
            long nonSpace = plan.proposals().get(0).scenes().get(0).narrationKo()
                    .chars().filter(ch -> !Character.isWhitespace(ch)).count();
            assertThat(nonSpace).isLessThanOrEqualTo(21);
        } finally {
            server.stop(0);
        }
    }

    private HttpServer startLlm(List<String> bodies, Function<Integer, String> contentForCall) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", ex -> {
            bodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            sendJson(ex, 200, wrap(contentForCall.apply(bodies.size())));
        });
        server.start();
        return server;
    }

    private String wrap(String content) {
        try {
            return objectMapper.writeValueAsString(Map.of(
                    "choices", List.of(Map.of("message", Map.of("role", "assistant", "content", content)))));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private LiveScriptPlannerAdapter adapter(HttpServer server) {
        AiPipelineProperties props = new AiPipelineProperties();
        props.setMode("stub");
        props.getLlm().setMode("live");
        props.getLlm().setProvider("ollama");
        props.getLlm().setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
        return new LiveScriptPlannerAdapter(props, objectMapper);
    }

    private static ScriptPlannerAdapter.ProposalCommand command() {
        return new ScriptPlannerAdapter.ProposalCommand(
                7L, "컴공과 홍보", "컴퓨터공학과", "입시 홍보", 15,
                VideoResolution.P720, AspectRatioCode.LANDSCAPE_16_9, BgmPresetCode.CAMPUS_BRIGHT,
                ScriptMode.AI, "", List.of("전액 장학금"),
                Map.of("voiceAndDialogueStyle", List.of("주인공이 직접 말하기"),
                        "charactersAndOutfit", List.of("대학생(남)")),
                "kling-native");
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
