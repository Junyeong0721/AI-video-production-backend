package kr.cnsu.shortsapi.ai.adapter;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import kr.cnsu.shortsapi.ai.config.AiPipelineProperties;
import kr.cnsu.shortsapi.common.enums.VideoResolution;
import kr.cnsu.shortsapi.storage.service.MediaStorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 실외부 Kling 영상 생성·립싱크 비동기 어댑터 (app.ai.mode=live).
 * - KLING_ACCESS_KEY + KLING_SECRET_KEY 설정 시 공식 HS256 JWT 인증, 미설정 시 KLING_API_KEY Bearer 인증을 사용합니다.
 * - 참조 캠퍼스 사진(refPhotoStorageKey)이 있으면 image2video, 없으면 text2video 엔드포인트를 호출합니다.
 * - 비동기 task_id를 폴링해 완성 MP4를 안전 다운로드(최대 100MB)하고 MediaStorageService에 저장합니다.
 */
@Component("liveVideoGeneratorAdapter")
@ConditionalOnProperty(prefix = "app.ai", name = "mode", havingValue = "live")
public class LiveVideoGeneratorAdapter implements VideoGeneratorAdapter {

    private static final Logger log = LoggerFactory.getLogger(LiveVideoGeneratorAdapter.class);
    private static final long MAX_DOWNLOAD_BYTES = 100L * 1024 * 1024;
    private static final String NEGATIVE_PROMPT =
            "high school uniform, school uniform, text on screen, subtitle, watermark, logo, distorted hands, extra fingers";

    private final AiPipelineProperties aiProperties;
    private final MediaStorageService storageService;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public LiveVideoGeneratorAdapter(
            AiPipelineProperties aiProperties,
            MediaStorageService storageService,
            ObjectMapper objectMapper
    ) {
        this.aiProperties = aiProperties;
        this.storageService = storageService;
        this.objectMapper = objectMapper;
        int timeoutSec = Math.max(10, aiProperties.getKling().getTimeoutSeconds());
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(Math.min(15, timeoutSec)))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    @Override
    public CutGenerationResult generateCut(CutGenerationCommand command) {
        String authHeader = resolveAuthHeader();
        String baseUrl = aiProperties.getKling().getBaseUrl().replaceAll("/+$", "");
        String model = aiProperties.getKling().getModel();
        if (model == null || model.isBlank()) {
            model = "kling-v2-master";
        }

        boolean useI2v = command.refPhotoStorageKey() != null
                && !command.refPhotoStorageKey().isBlank()
                && storageService.exists(command.refPhotoStorageKey());
        String endpointPath = useI2v ? "/v1/videos/image2video" : "/v1/videos/text2video";

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model_name", model.trim());
        payload.put("prompt", command.visualPromptEn());
        payload.put("negative_prompt", NEGATIVE_PROMPT);
        payload.put("duration", String.valueOf(Math.max(5, command.durationSec())));
        payload.put("aspect_ratio", command.aspectRatio() == null ? "16:9" : command.aspectRatio().getCode());
        payload.put("mode", command.resolution() == VideoResolution.P1080 ? "pro" : "std");
        if (command.talkingScene() && "kling-native".equalsIgnoreCase(command.lipsyncMode())) {
            payload.put("sound", "on");
        }
        if (useI2v) {
            try {
                Path photoPath = storageService.resolveManagedPath(command.refPhotoStorageKey());
                byte[] imgBytes = Files.readAllBytes(photoPath);
                payload.put("image", Base64.getEncoder().encodeToString(imgBytes));
            } catch (Exception e) {
                log.warn("Failed to read ref photo {} for I2V, falling back to T2V: {}",
                        command.refPhotoStorageKey(), e.getMessage());
                endpointPath = "/v1/videos/text2video";
            }
        }

        URI submitUri = URI.create(baseUrl + endpointPath);
        String taskId = submitTask(submitUri, authHeader, payload);
        String videoDownloadUrl = pollUntilDone(baseUrl + endpointPath + "/" + taskId, authHeader, taskId);
        byte[] mp4Bytes = downloadVideoBytes(videoDownloadUrl);

        String token = UUID.randomUUID().toString().replace("-", "");
        String clipKey = "videos/" + token + ".mp4";
        storageService.storeBytes(clipKey, mp4Bytes);

        BigDecimal ratePerSec = command.resolution() == VideoResolution.P1080
                ? new BigDecimal("0.118")
                : new BigDecimal("0.084");
        BigDecimal cost = ratePerSec.multiply(BigDecimal.valueOf(Math.max(5, command.durationSec())))
                .setScale(4, RoundingMode.HALF_UP);

        return new CutGenerationResult(
                taskId,
                clipKey,
                "/api/v1/files/" + clipKey,
                cost,
                "kling-live(" + model.trim() + ", " + (useI2v ? "i2v" : "t2v") + ", "
                        + command.resolution().getCode() + ", lipsync=" + command.lipsyncMode() + ")"
        );
    }

