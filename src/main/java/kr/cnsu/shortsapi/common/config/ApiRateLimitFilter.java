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
 *
 * <p>시스템 내 역할 및 연결 구조:
 * <ul>
 *   <li>{@link SecurityConfig}에서 {@code BearerTokenAuthenticationFilter} 앞에 등록되어 JWT 파싱·DB 조회 이전에 과도한 요청을 차단합니다.</li>
 *   <li>외부 Redis 없이 단일 JVM 메모리 내 1분 고정 윈도우(Fixed Window)로 동작하며, 스코프별 상한(4,000 버킷)으로 메모리 누수를 방지합니다.</li>
 *   <li>한도 초과 시 HTTP {@code 429 TOO_MANY_REQUESTS}와 {@code Retry-After} 헤더, {@link ErrorResponseDto} JSON을 반환합니다.</li>
 * </ul>
 *
 * <p>핵심 보안 설계:
 * <ul>
 *   <li>로그인 무차별 대입, 비밀번호 초기화 남용, 로컬 GPU LLM(/clarify, /proposals, /regenerate) 과부하, 공개 뷰어 크롤링을 방어합니다.</li>
 *   <li>{@code server.forward-headers-strategy=native}(Tomcat {@code RemoteIpValve})가 신뢰 프록시 기준으로 정제한
 *       {@code request.getRemoteAddr()}만 사용합니다. (클라이언트가 임의로 넣은 {@code X-Forwarded-For} 스푸핑 차단)</li>
 *   <li>IPv6 주소 로테이션 공격을 막기 위해 비-루프백 IPv6는 {@code /64} 프리픽스 단위로 묶어 카운트합니다.</li>
 *   <li>경로 매칭 전 {@link RequestPathNormalizer}로 퍼센트 인코딩·세미콜론 파라미터를 정규화해 필터 우회를 차단합니다.</li>
 * </ul>
 */
public class ApiRateLimitFilter extends OncePerRequestFilter {

    // ==========================================================================
    // 1. 상수 및 설정 필드
    // ==========================================================================

    /** 속도 제한 집계 윈도우 길이 (1분 = 60,000ms) */
    private static final long WINDOW_MS = 60_000L;
    /** 스코프당 메모리에 보관할 최대 클라이언트 IP 버킷 수 (메모리 고갈 DoS 방어) */
    private static final int MAX_BUCKETS_PER_SCOPE = 4_000;
    /** 만료 버킷 정리 후에도 상한을 넘을 때 한 번에 축출할 가장 오래된 버킷 수 */
    private static final int EVICT_BATCH = 400;
    /** 3안 생성은 로컬 GPU LLM을 한 번에 수십 초씩 점유하므로 코칭(분당 20회)보다 낮게 제한 */
    static final int DEFAULT_PROPOSALS_PER_MINUTE = 10;
    /** 파일 업로드/문서 첨부/복제 요청의 분당 기본 한도 */
    static final int DEFAULT_UPLOADS_PER_MINUTE = 20;
    /** 영상/썸네일/미디어 스트리밍(Range 요청 포함) 분당 기본 최소 한도 */
    static final int DEFAULT_FILES_PER_MINUTE = 360;

    private final boolean enabled;
    private final int loginPerMinute;
    private final int resetPerMinute;
    private final int clarifyPerMinute;
    private final int proposalsPerMinute;
    private final int uploadsPerMinute;
    private final int filesPerMinute;
    private final ObjectMapper objectMapper;
    /** 스코프별 독립 버킷 맵: 공개·파일 엔드포인트 폭주가 로그인/LLM 제한 버킷을 축출하지 못하도록 격리 (v2.24) */
    private final ConcurrentHashMap<String, ScopeBuckets> scopedBuckets = new ConcurrentHashMap<>();

    // ==========================================================================
    // 2. 생성자 (테스트·설정 오버로드)
    // ==========================================================================

    /** proposals/uploads 기본 한도를 사용하는 6인자 생성자 (구버전/단위 테스트 호환용) */
    public ApiRateLimitFilter(
            boolean enabled,
            int loginPerMinute,
            int resetPerMinute,
            int clarifyPerMinute,
            int filesPerMinute,
            ObjectMapper objectMapper
    ) {
        this(enabled, loginPerMinute, resetPerMinute, clarifyPerMinute, DEFAULT_PROPOSALS_PER_MINUTE,
                DEFAULT_UPLOADS_PER_MINUTE, filesPerMinute, objectMapper);
    }

