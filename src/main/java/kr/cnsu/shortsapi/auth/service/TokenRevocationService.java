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
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 로그아웃·비밀번호 변경·관리자 비밀번호 초기화·계정 비활성화 시 기존 JWT를 즉각 무효화하고 검증하는 서비스입니다.
 *
 * <p>연결 구성요소:
 * <ul>
 *   <li>폐기 트리거: {@link kr.cnsu.shortsapi.auth.controller.AuthController#logout}, {@link AuthService#changePassword}, 관리자 사용자 제어 서비스</li>
 *   <li>발급 연계: {@link JwtTokenService#issue} (단조 증가 {@code iat_ms} 채번)</li>
 *   <li>요청 검증: Spring Security 커스텀 JWT 인증 필터 ({@link #isRevoked(Jwt, Long)} 호출)</li>
 *   <li>DB 영속화: {@code users.tokens_revoked_before_ms}, {@code users.token_exempt_digest} (V4 마이그레이션 컬럼; JPA 미매핑이므로 {@link JdbcTemplate}으로 직접 갱신)</li>
 * </ul>
 *
 * <p>핵심 보안 설계 및 불변식:
 * <ul>
 *   <li>2단계 폐기 모델:
 *     (1) 개별 로그아웃 토큰은 SHA-256 다이제스트로 인메모리({@code revokedUntil})에 만료 시각까지 보관하며, 상한 도달 시 전체 {@code clear()} 대신 만료 임박 항목만 소량 축출(fail-open 차단).
 *     (2) 사용자 단위 기준 시각({@code userRevocations})은 DB에도 함께 기록해 서버 재시작 후에도 비밀번호 변경·초기화·비활성화로 무효화된 탈취 토큰이 되살아나지 않도록 보장합니다.</li>
 *   <li>단조 증가 시계({@code monotonicEpochMs}): 기동 시 DB의 최대 컷오프로 시드하여 동일 밀리초 경합이나 NTP 시계 역행에도 발급 시각과 폐기 컷오프의 선후 관계가 절대 역전되지 않습니다.</li>
 *   <li>트랜잭션 정합성: 업무 트랜잭션이 롤백되면 선반영한 인메모리 캐시 항목도 {@link TransactionSynchronization}으로 되돌립니다.</li>
 * </ul>
 */
@Service
public class TokenRevocationService {

    // ==========================================================================
    // 1. 캐시 상한, 인메모리 저장소 및 초기화
    // ==========================================================================

    /** 개별 로그아웃 토큰 다이제스트 인메모리 맵 최대 보관 건수 */
    private static final int MAX_ENTRIES = 20_000;
    /** 상한 초과 시 만료가 가장 임박한 순으로 선별 축출할 배치 크기 */
    private static final int EVICT_BATCH = 500;
    /** 사용자별 폐기 컷오프 인메모리 캐시 최대 보관 사용자 수 */
    private static final int MAX_USER_REVOCATIONS = 10_000;

    /** 개별 로그아웃 토큰의 SHA-256 다이제스트 -> 토큰 만료 시각(이 시각까지 차단 유지) */
    private final Map<String, Instant> revokedUntil = new ConcurrentHashMap<>();
    /** 사용자 ID -> 최근 토큰 일괄 폐기 기준 시각·예외 토큰 캐시 (DB 조회 절감용) */
    private final Map<Long, UserRevocation> userRevocations = new ConcurrentHashMap<>();
    /** 발급(iat_ms)과 폐기 컷오프가 겹치거나 역전되지 않도록 보장하는 프로세스 내 단조 증가 밀리초 시계 */
    private final AtomicLong monotonicEpochMs = new AtomicLong(0L);
    /** 다수 스레드가 동시에 축출 루프에 진입하는 것을 막는 CAS 락 플래그 */
    private final AtomicBoolean evicting = new AtomicBoolean(false);
    private final JdbcTemplate jdbcTemplate;

    /** DB에도 폐기 기준 시각이 없는 사용자를 음수 캐시(negative cache)하기 위한 센티넬 값 */
    private static final UserRevocation NO_CUTOFF = new UserRevocation(Long.MIN_VALUE, null);

    /**
     * 서비스를 초기화하고 DB의 기존 최대 폐기 컷오프로 단조 시계를 시드합니다.
     *
     * @param jdbcTemplate {@code users} 테이블의 토큰 폐기 컬럼을 직접 읽고 쓰는 JDBC 템플릿
     */
    public TokenRevocationService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
        seedMonotonicClockFromDb();
        hydrateRevokedTokensFromDb();
    }

    /** 서버 재시작 직후에도 만료 전 로그아웃 JWT가 되살아나지 않도록 DB {@code revoked_tokens}에서 활성 폐기 목록을 복원합니다 (v6.1). */
    private void hydrateRevokedTokensFromDb() {
        if (jdbcTemplate == null) {
            return;
        }
        try {
            jdbcTemplate.update("DELETE FROM revoked_tokens WHERE expires_at <= NOW()");
            jdbcTemplate.query(
                    "SELECT token_digest, expires_at FROM revoked_tokens WHERE expires_at > NOW() LIMIT ?",
                    rs -> {
                        String d = rs.getString("token_digest");
                        java.sql.Timestamp exp = rs.getTimestamp("expires_at");
                        if (d != null && exp != null) {
                            revokedUntil.put(d, exp.toInstant());
                        }
                    },
                    MAX_ENTRIES);
        } catch (RuntimeException ignored) {
            // 단위 테스트 등 마이그레이션 미적용 환경에서는 인메모리로 폴백
        }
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
     * 발급({@code iat_ms})과 폐기 기준 시각이 동일 밀리초 또는 NTP 시계 역행에 겹치지 않도록
     * 항상 이전 값보다 최소 1ms 이상 큰 단조 증가 타임스탬프를 제공합니다.
     *
     * @return 단조 증가 보장 에포크 밀리초
     */
    public long nextMonotonicEpochMs() {
        return monotonicEpochMs.updateAndGet(prev -> Math.max(System.currentTimeMillis(), prev + 1L));
    }

    // ==========================================================================
    // 2. 토큰 폐기 등록 (개별 로그아웃 / 사용자 전체 / 타 세션 일괄)
    // ==========================================================================

    /**
     * 사용자 ID 정보 없이 단일 원문 토큰만 인메모리 폐기 목록에 등록합니다.
     *
     * @param rawToken  폐기할 원문 JWT
     * @param expiresAt 토큰 만료 시각 (null이거나 이미 과거이면 보수적으로 1시간 유지)
     */
    public void revoke(String rawToken, Instant expiresAt) {
        revoke(rawToken, expiresAt, null);
    }

    /**
     * 명시적 로그아웃 시 토큰을 즉시 폐기하고, 해당 토큰이 비밀번호 변경 예외 토큰({@code token_exempt_digest})과 일치하면
     * DB·캐시 예외를 함께 해제해 서버 재시작/캐시 축출 후 로그아웃 토큰 부활을 차단합니다 (v2.28).
     *
     * @param rawToken  폐기할 원문 JWT
     * @param expiresAt 토큰 만료 시각
     * @param userId    JWT의 소유 사용자 ID (알 수 있으면 예외 다이제스트 정리에 사용)
     */
    public void revoke(String rawToken, Instant expiresAt, Long userId) {
        if (rawToken == null || rawToken.isBlank()) {
            return;
        }
        Instant now = Instant.now();
        Instant until = expiresAt == null || expiresAt.isBefore(now) ? now.plusSeconds(3600) : expiresAt;
        // 상한 도달 시 단일 스레드만 청소·축출을 수행해 경합 비용과 전체 clear()로 인한 대량 부활(fail-open)을 방지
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
        // 메모리 덤프 시 원문 JWT 노출을 피하고 키 길이를 고정하기 위해 SHA-256 다이제스트만 저장
        String tokenDigest = digest(rawToken);
        revokedUntil.put(tokenDigest, until);
        if (jdbcTemplate != null) {
            try {
                // v6.1: 서버 재시작·컨테이너 재배포 후에도 로그아웃 JWT 부활을 원천 차단하기 위해 DB 영속화
                jdbcTemplate.update(
                        "INSERT INTO revoked_tokens (token_digest, expires_at) VALUES (?, ?) "
                                + "ON CONFLICT (token_digest) DO UPDATE SET expires_at = GREATEST(revoked_tokens.expires_at, EXCLUDED.expires_at)",
                        tokenDigest, java.sql.Timestamp.from(until));
            } catch (RuntimeException ignored) {
                // 단위 테스트/일시 오류 시에도 인메모리 폐기는 유지
            }
        }
        if (userId != null) {
            if (jdbcTemplate != null) {
                try {
                    // 비밀번호 변경 직후 예외로 살아남았던 현재 세션 토큰을 로그아웃한 경우 DB 예외도 즉시 제거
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

    /**
     * 관리자 비밀번호 초기화·계정 비활성화·역할 회수 시 해당 사용자의 기존 모든 JWT를 예외 없이 즉시 무효화합니다.
     *
     * @param userId 대상 사용자 ID
     */
    public void revokeAllForUser(Long userId) {
        if (userId == null) {
            return;
        }
        long cutoff = nextMonotonicEpochMs();
        persistCutoff(userId, cutoff, null);
        cacheMonotonicWithRollbackGuard(userId, new UserRevocation(cutoff, null));
    }

    /**
     * 사용자 본인 비밀번호 변경 시 현재 요청 토큰은 예외로 유지하고, 이전에 발급된 다른 모든 세션 JWT를 일괄 무효화합니다.
     *
     * @param userId          대상 사용자 ID
     * @param currentRawToken 계속 사용할 현재 세션의 원문 JWT (비어 있으면 모든 토큰 무효화)
     */
    public void revokeOtherTokensForUser(Long userId, String currentRawToken) {
        if (userId == null) {
            return;
        }
        String exempt = (currentRawToken == null || currentRawToken.isBlank()) ? null : digest(currentRawToken);
        long cutoff = nextMonotonicEpochMs();
        persistCutoff(userId, cutoff, exempt);
        cacheMonotonicWithRollbackGuard(userId, new UserRevocation(cutoff, exempt));
    }

    // ==========================================================================
    // 3. 토큰 폐기 여부 검증 (매 인증 요청 필터에서 호출)
    // ==========================================================================

    /**
     * 단일 원문 토큰이 인메모리 개별 폐기 목록(로그아웃 블랙리스트)에 등록되어 있는지 확인합니다.
     * 이미 만료 시각이 지난 엔트리는 조회 시점에 지연 정리합니다.
     *
     * @param rawToken 검증할 원문 JWT
     * @return 폐기된 토큰이면 {@code true}
     */
    public boolean isRevoked(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            return false;
        }
        String key = digest(rawToken);
        Instant until = revokedUntil.get(key);
        if (until == null) {
            // v6.1: 인메모리 캐시 미스 시 DB 영속 테이블(revoked_tokens) 재확인으로 재시작/축출 후 부활 차단
            if (jdbcTemplate != null) {
                try {
                    List<java.sql.Timestamp> rows = jdbcTemplate.query(
                            "SELECT expires_at FROM revoked_tokens WHERE token_digest = ? AND expires_at > NOW()",
                            (rs, rn) -> rs.getTimestamp("expires_at"),
                            key);
                    if (!rows.isEmpty() && rows.get(0) != null) {
                        Instant dbUntil = rows.get(0).toInstant();
                        revokedUntil.put(key, dbUntil);
                        return true;
                    }
                } catch (RuntimeException ignored) {
                    // 단위 테스트 등 DB 미초기화 환경 폴백
                }
            }
            return false;
        }
        if (Instant.now().isAfter(until)) {
            // 동일 값 조건부 삭제(remove(k, v))로 동시 재등록 엔트리를 오삭제하지 않도록 보호
            revokedUntil.remove(key, until);
            return false;
        }
        return true;
    }

    /**
     * 개별 로그아웃 여부와 사용자 단위 폐기 컷오프를 종합하여 JWT가 무효화되었는지 판별합니다.
     *
     * @param jwt    서명 검증이 끝난 {@link Jwt} 객체
     * @param userId JWT {@code sub}에서 파싱한 사용자 ID
     * @return 폐기되어 접근을 차단해야 하면 {@code true}
     */
    public boolean isRevoked(Jwt jwt, Long userId) {
        if (jwt == null) {
            return false;
        }
        // 1차: 명시적 로그아웃으로 개별 폐기된 토큰인지 확인
        if (isRevoked(jwt.getTokenValue())) {
            return true;
        }
        if (userId == null) {
            return false;
        }
        // 2차: 사용자 단위 컷오프 캐시 조회 (미스 시 DB에서 로드 후 단조 병합)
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
        // 비밀번호 변경을 수행한 본인 세션 토큰은 컷오프 이전에 발급되었더라도 예외로 허용
        if (cutoff.exemptTokenDigest() != null
                && cutoff.exemptTokenDigest().equals(digest(jwt.getTokenValue()))) {
            return false;
        }
        long tokenIssuedMs = extractIssuedAtMs(jwt);
        return tokenIssuedMs <= cutoff.revokedBeforeEpochMs();
    }

    // ==========================================================================
    // 4. 캐시·DB 영속화 및 내부 유틸리티
    // ==========================================================================

    /**
     * 인메모리 사용자 컷오프 캐시를 단조 갱신하고, 현재 트랜잭션이 롤백되면 해당 캐시 엔트리를 원복하도록 동기화를 등록합니다.
     */
    private void cacheMonotonicWithRollbackGuard(Long userId, UserRevocation nextCutoff) {
        trimUserRevocationsIfNeeded();
        userRevocations.merge(userId, nextCutoff, TokenRevocationService::newerCutoff);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    if (status != STATUS_COMMITTED) {
                        // 트랜잭션 실패 시 DB에는 반영되지 않았으므로, 방금 올린 값과 일치할 때만 캐시에서 제거
                        userRevocations.remove(userId, nextCutoff);
                    }
                }
            });
        }
    }

    /** 두 컷오프 중 더 최신 시각을 선택하며, 동일 밀리초 경합 시 예외 없는 전체 폐기를 우선합니다. */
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

    /**
     * DB {@code users} 테이블의 토큰 폐기 컬럼을 단조 증가(GREATEST) 규칙으로 갱신합니다.
     * JPA가 매핑하지 않는 컬럼이라 엔티티 저장 시 덮어써지지 않으며, 호출한 쪽 트랜잭션에 함께 묶입니다.
     */
    private void persistCutoff(Long userId, long cutoffMs, String exemptDigest) {
        // 더 오래된 컷오프가 최신 컷오프를 역행시키지 못하도록 DB 단에서도 CASE/GREATEST로 단조 조건 보장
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

    /** DB에서 사용자의 폐기 컷오프와 예외 토큰 다이제스트를 조회합니다. 기록이 없으면 {@link #NO_CUTOFF}를 반환합니다. */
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

    /** v6.2: 매시간 만료된 로그아웃 토큰 행을 DB 및 인메모리에서 자동 정리해 테이블 비대화 방지 */
    @Scheduled(fixedDelayString = "PT1H", initialDelayString = "PT10M")
    public void purgeExpiredRevokedTokens() {
        Instant now = Instant.now();
        revokedUntil.entrySet().removeIf(e -> now.isAfter(e.getValue()));
        if (jdbcTemplate != null) {
            try {
                jdbcTemplate.update("DELETE FROM revoked_tokens WHERE expires_at <= NOW()");
            } catch (RuntimeException ignored) {
                // 단위 테스트 등 DB 미초기화 환경 폴백
            }
        }
    }

    /** JWT에서 밀리초 정밀도의 발급 시각({@code iat_ms})을 추출하고, 구형 토큰이면 표준 {@code iat}로 폴백합니다. */
    private static long extractIssuedAtMs(Jwt jwt) {
        Object claim = jwt.getClaim(JwtTokenService.ISSUED_AT_MS_CLAIM);
        if (claim instanceof Number num) {
            return num.longValue();
        }
        Instant issuedAt = jwt.getIssuedAt();
        return issuedAt == null ? 0L : issuedAt.toEpochMilli();
    }

    /** 사용자 컷오프 캐시가 상한에 도달하면 가장 오래된 컷오프 200건만 비워 캐시 크기를 제한합니다(축출돼도 DB에서 재조회). */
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

    /** 원문 JWT를 URL-safe Base64(패딩 없음) SHA-256 다이제스트 문자열로 변환합니다. */
    private static String digest(String rawToken) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(rawToken.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** 사용자별 토큰 일괄 폐기 상태: 기준 시각(ms) 이하 발급 토큰을 차단하되 {@code exemptTokenDigest} 1건만 예외 허용 */
    private record UserRevocation(long revokedBeforeEpochMs, String exemptTokenDigest) {}
}