    private String submitTask(URI submitUri, String authHeader, Map<String, Object> payload) {
        try {
            String bodyJson = objectMapper.writeValueAsString(payload);
            HttpRequest req = HttpRequest.newBuilder(submitUri)
                    .timeout(Duration.ofSeconds(Math.max(10, aiProperties.getKling().getTimeoutSeconds())))
                    .header("Content-Type", "application/json")
                    .header("Authorization", authHeader)
                    .POST(HttpRequest.BodyPublishers.ofString(bodyJson, StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IllegalStateException("Kling 작업 제출 실패 (HTTP " + resp.statusCode() + ")");
            }
            JsonNode root = objectMapper.readTree(resp.body());
            String taskId = firstNonBlank(
                    root.path("data").path("task_id").asText(""),
                    root.path("task_id").asText(""),
                    root.path("request_id").asText("")
            );
            if (taskId == null) {
                throw new IllegalStateException("Kling 응답에 task_id가 없습니다.");
            }
            return taskId;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Kling 작업 제출이 중단되었습니다.", e);
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Kling API 호출 중 오류: " + e.getMessage(), e);
        }
    }

    private String pollUntilDone(String statusUrl, String authHeader, String taskId) {
        long intervalMs = Math.max(10L, aiProperties.getKling().getPollIntervalMs());
        int maxAttempts = Math.max(1, aiProperties.getKling().getMaxPollAttempts());
        URI statusUri = URI.create(statusUrl);

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            if (Thread.currentThread().isInterrupted()) {
                throw new IllegalStateException("Kling 폴링이 취소/중단되었습니다. (taskId=" + taskId + ")");
            }
            try {
                HttpRequest req = HttpRequest.newBuilder(statusUri)
                        .timeout(Duration.ofSeconds(Math.max(10, aiProperties.getKling().getTimeoutSeconds())))
                        .header("Authorization", authHeader)
                        .GET()
                        .build();
                HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                    throw new IllegalStateException("Kling 상태 조회 실패 (HTTP " + resp.statusCode() + ")");
                }
                JsonNode root = objectMapper.readTree(resp.body());
                String status = firstNonBlank(
                        root.path("data").path("task_status").asText(""),
                        root.path("status").asText("")
                );
                String normalized = status == null ? "" : status.trim().toLowerCase(Locale.ROOT);
                if ("succeed".equals(normalized) || "succeeded".equals(normalized) || "completed".equals(normalized)) {
                    String videoUrl = firstNonBlank(
                            root.path("data").path("task_result").path("videos").path(0).path("url").asText(""),
                            root.path("data").path("video_url").asText(""),
                            root.path("video").path("url").asText(""),
                            root.path("video_url").asText("")
                    );
                    if (videoUrl == null) {
                        throw new IllegalStateException("Kling 완료 응답에 영상 URL이 없습니다. (taskId=" + taskId + ")");
                    }
                    return videoUrl;
                }
                if ("failed".equals(normalized) || "error".equals(normalized) || "canceled".equals(normalized)) {
                    String msg = firstNonBlank(
                            root.path("data").path("task_status_msg").asText(""),
                            root.path("message").asText(""),
                            "원인 미상"
                    );
                    throw new IllegalStateException("Kling 영상 생성 실패 (" + msg + ", taskId=" + taskId + ")");
                }
                if (attempt < maxAttempts) {
                    Thread.sleep(intervalMs);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Kling 폴링 대기 중 중단되었습니다. (taskId=" + taskId + ")", e);
            } catch (IllegalStateException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException("Kling 상태 조회 중 오류: " + e.getMessage(), e);
            }
        }
        throw new IllegalStateException("Kling 영상 생성 대기 시간을 초과했습니다. (taskId=" + taskId + ")");
    }

