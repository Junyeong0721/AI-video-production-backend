package kr.cnsu.shortsapi.campusmedia.service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import kr.cnsu.shortsapi.admin.service.AdminGuard;
import kr.cnsu.shortsapi.ai.adapter.CnsuDepartmentDnaCatalog;
import kr.cnsu.shortsapi.audit.service.AuditLogService;
import kr.cnsu.shortsapi.campusmedia.dto.CampusMediaAdminPatchDto;
import kr.cnsu.shortsapi.campusmedia.dto.CampusMediaAssetDto;
import kr.cnsu.shortsapi.campusmedia.dto.CampusMediaListResponseDto;
import kr.cnsu.shortsapi.campusmedia.dto.CampusMediaSyncRequestDto;
import kr.cnsu.shortsapi.campusmedia.dto.CampusMediaSyncResultDto;
import kr.cnsu.shortsapi.campusmedia.dto.CampusPhotoRecommendedResponseDto;
import kr.cnsu.shortsapi.campusmedia.dto.DepartmentDnaResponseDto;
import kr.cnsu.shortsapi.common.exception.ApiException;
import kr.cnsu.shortsapi.storage.service.MediaStorageService;
import kr.cnsu.shortsapi.user.entity.User;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 충남도립대학교 공식 사진함({@code campus_media_assets}) 조회·스트리밍·관리자 큐레이션 서비스 (v2.0).
 */
@Service
@RequiredArgsConstructor
public class CampusMediaService {

    private final JdbcTemplate jdbcTemplate;
    private final MediaStorageService storageService;
    private final CnsuOfficialPhotoSyncService syncService;
    private final AdminGuard adminGuard;
    private final AuditLogService auditLogService;

