package kr.cnsu.shortsapi.ai.adapter;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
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
 * "전달할 핵심 내용"이 고정된 컷 순서(기숙사·공직·수시)에 밀려 빠지지 않고,
 * 입력한 순서대로 가운데 컷에 하나씩 들어가도록 LLM에 전달되는지 검증합니다.
 */
class KeyPointCutOrderTests {

    private static final String KEY_POINTS = """
            1. 등록금 걱정 없는 공립대: 등록금 전액 장학금
            2. 취업에 강한 대학: 2025년 취업률 73.6%로 개교 이래 최고, 3년 연속 상승
            3. 최고 사양 실습 환경:4090 그래픽카드를 탑재한 고성능 PC로 실습
            4. 실무 중심 컴퓨터공학과: AI·데이터·소프트웨어 개발을 국비 지원으로 실습
            """;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void parsesKeyPointLinesWithoutNumbering() {
        assertThat(LiveScriptPlannerAdapter.parseKeyPoints(KEY_POINTS)).containsExactly(
                "등록금 걱정 없는 공립대: 등록금 전액 장학금",
                "취업에 강한 대학: 2025년 취업률 73.6%로 개교 이래 최고, 3년 연속 상승",
                "최고 사양 실습 환경:4090 그래픽카드를 탑재한 고성능 PC로 실습",
                "실무 중심 컴퓨터공학과: AI·데이터·소프트웨어 개발을 국비 지원으로 실습");
        assertThat(LiveScriptPlannerAdapter.parseKeyPoints("- 전액 장학금\n• 기숙사 우선 입실\n\n")).containsExactly(
                "전액 장학금", "기숙사 우선 입실");
        assertThat(LiveScriptPlannerAdapter.parseKeyPoints("  ")).isEmpty();
    }

    @Test
    void thirtySecondVideoMapsEachKeyPointToItsOwnCutInOrder() throws Exception {
        String body = firstRequestBody(30);

        assertThat(body).contains("전달할 핵심 내용");
        assertThat(body).doesNotContain("제작목적");
        assertThat(body).contains("2컷: 등록금 걱정 없는 공립대: 등록금 전액 장학금");
        assertThat(body).contains("3컷: 취업에 강한 대학: 2025년 취업률 73.6%로 개교 이래 최고, 3년 연속 상승");
        assertThat(body).contains("4컷: 최고 사양 실습 환경:4090 그래픽카드를 탑재한 고성능 PC로 실습");
        assertThat(body).contains("5컷: 실무 중심 컴퓨터공학과: AI·데이터·소프트웨어 개발을 국비 지원으로 실습");
        assertThat(body).contains("6컷: 마무리 CTA");
        // 예전 고정 순서(4컷 기숙사·5컷 취업·공직·6컷 수시 CTA)는 더 이상 지시하지 않음
        assertThat(body).doesNotContain("기숙사").doesNotContain("공직").doesNotContain("수시 지원 CTA");
    }

    @Test
    void shorterVideoUsesKeyPointsFromTheFrontOnly() throws Exception {
        String body = firstRequestBody(15);

        assertThat(body).contains("2컷: 등록금 걱정 없는 공립대: 등록금 전액 장학금");
        assertThat(body).contains("3컷: 마무리 CTA");
        assertThat(body).doesNotContain("취업에 강한 대학");
    }

    private String firstRequestBody(int durationSec) throws Exception {
        List<String> bodies = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", ex -> {
            bodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String content = """
                    {"proposals":[{"code":"A","name":"A안 · 직구형","tone":"밝은 톤","scenes":[
                      {"sceneNo":1,"label":"캠퍼스 오프닝","narrationKo":"충남도립대학교 컴퓨터공학과예요!","visualPromptEn":"Aerial drone shot"}
                    ]}]}
                    """;
            byte[] bytes = objectMapper.writeValueAsString(Map.of(
                    "choices", List.of(Map.of("message", Map.of("role", "assistant", "content", content)))))
                    .getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json; charset=UTF-8");
            ex.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
        try {
            AiPipelineProperties props = new AiPipelineProperties();
            props.setMode("stub");
            props.getLlm().setMode("live");
            props.getLlm().setProvider("ollama");
            props.getLlm().setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
            new LiveScriptPlannerAdapter(props, objectMapper).generateProposals(
                    new ScriptPlannerAdapter.ProposalCommand(
                            5L, "컴공과 홍보", "컴퓨터공학과", KEY_POINTS, durationSec,
                            VideoResolution.P720, AspectRatioCode.LANDSCAPE_16_9, BgmPresetCode.CAMPUS_BRIGHT,
                            ScriptMode.AI, "", List.of(), Map.of(), "kling-native"));
            return bodies.get(0);
        } finally {
            server.stop(0);
        }
    }
}
