package kr.cnsu.shortsapi.ai.adapter;

import java.math.BigDecimal;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import kr.cnsu.shortsapi.ai.config.AiPipelineProperties;
import kr.cnsu.shortsapi.ai.service.FfmpegVideoComposerService;
import kr.cnsu.shortsapi.storage.service.MediaStorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * v7.0 오픈소스 방송 성우 보이스오버 어댑터 (Supertone Supertonic 3 ONNX CPU · $0 무료 로컬).
 *
 * <p><b>동작 전략:</b>
 * <ul>
 *   <li>사용자가 방송 성우 보이스({@code supertonic_f1..m2})를 선택하고 사내 {@code tts-worker}가 설정·응답하면,
 *       44.1kHz 방송 품질 WAV와 컷별 샘플 정밀도 자막 타임코드를 $0으로 즉시 합성합니다.</li>
 *   <li>사용자가 직접 말하기·립싱크({@code kling_native} 또는 레거시 보이스)를 선택하거나,
 *       로컬/테스트 환경에서 {@code app.ai.tts.api-url}이 비어 있거나 워커가 일시 오프라인이면
 *       {@link KlingNativeAudioAdapter}로 우아하게 폴백해 기존 영상 제작·테스트가 100% 무중단 유지됩니다.</li>
 * </ul>
 */
@Primary
@Component("supertonicTtsAdapter")
public class SupertonicTtsAdapter implements TtsSynthesizerAdapter {

    private static final Logger log = LoggerFactory.getLogger(SupertonicTtsAdapter.class);
    private static final long MAX_RESPONSE_BYTES = 35L * 1024 * 1024;
    private static final Pattern STRICT_IPV4_RE = Pattern.compile(
            "^(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(?:\\.(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}$");

    private final AiPipelineProperties aiProperties;
    private final MediaStorageService storageService;
    private final ObjectMapper objectMapper;
    private final KlingNativeAudioAdapter klingFallback;
    private final HttpClient httpClient;

    public SupertonicTtsAdapter(
            AiPipelineProperties aiProperties,
            MediaStorageService storageService,
            ObjectMapper objectMapper,
            KlingNativeAudioAdapter klingFallback
    ) {
        this.aiProperties = aiProperties;
        this.storageService = storageService;
        this.objectMapper = objectMapper;
        this.klingFallback = klingFallback;
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    /** 선택된 보이스 코드가 외부 방송 성우 보이스오버(Qwen3-TTS GPU / Supertonic 3) 모드인지 판별합니다. */
    public static boolean isExternalVoiceoverVoice(String ttsVoice) {
        if (ttsVoice == null || ttsVoice.isBlank()) {
            return false;
        }
        String norm = ttsVoice.trim().toLowerCase(Locale.ROOT);
        return norm.startsWith("supertonic_")
                || norm.startsWith("qwen_")
                || norm.startsWith("studio_vo_")
                || norm.startsWith("방송 성우");
    }

    /** 안전한 내부 TTS 워커 엔드포인트가 설정되어 있는지 확인합니다. */
    public boolean isWorkerConfigured() {
        return resolveSafeWorkerBaseUri() != null;
    }

    /**
     * v7.1: Kling 연속 멀티샷의 실측 시각 컷 경계({@code visualCuts})를 각 컷의 {@code windowStartSec/windowEndSec}에
     * 주입하여 방송 성우 음성과 자막이 화면 전환 프레임에 0.00초 오차로 정확히 잠기도록 합니다.
     */
    public static List<CutNarration> applyVisualCutWindows(
            List<CutNarration> baseCuts,
            List<Double> visualCuts,
            double actualDurationSec
    ) {
        if (baseCuts == null || baseCuts.isEmpty()) {
            return List.of();
        }
        int n = baseCuts.size();
        if (visualCuts == null || visualCuts.size() != n - 1 || actualDurationSec <= 2.0) {
            return baseCuts;
        }
        List<CutNarration> windowed = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            CutNarration c = baseCuts.get(i);
            double wStart = (i == 0) ? 0.0 : visualCuts.get(i - 1);
            double wEnd = (i == n - 1) ? actualDurationSec : visualCuts.get(i);
            if (wEnd <= wStart + 0.5) {
                return baseCuts;
            }
            windowed.add(new CutNarration(
                    c.index(),
                    c.text(),
                    Math.max(1.0, wEnd - wStart),
                    Math.round(wStart * 100.0) / 100.0,
                    Math.round(wEnd * 100.0) / 100.0
            ));
        }
        return windowed;
    }

