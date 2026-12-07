package kr.cnsu.shortsapi.ai.adapter;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import kr.cnsu.shortsapi.ai.config.AiPipelineProperties;
import kr.cnsu.shortsapi.storage.service.MediaStorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 실외부 Google Cloud TTS (Chirp 3 HD) 한국어 음성 합성 어댑터 (app.ai.mode=live).
 * - S03 성우 3종(ko_female_bright / ko_male_trust / ko_female_anchor)을 한국어 Chirp 3 HD 보이스로 매핑합니다.
 * - UTF-8 5,000바이트 입력 상한, 25MB 스트리밍 응답 상한, targetDurationSec 기반 발화 속도(1.0~1.20) 보정을 적용합니다.
 */
@Component("liveTtsSynthesizerAdapter")
@ConditionalOnProperty(prefix = "app.ai", name = "mode", havingValue = "live")
public class LiveTtsSynthesizerAdapter implements TtsSynthesizerAdapter {

    private static final Logger log = LoggerFactory.getLogger(LiveTtsSynthesizerAdapter.class);
    private static final BigDecimal COST_PER_CHAR_USD = new BigDecimal("0.00003");
    private static final long MAX_TTS_RESPONSE_BYTES = 25L * 1024 * 1024;
    private static final int MAX_INPUT_UTF8_BYTES = 4900;

    private final AiPipelineProperties aiProperties;
    private final MediaStorageService storageService;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public LiveTtsSynthesizerAdapter(
            AiPipelineProperties aiProperties,
            MediaStorageService storageService,
            ObjectMapper objectMapper
    ) {
        this.aiProperties = aiProperties;
        this.storageService = storageService;
        this.objectMapper = objectMapper;
        int timeoutSec = Math.max(5, aiProperties.getTts().getTimeoutSeconds());
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(Math.min(15, timeoutSec)))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    @Override
    public TtsResult synthesize(TtsCommand command) {
        String apiKey = resolveApiKey();
        String rawNarration = command.fullNarrationKo() == null ? "" : command.fullNarrationKo().trim();
        if (rawNarration.isBlank()) {
            throw new IllegalStateException("TTS 합성할 한국어 내레이션 대본이 비어 있습니다.");
        }
        String narration = clampUtf8Bytes(rawNarration, MAX_INPUT_UTF8_BYTES);

        String googleVoiceName = mapVoiceName(command.ttsVoice());
        String baseUrl = aiProperties.getTts().getBaseUrl().replaceAll("/+$", "");
        URI uri = URI.create(baseUrl + "/v1/text:synthesize");
        double speakingRate = computeSpeakingRate(narration, command.targetDurationSec());

        Map<String, Object> payload = Map.of(
                "input", Map.of("text", narration),
                "voice", Map.of("languageCode", "ko-KR", "name", googleVoiceName),
                "audioConfig", Map.of("audioEncoding", "MP3", "speakingRate", speakingRate)
        );

        try {
            String bodyJson = objectMapper.writeValueAsString(payload);
            HttpRequest req = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(Math.max(5, aiProperties.getTts().getTimeoutSeconds())))
                    .header("Content-Type", "application/json")
                    .header("X-Goog-Api-Key", apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(bodyJson, StandardCharsets.UTF_8))
                    .build();

            BoundedHttpReader.BoundedResponse resp = BoundedHttpReader.sendBytes(httpClient, req, MAX_TTS_RESPONSE_BYTES);
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IllegalStateException("Google Cloud TTS 호출 실패 (HTTP " + resp.statusCode() + ")");
            }
            JsonNode root = objectMapper.readTree(resp.bodyAsString());
            String base64Audio = root.path("audioContent").asText("");
            if (base64Audio.isBlank()) {
                throw new IllegalStateException("Google Cloud TTS 응답에 audioContent가 없습니다.");
            }
            byte[] mp3Bytes = Base64.getDecoder().decode(base64Audio);
            if (mp3Bytes.length == 0) {
                throw new IllegalStateException("TTS 오디오 바이트가 비어 있습니다.");
            }

            String token = UUID.randomUUID().toString().replace("-", "");
            String storageKey = "videos/tts-" + token + ".mp3";
            storageService.storeBytes(storageKey, mp3Bytes);

            BigDecimal cost = COST_PER_CHAR_USD.multiply(BigDecimal.valueOf(narration.length()))
                    .setScale(4, RoundingMode.HALF_UP);
            return new TtsResult(
                    storageKey,
                    "/api/v1/files/" + storageKey,
                    command.targetDurationSec(),
                    cost,
                    "Google Cloud TTS 실합성 완료 (" + googleVoiceName + ", " + narration.length() + "자)"
            );
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("TTS 음성 합성이 중단되었습니다.", e);
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Google Cloud TTS call exception: {}", e.getMessage());
            throw new IllegalStateException("TTS API 통신 중 오류가 발생했습니다.", e);
        }
    }

    /** 0.3초 xfade 중첩으로 단축되는 영상 실길이에 맞춰 TTS 말미 절단을 방지하도록 발화 속도(1.0~1.20) 자동 보정 (QA10 P1-5) */
    static double computeSpeakingRate(String narration, int targetDurationSec) {
        if (targetDurationSec <= 0 || narration == null || narration.isBlank()) {
            return 1.0;
        }
        int cutCount = Math.max(1, targetDurationSec / 5);
        double effectiveSec = Math.max(1.0, targetDurationSec - 0.3 * (cutCount - 1) - 0.4);
        long nonSpaceChars = narration.replaceAll("\\s+", "").codePoints().count();
        double expectedSecAt1x = nonSpaceChars / 4.2;
        if (expectedSecAt1x <= effectiveSec) {
            return 1.0;
        }
        double ratio = Math.min(1.20, Math.max(1.0, expectedSecAt1x / effectiveSec));
        return Math.round(ratio * 100.0) / 100.0;
    }

    static String clampUtf8Bytes(String input, int maxBytes) {
        byte[] all = input.getBytes(StandardCharsets.UTF_8);
        if (all.length <= maxBytes) {
            return input;
        }
        StringBuilder sb = new StringBuilder();
        int bytes = 0;
        for (int i = 0; i < input.length(); ) {
            int cp = input.codePointAt(i);
            String ch = new String(Character.toChars(cp));
            int cpBytes = ch.getBytes(StandardCharsets.UTF_8).length;
            if (bytes + cpBytes > maxBytes) {
                break;
            }
            sb.append(ch);
            bytes += cpBytes;
            i += Character.charCount(cp);
        }
        return sb.toString().trim();
    }

    private String resolveApiKey() {
        String ttsKey = aiProperties.getTts().getApiKey();
        if (ttsKey != null && !ttsKey.isBlank()) {
            return ttsKey.trim();
        }
        String geminiKey = aiProperties.getGemini().getApiKey();
        if (geminiKey != null && !geminiKey.isBlank()) {
            return geminiKey.trim();
        }
        throw new IllegalStateException("live 모드에서는 GOOGLE_TTS_API_KEY(또는 GEMINI_API_KEY) 설정이 필요합니다.");
    }

    static String mapVoiceName(String ttsVoice) {
        if (ttsVoice == null) {
            return "ko-KR-Chirp3-HD-Aoede";
        }
        return switch (ttsVoice.trim()) {
            case "ko_male_trust" -> "ko-KR-Chirp3-HD-Charon";
            case "ko_female_anchor" -> "ko-KR-Chirp3-HD-Kore";
            default -> "ko-KR-Chirp3-HD-Aoede";
        };
    }
}
