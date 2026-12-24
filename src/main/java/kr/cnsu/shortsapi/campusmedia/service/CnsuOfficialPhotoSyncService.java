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
    private static final int MIN_STATIC_DORM_WIDTH_PX = 560;
    private static final int MIN_HEIGHT_PX = 400;
    private static final double MAX_PORTRAIT_RATIO = 1.15;
    private static final int MAX_MAIN_EDGE_PX = 1920;
    private static final int MAX_THUMB_EDGE_PX = 480;

    /** 충남대학교(CNU) 혼입 방지용 정규식: "충남도립대"가 아닌 "충남대(학교)" 및 대전 유성구 캠퍼스 고유명사 차단. */
    private static final Pattern CNU_CONTAMINATION_PATTERN = Pattern.compile(
            "(?i)(cnu\\.ac\\.kr|충남대(?!도립)|충남대학교|유성캠퍼스|궁동\\s*캠퍼스|백마홀|정심화국제문화회관|정심화홀)");

    /** 홍보영상 참조용 실사가 아닌 카드뉴스·입시 안내 포스터·전 총장·퇴임식·비석 등 자동 제외 대상 게시글 제목 */
    private static final Pattern EXCLUDED_NON_PROMO_TITLE_PATTERN = Pattern.compile(
            "(^\\[(?:안내|정보|홍보|모집)\\]|카드뉴스|입시전형|장학금\\s*한눈에|혜자학과|특전|모집요강|포스터|안내문|공고|김용찬|총장|건학이념|정년퇴임|퇴임식|이취임식|명예의\\s*전당)");

    /** 현수막·단체식·체육대회·MT 등 영상 참조 시 텍스트 왜곡/산만함 위험이 높아 추천에서 제외할 게시글 제목 */
    private static final Pattern BANNER_RISK_PATTERN = Pattern.compile(
            "(현수막|협약식|MOU|업무협약|개강식|개강총회|임원소개|입학식|수료식|시상식|발대식|위촉식|간담회|단체사진|기념촬영|플랜카드|체육대회|달빛\\s*체육|벽천해오름제|\\bMT\\b|엠티|동행면접|면접장|채용설명|경진대회|수상)");

    /** 공식 포토갤러리 게시글 상세 링크 패턴 (예: /univ/promotion/photo-gallery/2026-00776.do) */
    private static final Pattern GALLERY_POST_LINK_PATTERN = Pattern.compile(
            "/univ/promotion/photo-gallery/([0-9A-Za-z-]+)\\.do");
    /** 공식 보도자료 게시글 상세 링크 패턴 (예: /univ/promotion/media/2026-00818.do?) */
    private static final Pattern MEDIA_POST_LINK_PATTERN = Pattern.compile(
            "/univ/promotion/media/([0-9A-Za-z-]+)\\.do");
    /** 학과 앨범 게시글 상세 링크 패턴 (예: /dept/computer/album/2026-00590.do) */
    private static final Pattern DEPT_POST_LINK_PATTERN = Pattern.compile(
            "/dept/([a-z0-9-]+)/album/([0-9A-Za-z-]+)\\.do");
    /** CMS 고화질 첨부파일 원본 및 본문 이미지 패턴 (예: /board-attachment/2026-00590/HASH.do) */
    private static final Pattern BOARD_ATTACHMENT_PATTERN = Pattern.compile(
            "(/board-attachment/[0-9A-Za-z-]+/[A-Za-z0-9_-]+\\.do)");
    private static final Pattern BOARD_IMAGE_PATTERN = Pattern.compile(
            "(/board-image/[0-9A-Za-z-]+/[A-Za-z0-9_-]+\\.do)");
    /** CNSU CMS 게시글 실제 제목 패턴 (`<div class="content board-view"> ... <div class="subtitle"> ... <h3>제목</h3>`) */
    private static final Pattern BOARD_VIEW_SUBTITLE_H3_PATTERN = Pattern.compile(
            "(?is)<div[^>]*class=[\"'][^\"']*board-view[^\"']*[\"'][^>]*>.*?<div[^>]*class=[\"'][^\"']*subtitle[^\"']*[\"'][^>]*>.*?<h[1-4][^>]*>(.*?)</h[1-4]>");
    private static final Pattern SUBTITLE_H3_PATTERN = Pattern.compile(
            "(?is)<div[^>]*class=[\"'][^\"']*subtitle[^\"']*[\"'][^>]*>.*?<h[1-4][^>]*>(.*?)</h[1-4]>");
    /** 보조 제목 패턴 (상단 메뉴 헤더 `학과앨범`/`CNSU소개`는 반드시 필터링) */
    private static final Pattern VIEW_TITLE_PATTERN = Pattern.compile(
            "(?is)<(?:h[1-4]|div|p|td|th)[^>]*class=[\"'][^\"']*(?:subject|view-tit|board-tit)[^\"']*[\"'][^>]*>(.*?)</(?:h[1-4]|div|p|td|th)>");
    private static final Pattern HTML_TITLE_PATTERN = Pattern.compile("(?is)<title>(.*?)</title>");
    private static final Pattern HTML_TAG_PATTERN = Pattern.compile("(?s)<[^>]+>");
    private static final Set<String> GENERIC_NAV_TITLES = Set.of(
            "학과앨범", "CNSU소개", "사진갤러리", "포토갤러리", "언론보도", "보도자료", "공지사항", "충남도립대학교", "학과소개");

    /** 충남도립대학교 공식 14개 학과 레지스트리 (실측 검증된 cnsu.ac.kr/dept/intro.do 기준). */
    public record OfficialDepartment(String slug, String name, String defaultSceneTag) {}

    public static final List<OfficialDepartment> OFFICIAL_DEPARTMENTS = List.of(
            new OfficialDepartment("computer", "컴퓨터공학과", "CLASSROOM_LAB"),
            new OfficialDepartment("construction", "건설안전방재학과", "CLASSROOM_LAB"),
            new OfficialDepartment("environment", "환경에너지학과", "CLASSROOM_LAB"),
            new OfficialDepartment("firefighting", "소방안전관리학과", "CLASSROOM_LAB"),
            new OfficialDepartment("electrical-and-electronic-engineering", "전기전자공학과", "CLASSROOM_LAB"),
            new OfficialDepartment("architecture-and-interior-design", "건축인테리어학과", "CLASSROOM_LAB"),
            new OfficialDepartment("science-and-technology", "첨단기술융합학부", "CLASSROOM_LAB"),
            new OfficialDepartment("administration-day-and-night", "자치행정학과", "CLASSROOM_LAB"),
            new OfficialDepartment("police", "경찰행정학과", "CLASSROOM_LAB"),
            new OfficialDepartment("land", "토지행정학과", "CLASSROOM_LAB"),
            new OfficialDepartment("hotel", "호텔조리제빵학과", "CLASSROOM_LAB"),
            new OfficialDepartment("beauty", "뷰티코디네이션학과", "CLASSROOM_LAB"),
            new OfficialDepartment("occupational-therapy", "작업치료학과", "CLASSROOM_LAB"),
            new OfficialDepartment("smart-agriculture-and-life-sciences", "스마트농생명학과", "CLASSROOM_LAB")
    );

    /** 공식 캠퍼스맵 7개 건물 정적 고화질 사진 목록 (/univ/about/location/map.do 층별 안내 실측 대조 완료). */
    private static final List<StaticOfficialPhoto> CAMPUS_MAP_BUILDINGS = List.of(
            new StaticOfficialPhoto("cnsu-map-main-hall", "/images/sub/s0134_img2.jpg", "/univ/about/location/map.do",
                    "충남도립대학교 본관 (대학본부)", "대학본부·대회의실·경찰행정학과 및 공통강의실이 위치한 본관 정면 공식 전경", "CAMPUS_AERIAL", "CAMPUS_MAP"),
            new StaticOfficialPhoto("cnsu-map-yeji-hall", "/images/sub/s0134_img3.jpg", "/univ/about/location/map.do",
                    "충남도립대학교 예지관 (컴퓨터·뷰티 실습동)", "컴퓨터공학과·뷰티코디네이션학과 실습실과 학생상담센터가 위치한 예지관 외관", "FACILITY", "CAMPUS_MAP"),
            new StaticOfficialPhoto("cnsu-map-jinri-hall", "/images/sub/s0134_img4.jpg", "/univ/about/location/map.do",
                    "충남도립대학교 진리관 (작업치료·호텔조리 실습동)", "작업치료학과·호텔조리제빵학과 전공 실습실이 위치한 진리관 외관", "FACILITY", "CAMPUS_MAP"),
            new StaticOfficialPhoto("cnsu-map-changui-hall", "/images/sub/s0134_img5.jpg", "/univ/about/location/map.do",
                    "충남도립대학교 창의관 (자치행정·전산실습동)", "자치행정학과·세미나실·전산실습실·통합강의실이 자리한 창의관 외관", "FACILITY", "CAMPUS_MAP"),
            new StaticOfficialPhoto("cnsu-map-haeoreum-hall", "/images/sub/s0134_img6.jpg", "/univ/about/location/map.do",
                    "충남도립대학교 해오름관 (다목적 강당·체육관)", "소강당·체력단련실·동아리실 등 대학 행사와 체육 활동이 열리는 해오름관 외관", "FACILITY", "CAMPUS_MAP"),
            new StaticOfficialPhoto("cnsu-map-library", "/images/sub/s0134_img7.jpg", "/univ/about/location/map.do",
                    "충남도립대학교 학술정보관 (도서관)", "그룹스터디룸·일반열람실·세미나실을 갖춘 충남도립대학교 학술정보관", "FACILITY", "CAMPUS_MAP"),
            new StaticOfficialPhoto("cnsu-map-student-hall", "/images/sub/s0134_img8.jpg", "/univ/about/location/map.do",
                    "충남도립대학교 학생회관 (복지·편의시설)", "학생 식당·카페·총학생회·동아리방이 자리한 학생회관 외관", "FACILITY", "CAMPUS_MAP")
    );

    /** 공식 기숙사(열정관·청춘관) 시설 사진 목록 (/univ/unilife/facilities/livng/* 실측 눈검증 완료 600×450 공식 사진). */
    private static final List<StaticOfficialPhoto> DORM_PHOTOS = List.of(
            new StaticOfficialPhoto("cnsu-dorm-passion-1", "/images/sub/s0515_img4.jpg", "/univ/unilife/facilities/livng/passion-hall.do",
                    "신축 학생생활관 열정관 외관", "푸른 하늘 아래 붉은 벽돌 신축 충남도립대학교 학생생활관 열정관 공식 외관 전경", "FACILITY", "DORM"),
            new StaticOfficialPhoto("cnsu-dorm-passion-2", "/images/sub/s0515_img3.jpg", "/univ/unilife/facilities/livng/passion-hall.do",
                    "학생생활관 열정관 2인 1실 생활실", "칠갑산 녹음이 보이는 쾌적한 열정관 2인 1실 신축 기숙사 내부 공간", "FACILITY", "DORM"),
            new StaticOfficialPhoto("cnsu-dorm-passion-3", "/images/sub/s0515_img5.jpg", "/univ/unilife/facilities/livng/passion-hall.do",
                    "학생생활관 열정관 학생 휴게 라운지", "따뜻한 원목 테이블과 휴식 공간을 갖춘 열정관 공용 학생 라운지", "FACILITY", "DORM"),
            new StaticOfficialPhoto("cnsu-dorm-youth-1", "/images/sub/s0516_img1.jpg", "/univ/unilife/facilities/livng/youth-hall.do",
                    "학생생활관 청춘관 전경", "충남도립대학교 학생생활관 청춘관 공식 외관 전경", "FACILITY", "DORM")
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
                ? 8 : Math.max(1, Math.min(25, req.maxPostsPerDept()));
        int maxGalleryPages = req == null || req.maxGalleryPages() == null
                ? 4 : Math.max(1, Math.min(6, req.maxGalleryPages()));

        SyncCounters counters = new SyncCounters();
        List<String> syncedDepts = new ArrayList<>();

        // 전체 동기화 시 구버전 오분류('학과앨범'/'CNSU소개' 제목 오염·카드뉴스·전 총장·중복) 레거시 행을 비활성 정리
        boolean fullSync = targetDeptSlug == null && scopes.contains("UNIVERSITY") && scopes.contains("DEPARTMENT");
        if (fullSync) {
            deactivateCorruptedLegacyRows();
        }

        if (scopes.contains("UNIVERSITY") && targetDeptSlug == null) {
            syncStaticList(CAMPUS_MAP_BUILDINGS, counters);
            syncStaticList(DORM_PHOTOS, counters);
            syncUniversityPhotoGallery(maxGalleryPages, counters);
        }

        if (scopes.contains("DEPARTMENT")) {
            // 단일 학과만 동기화하는 경우에도 공식 포토갤러리의 해당 학과 고화질 DSLR 화보를 우선 반영
            if (targetDeptSlug != null) {
                syncUniversityPhotoGalleryForDept(maxGalleryPages, targetDeptSlug, counters);
            }
            for (OfficialDepartment dept : OFFICIAL_DEPARTMENTS) {
                if (targetDeptSlug != null && !targetDeptSlug.equals(dept.slug())) {
                    continue;
                }
                syncDepartmentAlbum(dept, maxPostsPerDept, counters);
                syncedDepts.add(dept.name());
            }
            // 학과 앨범이 비었거나 사진이 3장 미만인 학과(예: 스마트농생명학과/스마트팜학과)는 공식 보도자료(/univ/promotion/media.do)에서 실사 보강!
            syncMediaPressForUnderrepresentedDepts(targetDeptSlug, counters);
        }

        if (fullSync) {
            deactivateDuplicateShaRows();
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
        syncUniversityPhotoGalleryInternal(maxPages, null, counters);
    }

    private void syncUniversityPhotoGalleryForDept(int maxPages, String onlyDeptSlug, SyncCounters counters) {
        syncUniversityPhotoGalleryInternal(maxPages, onlyDeptSlug, counters);
    }

    private void syncUniversityPhotoGalleryInternal(int maxPages, String onlyDeptSlug, SyncCounters counters) {
        Set<String> postIds = new LinkedHashSet<>();
        for (int page = 1; page <= maxPages; page++) {
            String listUrl = BASE_ORIGIN + "/univ/promotion/photo-gallery.do?page=" + page;
            String html = fetchWhitelistedText(listUrl, counters);
            if (html == null) {
                continue;
            }
            int before = postIds.size();
            Matcher m = GALLERY_POST_LINK_PATTERN.matcher(html);
            while (m.find()) {
                postIds.add(m.group(1));
            }
            if (postIds.size() == before && page >= 2) {
                break;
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
            if (isExcludedNonPromoTitle(title)) {
                counters.skippedLowResOrPoster++;
                continue;
            }
            OfficialDepartment matchedDept = inferDepartmentFromTitle(title);
            if (onlyDeptSlug != null && (matchedDept == null || !onlyDeptSlug.equals(matchedDept.slug()))) {
                continue;
            }
            // 학과 공식 DSLR 화보는 최대 6장 전체 확보, 대학 전체 화보는 최대 4장 확보
            int maxImagesForPost = matchedDept != null ? 6 : 4;
            List<String> imgPaths = extractPreferredBoardImagePaths(html, maxImagesForPost);
            if (imgPaths.isEmpty()) {
                continue;
            }
            String scope = matchedDept != null ? "DEPARTMENT" : "UNIVERSITY";
            String deptSlug = matchedDept != null ? matchedDept.slug() : null;
            String deptName = matchedDept != null ? matchedDept.name() : "학교 전체";
            String sceneTag = inferSceneTag(title, matchedDept != null ? matchedDept.defaultSceneTag() : "CAMPUS_AERIAL");
            int baseScore = matchedDept != null ? 94 : 92;
            int idx = 0;
            for (String imgPath : imgPaths) {
                idx++;
                String fullUrl = BASE_ORIGIN + imgPath;
                String id = "cnsu-dslr-" + postId + "-" + idx;
                String cleanTitle = normalizeOfficialTitle(title, matchedDept);
                String desc = (matchedDept != null ? matchedDept.name() + " " : "충남도립대학교 ")
                        + "공식 DSLR 화보 — " + cleanTitle;
                ingestSingleOfficialImage(
                        id, scope, deptSlug, deptName,
                        idx == 1 ? cleanTitle : cleanTitle + " (" + idx + ")",
                        desc, sceneTag, fullUrl, postUrl, "OFFICIAL_DSLR", baseScore, counters);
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
            int before = postIds.size();
            Matcher m = DEPT_POST_LINK_PATTERN.matcher(html);
            while (m.find() && postIds.size() < maxPosts) {
                if (dept.slug().equalsIgnoreCase(m.group(1))) {
                    postIds.add(m.group(2));
                }
            }
            if (postIds.size() == before) {
                break;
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
            if (isExcludedNonPromoTitle(title)) {
                counters.skippedLowResOrPoster++;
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

    /**
     * 학과 앨범이 비었거나 사진이 3장 미만인 학과(예: 스마트농생명학과/스마트팜학과)의 공식 실사 보도 사진을
     * {@code /univ/promotion/media.do}에서 보강 수집합니다.
     */
    private void syncMediaPressForUnderrepresentedDepts(String targetDeptSlug, SyncCounters counters) {
        Set<String> needySlugs = new LinkedHashSet<>();
        for (OfficialDepartment dept : OFFICIAL_DEPARTMENTS) {
            if (targetDeptSlug != null && !targetDeptSlug.equals(dept.slug())) {
                continue;
            }
            Integer cnt = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM campus_media_assets WHERE is_active = TRUE AND dept_slug = ?",
                    Integer.class, dept.slug());
            if (cnt == null || cnt < 3) {
                needySlugs.add(dept.slug());
            }
        }
        if (needySlugs.isEmpty()) {
            return;
        }
        Set<String> seenPosts = new LinkedHashSet<>();
        Map<String, Integer> importedBySlug = new LinkedHashMap<>();
        for (int page = 1; page <= 12; page++) {
            String listUrl = BASE_ORIGIN + "/univ/promotion/media.do?page=" + page;
            String html = fetchWhitelistedText(listUrl, counters);
            if (html == null) {
                break;
            }
            int newOnPage = 0;
            Pattern cardPattern = Pattern.compile(
                    "(?is)<a[^>]+href=[\"']/univ/promotion/media/([0-9A-Za-z-]+)\\.do[^\"']*[\"'][^>]*>(.*?)</a>");
            Matcher m = cardPattern.matcher(html);
            while (m.find()) {
                String postId = m.group(1);
                if (!seenPosts.add(postId)) {
                    continue;
                }
                newOnPage++;
                String cardTitle = cleanHtmlText(m.group(2));
                OfficialDepartment matched = inferDepartmentFromTitle(cardTitle);
                if (matched == null || !needySlugs.contains(matched.slug())) {
                    continue;
                }
                if (importedBySlug.getOrDefault(matched.slug(), 0) >= 8) {
                    continue;
                }
                String postUrl = BASE_ORIGIN + "/univ/promotion/media/" + postId + ".do";
                String phtml = fetchWhitelistedText(postUrl, counters);
                if (phtml == null) {
                    continue;
                }
                String title = extractPageTitle(phtml, cardTitle);
                if (isContaminatedWithCnu(postUrl, title) || isExcludedNonPromoTitle(title)) {
                    continue;
                }
                List<String> imgPaths = extractPreferredBoardImagePaths(phtml, 2);
                int idx = 0;
                for (String imgPath : imgPaths) {
                    idx++;
                    String fullUrl = BASE_ORIGIN + imgPath;
                    String id = "cnsu-media-" + shortSlug(matched.slug()) + "-" + postId + "-" + idx;
                    String sceneTag = inferSceneTag(title, matched.defaultSceneTag());
                    String desc = matched.name() + " 공식 보도 실사 — " + title;
                    int beforeOk = counters.imported + counters.updated;
                    ingestSingleOfficialImage(
                            id, "DEPARTMENT", matched.slug(), matched.name(),
                            idx == 1 ? title : title + " (" + idx + ")",
                            desc, sceneTag, fullUrl, postUrl, "DEPT_ALBUM", 84, counters);
                    if (counters.imported + counters.updated > beforeOk) {
                        importedBySlug.merge(matched.slug(), 1, Integer::sum);
                    }
                }
            }
            if (newOnPage == 0) {
                break;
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
            // EXIF 회전 자동 보정 + GPS 제거 + 이미지 폭탄 방어 + 4채널 CMYK JPEG 색상 반전 오염 차단
            String detectedMime = (rawBytes[0] == (byte) 0x89 && rawBytes[1] == 'P') ? "image/png" : "image/jpeg";
            if ("image/jpeg".equals(detectedMime) && isCmykJpeg(rawBytes)) {
                counters.skippedLowResOrPoster++;
                return;
            }
            byte[] cleanBytes = ImageMetadataStripper.strip(rawBytes, detectedMime);
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(cleanBytes));
            if (img == null) {
                counters.skippedLowResOrPoster++;
                return;
            }
            int w = img.getWidth();
            int h = img.getHeight();
            double ratioHToW = w > 0 ? ((double) h / w) : 99.0;
            int minW = "DORM".equals(sourceType) ? MIN_STATIC_DORM_WIDTH_PX : MIN_WIDTH_PX;
            if (w < minW || h < MIN_HEIGHT_PX || ratioHToW > MAX_PORTRAIT_RATIO) {
                counters.skippedLowResOrPoster++;
                return;
            }
            // 학과 앨범의 인스타 카드뉴스·단색 일러스트 지도 그래픽(평면 단색 비율 >58%) 자동 차단
            if ("DEPT_ALBUM".equals(sourceType) && isLikelyGraphicPoster(img)) {
                counters.skippedLowResOrPoster++;
                return;
            }

            BufferedImage mainImg = resizeIfLarger(img, MAX_MAIN_EDGE_PX);
            BufferedImage thumbImg = resizeIfLarger(img, MAX_THUMB_EDGE_PX);
            byte[] mainJpeg = encodeJpeg(mainImg, 0.90f);
            byte[] thumbJpeg = encodeJpeg(thumbImg, 0.82f);

            boolean hasBanner = BANNER_RISK_PATTERN.matcher(title == null ? "" : title).find();
            int score = Math.min(99, Math.max(40, baseQualityScore
                    + (w >= 1600 ? 5 : 0)
                    + (w > h ? 3 : -4)
                    - (hasBanner ? 22 : 0)));
            boolean cleanRecommended = !hasBanner && score >= 75;
            String sha256 = sha256Hex(mainJpeg);

            // 동일 이미지 SHA-256 중복 차단 (이미 다른 활성 ID로 저장된 완전 동일 사진이면 중복 적재 방지)
            if (!sha256.isEmpty()) {
                Integer dupSha = jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM campus_media_assets WHERE sha256 = ? AND is_active = TRUE AND id <> ? AND COALESCE(source_image_url, '') <> ?",
                        Integer.class, sha256, id, sourceImageUrl);
                if (dupSha != null && dupSha > 0) {
                    counters.skippedLowResOrPoster++;
                    return;
                }
            }

            String storageKey = "campus-official/" + id + ".jpg";
            String thumbKey = "campus-official/thumbs/" + id + ".jpg";
            storageService.storeBytes(storageKey, mainJpeg);
            storageService.storeBytes(thumbKey, thumbJpeg);

            Integer existing = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM campus_media_assets WHERE id = ? OR source_image_url = ?",
                    Integer.class, id, sourceImageUrl);
            if (existing != null && existing > 0) {
                jdbcTemplate.update(
                        "UPDATE campus_media_assets SET scope = ?, dept_slug = ?, dept_name = ?, "
                                + "title = ?, description = ?, scene_tag = ?, storage_key = ?, thumb_storage_key = ?, "
                                + "source_page_url = ?, width = ?, height = ?, file_size_bytes = ?, "
                                + "quality_score = ?, clean_recommended = ?, has_banner_text = ?, "
                                + "source_type = ?, is_active = TRUE, sha256 = ?, synced_at = NOW() "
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

    /** 홍보영상 참조용으로 부적합한 카드뉴스·안내 그래픽·전 총장·퇴임식·비석 게시글 제목인지 판별합니다 (v4.2). */
    public static boolean isExcludedNonPromoTitle(String title) {
        if (title == null || title.isBlank()) {
            return false;
        }
        return EXCLUDED_NON_PROMO_TITLE_PATTERN.matcher(title.trim()).find();
    }

    /**
     * CNSU CMS 게시글 HTML에서 실제 게시글 제목을 추출합니다 (v4.2).
     * <p>상단 메뉴 헤더({@code <div class="title"><h2>학과앨범</h2>} / {@code CNSU소개})를 건너뛰고
     * {@code <div class="content board-view"> → <div class="subtitle"> → <h3>실제 제목</h3>}을 최우선 추출합니다.</p>
     */
    public static String extractPageTitle(String html, String fallback) {
        if (html == null || html.isBlank()) {
            return fallback;
        }
        for (Pattern p : List.of(BOARD_VIEW_SUBTITLE_H3_PATTERN, SUBTITLE_H3_PATTERN, VIEW_TITLE_PATTERN)) {
            Matcher m = p.matcher(html);
            while (m.find()) {
                String cleaned = cleanHtmlText(m.group(1));
                if (isUsablePostTitle(cleaned)) {
                    return cleaned;
                }
            }
        }
        Matcher t = HTML_TITLE_PATTERN.matcher(html);
        if (t.find()) {
            String cleaned = cleanHtmlText(t.group(1))
                    .replaceAll("\\s*[|<\\-]\\s*충남도립대학교.*$", "")
                    .trim();
            if (isUsablePostTitle(cleaned)) {
                return cleaned;
            }
        }
        return fallback;
    }

    private static boolean isUsablePostTitle(String candidate) {
        if (candidate == null || candidate.length() < 3 || candidate.length() > 180) {
            return false;
        }
        String norm = candidate.replaceAll("\\s+", "");
        for (String nav : GENERIC_NAV_TITLES) {
            if (norm.equals(nav.replaceAll("\\s+", ""))) {
                return false;
            }
        }
        return true;
    }

    /**
     * 게시글 제목에서 충남도립대학교 공식 학과를 정확히 추론합니다 (v4.2).
     * <p>공식 홈페이지 오타({@code 건설안전방제학과}→건설안전방재학과) 및 구명칭({@code 스마트팜학과}→스마트농생명학과,
     * {@code 스마트기술융합학과}→첨단기술융합학부)을 모두 정규화하며, 2개 이상 학과가 동시에 언급된 연합 행사는
     * 특정 학과로 오배정하지 않고 {@code null}(학교 전체)을 반환합니다.</p>
     */
    public static OfficialDepartment inferDepartmentFromTitle(String title) {
        if (title == null || title.isBlank()) {
            return null;
        }
        String norm = title.replaceAll("\\s+", "");
        List<OfficialDepartment> matched = new ArrayList<>();
        for (OfficialDepartment d : OFFICIAL_DEPARTMENTS) {
            if (matchesDepartmentAlias(norm, d)) {
                matched.add(d);
            }
        }
        return matched.size() == 1 ? matched.get(0) : null;
    }

    private static boolean matchesDepartmentAlias(String normTitle, OfficialDepartment d) {
        if (normTitle.contains(d.name())) {
            return true;
        }
        return switch (d.slug()) {
            case "computer" -> normTitle.contains("컴퓨터공학") || normTitle.contains("컴퓨터공학과");
            case "construction" -> normTitle.contains("건설안전방재") || normTitle.contains("건설안전방제") || normTitle.contains("건설안전");
            case "environment" -> normTitle.contains("환경에너지");
            case "firefighting" -> normTitle.contains("소방안전관리") || normTitle.contains("소방안전");
            case "electrical-and-electronic-engineering" -> normTitle.contains("전기전자공학") || normTitle.contains("전기전자");
            case "architecture-and-interior-design" -> normTitle.contains("건축인테리어");
            case "science-and-technology" -> normTitle.contains("첨단기술융합") || normTitle.contains("스마트기술융합") || normTitle.contains("조기취업형계약학과");
            case "administration-day-and-night" -> normTitle.contains("자치행정");
            case "police" -> normTitle.contains("경찰행정");
            case "land" -> normTitle.contains("토지행정");
            case "hotel" -> normTitle.contains("호텔조리제빵") || normTitle.contains("호텔조리");
            case "beauty" -> normTitle.contains("뷰티코디네이션") || normTitle.contains("뷰티코디");
            case "occupational-therapy" -> normTitle.contains("작업치료");
            case "smart-agriculture-and-life-sciences" ->
                    normTitle.contains("스마트농생명") || normTitle.contains("스마트팜") || normTitle.contains("스마트농업");
            default -> false;
        };
    }

    private static String normalizeOfficialTitle(String rawTitle, OfficialDepartment dept) {
        if (rawTitle == null) return "";
        String t = rawTitle.replace("건설안전방제학과", "건설안전방재학과").trim();
        if (dept != null && t.length() <= 18 && t.contains(dept.name())) {
            return dept.name() + " 공식 실습 화보";
        }
        return t;
    }

    /**
     * 인스타 카드뉴스·단색 일러스트 지도 그래픽을 실사 사진과 구분합니다 (v4.2).
     * 64×64 균등 샘플에서 상위 3개 양자화 색상(4비트/채널)이 58% 이상을 차지하면 평면 그래픽 포스터로 판정합니다.
     */
    private static boolean isLikelyGraphicPoster(BufferedImage img) {
        int w = img.getWidth();
        int h = img.getHeight();
        if (w < 64 || h < 64) {
            return false;
        }
        int stepX = Math.max(1, w / 64);
        int stepY = Math.max(1, h / 64);
        Map<Integer, Integer> hist = new LinkedHashMap<>();
        int total = 0;
        for (int y = 0; y < h; y += stepY) {
            for (int x = 0; x < w; x += stepX) {
                int rgb = img.getRGB(x, y);
                int key = (((rgb >> 20) & 0xF) << 8) | (((rgb >> 12) & 0xF) << 4) | ((rgb >> 4) & 0xF);
                hist.merge(key, 1, Integer::sum);
                total++;
            }
        }
        if (total == 0) {
            return false;
        }
        List<Integer> counts = new ArrayList<>(hist.values());
        counts.sort((a, b) -> Integer.compare(b, a));
        int top3 = 0;
        for (int i = 0; i < Math.min(3, counts.size()); i++) {
            top3 += counts.get(i);
        }
        return ((double) top3 / total) >= 0.58;
    }

    /**
     * JPEG SOF0/SOF2 마커의 색상 채널 수가 4(Adobe CMYK/YCCK)인지 판별합니다 (v4.2.1).
     * <p>Java 기본 {@code ImageIO}는 4채널 CMYK JPEG을 잘못 디코딩해 피부색을 청록/주황으로 반전시키므로 사전에 안전하게 걸러냅니다.</p>
     */
    public static boolean isCmykJpeg(byte[] bytes) {
        if (bytes == null || bytes.length < 12 || (bytes[0] & 0xFF) != 0xFF || (bytes[1] & 0xFF) != 0xD8) {
            return false;
        }
        int i = 2;
        while (i + 9 < bytes.length) {
            if ((bytes[i] & 0xFF) != 0xFF) {
                return false;
            }
            while (i < bytes.length && (bytes[i] & 0xFF) == 0xFF) {
                i++;
            }
            if (i >= bytes.length) {
                return false;
            }
            int marker = bytes[i++] & 0xFF;
            if (marker == 0xD9 || marker == 0xDA) {
                return false;
            }
            if (marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) {
                continue;
            }
            if (i + 2 > bytes.length) {
                return false;
            }
            int segLen = ((bytes[i] & 0xFF) << 8) | (bytes[i + 1] & 0xFF);
            if (segLen < 2 || i + segLen > bytes.length) {
                return false;
            }
            if ((marker == 0xC0 || marker == 0xC1 || marker == 0xC2) && segLen >= 8) {
                int numComponents = bytes[i + 7] & 0xFF;
                return numComponents == 4;
            }
            i += segLen;
        }
        return false;
    }

    /** 구버전 크롤러가 잘못 적재한 오염 행(제목='학과앨범'/'CNSU소개', 카드뉴스, 전 총장 등)을 비활성화합니다. */
    private void deactivateCorruptedLegacyRows() {
        jdbcTemplate.update(
                "UPDATE campus_media_assets SET is_active = FALSE, updated_at = NOW() "
                        + "WHERE source_type NOT IN ('BUILTIN_OFFICIAL', 'ADMIN_UPLOAD')");
    }

    /** 활성 자산 중 SHA-256이 동일한 중복 사진은 품질 점수가 가장 높은 1건만 남기고 비활성화합니다. */
    private void deactivateDuplicateShaRows() {
        jdbcTemplate.update(
                "UPDATE campus_media_assets SET is_active = FALSE, updated_at = NOW() "
                        + "WHERE is_active = TRUE AND COALESCE(sha256, '') <> '' "
                        + "AND id IN ("
                        + "  SELECT id FROM ("
                        + "    SELECT id, ROW_NUMBER() OVER ("
                        + "      PARTITION BY sha256 ORDER BY clean_recommended DESC, quality_score DESC, id ASC"
                        + "    ) AS rn "
                        + "    FROM campus_media_assets WHERE is_active = TRUE AND COALESCE(sha256, '') <> ''"
                        + "  ) t WHERE t.rn > 1"
                        + ")");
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
