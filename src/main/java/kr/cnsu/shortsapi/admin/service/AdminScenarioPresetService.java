package kr.cnsu.shortsapi.admin.service;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import kr.cnsu.shortsapi.admin.dto.ScenarioPresetDto;
import kr.cnsu.shortsapi.admin.dto.ScenarioPresetRequestDto;
import kr.cnsu.shortsapi.audit.service.AuditLogService;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.common.exception.ApiException;
import kr.cnsu.shortsapi.user.entity.User;
import kr.cnsu.shortsapi.user.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * S03 스튜디오 · S08 관리자 시나리오 프리셋 CRUD 서비스 (v2.31, V9 scenario_presets).
 * - 조회: 로그인한 모든 활성 사용자 (관리자는 비활성 포함 전체, 일반 사용자는 활성 프리셋만)
 * - 등록·수정·삭제: 관리자 전용 + 감사 로그 기록
 */
@Service
@RequiredArgsConstructor
public class AdminScenarioPresetService {

    private static final Set<String> VALID_CATEGORIES = Set.of("STORY", "DEPT", "ADMISSION", "CUSTOM");
    private static final Set<Integer> VALID_DURATIONS = Set.of(10, 15, 20, 25, 30);
    private static final int MAX_PRESETS = 50;
    private static final DateTimeFormatter KST_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.of("Asia/Seoul"));

    private final JdbcTemplate jdbcTemplate;
    private final AdminGuard adminGuard;
    private final AuditLogService auditLogService;
    private final UserRepository userRepository;

    @Transactional(readOnly = true)
    public List<ScenarioPresetDto> list(Long actorId, boolean activeOnlyParam) {
        User actor = userRepository.findById(actorId)
                .filter(User::isActive)
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "로그인이 필요합니다."));
        boolean activeOnly = activeOnlyParam || actor.getRole() != UserRole.ADMIN;
        String sql = activeOnly
                ? "SELECT id, code, label, category, dept, title, purpose, duration_sec, script_text, "
                        + "voice_preset, char_preset, auto_official_photos, sort_order, active, updated_at "
                        + "FROM scenario_presets WHERE active = TRUE ORDER BY sort_order ASC, id ASC"
                : "SELECT id, code, label, category, dept, title, purpose, duration_sec, script_text, "
                        + "voice_preset, char_preset, auto_official_photos, sort_order, active, updated_at "
                        + "FROM scenario_presets ORDER BY sort_order ASC, id ASC";
        return jdbcTemplate.query(sql, (rs, rowNum) -> mapRow(rs));
    }

    @Transactional
    public ScenarioPresetDto create(Long actorId, ScenarioPresetRequestDto req) {
        User actor = adminGuard.requireActiveAdmin(actorId);
        ValidatedPreset v = validate(req);

        Integer count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM scenario_presets", Integer.class);
        if (count != null && count >= MAX_PRESETS) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "PRESET_LIMIT_EXCEEDED",
                    "시나리오 프리셋은 최대 " + MAX_PRESETS + "개까지 등록할 수 있습니다.");
        }

        String code = "custom-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO scenario_presets (code, label, category, dept, title, purpose, duration_sec, "
                            + "script_text, voice_preset, char_preset, auto_official_photos, sort_order, active, updated_by) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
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
            ps.setInt(12, v.sortOrder());
            ps.setBoolean(13, v.active());
            ps.setLong(14, actor.getId());
            return ps;
        }, keyHolder);

        Long id = extractGeneratedId(keyHolder);
        auditLogService.record(actor.getId(), actor.getName(), "시나리오 프리셋 등록",
                v.label() + " (" + v.dept() + " · " + v.durationSec() + "초)");
        return loadById(id);
    }

    @Transactional
    public ScenarioPresetDto update(Long actorId, Long id, ScenarioPresetRequestDto req) {
        User actor = adminGuard.requireActiveAdmin(actorId);
        ValidatedPreset v = validate(req);

        int updated = jdbcTemplate.update(
                "UPDATE scenario_presets SET label = ?, category = ?, dept = ?, title = ?, purpose = ?, "
                        + "duration_sec = ?, script_text = ?, voice_preset = ?, char_preset = ?, "
                        + "auto_official_photos = ?, sort_order = ?, active = ?, updated_by = ?, updated_at = NOW() "
                        + "WHERE id = ?",
                v.label(), v.category(), v.dept(), v.title(), v.purpose(),
                v.durationSec(), v.scriptText(), v.voicePreset(), v.charPreset(),
                v.autoOfficialPhotos(), v.sortOrder(), v.active(), actor.getId(), id);
        if (updated == 0) {
            throw new ApiException(HttpStatus.NOT_FOUND, "PRESET_NOT_FOUND",
                    "시나리오 프리셋을 찾을 수 없습니다.");
        }
        auditLogService.record(actor.getId(), actor.getName(), "시나리오 프리셋 수정",
                v.label() + " (" + v.dept() + " · " + v.durationSec() + "초 · " + (v.active() ? "활성" : "숨김") + ")");
        return loadById(id);
    }

    @Transactional
    public void delete(Long actorId, Long id) {
        User actor = adminGuard.requireActiveAdmin(actorId);
        ScenarioPresetDto existing = loadById(id);
        jdbcTemplate.update("DELETE FROM scenario_presets WHERE id = ?", id);
        auditLogService.record(actor.getId(), actor.getName(), "시나리오 프리셋 삭제",
                existing.label() + " (" + existing.dept() + ")");
    }

    private ScenarioPresetDto loadById(Long id) {
        List<ScenarioPresetDto> rows = jdbcTemplate.query(
                "SELECT id, code, label, category, dept, title, purpose, duration_sec, script_text, "
                        + "voice_preset, char_preset, auto_official_photos, sort_order, active, updated_at "
                        + "FROM scenario_presets WHERE id = ?",
                (rs, rowNum) -> mapRow(rs),
                id);
        if (rows.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "PRESET_NOT_FOUND",
                    "시나리오 프리셋을 찾을 수 없습니다.");
        }
        return rows.get(0);
    }

    private static ScenarioPresetDto mapRow(ResultSet rs) throws SQLException {
        Timestamp updatedAt = rs.getTimestamp("updated_at");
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
                rs.getInt("sort_order"),
                rs.getBoolean("active"),
                updatedAt == null ? "" : KST_FMT.format(updatedAt.toInstant())
        );
    }

    private static ValidatedPreset validate(ScenarioPresetRequestDto req) {
        String label = cleanSingleLine(req.label(), "프리셋 이름", 60, true);
        String dept = cleanSingleLine(req.dept(), "학과·부서", 80, true);
        String title = cleanSingleLine(req.title(), "영상 제목", 120, true);
        String purpose = cleanMultiline(req.purpose(), "기획 의도", 2000, true);
        String scriptText = cleanMultiline(req.scriptText(), "추천 대본", 2000, false);
        String voicePreset = cleanSingleLine(req.voicePreset(), "말투·화자 안내", 160, false);
        String charPreset = cleanSingleLine(req.charPreset(), "등장인물·복장 안내", 160, false);

        String category = req.category() == null || req.category().isBlank()
                ? "CUSTOM"
                : req.category().trim().toUpperCase(Locale.ROOT);
        if (!VALID_CATEGORIES.contains(category)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_CATEGORY",
                    "분류는 STORY, DEPT, ADMISSION, CUSTOM 중 하나여야 합니다.");
        }
        int durationSec = req.durationSec() == null ? 30 : req.durationSec();
        if (!VALID_DURATIONS.contains(durationSec)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_DURATION",
                    "영상 길이는 10, 15, 20, 25, 30초 중 하나를 선택해 주세요.");
        }
        boolean autoOfficialPhotos = Boolean.TRUE.equals(req.autoOfficialPhotos());
        int sortOrder = req.sortOrder() == null ? 100 : Math.max(0, Math.min(9999, req.sortOrder()));
        boolean active = req.active() == null || req.active();

        return new ValidatedPreset(
                label, category, dept, title, purpose, durationSec,
                scriptText == null ? "" : scriptText,
                voicePreset, charPreset, autoOfficialPhotos, sortOrder, active);
    }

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

    private static boolean hasControlChars(String text, boolean allowNewline) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (allowNewline && (c == '\n' || c == '\t')) {
                continue;
            }
            if ((c < 0x20) || c == 0x7F || (c >= 0x202A && c <= 0x202E) || (c >= 0x2066 && c <= 0x2069)) {
                return true;
            }
        }
        return false;
    }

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
            int sortOrder,
            boolean active
    ) {}
}
