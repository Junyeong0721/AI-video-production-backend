package kr.cnsu.shortsapi.ai.service;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import kr.cnsu.shortsapi.ai.adapter.BoundedHttpReader;
import kr.cnsu.shortsapi.ai.adapter.CnsuDepartmentDnaCatalog;
import kr.cnsu.shortsapi.ai.config.AiPipelineProperties;
import kr.cnsu.shortsapi.request.dto.ProposalSceneDto;
import kr.cnsu.shortsapi.request.dto.SubtitleCueDto;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 로컬 RTX 4090 멀티모달 Vision LLM({@code qwen2.5vl:7b} · $0 무료) 기반 완성 영상 자동 시각 검수 서비스 (v2.2).
 *
 * <h3>시스템 내 역할</h3>
 * <ul>
 *   <li>완성된 MP4 영상에서 각 5초 컷의 대표 키프레임(640px JPEG, 최대 6장)을 FFmpeg로 추출한 뒤
 *       학교 RTX 4090 로컬 Ollama {@code /api/chat}으로 전송해 4대 품질 항목을 자동 진단합니다:
 *       (1) 깨진 배경 문자/현수막 (2) 인물 해부학/교복 오류 (3) 자막·TVCF 타이포 가독성/겹침 (4) 컷별 객관적 화면 묘사.</li>
 *   <li>진단 결과({@link VisualQaReport})는 {@code video_versions.speech_qa_json.visualQa}에 영속화되어
 *       S06 검수실 QA 배너에 즉시 표시됩니다.</li>
 *   <li>특히 {@code sceneDescriptions}와 {@code issues}는 S06 2차 연속 수정(방안 B) 요청 시
 *       {@link #buildVideoAwareRevisionContext}로 자동 주입되어, 대본 개편 LLM이 <b>직전 영상의 실제 화면 내용을 인지한 상태</b>로
 *       정확하게 수정본을 기획하도록 돕습니다 (Video-Aware Revision).</li>
 *   <li><b>우아한 폴백</b>: 로컬 테스트(stub), Ollama 오프라인, 모델 미설치 등 어떤 실패에서도 파이프라인을 중단시키지 않고
 *       {@link Optional#empty()}를 반환합니다.</li>
 * </ul>
 */
@Service
public class VisualFrameQaService {

    private static final Logger log = LoggerFactory.getLogger(VisualFrameQaService.class);
    private static final long MAX_RESPONSE_BYTES = 512L * 1024;
    private static final int MAX_SAMPLED_FRAMES = 6;
    private static final Pattern STRICT_IPV4_RE = Pattern.compile(
            "^(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(?:\\.(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}$");

    private final AiPipelineProperties aiProperties;
    private final FfmpegVideoComposerService composerService;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public VisualFrameQaService(
            AiPipelineProperties aiProperties,
            FfmpegVideoComposerService composerService,
            ObjectMapper objectMapper
    ) {
        this.aiProperties = aiProperties;
        this.composerService = composerService;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    /**
     * v4.0 수험생 · 공모전 심사위원 관점 냉정 매력도 평가 리포트 (`speech_qa_json.viewerAppeal`, $0 RTX 4090 qwen2.5:14b).
     * <p>기술 결함(깨진 글자/싱크)만 통과해도 "안내문 낭독" 수준이면 가차 없이 낮은 점수와 구체적 개선안을 제시합니다.</p>
     */
    public record ViewerAppealReport(
            String model,
            int appealScore,
            String grade,
            int hookPower,
            int storyEmotion,
            int visualAction,
            int enrollDesire,
            int schoolIdentity,
            String teenReaction,
            String judgeVerdict,
            List<String> topImprovements
    ) {}

    /** 멀티모달 Vision QA + 수험생/심사위원 매력도 통합 리포트 (`video_versions.speech_qa_json`). */
    public record VisualQaReport(
            String model,
            int visualScore,
            String severity,
            String summary,
            List<String> issues,
            List<String> sceneDescriptions,
            List<Double> sampledTimestamps,
            ViewerAppealReport viewerAppeal
    ) {
        public VisualQaReport(
                String model, int visualScore, String severity, String summary,
                List<String> issues, List<String> sceneDescriptions, List<Double> sampledTimestamps
        ) {
            this(model, visualScore, severity, summary, issues, sceneDescriptions, sampledTimestamps, null);
        }
    }

    /**
     * v6.0 Step 3 결제 전 $0 Pre-Flight 수험생·공모전 심사위원 스토리 진단 결과.
     * <p>유료 Kling 영상 생성 전에 시안의 5대 공모전 항목 + 구조 지표(L-Cut 액션 비율, 의상 잠금, 브로슈어 감점 경고)를
     * 즉시 채점해 80점 미만 안내문 시안을 0원으로 사전에 걸러내고 1클릭 스토리 강화로 연결합니다.</p>
     */
    public record PreFlightProposalAudit(
            String model,
            int appealScore,
            String grade,
            int hookPower,
            int storyEmotion,
            int visualAction,
            int enrollDesire,
            int schoolIdentity,
            int lcutActionCount,
            int totalSceneCount,
            boolean wardrobeLocked,
            List<String> brochureWarnings,
            String teenReaction,
            String judgeVerdict,
            List<String> topImprovements
    ) {}

    /**
     * v6.0 Step 3 결제 전 $0 Pre-Flight 스토리·연출 사전 심사:
     * 1) 구조적 진단(L-Cut 액션 컷 수, 의상 잠금 일관성, 브로슈어 감점 문구)을 먼저 계산하고,
     * 2) 로컬 RTX 4090 Ollama({@code qwen2.5:14b})가 live일 때는 고3 수험생·공모전 심사위원장 관점으로 5대 항목을 채점합니다.
     * 3) stub/오프라인 환경에서는 결정적 규칙 스코어러로 우아하게 폴백합니다.
     */
    public PreFlightProposalAudit evaluateProposalPreFlight(
            String dept,
            String title,
            int durationSec,
            List<ProposalSceneDto> scenes
    ) {
        List<ProposalSceneDto> safeScenes = scenes == null ? List.of() : scenes;
        int total = safeScenes.size();
        int lcutCount = 0;
        int talkingFrontCount = 0;
        int outfitTaggedCount = 0;
        List<String> brochureWarnings = new ArrayList<>();
        StringBuilder scriptBuf = new StringBuilder();
        StringBuilder visualBuf = new StringBuilder();

        for (ProposalSceneDto sc : safeScenes) {
            if (sc == null) continue;
            String spk = sc.speaker() == null ? "NARRATOR" : sc.speaker().trim().toUpperCase(Locale.ROOT);
            String narr = sc.narrationKo() == null ? "" : sc.narrationKo().trim();
            String vis = sc.visualPromptEn() == null ? "" : sc.visualPromptEn().trim();
            String lvis = vis.toLowerCase(Locale.ROOT);

            boolean isActionLcut = sc.sceneNo() > 1
                    && ("NARRATOR".equals(spk) || lvis.contains("without looking at the camera")
                            || lvis.contains("absorbed in") || lvis.contains("off-screen voiceover"));
            if (isActionLcut) {
                lcutCount++;
            } else if ("A".equals(spk) || "B".equals(spk)) {
                talkingFrontCount++;
            }
            if (lvis.contains("wearing") || lvis.contains("cardigan") || lvis.contains("jacket")
                    || lvis.contains("sweater") || lvis.contains("knitwear") || lvis.contains("apron")
                    || lvis.contains("vest") || lvis.contains("outfit")) {
                outfitTaggedCount++;
            }
            if (narr.contains("실무 중심 교육") || narr.contains("소개해 드릴게요") || narr.contains("알아볼까요")
                    || narr.contains("홍보 시작") || narr.contains("꿈을 키워") || narr.contains("최신 실습실에서 실무")) {
                brochureWarnings.add(sc.sceneNo() + "컷: 입학 안내문 투 표현 감지(\"" + sanitizeLine(narr, 34) + "\")");
            }
            scriptBuf.append(sc.sceneNo()).append("컷 [").append("NARRATOR".equals(spk) ? "L-Cut 보이스오버" : "정면 발화")
                    .append("]: ").append(narr).append("\n");
            visualBuf.append(sc.sceneNo()).append("컷 연출: ").append(sanitizeLine(vis, 180)).append("\n");
        }
        if (total >= 3 && lcutCount == 0 && talkingFrontCount >= 2) {
            brochureWarnings.add("모든 본론 컷이 정면 카메라 발화로 구성됨 (중반 1~2컷 L-Cut 몰입 액션 전환 권장)");
        }
        boolean wardrobeLocked = total <= 1 || outfitTaggedCount >= Math.max(1, total - 1);

        // Live Ollama RTX 4090 (qwen2.5:14b · $0) 정밀 심사 시도
        String chatUrl = ("live".equalsIgnoreCase(aiProperties.resolveLlmMode())) ? resolveOllamaChatUrl() : null;
        if (chatUrl != null && !safeScenes.isEmpty()) {
            String textModel = (aiProperties.getLlm().getModel() == null || aiProperties.getLlm().getModel().isBlank())
                    ? "qwen2.5:14b" : aiProperties.getLlm().getModel().trim();
            try {
                Map<String, Object> sysMsg = Map.of(
                        "role", "system",
                        "content",
                        "당신은 대한민국 대학 입시홍보영상 공모전 심사위원장 겸 실제 고3 수험생 대표입니다. "
                                + "아직 영상 제작 전 단계의 스토리보드 시안을 아래 객관적 5대 루브릭(각 0~20점, 총 100점)에 따라 공정하고 정밀하게 채점하세요. "
                                + "주의: 실제 대본/연출에 이미 포함된 수치·학교명·L-Cut 몰입 액션을 '부족하다'고 허위 비판하지 마세요!\n"
                                + "- hookPower(0~20): 1컷이 수험생 고민·통념을 찌르는 질문/감각 훅이면 16~20, 평범한 인사·학교 소개면 7~12.\n"
                                + "- storyEmotion(0~20): 생생한 1인칭 구어체·감정 흐름이면 16~20, 딱딱한 브로슈어 안내문체('실무 중심 교육·꿈을 키워요')면 7~12.\n"
                                + "- visualAction(0~20): 중반 컷에 카메라를 보지 않는 구체적 전공 몰입 액션 L-Cut이 2컷 이상이면 16~20, 1컷이면 13~15, 전 컷 정면 카메라 낭독이면 6~11.\n"
                                + "- enrollDesire(0~20): 등록금 0원·면접 비율·공직/취업률·기숙사 등 구체 혜택 숫자 2개 이상이 자연스럽게 설득하면 16~20, 추상 구호뿐이면 7~12.\n"
                                + "- schoolIdentity(0~20): 충남도립대+대상 학과명+실제 학과 특화 현장이 뚜렷하면 16~20, 학교명·학과 차별성이 모호하면 8~12.\n"
                                + "반드시 순수 JSON 객체 하나만 출력하세요:\n"
                                + "{\"hookPower\":0~20,\"storyEmotion\":0~20,\"visualAction\":0~20,\"enrollDesire\":0~20,\"schoolIdentity\":0~20,"
                                + "\"teenReaction\":\"고3 수험생이 쇼츠를 보고 바로 내뱉을 솔직한 한 줄 반응(70자 이내)\","
                                + "\"judgeVerdict\":\"공모전 심사위원장 한 줄 총평(90자 이내)\","
                                + "\"topImprovements\":[\"제작 전 바로 고치면 점수가 더 오르는 구체적 개선안 1\",\"개선안 2\",\"개선안 3\"]}"
                );
                String userPrompt = "대학/학과: " + (dept == null || dept.isBlank() ? "충남도립대학교" : dept.trim()) + "\n"
                        + "영상 제목: " + (title == null || title.isBlank() ? "홍보영상" : title.trim())
                        + " (" + Math.max(10, durationSec) + "초 · " + total + "컷)\n"
                        + "구조 지표: 중반 L-Cut 몰입 액션 " + lcutCount + "컷 / 정면 발화 " + talkingFrontCount
                        + "컷 / 의상 일관성 락=" + (wardrobeLocked ? "잠금" : "보강필요") + "\n"
                        + CnsuDepartmentDnaCatalog.formatDirectorBrief(dept) + "\n"
                        + "[시안 대본]\n" + scriptBuf
                        + "[시안 시각 연출]\n" + visualBuf
                        + (brochureWarnings.isEmpty() ? "" : "[사전 감지 경고]\n- " + String.join("\n- ", brochureWarnings) + "\n")
                        + "위 시안이 영상화되었을 때 수험생 매력도와 공모전 수상 가능성을 JSON으로만 냉정하게 평가하세요.";

                Map<String, Object> body = new LinkedHashMap<>();
                body.put("model", textModel);
                body.put("stream", false);
                body.put("format", "json");
                body.put("keep_alive", "60s");
                body.put("options", Map.of("temperature", 0.2, "num_predict", 520));
                body.put("messages", List.of(sysMsg, Map.of("role", "user", "content", userPrompt)));

                HttpRequest req = HttpRequest.newBuilder(URI.create(chatUrl))
                        .timeout(Duration.ofSeconds(40))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body), StandardCharsets.UTF_8))
                        .build();
                var resp = BoundedHttpReader.sendBytes(httpClient, req, MAX_RESPONSE_BYTES);
                if (resp.statusCode() >= 200 && resp.statusCode() < 300 && resp.bodyAsString() != null) {
                    JsonNode root = objectMapper.readTree(resp.bodyAsString());
                    String content = root.path("message").path("content").asText("");
                    Optional<ViewerAppealReport> parsedOpt = parseViewerAppealJson(content, textModel);
                    if (parsedOpt.isPresent()) {
                        ViewerAppealReport a = parsedOpt.get();
                        return new PreFlightProposalAudit(
                                a.model(), a.appealScore(), a.grade(),
                                a.hookPower(), a.storyEmotion(), a.visualAction(), a.enrollDesire(), a.schoolIdentity(),
                                lcutCount, total, wardrobeLocked, List.copyOf(brochureWarnings),
                                a.teenReaction(), a.judgeVerdict(), a.topImprovements()
                        );
                    }
                }
            } catch (Exception e) {
                log.debug("Live Pre-Flight LLM audit skipped ({}); using deterministic rubric", e.getMessage());
            }
        }

        // 결정적 구조·카피 진단 폴백 (Stub / 테스트 / Ollama 일시 오프라인용)
        String allNarr = safeScenes.stream().map(s -> s.narrationKo() == null ? "" : s.narrationKo()).reduce("", (a, b) -> a + " " + b);
        String firstNarr = safeScenes.isEmpty() || safeScenes.get(0).narrationKo() == null ? "" : safeScenes.get(0).narrationKo();
        int hook = (firstNarr.contains("?") || firstNarr.contains("0원") || firstNarr.contains("스물") || firstNarr.contains("알바") || firstNarr.contains("내신")) ? 17 : 12;
        int story = brochureWarnings.isEmpty() ? 16 : Math.max(10, 16 - brochureWarnings.size() * 3);
        int action = lcutCount >= 2 ? 18 : (lcutCount == 1 ? 15 : 11);
        int enroll = (allNarr.contains("0원") || allNarr.contains("장학") || allNarr.contains("1,200") || allNarr.contains("1200") || allNarr.contains("80%") || allNarr.contains("취업")) ? 17 : 12;
        int identity = (allNarr.contains("충남도립") || (dept != null && !dept.isBlank() && allNarr.contains(dept))) ? 18 : 14;
        int score = hook + story + action + enroll + identity;
        String grade = score >= 88 ? "대상급(S)" : score >= 78 ? "우수상급(A)" : score >= 68 ? "입선급(B)" : "안내문 수준(C)";
        List<String> imps = new ArrayList<>();
        if (hook < 16) imps.add("1컷(0~3초)에 수험생 고민이나 통념을 깨는 질문·반전 훅을 배치하세요.");
        if (lcutCount == 0) imps.add("중반 1~2컷을 정면 발화 대신 전공 몰입 액션 L-Cut(보이스오버)으로 전환하세요.");
        if (!brochureWarnings.isEmpty()) imps.add("안내문체 표현을 1인칭 공감 스토리 + 구체 혜택 숫자(0원·공직·취업률)로 바꾸세요.");
        if (!wardrobeLocked) imps.add("모든 컷의 영문 연출에 동일한 무지 의상 1벌을 명시해 컷 전환 시 의상 이탈을 방지하세요.");
        if (imps.isEmpty()) imps.add("스토리·L-Cut·구체 혜택 균형이 우수합니다. 바로 Kling 제작을 시작해도 좋습니다!");
        return new PreFlightProposalAudit(
                "heuristic-rubric", score, grade, hook, story, action, enroll, identity,
                lcutCount, total, wardrobeLocked, List.copyOf(brochureWarnings),
                score >= 78 ? "오, 등록금 0원에 학과 현장감까지 살아있어서 끝까지 보게 되네요!" : "정보는 깔끔한데 첫 3초가 조금 평범해서 훅을 더 강하게 주면 좋겠어요.",
                score >= 78 ? "수험생 공감 훅과 전공 몰입 L-Cut 균형이 탄탄한 우수 기획안입니다." : "안내문 톤을 줄이고 1인칭 스토리 훅과 몰입 액션 비중을 높이면 대상급으로 도약합니다.",
                List.copyOf(imps.subList(0, Math.min(3, imps.size())))
        );
    }

    /**
     * 완성 MP4의 각 컷 대표 프레임을 추출해 로컬 Ollama Vision LLM으로 시각 품질을 자동 평가합니다 ($0).
     */
    public Optional<VisualQaReport> inspectVideo(
            Path videoPath,
            int mainDurationSec,
            List<SubtitleCueDto> cues,
            String dept,
            String title
    ) {
        if (!isVisionQaReady(videoPath)) {
            return Optional.empty();
        }
        String chatUrl = resolveOllamaChatUrl();
        if (chatUrl == null) {
            return Optional.empty();
        }

        double probedDur = composerService.probeClipDurationSec(videoPath, Math.max(5, mainDurationSec));
        double effectiveMainDur = Math.min(probedDur, Math.max(5.0, mainDurationSec));
        List<Double> timestamps = computeSampleTimestamps(effectiveMainDur, cues);
        if (timestamps.isEmpty()) {
            return Optional.empty();
        }

        List<Path> tempFrames = new ArrayList<>();
        List<String> base64Images = new ArrayList<>();
        List<Double> extractedTimestamps = new ArrayList<>();
        try {
            for (int i = 0; i < timestamps.size(); i++) {
                double ts = timestamps.get(i);
                Path jpg = Files.createTempFile("cnsu-vqa-" + (i + 1) + "-", ".jpg");
                tempFrames.add(jpg);
                if (extractScaledKeyframe(videoPath, ts, jpg)) {
                    byte[] bytes = Files.readAllBytes(jpg);
                    if (bytes.length > 512) {
                        base64Images.add(Base64.getEncoder().encodeToString(bytes));
                        extractedTimestamps.add(Math.round(ts * 10.0) / 10.0);
                    }
                }
            }
            if (base64Images.isEmpty()) {
                return Optional.empty();
            }

            String visionModel = resolveVisionModel();
            int timeoutSec = Math.max(15, Math.min(180, aiProperties.getLlm().getVisionTimeoutSeconds()));
            Map<String, Object> sysMsg = Map.of(
                    "role", "system",
                    "content",
                    "당신은 한국 대학교 TVCF 홍보영상 품질 검수관입니다. "
                            + "제공된 단일 영상 프레임 1장만 보고 반드시 순수 JSON 객체 하나만 출력하세요. "
                            + "출력 스키마: {\"visualScore\": 0~100 정수, \"severity\": \"OK\"|\"WARN\"|\"CRITICAL\", "
                            + "\"sceneDescription\": \"이 프레임에 실제로 보이는 배경(항공 전경/실내 실습실/잔디밭 등)·등장인물 성별과 복장·타이포 가독성을 사실 그대로 한 줄 한국어 요약(100자 이내)\", "
                            + "\"issues\": [\"이 프레임에서 발견된 실제 결함만 0~2개. 없으면 빈 배열 []\"]}. "
                            + "검사 항목: (1) 배경 현수막·칠판·모니터·옷의 깨진 외계어 글자 "
                            + "(2) 인물 얼굴 뭉개짐·손가락 기형·고교 교복 오출력 "
                            + "(3) 상단 타이포나 하단 자막이 인물 얼굴/좌상단 배지와 심하게 겹쳐 못 읽히는지. "
                            + "하단 공식 한국어 자막과 좌상단 '충남도립대학교' 뱃지, 우상단 AI 제작 고지는 정상 그래픽입니다."
            );

            // v2.2.1: 7B VLM 다중 이미지 인덱스 혼동을 원천 방지하기 위해 각 컷 프레임을 개별 검사 후 집계(RTX 4090 컷당 ~2.5초, $0)
            List<Integer> cutScores = new ArrayList<>();
            List<String> allIssues = new ArrayList<>();
            List<String> allDescriptions = new ArrayList<>();
            String worstSeverity = "OK";

            for (int i = 0; i < base64Images.size(); i++) {
                double ts = extractedTimestamps.get(i);
                String cueText = (cues != null && i < cues.size() && cues.get(i) != null && cues.get(i).text() != null)
                        ? cues.get(i).text().trim() : "";
                StringBuilder userPrompt = new StringBuilder();
                userPrompt.append("대학/학과: ").append(dept == null || dept.isBlank() ? "충남도립대학교" : dept.trim()).append("\n");
                userPrompt.append("영상 제목: ").append(title == null || title.isBlank() ? "홍보영상" : title.trim()).append("\n");
                userPrompt.append("현재 검사 대상: ").append(i + 1).append("컷 (").append(ts).append("초 지점 단일 프레임)");
                if (!cueText.isEmpty()) {
                    userPrompt.append("\n이 컷의 계획 자막: \"").append(cueText).append("\"");
                }
                userPrompt.append("\n첨부된 이 1장의 화면만 사실대로 묘사하고 JSON으로만 응답하세요.");

                Map<String, Object> userMsg = new LinkedHashMap<>();
                userMsg.put("role", "user");
                userMsg.put("content", userPrompt.toString());
                userMsg.put("images", List.of(base64Images.get(i)));

                Map<String, Object> body = new LinkedHashMap<>();
                body.put("model", visionModel);
                body.put("stream", false);
                body.put("format", "json");
                body.put("keep_alive", "90s");
                body.put("options", Map.of("temperature", 0.1, "num_predict", 420));
                body.put("messages", List.of(sysMsg, userMsg));

                HttpRequest req = HttpRequest.newBuilder(URI.create(chatUrl))
                        .timeout(Duration.ofSeconds(timeoutSec))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body), StandardCharsets.UTF_8))
                        .build();

                var resp = BoundedHttpReader.sendBytes(httpClient, req, MAX_RESPONSE_BYTES);
                String respBody = resp.bodyAsString();
                if (resp.statusCode() < 200 || resp.statusCode() >= 300 || respBody == null || respBody.isBlank()) {
                    log.debug("Vision QA cut {} skipped: HTTP {}", i + 1, resp.statusCode());
                    continue;
                }
                JsonNode root = objectMapper.readTree(respBody);
                String content = root.path("message").path("content").asText("");
                String cleaned = extractJsonObject(content);
                if (cleaned == null) {
                    continue;
                }
                JsonNode cutNode = objectMapper.readTree(cleaned);
                if (cutNode == null || !cutNode.isObject()) {
                    continue;
                }
                int cutScore = Math.max(0, Math.min(100, cutNode.path("visualScore").asInt(82)));
                cutScores.add(cutScore);

                List<String> cutIssues = readSanitizedStringArray(cutNode.path("issues"), 2, 140);
                for (String iss : cutIssues) {
                    if (allIssues.size() < 5) {
                        allIssues.add((i + 1) + "컷(" + ts + "초): " + iss);
                    }
                }
                String cutDesc = sanitizeLine(cutNode.path("sceneDescription").asText(""), 150);
                if (!cutDesc.isBlank()) {
                    String prefix = (i + 1) + "컷(" + ts + "초): ";
                    allDescriptions.add(cutDesc.startsWith((i + 1) + "컷") ? cutDesc : prefix + cutDesc);
                }
                String cutSev = cutNode.path("severity").asText("").trim().toUpperCase(Locale.ROOT);
                if ("CRITICAL".equals(cutSev) || cutScore < 60) {
                    worstSeverity = "CRITICAL";
                } else if (("WARN".equals(cutSev) || cutScore < 80 || !cutIssues.isEmpty()) && !"CRITICAL".equals(worstSeverity)) {
                    worstSeverity = "WARN";
                }
            }

            if (cutScores.isEmpty()) {
                return Optional.empty();
            }
            int avgScore = (int) Math.round(cutScores.stream().mapToInt(Integer::intValue).average().orElse(82.0));
            String summary = allIssues.isEmpty()
                    ? cutScores.size() + "개 컷 전체 시각 검수 통과 (평균 " + avgScore + "점 · 깨진 글자·구도 결함 없음)"
                    : cutScores.size() + "개 컷 중 " + allIssues.size() + "건의 시각 점검 항목이 감지되었습니다 (평균 " + avgScore + "점).";

            // v4.0 2단계: 실제 컷별 시각 묘사 + 자막 대본을 바탕으로 고3 수험생·공모전 심사위원 관점 냉정 평가 ($0 qwen2.5:14b)
            ViewerAppealReport appeal = evaluateViewerAppeal(
                    chatUrl, allDescriptions, allIssues, cues, dept, title, effectiveMainDur);

            return Optional.of(new VisualQaReport(
                    visionModel,
                    avgScore,
                    worstSeverity,
                    summary,
                    List.copyOf(allIssues),
                    List.copyOf(allDescriptions),
                    List.copyOf(extractedTimestamps),
                    appeal
            ));
        } catch (Exception e) {
            log.warn("Local Vision QA skipped gracefully: {}", e.getMessage());
            return Optional.empty();
        } finally {
            for (Path p : tempFrames) {
                try {
                    Files.deleteIfExists(p);
                } catch (Exception ignored) {
                }
            }
        }
    }

    /**
     * Vision LLM이 반환한 원문 JSON 문자열을 정제해 {@link VisualQaReport}로 파싱합니다.
     */
    public Optional<VisualQaReport> parseVisionQaJson(
            String rawContent,
            String modelName,
            List<Double> sampledTimestamps
    ) {
        if (rawContent == null || rawContent.isBlank()) {
            return Optional.empty();
        }
        String cleaned = extractJsonObject(rawContent);
        if (cleaned == null) {
            return Optional.empty();
        }
        try {
            JsonNode node = objectMapper.readTree(cleaned);
            if (node == null || !node.isObject()) {
                return Optional.empty();
            }
            int score = node.path("visualScore").asInt(80);
            score = Math.max(0, Math.min(100, score));

            List<String> issues = readSanitizedStringArray(node.path("issues"), 5, 160);
            List<String> descriptions = readSanitizedStringArray(node.path("sceneDescriptions"), 6, 180);

            String rawSev = node.path("severity").asText("").trim().toUpperCase(Locale.ROOT);
            String severity;
            if ("CRITICAL".equals(rawSev) || "WARN".equals(rawSev) || "OK".equals(rawSev)) {
                severity = rawSev;
            } else if (score < 60) {
                severity = "CRITICAL";
            } else if (score < 80 || !issues.isEmpty()) {
                severity = "WARN";
            } else {
                severity = "OK";
            }

            String summary = sanitizeLine(node.path("summary").asText(""), 160);
            if (summary.isBlank()) {
                summary = issues.isEmpty()
                        ? "AI 화면 검수 통과 (깨진 글자·구도 결함 없음)"
                        : "AI 화면 검수에서 " + issues.size() + "건의 시각 점검 항목이 감지되었습니다.";
            }

            return Optional.of(new VisualQaReport(
                    modelName == null || modelName.isBlank() ? "qwen2.5vl:7b" : modelName,
                    score,
                    severity,
                    summary,
                    List.copyOf(issues),
                    List.copyOf(descriptions),
                    sampledTimestamps == null ? List.of() : List.copyOf(sampledTimestamps)
            ));
        } catch (Exception e) {
            log.debug("Failed to parse Vision QA JSON: {}", e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 기존 {@code speech_qa_json}에 {@code visualQa} 필드를 안전하게 병합해 반환합니다.
     */
    public String mergeVisualQaIntoSpeechQaJson(String existingSpeechQaJson, VisualQaReport visualQa) {
        Map<String, Object> merged = new LinkedHashMap<>();
        if (existingSpeechQaJson != null && !existingSpeechQaJson.isBlank()) {
            try {
                Map<String, Object> parsed = objectMapper.readValue(
                        existingSpeechQaJson, new TypeReference<Map<String, Object>>() {});
                if (parsed != null) {
                    merged.putAll(parsed);
                }
            } catch (Exception ignored) {
            }
        }
        if (visualQa != null) {
            Map<String, Object> vMap = new LinkedHashMap<>();
            vMap.put("model", visualQa.model());
            vMap.put("visualScore", visualQa.visualScore());
            vMap.put("severity", visualQa.severity());
            vMap.put("summary", visualQa.summary());
            vMap.put("issues", visualQa.issues());
            vMap.put("sceneDescriptions", visualQa.sceneDescriptions());
            vMap.put("sampledTimestamps", visualQa.sampledTimestamps());
            merged.put("visualQa", vMap);
            if (visualQa.viewerAppeal() != null) {
                ViewerAppealReport a = visualQa.viewerAppeal();
                Map<String, Object> aMap = new LinkedHashMap<>();
                aMap.put("model", a.model());
                aMap.put("appealScore", a.appealScore());
                aMap.put("grade", a.grade());
                aMap.put("hookPower", a.hookPower());
                aMap.put("storyEmotion", a.storyEmotion());
                aMap.put("visualAction", a.visualAction());
                aMap.put("enrollDesire", a.enrollDesire());
                aMap.put("schoolIdentity", a.schoolIdentity());
                aMap.put("teenReaction", a.teenReaction());
                aMap.put("judgeVerdict", a.judgeVerdict());
                aMap.put("topImprovements", a.topImprovements());
                merged.put("viewerAppeal", aMap);
            }
        }
        try {
            return objectMapper.writeValueAsString(merged);
        } catch (Exception e) {
            return existingSpeechQaJson == null || existingSpeechQaJson.isBlank() ? "{}" : existingSpeechQaJson;
        }
    }

    /**
     * 직전 버전의 {@code speech_qa_json}에서 Vision QA 화면 묘사·결함 및 음성 경고를 추출해
     * v2 연속 수정 프롬프트({@code revisionPrompt})에 자동 첨부할 Video-Aware 컨텍스트 문자열을 생성합니다.
     */
    public String buildVideoAwareRevisionContext(String speechQaJson) {
        if (speechQaJson == null || speechQaJson.isBlank() || "{}".equals(speechQaJson.trim())) {
            return "";
        }
        try {
            JsonNode root = objectMapper.readTree(speechQaJson);
            if (root == null || !root.isObject()) {
                return "";
            }
            List<String> lines = new ArrayList<>();
            JsonNode vqa = root.path("visualQa");
            if (vqa.isObject()) {
                List<String> descs = readSanitizedStringArray(vqa.path("sceneDescriptions"), 6, 160);
                if (!descs.isEmpty()) {
                    lines.add("실제 화면 분석: " + String.join(" / ", descs));
                }
                List<String> issues = readSanitizedStringArray(vqa.path("issues"), 4, 140);
                if (!issues.isEmpty()) {
                    lines.add("감지된 화면 결함(반드시 개선): " + String.join(" / ", issues));
                }
            }
            JsonNode appeal = root.path("viewerAppeal");
            if (appeal.isObject()) {
                int aScore = appeal.path("appealScore").asInt(-1);
                String grade = sanitizeLine(appeal.path("grade").asText(""), 32);
                String teen = sanitizeLine(appeal.path("teenReaction").asText(""), 160);
                List<String> imps = readSanitizedStringArray(appeal.path("topImprovements"), 3, 140);
                if (aScore >= 0) {
                    lines.add("수험생·공모전 심사 점수: " + aScore + "/100 (" + grade + ")"
                            + (teen.isBlank() ? "" : " — 고3 반응: \"" + teen + "\""));
                }
                if (!imps.isEmpty()) {
                    lines.add("공모전 대상급 도약 개선 과제(반드시 2차 개편 반영): " + String.join(" / ", imps));
                }
            }
            List<String> speechWarns = readSanitizedStringArray(root.path("warnings"), 3, 140);
            if (!speechWarns.isEmpty()) {
                lines.add("감지된 음성·싱크 경고: " + String.join(" / ", speechWarns));
            }
            if (lines.isEmpty()) {
                return "";
            }
            return "[직전 버전 AI 화면·음성 실제 분석]\n- " + String.join("\n- ", lines);
        } catch (Exception e) {
            return "";
        }
    }

    // =========================================================================
    // 내부 헬퍼 — 준비 여부 · 샘플링 시점 · FFmpeg 프레임 추출 · 안전한 URL 조합
    // =========================================================================

    /**
     * v4.0 2단계 수험생·공모전 심사위원 냉정 매력도 평가 ($0 로컬 RTX 4090 qwen2.5:14b).
     * <p>화질·자막이 멀쩡해도 정면 낭독·안내문 카피라면 60~75점으로 냉정하게 판정해
     * 제작자가 "이 대학 진짜 가고 싶다!" 수준의 공모전 대상작으로 업그레이드할 구체적 지침을 제공합니다.</p>
     */
    private ViewerAppealReport evaluateViewerAppeal(
            String chatUrl,
            List<String> sceneDescriptions,
            List<String> visualIssues,
            List<SubtitleCueDto> cues,
            String dept,
            String title,
            double durationSec
    ) {
        if (chatUrl == null || sceneDescriptions == null || sceneDescriptions.isEmpty()) {
            return null;
        }
        String textModel = (aiProperties.getLlm().getModel() == null || aiProperties.getLlm().getModel().isBlank())
                ? "qwen2.5:14b" : aiProperties.getLlm().getModel().trim();
        try {
            StringBuilder scriptBuf = new StringBuilder();
            if (cues != null && !cues.isEmpty()) {
                for (int i = 0; i < cues.size(); i++) {
                    SubtitleCueDto c = cues.get(i);
                    if (c != null && c.text() != null && !c.text().isBlank()) {
                        scriptBuf.append(i + 1).append("컷(")
                                .append(String.format(Locale.US, "%.1f~%.1fs", c.startSec(), c.endSec()))
                                .append("): ").append(c.text().trim()).append("\n");
                    }
                }
            }
            Map<String, Object> sysMsg = Map.of(
                    "role", "system",
                    "content",
                    "당신은 대한민국 대학 입시홍보영상 공모전 심사위원장 겸 실제 고3 수험생 대표입니다. "
                            + "실제 완성 영상의 컷별 화면 관찰(Vision AI)과 자막 대본을 아래 객관적 5대 루브릭(각 0~20점, 총 100점)으로 공정·정밀하게 채점하세요. "
                            + "중요: 실제 영상·대본에 이미 들어 있는 질문 훅·구체 수치(등록금 0원·1:1 지도·자격증·취업률)·전공 실습 장면·실제 대학 캠퍼스를 없다고 허위 감점하거나 습관적으로 65점대에 고정하지 말고, 루브릭 근거대로 50~96점 범위에서 변별력 있게 채점하세요.\n"
                            + "- hookPower(0~20): 1컷 대본이 수험생 고민·등록금 걱정·반전 질문으로 시작하거나 강렬한 전공 장비/현장 훅이면 16~20, 평범한 인사·기관 소개면 7~12.\n"
                            + "- storyEmotion(0~20): 공감 질문·구어체 존댓말(~죠?/~해요)과 기승전결 흐름이 자연스러우면 16~20, 딱딱한 공문서/열거형 낭독이면 7~12.\n"
                            + "- visualAction(0~20): 중반 컷에 전공 장비 조작·교수 1:1 지도·실습 협업 등 구체적 전공 액션이 보이면 16~20, 모든 컷에서 정면 카메라만 보고 서서 말하면 6~11.\n"
                            + "- enrollDesire(0~20): 등록금 0원·전액장학금·1:1 지도·국가자격증/공무원/취업률·기숙사 등 구체 혜택 2개 이상이 설득력 있게 전달되면 16~20, 추상 구호뿐이면 7~12.\n"
                            + "- schoolIdentity(0~20): 충남도립대+대상 학과명+실제 캠퍼스/실습실 정체성이 명확하면 16~20, 모호하면 8~12.\n"
                            + "반드시 순수 JSON 객체 하나만 출력하세요:\n"
                            + "{\"hookPower\":정수,\"storyEmotion\":정수,\"visualAction\":정수,\"enrollDesire\":정수,\"schoolIdentity\":정수,"
                            + "\"teenReaction\":\"고3 수험생이 쇼츠를 보고 바로 내뱉을 솔직한 한국어 한 줄 평가(70자 이내)\","
                            + "\"judgeVerdict\":\"공모전 심사위원 관점의 객관적인 한 줄 총평(90자 이내)\","
                            + "\"topImprovements\":[\"더 높은 점수를 위한 구체적 연출·대본 개선안 1\",\"개선안 2\",\"개선안 3\"]}"
            );
            String userPrompt = "평가 대상 대학/학과: " + (dept == null || dept.isBlank() ? "충남도립대학교" : dept.trim()) + "\n"
                    + "영상 제목: " + (title == null || title.isBlank() ? "홍보영상" : title.trim())
                    + " (" + Math.round(durationSec) + "초)\n"
                    + CnsuDepartmentDnaCatalog.formatDirectorBrief(dept) + "\n"
                    + "[실제 영상 컷별 화면 분석(Vision AI 관찰)]\n" + String.join("\n", sceneDescriptions) + "\n"
                    + (visualIssues.isEmpty() ? "" : "[감지된 시각 결함]\n" + String.join("\n", visualIssues) + "\n")
                    + "[실제 영상 대본·자막]\n" + (scriptBuf.isEmpty() ? "(자막 없음)\n" : scriptBuf)
                    + "\n위 실제 화면과 대본만 보고 '이 영상을 본 고3이 우리 대학/학과에 진짜 오고 싶어질까? 공모전 대상감인가?'를 위 5대 루브릭(각 0~20점) 기준에 따라 공정·객관적으로 채점해 JSON으로만 답하세요.";

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", textModel);
            body.put("stream", false);
            body.put("format", "json");
            body.put("keep_alive", "60s");
            body.put("options", Map.of("temperature", 0.25, "num_predict", 520));
            body.put("messages", List.of(sysMsg, Map.of("role", "user", "content", userPrompt)));

            HttpRequest req = HttpRequest.newBuilder(URI.create(chatUrl))
                    .timeout(Duration.ofSeconds(45))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body), StandardCharsets.UTF_8))
                    .build();

            var resp = BoundedHttpReader.sendBytes(httpClient, req, MAX_RESPONSE_BYTES);
            String respBody = resp.bodyAsString();
            if (resp.statusCode() < 200 || resp.statusCode() >= 300 || respBody == null || respBody.isBlank()) {
                return null;
            }
            JsonNode root = objectMapper.readTree(respBody);
            String content = root.path("message").path("content").asText("");
            return parseViewerAppealJson(content, textModel).orElse(null);
        } catch (Exception e) {
            log.debug("Viewer appeal evaluation skipped gracefully: {}", e.getMessage());
            return null;
        }
    }

    /** 수험생·공모전 심사위원 JSON 응답을 안전하게 파싱·점수 합산·등급 산정합니다 (단위 테스트 검증 가능). */
    public Optional<ViewerAppealReport> parseViewerAppealJson(String rawContent, String modelName) {
        if (rawContent == null || rawContent.isBlank()) {
            return Optional.empty();
        }
        String cleaned = extractJsonObject(rawContent);
        if (cleaned == null) {
            return Optional.empty();
        }
        try {
            JsonNode n = objectMapper.readTree(cleaned);
            if (n == null || !n.isObject()) {
                return Optional.empty();
            }
            int hook = Math.max(0, Math.min(20, n.path("hookPower").asInt(12)));
            int story = Math.max(0, Math.min(20, n.path("storyEmotion").asInt(12)));
            int action = Math.max(0, Math.min(20, n.path("visualAction").asInt(12)));
            int enroll = Math.max(0, Math.min(20, n.path("enrollDesire").asInt(12)));
            int identity = Math.max(0, Math.min(20, n.path("schoolIdentity").asInt(14)));
            int total = hook + story + action + enroll + identity;
            String grade = total >= 88 ? "대상급(S)"
                    : total >= 78 ? "우수상급(A)"
                    : total >= 68 ? "입선급(B)"
                    : total >= 55 ? "안내문 수준(C)" : "재기획 필요(D)";
            String teen = sanitizeLine(n.path("teenReaction").asText(""), 140);
            String verdict = sanitizeLine(n.path("judgeVerdict").asText(""), 160);
            List<String> improvements = readSanitizedStringArray(n.path("topImprovements"), 3, 140);
            return Optional.of(new ViewerAppealReport(
                    modelName == null || modelName.isBlank() ? "qwen2.5:14b" : modelName,
                    total, grade, hook, story, action, enroll, identity,
                    teen, verdict, List.copyOf(improvements)
            ));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    private boolean isVisionQaReady(Path videoPath) {
        if (aiProperties == null || aiProperties.getLlm() == null
                || !aiProperties.getLlm().isVisionQaEnabled()
                || !"live".equalsIgnoreCase(aiProperties.resolveLlmMode())) {
            return false;
        }
        if (videoPath == null || !Files.isRegularFile(videoPath)) {
            return false;
        }
        try {
            if (Files.size(videoPath) <= 256L) {
                return false;
            }
        } catch (Exception e) {
            return false;
        }
        return composerService != null && composerService.isFfmpegAvailable();
    }

    private String resolveVisionModel() {
        String raw = aiProperties.getLlm().getVisionModel();
        return (raw == null || raw.isBlank()) ? "qwen2.5vl:7b" : raw.trim();
    }

    /** {@code app.ai.llm.baseUrl}({@code http://ollama:11434/v1})에서 Ollama 네이티브 {@code /api/chat} URL을 안전하게 도출합니다. */
    String resolveOllamaChatUrl() {
        String rawBase = aiProperties.getLlm().getBaseUrl();
        if (rawBase == null || rawBase.isBlank()) {
            return null;
        }
        String trimmed = rawBase.trim().replaceAll("/+$", "");
        if (trimmed.endsWith("/v1")) {
            trimmed = trimmed.substring(0, trimmed.length() - 3);
        }
        String candidate = trimmed + "/api/chat";
        try {
            URI uri = URI.create(candidate);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null
                    || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
                return null;
            }
            // 클라우드 메타데이터 IP(169.254.169.254)만 차단하고 로컬/사내 Docker 호스트(ollama, 127.0.0.1 등) 허용
            if (STRICT_IPV4_RE.matcher(host).matches() || host.contains(":")) {
                InetAddress addr = InetAddress.getByName(host);
                if (addr instanceof Inet4Address && addr.isLinkLocalAddress()) {
                    return null;
                }
                if (addr instanceof Inet6Address && addr.isLinkLocalAddress()) {
                    return null;
                }
            }
            return candidate;
        } catch (Exception e) {
            return null;
        }
    }

    static List<Double> computeSampleTimestamps(double mainDurationSec, List<SubtitleCueDto> cues) {
        double safeDur = Math.max(2.0, mainDurationSec);
        List<Double> out = new ArrayList<>();
        if (cues != null && !cues.isEmpty()) {
            int limit = Math.min(MAX_SAMPLED_FRAMES, cues.size());
            for (int i = 0; i < limit; i++) {
                SubtitleCueDto c = cues.get(i);
                if (c == null) {
                    continue;
                }
                double start = Math.max(0.0, c.startSec());
                double end = Math.min(safeDur, Math.max(start + 0.6, c.endSec()));
                // v4.0.1: 각 컷의 핵심 액션이 가장 선명한 38% 지점을 샘플링(컷 말미 전환 직전 프레임 회피)
                double peak = Math.max(0.5, Math.min(safeDur - 0.35, start + (end - start) * 0.38));
                out.add(Math.round(peak * 10.0) / 10.0);
            }
        }
        if (out.isEmpty()) {
            int cuts = Math.max(2, Math.min(MAX_SAMPLED_FRAMES, (int) Math.round(safeDur / 5.0)));
            double step = safeDur / cuts;
            for (int i = 0; i < cuts; i++) {
                double mid = Math.max(0.5, Math.min(safeDur - 0.35, i * step + step * 0.45));
                out.add(Math.round(mid * 10.0) / 10.0);
            }
        }
        return out;
    }

    private boolean extractScaledKeyframe(Path videoPath, double timestampSec, Path outputJpg) {
        String bin = (aiProperties.getFfmpeg().getBinary() == null || aiProperties.getFfmpeg().getBinary().isBlank())
                ? "ffmpeg" : aiProperties.getFfmpeg().getBinary().trim();
        String ts = String.format(Locale.US, "%.2f", Math.max(0.1, timestampSec));
        try {
            ProcessBuilder pb = new ProcessBuilder(
                    bin, "-nostdin", "-y",
                    "-ss", ts,
                    "-i", videoPath.toString(),
                    "-vframes", "1",
                    "-vf", "scale=640:-2",
                    "-q:v", "4",
                    outputJpg.toString()
            );
            pb.redirectErrorStream(true);
            pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            Process p = pb.start();
            try {
                p.getOutputStream().close();
            } catch (Exception ignored) {
            }
            boolean finished = p.waitFor(15, java.util.concurrent.TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                return false;
            }
            return p.exitValue() == 0 && Files.isRegularFile(outputJpg) && Files.size(outputJpg) > 512L;
        } catch (Exception e) {
            return false;
        }
    }

    private static String extractJsonObject(String raw) {
        String s = raw.trim();
        if (s.startsWith("```")) {
            s = s.replaceFirst("^```[a-zA-Z]*\\s*", "").replaceFirst("\\s*```$", "").trim();
        }
        int start = s.indexOf('{');
        int end = s.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return null;
        }
        return s.substring(start, end + 1);
    }

    private static List<String> readSanitizedStringArray(JsonNode arrNode, int maxItems, int maxChars) {
        if (arrNode == null || !arrNode.isArray()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (JsonNode item : arrNode) {
            if (out.size() >= maxItems) {
                break;
            }
            String clean = sanitizeLine(item.asText(""), maxChars);
            if (!clean.isBlank()) {
                out.add(clean);
            }
        }
        return out;
    }

    private static String sanitizeLine(String raw, int maxChars) {
        if (raw == null) {
            return "";
        }
        String clean = raw.replaceAll("[\\r\\n\\t\\u0000-\\u001F\\u007F]+", " ")
                .replaceAll("\\s{2,}", " ")
                .trim();
        if (clean.length() > maxChars) {
            return clean.substring(0, maxChars).trim();
        }
        return clean;
    }
}
