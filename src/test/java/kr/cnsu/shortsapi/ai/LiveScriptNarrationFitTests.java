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
 * 로컬 LLM이 5초 컷 분량(공백 제외 21자)을 초과하거나 다음 컷으로 이어지는 미완성 어미("…공부할 수")로 대사를 생성했을 때,
 * 기계적으로 글자만 뚝 잘라내지 않고 문제가 있는 컷만 골라 LLM에 자연스러운 재작성을 요청하는지 검증하는 테스트.
 *
 * <p><b>검증 대상 계약</b>:
 * <ul>
 *   <li>{@link LiveScriptPlannerAdapter#needsNarrationRewrite}의 장문·미완성 어미 탐지 정확도</li>
 *   <li>문제가 있는 컷(A-1, A-2)만 선별해 재작성 요청하고 정상 컷(A-3)은 보존하는 동작 및 Kling 대사 지시 동기화</li>
 *   <li>재작성 1차 결과가 여전히 기준 미달일 때 1회 추가 재시도 후 안전 폴백(글자 수 제한 보장)</li>
 *   <li>재작성 HTTP 500 장애 발생 시 전체 기획안 생성이 중단되지 않고 안전 절단으로 완료되는 내결함성</li>
 * </ul>
 * <p><b>유료 API 격리 ($0)</b>: 로컬 임시 {@link HttpServer}(127.0.0.1)를 Ollama 호환 mock 서버로 띄우고
 * 파이프라인 모드를 {@code stub}으로 유지해 실제 Kling/유료 LLM 호출이 0건입니다.
 */
class LiveScriptNarrationFitTests {

    private final ObjectMapper objectMapper = new ObjectMapper();

    /** 1번 컷(21자 초과)과 2번 컷(미완성 어미 "공부할 수")에 결함이 있고 3번 컷만 정상인 테스트용 LLM 1차 응답 */
    private static final String PROPOSAL_JSON = """
            {"proposals":[
              {"code":"A","name":"A안 · 컴공 직구형","tone":"밝은 쇼츠 톤","scenes":[
                {"sceneNo":1,"label":"캠퍼스 오프닝","narrationKo":"안녕하세요, 저는 충남도립대학교 컴퓨터공학과 학생입니다.","visualPromptEn":"Aerial drone shot over campus."},
                {"sceneNo":2,"label":"기숙사 생활","narrationKo":"편안한 기숙사에서 휴식을 취하며 공부할 수","visualPromptEn":"Student studying in a dorm room."},
                {"sceneNo":3,"label":"지원 엔딩","narrationKo":"충남도립대 컴퓨터공학과에서 만나요!","visualPromptEn":"Student waving on campus lawn."}
              ]}
            ]}
            """;

    /**
     * 5초 컷 대사 품질 판정기({@code needsNarrationRewrite})가
     * 미완성 종결("…공부할 수", "…공부하고", "…직접") 및 21자 초과 장문은 재작성 대상({@code true})으로 잡고,
     * 21자 이내의 완결형 문장/감탄문은 정상({@code false})으로 통과시키는지 검증한다.
     */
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

    /**
     * 1차 기획 응답에서 결함이 있는 컷(A-1, A-2)만 추려 2차 LLM 재작성을 호출하고 정상 컷(A-3)은 재요청하지 않으며,
     * 재작성된 새 대사가 자막({@code narrationKo})뿐 아니라 Kling 발화 프롬프트({@code visualPromptEn})에도
     * 함께 반영되는지 검증한다.
     */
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

    /**
     * 1차 재작성 후에도 여전히 미완성으로 남은 컷(A-2)만 골라 한 번 더 재시도(총 3회 호출)하되,
     * 2차 재작성 응답마저 깨진 JSON이면 무한 루프나 예외 없이 안전한 21자 이하 폴백으로 마무리하는지 검증한다.
     */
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

    /**
     * 2차 대사 재작성 LLM 호출이 HTTP 500 오류로 실패하더라도 전체 기획안 생성 요청이 실패하지 않고,
     * 3개 기획안 구조를 유지하면서 21자 이하 안전 절단 결과로 복원되는지 검증한다.
     */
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

    /** 호출 회차별(1차 기획 / 2·3차 재작성) 응답을 주입할 수 있는 로컬 모의 Ollama HTTP 서버 기동 헬퍼 */
    private HttpServer startLlm(List<String> bodies, Function<Integer, String> contentForCall) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", ex -> {
            bodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            sendJson(ex, 200, wrap(contentForCall.apply(bodies.size())));
        });
        server.start();
        return server;
    }

    /** 어시스턴트 JSON 문자열을 OpenAI Chat Completions 표준 응답 포맷으로 감싸는 헬퍼 */
    private String wrap(String content) {
        try {
            return objectMapper.writeValueAsString(Map.of(
                    "choices", List.of(Map.of("message", Map.of("role", "assistant", "content", content)))));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 로컬 mock 서버를 바라보는 live LLM / stub Kling 구성의 어댑터 생성 헬퍼 */
    private LiveScriptPlannerAdapter adapter(HttpServer server) {
        AiPipelineProperties props = new AiPipelineProperties();
        props.setMode("stub");
        props.getLlm().setMode("live");
        props.getLlm().setProvider("ollama");
        props.getLlm().setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
        return new LiveScriptPlannerAdapter(props, objectMapper);
    }

    /** 15초(3컷) kling-native 주인공 직접 발화 기준 기획 명령 픽스처 */
    private static ScriptPlannerAdapter.ProposalCommand command() {
        return new ScriptPlannerAdapter.ProposalCommand(
                7L, "컴공과 홍보", "컴퓨터공학과", "입시 홍보", 15,
                VideoResolution.P720, AspectRatioCode.LANDSCAPE_16_9, BgmPresetCode.CAMPUS_BRIGHT,
                ScriptMode.AI, "", List.of("전액 장학금"),
                Map.of("voiceAndDialogueStyle", List.of("주인공이 직접 말하기"),
                        "charactersAndOutfit", List.of("대학생(남)")),
                "kling-native");
    }

    /** 로컬 모의 서버의 HTTP JSON 응답 전송 헬퍼 */
    private static void sendJson(HttpExchange ex, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json; charset=UTF-8");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }
}