    @Override
    public TtsResult synthesize(TtsCommand command) {
        if (command == null || !isExternalVoiceoverVoice(command.ttsVoice())) {
            return klingFallback.synthesize(command);
        }
        TimedTtsResult timed = synthesizeCuts(
                command.requestId(),
                command.version(),
                command.ttsVoice(),
                List.of(new CutNarration(1, command.fullNarrationKo(), Math.max(4, command.targetDurationSec()))),
                command.targetDurationSec()
        );
        return new TtsResult(
                timed.audioStorageKey(),
                timed.audioPublicUrl(),
                (int) Math.max(1, Math.round(timed.durationSec())),
                timed.costUsd(),
                timed.summaryLog()
        );
    }

    @Override
    public TimedTtsResult synthesizeCuts(
            Long requestId,
            int version,
            String ttsVoice,
            List<CutNarration> cuts,
            int targetDurationSec
    ) {
        if (!isExternalVoiceoverVoice(ttsVoice) || cuts == null || cuts.isEmpty()) {
            return fallbackToKling(requestId, version, ttsVoice, cuts, targetDurationSec, null);
        }
        URI baseUri = resolveSafeWorkerBaseUri();
        if (baseUri == null) {
            return fallbackToKling(requestId, version, ttsVoice, cuts, targetDurationSec,
                    "TTS 워커 미설정 — 영상 자체 음성 자동 전환");
        }
        List<Map<String, Object>> cutPayloads = new ArrayList<>();
        for (CutNarration cut : cuts) {
            if (cut == null) {
                continue;
            }
            String txt = cut.text() == null ? "" : cut.text().trim();
            if (txt.isEmpty()) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("index", Math.max(1, cut.index()));
            item.put("text", txt);
            item.put("targetSec", Math.max(1.0, cut.targetSec()));
            if (cut.windowStartSec() != null && cut.windowEndSec() != null
                    && cut.windowEndSec() > cut.windowStartSec() + 0.4) {
                item.put("windowStartSec", cut.windowStartSec());
                item.put("windowEndSec", cut.windowEndSec());
            }
            cutPayloads.add(item);
        }
        if (cutPayloads.isEmpty()) {
            return fallbackToKling(requestId, version, ttsVoice, cuts, targetDurationSec, null);
        }

        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("cuts", cutPayloads);
            body.put("voice", normalizeVoiceCode(ttsVoice));
            body.put("totalDurationSec", Math.max(5, targetDurationSec));
            body.put("speed", 1.04);
            body.put("lang", "ko");

            int timeoutSec = (aiProperties.getTts() != null && aiProperties.getTts().getTimeoutSeconds() > 5)
                    ? aiProperties.getTts().getTimeoutSeconds()
                    : 120;
            String normalizedBase = baseUri.toString().replaceAll("/+$", "");
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(URI.create(normalizedBase + "/synthesize-cuts"))
                    .timeout(Duration.ofSeconds(timeoutSec))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body), StandardCharsets.UTF_8));
            String workerToken = aiProperties.getTvcf() != null ? aiProperties.getTvcf().getInternalWorkerToken() : null;
            if (workerToken != null && !workerToken.isBlank()) {
                reqBuilder.header("X-Internal-Worker-Token", workerToken.trim());
            }

            BoundedHttpReader.BoundedResponse resp = BoundedHttpReader.sendBytes(
                    httpClient, reqBuilder.build(), MAX_RESPONSE_BYTES);
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                log.warn("Supertonic TTS worker returned HTTP {} for req #{} v{}; falling back to Kling native audio",
                        resp.statusCode(), requestId, version);
                return fallbackToKling(requestId, version, ttsVoice, cuts, targetDurationSec,
                        "방송 성우 워커 응답 오류(HTTP " + resp.statusCode() + ") — 자동 폴백");
            }

            Map<String, Object> json = objectMapper.readValue(resp.body(), new TypeReference<>() {});
            String wavB64 = json.get("wavBase64") instanceof String s ? s : "";
            if (wavB64.isBlank()) {
                return fallbackToKling(requestId, version, ttsVoice, cuts, targetDurationSec,
                        "방송 성우 오디오 비어 있음 — 자동 폴백");
            }
            byte[] wavBytes = Base64.getDecoder().decode(wavB64);
            if (wavBytes.length < 44
                    || wavBytes[0] != 'R' || wavBytes[1] != 'I' || wavBytes[2] != 'F' || wavBytes[3] != 'F') {
                log.warn("Supertonic TTS worker returned invalid WAV bytes (len={}) for req #{}", wavBytes.length, requestId);
                return fallbackToKling(requestId, version, ttsVoice, cuts, targetDurationSec,
                        "오디오 형식 검증 실패 — 자동 폴백");
            }

            String storageKey = "videos/" + FfmpegVideoComposerService.newPhysicalMediaToken() + "-vo.wav";
            storageService.storeBytes(storageKey, wavBytes);
            String publicUrl = "/api/v1/files/" + storageKey;

            double durationSec = targetDurationSec;
            if (json.get("durationSec") instanceof Number n && n.doubleValue() > 0.5) {
                durationSec = n.doubleValue();
            }
            List<TimedCutCue> exactCues = new ArrayList<>();
            if (json.get("cues") instanceof List<?> rawCues) {
                for (Object obj : rawCues) {
                    if (obj instanceof Map<?, ?> cm) {
                        int idx = cm.get("index") instanceof Number n ? n.intValue() : (exactCues.size() + 1);
                        double st = cm.get("startSec") instanceof Number n ? n.doubleValue() : 0.0;
                        double en = cm.get("endSec") instanceof Number n ? n.doubleValue() : (st + 3.0);
                        String txt = cm.get("text") instanceof String s ? s.trim() : "";
                        if (!txt.isEmpty() && en > st) {
                            exactCues.add(new TimedCutCue(idx, st, en, txt));
                        }
                    }
                }
            }

            String voiceLabel = KlingNativeAudioAdapter.describeVoiceProfile(ttsVoice);
            String engineUsed = json.get("engineUsed") instanceof String s && !s.isBlank() ? s.trim() : "supertonic-3";
            String engineBadge = engineUsed.startsWith("qwen3") ? "Qwen3-TTS GPU" : "Supertonic 3";
            String summary = "방송 성우 보이스오버 합성 완료 (" + engineBadge + " · " + voiceLabel + " · "
                    + String.format(Locale.US, "%.1f", durationSec) + "초 · " + exactCues.size() + "컷 정밀 싱크 · $0)";
            log.info("Broadcast voiceover ({}) synthesized for req #{} v{}: key={} dur={}s cues={}",
                    engineUsed, requestId, version, storageKey, String.format(Locale.US, "%.2f", durationSec), exactCues.size());
            return new TimedTtsResult(
                    storageKey,
                    publicUrl,
                    durationSec,
                    BigDecimal.ZERO.setScale(4),
                    summary,
                    exactCues,
                    true
            );
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return fallbackToKling(requestId, version, ttsVoice, cuts, targetDurationSec, "합성 중단 — 자동 폴백");
        } catch (Exception e) {
            log.warn("Supertonic TTS worker unreachable for req #{} v{} ({}); falling back to Kling native audio",
                    requestId, version, e.getMessage());
            return fallbackToKling(requestId, version, ttsVoice, cuts, targetDurationSec,
                    "방송 성우 워커 오프라인 — 영상 자체 음성 자동 전환");
        }
    }

    private TimedTtsResult fallbackToKling(
            Long requestId,
            int version,
            String ttsVoice,
            List<CutNarration> cuts,
            int targetDurationSec,
            String reason
    ) {
        String combined = cuts == null ? "" : cuts.stream()
                .map(c -> c == null || c.text() == null ? "" : c.text().trim())
                .filter(s -> !s.isBlank())
                .reduce((a, b) -> a + " " + b)
                .orElse("");
        TtsResult base = klingFallback.synthesize(new TtsCommand(requestId, version, ttsVoice, combined, targetDurationSec));
        String logText = (reason != null && !reason.isBlank())
                ? base.summaryLog() + " (" + reason + ")"
                : base.summaryLog();
        return new TimedTtsResult(
                null,
                null,
                targetDurationSec,
                BigDecimal.ZERO.setScale(4),
                logText,
                List.of(),
                false
        );
    }

    private static String normalizeVoiceCode(String ttsVoice) {
        if (ttsVoice == null || ttsVoice.isBlank()) {
            return "supertonic_f1";
        }
        String norm = ttsVoice.trim().toLowerCase(Locale.ROOT);
        if (norm.startsWith("supertonic_") || norm.startsWith("studio_vo_")) {
            return norm;
        }
        if (norm.contains("남성") && (norm.contains("에너") || norm.contains("활기"))) {
            return "supertonic_m2";
        }
        if (norm.contains("남성")) {
            return "supertonic_m1";
        }
        if (norm.contains("차분")) {
            return "supertonic_f2";
        }
        return "supertonic_f1";
    }

    /** SSRF 방어: 루프백 · 단일 라벨 Docker 서비스명 · 사설 RFC1918 IP만 허용합니다. */
    private URI resolveSafeWorkerBaseUri() {
        String raw = aiProperties.getTts() != null ? aiProperties.getTts().getApiUrl() : null;
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            String normalized = raw.trim().replaceAll("/+$", "");
            URI parsed = URI.create(normalized);
            if (parsed.getRawUserInfo() != null || parsed.getRawFragment() != null) {
                return null;
            }
            String scheme = parsed.getScheme() == null ? "" : parsed.getScheme().toLowerCase(Locale.ROOT);
            if (!"http".equals(scheme) && !"https".equals(scheme)) {
                return null;
            }
            String host = parsed.getHost() == null ? "" : parsed.getHost().toLowerCase(Locale.ROOT);
            if (host.isBlank()) {
                return null;
            }
            boolean syntaxOk = "127.0.0.1".equals(host) || "localhost".equals(host) || "host.docker.internal".equals(host)
                    || (!host.contains(".") && !host.contains(":") && host.matches("^[a-z][a-z0-9-]{0,62}$"))
                    || (STRICT_IPV4_RE.matcher(host).matches()
                        && (host.startsWith("10.") || host.startsWith("192.168.") || host.startsWith("172.")));
            if (!syntaxOk) {
                return null;
            }
            for (InetAddress addr : InetAddress.getAllByName(host)) {
                if (addr.isLinkLocalAddress() || addr.isMulticastAddress() || addr.isAnyLocalAddress()) {
                    return null;
                }
                if (!addr.isLoopbackAddress() && !addr.isSiteLocalAddress()) {
                    if (addr instanceof Inet4Address) {
                        return null;
                    }
                    if (addr instanceof Inet6Address && (addr.getAddress()[0] & 0xFE) != 0xFC) {
                        return null;
                    }
                }
            }
            return parsed;
        } catch (Exception e) {
            return null;
        }
    }
}
