package kr.cnsu.shortsapi.auth.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 로그아웃·비밀번호 변경·관리자 비밀번호 초기화 시 기존 JWT를 즉각 무효화합니다.
 * - QA Round 8 보강:
 *   1. MAX_ENTRIES 도달 시 전체 clear() 대신 만료 임박 엔트리만 선별 축출 (fail-open 차단)
 *   2. 사용자 단위 기준 시각(userRevocations)으로 비밀번호 초기화/변경 이전 타 세션 탈취 토큰 일괄 차단
 * - 사용자 단위 기준 시각은 users.tokens_revoked_before_ms / token_exempt_digest(V4)에도 저장해
 *   서버를 다시 켜도 비밀번호 변경·초기화·비활성화로 무효화한 토큰이 되살아나지 않습니다.
 *   (메모리 맵은 매 요청 DB 조회를 줄이는 캐시로만 씁니다.)
 * - 개별 로그아웃 토큰 목록은 지금처럼 메모리에만 둡니다(재시작 시 초기화).
 */
@Service
public class TokenRevocationService {

    private static final int MAX_ENTRIES = 20_000;
    private static final int EVICT_BATCH = 500;
    private static final int MAX_USER_REVOCATIONS = 10_000;

    private final Map<String, Instant> revokedUntil = new ConcurrentHashMap<>();
    private final Map<Long, UserRevocation> userRevocations = new ConcurrentHashMap<>();
    private final AtomicLong monotonicEpochMs = new AtomicLong(0L);
    private final AtomicBoolean evicting = new AtomicBoolean(false);
    private final JdbcTemplate jdbcTemplate;

    /** DB에도 기준 시각이 없는 사용자를 캐시해 두기 위한 표시값 */
    private static final UserRevocation NO_CUTOFF = new UserRevocation(Long.MIN_VALUE, null);

