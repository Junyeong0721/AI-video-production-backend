package kr.cnsu.shortsapi.storage.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import org.springframework.stereotype.Service;

/**
 * 비공개 사진 · 검수 중 영상 · 배포 영상의 HMAC-SHA256 만료 서명 URL 발급·검증 서비스 (v2.13).
 * - DB에는 기존 깔끔한 경로(/api/v1/files/{category}/{fileName})를 유지하고,
 *   API 응답 직렬화 시점에만 ?exp={epochSec}&sig={hmac} 서명을 부착합니다.
 * - URL이 외부로 유출되더라도 만료 시 자동 차단되며, 임의 조작·미서명 요청은 403으로 거부합니다.
 */
@Service
public class MediaUrlSigner {

    public static final long PORTAL_TTL_SECONDS = 1800L;   // 30분 (검수·스튜디오·사진)
    public static final long PUBLIC_TTL_SECONDS = 7200L;   // 2시간 (공개 배포 뷰어 /shorts/[id])
    public static final long DOWNLOAD_TTL_SECONDS = 600L;  // 10분 (MP4 다운로드 링크)

    private static final String DOMAIN_PREFIX = "cnsu-media-sign-v1:";
    private static final String FILES_PREFIX = "/api/v1/files/";
    private static final int MAX_GENERATION_ENTRIES = 2048;

    private final SecretKey secretKey;
    /** 긴급 게시 철회(unpublish) 시 키 세대(generation)를 올려 기존 서명 URL을 즉시 무효화하면서 이후 포털/재게시 서명은 정상 허용 */
    private final Map<String, Integer> keyGenerations = new ConcurrentHashMap<>();

    public MediaUrlSigner(SecretKey jwtSecretKey) {
        this.secretKey = jwtSecretKey;
    }

    /** 긴급 게시 철회 시 해당 스토리지 키의 서명 세대를 증가시켜 기발급 URL을 즉시 무효화합니다. */
    public void revokeMediaKey(String storageKey) {
        if (storageKey == null || storageKey.isBlank()) {
            return;
        }
        String normalized = storageKey.trim().replaceFirst("^/+", "");
        if (keyGenerations.size() >= MAX_GENERATION_ENTRIES && !keyGenerations.containsKey(normalized)) {
            keyGenerations.clear();
        }
        keyGenerations.merge(normalized, 1, Integer::sum);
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
        if (fileName.contains("/") || fileName.contains("..") || isBlockedInternalFile(fileName)) {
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
            int gen = keyGenerations.getOrDefault(category + "/" + fileName, 0);
            String payload = DOMAIN_PREFIX + category + "/" + fileName + ":" + expEpochSec
                    + (gen > 0 ? ":g" + gen : "");
            byte[] digest = mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (Exception e) {
            throw new IllegalStateException("미디어 URL 서명 생성에 실패했습니다.", e);
        }
    }
}