    private byte[] downloadVideoBytes(String videoUrl) {
        URI uri = URI.create(videoUrl.trim());
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IllegalStateException("허용되지 않은 영상 다운로드 URL 스킴입니다.");
        }
        try {
            HttpRequest req = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(Math.max(15, aiProperties.getKling().getTimeoutSeconds())))
                    .GET()
                    .build();
            HttpResponse<byte[]> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IllegalStateException("생성 영상 다운로드 실패 (HTTP " + resp.statusCode() + ")");
            }
            byte[] bytes = resp.body();
            if (bytes == null || bytes.length == 0) {
                throw new IllegalStateException("다운로드된 생성 영상이 비어 있습니다.");
            }
            if (bytes.length > MAX_DOWNLOAD_BYTES) {
                throw new IllegalStateException("생성 영상 크기가 허용 한도(100MB)를 초과했습니다.");
            }
            return bytes;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("영상 다운로드가 중단되었습니다.", e);
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("영상 다운로드 중 오류: " + e.getMessage(), e);
        }
    }

    String resolveAuthHeader() {
        String accessKey = aiProperties.getKling().getAccessKey();
        String secretKey = aiProperties.getKling().getSecretKey();
        if (accessKey != null && !accessKey.isBlank() && secretKey != null && !secretKey.isBlank()) {
            return "Bearer " + signKlingJwt(accessKey.trim(), secretKey.trim());
        }
        String apiKey = aiProperties.getKling().getApiKey();
        if (apiKey != null && !apiKey.isBlank()) {
            return "Bearer " + apiKey.trim();
        }
        throw new IllegalStateException(
                "live 모드에서는 KLING_API_KEY 또는 KLING_ACCESS_KEY/KLING_SECRET_KEY 설정이 필요합니다.");
    }

    /** Kling 공식 API 표준 HS256 JWT 발급 (유효기간 30분) */
    static String signKlingJwt(String accessKey, String secretKey) {
        try {
            long now = Instant.now().getEpochSecond();
            String headerJson = "{\"alg\":\"HS256\",\"typ\":\"JWT\"}";
            String payloadJson = "{\"iss\":\"" + accessKey.replace("\"", "")
                    + "\",\"exp\":" + (now + 1800) + ",\"nbf\":" + (now - 5) + "}";
            Base64.Encoder urlEnc = Base64.getUrlEncoder().withoutPadding();
            String signingInput = urlEnc.encodeToString(headerJson.getBytes(StandardCharsets.UTF_8))
                    + "." + urlEnc.encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8));
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secretKey.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            String sig = urlEnc.encodeToString(mac.doFinal(signingInput.getBytes(StandardCharsets.UTF_8)));
            return signingInput + "." + sig;
        } catch (Exception e) {
            throw new IllegalStateException("Kling JWT 서명에 실패했습니다.", e);
        }
    }

    private static String firstNonBlank(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isBlank()) {
                return c.trim();
            }
        }
        return null;
    }
}
