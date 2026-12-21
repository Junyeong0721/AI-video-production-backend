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

/**
 * 1번 오프닝 컷은 "인물(특히 교복 학생이나 뒷모습) 없는 순수 캠퍼스 전경"만 그려져야 한다는
 * 학교 홍보영상 연출 규칙을 대본 기획(LLM)과 영상 생성(Kling) 양쪽에서 일관되게 강제하는지 검증하는 테스트.
 *
 * <p><b>검증 대상 계약</b>:
 * <ul>
 *   <li>{@link LiveScriptPlannerAdapter#enforceVisualPromptSafety}의 1컷 인물 배제 안전 태그 주입</li>
 *   <li>{@link LiveVideoGeneratorAdapter#enforceOpeningCampusOnly}의 1컷 전용 인물 표현 정화(2컷 이후는 미적용)</li>
 *   <li>LLM 기획 프롬프트에 "1번 컷은 사람 없이" 규칙이 명시되는지 여부</li>
 * </ul>
 * <p><b>유료 API 격리 ($0)</b>: 순수 정적 메서드 호출과 로컬 {@link HttpServer}(127.0.0.1) 모의 LLM 응답만 사용하여
 * 외부 유료 Kling/LLM 호출 없이 0원으로 동작합니다.
 */
class OpeningCampusShotTests {

    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * 1컷(인물 미등장 조건)에 비주얼 안전 태그를 보강할 때,
     * 일반 컷에 붙는 "college students" 문구는 제외하고 "no people in the foreground"와
     * 교복 차단 태그("no high school uniforms")만 정확히 추가하는지 검증한다.
     */
    @Test
    void openingCutSafetyTagsDoNotInvitePeople() {
        String out = LiveScriptPlannerAdapter.enforceVisualPromptSafety(
                "Cinematic aerial drone shot rising over the campus", AspectRatioCode.LANDSCAPE_16_9,
                false, false, "He", null, "저는 충남도립대학교 컴퓨터공학과 학생이에요");
        assertThat(out).doesNotContain("college students");
        assertThat(out).contains("no people in the foreground");
        assertThat(out).contains("no high school uniforms");
    }

    /**
     * LLM이 실수로 1컷 프롬프트에 학생·뒷모습 묘사를 넣었더라도 Kling 직전 방어 함수가
     * "college students"를 제거하고 전경 인물/뒷모습 금지 태그를 강제하는지,
     * 반대로 2번 컷 이후에는 인물 등장을 허용해 원문을 건드리지 않는지 검증한다.
     */
    @Test
    void klingOpeningCutIsCampusScenerOnly() {
        String llm = "Cinematic aerial drone shot over campus, a student with a backpack stands looking at the campus, "
                + "college students in casual clothes or college varsity jackets, no high school uniforms";
        String out = LiveVideoGeneratorAdapter.enforceOpeningCampusOnly(llm, 1);
        assertThat(out).doesNotContain("college students");
        assertThat(out).contains("no people in the foreground").contains("no person seen from behind");

        assertThat(LiveVideoGeneratorAdapter.enforceOpeningCampusOnly(llm, 2)).isEqualTo(llm);
    }

    /**
     * 실제 대본 기획 어댑터 실행 시 LLM에 보내는 프롬프트에 "1번 컷은 사람 없이" 규칙이 포함되며,
     * 응답으로 돌아온 1번 컷 최종 비주얼 프롬프트에도 "college students"가 섞이지 않는지 종단 간 검증한다.
     */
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

    /** 로컬 모의 LLM 서버의 JSON HTTP 200 응답 전송 유틸리티 */
    private static void send(HttpExchange ex, byte[] bytes) throws IOException {
        ex.getResponseHeaders().add("Content-Type", "application/json; charset=UTF-8");
        ex.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }
}
