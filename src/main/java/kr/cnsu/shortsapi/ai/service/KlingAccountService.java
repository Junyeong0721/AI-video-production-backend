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
 * Kling AI 계정의 리소스 패키지(유닛) 잔여량을 조회·캐시하는 쿼터 모니터링 서비스.
 *
 * <p><b>전체 시스템 내 역할 및 연결:</b></p>
 * <ul>
 *   <li>앞단: 관리자 대시보드 및 시스템 진단(S08) API 컨트롤러가 잔여 크레딧 카드 렌더링을 위해 호출합니다.</li>
 *   <li>외부 연동: Kling 무료 계정 조회 엔드포인트({@code GET /account/costs})를 호출하여 구독 중인 리소스 패키지 목록과 잔여 유닛을 집계합니다.</li>
 * </ul>
 *
 * <p><b>캐싱·동시성·보안 정책:</b></p>
 * <ul>
 *   <li>Kling 공식 가이드상 초당 1회 이하 호출 제한이 있고 {@code remaining_quantity}는 최대 12시간 지연 반영되므로,
 *       정상 응답은 5분({@link #CACHE_TTL}), 오류 응답은 15초({@link #ERROR_CACHE_TTL}) 인메모리 캐시합니다.</li>
 *   <li>강제 새로고침({@code forceRefresh=true})에도 5초 쿨다운을 적용하고, 동시 요청은 Single-flight 패턴으로 합쳐 외부 API 스탬피드를 차단합니다.</li>
 *   <li>보안: API 키({@code KLING_API_KEY}) 원문은 요청 헤더에만 사용하고 응답 DTO·로그 어디에도 절대 노출하지 않습니다.
 *       또한 HTTP 리다이렉트를 비활성화하고 응답 본문을 1MB로 제한해 리다이렉트 기반 키 유출과 OOM을 방지합니다.</li>
 * </ul>
 */
@Service
public class KlingAccountService {

    // ==========================================================================
    // 1. 캐시 정책·HTTP 클라이언트 및 Single-flight 상태 필드
    // ==========================================================================

    private static final Logger log = LoggerFactory.getLogger(KlingAccountService.class);
    /** 정상 응답 인메모리 캐시 유지 시간 (5분) */
    static final Duration CACHE_TTL = Duration.ofMinutes(5);
    /** 외부 API 장애 시 재시도 폭주를 막기 위한 짧은 오류 캐시 유지 시간 (15초) */
    static final Duration ERROR_CACHE_TTL = Duration.ofSeconds(15);
    /** Kling 응답 JSON 최대 허용 크기 (1MB) — 비정상 대형 응답으로 인한 메모리 고갈 방어 */
    private static final long MAX_JSON_BYTES = 1024L * 1024L;
    private static final DateTimeFormatter KST = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.of("Asia/Seoul"));

    private final AiPipelineProperties aiProperties;
    private final ObjectMapper objectMapper;
    /** Bearer API 키가 타 도메인으로 리다이렉트되며 유출되는 것을 막기 위해 Redirect.NEVER 고정 */
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    /** 관리자 화면에서 새로고침 버튼을 연타할 때 초당 1회 제한 위반을 막는 강제 갱신 쿨다운 (5초) */
    private static final Duration FORCE_REFRESH_COOLDOWN = Duration.ofSeconds(5);

    private volatile KlingQuotaResponseDto cached;
    private volatile Instant cachedAt;
    private volatile Instant lastForceRefreshAt;
    /** 동시 진입 스레드들이 단일 원격 호출 결과를 공유하도록 조율하는 Single-flight 핸들 */
    private final java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CompletableFuture<KlingQuotaResponseDto>> inFlight =
            new java.util.concurrent.atomic.AtomicReference<>();

    public KlingAccountService(AiPipelineProperties aiProperties, ObjectMapper objectMapper) {
        this.aiProperties = aiProperties;
        this.objectMapper = objectMapper;
    }

    // ==========================================================================
    // 2. 잔여 유닛 조회 및 Single-flight 캐시 계층
    // ==========================================================================

    /**
     * Kling 계정 잔여 유닛 현황을 반환합니다.
     *
     * <p>캐시 유효 기간 내에는 외부 호출 없이 스냅샷을 반환하며, 캐시 만료 또는 강제 갱신 시에도
     * {@link #inFlight} CAS(Compare-And-Set)로 단 하나의 스레드만 원격 조회를 수행합니다.</p>
     *
     * @param forceRefresh {@code true}이면 캐시 TTL을 무시하고 갱신을 시도하되, 5초 쿨다운 내에는 직전 캐시를 반환
     */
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
            // 이미 갱신이 진행 중이면 기존 스냅샷(stale)이 있을 때 블로킹 없이 즉시 반환
            if (snap != null) {
                return snap;
            }
            // 콜드 스타트(캐시 비어 있음) 상태라면 선행 스레드의 조회 결과를 최대 15초 대기해 공유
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
            // 선행 요청이 직전에 완료·해제되었으나 캐시가 비어 있는 희귀 경쟁 구간에서 단 한 번 슬롯 재선점 시도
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
            // 대기 중인 후속 스레드가 무한 블로킹되지 않도록 예외 전파 전 Future를 안전 완료 처리
            KlingQuotaResponseDto fallback = error(now, "Kling 잔여 유닛 조회 중 오류가 발생했습니다.");
            created.complete(fallback);
            throw t;
        } finally {
            inFlight.compareAndSet(created, null);
        }
    }

    // ==========================================================================
    // 3. Kling 원격 API 호출 및 리소스 패키지 응답 파싱
    // ==========================================================================

    /**
     * Kling {@code GET /account/costs} 엔드포인트를 호출해 최근 365일 기준 구독 패키지 잔여량을 파싱합니다.
     *
     * <p>네트워크 오류나 비정상 HTTP/비즈니스 코드가 발생해도 대시보드 전체가 깨지지 않도록
     * 예외를 던지지 않고 {@code state="ERROR"} DTO로 감싸 반환하며, 로그에는 API 키 원문을 일절 남기지 않습니다.</p>
     */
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
        // Kling /account/costs는 조회 기간 파라미터가 필수이므로 최근 1년(365일) 구간을 지정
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
                // 만료/소진된 패키지는 상세 이력 목록에만 포함하고, 활성("online") 패키지만 총 가용 잔여 유닛으로 합산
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
            // 예외 메시지만 경고 기록하여 Authorization 헤더나 API 키가 로그에 남지 않도록 보장
            log.warn("Kling account costs lookup failed: {}", e.getMessage());
            return error(now, "Kling 잔여 유닛 조회 중 오류가 발생했습니다.");
        }
    }

    /** 대시보드 UI가 일관된 오류 카드로 표시할 수 있도록 표준 {@code ERROR} 응답 DTO를 생성합니다. */
    private static KlingQuotaResponseDto error(Instant now, String message) {
        return new KlingQuotaResponseDto("ERROR", 0, 0, List.of(), KST.format(now), message);
    }
}
