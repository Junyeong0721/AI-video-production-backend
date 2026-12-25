package kr.cnsu.shortsapi.admin.service;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import kr.cnsu.shortsapi.admin.dto.ScenarioPresetDto;
import kr.cnsu.shortsapi.admin.dto.ScenarioPresetPhotoDto;
import kr.cnsu.shortsapi.admin.dto.ScenarioPresetRequestDto;
import kr.cnsu.shortsapi.audit.service.AuditLogService;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.common.exception.ApiException;
import kr.cnsu.shortsapi.storage.service.MediaUrlSigner;
import kr.cnsu.shortsapi.user.entity.User;
import kr.cnsu.shortsapi.user.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * S03 스튜디오 · S08 관리자 시나리오 프리셋 CRUD 서비스 (v2.31, V9 {@code scenario_presets}).
 *
 * <ul>
 *   <li>연결 화면/API: {@code AdminScenarioPresetController} ({@code /api/v1/admin/scenario-presets})</li>
 *   <li>연결 DB: {@code scenario_presets} 테이블 ({@link JdbcTemplate} 직접 SQL 사용)</li>
 *   <li>권한 및 운영 규칙:
 *     <ul>
 *       <li>조회: 로그인한 모든 활성 사용자 허용. 단, 비관리자는 숨김({@code active = FALSE}) 프리셋을 볼 수 없도록 강제 필터링합니다.</li>
 *       <li>등록·수정·삭제: 활성 관리자(ADMIN) 전용 + {@link AuditLogService} 감사 로그 기록</li>
 *       <li>최대 등록 한도({@code 50}개), 허용 길이(10/15/20/25/30초), 제어 문자·유니코드 Bidi 문자 차단으로 S03 프롬프트 안전성을 지킵니다.</li>
 *     </ul>
 *   </li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class AdminScenarioPresetService {

    // ==========================================================================
    // 1. 정책 상수 및 의존성
    // ==========================================================================

    private static final Logger log = LoggerFactory.getLogger(AdminScenarioPresetService.class);
    private static final Set<String> VALID_CATEGORIES = Set.of("STORY", "DEPT", "ADMISSION", "CUSTOM");
    private static final Set<Integer> VALID_DURATIONS = Set.of(10, 15, 20, 25, 30);
    private static final Set<String> VALID_SCENE_TAGS = Set.of(
            "CAMPUS_AERIAL", "CAMPUS_EXTERIOR", "CLASSROOM_LAB", "FACILITY", "CHARACTER", "EVENT");
    private static final Set<String> VALID_TVCF_TEMPLATES = Set.of(
            "none", "neon_pop", "studio_frame", "relay_game", "cinema_trailer");
    private static final Set<String> VALID_ASPECT_RATIOS = Set.of("16:9", "9:16");
    private static final Set<String> VALID_BGM_PRESETS = Set.of(
            "none", "campus_bright", "acoustic_calm", "trendy_beat");
    private static final Set<String> VALID_COLOR_LOOKS = Set.of(
            "auto", "none", "clean_campus", "warm_golden", "cinema_2383", "vibrant_pop");
    private static final Pattern HEX_COLOR_PATTERN = Pattern.compile("^#[0-9a-fA-F]{6}$");
    private static final int MAX_PRESET_PHOTOS = 6;
    /** S03 프리셋 선택 UI 가독성과 DB 과부하를 지키기 위한 전체 등록 상한 */
    private static final int MAX_PRESETS = 50;
    private static final DateTimeFormatter KST_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.of("Asia/Seoul"));

    private final JdbcTemplate jdbcTemplate;
    private final AdminGuard adminGuard;
    private final AuditLogService auditLogService;
    private final UserRepository userRepository;
    private final ObjectMapper objectMapper;
    private final MediaUrlSigner mediaUrlSigner;

    // ==========================================================================
    // 2. 시나리오 프리셋 조회 · 등록 · 수정 · 삭제
    // ==========================================================================

    /**
     * 시나리오 프리셋 목록을 {@code sort_order ASC, id ASC} 순으로 조회합니다.
     *
     * <p><strong>보안 규칙:</strong> 요청자가 {@code ADMIN}이 아니면 {@code activeOnlyParam=false}로 호출하더라도
     * 서버에서 강제로 {@code active = TRUE} 조건을 적용해 작성 중이거나 숨긴 프리셋 노출을 막습니다.
     */
    @Transactional(readOnly = true)
    public List<ScenarioPresetDto> list(Long actorId, boolean activeOnlyParam) {
        User actor = userRepository.findById(actorId)
                .filter(User::isActive)
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "로그인이 필요합니다."));
        boolean activeOnly = activeOnlyParam || actor.getRole() != UserRole.ADMIN;
        String sql = activeOnly
                ? "SELECT id, code, label, category, dept, title, purpose, duration_sec, script_text, "
                        + "voice_preset, char_preset, auto_official_photos, preset_photos_json, sort_order, active, updated_at, "
                        + "tvcf_template, subtitle_style, aspect_ratio, bgm_preset, color_look "
                        + "FROM scenario_presets WHERE active = TRUE ORDER BY sort_order ASC, id ASC"
                : "SELECT id, code, label, category, dept, title, purpose, duration_sec, script_text, "
                        + "voice_preset, char_preset, auto_official_photos, preset_photos_json, sort_order, active, updated_at, "
                        + "tvcf_template, subtitle_style, aspect_ratio, bgm_preset, color_look "
                        + "FROM scenario_presets ORDER BY sort_order ASC, id ASC";
        return jdbcTemplate.query(sql, (rs, rowNum) -> mapRow(rs));
    }

    /**
     * 새 시나리오 프리셋을 검증·등록하고 감사 로그를 남깁니다. (관리자 전용)
     *
     * <p>관리자가 생성한 프리셋은 마이그레이션 시드 프리셋과 구분되도록 {@code custom-<12자리HEX>} 고유 코드를 부여합니다.
     */
    @Transactional
    public ScenarioPresetDto create(Long actorId, ScenarioPresetRequestDto req) {
        User actor = adminGuard.requireActiveAdmin(actorId);
        ValidatedPreset v = validate(req);

        // 동시 등록 경합으로 MAX_PRESETS 상한을 넘기지 않도록 트랜잭션 범위 어드바이저리 락 획득
        jdbcTemplate.execute("SELECT pg_advisory_xact_lock(hashtext('scenario_presets_create'))");
        Integer count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM scenario_presets", Integer.class);
        if (count != null && count >= MAX_PRESETS) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "PRESET_LIMIT_EXCEEDED",
                    "시나리오 프리셋은 최대 " + MAX_PRESETS + "개까지 등록할 수 있습니다.");
        }

        String code = "custom-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String photosJson = serializePhotosJson(v.photos());
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO scenario_presets (code, label, category, dept, title, purpose, duration_sec, "
                            + "script_text, voice_preset, char_preset, auto_official_photos, preset_photos_json, "
                            + "sort_order, active, updated_by, tvcf_template, subtitle_style, aspect_ratio, bgm_preset, color_look) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?, ?, ?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, code);
            ps.setString(2, v.label());
            ps.setString(3, v.category());
            ps.setString(4, v.dept());
            ps.setString(5, v.title());
            ps.setString(6, v.purpose());
            ps.setInt(7, v.durationSec());
            ps.setString(8, v.scriptText());
            ps.setString(9, v.voicePreset());
            ps.setString(10, v.charPreset());
            ps.setBoolean(11, v.autoOfficialPhotos());
            ps.setString(12, photosJson);
            ps.setInt(13, v.sortOrder());
            ps.setBoolean(14, v.active());
            ps.setLong(15, actor.getId());
            ps.setString(16, v.tvcfTemplate());
            ps.setString(17, v.subtitleStyle());
            ps.setString(18, v.aspectRatio());
            ps.setString(19, v.bgmPreset());
            ps.setString(20, v.colorLook());
            return ps;
        }, keyHolder);

        Long id = extractGeneratedId(keyHolder);
        auditLogService.record(actor.getId(), actor.getName(), "시나리오 프리셋 등록",
                v.label() + " (" + v.dept() + " · " + v.durationSec() + "초)");
        return loadById(id);
    }

    /**
     * 기존 시나리오 프리셋을 수정합니다. (관리자 전용, 존재하지 않는 ID이면 404 반환)
     */
    @Transactional
    public ScenarioPresetDto update(Long actorId, Long id, ScenarioPresetRequestDto req) {
        User actor = adminGuard.requireActiveAdmin(actorId);
        // 기존 행을 FOR UPDATE로 잠그고 선택 필드(active/sortOrder/autoOfficialPhotos)가 생략(null)되면 기존 값을 보존
        List<ScenarioPresetDto> rows = jdbcTemplate.query(
                "SELECT id, code, label, category, dept, title, purpose, duration_sec, script_text, "
                        + "voice_preset, char_preset, auto_official_photos, preset_photos_json, sort_order, active, updated_at, "
                        + "tvcf_template, subtitle_style, aspect_ratio, bgm_preset, color_look "
                        + "FROM scenario_presets WHERE id = ? FOR UPDATE",
                (rs, rowNum) -> mapRow(rs),
                id);
        if (rows.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "PRESET_NOT_FOUND",
                    "시나리오 프리셋을 찾을 수 없습니다.");
        }
        ScenarioPresetDto existing = rows.get(0);
        ValidatedPreset v = validate(req, existing);
        String photosJson = serializePhotosJson(v.photos());

        jdbcTemplate.update(
                "UPDATE scenario_presets SET label = ?, category = ?, dept = ?, title = ?, purpose = ?, "
                        + "duration_sec = ?, script_text = ?, voice_preset = ?, char_preset = ?, "
                        + "auto_official_photos = ?, preset_photos_json = ?::jsonb, sort_order = ?, active = ?, "
                        + "tvcf_template = ?, subtitle_style = ?, aspect_ratio = ?, bgm_preset = ?, color_look = ?, "
                        + "updated_by = ?, updated_at = NOW() "
                        + "WHERE id = ?",
                v.label(), v.category(), v.dept(), v.title(), v.purpose(),
                v.durationSec(), v.scriptText(), v.voicePreset(), v.charPreset(),
                v.autoOfficialPhotos(), photosJson, v.sortOrder(), v.active(),
                v.tvcfTemplate(), v.subtitleStyle(), v.aspectRatio(), v.bgmPreset(), v.colorLook(),
                actor.getId(), id);
        auditLogService.record(actor.getId(), actor.getName(), "시나리오 프리셋 수정",
                v.label() + " (" + v.dept() + " · " + v.durationSec() + "초 · " + (v.active() ? "활성" : "숨김") + ")");
        return loadById(id);
    }

    /**
     * 지정된 시나리오 프리셋을 원자적으로 삭제하고, 실제 삭제된 행의 이름·부서 스냅샷만 감사 로그에 남깁니다. (관리자 전용)
     */
    @Transactional
    public void delete(Long actorId, Long id) {
        User actor = adminGuard.requireActiveAdmin(actorId);
        List<String[]> deleted = jdbcTemplate.query(
                "DELETE FROM scenario_presets WHERE id = ? RETURNING label, dept",
                (rs, rowNum) -> new String[]{rs.getString("label"), rs.getString("dept")},
                id);
        if (deleted.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "PRESET_NOT_FOUND",
                    "시나리오 프리셋을 찾을 수 없습니다.");
        }
        auditLogService.record(actor.getId(), actor.getName(), "시나리오 프리셋 삭제",
                deleted.get(0)[0] + " (" + deleted.get(0)[1] + ")");
    }

    // ==========================================================================
    // 3. 단건 조회 및 ResultSet 매핑 헬퍼
    // ==========================================================================

    /** PK로 프리셋 단건을 조회하며 없으면 {@code 404 PRESET_NOT_FOUND}를 발생시킵니다. */
    private ScenarioPresetDto loadById(Long id) {
        List<ScenarioPresetDto> rows = jdbcTemplate.query(
                "SELECT id, code, label, category, dept, title, purpose, duration_sec, script_text, "
                        + "voice_preset, char_preset, auto_official_photos, preset_photos_json, sort_order, active, updated_at, "
                        + "tvcf_template, subtitle_style, aspect_ratio, bgm_preset, color_look "
                        + "FROM scenario_presets WHERE id = ?",
                (rs, rowNum) -> mapRow(rs),
                id);
        if (rows.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "PRESET_NOT_FOUND",
                    "시나리오 프리셋을 찾을 수 없습니다.");
        }
        return rows.get(0);
    }

    /** JDBC {@link ResultSet} 한 행을 KST 포맷과 서명 사진 URL이 적용된 {@link ScenarioPresetDto}로 변환합니다. */
    private ScenarioPresetDto mapRow(ResultSet rs) throws SQLException {
        Timestamp updatedAt = rs.getTimestamp("updated_at");
        List<ScenarioPresetPhotoDto> photos = parseAndSignPhotos(rs.getString("preset_photos_json"));
        return new ScenarioPresetDto(
                rs.getLong("id"),
                rs.getString("code"),
                rs.getString("label"),
                rs.getString("category"),
                rs.getString("dept"),
                rs.getString("title"),
                rs.getString("purpose"),
                rs.getInt("duration_sec"),
                rs.getString("script_text"),
                rs.getString("voice_preset"),
                rs.getString("char_preset"),
                rs.getBoolean("auto_official_photos"),
                photos,
                rs.getInt("sort_order"),
                rs.getBoolean("active"),
                updatedAt == null ? "" : KST_FMT.format(updatedAt.toInstant()),
                rs.getString("tvcf_template"),
                rs.getString("subtitle_style"),
                rs.getString("aspect_ratio"),
                rs.getString("bgm_preset"),
                rs.getString("color_look")
        );
    }

    private List<ScenarioPresetPhotoDto> parseAndSignPhotos(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            return List.of();
        }
        try {
            List<ScenarioPresetPhotoDto> parsed = objectMapper.readValue(
                    rawJson, new TypeReference<List<ScenarioPresetPhotoDto>>() {});
            if (parsed == null || parsed.isEmpty()) {
                return List.of();
            }
            List<ScenarioPresetPhotoDto> signed = new ArrayList<>(parsed.size());
            for (ScenarioPresetPhotoDto item : parsed) {
                if (item == null || item.imageUrl() == null || item.imageUrl().isBlank()) {
                    continue;
                }
                String cleanUrl = MediaUrlSigner.stripSignatureQuery(item.imageUrl().trim());
                String outUrl = cleanUrl.startsWith("/api/v1/files/")
                        ? mediaUrlSigner.signUrl(cleanUrl, "photos", 7200L)
                        : cleanUrl;
                signed.add(new ScenarioPresetPhotoDto(
                        item.name(),
                        outUrl,
                        item.sceneTag() == null || item.sceneTag().isBlank() ? "CAMPUS_AERIAL" : item.sceneTag(),
                        item.description() == null ? "" : item.description(),
                        item.color() == null || item.color().isBlank() ? "#1B365D" : item.color()
                ));
            }
            return List.copyOf(signed);
        } catch (Exception e) {
            log.warn("Failed to parse scenario_presets.preset_photos_json: {}", e.getMessage());
            return List.of();
        }
    }

    private String serializePhotosJson(List<ScenarioPresetPhotoDto> photos) {
        if (photos == null || photos.isEmpty()) {
            return "[]";
        }
        try {
            return objectMapper.writeValueAsString(photos);
        } catch (Exception e) {
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "PRESET_PHOTO_SERIALIZE_ERROR",
                    "프리셋 사진 정보를 저장할 수 없습니다.");
        }
    }

    // ==========================================================================
    // 4. 입력 정제 · 제어 문자 차단 · 생성 키 추출 헬퍼
    // ==========================================================================

    /**
     * 요청 DTO의 모든 문자열·카테고리·영상 길이·정렬 순서를 정규화하고 도메인 규칙을 검증합니다.
     */
    private static ValidatedPreset validate(ScenarioPresetRequestDto req) {
        return validate(req, null);
    }

    private static ValidatedPreset validate(ScenarioPresetRequestDto req, ScenarioPresetDto existing) {
        String label = cleanSingleLine(req.label(), "프리셋 이름", 60, true);
        String dept = cleanSingleLine(req.dept(), "학과·부서", 80, true);
        String title = cleanSingleLine(req.title(), "영상 제목", 120, true);
        String purpose = cleanMultiline(req.purpose(), "기획 의도", 2000, true);
        String scriptText = cleanMultiline(req.scriptText(), "추천 대본", 2000, false);
        String voicePreset = cleanSingleLine(req.voicePreset(), "말투·화자 안내", 160, false);
        String charPreset = cleanSingleLine(req.charPreset(), "등장인물·복장 안내", 160, false);

        String category = req.category() == null || req.category().isBlank()
                ? (existing != null ? existing.category() : "CUSTOM")
                : req.category().trim().toUpperCase(Locale.ROOT);
        if (!VALID_CATEGORIES.contains(category)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_CATEGORY",
                    "분류는 STORY, DEPT, ADMISSION, CUSTOM 중 하나여야 합니다.");
        }
        int durationSec = req.durationSec() == null
                ? (existing != null ? existing.durationSec() : 30)
                : req.durationSec();
        if (!VALID_DURATIONS.contains(durationSec)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_DURATION",
                    "영상 길이는 10, 15, 20, 25, 30초 중 하나를 선택해 주세요.");
        }
        boolean autoOfficialPhotos = req.autoOfficialPhotos() != null
                ? req.autoOfficialPhotos()
                : (existing != null && existing.autoOfficialPhotos());
        int sortOrder = req.sortOrder() != null
                ? Math.max(0, Math.min(9999, req.sortOrder()))
                : (existing != null ? existing.sortOrder() : 100);
        boolean active = req.active() != null
                ? req.active()
                : (existing == null || existing.active());
        List<ScenarioPresetPhotoDto> photos = req.photos() != null
                ? sanitizePresetPhotos(req.photos())
                : (existing != null ? sanitizePresetPhotos(existing.photos()) : List.of());

        String tvcfTemplate = normalizeEnumStr(req.tvcfTemplate(), VALID_TVCF_TEMPLATES,
                existing != null ? existing.tvcfTemplate() : "studio_frame");
        String subtitleStyle = cleanSingleLine(
                req.subtitleStyle() != null && !req.subtitleStyle().isBlank()
                        ? req.subtitleStyle().trim().toLowerCase(Locale.ROOT)
                        : (existing != null && existing.subtitleStyle() != null ? existing.subtitleStyle() : "cinema_gradient"),
                "자막 스타일", 32, false);
        String aspectRatio = normalizeEnumStr(req.aspectRatio(), VALID_ASPECT_RATIOS,
                existing != null ? existing.aspectRatio() : "16:9");
        String bgmPreset = normalizeEnumStr(req.bgmPreset(), VALID_BGM_PRESETS,
                existing != null ? existing.bgmPreset() : "none");
        String colorLook = normalizeEnumStr(req.colorLook(), VALID_COLOR_LOOKS,
                existing != null ? existing.colorLook() : "auto");

        return new ValidatedPreset(
                label, category, dept, title, purpose, durationSec,
                scriptText == null ? "" : scriptText,
                voicePreset, charPreset, autoOfficialPhotos, photos, sortOrder, active,
                tvcfTemplate, subtitleStyle == null ? "cinema_gradient" : subtitleStyle,
                aspectRatio, bgmPreset, colorLook);
    }

    private static String normalizeEnumStr(String raw, Set<String> allowed, String fallback) {
        String safeFallback = (fallback != null && allowed.contains(fallback)) ? fallback : allowed.iterator().next();
        if (raw == null || raw.isBlank()) {
            return safeFallback;
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        return allowed.contains(norm) ? norm : safeFallback;
    }

    /**
     * 프리셋별 맞춤 사진 목록(최대 6장)을 검증·정규화합니다.
     * - 교내 공식 샘플({@code /samples/campus/...}) 및 관리자 업로드 로컬 사진({@code /api/v1/files/photos/...})만 허용하며,
     *   서명 쿼리(?exp=...&sig=...)를 제거한 정규 경로만 DB에 저장합니다.
     */
    private static List<ScenarioPresetPhotoDto> sanitizePresetPhotos(List<ScenarioPresetPhotoDto> rawPhotos) {
        if (rawPhotos == null || rawPhotos.isEmpty()) {
            return List.of();
        }
        if (rawPhotos.size() > MAX_PRESET_PHOTOS) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "TOO_MANY_PRESET_PHOTOS",
                    "프리셋 사진은 최대 " + MAX_PRESET_PHOTOS + "장까지 등록할 수 있습니다.");
        }
        List<ScenarioPresetPhotoDto> cleaned = new ArrayList<>(rawPhotos.size());
        Set<String> seenUrls = new LinkedHashSet<>();
        for (ScenarioPresetPhotoDto item : rawPhotos) {
            if (item == null || item.imageUrl() == null || item.imageUrl().isBlank()) {
                continue;
            }
            String stripped = MediaUrlSigner.stripSignatureQuery(item.imageUrl().trim());
            if (!isAllowedPresetPhotoUrl(stripped)) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_PRESET_PHOTO_URL",
                        "프리셋 사진은 교내 공식 사진 또는 업로드된 로컬 사진만 등록할 수 있습니다.");
            }
            if (!seenUrls.add(stripped)) {
                continue;
            }
            String name = cleanSingleLine(
                    item.name() == null || item.name().isBlank() ? derivePhotoName(stripped) : item.name(),
                    "사진 이름", 120, true);
            String rawTag = item.sceneTag() == null ? "" : item.sceneTag().trim().toUpperCase(Locale.ROOT);
            String sceneTag = VALID_SCENE_TAGS.contains(rawTag) ? rawTag : "CAMPUS_AERIAL";
            String desc = cleanSingleLine(item.description(), "사진 설명", 240, false);
            String rawColor = item.color() == null ? "" : item.color().trim();
            String color = HEX_COLOR_PATTERN.matcher(rawColor).matches() ? rawColor : "#1B365D";
            cleaned.add(new ScenarioPresetPhotoDto(name, stripped, sceneTag, desc == null ? "" : desc, color));
        }
        return List.copyOf(cleaned);
    }

    private static boolean isAllowedPresetPhotoUrl(String url) {
        if (url == null || url.isBlank() || url.length() > 400
                || url.contains("..") || url.contains("\\") || hasControlChars(url, false)) {
            return false;
        }
        if (url.startsWith("/samples/campus/") && !url.contains("?") && !url.contains("#")) {
            return url.length() > "/samples/campus/".length();
        }
        if (url.startsWith("/api/v1/files/photos/") && !url.contains("?") && !url.contains("#")) {
            String key = url.substring("/api/v1/files/".length());
            return !key.startsWith("photos/autoref_") && key.length() > "photos/".length();
        }
        if (url.matches("^/api/v1/campus-photos/[A-Za-z0-9._-]{2,120}/image$")) {
            return true;
        }
        return false;
    }

    private static String derivePhotoName(String url) {
        int slash = url.lastIndexOf('/');
        return slash >= 0 && slash + 1 < url.length() ? url.substring(slash + 1) : "campus-photo.jpg";
    }

    /** 단일 행 필드(이름·부서·제목 등)의 공백·길이·제어 문자(줄바꿈 포함 금지)를 검증합니다. */
    private static String cleanSingleLine(String raw, String fieldLabel, int maxLen, boolean required) {
        if (raw == null || raw.isBlank()) {
            if (required) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR",
                        fieldLabel + "을(를) 입력해 주세요.");
            }
            return null;
        }
        String trimmed = raw.trim();
        if (hasControlChars(trimmed, false)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_CHARACTER",
                    fieldLabel + "에 허용되지 않는 제어 문자가 포함되어 있습니다.");
        }
        if (trimmed.length() > maxLen) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR",
                    fieldLabel + "은(는) " + maxLen + "자 이내로 입력해 주세요.");
        }
        return trimmed;
    }

    /** 멀티라인 필드(기획 의도·추천 대본)의 개행을 {@code \n}으로 통일하고 금지 제어 문자를 검사합니다. */
    private static String cleanMultiline(String raw, String fieldLabel, int maxLen, boolean required) {
        if (raw == null || raw.isBlank()) {
            if (required) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR",
                        fieldLabel + "을(를) 입력해 주세요.");
            }
            return "";
        }
        String normalized = raw.replace("\r\n", "\n").replace('\r', '\n').trim();
        if (hasControlChars(normalized, true)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_CHARACTER",
                    fieldLabel + "에 허용되지 않는 제어 문자가 포함되어 있습니다.");
        }
        if (normalized.length() > maxLen) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR",
                    fieldLabel + "은(는) " + maxLen + "자 이내로 입력해 주세요.");
        }
        return normalized;
    }

    /**
     * 허용되지 않는 제어 문자가 포함되어 있는지 검사합니다.
     *
     * <p><strong>보안 이유:</strong> ASCII 제어 문자({@code < 0x20}, {@code 0x7F})뿐만 아니라
     * 유니코드 양방향(Bidi) 오버라이드/격리 문자({@code U+202A..202E}, {@code U+2066..2069})도 함께 차단해
     * 화면 표기 위조(Trojan Source류)와 LLM 프롬프트·자막 렌더링 오작동을 방지합니다.
     */
    private static boolean hasControlChars(String text, boolean allowNewline) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (allowNewline && (c == '\n' || c == '\t')) {
                continue;
            }
            if (Character.isISOControl(c)
                    || c == '\u2028' || c == '\u2029'
                    || c == '\u200E' || c == '\u200F' || c == '\u061C'
                    || (c >= 0x202A && c <= 0x202E) || (c >= 0x2066 && c <= 0x2069)) {
                return true;
            }
        }
        return false;
    }

    /**
     * PostgreSQL JDBC {@link KeyHolder}에서 새로 생성된 {@code id} 값을 안전하게 추출합니다.
     *
     * <p>PostgreSQL 드라이버는 {@code RETURN_GENERATED_KEYS} 사용 시 전체 컬럼 맵을 반환하므로
     * 단일 {@code getKey()}를 호출하기 전에 {@code keys.get("id")}를 우선 확인합니다.
     */
    private static Long extractGeneratedId(KeyHolder keyHolder) {
        Map<String, Object> keys = keyHolder.getKeys();
        if (keys != null && keys.get("id") instanceof Number n) {
            return n.longValue();
        }
        Number key = keyHolder.getKey();
        if (key != null) {
            return key.longValue();
        }
        throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "ID_GENERATION_FAILED",
                "프리셋 ID 생성에 실패했습니다.");
    }

    /** 검증 및 정규화를 마친 시나리오 프리셋 값 묶음(내부 전달용). */
    private record ValidatedPreset(
            String label,
            String category,
            String dept,
            String title,
            String purpose,
            int durationSec,
            String scriptText,
            String voicePreset,
            String charPreset,
            boolean autoOfficialPhotos,
            List<ScenarioPresetPhotoDto> photos,
            int sortOrder,
            boolean active,
            String tvcfTemplate,
            String subtitleStyle,
            String aspectRatio,
            String bgmPreset,
            String colorLook
    ) {}
}
