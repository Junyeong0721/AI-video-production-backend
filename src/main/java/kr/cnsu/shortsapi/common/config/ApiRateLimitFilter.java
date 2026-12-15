package kr.cnsu.shortsapi.common.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import kr.cnsu.shortsapi.common.dto.ErrorResponseDto;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

/**
 * 경량 메모리 바운드 API 속도 제한(Rate Limiter) 필터 (v2.13).
 * - 로그인 무차별 대입, 비밀번호 초기화 남용, 로컬 GPU LLM(/clarify, /proposals) 과부하, 공개 뷰어 크롤링을 방어합니다.
 * - server.forward-headers-strategy=native(Tomcat RemoteIpValve)가 신뢰 프록시 기준으로 정제한 request.getRemoteAddr()만 사용합니다.
 *   (클라이언트가 직접 넣은 X-Forwarded-For 맨 왼쪽 값으로는 IP를 바꿀 수 없습니다.)
 */
public class ApiRateLimitFilter extends OncePerRequestFilter {

    private static final long WINDOW_MS = 60_000L;
    private static final int MAX_BUCKETS = 10_000;
    private static final int EVICT_BATCH = 500;
    /** 3안 생성은 로컬 GPU LLM을 한 번에 수십 초씩 점유하므로 코칭(분당 20회)보다 낮게 제한 */
    static final int DEFAULT_PROPOSALS_PER_MINUTE = 10;
    static final int DEFAULT_UPLOADS_PER_MINUTE = 20;

    private final boolean enabled;
    private final int loginPerMinute;
    private final int resetPerMinute;
    private final int clarifyPerMinute;
    private final int proposalsPerMinute;
    private final int uploadsPerMinute;
    private final int publicPerMinute;
    private final ObjectMapper objectMapper;
    private final ConcurrentHashMap<String, WindowCounter> buckets = new ConcurrentHashMap<>();

    public ApiRateLimitFilter(
            boolean enabled,
            int loginPerMinute,
            int resetPerMinute,
            int clarifyPerMinute,
            int publicPerMinute,
            ObjectMapper objectMapper
    ) {
        this(enabled, loginPerMinute, resetPerMinute, clarifyPerMinute, DEFAULT_PROPOSALS_PER_MINUTE,
                DEFAULT_UPLOADS_PER_MINUTE, publicPerMinute, objectMapper);
    }

    public ApiRateLimitFilter(
            boolean enabled,
            int loginPerMinute,
            int resetPerMinute,
            int clarifyPerMinute,
            int proposalsPerMinute,
            int publicPerMinute,
            ObjectMapper objectMapper
    ) {
        this(enabled, loginPerMinute, resetPerMinute, clarifyPerMinute, proposalsPerMinute,
                DEFAULT_UPLOADS_PER_MINUTE, publicPerMinute, objectMapper);
    }