    /**
     * 공식 사진함 목록을 범위({@code ALL}/{@code UNIVERSITY}/{@code DEPARTMENT})·학과·장면태그·검색어·추천 필터로 조회하고
     * 14개 학과별 사진 보유 건수 집계를 함께 반환합니다.
     */
    @Transactional(readOnly = true)
    public CampusMediaListResponseDto listAssets(
            String scope,
            String deptSlug,
            String deptName,
            String sceneTag,
            Boolean recommendedOnly,
            String query,
            boolean includeInactive,
            int limit,
            int offset
    ) {
        rejectNullByte(scope);
        rejectNullByte(deptSlug);
        rejectNullByte(deptName);
        rejectNullByte(sceneTag);
        rejectNullByte(query);

        StringBuilder sql = new StringBuilder(
                "SELECT id, scope, dept_slug, dept_name, title, description, scene_tag, "
                        + "storage_key, thumb_storage_key, source_page_url, width, height, "
                        + "quality_score, clean_recommended, has_banner_text, source_type, is_active, synced_at "
                        + "FROM campus_media_assets WHERE 1=1 ");
        List<Object> params = new ArrayList<>();
        if (!includeInactive) {
            sql.append("AND is_active = TRUE ");
        }
        String normScope = scope == null ? "ALL" : scope.trim().toUpperCase(Locale.ROOT);
        if ("UNIVERSITY".equals(normScope) || "DEPARTMENT".equals(normScope)) {
            sql.append("AND scope = ? ");
            params.add(normScope);
        }
        if (deptSlug != null && !deptSlug.isBlank()) {
            sql.append("AND dept_slug = ? ");
            params.add(deptSlug.trim().toLowerCase(Locale.ROOT));
        } else if (deptName != null && !deptName.isBlank()
                && !"전체".equals(deptName.trim()) && !"학교 전체".equals(deptName.trim())
                && !"충남도립대학교".equals(deptName.trim())) {
            sql.append("AND dept_name = ? ");
            params.add(canonicalDepartmentName(deptName.trim()));
        }
        if (sceneTag != null && !sceneTag.isBlank() && !"ALL".equalsIgnoreCase(sceneTag.trim())) {
            sql.append("AND scene_tag = ? ");
            params.add(sceneTag.trim().toUpperCase(Locale.ROOT));
        }
        if (Boolean.TRUE.equals(recommendedOnly)) {
            sql.append("AND clean_recommended = TRUE ");
        }
        if (query != null && !query.isBlank()) {
            String escaped = query.trim().toLowerCase(Locale.ROOT)
                    .replace("\\", "\\\\")
                    .replace("%", "\\%")
                    .replace("_", "\\_");
            String like = "%" + escaped + "%";
            sql.append("AND (LOWER(title) LIKE ? ESCAPE '\\' OR LOWER(description) LIKE ? ESCAPE '\\' OR LOWER(dept_name) LIKE ? ESCAPE '\\') ");
            params.add(like);
            params.add(like);
            params.add(like);
        }
        sql.append("ORDER BY clean_recommended DESC, quality_score DESC, synced_at DESC, id ASC LIMIT ? OFFSET ?");
        int safeLimit = Math.max(1, Math.min(200, limit));
        int safeOffset = Math.max(0, Math.min(10_000, offset));
        params.add(safeLimit);
        params.add(safeOffset);

        List<CampusMediaAssetDto> items = jdbcTemplate.query(
                sql.toString(),
                (rs, rowNum) -> mapRow(rs),
                params.toArray());

        String activeClause = includeInactive ? "" : "WHERE is_active = TRUE ";
        Integer universityCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM campus_media_assets " + activeClause
                        + (activeClause.isEmpty() ? "WHERE " : "AND ") + "scope = 'UNIVERSITY'",
                Integer.class);
        Integer departmentCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM campus_media_assets " + activeClause
                        + (activeClause.isEmpty() ? "WHERE " : "AND ") + "scope = 'DEPARTMENT'",
                Integer.class);
        Timestamp latestSync = jdbcTemplate.queryForObject(
                "SELECT MAX(synced_at) FROM campus_media_assets",
                Timestamp.class);

        Map<String, Integer> countBySlug = new LinkedHashMap<>();
        jdbcTemplate.query(
                "SELECT dept_slug, COUNT(*) AS cnt FROM campus_media_assets "
                        + activeClause + (activeClause.isEmpty() ? "WHERE " : "AND ")
                        + "dept_slug IS NOT NULL GROUP BY dept_slug",
                rs -> {
                    countBySlug.put(rs.getString("dept_slug"), rs.getInt("cnt"));
                });

        List<CampusMediaListResponseDto.DepartmentCountDto> deptCounts = new ArrayList<>();
        for (CnsuOfficialPhotoSyncService.OfficialDepartment d : CnsuOfficialPhotoSyncService.OFFICIAL_DEPARTMENTS) {
            deptCounts.add(new CampusMediaListResponseDto.DepartmentCountDto(
                    d.slug(), d.name(), countBySlug.getOrDefault(d.slug(), 0)));
        }

        int uCnt = universityCount == null ? 0 : universityCount;
        int dCnt = departmentCount == null ? 0 : departmentCount;
        return new CampusMediaListResponseDto(
                items,
                uCnt + dCnt,
                uCnt,
                dCnt,
                deptCounts,
                latestSync == null ? null : latestSync.toInstant()
        );
    }

    /** 공식 사진 원본 또는 480px 썸네일 바이트를 스트리밍용으로 안전하게 로드합니다 (공개 읽기 허용). */
    @Transactional(readOnly = true)
    public MediaStorageService.LoadedFile loadAssetFile(String id, boolean thumb) {
        if (id == null || id.isBlank() || !id.matches("^[A-Za-z0-9._-]{2,120}$")) {
            throw new ApiException(HttpStatus.NOT_FOUND, "CAMPUS_PHOTO_NOT_FOUND", "공식 사진을 찾을 수 없습니다.");
        }
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT storage_key, thumb_storage_key, is_active FROM campus_media_assets WHERE id = ?",
                id.trim());
        if (rows.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "CAMPUS_PHOTO_NOT_FOUND", "공식 사진을 찾을 수 없습니다.");
        }
        // v6.1: 관리자가 비활성화(is_active=FALSE)한 사진은 공개 스트리밍 경로에서도 즉시 차단
        if (!Boolean.TRUE.equals(rows.get(0).get("is_active"))) {
            throw new ApiException(HttpStatus.NOT_FOUND, "CAMPUS_PHOTO_NOT_FOUND", "공식 사진을 찾을 수 없습니다.");
        }
        String storageKey = (String) rows.get(0).get("storage_key");
        String thumbKey = (String) rows.get(0).get("thumb_storage_key");
        String targetKey = (thumb && thumbKey != null && !thumbKey.isBlank()) ? thumbKey : storageKey;
        if (targetKey == null || targetKey.isBlank()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "CAMPUS_PHOTO_FILE_MISSING", "공식 사진 파일이 존재하지 않습니다.");
        }
        String trimmed = targetKey.trim();
        if (trimmed.startsWith("/samples/campus/")) {
            byte[] bytes = storageService.readBuiltInSampleBytes(trimmed);
            if (bytes == null || bytes.length == 0) {
                throw new ApiException(HttpStatus.NOT_FOUND, "CAMPUS_PHOTO_FILE_MISSING", "내장 공식 캠퍼스 사진 파일이 없습니다.");
            }
            return new MediaStorageService.LoadedFile(
                    new ByteArrayResource(bytes), null, MediaType.IMAGE_JPEG, id + ".jpg", true);
        }
        Path managed = storageService.resolveManagedPath(trimmed);
        if (!Files.isRegularFile(managed)) {
            // 썸네일이 없으면 원본으로 폴백
            if (thumb && storageKey != null && !storageKey.equals(targetKey)) {
                Path fallback = storageService.resolveManagedPath(storageKey.trim());
                if (Files.isRegularFile(fallback)) {
                    return new MediaStorageService.LoadedFile(
                            new FileSystemResource(fallback), fallback, MediaType.IMAGE_JPEG, id + ".jpg", true);
                }
            }
            throw new ApiException(HttpStatus.NOT_FOUND, "CAMPUS_PHOTO_FILE_MISSING", "공식 사진 파일이 존재하지 않습니다.");
        }
        return new MediaStorageService.LoadedFile(
                new FileSystemResource(managed), managed, MediaType.IMAGE_JPEG, id + ".jpg", true);
    }

    private static final java.util.Set<String> VALID_SCENE_TAGS = java.util.Set.of(
            "CAMPUS_AERIAL", "CAMPUS_EXTERIOR", "CLASSROOM_LAB", "FACILITY", "CHARACTER", "EVENT");
    private final java.util.concurrent.atomic.AtomicBoolean syncInProgress = new java.util.concurrent.atomic.AtomicBoolean(false);

    /** 관리자 전용: {@code www.cnsu.ac.kr} 공식 사진 동기화를 실행하고 감사 로그를 남깁니다. */
    public CampusMediaSyncResultDto triggerAdminSync(Long actorId, CampusMediaSyncRequestDto req) {
        User admin = adminGuard.requireActiveAdmin(actorId);
        if (!syncInProgress.compareAndSet(false, true)) {
            throw new ApiException(HttpStatus.CONFLICT, "SYNC_IN_PROGRESS",
                    "공식 사진함 동기화가 이미 진행 중입니다. 완료 후 다시 시도해 주세요.");
        }
        try {
            CampusMediaSyncResultDto result = syncService.syncOfficialPhotos(req);
            auditLogService.record(admin.getId(), admin.getName(), "공식 사진함 동기화", result.summary());
            return result;
        } finally {
            syncInProgress.set(false);
        }
    }

    /** 관리자 전용: 공식 사진의 제목·설명·장면태그·추천 여부·활성화를 수정합니다. */
    @Transactional
    public CampusMediaAssetDto patchAsset(Long actorId, String id, CampusMediaAdminPatchDto req) {
        User admin = adminGuard.requireActiveAdmin(actorId);
        List<CampusMediaAssetDto> existing = jdbcTemplate.query(
                "SELECT id, scope, dept_slug, dept_name, title, description, scene_tag, "
                        + "storage_key, thumb_storage_key, source_page_url, width, height, "
                        + "quality_score, clean_recommended, has_banner_text, source_type, is_active, synced_at "
                        + "FROM campus_media_assets WHERE id = ?",
                (rs, rn) -> mapRow(rs),
                id);
        if (existing.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "CAMPUS_PHOTO_NOT_FOUND", "공식 사진을 찾을 수 없습니다.");
        }
        CampusMediaAssetDto cur = existing.get(0);
        String newTitle = req.title() != null && !req.title().isBlank() ? req.title().trim() : cur.title();
        String newDesc = req.description() != null ? req.description().trim() : cur.description();
        String newTag = cur.sceneTag();
        if (req.sceneTag() != null && !req.sceneTag().isBlank()) {
            String candidateTag = req.sceneTag().trim().toUpperCase(Locale.ROOT);
            if (!VALID_SCENE_TAGS.contains(candidateTag)) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_SCENE_TAG",
                        "허용되지 않는 장면 태그입니다: " + candidateTag);
            }
            newTag = candidateTag;
        }
        boolean newRec = req.cleanRecommended() != null ? req.cleanRecommended() : cur.cleanRecommended();
        boolean newBanner = req.hasBannerText() != null ? req.hasBannerText() : cur.hasBannerText();
        boolean newActive = req.active() != null ? req.active() : cur.active();

        jdbcTemplate.update(
                "UPDATE campus_media_assets SET title = ?, description = ?, scene_tag = ?, "
                        + "clean_recommended = ?, has_banner_text = ?, is_active = ? WHERE id = ?",
                newTitle, newDesc, newTag, newRec, newBanner, newActive, id);
        auditLogService.record(admin.getId(), admin.getName(), "공식 사진 큐레이션", id + " (" + newTitle + ")");

        return jdbcTemplate.queryForObject(
                "SELECT id, scope, dept_slug, dept_name, title, description, scene_tag, "
                        + "storage_key, thumb_storage_key, source_page_url, width, height, "
                        + "quality_score, clean_recommended, has_banner_text, source_type, is_active, synced_at "
                        + "FROM campus_media_assets WHERE id = ?",
                (rs, rn) -> mapRow(rs),
                id);
    }

    private static CampusMediaAssetDto mapRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        String id = rs.getString("id");
        String storageKey = rs.getString("storage_key");
        String thumbKey = rs.getString("thumb_storage_key");
        boolean isBuiltInSample = storageKey != null && storageKey.startsWith("/samples/campus/");
        String imageUrl = isBuiltInSample ? storageKey : ("/api/v1/campus-photos/" + id + "/image");
        String thumbUrl = isBuiltInSample
                ? (thumbKey != null && thumbKey.startsWith("/samples/campus/") ? thumbKey : storageKey)
                : ("/api/v1/campus-photos/" + id + "/thumb");
        Timestamp ts = rs.getTimestamp("synced_at");
        return new CampusMediaAssetDto(
                id,
                rs.getString("scope"),
                rs.getString("dept_slug"),
                rs.getString("dept_name"),
                rs.getString("title"),
                rs.getString("description"),
                rs.getString("scene_tag"),
                imageUrl,
                thumbUrl,
                rs.getString("source_page_url"),
                rs.getInt("width"),
                rs.getInt("height"),
                rs.getInt("quality_score"),
                rs.getBoolean("clean_recommended"),
                rs.getBoolean("has_banner_text"),
                rs.getString("source_type"),
                rs.getBoolean("is_active"),
                ts == null ? null : ts.toInstant()
        );
    }

    /**
     * S03 스튜디오 1클릭 "학과 추천 공식 화보 자동 담기" (v5.0).
     *
     * <p>대상 학과의 깔끔한 공식 DSLR/보도자료 실사 사진 최대 {@code limit - 1}장과
     * 충남도립대학교 공식 캠퍼스 항공 전경 1장을 조합해 반환합니다.
     * 홈페이지에 학과 실사가 아직 없는 학과(예: 첨단기술융합학부)는 학교 공식 항공·기숙사·캠퍼스 사진으로 안전 보완하고
     * {@code fallbackUsed = true}와 투명한 안내 메시지를 함께 제공합니다.</p>
     */
    @Transactional(readOnly = true)
    public CampusPhotoRecommendedResponseDto recommendForDepartment(String deptName, int limit) {
        rejectNullByte(deptName);
        int safeLimit = Math.max(1, Math.min(6, limit));
        String rawDept = deptName == null ? "" : deptName.trim();
        String canonicalDept = rawDept.isEmpty() ? "충남도립대학교" : canonicalDepartmentName(rawDept);
        boolean isUniversityWide = "충남도립대학교".equals(canonicalDept)
                || "학교 전체".equals(canonicalDept) || "전체".equals(canonicalDept);

        List<CampusMediaAssetDto> selected = new ArrayList<>();
        java.util.Set<String> seenIds = new java.util.LinkedHashSet<>();
        int deptMatched = 0;

        if (!isUniversityWide) {
            // v7.5: 4장 이상 추천 시 학과 실사 (limit-2)장 + 캠퍼스 항공 전경 1장 + 공식 신축 기숙사(열정관) 1장을 조합해
            // 30초 6컷 영상의 "신축 기숙사" 장면이 실습실 사진으로 오매칭되는 사고를 원천 차단
            int deptTarget = safeLimit >= 4 ? Math.max(1, safeLimit - 2) : Math.max(1, safeLimit - 1);
            List<CampusMediaAssetDto> deptClean = jdbcTemplate.query(
                    "SELECT id, scope, dept_slug, dept_name, title, description, scene_tag, "
                            + "storage_key, thumb_storage_key, source_page_url, width, height, "
                            + "quality_score, clean_recommended, has_banner_text, source_type, is_active, synced_at "
                            + "FROM campus_media_assets "
                            + "WHERE is_active = TRUE AND scope = 'DEPARTMENT' AND dept_name = ? "
                            + "ORDER BY clean_recommended DESC, "
                            + "CASE source_type WHEN 'OFFICIAL_DSLR' THEN 0 WHEN 'MEDIA_PRESS' THEN 1 ELSE 2 END ASC, "
                            + "quality_score DESC, id ASC LIMIT ?",
                    (rs, rn) -> mapRow(rs),
                    canonicalDept, deptTarget);
            for (CampusMediaAssetDto item : deptClean) {
                if (seenIds.add(item.id())) {
                    selected.add(item);
                    deptMatched++;
                }
            }
        }

        // 학교 전체 공식 항공 전경 1장 추가 (캠퍼스 정체성 앵커)
        if (selected.size() < safeLimit) {
            List<CampusMediaAssetDto> aerials = jdbcTemplate.query(
                    "SELECT id, scope, dept_slug, dept_name, title, description, scene_tag, "
                            + "storage_key, thumb_storage_key, source_page_url, width, height, "
                            + "quality_score, clean_recommended, has_banner_text, source_type, is_active, synced_at "
                            + "FROM campus_media_assets "
                            + "WHERE is_active = TRUE AND scope = 'UNIVERSITY' AND scene_tag = 'CAMPUS_AERIAL' "
                            + "ORDER BY clean_recommended DESC, quality_score DESC, id ASC LIMIT 1",
                    (rs, rn) -> mapRow(rs));
            for (CampusMediaAssetDto item : aerials) {
                if (selected.size() >= safeLimit) break;
                if (seenIds.add(item.id())) {
                    selected.add(item);
                }
            }
        }

        // v7.5: 신축 기숙사(열정관·청춘관) 공식 실사 1장 확보 (30초 기숙사 컷 실사 100% 매칭)
        if (selected.size() < safeLimit) {
            List<CampusMediaAssetDto> dorms = jdbcTemplate.query(
                    "SELECT id, scope, dept_slug, dept_name, title, description, scene_tag, "
                            + "storage_key, thumb_storage_key, source_page_url, width, height, "
                            + "quality_score, clean_recommended, has_banner_text, source_type, is_active, synced_at "
                            + "FROM campus_media_assets "
                            + "WHERE is_active = TRUE AND scope = 'UNIVERSITY' AND scene_tag = 'FACILITY' "
                            + "AND (title LIKE '%열정관%' OR title LIKE '%기숙사%' OR title LIKE '%생활관%' OR title LIKE '%청춘관%') "
                            + "ORDER BY CASE WHEN title LIKE '%열정관 외관%' THEN 0 WHEN title LIKE '%열정관%' THEN 1 ELSE 2 END ASC, "
                            + "clean_recommended DESC, quality_score DESC, id ASC LIMIT 1",
                    (rs, rn) -> mapRow(rs));
            for (CampusMediaAssetDto item : dorms) {
                if (selected.size() >= safeLimit) break;
                if (seenIds.add(item.id())) {
                    selected.add(item);
                }
            }
        }

        // 남은 슬롯이 있으면 학교 전체 공식 항공·주요 시설로 안전 보완
        if (selected.size() < safeLimit) {
            List<CampusMediaAssetDto> universityFill = jdbcTemplate.query(
                    "SELECT id, scope, dept_slug, dept_name, title, description, scene_tag, "
                            + "storage_key, thumb_storage_key, source_page_url, width, height, "
                            + "quality_score, clean_recommended, has_banner_text, source_type, is_active, synced_at "
                            + "FROM campus_media_assets "
                            + "WHERE is_active = TRUE AND scope = 'UNIVERSITY' "
                            + "ORDER BY CASE scene_tag WHEN 'CAMPUS_AERIAL' THEN 0 WHEN 'FACILITY' THEN 1 ELSE 2 END ASC, "
                            + "clean_recommended DESC, quality_score DESC, id ASC LIMIT ?",
                    (rs, rn) -> mapRow(rs),
                    safeLimit);
            for (CampusMediaAssetDto item : universityFill) {
                if (selected.size() >= safeLimit) break;
                if (seenIds.add(item.id())) {
                    selected.add(item);
                }
            }
        }

        boolean fallbackUsed = !isUniversityWide && deptMatched == 0;
        String notice;
        if (isUniversityWide) {
            notice = "충남도립대학교 공식 캠퍼스 항공·기숙사·주요 시설 화보 " + selected.size() + "장을 추천했습니다.";
        } else if (fallbackUsed) {
            notice = canonicalDept + "는 현재 대학 홈페이지에 실습 실사가 등록되어 있지 않아 공식 캠퍼스 전경·기숙사 사진 "
                    + selected.size() + "장으로 자동 보완했습니다. 학과 실사가 있다면 내 PC에서 바로 추가해 보세요.";
        } else {
            notice = canonicalDept + " 공식 DSLR·보도 실사 " + deptMatched + "장 + 캠퍼스 전경·기숙사 "
                    + (selected.size() - deptMatched) + "장을 자동 매칭했습니다.";
        }
        return new CampusPhotoRecommendedResponseDto(
                canonicalDept, List.copyOf(selected), deptMatched, fallbackUsed, notice);
    }

    /**
     * 충남도립대학교 14개 학과 스토리텔링 DNA(고3 공감 훅·반전 포인트·공식 팩트·진로 선망·실습복 아크)와
     * 1클릭 Step 1 초안 추천 문구를 반환합니다 (v5.0).
     */
    public DepartmentDnaResponseDto getDepartmentDna(String deptName) {
        rejectNullByte(deptName);
        String canonical = (deptName == null || deptName.isBlank())
                ? "충남도립대학교"
                : canonicalDepartmentName(deptName.trim());
        CnsuDepartmentDnaCatalog.DepartmentDna dna = CnsuDepartmentDnaCatalog.resolve(canonical);
        String attireArc = CnsuDepartmentDnaCatalog.resolvePracticeAttireArcNote(dna.deptName());
        String suggestedTitle = dna.deptName().equals("충남도립대학교")
                ? "등록금 0원 공립대학, 충남도립대학교 2027 수시"
                : dna.deptName() + " — " + (dna.teenHookKo().length() > 36 ? dna.teenHookKo().substring(0, 36) : dna.teenHookKo());
        String suggestedPurpose = "1. [0~3초 현실 공감 훅] " + dna.teenHookKo() + "\n"
                + "2. [3~9초 전공 몰입 액션 L-Cut] " + dna.misconceptionTwistKo() + "\n"
                + "3. [9~15초 숫자 반전·혜택 증거] " + dna.verifiedDeptFactKo() + " · 신입생 등록금 전액장학금(0원)\n"
                + "4. [15~20초 진로 선망·여운 초대] " + dna.careerPayoffKo() + " — 2027 수시 충남도립대학교 " + dna.deptName();
        String suggestedScript = dna.teenHookKo() + " 등록금 0원 공립대에서 " + dna.verifiedDeptFactKo()
                + " " + dna.careerPayoffKo() + ", 2027 수시 충남도립대 " + dna.deptName() + "에서 시작해요!";
        return new DepartmentDnaResponseDto(
                dna.deptName(),
                dna.teenHookKo(),
                dna.misconceptionTwistKo(),
                dna.careerPayoffKo(),
                dna.verifiedDeptFactKo(),
                CnsuDepartmentDnaCatalog.UNIVERSITY_KILLER_FACTS_KO,
                attireArc,
                suggestedTitle,
                suggestedPurpose,
                suggestedScript
        );
    }

    /** 구 학과명 별칭을 공식 cnsu.ac.kr/dept/intro.do 기준 학과명으로 정규화합니다 (v4.2). */
    public static String canonicalDepartmentName(String raw) {
        return switch (raw) {
            case "스마트농업학과", "스마트팜학과" -> "스마트농생명학과";
            case "스마트기술융합학과" -> "첨단기술융합학부";
            default -> raw;
        };
    }

    /** PostgreSQL UTF-8 텍스트 쿼리 진입 전 NUL(\u0000) 바이트를 선제 차단합니다. */
    private static void rejectNullByte(String value) {
        if (value != null && value.indexOf('\u0000') >= 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_CHARACTER",
                    "입력값에 허용되지 않는 제어 문자(NUL)가 포함되어 있습니다.");
        }
    }
}
