package kr.cnsu.shortsapi.ai.service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import kr.cnsu.shortsapi.admin.dto.KlingQuotaResponseDto;
import kr.cnsu.shortsapi.ai.adapter.BoundedHttpReader;
import kr.cnsu.shortsapi.ai.config.AiPipelineProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Kling 계정의 리소스 패키지(유닛) 잔량 조회 (GET /account/costs, 무료 호출).
 * - Kling 안내: 요청은 초당 1회 이하, remaining_quantity는 최대 12시간 늦게 반영
 * - 그래서 결과를 5분간 캐시하고, 실패해도 예외 대신 ERROR 상태로 돌려줍니다.
 * - API 키 원문은 응답·로그에 남기지 않습니다.
 */
@Service
public class KlingAccountService {

    private static final Logger log = LoggerFactory.getLogger(KlingAccountService.class);
    static final Duration CACHE_TTL = Duration.ofMinutes(5);
    static final Duration ERROR_CACHE_TTL = Duration.ofSeconds(15);
    private static final long MAX_JSON_BYTES = 1024L * 1024L;
    private static final DateTimeFormatter KST = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.of("Asia/Seoul"));

    private final AiPipelineProperties aiProperties;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private static final Duration FORCE_REFRESH_COOLDOWN = Duration.ofSeconds(5);

    private volatile KlingQuotaResponseDto cached;
    private volatile Instant cachedAt;
    private volatile Instant lastForceRefreshAt;
    private final java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CompletableFuture<KlingQuotaResponseDto>> inFlight =
            new java.util.concurrent.atomic.AtomicReference<>();

    public KlingAccountService(AiPipelineProperties aiProperties, ObjectMapper objectMapper) {
        this.aiProperties = aiProperties;
        this.objectMapper = objectMapper;
    }

    public KlingQuotaResponseDto getQuota(boolean forceRefresh) {
        Instant now = Instant.now();
        KlingQuotaResponseDto snap = cached;
        Instant snapAt = cachedAt;
        if (snap != null && snapAt != null) {
            if (!forceRefresh) {
                Duration ttl = "ERROR".equals(snap.state()) ? ERROR_CACHE_TTL : CACHE_TTL;
                if (now.isBefore(snapAt.plus(ttl))) {
                    return snap;
                }
            } else if (lastForceRefreshAt != null && now.isBefore(lastForceRefreshAt.plus(FORCE_REFRESH_COOLDOWN))) {
                return snap;
            }
        }
        // 단일 실행(single-flight) 가드: 콜드 캐시 동시 진입까지 CompletableFuture로 합쳐 외부 호출 스탬피드 차단 (v2.25)
        java.util.concurrent.CompletableFuture<KlingQuotaResponseDto> created = new java.util.concurrent.CompletableFuture<>();
        if (!inFlight.compareAndSet(null, created)) {
            if (snap != null) {
                return snap;
            }
            java.util.concurrent.CompletableFuture<KlingQuotaResponseDto> existing = inFlight.get();
            if (existing != null) {
                try {
                    return existing.get(15, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return error(now, "Kling 잔여 유닛 조회가 중단되었습니다.");
                } catch (Exception e) {
                    KlingQuotaResponseDto after = cached;
                    return after != null ? after : error(now, "Kling 잔여 유닛 조회 중 오류가 발생했습니다.");
                }
            }
            KlingQuotaResponseDto after = cached;
            if (after != null) {
                return after;
            }
            // 경쟁 직후 완료되었으나 캐시가 비어 있으면 단 한 번 재시도
            if (!inFlight.compareAndSet(null, created)) {
                return cached != null ? cached : error(now, "Kling 잔여 유닛 조회가 진행 중입니다.");
            }
        }
        try {
            KlingQuotaResponseDto fresh = fetch(now);
            Instant completedAt = Instant.now();
            cached = fresh;
            cachedAt = completedAt;
            if (forceRefresh) {
                lastForceRefreshAt = completedAt;
            }
            created.complete(fresh);
            return fresh;
        } catch (Throwable t) {
            KlingQuotaResponseDto fallback = error(now, "Kling 잔여 유닛 조회 중 오류가 발생했습니다.");
            created.complete(fallback);
            throw t;
        } finally {
            inFlight.compareAndSet(created, null);
        }
    }

    private KlingQuotaResponseDto fetch(Instant now) {
        String apiKey = aiProperties.getKling().getApiKey();
        if (apiKey == null || apiKey.isBlank()) {
            return new KlingQuotaResponseDto("NOT_CONFIGURED", 0, 0, List.of(), KST.format(now),
                    "KLING_API_KEY가 설정되지 않아 남은 유닛을 조회할 수 없습니다.");
        }
        String baseUrl = aiProperties.getKling().getBaseUrl();
        if (baseUrl == null || baseUrl.isBlank()) {
            baseUrl = "https://api-singapore.klingai.com";
        }
        baseUrl = baseUrl.trim().replaceAll("/+$", "");
        long end = now.toEpochMilli();
        long start = now.minus(Duration.ofDays(365)).toEpochMilli();
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/account/costs?start_time=" + start + "&end_time=" + end))
                    .timeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer " + apiKey.trim())
                    .header("Content-Type", "application/json")
                    .GET()
                    .build();
            BoundedHttpReader.BoundedResponse resp = BoundedHttpReader.sendBytes(httpClient, req, MAX_JSON_BYTES);
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                return error(now, "Kling 잔여 유닛 조회 실패 (HTTP " + resp.statusCode() + ")");
            }
            JsonNode root = objectMapper.readTree(new String(resp.body(), java.nio.charset.StandardCharsets.UTF_8));
            int code = root.path("code").asInt(0);
            if (code != 0) {
                return error(now, "Kling 잔여 유닛 조회 실패 (code " + code + ")");
            }
            List<KlingQuotaResponseDto.Pack> packs = new ArrayList<>();
            double remaining = 0;
            double total = 0;
            for (JsonNode p : root.path("data").path("resource_pack_subscribe_infos")) {
                String status = p.path("status").asText("");
                double totalQty = p.path("total_quantity").asDouble(0);
                double remainingQty = p.path("remaining_quantity").asDouble(0);
                long invalid = p.path("invalid_time").asLong(0);
                packs.add(new KlingQuotaResponseDto.Pack(
                        p.path("resource_pack_name").asText(""),
                        p.path("resource_pack_tier").asText(""),
                        p.path("resource_pack_applicable_models").asText(""),
                        totalQty,
                        remainingQty,
                        status,
                        invalid > 0 ? KST.format(Instant.ofEpochMilli(invalid)) : ""));
                if ("online".equalsIgnoreCase(status)) {
                    remaining += remainingQty;
                    total += totalQty;
                }
            }
            return new KlingQuotaResponseDto("OK", remaining, total, packs, KST.format(now),
                    "Kling 안내상 남은 유닛은 최대 12시간 늦게 반영될 수 있습니다.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return error(now, "Kling 잔여 유닛 조회가 중단되었습니다.");
        } catch (Exception e) {
            log.warn("Kling account costs lookup failed: {}", e.getMessage());
            return error(now, "Kling 잔여 유닛 조회 중 오류가 발생했습니다.");
        }
    }

    private static KlingQuotaResponseDto error(Instant now, String message) {
        return new KlingQuotaResponseDto("ERROR", 0, 0, List.of(), KST.format(now), message);
    }
}
