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
 * 사용자가 입력한 "전달할 핵심 내용"이 과거 고정 컷 템플릿(기숙사·공직·수시)에 밀려 누락되지 않고,
 * 입력 순서 그대로 LLM 대본 기획 프롬프트의 가운데 컷(2컷~N-1컷)에 1:1 매핑되는지 검증하는 단위 테스트.
 *
 * <p><b>검증 대상 계약</b>: {@link LiveScriptPlannerAdapter}의 핵심 내용 파싱({@code parseKeyPoints})과
 * 영상 길이별 컷 슬롯 배분 프롬프트 생성 규칙.
 * <p><b>유료 API 격리 ($0)</b>: 외부 LLM/Kling 서버를 일절 호출하지 않으며,
 * 테스트 내부에서 띄운 로컬 {@link HttpServer}(127.0.0.1 임시 포트)로 요청 JSON 본문만 가로채 검사하고
 * 파이프라인 모드는 {@code stub}으로 유지합니다.
 */
class KeyPointCutOrderTests {

    /** 30초(6컷) 영상 기준 가운데 4개 컷(2~5컷)을 모두 채우는 대표 핵심 내용 샘플 */
    private static final String KEY_POINTS = """
            1. 등록금 걱정 없는 공립대: 등록금 전액 장학금
            2. 취업에 강한 대학: 2025년 취업률 73.6%로 개교 이래 최고, 3년 연속 상승
            3. 최고 사양 실습 환경:4090 그래픽카드를 탑재한 고성능 PC로 실습
            4. 실무 중심 컴퓨터공학과: AI·데이터·소프트웨어 개발을 국비 지원으로 실습
            """;

    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * 번호("1. ")나 불릿("-", "•") 및 빈 줄이 섞인 핵심 내용 문자열에서
     * 장식 기호를 깔끔하게 제거하고 순수 문장 목록만 추출하는지 검증한다.
     *
     * <p>불변 조건: 입력 순서가 그대로 유지되며, 공백만 있는 입력은 빈 리스트를 반환해야 한다.
     */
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

    /**
     * 30초(총 6컷: 1컷 오프닝 + 2~5컷 본문 + 6컷 마무리 CTA) 영상 기획 시
     * 사용자가 입력한 4개 핵심 내용이 정확히 2·3·4·5컷 순서대로 LLM 프롬프트에 주입되는지 검증한다.
     *
     * <p>회귀 방지: 예전 구버전 프롬프트의 고정 문구("제작목적", "기숙사", "공직", "수시 지원 CTA")가
     * 다시 섞여 들어가 사용자 핵심 내용을 덮어쓰지 않아야 한다.
     */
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

    /**
     * 15초(총 3컷: 1컷 오프닝 + 2컷 본문 + 3컷 마무리 CTA) 짧은 영상에서는
     * 가용 본문 슬롯 수(1개)만큼 앞쪽 핵심 내용부터 우선 반영하고, 넘치는 뒤쪽 항목은 잘라내는지 검증한다.
     */
    @Test
    void shorterVideoUsesKeyPointsFromTheFrontOnly() throws Exception {
        String body = firstRequestBody(15);

        assertThat(body).contains("2컷: 등록금 걱정 없는 공립대: 등록금 전액 장학금");
        assertThat(body).contains("3컷: 마무리 CTA");
        assertThat(body).doesNotContain("취업에 강한 대학");
    }

    /**
     * 로컬 임시 HTTP 서버를 mock Ollama 엔드포인트로 띄워 {@link LiveScriptPlannerAdapter}가
     * 실제로 전송한 첫 번째 LLM 요청 JSON 본문 문자열을 캡처해 반환한다. (외부 네트워크 호출 0건)
     */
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
