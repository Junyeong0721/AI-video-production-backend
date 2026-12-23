package kr.cnsu.shortsapi.storage.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.Locale;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 비공개 사진 · 검수 중 영상 · 완성 영상 다운로드의 HMAC-SHA256 만료 서명 URL 발급·검증 서비스.
 *
 * <p>내부 전용 MP4 다운로드 포털 전환에 따라 불필요한 {@code publications} 테이블 콜드스타트 조회와
 * 외부 공유 철회 세대 로직을 제거하고, 순수 무상태(stateless) HMAC-SHA256 서명 검증으로 단순화했습니다.
 */
@Service
public class MediaUrlSigner {

    /** 포털 내부(검수실·스튜디오·사진 미리보기) 서명 유효 기간: 30분 */
    public static final long PORTAL_TTL_SECONDS = 1800L;
    /** MP4 단건 다운로드 링크 유효 기간: 10분 */
    public static final long DOWNLOAD_TTL_SECONDS = 600L;

    /** JWT 등 동일 비밀키를 쓰는 타 기능과의 HMAC 서명 혼용(Cross-protocol attack)을 막는 도메인 접두사 */
    private static final String DOMAIN_PREFIX = "cnsu-media-sign-v1:";
    private static final String FILES_PREFIX = "/api/v1/files/";
    private static final Pattern SAFE_FILENAME_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,120}$");

    private final SecretKey secretKey;

    @Autowired
    public MediaUrlSigner(SecretKey jwtSecretKey) {
        this.secretKey = jwtSecretKey;
    }

    /**
     * {@code /api/v1/files/{category}/{fileName}} 상대 경로에만 만료 서명을 부착합니다.
     * 외부 URL, {@code /samples/} 정적 경로, 내부 클린 마스터({@code *-raw.mp4}, {@code *-matte.mp4}), null/blank는 원문 반환.
     */
    public String signUrl(String rawUrl, long ttlSeconds) {
        return signUrl(rawUrl, null, ttlSeconds);
    }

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

    /** 미디어 접근 URL의 만료 시각({@code exp})과 HMAC-SHA256 서명({@code sig})을 상수시간 비교로 검증합니다. */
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

    /** DB 저장 전 {@code /api/v1/files/...} 경로에 붙은 서명 쿼리스트링을 제거합니다. */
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

    /**
     * 외부 노출이 금지된 내부 전용 파일인지 판별합니다.
     * {@code *-raw.mp4}(워터마크 미부착 클린 마스터) 및 {@code *-matte.mp4}(인물 알파 매트)는 외부 서빙을 차단합니다.
     */
    public static boolean isBlockedInternalFile(String fileName) {
        if (fileName == null) {
            return false;
        }
        String lower = fileName.toLowerCase(Locale.ROOT);
        return lower.endsWith("-raw.mp4") || lower.endsWith("-matte.mp4");
    }

    private String computeHmac(String category, String fileName, long expEpochSec) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(secretKey);
            String payload = DOMAIN_PREFIX + category + "/" + fileName + ":" + expEpochSec;
            byte[] digest = mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (Exception e) {
            throw new IllegalStateException("미디어 URL 서명 생성에 실패했습니다.", e);
        }
    }
}
