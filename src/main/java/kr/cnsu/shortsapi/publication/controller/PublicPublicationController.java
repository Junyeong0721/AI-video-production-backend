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
                    + "r.show_ai_watermark, p.published_at, p.external_url "
                    + "FROM publications p "
                    + "JOIN content_requests r ON r.id = p.request_id ";

    /** 최근 공개 배포 완료된 입시 홍보영상 목록 (최대 12건, 내부 개인정보 미노출 · v2.20) */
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
        // requestId 우선 조회 + publicationId(p.id) 폴백 조회로 외부 공유 링크 호환성 보장 (v2.20)
        List<PublicRow> rows = jdbcTemplate.query(
                SELECT_PUBLIC_COLUMNS
                        + "WHERE (p.request_id = ? OR p.id = ?) AND p.status = 'PUBLISHED' AND r.status = 'PUBLISHED' "
                        + "ORDER BY (CASE WHEN p.request_id = ? THEN 0 ELSE 1 END), p.published_at DESC NULLS LAST, p.id DESC LIMIT 1",
                (rs, rowNum) -> mapPublicRow(rs),
                requestId, requestId, requestId);

        if (rows.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "PUBLICATION_NOT_FOUND",
                    "공개 배포된 입시 홍보영상을 찾을 수 없습니다.");
        }
        return toPublicResponse(rows.get(0), policyService.get());
    }

    private static PublicRow mapPublicRow(java.sql.ResultSet rs) throws java.sql.SQLException {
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
                rs.getString("external_url")
        );
    }

    private PublicPublicationResponseDto toPublicResponse(PublicRow row, SystemPolicyDto policy) {
        List<VersionRow> versions = jdbcTemplate.query(
                "SELECT version, resolution, video_s3_key, video_url, cues_json::text AS cues "
                        + "FROM video_versions WHERE request_id = ? AND version = ? LIMIT 1",
                (rs, rowNum) -> new VersionRow(
                        rs.getInt("version"),
                        VideoResolution.from(rs.getString("resolution")),
                        rs.getString("video_s3_key"),
                        rs.getString("video_url"),
                        rs.getString("cues")
                ),
                row.requestId(), row.currentVersion());
        if (versions.isEmpty()) {
            versions = jdbcTemplate.query(
                    "SELECT version, resolution, video_s3_key, video_url, cues_json::text AS cues "
                            + "FROM video_versions WHERE request_id = ? ORDER BY version DESC LIMIT 1",
                    (rs, rowNum) -> new VersionRow(
                            rs.getInt("version"),
                            VideoResolution.from(rs.getString("resolution")),
                            rs.getString("video_s3_key"),
                            rs.getString("video_url"),
                            rs.getString("cues")
                    ),
                    row.requestId());
        }
        VersionRow ver = versions.isEmpty() ? null : versions.get(0);

        String videoUrl = ver == null ? null : mediaUrlSigner.signUrl(ver.videoUrl(), MediaUrlSigner.PUBLIC_TTL_SECONDS);
        String thumbKey = ver == null ? null : FfmpegVideoComposerService.extractThumbnailKey(ver.videoS3Key());
        String thumbUrl = (thumbKey != null && storageService.exists(thumbKey))
                ? mediaUrlSigner.signUrl("/api/v1/files/" + thumbKey, MediaUrlSigner.PUBLIC_TTL_SECONDS) : null;
        List<SubtitleCueDto> cues = ver == null ? List.of() : parseCues(ver.cuesJson());

        boolean showWatermark = policy.enforceAiWatermark() || row.showAiWatermark();

        return new PublicPublicationResponseDto(
                row.pubId(),
                row.requestId(),
                row.title(),
                row.dept(),
                row.aspectRatio(),
                ver != null && ver.resolution() != null ? ver.resolution() : row.resolution(),
                row.durationSec(),
                ver != null ? ver.version() : row.currentVersion(),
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
                out.add(new SubtitleCueDto(
                        cueIndex,
                        item.path("startSec").asDouble(0.0),
                        item.path("endSec").asDouble(5.0),
                        item.path("sceneLabel").asText(idx + "컷"),
                        item.path("text").asText("")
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
            String externalUrl
    ) {}

    private record VersionRow(
            int version,
            VideoResolution resolution,
            String videoS3Key,
            String videoUrl,
            String cuesJson
    ) {}
}
