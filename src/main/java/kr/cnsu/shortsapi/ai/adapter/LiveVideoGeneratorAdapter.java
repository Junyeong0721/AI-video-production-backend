package kr.cnsu.shortsapi.ai.adapter;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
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
 * - KLING_ACCESS_KEY + KLING_SECRET_KEY 설정 시 공식 HS256 JWT(폴링마다 재서명), 미설정 시 Bearer 인증을 사용합니다.
 * - 외부 MP4 다운로드 시 Redirect.NEVER + 수동 홉(최대 3회) 사설 IP/루프백/메타데이터 SSRF 검증 + 100MB 스트리밍 상한을 강제합니다.
 */
@Component("liveVideoGeneratorAdapter")
@ConditionalOnProperty(prefix = "app.ai", name = "mode", havingValue = "live")
public class LiveVideoGeneratorAdapter implements VideoGeneratorAdapter {

    private static final Logger log = LoggerFactory.getLogger(LiveVideoGeneratorAdapter.class);
    private static final long MAX_DOWNLOAD_BYTES = 100L * 1024 * 1024;
    private static final long MAX_JSON_BYTES = 10L * 1024 * 1024;
    private static final int MAX_REDIRECTS = 3;
    private static final int MAX_CONSECUTIVE_POLL_ERRORS = 3;
    private static final DateTimeFormatter PHYSICAL_TS_FMT =
            DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(ZoneId.of("Asia/Seoul"));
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
        // SSRF 방어: 자동 리다이렉트 추적 금지(Redirect.NEVER), 매 홉 수동 호스트·IP 재검증 (QA10 P0-1)
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(Math.min(15, timeoutSec)))
                .followRedirects(HttpClient.Redirect.NEVER)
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

        boolean effectiveI2v = command.refPhotoStorageKey() != null
                && !command.refPhotoStorageKey().isBlank()
                && storageService.exists(command.refPhotoStorageKey());
        String endpointPath = effectiveI2v ? "/v1/videos/image2video" : "/v1/videos/text2video";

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
        if (effectiveI2v) {
            try {
                Path photoPath = storageService.resolveManagedPath(command.refPhotoStorageKey());
                byte[] imgBytes = Files.readAllBytes(photoPath);
                payload.put("image", Base64.getEncoder().encodeToString(imgBytes));
            } catch (Exception e) {
                log.warn("Failed to read ref photo {} for I2V, falling back to T2V: {}",
                        command.refPhotoStorageKey(), e.getMessage());
                effectiveI2v = false;
                endpointPath = "/v1/videos/text2video";
            }
        }

        URI submitUri = parseUriSafe(baseUrl + endpointPath, "Kling API 엔드포인트");
        String taskId = submitTask(submitUri, authHeader, payload);
        String encodedTaskId = URLEncoder.encode(taskId, StandardCharsets.UTF_8);
        String videoDownloadUrl = pollUntilDone(baseUrl + endpointPath + "/" + encodedTaskId, taskId);
        String originalApiFileName = extractOriginalFileName(videoDownloadUrl);
        byte[] mp4Bytes = downloadVideoBytes(videoDownloadUrl);

        String ts = PHYSICAL_TS_FMT.format(Instant.now());
        String token = ts + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String clipKey = "videos/" + token + ".mp4";
        storageService.storeBytes(clipKey, mp4Bytes);
        log.info("Stored Kling clip req={} v{} cut={} physical={} original={}",
                command.requestId(), command.version(), command.sceneNo(), clipKey, originalApiFileName);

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
                "kling-live(" + model.trim() + ", " + (effectiveI2v ? "i2v" : "t2v") + ", "
                        + command.resolution().getCode() + ", lipsync=" + command.lipsyncMode()
                        + (originalApiFileName != null ? ", orig=" + originalApiFileName : "") + ")"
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

            BoundedHttpReader.BoundedResponse resp = BoundedHttpReader.sendBytes(httpClient, req, MAX_JSON_BYTES);
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IllegalStateException("Kling 작업 제출 실패 (HTTP " + resp.statusCode() + ")");
            }
            JsonNode root = objectMapper.readTree(resp.bodyAsString());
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
            log.warn("Kling task submit exception: {}", e.getMessage());
            throw new IllegalStateException("Kling API 호출 중 오류가 발생했습니다.", e);
        }
    }

    private String pollUntilDone(String statusUrl, String taskId) {
        long intervalMs = Math.max(10L, aiProperties.getKling().getPollIntervalMs());
        int maxAttempts = Math.max(1, aiProperties.getKling().getMaxPollAttempts());
        URI statusUri = parseUriSafe(statusUrl, "Kling 상태 조회 URL");
        int consecutiveTransientErrors = 0;

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            if (Thread.currentThread().isInterrupted()) {
                throw new IllegalStateException("Kling 폴링이 취소/중단되었습니다. (taskId=" + taskId + ")");
            }
            try {
                // 30분 이상 장기 렌더링 시 만료를 방지하기 위해 폴링마다 최신 인증 헤더 발급 (QA10 P2-6)
                String freshAuth = resolveAuthHeader();
                HttpRequest req = HttpRequest.newBuilder(statusUri)
                        .timeout(Duration.ofSeconds(Math.max(10, aiProperties.getKling().getTimeoutSeconds())))
                        .header("Authorization", freshAuth)
                        .GET()
                        .build();
                BoundedHttpReader.BoundedResponse resp = BoundedHttpReader.sendBytes(httpClient, req, MAX_JSON_BYTES);
                if (resp.statusCode() == 429 || resp.statusCode() >= 500) {
                    consecutiveTransientErrors++;
                    if (consecutiveTransientErrors > MAX_CONSECUTIVE_POLL_ERRORS) {
                        throw new IllegalStateException("Kling 상태 조회 일시 오류 반복 (HTTP " + resp.statusCode() + ")");
                    }
                    if (attempt < maxAttempts) {
                        Thread.sleep(intervalMs);
                    }
                    continue;
                }
                if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                    throw new IllegalStateException("Kling 상태 조회 실패 (HTTP " + resp.statusCode() + ")");
                }
                consecutiveTransientErrors = 0;

                JsonNode root = objectMapper.readTree(resp.bodyAsString());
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
            } catch (IOException e) {
                consecutiveTransientErrors++;
                log.warn("Transient IO error polling Kling task {} (count={}): {}",
                        taskId, consecutiveTransientErrors, e.getMessage());
                if (consecutiveTransientErrors > MAX_CONSECUTIVE_POLL_ERRORS) {
                    throw new IllegalStateException("Kling 상태 조회 네트워크 오류가 반복되었습니다.", e);
                }
                try {
                    if (attempt < maxAttempts) {
                        Thread.sleep(intervalMs);
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Kling 폴링 대기 중 중단되었습니다. (taskId=" + taskId + ")", ie);
                }
            } catch (IllegalStateException e) {
                throw e;
            } catch (Exception e) {
                log.warn("Unexpected error polling Kling task {}: {}", taskId, e.getMessage());
                throw new IllegalStateException("Kling 상태 조회 중 오류가 발생했습니다.", e);
            }
        }
        throw new IllegalStateException("Kling 영상 생성 대기 시간을 초과했습니다. (taskId=" + taskId + ")");
    }

    /**
     * 외부 MP4 다운로드 (QA10 P0-1 SSRF 방어 + P1-1 스트리밍 100MB 상한).
     * - Redirect.NEVER 상태에서 최대 3홉까지 수동 리다이렉트하며 매 홉 호스트/DNS IP를 재검증합니다.
     */
    byte[] downloadVideoBytes(String videoUrl) {
        URI currentUri = parseUriSafe(videoUrl, "영상 다운로드 URL");
        try {
            for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
                validateDownloadUri(currentUri);
                HttpRequest req = HttpRequest.newBuilder(currentUri)
                        .timeout(Duration.ofSeconds(Math.max(15, aiProperties.getKling().getTimeoutSeconds())))
                        .GET()
                        .build();
                BoundedHttpReader.BoundedResponse resp = BoundedHttpReader.sendBytes(httpClient, req, MAX_DOWNLOAD_BYTES);
                int status = resp.statusCode();
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    if (hop >= MAX_REDIRECTS) {
                        throw new IllegalStateException("영상 다운로드 리다이렉트 횟수 상한(3회)을 초과했습니다.");
                    }
                    String location = resp.headers().firstValue("Location").orElse("");
                    if (location.isBlank()) {
                        throw new IllegalStateException("영상 다운로드 리다이렉트 대상이 비어 있습니다.");
                    }
                    currentUri = currentUri.resolve(location.trim());
                    continue;
                }
                if (status < 200 || status >= 300) {
                    throw new IllegalStateException("생성 영상 다운로드 실패 (HTTP " + status + ")");
                }
                byte[] bytes = resp.body();
                if (bytes == null || bytes.length == 0) {
                    throw new IllegalStateException("다운로드된 생성 영상이 비어 있습니다.");
                }
                return bytes;
            }
            throw new IllegalStateException("영상 다운로드 리다이렉트 처리에 실패했습니다.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("영상 다운로드가 중단되었습니다.", e);
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Video download error: {}", e.getMessage());
            throw new IllegalStateException("영상 다운로드 중 오류가 발생했습니다.", e);
        }
    }

    void validateDownloadUri(URI uri) {
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IllegalStateException("허용되지 않은 영상 다운로드 URL 스킴입니다.");
        }
        if (uri.getUserInfo() != null && !uri.getUserInfo().isBlank()) {
            throw new IllegalStateException("자격 증명이 포함된 다운로드 URL은 허용되지 않습니다.");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalStateException("유효하지 않은 영상 다운로드 호스트입니다.");
        }
        if (aiProperties.getKling().isAllowPrivateDownloadUrls()) {
            return;
        }
        try {
            InetAddress[] resolved = InetAddress.getAllByName(host);
            if (resolved.length == 0) {
                throw new IllegalStateException("다운로드 호스트의 DNS 해석 결과가 비어 있습니다.");
            }
            for (InetAddress addr : resolved) {
                if (isBlockedPrivateAddress(addr)) {
                    throw new IllegalStateException("보안 정책상 내부망/사설 IP 주소에서는 영상을 다운로드할 수 없습니다.");
                }
            }
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("다운로드 호스트 DNS 확인에 실패했습니다.", e);
        }
    }

    static boolean isBlockedPrivateAddress(InetAddress addr) {
        if (addr == null
                || addr.isAnyLocalAddress()
                || addr.isLoopbackAddress()
                || addr.isLinkLocalAddress()
                || addr.isSiteLocalAddress()
                || addr.isMulticastAddress()) {
            return true;
        }
        byte[] raw = addr.getAddress();
        if (addr instanceof Inet4Address && raw.length == 4) {
            return isBlockedIpv4Bytes(raw);
        }
        if (addr instanceof Inet6Address && raw.length == 16) {
            int firstByte = raw[0] & 0xFF;
            // IPv6 Unique Local Address (fc00::/7)
            if ((firstByte & 0xFE) == 0xFC) {
                return true;
            }
            // IPv4-mapped IPv6 (::ffff:0:0/96)
            boolean ipv4Mapped = true;
            for (int i = 0; i < 10; i++) {
                if (raw[i] != 0) {
                    ipv4Mapped = false;
                    break;
                }
            }
            if (ipv4Mapped && (raw[10] & 0xFF) == 0xFF && (raw[11] & 0xFF) == 0xFF) {
                return isBlockedIpv4Bytes(new byte[] { raw[12], raw[13], raw[14], raw[15] });
            }
        }
        return false;
    }

    private static boolean isBlockedIpv4Bytes(byte[] b) {
        int b0 = b[0] & 0xFF;
        int b1 = b[1] & 0xFF;
        // 0.0.0.0/8, 10.0.0.0/8, 127.0.0.0/8
        if (b0 == 0 || b0 == 10 || b0 == 127) {
            return true;
        }
        // 100.64.0.0/10 (CGNAT)
        if (b0 == 100 && (b1 & 0xC0) == 64) {
            return true;
        }
        // 169.254.0.0/16 (Link-local / Cloud Metadata)
        if (b0 == 169 && b1 == 254) {
            return true;
        }
        // 172.16.0.0/12
        if (b0 == 172 && b1 >= 16 && b1 <= 31) {
            return true;
        }
        // 192.168.0.0/16
        if (b0 == 192 && b1 == 168) {
            return true;
        }
        // 198.18.0.0/15 (Benchmark) & 240.0.0.0/4 (Reserved)
        if ((b0 == 198 && (b1 == 18 || b1 == 19)) || b0 >= 240) {
            return true;
        }
        return false;
    }

    private static URI parseUriSafe(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalStateException(label + "이(가) 비어 있습니다.");
        }
        try {
            return URI.create(raw.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(label + " 형식이 올바르지 않습니다.");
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

    /** Kling 공식 API 표준 HS256 JWT 발급 (30분 유효, 30초 클럭 스큐 허용, ObjectMapper JSON 직렬화 — QA10 P3-1) */
    String signKlingJwt(String accessKey, String secretKey) {
        try {
            long now = Instant.now().getEpochSecond();
            Map<String, Object> header = Map.of("alg", "HS256", "typ", "JWT");
            Map<String, Object> claims = new LinkedHashMap<>();
            claims.put("iss", accessKey);
            claims.put("exp", now + 1800);
            claims.put("nbf", now - 30);

            String headerJson = objectMapper.writeValueAsString(header);
            String payloadJson = objectMapper.writeValueAsString(claims);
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

    private static String extractOriginalFileName(String videoDownloadUrl) {
        if (videoDownloadUrl == null || videoDownloadUrl.isBlank()) {
            return null;
        }
        try {
            String path = URI.create(videoDownloadUrl.trim()).getPath();
            if (path == null || path.isBlank()) {
                return null;
            }
            int slash = path.lastIndexOf('/');
            String base = slash >= 0 ? path.substring(slash + 1) : path;
            String cleaned = base.replaceAll("[^A-Za-z0-9._-]", "");
            return cleaned.isBlank() ? null : (cleaned.length() > 80 ? cleaned.substring(0, 80) : cleaned);
        } catch (Exception ignored) {
            return null;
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
