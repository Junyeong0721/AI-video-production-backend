package kr.cnsu.shortsapi.ai.adapter;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import kr.cnsu.shortsapi.ai.config.AiPipelineProperties;
import kr.cnsu.shortsapi.storage.service.MediaStorageService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 실외부 Google Cloud TTS (Chirp 3 HD) 한국어 음성 합성 어댑터 (app.ai.mode=live).
 * - S03 성우 3종(ko_female_bright / ko_male_trust / ko_female_anchor)을 한국어 Chirp 3 HD 보이스로 매핑합니다.
 * - 합성된 MP3는 UUID 기반 경로(videos/tts-{uuid}.mp3)에 저장해 S05 진행 화면에서 즉시 미리듣기 가능합니다.
 */
@Component("liveTtsSynthesizerAdapter")
@ConditionalOnProperty(prefix = "app.ai", name = "mode", havingValue = "live")
public class LiveTtsSynthesizerAdapter implements TtsSynthesizerAdapter {

    private static final BigDecimal COST_PER_CHAR_USD = new BigDecimal("0.00003");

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
                .build();
    }

    @Override
    public TtsResult synthesize(TtsCommand command) {
        String apiKey = resolveApiKey();
        String narration = command.fullNarrationKo() == null ? "" : command.fullNarrationKo().trim();
        if (narration.isBlank()) {
            throw new IllegalStateException("TTS 합성할 한국어 내레이션 대본이 비어 있습니다.");
        }

        String googleVoiceName = mapVoiceName(command.ttsVoice());
        String baseUrl = aiProperties.getTts().getBaseUrl().replaceAll("/+$", "");
        URI uri = URI.create(baseUrl + "/v1/text:synthesize");

        Map<String, Object> payload = Map.of(
                "input", Map.of("text", narration),
                "voice", Map.of("languageCode", "ko-KR", "name", googleVoiceName),
                "audioConfig", Map.of("audioEncoding", "MP3", "speakingRate", 1.0)
        );

        try {
            String bodyJson = objectMapper.writeValueAsString(payload);
            HttpRequest req = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(Math.max(5, aiProperties.getTts().getTimeoutSeconds())))
                    .header("Content-Type", "application/json")
                    .header("X-Goog-Api-Key", apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(bodyJson, StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IllegalStateException("Google Cloud TTS 호출 실패 (HTTP " + resp.statusCode() + ")");
            }
            JsonNode root = objectMapper.readTree(resp.body());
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
            throw new IllegalStateException("TTS API 통신 중 오류: " + e.getMessage(), e);
        }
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
