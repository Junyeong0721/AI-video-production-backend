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
 *
 * <p><b>역할 및 연결 구성요소:</b>
 * <ul>
 *   <li><b>발급 측:</b> {@link kr.cnsu.shortsapi.storage.controller.UploadController#presign},
 *       {@code ContentRequestService}, {@code PublishService}가 API 응답 DTO를 조립하는 시점에만
 *       {@code ?exp={epochSec}&sig={hmac}} 쿼리를 부착합니다. DB에는 깔끔한 상대 경로({@code /api/v1/files/...})만 저장합니다.</li>
 *   <li><b>검증 측:</b> {@link kr.cnsu.shortsapi.storage.controller.UploadController#serveFile}가
 *       디스크를 열기 전에 {@link #verify}를 호출해 만료·위변조·긴급 게시 철회 여부를 판정합니다.</li>
 *   <li><b>즉시 철회(Revocation):</b> 긴급 게시 철회(unpublish) 시 {@link #revokeMediaKey}로
 *       해당 영상·썸네일 키의 세대(generation)를 증가시켜 기존 2시간 만료 URL을 즉시 무효화합니다.
 *       세대 이력은 {@code publications} 테이블({@code CANCELED & published_at IS NOT NULL})에서 영속 복원되므로
 *       서버를 재기동해도 철회된 링크가 다시 살아나지 않습니다.</li>
 * </ul>
 */
@Service
public class MediaUrlSigner {

    // ==========================================================================
    // 1. TTL 상수 · 도메인 분리 상수 · 상태 필드
    // ==========================================================================

    /** 포털 내부(검수실·스튜디오·사진 미리보기) 서명 유효 기간: 30분 */
    public static final long PORTAL_TTL_SECONDS = 1800L;   // 30분 (검수·스튜디오·사진)
    /** 공개 배포 뷰어({@code /shorts/[id]}) 스트리밍 서명 유효 기간: 2시간 */
    public static final long PUBLIC_TTL_SECONDS = 7200L;   // 2시간 (공개 배포 뷰어 /shorts/[id])
    /** MP4 단건 다운로드 링크 유효 기간: 10분 */
    public static final long DOWNLOAD_TTL_SECONDS = 600L;  // 10분 (MP4 다운로드 링크)

    /** JWT 등 동일 비밀키를 쓰는 타 기능과의 HMAC 서명 혼용(Cross-protocol attack)을 막는 도메인 접두사 */
    private static final String DOMAIN_PREFIX = "cnsu-media-sign-v1:";
    private static final String FILES_PREFIX = "/api/v1/files/";
    private static final Pattern SAFE_FILENAME_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,120}$");

    private final SecretKey secretKey;
    @Nullable
    private final JdbcTemplate jdbcTemplate;
    /**
     * 긴급 게시 철회(unpublish)된 실제 키의 세대(generation)만 메모리에 유지합니다.
     * 존재하지 않는 임의 키까지 캐싱하거나 건마다 DB를 조회하지 않으므로
     * 미존재 키 대량 요청에 의한 DB 증폭 및 메모리 캐시 오염 DoS를 원천 차단합니다 (v2.24).
     */
    private final Map<String, CachedGen> keyGenerations = new ConcurrentHashMap<>();
    private final Object hydrationLock = new Object();
    private volatile boolean hydratedUnpublishedKeys = false;

    @Autowired
    public MediaUrlSigner(SecretKey jwtSecretKey, @Nullable JdbcTemplate jdbcTemplate) {
        this.secretKey = jwtSecretKey;
        this.jdbcTemplate = jdbcTemplate;
    }

    /** 단위 테스트용 DB 미연동 생성자 (메모리 세대 관리만 동작) */
    public MediaUrlSigner(SecretKey jwtSecretKey) {
        this(jwtSecretKey, null);
    }

    // ==========================================================================
    // 2. 긴급 게시 철회(Revocation) 및 서명 URL 발급
    // ==========================================================================

    /**
     * 긴급 게시 철회 커밋 직후 해당 스토리지 키의 서명 세대(generation)를 단조 증가시켜 기발급 URL을 즉시 무효화합니다.
     *
     * <p>DB에 영속화된 철회 횟수({@code persisted})와 메모리 세대({@code prevGen}) 중 더 큰 값을 반영해
     * 다중 철회나 재기동 직후에도 세대가 역행하지 않도록 보장합니다.
     */
    public void revokeMediaKey(String storageKey) {
        if (storageKey == null || storageKey.isBlank()) {
            return;
        }
        String normalized = storageKey.trim().replaceFirst("^/+", "");
        // 콜드스타트 직후 철회 호출 시에도 기존 DB 철회 이력을 먼저 적재해 세대 역행 방지
        ensureUnpublishedKeysHydrated();
        long now = System.currentTimeMillis();
        int persisted = loadPersistedUnpublishCount(normalized);
        keyGenerations.compute(normalized, (k, prev) -> {
            int prevGen = prev == null ? 0 : prev.generation();
            // 재배포 → 2차 철회 시에도 반드시 세대가 최소 +1 단조 증가해 직전 2시간 서명 URL을 즉시 무효화
            int nextGen = Math.max(prevGen + 1, persisted);
            return new CachedGen(nextGen, now);
        });
    }

    /**
     * {@code /api/v1/files/{category}/{fileName}} 상대 경로에만 만료 서명을 부착합니다.
     * 외부 URL(http/https 포함 임의 도메인), {@code /samples/} 정적 경로, 내부 마스터({@code *-raw.mp4}),
     * null/blank는 서명하지 않고 안전하게 원문 그대로 반환합니다.
     */
    public String signUrl(String rawUrl, long ttlSeconds) {
        return signUrl(rawUrl, null, ttlSeconds);
    }

    /**
     * 지정된 카테고리({@code "photos"} 또는 {@code "videos"})와 일치하는
     * {@code /api/v1/files/{category}/{fileName}} 경로에만 만료 서명을 부착합니다.
     *
     * <p><b>보안 의도 (QA Round 11 P0-1):</b>
     * <ul>
     *   <li>{@code expectedCategory} 검증: 사진 입력 필드에 타인의 영상 경로를 끼워 넣어 서명을 받아내는
     *       "서명 오라클(Signing Oracle)" 공격을 차단합니다.</li>
     *   <li>{@link #isBlockedInternalFile}: 워터마크가 없는 내부 클린 마스터({@code *-raw.mp4})에는
     *       어떤 경로로도 서명을 발급하지 않습니다.</li>
     *   <li>최소 TTL을 30초로 보정해 네트워크 지연으로 인한 즉시 만료를 방지합니다.</li>
     * </ul>
     */
    public String signUrl(String rawUrl, String expectedCategory, long ttlSeconds) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return rawUrl;
        }
        // 이미 서명이 붙어 들어온 URL이 재서명될 때 쿼리가 중복 누적되지 않도록 먼저 기존 쿼리 제거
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
        // Fail-closed: 일시 DB 장애로 videos/ 철회 세대 적재에 실패한 상태에서 세대 0 URL을 오발급하지 않음
        if ("videos".equals(category) && !ensureUnpublishedKeysHydrated()) {
            return clean;
        }
        long exp = Instant.now().getEpochSecond() + Math.max(30L, ttlSeconds);
        String sig = computeHmac(category, fileName, exp);
        return clean + "?exp=" + exp + "&sig=" + sig;
    }

    // ==========================================================================
    // 3. 서명 검증 및 URL 정규화 유틸리티
    // ==========================================================================

    /**
     * 미디어 접근 URL의 만료 시각({@code exp})과 HMAC-SHA256 서명({@code sig})을 검증합니다.
     *
     * <p><b>보안 핵심:</b>
     * <ul>
     *   <li>내부 클린 마스터({@code *-raw.mp4})는 서명 유무와 무관하게 무조건 거부합니다.</li>
     *   <li>{@code videos/} 요청 시 게시 철회 이력 적재({@link #ensureUnpublishedKeysHydrated})에 실패하면
     *       세대 0으로 잘못 통과시키지 않고 Fail-Closed({@code false})로 차단합니다.</li>
     *   <li>문자열 {@code equals()} 대신 상수시간 비교({@link MessageDigest#isEqual})를 사용해
     *       타이밍 사이드채널 공격을 방지합니다.</li>
     * </ul>
     */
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

    /** DB 저장 전 {@code /api/v1/files/...} 경로에 붙은 서명 쿼리스트링({@code ?exp=...&sig=...})을 제거합니다. */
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
     * {@code *-raw.mp4}는 자막 교정·재합성용 워터마크 미부착 클린 마스터이므로 절대 외부 서명·서빙 대상이 될 수 없습니다.
     */
    public static boolean isBlockedInternalFile(String fileName) {
        return fileName != null && fileName.toLowerCase(java.util.Locale.ROOT).endsWith("-raw.mp4");
    }

    // ==========================================================================
    // 4. HMAC 연산 및 게시 철회 세대(Generation) 영속 동기화
    // ==========================================================================

    /**
     * {@code "cnsu-media-sign-v1:{category}/{fileName}:{exp}[:g{gen}]"} 페이로드의
     * HMAC-SHA256 다이제스트를 URL-safe Base64(패딩 없음)로 계산합니다.
     */
    private String computeHmac(String category, String fileName, long expEpochSec) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(secretKey);
            int gen = resolveGeneration(category + "/" + fileName);
            // 세대 0(미철회)은 접미사 없이 서명하고, 철회 이력이 1회 이상이면 ":g{gen}"을 포함시켜 이전 세대 서명을 자동 무효화
            String payload = DOMAIN_PREFIX + category + "/" + fileName + ":" + expEpochSec
                    + (gen > 0 ? ":g" + gen : "");
            byte[] digest = mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (Exception e) {
            throw new IllegalStateException("미디어 URL 서명 생성에 실패했습니다.", e);
        }
    }

    /** 영상 카테고리({@code videos/})의 현재 철회 세대(generation)를 조회합니다 (사진은 철회 대상 아님 → 0). */
    private int resolveGeneration(String normalizedKey) {
        if (!normalizedKey.startsWith("videos/")) {
            return 0;
        }
        ensureUnpublishedKeysHydrated();
        CachedGen cached = keyGenerations.get(normalizedKey);
        return cached == null ? 0 : cached.generation();
    }

    /**
     * 실제로 게시 철회({@code CANCELED & published_at IS NOT NULL}) 이력이 있는 영상·썸네일 키만
     * 기동 후 최초 1회 DB에서 일괄 적재합니다 (v2.24).
     *
     * <p>Double-checked locking({@code volatile hydratedUnpublishedKeys} + {@code synchronized hydrationLock})으로
     * 콜드스타트 직후 동시 요청들이 적재 완료 전에 세대 0으로 우회 검증되는 경합을 차단합니다.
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
                                // 영상 본체와 쌍을 이루는 자동 추출 썸네일(.jpg) 서명도 동일 세대로 함께 철회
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

    /** 단일 영상/썸네일 키의 DB 영속 게시 철회 건수를 조회합니다 ({@link #revokeMediaKey} 동기화용). */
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

    /** 메모리 캐시 항목: 철회 세대 번호와 마지막 갱신 시각(ms) */
    private record CachedGen(int generation, long touchedAtMs) {}
}