    /** uploads 기본 한도를 사용하는 7인자 생성자 (단위 테스트 호환용) */
    public ApiRateLimitFilter(
            boolean enabled,
            int loginPerMinute,
            int resetPerMinute,
            int clarifyPerMinute,
            int proposalsPerMinute,
            int filesPerMinute,
            ObjectMapper objectMapper
    ) {
        this(enabled, loginPerMinute, resetPerMinute, clarifyPerMinute, proposalsPerMinute,
                DEFAULT_UPLOADS_PER_MINUTE, filesPerMinute, objectMapper);
    }

    /** {@link SecurityConfig}에서 application.yaml 프로퍼티 값을 모두 주입받는 주 생성자 (각 한도는 최소 1 이상 보정) */
    public ApiRateLimitFilter(
            boolean enabled,
            int loginPerMinute,
            int resetPerMinute,
            int clarifyPerMinute,
            int proposalsPerMinute,
            int uploadsPerMinute,
            int filesPerMinute,
            ObjectMapper objectMapper
    ) {
        this.enabled = enabled;
        this.loginPerMinute = Math.max(1, loginPerMinute);
        this.resetPerMinute = Math.max(1, resetPerMinute);
        this.clarifyPerMinute = Math.max(1, clarifyPerMinute);
        this.proposalsPerMinute = Math.max(1, proposalsPerMinute);
        this.uploadsPerMinute = Math.max(1, uploadsPerMinute);
        this.filesPerMinute = Math.max(1, filesPerMinute);
        this.objectMapper = objectMapper;
    }

    // ==========================================================================
    // 3. 필터 실행 및 엔드포인트별 속도 제한 규칙 매칭
    // ==========================================================================

    /**
     * 요청 메서드와 정규화된 경로가 속도 제한 규칙에 해당하면 IP별 1분 윈도우 카운트를 원자적으로 증가시키고,
     * 허용 한도를 초과하면 {@code 429 TOO_MANY_REQUESTS}와 {@code Retry-After} 헤더를 즉시 응답합니다.
     */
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
        // 속도 제한 대상이 아닌 일반 API는 카운트 없이 바로 통과
        if (rule == null) {
            filterChain.doFilter(request, response);
            return;
        }

        String clientKey = resolveClientKey(request);
        ScopeBuckets scopeStore = scopedBuckets.computeIfAbsent(rule.scope(), k -> new ScopeBuckets());
        long now = System.currentTimeMillis();
        evictIfNeeded(scopeStore, now);

        // ConcurrentHashMap.compute 안에서 윈도우 만료 리셋과 카운트 증가를 원자적으로 수행해 동시 요청 경합 방지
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
            // 남은 윈도우 시간을 초 단위로 올림 계산해 Retry-After 헤더에 제공 (최소 1초)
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

