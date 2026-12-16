package kr.cnsu.shortsapi.common.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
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
    private static final int MAX_BUCKETS_PER_SCOPE = 4_000;
    private static final int EVICT_BATCH = 400;
    /** 3안 생성은 로컬 GPU LLM을 한 번에 수십 초씩 점유하므로 코칭(분당 20회)보다 낮게 제한 */
    static final int DEFAULT_PROPOSALS_PER_MINUTE = 10;
    static final int DEFAULT_UPLOADS_PER_MINUTE = 20;
    static final int DEFAULT_FILES_PER_MINUTE = 300;

    private final boolean enabled;
    private final int loginPerMinute;
    private final int resetPerMinute;
    private final int clarifyPerMinute;
    private final int proposalsPerMinute;
    private final int uploadsPerMinute;
    private final int publicPerMinute;
    private final ObjectMapper objectMapper;
    /** 스코프별 독립 버킷 맵: 공개·파일 엔드포인트 폭주가 로그인/LLM 제한 버킷을 축출하지 못하도록 격리 (v2.24) */
    private final ConcurrentHashMap<String, ScopeBuckets> scopedBuckets = new ConcurrentHashMap<>();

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
        ScopeBuckets scopeStore = scopedBuckets.computeIfAbsent(rule.scope(), k -> new ScopeBuckets());
        long now = System.currentTimeMillis();
        evictIfNeeded(scopeStore, now);

        int[] observedCount = new int[1];
        long[] observedWindowStart = new long[1];
        scopeStore.entries().compute(clientKey, (k, existing) -> {
            if (existing == null || now - existing.windowStartMs() >= WINDOW_MS) {
                observedCount[0] = 1;
                observedWindowStart[0] = now;
                return new WindowCounter(now, new AtomicInteger(1));
            }
            observedCount[0] = existing.count().incrementAndGet();
            observedWindowStart[0] = existing.windowStartMs();
            return existing;
        });

        if (observedCount[0] > rule.limit()) {
            long retryAfterSec = Math.max(1L, (WINDOW_MS - (now - observedWindowStart[0]) + 999L) / 1000L);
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
        if ("POST".equalsIgnoreCase(method) && "/api/v1/auth/logout".equals(path)) {
            return new LimitRule("logout", loginPerMinute);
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
        if ("PATCH".equalsIgnoreCase(method)
                && path.startsWith("/api/v1/requests/") && path.endsWith("/subtitles")) {
            return new LimitRule("subtitles", proposalsPerMinute);
        }
        if ("POST".equalsIgnoreCase(method)
                && path.startsWith("/api/v1/requests/") && path.endsWith("/duplicate")) {
            return new LimitRule("duplicate", uploadsPerMinute);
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
        if (("GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method))
                && path.startsWith("/api/v1/files/")) {
            return new LimitRule("files", Math.max(DEFAULT_FILES_PER_MINUTE, publicPerMinute * 3));
        }
        return null;
    }

    /**
     * IPv6 /128 주소 로테이션 우회 및 IPv4-mapped IPv6(::ffff:x.x.x.x) 이중 버킷을 차단하기 위해
     * 비-루프백 IPv6는 /64 프리픽스로 정규화합니다 (v2.24).
     */
    public static String normalizeClientIp(String rawAddr) {
        if (rawAddr == null || rawAddr.isBlank()) {
            return "unknown";
        }
        String trimmed = rawAddr.trim();
        if (trimmed.startsWith("[") && trimmed.endsWith("]") && trimmed.length() > 2) {
            trimmed = trimmed.substring(1, trimmed.length() - 1);
        }
        int zoneIdx = trimmed.indexOf('%');
        if (zoneIdx > 0) {
            trimmed = trimmed.substring(0, zoneIdx);
        }
        // OS DNS 조회를 원천 차단하기 위해 순수 숫자 IPv4/IPv6 바이트 파서만 사용 (v2.24)
        byte[] rawBytes = parseIpLiteralBytes(trimmed);
        if (rawBytes == null) {
            return trimmed;
        }
        try {
            InetAddress addr = InetAddress.getByAddress(rawBytes);
            if (addr instanceof Inet4Address) {
                return addr.getHostAddress();
            }
            if (addr instanceof Inet6Address) {
                if (addr.isLoopbackAddress()) {
                    return "::1";
                }
                byte[] b = addr.getAddress();
                // /64 프리픽스 (상위 8바이트)로 그룹화
                return String.format("%02x%02x:%02x%02x:%02x%02x:%02x%02x::/64",
                        b[0] & 0xFF, b[1] & 0xFF, b[2] & 0xFF, b[3] & 0xFF,
                        b[4] & 0xFF, b[5] & 0xFF, b[6] & 0xFF, b[7] & 0xFF);
            }
            return trimmed;
        } catch (Exception ignored) {
            return trimmed;
        }
    }

    /** OS DNS 조회 없이 순수 숫자 IPv4(4바이트) 또는 RFC 4291 IPv6(16바이트, :: 및 IPv4-mapped 포함)만 파싱합니다. */
    private static byte[] parseIpLiteralBytes(String s) {
        if (s == null || s.isEmpty() || s.length() > 45) {
            return null;
        }
        if (s.indexOf(':') < 0) {
            return parseIpv4Bytes(s);
        }
        return parseIpv6Bytes(s);
    }

    private static byte[] parseIpv4Bytes(String s) {
        String[] parts = s.split("\\.", -1);
        if (parts.length != 4) {
            return null;
        }
        byte[] out = new byte[4];
        for (int i = 0; i < 4; i++) {
            String p = parts[i];
            if (p.isEmpty() || p.length() > 3) {
                return null;
            }
            int val = 0;
            for (int j = 0; j < p.length(); j++) {
                char c = p.charAt(j);
                if (c < '0' || c > '9') {
                    return null;
                }
                val = val * 10 + (c - '0');
            }
            if (val > 255) {
                return null;
            }
            out[i] = (byte) val;
        }
        return out;
    }

    private static byte[] parseIpv6Bytes(String s) {
        int doubleColon = s.indexOf("::");
        if (doubleColon >= 0 && s.indexOf("::", doubleColon + 2) >= 0) {
            return null; // :: 는 최대 1회만 허용
        }
        String leftPart = doubleColon >= 0 ? s.substring(0, doubleColon) : s;
        String rightPart = doubleColon >= 0 ? s.substring(doubleColon + 2) : "";

        int[] leftWords = parseIpv6SegmentList(leftPart, doubleColon < 0);
        if (leftWords == null) {
            return null;
        }
        int[] rightWords = parseIpv6SegmentList(rightPart, true);
        if (rightWords == null) {
            return null;
        }
        int totalWords = leftWords.length + rightWords.length;
        if (doubleColon >= 0 ? totalWords > 7 : totalWords != 8) {
            return null;
        }
        byte[] out = new byte[16];
        int wordIdx = 0;
        for (int w : leftWords) {
            out[wordIdx * 2] = (byte) ((w >> 8) & 0xFF);
            out[wordIdx * 2 + 1] = (byte) (w & 0xFF);
            wordIdx++;
        }
        int zeroWords = 8 - totalWords;
        wordIdx += zeroWords;
        for (int w : rightWords) {
            out[wordIdx * 2] = (byte) ((w >> 8) & 0xFF);
            out[wordIdx * 2 + 1] = (byte) (w & 0xFF);
            wordIdx++;
        }
        return out;
    }

    private static int[] parseIpv6SegmentList(String part, boolean allowIpv4Tail) {
        if (part.isEmpty()) {
            return new int[0];
        }
        String[] tokens = part.split(":", -1);
        int maxWords = tokens.length + 1;
        int[] buf = new int[maxWords];
        int count = 0;
        for (int i = 0; i < tokens.length; i++) {
            String tok = tokens[i];
            if (tok.isEmpty()) {
                return null;
            }
            if (tok.indexOf('.') >= 0) {
                if (!allowIpv4Tail || i != tokens.length - 1) {
                    return null;
                }
                byte[] v4 = parseIpv4Bytes(tok);
                if (v4 == null) {
                    return null;
                }
                buf[count++] = ((v4[0] & 0xFF) << 8) | (v4[1] & 0xFF);
                buf[count++] = ((v4[2] & 0xFF) << 8) | (v4[3] & 0xFF);
            } else {
                if (tok.length() > 4) {
                    return null;
                }
                int val = 0;
                for (int j = 0; j < tok.length(); j++) {
                    int digit = Character.digit(tok.charAt(j), 16);
                    if (digit < 0) {
                        return null;
                    }
                    val = (val << 4) | digit;
                }
                buf[count++] = val;
            }
        }
        int[] trimmed = new int[count];
        System.arraycopy(buf, 0, trimmed, 0, count);
        return trimmed;
    }

    private static String resolveClientKey(HttpServletRequest request) {
        return normalizeClientIp(request.getRemoteAddr());
    }

    private static void evictIfNeeded(ScopeBuckets scopeStore, long now) {
        ConcurrentHashMap<String, WindowCounter> entries = scopeStore.entries();
        if (entries.size() < MAX_BUCKETS_PER_SCOPE) {
            return;
        }
        if (!scopeStore.evicting().compareAndSet(false, true)) {
            return;
        }
        try {
            entries.entrySet().removeIf(e -> now - e.getValue().windowStartMs() >= WINDOW_MS);
            if (entries.size() >= MAX_BUCKETS_PER_SCOPE) {
                // 전체 clear() 대신 가장 오래된 소수 버킷만 선별 축출해 fail-open 속도제한 리셋 차단 (QA13 P1-2)
                List<String> oldestKeys = entries.entrySet().stream()
                        .sorted(Comparator.comparingLong(e -> e.getValue().windowStartMs()))
                        .limit(EVICT_BATCH)
                        .map(Map.Entry::getKey)
                        .toList();
                oldestKeys.forEach(entries::remove);
            }
        } finally {
            scopeStore.evicting().set(false);
        }
    }

    private record LimitRule(String scope, int limit) {}

    private record WindowCounter(long windowStartMs, AtomicInteger count) {}

    private static final class ScopeBuckets {
        private final ConcurrentHashMap<String, WindowCounter> entries = new ConcurrentHashMap<>();
        private final AtomicBoolean evicting = new AtomicBoolean(false);

        ConcurrentHashMap<String, WindowCounter> entries() {
            return entries;
        }

        AtomicBoolean evicting() {
            return evicting;
        }
    }
}
