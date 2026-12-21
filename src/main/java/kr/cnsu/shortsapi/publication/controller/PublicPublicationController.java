package kr.cnsu.shortsapi.publication.controller;

import java.sql.Timestamp;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import kr.cnsu.shortsapi.admin.dto.SystemPolicyDto;
import kr.cnsu.shortsapi.admin.service.AdminPolicyService;
import kr.cnsu.shortsapi.ai.service.FfmpegVideoComposerService;
import kr.cnsu.shortsapi.common.enums.AspectRatioCode;
import kr.cnsu.shortsapi.common.enums.SubtitleStyleCode;
import kr.cnsu.shortsapi.common.enums.VideoResolution;
import kr.cnsu.shortsapi.common.exception.ApiException;
import kr.cnsu.shortsapi.publication.dto.PublicPublicationResponseDto;
import kr.cnsu.shortsapi.request.dto.SubtitleCueDto;
import kr.cnsu.shortsapi.storage.service.MediaStorageService;
import kr.cnsu.shortsapi.storage.service.MediaUrlSigner;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 대학 홈페이지 · QR · 외부 공유용 비인증 공개 영상 조회 API.
 * - GET /api/v1/public/publications/{requestId}
 * - publications.status = 'PUBLISHED' AND content_requests.status = 'PUBLISHED'인 건만 반환하며,
 *   미배포·임시저장·검수중·취소·미존재 요청은 모두 404 NOT_FOUND로 응답해 내부 정보를 은닉합니다.
 */
@RestController
@RequestMapping("/api/v1/public/publications")
@RequiredArgsConstructor
public class PublicPublicationController {

