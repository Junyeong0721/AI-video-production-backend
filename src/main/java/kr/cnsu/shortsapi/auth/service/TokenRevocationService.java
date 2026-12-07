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
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;

/**
 * 로그아웃·비밀번호 변경·관리자 비밀번호 초기화 시 기존 JWT를 즉각 무효화하는 유계(bounded) 인메모리 폐기 목록.
 * - QA Round 8 보강:
 *   1. MAX_ENTRIES 도달 시 전체 clear() 대신 만료 임박 엔트리만 선별 축출 (fail-open 차단)
 *   2. 사용자 단위 기준 시각(userRevocations)으로 비밀번호 초기화/변경 이전 타 세션 탈취 토큰 일괄 차단
 */
@Service
public class TokenRevocationService {

    private static final int MAX_ENTRIES = 20_000;
    private static final int EVICT_BATCH = 500;
    private static final int MAX_USER_REVOCATIONS = 10_000;

    private final Map<String, Instant> revokedUntil = new ConcurrentHashMap<>();
    private final Map<Long, UserRevocation> userRevocations = new ConcurrentHashMap<>();
    private final AtomicLong monotonicEpochMs = new AtomicLong(0L);

    /**
     * 발급(iat_ms)과 폐기 기준 시각이 동일 밀리초 또는 NTP 시계 역행에 겹치지 않도록
     * 단조 증가 타임스탬프를 제공합니다.
     */
    public long nextMonotonicEpochMs() {
        return monotonicEpochMs.updateAndGet(prev -> Math.max(System.currentTimeMillis(), prev + 1L));
    }

    public void revoke(String rawToken, Instant expiresAt) {
        if (rawToken == null || rawToken.isBlank()) {
            return;
        }
        Instant now = Instant.now();
        Instant until = expiresAt == null || expiresAt.isBefore(now) ? now.plusSeconds(3600) : expiresAt;
        if (revokedUntil.size() >= MAX_ENTRIES) {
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
        }
        revokedUntil.put(digest(rawToken), until);
    }

    /** 관리자 비밀번호 초기화·계정 비활성화 시 해당 사용자의 기존 모든 JWT를 즉시 무효화합니다. */
    public void revokeAllForUser(Long userId) {
        if (userId == null) {
            return;
        }
        trimUserRevocationsIfNeeded();
        userRevocations.put(userId, new UserRevocation(nextMonotonicEpochMs(), null));
    }

    /** 사용자 비밀번호 변경 시 현재 요청 토큰은 유지하고, 이전에 발급된 다른 모든 세션 JWT를 무효화합니다. */
    public void revokeOtherTokensForUser(Long userId, String currentRawToken) {
        if (userId == null) {
            return;
        }
        trimUserRevocationsIfNeeded();
        String exempt = (currentRawToken == null || currentRawToken.isBlank()) ? null : digest(currentRawToken);
        userRevocations.put(userId, new UserRevocation(nextMonotonicEpochMs(), exempt));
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
            return false;
        }
        if (cutoff.exemptTokenDigest() != null
                && cutoff.exemptTokenDigest().equals(digest(jwt.getTokenValue()))) {
            return false;
        }
        long tokenIssuedMs = extractIssuedAtMs(jwt);
        return tokenIssuedMs <= cutoff.revokedBeforeEpochMs();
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
