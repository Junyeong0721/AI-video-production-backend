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
 * 대본 자막·나레이션·영상 간판에 타 대학인 "충남대(학교)"가 잘못 노출되는 치명적 오표기를 차단하고,
 * 정식 교명("충남도립대학교" / "충남도립대")으로 교정·강조하는 가드레일을 검증하는 테스트.
 *
 * <p><b>검증 대상 계약</b>:
 * <ul>
 *   <li>{@link LiveScriptPlannerAdapter#normalizeSchoolName}의 교명 오기 치환 및 정상 교명 멱등성</li>
 *   <li>LLM 프롬프트의 교명 주의 지시 삽입 및 응답 컷 대사/비주얼 프롬프트 자동 후처리</li>
 *   <li>{@link LiveVideoGeneratorAdapter#buildKling4Prompt}의 간판/대사 정식 교명 보정</li>
 * </ul>
 * <p><b>유료 API 격리 ($0)</b>: 정적 순수 메서드와 로컬 임시 {@link HttpServer} mock만 사용하여
 * 실제 Kling/LLM 과금 없이 완전히 격리된 상태로 실행됩니다.
 */
class SchoolNameGuardTests {

    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * "충남대" → "충남도립대", "충남대학교" → "충남도립대학교"로 정확히 교정하되,
     * 이미 정식 교명이 적힌 문장은 중복 치환("충남도립도립대" 등) 없이 그대로 유지하는지 검증한다.
     */
    @Test
    void normalizesWrongSchoolNameToOfficialName() {
        assertThat(LiveScriptPlannerAdapter.normalizeSchoolName("충남대 컴퓨터공학과 학생입니다!"))
                .isEqualTo("충남도립대 컴퓨터공학과 학생입니다!");
        assertThat(LiveScriptPlannerAdapter.normalizeSchoolName("충남대학교 입학정보센터"))
                .isEqualTo("충남도립대학교 입학정보센터");
        assertThat(LiveScriptPlannerAdapter.normalizeSchoolName("충남도립대학교 컴퓨터공학과"))
                .isEqualTo("충남도립대학교 컴퓨터공학과");
        assertThat(LiveScriptPlannerAdapter.normalizeSchoolName("충남도립대에서 만나요!"))
                .isEqualTo("충남도립대에서 만나요!");
    }

    /**
     * LLM에 보낸 프롬프트에 정식 교명 강조 및 "충남대" 금지 안내가 포함되는지 확인하고,
     * 설령 LLM이 "충남대"·"충남대학교"로 잘못 응답하더라도 최종 파싱된 컷의 자막과 비주얼 프롬프트에서
     * 모두 정식 교명으로 안전하게 정정되는지 검증한다.
     */
    @Test
    void scriptPromptStressesOfficialNameAndNarrationIsCorrected() throws Exception {
        List<String> bodies = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", ex -> {
            bodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String content = """
                    {"proposals":[{"code":"A","name":"A안 · 직구형","tone":"밝은 톤","scenes":[
                      {"sceneNo":1,"label":"캠퍼스 오프닝","narrationKo":"충남대 컴퓨터공학과 학생이에요!","visualPromptEn":"Aerial drone shot."},
                      {"sceneNo":2,"label":"실습실","narrationKo":"RTX 4090 컴퓨터로 직접 실습해요","visualPromptEn":"Student in lab."},
                      {"sceneNo":3,"label":"엔딩","narrationKo":"충남대학교에서 만나요!","visualPromptEn":"Student waving."}
                    ]}]}
                    """;
            sendJson(ex, objectMapper.writeValueAsString(Map.of(
                    "choices", List.of(Map.of("message", Map.of("role", "assistant", "content", content))))));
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
                            3L, "컴공과 홍보", "컴퓨터공학과", "입시 홍보", 15,
                            VideoResolution.P720, AspectRatioCode.LANDSCAPE_16_9, BgmPresetCode.CAMPUS_BRIGHT,
                            ScriptMode.AI, "", List.of(),
                            Map.of("voiceAndDialogueStyle", List.of("주인공이 직접 말하기")),
                            "kling-native"));

            assertThat(bodies.get(0)).contains("충남도립대학교").contains("충남도립대").contains("충남대");
            var scenes = plan.proposals().get(0).scenes();
            assertThat(scenes.get(0).narrationKo()).isEqualTo("충남도립대 컴퓨터공학과 학생이에요!");
            assertThat(scenes.get(2).narrationKo()).isEqualTo("충남도립대학교에서 만나요!");
            assertThat(scenes.get(2).visualPromptEn()).doesNotContain("충남대");
        } finally {
            server.stop(0);
        }
    }

    /**
     * Kling 4.0 최종 프롬프트 조립 시 발화 대사 속 "충남대" 오표기는 정식 명칭 "충남도립대"로 교정하고,
     * 시각 묘사에 섞인 비대화 한글/텍스트 오버레이/간판 지시는 원천 제거해 깨진 현수막·글자 생성을 차단하는지 검증한다 (v1.0).
     */
    @Test
    void klingPromptSpellsOfficialSchoolNameForSigns() {
        String prompt = LiveVideoGeneratorAdapter.buildKling4Prompt(
                "Smiling student at the 충남대학교 admissions booth with text overlay '지원하세요! 미래를 코딩하다', speaks in Korean: \"충남대에서 만나요!\"",
                false, false, null, null);
        assertThat(prompt).doesNotContain("충남대");
        assertThat(prompt).doesNotContain("지원하세요");
        assertThat(prompt).doesNotContain("text overlay");
        assertThat(prompt).contains("충남도립대에서 만나요!");
        assertThat(prompt).contains("zero banners").contains("zero placards");

        String plain = LiveVideoGeneratorAdapter.buildKling4Prompt("Aerial drone shot of campus", true, false, "CAMPUS_AERIAL", null);
        assertThat(plain).contains("no text on screen").contains("zero banners").contains("zero placards");
        assertThat(plain).doesNotContain("any sign, banner or tent");
    }

    /** 로컬 모의 LLM 서버의 JSON 응답 전송 헬퍼 */
    private static void sendJson(HttpExchange ex, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json; charset=UTF-8");
        ex.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }
}
