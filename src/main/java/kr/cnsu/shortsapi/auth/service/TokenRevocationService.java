package kr.cnsu.shortsapi.auth.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Service;

/**
 * 로그아웃된 JWT의 즉각 무효화를 위한 유계(bounded) 인메모리 폐기 목록.
 * - DB 스키마 변경 없이 로그아웃 직후 탈취 토큰 재사용을 차단합니다.
 */
@Service
public class TokenRevocationService {

    private static final int MAX_ENTRIES = 5_000;
    private final Map<String, Instant> revokedUntil = new ConcurrentHashMap<>();

    public void revoke(String rawToken, Instant expiresAt) {
        if (rawToken == null || rawToken.isBlank()) {
            return;
        }
        Instant now = Instant.now();
        Instant until = expiresAt == null || expiresAt.isBefore(now) ? now.plusSeconds(3600) : expiresAt;
        if (revokedUntil.size() >= MAX_ENTRIES) {
            revokedUntil.entrySet().removeIf(e -> now.isAfter(e.getValue()));
            if (revokedUntil.size() >= MAX_ENTRIES) {
                revokedUntil.clear();
            }
        }
        revokedUntil.put(digest(rawToken), until);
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

    private static String digest(String rawToken) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(rawToken.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
