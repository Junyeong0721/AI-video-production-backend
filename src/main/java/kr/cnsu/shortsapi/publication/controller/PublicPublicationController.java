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
 * 대학 홈페이지 · QR 코드 · 외부 공유 페이지({@code /shorts}, {@code /shorts/{requestId}})용 비인증 공개 영상 조회 API.
 *
 * <p>시스템 내 역할 및 연결 구조:
 * <ul>
 *   <li>{@link kr.cnsu.shortsapi.common.config.SecurityConfig}에서 비로그인 GET/HEAD 접근이 허용되며,
 *       {@link kr.cnsu.shortsapi.common.config.ApiRateLimitFilter}의 {@code public} 스코프 속도 제한으로 크롤링을 방어합니다.</li>
 *   <li>DB {@code publications}, {@code content_requests}, {@code video_versions}를 단일 PostgreSQL {@code LATERAL JOIN}으로 조회해
 *       N+1 쿼리를 제거하고, 영상/썸네일 URL에는 {@link MediaUrlSigner#PUBLIC_TTL_SECONDS} 유효기간 서명을 붙여 응답합니다.</li>
 * </ul>
 *
 * <p>보안 및 은닉 규칙:
 * <ul>
 *   <li>{@code publications.status = 'PUBLISHED' AND content_requests.status = 'PUBLISHED'} 두 조건을 모두 만족하는 건만 반환합니다.</li>
 *   <li>미배포·임시저장·검수중·취소·미존재 요청은 모두 동일한 {@code 404 PUBLICATION_NOT_FOUND}로 응답해 내부 리소스 존재 여부를 은닉합니다.</li>
 *   <li>요청자 개인정보(이메일·이름)·내부 프롬프트·비용·검수 의견은 응답 DTO({@link PublicPublicationResponseDto})에서 완전히 제외합니다.</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/public/publications")
@RequiredArgsConstructor
public class PublicPublicationController {

    // ==========================================================================
    // 1. 상수 · 의존성 · 공통 LATERAL JOIN 조회 SQL
    // ==========================================================================

    /** 공개 일시 표시용 한국 표준시(KST) 분 단위 포맷터 */
    private static final DateTimeFormatter KST_MINUTE =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.of("Asia/Seoul"));

    private final JdbcTemplate jdbcTemplate;
    private final AdminPolicyService policyService;
    private final MediaStorageService storageService;
    private final MediaUrlSigner mediaUrlSigner;
    private final ObjectMapper objectMapper;

    /**
     * 배포 이력과 요청 메타정보, 그리고 각 요청의 대표 영상 버전 1건을 단일 쿼리로 조회하는 공통 SELECT 절.
     * {@code LATERAL} 서브쿼리는 {@code r.current_version}과 일치하는 버전을 최우선 선택하고,
     * 없을 경우 가장 최신 버전({@code vv.version DESC})으로 안전하게 폴백합니다.
     */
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

    // ==========================================================================
    // 2. 공개 API 엔드포인트 (목록 · 단건)
    // ==========================================================================

    /**
     * 최근 공개 배포 완료된 입시 홍보영상 목록을 최대 12건 반환합니다 (단일 LATERAL 쿼리 · PII 미노출 · v2.21).
     *
     * <p>동일 요청이 재배포 이력을 여러 건 가질 수 있으므로 여유 있게 24건을 조회한 뒤
     * {@code requestId} 기준으로 최신 1건씩 중복 제거해 최대 12건을 반환합니다.
     */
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
        // 같은 requestId가 중복 게시 이력을 가져도 공개 갤러리 카드에는 최신 1건만 노출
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

    /**
     * 외부 공유 URL({@code /shorts/{requestId}})에 대응하는 단건 공개 영상 상세 정보를 반환합니다.
     *
     * <p>폴백 보안 규칙:
     * 기본 키는 {@code request_id}이지만 구버전 링크 호환을 위해 {@code publication_id(p.id)} 폴백도 지원합니다.
     * 이때 {@code NOT EXISTS (SELECT 1 FROM content_requests cr WHERE cr.id = ?)} 조건을 걸어,
     * 철회/미공개된 요청 ID와 우연히 숫자가 겹치는 다른 영상의 {@code p.id}가 대신 노출되는(ID 가로채기) 버그를 차단합니다.
     */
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

    // ==========================================================================
    // 3. ResultSet 매핑 · 공개 응답 변환(서명 URL/워터마크) · 자막 큐 파서
    // ==========================================================================

    /** DB {@code ResultSet} 한 행을 내부 {@link PublicRow} 레코드로 매핑합니다. */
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

    /**
     * 조회된 DB 행에 공개용 서명 URL(영상·썸네일), 자막 큐 목록, 전역 AI 워터마크 강제 정책을 결합해 최종 DTO를 조립합니다.
     */
    private PublicPublicationResponseDto toPublicResponse(PublicRow row, SystemPolicyDto policy) {
        // 공개 뷰어 재생용 HMAC 서명 URL 발급 (videos 카테고리 고정으로 서명 오라클 차단 · 유효기간 PUBLIC_TTL_SECONDS)
        String videoUrl = row.verUrl() == null ? null
                : mediaUrlSigner.signUrl(row.verUrl(), "videos", MediaUrlSigner.PUBLIC_TTL_SECONDS);
        String thumbKey = row.verKey() == null ? null : FfmpegVideoComposerService.extractThumbnailKey(row.verKey());
        // 스토리지에 실제 썸네일 파일이 존재하는 경우에만 서명 URL 노출 (깨진 이미지 링크 방지)
        String thumbUrl = (thumbKey != null && storageService.exists(thumbKey))
                ? mediaUrlSigner.signUrl("/api/v1/files/" + thumbKey, "videos", MediaUrlSigner.PUBLIC_TTL_SECONDS) : null;
        List<SubtitleCueDto> cues = row.verCues() == null ? List.of() : parseCues(row.verCues());

        // 전역 정책이 AI 워터마크를 강제하거나 개별 요청에 켜져 있으면 공개 플레이어에 워터마크 표시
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

    /**
     * {@code video_versions.cues_json} 문자열을 공개 플레이어용 {@link SubtitleCueDto} 리스트로 파싱합니다.
     * 구버전({@code id})과 신버전({@code index}) 필드명을 모두 수용하며, JSON 손상 시 영상 재생 자체를 막지 않도록 빈 목록으로 폴백합니다.
     */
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

    /** {@code publications + content_requests + video_versions(LATERAL)} 조인 결과를 담는 내부 투영 레코드 */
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
