package kr.cnsu.shortsapi.storage.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

/**
 * 비공개 사진 · 검수 중 영상 · 배포 영상의 HMAC-SHA256 만료 서명 URL 발급·검증 서비스 (v2.13 / v2.22).
 * - DB에는 기존 깔끔한 경로(/api/v1/files/{category}/{fileName})를 유지하고,
 *   API 응답 직렬화 시점에만 ?exp={epochSec}&sig={hmac} 서명을 부착합니다.
 * - 긴급 게시 철회(unpublish) 시 V1 publications 이력 기반 영속 세대(generation)와 메모리 캐시를 동기화해
 *   서버 재기동 이후에도 기발급 2시간 서명 URL이 부활하지 않도록 보장합니다.
 */
@Service
public class MediaUrlSigner {

    public static final long PORTAL_TTL_SECONDS = 1800L;   // 30분 (검수·스튜디오·사진)
    public static final long PUBLIC_TTL_SECONDS = 7200L;   // 2시간 (공개 배포 뷰어 /shorts/[id])
    public static final long DOWNLOAD_TTL_SECONDS = 600L;  // 10분 (MP4 다운로드 링크)

    private static final String DOMAIN_PREFIX = "cnsu-media-sign-v1:";
    private static final String FILES_PREFIX = "/api/v1/files/";
    private static final Pattern SAFE_FILENAME_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,120}$");

    private final SecretKey secretKey;
    @Nullable
    private final JdbcTemplate jdbcTemplate;
    /** 긴급 게시 철회(unpublish)된 실제 키 세대(generation)만 메모리에 유지 (미존재 임의 키 DB 증폭·캐시 오염 DoS 차단 — v2.24) */
    private final Map<String, CachedGen> keyGenerations = new ConcurrentHashMap<>();
    private final Object hydrationLock = new Object();
    private volatile boolean hydratedUnpublishedKeys = false;

    @Autowired
    public MediaUrlSigner(SecretKey jwtSecretKey, @Nullable JdbcTemplate jdbcTemplate) {
        this.secretKey = jwtSecretKey;
        this.jdbcTemplate = jdbcTemplate;
    }

    public MediaUrlSigner(SecretKey jwtSecretKey) {
        this(jwtSecretKey, null);
    }

    /** 긴급 게시 철회 커밋 직후 해당 스토리지 키의 서명 세대를 단조 증가시켜 기발급 URL을 즉시 무효화합니다. */
    public void revokeMediaKey(String storageKey) {
        if (storageKey == null || storageKey.isBlank()) {
            return;
        }
        String normalized = storageKey.trim().replaceFirst("^/+", "");
        long now = System.currentTimeMillis();
        int persisted = loadPersistedUnpublishCount(normalized);
        keyGenerations.compute(normalized, (k, prev) -> {
            int prevGen = prev == null ? 0 : prev.generation();
            int nextGen = persisted > 0 ? Math.max(prevGen, persisted) : prevGen + 1;
            return new CachedGen(nextGen, now);
        });
    }

    /**
     * /api/v1/files/{category}/{fileName} 상대 경로에만 만료 서명을 부착합니다.
     * 외부 URL(http/https 포함 임의 도메인), /samples/ 정적 경로, 내부 마스터(*-raw.mp4), null/blank는 서명 없이 반환합니다.
     */
    public String signUrl(String rawUrl, long ttlSeconds) {
        return signUrl(rawUrl, null, ttlSeconds);
    }

    /**
     * 지정된 카테고리("photos" 또는 "videos")와 일치하는 /api/v1/files/{category}/{fileName} 경로에만 만료 서명을 부착합니다.
     * - QA Round 11 P0-1: 임의 외부 URL 내 /api/v1/files/ 삽입(서명 오라클) 및 *-raw.mp4 무워터마크 원본 서명 원천 차단.
     */
    public String signUrl(String rawUrl, String expectedCategory, long ttlSeconds) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return rawUrl;
        }
        String clean = stripSignatureQuery(rawUrl.trim());
        if (!clean.startsWith(FILES_PREFIX)) {
            return clean;
        }
        String tail = clean.substring(FILES_PREFIX.length());
        int slash = tail.indexOf('/');
        if (slash <= 0 || slash >= tail.length() - 1) {
            return clean;
        }
        String category = tail.substring(0, slash);
        String fileName = tail.substring(slash + 1);
        if (!"photos".equals(category) && !"videos".equals(category)) {
            return clean;
        }
        if (expectedCategory != null && !expectedCategory.equals(category)) {
            return clean;
        }
        if (fileName.contains("/") || fileName.contains("..")
                || !SAFE_FILENAME_PATTERN.matcher(fileName).matches()
                || isBlockedInternalFile(fileName)) {
            return clean;
        }
        long exp = Instant.now().getEpochSecond() + Math.max(30L, ttlSeconds);
        String sig = computeHmac(category, fileName, exp);
        return clean + "?exp=" + exp + "&sig=" + sig;
    }

    /** 상수시간 비교로 만료·위변조 검증 (내부 클린 마스터 *-raw.mp4는 무조건 거부) */
    public boolean verify(String category, String fileName, Long expEpochSec, String suppliedSig) {
        if (category == null || fileName == null || expEpochSec == null || suppliedSig == null || suppliedSig.isBlank()) {
            return false;
        }
        if (isBlockedInternalFile(fileName)) {
            return false;
        }
        if (Instant.now().getEpochSecond() > expEpochSec) {
            return false;
        }
        // Fail-closed: 게시 철회(unpublish) 이력이 DB에서 적재되지 않은 상태(일시 DB 장애 등)에서는 videos/ 서명을 세대 0으로 우회 승인하지 않음 (v2.27)
        if ("videos".equals(category) && !ensureUnpublishedKeysHydrated()) {
            return false;
        }
        String expected = computeHmac(category, fileName, expEpochSec);
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                suppliedSig.trim().getBytes(StandardCharsets.UTF_8)
        );
    }

    /** DB 저장 전 /api/v1/files/... 경로에 붙은 서명 쿼리스트링(?exp=...&sig=...) 제거 */
    public static String stripSignatureQuery(String url) {
        if (url == null || url.isBlank()) {
            return url;
        }
        String trimmed = url.trim();
        if (!trimmed.startsWith(FILES_PREFIX)) {
            return trimmed;
        }
        int q = trimmed.indexOf('?');
        return q > 0 ? trimmed.substring(0, q) : trimmed;
    }

    public static boolean isBlockedInternalFile(String fileName) {
        return fileName != null && fileName.toLowerCase(java.util.Locale.ROOT).endsWith("-raw.mp4");
    }

    private String computeHmac(String category, String fileName, long expEpochSec) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(secretKey);
            int gen = resolveGeneration(category + "/" + fileName);
            String payload = DOMAIN_PREFIX + category + "/" + fileName + ":" + expEpochSec
                    + (gen > 0 ? ":g" + gen : "");
            byte[] digest = mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (Exception e) {
            throw new IllegalStateException("미디어 URL 서명 생성에 실패했습니다.", e);
        }
    }

    private int resolveGeneration(String normalizedKey) {
        if (!normalizedKey.startsWith("videos/")) {
            return 0;
        }
        ensureUnpublishedKeysHydrated();
        CachedGen cached = keyGenerations.get(normalizedKey);
        return cached == null ? 0 : cached.generation();
    }

    /**
     * 실제로 게시 철회(CANCELED & published_at IS NOT NULL) 이력이 있는 영상 키만 1회 일괄 적재합니다 (v2.24).
     * Double-checked locking으로 콜드스타트 동시 요청이 적재 완료 전 세대 0으로 우회 검증되는 경합을 차단합니다.
     */
    private boolean ensureUnpublishedKeysHydrated() {
        if (jdbcTemplate == null || hydratedUnpublishedKeys) {
            return true;
        }
        synchronized (hydrationLock) {
            if (hydratedUnpublishedKeys) {
                return true;
            }
            try {
                long now = System.currentTimeMillis();
                jdbcTemplate.query(
                        "SELECT vv.video_s3_key, COUNT(*) AS cnt "
                                + "FROM publications p "
                                + "JOIN video_versions vv ON vv.request_id = p.request_id "
                                + "WHERE p.status = 'CANCELED' AND p.published_at IS NOT NULL "
                                + "AND vv.video_s3_key IS NOT NULL AND vv.video_s3_key <> '' "
                                + "GROUP BY vv.video_s3_key",
                        rs -> {
                            String videoKey = rs.getString("video_s3_key");
                            int count = Math.max(0, rs.getInt("cnt"));
                            if (videoKey != null && !videoKey.isBlank() && count > 0) {
                                String norm = videoKey.trim().replaceFirst("^/+", "");
                                keyGenerations.merge(norm, new CachedGen(count, now),
                                        (a, b) -> new CachedGen(Math.max(a.generation(), b.generation()), now));
                                String thumbKey = norm.replaceFirst("(?i)\\.(mp4|webm)$", ".jpg");
                                if (!thumbKey.equals(norm)) {
                                    keyGenerations.merge(thumbKey, new CachedGen(count, now),
                                            (a, b) -> new CachedGen(Math.max(a.generation(), b.generation()), now));
                                }
                            }
                        });
                hydratedUnpublishedKeys = true;
                return true;
            } catch (Exception ignored) {
                // DB 조회 일시 실패 시 다음 요청에서 재시도 가능하도록 false 유지 (verify()는 fail-closed 처리)
                return false;
            }
        }
    }

    private int loadPersistedUnpublishCount(String normalizedKey) {
        if (jdbcTemplate == null || !normalizedKey.startsWith("videos/")) {
            return 0;
        }
        try {
            Integer count = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM publications p "
                            + "JOIN video_versions vv ON vv.request_id = p.request_id "
                            + "WHERE p.status = 'CANCELED' AND p.published_at IS NOT NULL "
                            + "AND (vv.video_s3_key = ? OR regexp_replace(vv.video_s3_key, '\\.(mp4|webm)$', '.jpg', 'i') = ?)",
                    Integer.class,
                    normalizedKey,
                    normalizedKey);
            return count == null ? 0 : Math.max(0, count);
        } catch (Exception ignored) {
            return 0;
        }
    }

    private record CachedGen(int generation, long touchedAtMs) {}
}