    public ApiRateLimitFilter(
            boolean enabled,
            int loginPerMinute,
            int resetPerMinute,
            int clarifyPerMinute,
            int proposalsPerMinute,
            int uploadsPerMinute,
            int publicPerMinute,
            ObjectMapper objectMapper
    ) {
        this.enabled = enabled;
        this.loginPerMinute = Math.max(1, loginPerMinute);
        this.resetPerMinute = Math.max(1, resetPerMinute);
        this.clarifyPerMinute = Math.max(1, clarifyPerMinute);
        this.proposalsPerMinute = Math.max(1, proposalsPerMinute);
        this.uploadsPerMinute = Math.max(1, uploadsPerMinute);
        this.publicPerMinute = Math.max(1, publicPerMinute);
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        if (!enabled) {
            filterChain.doFilter(request, response);
            return;
        }

        String method = request.getMethod();
        String path = RequestPathNormalizer.resolveDecodedPath(request);
        LimitRule rule = matchRule(method, path);
        if (rule == null) {
            filterChain.doFilter(request, response);
            return;
        }

        String clientKey = resolveClientKey(request);
        String bucketKey = rule.scope() + ":" + clientKey;
        long now = System.currentTimeMillis();
        evictIfNeeded(now);

        WindowCounter counter = buckets.compute(bucketKey, (k, existing) -> {
            if (existing == null || now - existing.windowStartMs() >= WINDOW_MS) {
                return new WindowCounter(now, new AtomicInteger(1));
            }
            existing.count().incrementAndGet();
            return existing;
        });

        if (counter.count().get() > rule.limit()) {
            long retryAfterSec = Math.max(1L, (WINDOW_MS - (now - counter.windowStartMs()) + 999L) / 1000L);
            response.setStatus(429);
            response.setHeader("Retry-After", String.valueOf(retryAfterSec));
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.getWriter().write(objectMapper.writeValueAsString(ErrorResponseDto.of(
                    "TOO_MANY_REQUESTS",
                    "요청이 너무 많습니다. " + retryAfterSec + "초 후 다시 시도해 주세요."
            )));
            return;
        }

        filterChain.doFilter(request, response);
    }

    private LimitRule matchRule(String method, String path) {
        if ("POST".equalsIgnoreCase(method) && "/api/v1/auth/login".equals(path)) {
            return new LimitRule("login", loginPerMinute);
        }
        if ("POST".equalsIgnoreCase(method) && "/api/v1/auth/password-reset-request".equals(path)) {
            return new LimitRule("reset", resetPerMinute);
        }
        if ("POST".equalsIgnoreCase(method) && "/api/v1/auth/change-password".equals(path)) {
            return new LimitRule("change-password", Math.max(5, Math.min(10, loginPerMinute)));
        }
        if ("POST".equalsIgnoreCase(method)
                && path.startsWith("/api/v1/requests/") && path.endsWith("/clarify")) {
            return new LimitRule("clarify", clarifyPerMinute);
        }
        if ("POST".equalsIgnoreCase(method)
                && path.startsWith("/api/v1/requests/") && path.endsWith("/proposals")) {
            return new LimitRule("proposals", proposalsPerMinute);
        }
        if ("POST".equalsIgnoreCase(method)
                && path.startsWith("/api/v1/requests/") && path.endsWith("/regenerate")) {
            return new LimitRule("regenerate", proposalsPerMinute);
        }
        if ("POST".equalsIgnoreCase(method)
                && ("/api/v1/uploads/presign".equals(path)
                        || (path.startsWith("/api/v1/requests/") && path.endsWith("/documents")))) {
            return new LimitRule("uploads", uploadsPerMinute);
        }
        if (("GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method))
                && ("/api/v1/public/publications".equals(path) || path.startsWith("/api/v1/public/publications/"))) {
            return new LimitRule("public", publicPerMinute);
        }
        return null;
    }

    private static String resolveClientKey(HttpServletRequest request) {
        String addr = request.getRemoteAddr();
        return (addr == null || addr.isBlank()) ? "unknown" : addr;
    }

    private void evictIfNeeded(long now) {
        if (buckets.size() < MAX_BUCKETS) {
            return;
        }
        buckets.entrySet().removeIf(e -> now - e.getValue().windowStartMs() >= WINDOW_MS);
        if (buckets.size() >= MAX_BUCKETS) {
            // 전체 clear() 대신 가장 오래된 소수 버킷만 선별 축출해 fail-open 속도제한 리셋 차단 (QA13 P1-2)
            List<String> oldestKeys = buckets.entrySet().stream()
                    .sorted(Comparator.comparingLong(e -> e.getValue().windowStartMs()))
                    .limit(EVICT_BATCH)
                    .map(Map.Entry::getKey)
                    .toList();
            oldestKeys.forEach(buckets::remove);
        }
    }

    private record LimitRule(String scope, int limit) {}

    private record WindowCounter(long windowStartMs, AtomicInteger count) {}
}