    public TokenRevocationService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
        seedMonotonicClockFromDb();
    }

    /**
     * 서버 재시작 또는 NTP 시계 역행 직후 발급되는 토큰(iat_ms)이나 신규 폐기 컷오프가
     * DB에 저장된 기존 tokens_revoked_before_ms보다 작아지지 않도록 단조 시계를 시드합니다. (v2.24)
     */
    private void seedMonotonicClockFromDb() {
        if (jdbcTemplate == null) {
            return;
        }
        try {
            Long maxCutoff = jdbcTemplate.queryForObject(
                    "SELECT COALESCE(MAX(tokens_revoked_before_ms), 0) FROM users",
                    Long.class);
            if (maxCutoff != null && maxCutoff > 0L) {
                monotonicEpochMs.accumulateAndGet(maxCutoff, Math::max);
            }
        } catch (RuntimeException ignored) {
            // 단위 테스트 등 DB 미초기화 환경에서는 시스템 시계로 폴백
        }
    }

    /**
     * 발급(iat_ms)과 폐기 기준 시각이 동일 밀리초 또는 NTP 시계 역행에 겹치지 않도록
     * 단조 증가 타임스탬프를 제공합니다.
     */
    public long nextMonotonicEpochMs() {
        return monotonicEpochMs.updateAndGet(prev -> Math.max(System.currentTimeMillis(), prev + 1L));
    }

    public void revoke(String rawToken, Instant expiresAt) {
        revoke(rawToken, expiresAt, null);
    }

    /**
     * 명시적 로그아웃 시 토큰을 즉시 폐기하고, 비밀번호 변경 예외 토큰(token_exempt_digest)과 일치하면
     * DB·캐시 예외를 함께 해제해 서버 재시작/캐시 축출 후 로그아웃 토큰 부활을 차단합니다 (v2.28).
     */
    public void revoke(String rawToken, Instant expiresAt, Long userId) {
        if (rawToken == null || rawToken.isBlank()) {
            return;
        }
        Instant now = Instant.now();
        Instant until = expiresAt == null || expiresAt.isBefore(now) ? now.plusSeconds(3600) : expiresAt;
        if (revokedUntil.size() >= MAX_ENTRIES && evicting.compareAndSet(false, true)) {
            try {
                revokedUntil.entrySet().removeIf(e -> now.isAfter(e.getValue()));
                if (revokedUntil.size() >= MAX_ENTRIES) {
                    // 전체 clear() 대신 만료가 가장 임박한 소수 엔트리만 선별 축출
                    List<String> soonestKeys = revokedUntil.entrySet().stream()
                            .sorted(Comparator.comparing(Map.Entry::getValue))
                            .limit(EVICT_BATCH)
                            .map(Map.Entry::getKey)
                            .toList();
                    soonestKeys.forEach(revokedUntil::remove);
                }
            } finally {
                evicting.set(false);
            }
        }
        String tokenDigest = digest(rawToken);
        revokedUntil.put(tokenDigest, until);
        if (userId != null) {
            if (jdbcTemplate != null) {
                try {
                    jdbcTemplate.update(
                            "UPDATE users SET token_exempt_digest = NULL WHERE id = ? AND token_exempt_digest = ?",
                            userId, tokenDigest);
                } catch (RuntimeException ignored) {
                    // DB 일시 오류 시에도 인메모리 폐기는 유지
                }
            }
            userRevocations.computeIfPresent(userId, (k, prev) ->
                    tokenDigest.equals(prev.exemptTokenDigest())
                            ? new UserRevocation(prev.revokedBeforeEpochMs(), null)
                            : prev);
        }
    }

    /** 관리자 비밀번호 초기화·계정 비활성화 시 해당 사용자의 기존 모든 JWT를 즉시 무효화합니다. */
    public void revokeAllForUser(Long userId) {
        if (userId == null) {
            return;
        }
        long cutoff = nextMonotonicEpochMs();
        persistCutoff(userId, cutoff, null);
        cacheMonotonicWithRollbackGuard(userId, new UserRevocation(cutoff, null));
    }

    /** 사용자 비밀번호 변경 시 현재 요청 토큰은 유지하고, 이전에 발급된 다른 모든 세션 JWT를 무효화합니다. */
    public void revokeOtherTokensForUser(Long userId, String currentRawToken) {
        if (userId == null) {
            return;
        }
        String exempt = (currentRawToken == null || currentRawToken.isBlank()) ? null : digest(currentRawToken);
        long cutoff = nextMonotonicEpochMs();
        persistCutoff(userId, cutoff, exempt);
        cacheMonotonicWithRollbackGuard(userId, new UserRevocation(cutoff, exempt));
    }

    public boolean isRevoked(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            return false;
        }
        String key = digest(rawToken);
        Instant until = revokedUntil.get(key);
        if (until == null) {
            return false;
        }
        if (Instant.now().isAfter(until)) {
            revokedUntil.remove(key, until);
            return false;
        }
        return true;
    }

    public boolean isRevoked(Jwt jwt, Long userId) {
        if (jwt == null) {
            return false;
        }
        if (isRevoked(jwt.getTokenValue())) {
            return true;
        }
        if (userId == null) {
            return false;
        }
        UserRevocation cutoff = userRevocations.get(userId);
        if (cutoff == null) {
            UserRevocation loaded = loadCutoff(userId);
            trimUserRevocationsIfNeeded();
            // 동시 폐기(revokeAll/revokeOther)를 구 DB 스냅샷(NO_CUTOFF 포함)이 덮어쓰지 않도록 단조 병합 (QA13 P1-4)
            cutoff = userRevocations.merge(userId, loaded, TokenRevocationService::newerCutoff);
        }
        if (cutoff == NO_CUTOFF || cutoff.revokedBeforeEpochMs() == Long.MIN_VALUE) {
            return false;
        }
        if (cutoff.exemptTokenDigest() != null
                && cutoff.exemptTokenDigest().equals(digest(jwt.getTokenValue()))) {
            return false;
        }
        long tokenIssuedMs = extractIssuedAtMs(jwt);
        return tokenIssuedMs <= cutoff.revokedBeforeEpochMs();
    }

    private void cacheMonotonicWithRollbackGuard(Long userId, UserRevocation nextCutoff) {
        trimUserRevocationsIfNeeded();
        userRevocations.merge(userId, nextCutoff, TokenRevocationService::newerCutoff);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    if (status != STATUS_COMMITTED) {
                        userRevocations.remove(userId, nextCutoff);
                    }
                }
            });
        }
    }

    private static UserRevocation newerCutoff(UserRevocation current, UserRevocation incoming) {
        if (current == null) {
            return incoming;
        }
        if (incoming == null) {
            return current;
        }
        if (current.revokedBeforeEpochMs() > incoming.revokedBeforeEpochMs()) {
            return current;
        }
        if (incoming.revokedBeforeEpochMs() > current.revokedBeforeEpochMs()) {
            return incoming;
        }
        // 동일 밀리초 경합 시 예외 없는 전체 폐기(exempt == null)가 더 보수적
        return current.exemptTokenDigest() == null ? current : incoming;
    }

    /** JPA가 매핑하지 않는 컬럼이라 엔티티 저장 시 덮어써지지 않습니다. 호출한 쪽 트랜잭션에 함께 묶입니다. */
    private void persistCutoff(Long userId, long cutoffMs, String exemptDigest) {
        jdbcTemplate.update(
                "UPDATE users "
                        + "SET token_exempt_digest = CASE "
                        + "        WHEN COALESCE(tokens_revoked_before_ms, 0) > ? THEN token_exempt_digest "
                        + "        WHEN COALESCE(tokens_revoked_before_ms, 0) = ? AND token_exempt_digest IS NULL THEN NULL "
                        + "        ELSE ? "
                        + "    END, "
                        + "    tokens_revoked_before_ms = GREATEST(COALESCE(tokens_revoked_before_ms, 0), ?) "
                        + "WHERE id = ?",
                cutoffMs, cutoffMs, exemptDigest, cutoffMs, userId);
    }

    private UserRevocation loadCutoff(Long userId) {
        List<UserRevocation> rows = jdbcTemplate.query(
                "SELECT tokens_revoked_before_ms, token_exempt_digest FROM users WHERE id = ?",
                (rs, rowNum) -> {
                    long ms = rs.getLong("tokens_revoked_before_ms");
                    return rs.wasNull() ? NO_CUTOFF : new UserRevocation(ms, rs.getString("token_exempt_digest"));
                },
                userId);
        return rows.isEmpty() ? NO_CUTOFF : rows.get(0);
    }

    /** 테스트·운영 점검용: 메모리 캐시를 비워 서버 재시작 직후와 같은 상태로 만듭니다. */
    public void clearInMemoryCache() {
        userRevocations.clear();
        revokedUntil.clear();
    }

    private static long extractIssuedAtMs(Jwt jwt) {
        Object claim = jwt.getClaim(JwtTokenService.ISSUED_AT_MS_CLAIM);
        if (claim instanceof Number num) {
            return num.longValue();
        }
        Instant issuedAt = jwt.getIssuedAt();
        return issuedAt == null ? 0L : issuedAt.toEpochMilli();
    }

    private void trimUserRevocationsIfNeeded() {
        if (userRevocations.size() >= MAX_USER_REVOCATIONS) {
            List<Long> oldest = userRevocations.entrySet().stream()
                    .sorted(Comparator.comparingLong(e -> e.getValue().revokedBeforeEpochMs()))
                    .limit(200)
                    .map(Map.Entry::getKey)
                    .toList();
            oldest.forEach(userRevocations::remove);
        }
    }

    private static String digest(String rawToken) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(rawToken.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private record UserRevocation(long revokedBeforeEpochMs, String exemptTokenDigest) {}
}