    private static final DateTimeFormatter KST_MINUTE =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.of("Asia/Seoul"));

    private final JdbcTemplate jdbcTemplate;
    private final AdminPolicyService policyService;
    private final MediaStorageService storageService;
    private final MediaUrlSigner mediaUrlSigner;
    private final ObjectMapper objectMapper;

    private static final String SELECT_PUBLIC_COLUMNS =
            "SELECT p.id AS pub_id, r.id AS req_id, r.title, r.dept, r.aspect_ratio, r.resolution, "
                    + "r.duration_sec, r.current_version, r.subtitle_style, r.clarify_answers_json::text AS qa, "
                    + "r.show_ai_watermark, p.published_at, p.external_url, "
                    + "v.version AS ver_num, v.resolution AS ver_res, v.video_s3_key AS ver_key, "
                    + "v.video_url AS ver_url, v.cues_json::text AS ver_cues "
                    + "FROM publications p "
                    + "JOIN content_requests r ON r.id = p.request_id "
                    + "LEFT JOIN LATERAL ("
                    + "  SELECT vv.version, vv.resolution, vv.video_s3_key, vv.video_url, vv.cues_json "
                    + "  FROM video_versions vv WHERE vv.request_id = r.id "
                    + "  ORDER BY (CASE WHEN vv.version = r.current_version THEN 0 ELSE 1 END), vv.version DESC LIMIT 1"
                    + ") v ON TRUE ";

    /** 최근 공개 배포 완료된 입시 홍보영상 목록 (최대 12건, 단일 LATERAL 쿼리로 N+1 제거 · PII 미노출 · v2.21) */
    @GetMapping
    @Transactional(readOnly = true)
    public List<PublicPublicationResponseDto> listPublished() {
        List<PublicRow> rows = jdbcTemplate.query(
                SELECT_PUBLIC_COLUMNS
                        + "WHERE p.status = 'PUBLISHED' AND r.status = 'PUBLISHED' "
                        + "ORDER BY p.published_at DESC NULLS LAST, p.id DESC LIMIT 24",
                (rs, rowNum) -> mapPublicRow(rs));
        if (rows.isEmpty()) {
            return List.of();
        }
        SystemPolicyDto policy = policyService.get();
        List<PublicPublicationResponseDto> result = new ArrayList<>();
        java.util.Set<Long> seenRequestIds = new java.util.HashSet<>();
        for (PublicRow row : rows) {
            if (seenRequestIds.add(row.requestId())) {
                result.add(toPublicResponse(row, policy));
                if (result.size() >= 12) {
                    break;
                }
            }
        }
        return result;
    }

    @GetMapping("/{requestId}")
    @Transactional(readOnly = true)
    public PublicPublicationResponseDto getPublished(@PathVariable Long requestId) {
        // requestId 우선 조회 + publicationId(p.id) 폴백 시 동일 ID의 기존 미공개/철회 요청 가로채기 차단 (v2.21)
        List<PublicRow> rows = jdbcTemplate.query(
                SELECT_PUBLIC_COLUMNS
                        + "WHERE (p.request_id = ? OR (p.id = ? AND NOT EXISTS (SELECT 1 FROM content_requests cr WHERE cr.id = ?))) "
                        + "AND p.status = 'PUBLISHED' AND r.status = 'PUBLISHED' "
                        + "ORDER BY (CASE WHEN p.request_id = ? THEN 0 ELSE 1 END), p.published_at DESC NULLS LAST, p.id DESC LIMIT 1",
                (rs, rowNum) -> mapPublicRow(rs),
                requestId, requestId, requestId, requestId);

        if (rows.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "PUBLICATION_NOT_FOUND",
                    "공개 배포된 입시 홍보영상을 찾을 수 없습니다.");
        }
        return toPublicResponse(rows.get(0), policyService.get());
    }

    private static PublicRow mapPublicRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        Integer verNum = rs.getObject("ver_num") == null ? null : rs.getInt("ver_num");
        String verResRaw = rs.getString("ver_res");
        return new PublicRow(
                rs.getLong("pub_id"),
                rs.getLong("req_id"),
                rs.getString("title"),
                rs.getString("dept"),
                AspectRatioCode.from(rs.getString("aspect_ratio")),
                VideoResolution.from(rs.getString("resolution")),
                rs.getInt("duration_sec"),
                rs.getInt("current_version"),
                SubtitleStyleCode.fromDbWithClarifyJson(rs.getString("subtitle_style"), rs.getString("qa")),
                rs.getBoolean("show_ai_watermark"),
                rs.getTimestamp("published_at"),
                rs.getString("external_url"),
                verNum,
                verResRaw == null ? null : VideoResolution.from(verResRaw),
                rs.getString("ver_key"),
                rs.getString("ver_url"),
                rs.getString("ver_cues")
        );
    }

    private PublicPublicationResponseDto toPublicResponse(PublicRow row, SystemPolicyDto policy) {
        String videoUrl = row.verUrl() == null ? null : mediaUrlSigner.signUrl(row.verUrl(), MediaUrlSigner.PUBLIC_TTL_SECONDS);
        String thumbKey = row.verKey() == null ? null : FfmpegVideoComposerService.extractThumbnailKey(row.verKey());
        String thumbUrl = (thumbKey != null && storageService.exists(thumbKey))
                ? mediaUrlSigner.signUrl("/api/v1/files/" + thumbKey, MediaUrlSigner.PUBLIC_TTL_SECONDS) : null;
        List<SubtitleCueDto> cues = row.verCues() == null ? List.of() : parseCues(row.verCues());

        boolean showWatermark = policy.enforceAiWatermark() || row.showAiWatermark();

        return new PublicPublicationResponseDto(
                row.pubId(),
                row.requestId(),
                row.title(),
                row.dept(),
                row.aspectRatio(),
                row.verRes() != null ? row.verRes() : row.resolution(),
                row.durationSec(),
                row.verNum() != null ? row.verNum() : row.currentVersion(),
                row.publishedAt() == null ? null : KST_MINUTE.format(row.publishedAt().toInstant()),
                row.externalUrl(),
                videoUrl,
                thumbUrl,
                row.subtitleStyle(),
                cues,
                showWatermark,
                policy.aiWatermarkText()
        );
    }

    private List<SubtitleCueDto> parseCues(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            JsonNode arr = objectMapper.readTree(json);
            if (!arr.isArray()) {
                return List.of();
            }
            List<SubtitleCueDto> out = new ArrayList<>();
            int idx = 1;
            for (JsonNode item : arr) {
                int cueIndex = item.has("index")
                        ? item.path("index").asInt(idx)
                        : item.path("id").asInt(idx);
                String rawSpeaker = item.has("speaker") && !item.path("speaker").isNull()
                        ? item.path("speaker").asText(null) : null;
                out.add(new SubtitleCueDto(
                        cueIndex,
                        item.path("startSec").asDouble(0.0),
                        item.path("endSec").asDouble(5.0),
                        item.path("sceneLabel").asText(idx + "컷"),
                        item.path("text").asText(""),
                        SubtitleCueDto.normalizeSpeaker(rawSpeaker)
                ));
                idx++;
            }
            return out;
        } catch (Exception ignored) {
            return List.of();
        }
    }

    private record PublicRow(
            Long pubId,
            Long requestId,
            String title,
            String dept,
            AspectRatioCode aspectRatio,
            VideoResolution resolution,
            int durationSec,
            int currentVersion,
            SubtitleStyleCode subtitleStyle,
            boolean showAiWatermark,
            Timestamp publishedAt,
            String externalUrl,
            Integer verNum,
            VideoResolution verRes,
            String verKey,
            String verUrl,
            String verCues
    ) {}
}
