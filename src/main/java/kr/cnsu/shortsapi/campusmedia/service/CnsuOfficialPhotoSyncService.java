package kr.cnsu.shortsapi.campusmedia.service;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import kr.cnsu.shortsapi.ai.adapter.BoundedHttpReader;
import kr.cnsu.shortsapi.campusmedia.dto.CampusMediaSyncRequestDto;
import kr.cnsu.shortsapi.campusmedia.dto.CampusMediaSyncResultDto;
import kr.cnsu.shortsapi.storage.service.ImageMetadataStripper;
import kr.cnsu.shortsapi.storage.service.MediaStorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 충남도립대학교 공식 홈페이지({@code www.cnsu.ac.kr}) 전용 공식 사진 수집·정제·동기화 서비스 (v2.0).
 *
 * <h3>보안·정확도 4대 불변 규칙</h3>
 * <ol>
 *   <li><b>단일 도메인 화이트리스트 강제</b>: {@code https://www.cnsu.ac.kr} 이외의 호스트·리다이렉트·서브도메인은
 *       네트워크 요청 전 단계에서 100% 차단합니다.</li>
 *   <li><b>타 대학(충남대학교 {@code cnu.ac.kr}) 오염 원천 차단</b>: URL·제목·본문에 {@code cnu.ac.kr}이나
 *       "충남대"(충남도립대 제외), "유성캠퍼스", "궁동", "백마", "정심화"가 포함되면 즉시 폐기합니다.</li>
 *   <li><b>GET 전용 &amp; 원본 우선</b>: 충남도립대 CMS의 {@code /board-image/}·{@code /thumbnail/}은 HEAD 요청 시
 *       HTTP 400을 반환하므로 항상 {@code GET}만 사용하며, 고화질 {@code /board-attachment/{id}/{hash}.do} 원본을 최우선 확보합니다.</li>
 *   <li><b>화질·비율·EXIF 회전 자동 정제</b>: {@link ImageMetadataStripper}로 GPS 제거 + 스마트폰 EXIF 회전을 자동 보정한 뒤,
 *       저해상도(&lt;720px)와 세로 포스터(h/w &gt; 1.45)를 자동 탈락시키고 1920px sRGB JPEG + 480px 썸네일로 경량 저장합니다.</li>
 * </ol>
 */
@Service
public class CnsuOfficialPhotoSyncService {

    private static final Logger log = LoggerFactory.getLogger(CnsuOfficialPhotoSyncService.class);

    public static final String ALLOWED_HOST = "www.cnsu.ac.kr";
    private static final String BASE_ORIGIN = "https://" + ALLOWED_HOST;
    private static final long MAX_HTML_BYTES = 4L * 1024 * 1024;
    private static final long MAX_IMAGE_BYTES = 28L * 1024 * 1024;
    private static final int MIN_WIDTH_PX = 720;
    private static final int MIN_HEIGHT_PX = 420;
    private static final double MAX_PORTRAIT_RATIO = 1.45;
    private static final int MAX_MAIN_EDGE_PX = 1920;
    private static final int MAX_THUMB_EDGE_PX = 480;

    /** 충남대학교(CNU) 혼입 방지용 정규식: "충남도립대"가 아닌 "충남대(학교)" 및 대전 유성구 캠퍼스 고유명사 차단. */
    private static final Pattern CNU_CONTAMINATION_PATTERN = Pattern.compile(
            "(?i)(cnu\\.ac\\.kr|충남대(?!도립)|충남대학교|유성캠퍼스|궁동\\s*캠퍼스|백마홀|정심화국제문화회관|정심화홀)");

    /** 현수막·단체식·포스터·안내문 등 영상 참조 시 텍스트 왜곡 위험이 높은 게시글 제목 키워드 */
    private static final Pattern BANNER_RISK_PATTERN = Pattern.compile(
            "(현수막|포스터|안내문|공고|모집요강|협약식|MOU|업무협약|개강식|입학식|수료식|시상식|발대식|위촉식|간담회|단체사진|기념촬영|플랜카드)");

    /** 공식 포토갤러리 게시글 상세 링크 패턴 (예: /univ/promotion/photo-gallery/2026-00776.do) */
    private static final Pattern GALLERY_POST_LINK_PATTERN = Pattern.compile(
            "/univ/promotion/photo-gallery/([0-9A-Za-z-]+)\\.do");
    /** 학과 앨범 게시글 상세 링크 패턴 (예: /dept/computer/album/2026-00590.do) */
    private static final Pattern DEPT_POST_LINK_PATTERN = Pattern.compile(
            "/dept/([a-z0-9-]+)/album/([0-9A-Za-z-]+)\\.do");
    /** CMS 고화질 첨부파일 원본 및 본문 이미지 패턴 (예: /board-attachment/2026-00590/HASH.do) */
    private static final Pattern BOARD_ATTACHMENT_PATTERN = Pattern.compile(
            "(/board-attachment/[0-9A-Za-z-]+/[A-Za-z0-9_-]+\\.do)");
    private static final Pattern BOARD_IMAGE_PATTERN = Pattern.compile(
            "(/board-image/[0-9A-Za-z-]+/[A-Za-z0-9_-]+\\.do)");
    /** 페이지 제목(<h1>, <h2>, .board-view-title, <title>) 추출 */
    private static final Pattern VIEW_TITLE_PATTERN = Pattern.compile(
            "(?is)<(?:h[1-4]|div|p|td|th)[^>]*class=[\"'][^\"']*(?:subject|title|tit|view-tit|board-tit)[^\"']*[\"'][^>]*>(.*?)</(?:h[1-4]|div|p|td|th)>");
    private static final Pattern HTML_TITLE_PATTERN = Pattern.compile("(?is)<title>(.*?)</title>");
    private static final Pattern HTML_TAG_PATTERN = Pattern.compile("(?s)<[^>]+>");

    /** 충남도립대학교 공식 14개 학과 레지스트리 (실측 검증된 cnsu.ac.kr/dept/{slug}/album.do 기준). */
    public record OfficialDepartment(String slug, String name, String defaultSceneTag) {}

    public static final List<OfficialDepartment> OFFICIAL_DEPARTMENTS = List.of(
            new OfficialDepartment("computer", "컴퓨터공학과", "CLASSROOM_LAB"),
            new OfficialDepartment("construction", "건설안전방재학과", "CLASSROOM_LAB"),
            new OfficialDepartment("environment", "환경에너지학과", "CLASSROOM_LAB"),
            new OfficialDepartment("firefighting", "소방안전관리학과", "CLASSROOM_LAB"),
            new OfficialDepartment("electrical-and-electronic-engineering", "전기전자공학과", "CLASSROOM_LAB"),
            new OfficialDepartment("architecture-and-interior-design", "건축인테리어학과", "CLASSROOM_LAB"),
            new OfficialDepartment("science-and-technology", "스마트기술융합학과", "CLASSROOM_LAB"),
            new OfficialDepartment("administration-day-and-night", "자치행정학과", "CLASSROOM_LAB"),
            new OfficialDepartment("police", "경찰행정학과", "CLASSROOM_LAB"),
            new OfficialDepartment("land", "토지행정학과", "CLASSROOM_LAB"),
            new OfficialDepartment("hotel", "호텔조리제빵학과", "CLASSROOM_LAB"),
            new OfficialDepartment("beauty", "뷰티코디네이션학과", "CLASSROOM_LAB"),
            new OfficialDepartment("occupational-therapy", "작업치료학과", "CLASSROOM_LAB"),
            new OfficialDepartment("smart-agriculture-and-life-sciences", "스마트농업학과", "CLASSROOM_LAB")
    );

    /** 공식 캠퍼스맵 7개 건물 정적 고화질 사진 목록 (/univ/about/location/map.do 실측 검증). */
    private static final List<StaticOfficialPhoto> CAMPUS_MAP_BUILDINGS = List.of(
            new StaticOfficialPhoto("cnsu-map-main-hall", "/images/sub/s0134_img2.jpg", "/univ/about/location/map.do",
                    "충남도립대학교 본관 (대학본부)", "충남도립대학교 대학본부 본관 정면과 캠퍼스 광장 공식 전경", "CAMPUS_AERIAL", "CAMPUS_MAP"),
            new StaticOfficialPhoto("cnsu-map-yeji-hall", "/images/sub/s0134_img3.jpg", "/univ/about/location/map.do",
                    "충남도립대학교 예지관 (공학·실습동)", "컴퓨터공학과·공학계열 실습실이 위치한 예지관 외관", "FACILITY", "CAMPUS_MAP"),
            new StaticOfficialPhoto("cnsu-map-jinri-hall", "/images/sub/s0134_img4.jpg", "/univ/about/location/map.do",
                    "충남도립대학교 진리관 (강의·행정동)", "자치행정·경찰행정 등 인문사회계열 강의동 진리관 전경", "FACILITY", "CAMPUS_MAP"),
            new StaticOfficialPhoto("cnsu-map-changui-hall", "/images/sub/s0134_img5.jpg", "/univ/about/location/map.do",
                    "충남도립대학교 창의관 (전공실습동)", "호텔조리·뷰티·작업치료 등 전공 실습실이 모인 창의관 외관", "FACILITY", "CAMPUS_MAP"),
            new StaticOfficialPhoto("cnsu-map-haeoreum-hall", "/images/sub/s0134_img6.jpg", "/univ/about/location/map.do",
                    "충남도립대학교 해오름관 (다목적 강당·체육관)", "대학 행사·체육·공연이 열리는 해오름관 외관", "FACILITY", "CAMPUS_MAP"),
            new StaticOfficialPhoto("cnsu-map-library", "/images/sub/s0134_img7.jpg", "/univ/about/location/map.do",
                    "충남도립대학교 학술정보관 (도서관)", "조용한 열람실과 스터디 공간을 갖춘 충남도립대학교 도서관", "FACILITY", "CAMPUS_MAP"),
            new StaticOfficialPhoto("cnsu-map-student-hall", "/images/sub/s0134_img8.jpg", "/univ/about/location/map.do",
                    "충남도립대학교 학생회관 (복지·편의시설)", "학생 식당·카페·동아리방이 자리한 학생회관 외관", "FACILITY", "CAMPUS_MAP")
    );

    /** 공식 기숙사(열정관·청춘관) 시설 사진 목록. */
    private static final List<StaticOfficialPhoto> DORM_PHOTOS = List.of(
            new StaticOfficialPhoto("cnsu-dorm-passion-1", "/images/sub/s0515_img1.jpg", "/univ/unilife/facilities/livng/passion-hall.do",
                    "신축 학생생활관 열정관 외관", "쾌적한 신축 충남도립대학교 학생생활관 열정관 전경", "FACILITY", "DORM"),
            new StaticOfficialPhoto("cnsu-dorm-passion-2", "/images/sub/s0515_img2.jpg", "/univ/unilife/facilities/livng/passion-hall.do",
                    "학생생활관 열정관 생활 공간", "현대식 인테리어와 편의시설을 갖춘 열정관 기숙사 내부", "FACILITY", "DORM"),
            new StaticOfficialPhoto("cnsu-dorm-youth-1", "/images/sub/s0516_img1.jpg", "/univ/unilife/facilities/livng/youth-hall.do",
                    "학생생활관 청춘관 전경", "충남도립대학교 학생생활관 청춘관 공식 사진", "FACILITY", "DORM")
    );

    private record StaticOfficialPhoto(
            String id,
            String imagePath,
            String sourcePagePath,
            String title,
            String description,
            String sceneTag,
            String sourceType
    ) {}

    private final JdbcTemplate jdbcTemplate;
    private final MediaStorageService storageService;
    private final HttpClient httpClient;

    public CnsuOfficialPhotoSyncService(JdbcTemplate jdbcTemplate, MediaStorageService storageService) {
        this.jdbcTemplate = jdbcTemplate;
        this.storageService = storageService;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    /**
     * 관리자 요청에 따라 {@code www.cnsu.ac.kr}의 학교 전체 화보·건물·기숙사 및 14개 학과 앨범을 동기화합니다.
     */
    public CampusMediaSyncResultDto syncOfficialPhotos(CampusMediaSyncRequestDto req) {
        Set<String> scopes = new LinkedHashSet<>();
        if (req != null && req.scopes() != null && !req.scopes().isEmpty()) {
            for (String s : req.scopes()) {
                if (s != null && !s.isBlank()) {
                    scopes.add(s.trim().toUpperCase(Locale.ROOT));
                }
            }
        } else {
            scopes.add("UNIVERSITY");
            scopes.add("DEPARTMENT");
        }
        String targetDeptSlug = (req == null || req.deptSlug() == null || req.deptSlug().isBlank())
                ? null : req.deptSlug().trim().toLowerCase(Locale.ROOT);
        int maxPostsPerDept = req == null || req.maxPostsPerDept() == null
                ? 6 : Math.max(1, Math.min(25, req.maxPostsPerDept()));
        int maxGalleryPages = req == null || req.maxGalleryPages() == null
                ? 3 : Math.max(1, Math.min(5, req.maxGalleryPages()));

        SyncCounters counters = new SyncCounters();
        List<String> syncedDepts = new ArrayList<>();

        if (scopes.contains("UNIVERSITY") && targetDeptSlug == null) {
            syncStaticList(CAMPUS_MAP_BUILDINGS, counters);
            syncStaticList(DORM_PHOTOS, counters);
            syncUniversityPhotoGallery(maxGalleryPages, counters);
        }

        if (scopes.contains("DEPARTMENT")) {
            for (OfficialDepartment dept : OFFICIAL_DEPARTMENTS) {
                if (targetDeptSlug != null && !targetDeptSlug.equals(dept.slug())) {
                    continue;
                }
                syncDepartmentAlbum(dept, maxPostsPerDept, counters);
                syncedDepts.add(dept.name());
            }
        }

        String summary = String.format(
                "충남도립대 공식 사진 동기화 완료: 신규 %d건 · 갱신 %d건 · 저화질/포스터 제외 %d건 · 외부/타대학 차단 %d건 · 오류 %d건",
                counters.imported, counters.updated, counters.skippedLowResOrPoster,
                counters.rejectedExternalOrCnu, counters.failed);
        log.info(summary);
        return new CampusMediaSyncResultDto(
                counters.imported,
                counters.updated,
                counters.skippedLowResOrPoster,
                counters.rejectedExternalOrCnu,
                counters.failed,
                syncedDepts,
                summary
        );
    }

    private void syncStaticList(List<StaticOfficialPhoto> photos, SyncCounters counters) {
        for (StaticOfficialPhoto p : photos) {
            String fullImageUrl = BASE_ORIGIN + p.imagePath();
            String fullPageUrl = BASE_ORIGIN + p.sourcePagePath();
            ingestSingleOfficialImage(
                    p.id(), "UNIVERSITY", null, "학교 전체",
                    p.title(), p.description(), p.sceneTag(),
                    fullImageUrl, fullPageUrl, p.sourceType(), 88, counters);
        }
    }

    private void syncUniversityPhotoGallery(int maxPages, SyncCounters counters) {
        Set<String> postIds = new LinkedHashSet<>();
        for (int page = 1; page <= maxPages; page++) {
            String listUrl = BASE_ORIGIN + "/univ/promotion/photo-gallery.do?page=" + page;
            String html = fetchWhitelistedText(listUrl, counters);
            if (html == null) {
                continue;
            }
            Matcher m = GALLERY_POST_LINK_PATTERN.matcher(html);
            while (m.find()) {
                postIds.add(m.group(1));
            }
        }
        int processedPosts = 0;
        for (String postId : postIds) {
            if (processedPosts >= maxPages * 12) {
                break;
            }
            processedPosts++;
            String postUrl = BASE_ORIGIN + "/univ/promotion/photo-gallery/" + postId + ".do";
            String html = fetchWhitelistedText(postUrl, counters);
            if (html == null) {
                continue;
            }
            String title = extractPageTitle(html, "충남도립대학교 공식 홍보 화보 #" + postId);
            if (isContaminatedWithCnu(postUrl, title)) {
                counters.rejectedExternalOrCnu++;
                continue;
            }
            List<String> imgPaths = extractPreferredBoardImagePaths(html, 3);
            if (imgPaths.isEmpty()) {
                continue;
            }
            OfficialDepartment matchedDept = inferDepartmentFromTitle(title);
            String scope = matchedDept != null ? "DEPARTMENT" : "UNIVERSITY";
            String deptSlug = matchedDept != null ? matchedDept.slug() : null;
            String deptName = matchedDept != null ? matchedDept.name() : "학교 전체";
            String sceneTag = inferSceneTag(title, matchedDept != null ? matchedDept.defaultSceneTag() : "CAMPUS_AERIAL");
            int idx = 0;
            for (String imgPath : imgPaths) {
                idx++;
                String fullUrl = BASE_ORIGIN + imgPath;
                String id = "cnsu-dslr-" + postId + "-" + idx;
                String desc = (matchedDept != null ? matchedDept.name() + " " : "충남도립대학교 ")
                        + "공식 DSLR 화보 — " + title;
                ingestSingleOfficialImage(
                        id, scope, deptSlug, deptName,
                        idx == 1 ? title : title + " (" + idx + ")",
                        desc, sceneTag, fullUrl, postUrl, "OFFICIAL_DSLR", 92, counters);
            }
        }
    }

    private void syncDepartmentAlbum(OfficialDepartment dept, int maxPosts, SyncCounters counters) {
        Set<String> postIds = new LinkedHashSet<>();
        for (int page = 1; page <= 2 && postIds.size() < maxPosts; page++) {
            String listUrl = BASE_ORIGIN + "/dept/" + dept.slug() + "/album.do?page=" + page;
            String html = fetchWhitelistedText(listUrl, counters);
            if (html == null) {
                break;
            }
            Matcher m = DEPT_POST_LINK_PATTERN.matcher(html);
            while (m.find() && postIds.size() < maxPosts) {
                if (dept.slug().equalsIgnoreCase(m.group(1))) {
                    postIds.add(m.group(2));
                }
            }
        }
        for (String postId : postIds) {
            String postUrl = BASE_ORIGIN + "/dept/" + dept.slug() + "/album/" + postId + ".do";
            String html = fetchWhitelistedText(postUrl, counters);
            if (html == null) {
                continue;
            }
            String title = extractPageTitle(html, dept.name() + " 활동 앨범 #" + postId);
            if (isContaminatedWithCnu(postUrl, title)) {
                counters.rejectedExternalOrCnu++;
                continue;
            }
            List<String> imgPaths = extractPreferredBoardImagePaths(html, 2);
            int idx = 0;
            for (String imgPath : imgPaths) {
                idx++;
                String fullUrl = BASE_ORIGIN + imgPath;
                String id = "cnsu-dept-" + shortSlug(dept.slug()) + "-" + postId + "-" + idx;
                String sceneTag = inferSceneTag(title, dept.defaultSceneTag());
                String desc = dept.name() + " 공식 학과 앨범 현장 사진 — " + title;
                ingestSingleOfficialImage(
                        id, "DEPARTMENT", dept.slug(), dept.name(),
                        idx == 1 ? title : title + " (" + idx + ")",
                        desc, sceneTag, fullUrl, postUrl, "DEPT_ALBUM", 76, counters);
            }
        }
    }

    private void ingestSingleOfficialImage(
            String id,
            String scope,
            String deptSlug,
            String deptName,
            String title,
            String description,
            String sceneTag,
            String sourceImageUrl,
            String sourcePageUrl,
            String sourceType,
            int baseQualityScore,
            SyncCounters counters
    ) {
        if (!isAllowedCnsuUrl(sourceImageUrl) || isContaminatedWithCnu(sourceImageUrl, sourcePageUrl, title, description)) {
            counters.rejectedExternalOrCnu++;
            return;
        }
        try {
            byte[] rawBytes = fetchWhitelistedBytes(sourceImageUrl, MAX_IMAGE_BYTES, counters);
            if (rawBytes == null || rawBytes.length < 4096) {
                counters.failed++;
                return;
            }
            // EXIF 회전 자동 보정 + GPS 제거 + 이미지 폭탄 방어
            String detectedMime = (rawBytes[0] == (byte) 0x89 && rawBytes[1] == 'P') ? "image/png" : "image/jpeg";
            byte[] cleanBytes = ImageMetadataStripper.strip(rawBytes, detectedMime);
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(cleanBytes));
            if (img == null) {
                counters.skippedLowResOrPoster++;
                return;
            }
            int w = img.getWidth();
            int h = img.getHeight();
            double ratioHToW = w > 0 ? ((double) h / w) : 99.0;
            if (w < MIN_WIDTH_PX || h < MIN_HEIGHT_PX || ratioHToW > MAX_PORTRAIT_RATIO) {
                counters.skippedLowResOrPoster++;
                return;
            }

            BufferedImage mainImg = resizeIfLarger(img, MAX_MAIN_EDGE_PX);
            BufferedImage thumbImg = resizeIfLarger(img, MAX_THUMB_EDGE_PX);
            byte[] mainJpeg = encodeJpeg(mainImg, 0.90f);
            byte[] thumbJpeg = encodeJpeg(thumbImg, 0.82f);

            String storageKey = "campus-official/" + id + ".jpg";
            String thumbKey = "campus-official/thumbs/" + id + ".jpg";
            storageService.storeBytes(storageKey, mainJpeg);
            storageService.storeBytes(thumbKey, thumbJpeg);

            boolean hasBanner = BANNER_RISK_PATTERN.matcher(title == null ? "" : title).find();
            int score = Math.min(99, Math.max(40, baseQualityScore
                    + (w >= 1600 ? 6 : 0)
                    + (w > h ? 3 : -4)
                    - (hasBanner ? 18 : 0)));
            boolean cleanRecommended = !hasBanner && score >= 75;
            String sha256 = sha256Hex(mainJpeg);

            Integer existing = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM campus_media_assets WHERE id = ? OR source_image_url = ?",
                    Integer.class, id, sourceImageUrl);
            if (existing != null && existing > 0) {
                jdbcTemplate.update(
                        "UPDATE campus_media_assets SET scope = ?, dept_slug = ?, dept_name = ?, "
                                + "title = ?, description = ?, scene_tag = ?, storage_key = ?, thumb_storage_key = ?, "
                                + "source_page_url = ?, width = ?, height = ?, file_size_bytes = ?, "
                                + "quality_score = ?, clean_recommended = ?, has_banner_text = ?, "
                                + "source_type = ?, sha256 = ?, synced_at = NOW() "
                                + "WHERE id = ? OR source_image_url = ?",
                        scope, deptSlug, deptName,
                        truncate(title, 200), truncate(description, 500), sceneTag, storageKey, thumbKey,
                        sourcePageUrl, mainImg.getWidth(), mainImg.getHeight(), (long) mainJpeg.length,
                        score, cleanRecommended, hasBanner, sourceType, sha256,
                        id, sourceImageUrl);
                counters.updated++;
            } else {
                jdbcTemplate.update(
                        "INSERT INTO campus_media_assets ("
                                + "id, scope, dept_slug, dept_name, title, description, scene_tag, "
                                + "storage_key, thumb_storage_key, source_page_url, source_image_url, "
                                + "width, height, file_size_bytes, quality_score, clean_recommended, "
                                + "has_banner_text, source_type, is_active, sha256, synced_at"
                                + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, TRUE, ?, NOW())",
                        id, scope, deptSlug, deptName,
                        truncate(title, 200), truncate(description, 500), sceneTag,
                        storageKey, thumbKey, sourcePageUrl, sourceImageUrl,
                        mainImg.getWidth(), mainImg.getHeight(), (long) mainJpeg.length,
                        score, cleanRecommended, hasBanner, sourceType, sha256);
                counters.imported++;
            }
        } catch (Exception e) {
            log.debug("Failed to ingest official photo {} ({}): {}", id, sourceImageUrl, e.getMessage());
            counters.failed++;
        }
    }

    // ==========================================================================
    // 화이트리스트 검증 · 타대학(CNU) 차단 · HTML 파싱 순수 유틸 (단위 테스트 검증 가능)
    // ==========================================================================

    /** {@code https://www.cnsu.ac.kr/...} 공식 호스트만 엄격 허용합니다. */
    public static boolean isAllowedCnsuUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return false;
        }
        try {
            URI uri = URI.create(rawUrl.trim());
            if (!"https".equalsIgnoreCase(uri.getScheme())) {
                return false;
            }
            if (uri.getRawUserInfo() != null) {
                return false;
            }
            return ALLOWED_HOST.equalsIgnoreCase(uri.getHost());
        } catch (Exception e) {
            return false;
        }
    }

    /** 타 대학(충남대학교 cnu.ac.kr, 유성캠퍼스, 궁동 등) 혼입 여부를 정밀 검사합니다. */
    public static boolean isContaminatedWithCnu(String... texts) {
        if (texts == null) {
            return false;
        }
        for (String t : texts) {
            if (t != null && !t.isBlank() && CNU_CONTAMINATION_PATTERN.matcher(t).find()) {
                return true;
            }
        }
        return false;
    }

    /** 게시글 HTML에서 고화질 {@code /board-attachment/} 원본을 최우선으로, 없으면 {@code /board-image/}를 추출합니다. */
    public static List<String> extractPreferredBoardImagePaths(String html, int maxCount) {
        if (html == null || html.isBlank()) {
            return List.of();
        }
        Set<String> found = new LinkedHashSet<>();
        Matcher att = BOARD_ATTACHMENT_PATTERN.matcher(html);
        while (att.find() && found.size() < maxCount) {
            found.add(att.group(1));
        }
        if (found.isEmpty()) {
            Matcher img = BOARD_IMAGE_PATTERN.matcher(html);
            while (img.find() && found.size() < maxCount) {
                found.add(img.group(1));
            }
        }
        return new ArrayList<>(found);
    }

    static String extractPageTitle(String html, String fallback) {
        if (html == null || html.isBlank()) {
            return fallback;
        }
        Matcher m = VIEW_TITLE_PATTERN.matcher(html);
        if (m.find()) {
            String cleaned = cleanHtmlText(m.group(1));
            if (cleaned.length() >= 3 && cleaned.length() <= 160) {
                return cleaned;
            }
        }
        Matcher t = HTML_TITLE_PATTERN.matcher(html);
        if (t.find()) {
            String cleaned = cleanHtmlText(t.group(1))
                    .replaceAll("\\s*[|<\\-]\\s*충남도립대학교.*$", "")
                    .trim();
            if (cleaned.length() >= 3) {
                return cleaned;
            }
        }
        return fallback;
    }

    static OfficialDepartment inferDepartmentFromTitle(String title) {
        if (title == null || title.isBlank()) {
            return null;
        }
        for (OfficialDepartment d : OFFICIAL_DEPARTMENTS) {
            String core = d.name().replace("학과", "");
            if (title.contains(d.name()) || (core.length() >= 3 && title.contains(core))) {
                return d;
            }
        }
        return null;
    }

    static String inferSceneTag(String title, String fallbackTag) {
        if (title == null || title.isBlank()) {
            return fallbackTag;
        }
        if (title.contains("드론") || title.contains("전경") || title.contains("항공") || title.contains("봄") || title.contains("가을") || title.contains("캠퍼스")) {
            return "CAMPUS_AERIAL";
        }
        if (title.contains("기숙사") || title.contains("생활관") || title.contains("도서관") || title.contains("학생회관") || title.contains("식당")) {
            return "FACILITY";
        }
        if (title.contains("축제") || title.contains("체육대회") || title.contains("페스타") || title.contains("공연")) {
            return "EVENT";
        }
        if (title.contains("실습") || title.contains("강의") || title.contains("실험") || title.contains("수업") || title.contains("조리") || title.contains("코딩")) {
            return "CLASSROOM_LAB";
        }
        return fallbackTag;
    }

    private String fetchWhitelistedText(String url, SyncCounters counters) {
        byte[] bytes = fetchWhitelistedBytes(url, MAX_HTML_BYTES, counters);
        return bytes == null ? null : new String(bytes, StandardCharsets.UTF_8);
    }

    private byte[] fetchWhitelistedBytes(String url, long maxBytes, SyncCounters counters) {
        if (!isAllowedCnsuUrl(url)) {
            counters.rejectedExternalOrCnu++;
            return null;
        }
        try {
            URI current = URI.create(url);
            for (int hop = 0; hop <= 2; hop++) {
                if (!isAllowedCnsuUrl(current.toString())) {
                    counters.rejectedExternalOrCnu++;
                    return null;
                }
                HttpRequest req = HttpRequest.newBuilder(current)
                        .timeout(Duration.ofSeconds(20))
                        .header("User-Agent", "CNSU-Official-Studio-Sync/2.0 (+https://www.cnsu.ac.kr)")
                        .GET()
                        .build();
                BoundedHttpReader.BoundedResponse resp = BoundedHttpReader.sendBytes(httpClient, req, maxBytes);
                int status = resp.statusCode();
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    String loc = resp.headers().firstValue("Location").orElse("");
                    if (loc.isBlank()) {
                        return null;
                    }
                    current = current.resolve(loc.trim());
                    continue;
                }
                if (status >= 200 && status < 300) {
                    return resp.body();
                }
                return null;
            }
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception e) {
            log.debug("Failed GET {}: {}", url, e.getMessage());
            return null;
        }
    }

    private static BufferedImage resizeIfLarger(BufferedImage src, int maxEdge) {
        int w = src.getWidth();
        int h = src.getHeight();
        int longest = Math.max(w, h);
        int targetW = w;
        int targetH = h;
        if (longest > maxEdge) {
            double scale = (double) maxEdge / longest;
            targetW = Math.max(1, (int) Math.round(w * scale));
            targetH = Math.max(1, (int) Math.round(h * scale));
        }
        BufferedImage rgb = new BufferedImage(targetW, targetH, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = rgb.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.drawImage(src, 0, 0, targetW, targetH, null);
        } finally {
            g.dispose();
        }
        return rgb;
    }

    private static byte[] encodeJpeg(BufferedImage img, float quality) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(65_536);
        Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
        if (!writers.hasNext()) {
            ImageIO.write(img, "jpg", baos);
            return baos.toByteArray();
        }
        ImageWriter writer = writers.next();
        try (ImageOutputStream ios = ImageIO.createImageOutputStream(baos)) {
            writer.setOutput(ios);
            ImageWriteParam param = writer.getDefaultWriteParam();
            if (param.canWriteCompressed()) {
                param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                param.setCompressionQuality(quality);
            }
            writer.write(null, new IIOImage(img, null, null), param);
        } finally {
            writer.dispose();
        }
        return baos.toByteArray();
    }

    private static String cleanHtmlText(String raw) {
        if (raw == null) return "";
        return HTML_TAG_PATTERN.matcher(raw).replaceAll(" ")
                .replace("&nbsp;", " ")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replaceAll("\\s+", " ")
                .trim();
    }

    private static String shortSlug(String slug) {
        if (slug == null) return "dept";
        return slug.length() <= 14 ? slug : slug.substring(0, 14);
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        String t = s.trim();
        return t.length() <= max ? t : t.substring(0, max).trim();
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(bytes));
        } catch (Exception e) {
            return "";
        }
    }

    private static final class SyncCounters {
        int imported;
        int updated;
        int skippedLowResOrPoster;
        int rejectedExternalOrCnu;
        int failed;
    }
}