    /**
     * HTTP 메서드와 정규화된 경로를 분석해 적용할 속도 제한 스코프와 분당 한도를 결정합니다.
     *
     * <p>분류 기준:
     * <ul>
     *   <li>인증 보호: login, logout, password-reset-request, change-password</li>
     *   <li>AI/GPU·FFmpeg 고비용 작업 보호: clarify, proposals, regenerate, subtitles, duplicate</li>
     *   <li>스토리지/미디어 보호: uploads(presign·문서 업로드), public(공개 쇼츠 목록/단건), files(미디어 스트리밍)</li>
     * </ul>
     */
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
            // 비밀번호 변경은 로그인 한도와 연동하되 너무 느슨하거나 빡빡하지 않도록 5~10회/분으로 클램핑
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
                && path.startsWith("/api/v1/requests/")
                && (path.endsWith("/audit-appeal") || path.endsWith("/boost-story"))) {
            // v6.0 결제 전 Pre-Flight AI 심사·스토리 강화(LLM 추론 1~3회) 자원 보호
            return new LimitRule("proposal-ai", proposalsPerMinute);
        }
        if ("POST".equalsIgnoreCase(method)
                && path.startsWith("/api/v1/requests/")
                && (path.endsWith("/select") || path.endsWith("/retry"))) {
            // 유료 AI 영상 생성 파이프라인 착수·재시도 폭주 방지
            return new LimitRule("generate", proposalsPerMinute);
        }
        if ("POST".equalsIgnoreCase(method)
                && path.startsWith("/api/v1/requests/") && path.endsWith("/regenerate")) {
            return new LimitRule("regenerate", proposalsPerMinute);
        }
        if (("PATCH".equalsIgnoreCase(method) && path.startsWith("/api/v1/requests/") && path.endsWith("/subtitles"))
                || ("POST".equalsIgnoreCase(method) && path.startsWith("/api/v1/requests/")
                        && (path.endsWith("/recompose-motion") || path.endsWith("/export-aspect") || path.endsWith("/run-qa")))) {
            // 자막 수정·모션 타이포 재합성·멀티포맷 변환·AI 정밀 검수는 GPU/FFmpeg/Remotion 부하를 유발하므로 생성 계열 한도 적용
            return new LimitRule("subtitles", proposalsPerMinute);
        }
        if ("POST".equalsIgnoreCase(method)
                && path.startsWith("/api/v1/requests/")
                && (path.endsWith("/duplicate") || path.endsWith("/clone-for-department"))) {
            return new LimitRule("duplicate", uploadsPerMinute);
        }
        if (("POST".equalsIgnoreCase(method)
                && ("/api/v1/uploads/presign".equals(path)
                        || (path.startsWith("/api/v1/requests/") && path.endsWith("/documents"))))
                || ("PUT".equalsIgnoreCase(method) && path.startsWith("/api/v1/uploads/direct/"))) {
            return new LimitRule("uploads", uploadsPerMinute);
        }
        if (("GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method))
                && (path.startsWith("/api/v1/files/")
                        || (path.startsWith("/api/v1/campus-photos/") && (path.endsWith("/image") || path.endsWith("/thumb"))))) {
            // 브라우저 <video> 태그는 Range 분할 요청을 수십 회 보내므로 전용 files 한도 적용
            return new LimitRule("files", Math.max(DEFAULT_FILES_PER_MINUTE, filesPerMinute));
        }
        return null;
    }

    // ==========================================================================
    // 4. 클라이언트 IP 정규화 및 순수 바이트 리터럴 파서 (DNS 조회 원천 차단)
    // ==========================================================================

    /**
     * IPv6 /128 주소 로테이션 우회 및 IPv4-mapped IPv6(::ffff:x.x.x.x) 이중 버킷을 차단하기 위해
     * 비-루프백 IPv6는 /64 프리픽스로 정규화합니다 (v2.24).
     *
     * <p>{@code InetAddress.getByName()}은 호스트명이 들어올 때 블로킹 OS DNS 조회를 유발할 수 있으므로,
     * 직접 구현한 바이트 파서({@link #parseIpLiteralBytes})로 순수 IP 리터럴만 변환합니다.
     */
    public static String normalizeClientIp(String rawAddr) {
        if (rawAddr == null || rawAddr.isBlank()) {
            return "unknown";
        }
        String trimmed = rawAddr.trim();
        // RFC 3986 대괄호 표기([::1]) 제거
        if (trimmed.startsWith("[") && trimmed.endsWith("]") && trimmed.length() > 2) {
            trimmed = trimmed.substring(1, trimmed.length() - 1);
        }
        // IPv6 링크로컬 zone identifier(%eth0 등) 제거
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
            // InetAddress.getByAddress(16바이트)는 ::ffff:a.b.c.d를 자동으로 Inet4Address로 정규화함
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

    /** 점으로 구분된 4옥텟 IPv4 문자열을 4바이트 배열로 변환합니다 (유효하지 않으면 null). */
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

    /** RFC 4291 형식의 IPv6 문자열(0 압축 {@code ::} 및 끝단 IPv4 임베딩 포함)을 16바이트 배열로 파싱합니다. */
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

    /** IPv6의 {@code ::} 좌/우 세그먼트 목록을 16비트 워드 배열로 파싱합니다 (끝단 IPv4 임베딩은 2워드로 변환). */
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

    // ==========================================================================
    // 5. 버킷 키 추출, 메모리 상한 정리 및 내부 자료구조
    // ==========================================================================

    /** Tomcat RemoteIpValve가 신뢰 프록시를 거쳐 확정한 원격 IP를 정규화해 버킷 키로 반환합니다. */
    private static String resolveClientKey(HttpServletRequest request) {
        return normalizeClientIp(request.getRemoteAddr());
    }

    /**
     * 스코프별 버킷 수가 상한({@link #MAX_BUCKETS_PER_SCOPE})에 도달하면 만료된 항목을 먼저 정리하고,
     * 여전히 가득 차 있으면 가장 오래된 {@link #EVICT_BATCH}개만 선별 축출합니다.
     *
     * <p>CAS 플래그({@code evicting})로 동시 다발적인 정리 스레드 경합을 막아 지연 급증을 예방합니다.
     */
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

    /** 매칭된 속도 제한 스코프명과 분당 최대 허용 요청 수 */
    private record LimitRule(String scope, int limit) {}

    /** 특정 클라이언트 키의 현재 1분 윈도우 시작 시각과 누적 요청 횟수 */
    private record WindowCounter(long windowStartMs, AtomicInteger count) {}

    /** 스코프별 독립 버킷 맵과 중복 축출 방지 CAS 플래그 묶음 */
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
