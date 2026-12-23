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
import kr.cnsu.shortsapi.ai.config.AiPipelineProperties;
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

    /** 멀티모달 Vision QA 구조화 리포트 (`video_versions.speech_qa_json.visualQa`). */
    public record VisualQaReport(
            String model,
            int visualScore,
            String severity,
            String summary,
            List<String> issues,
            List<String> sceneDescriptions,
            List<Double> sampledTimestamps
    ) {}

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

            return Optional.of(new VisualQaReport(
                    visionModel,
                    avgScore,
                    worstSeverity,
                    summary,
                    List.copyOf(allIssues),
                    List.copyOf(allDescriptions),
                    List.copyOf(extractedTimestamps)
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
                double mid = Math.max(0.5, Math.min(safeDur - 0.35, (start + end) / 2.0));
                out.add(Math.round(mid * 10.0) / 10.0);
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
            Process p = pb.start();
            // stderr/stdout 버퍼 고갈 방지용 비동기 드레인
            byte[] ignored = p.getInputStream().readAllBytes();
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
