package kr.cnsu.shortsapi.request.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Path;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import kr.cnsu.shortsapi.admin.dto.RolePermissionsDto;
import kr.cnsu.shortsapi.admin.dto.SystemPolicyDto;
import kr.cnsu.shortsapi.admin.service.AdminGuard;
import kr.cnsu.shortsapi.admin.service.AdminPolicyService;
import kr.cnsu.shortsapi.ai.adapter.ScriptPlannerAdapter;
import kr.cnsu.shortsapi.ai.config.AiPipelineProperties;
import kr.cnsu.shortsapi.ai.service.FfmpegVideoComposerService;
import kr.cnsu.shortsapi.ai.service.SubtitleSrtService;
import kr.cnsu.shortsapi.ai.service.SubtitleTimingAlignerService;
import kr.cnsu.shortsapi.audit.service.AuditLogService;
import kr.cnsu.shortsapi.common.enums.AspectRatioCode;
import kr.cnsu.shortsapi.common.enums.BgmPresetCode;
import kr.cnsu.shortsapi.common.enums.PhotoRole;
import kr.cnsu.shortsapi.common.enums.PipelineStep;
import kr.cnsu.shortsapi.common.enums.ProposalCode;
import kr.cnsu.shortsapi.common.enums.RejectReasonCode;
import kr.cnsu.shortsapi.common.enums.RequestStatus;
import kr.cnsu.shortsapi.common.enums.ReviewDecision;
import kr.cnsu.shortsapi.common.enums.ScriptMode;
import kr.cnsu.shortsapi.common.enums.StepStatus;
import kr.cnsu.shortsapi.common.enums.SubtitleStyleCode;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.common.enums.VideoResolution;
import kr.cnsu.shortsapi.common.exception.ApiException;
import kr.cnsu.shortsapi.notification.service.NotificationService;
import kr.cnsu.shortsapi.request.dto.BulkDeleteRequestDto;
import kr.cnsu.shortsapi.request.dto.ClarifyRequestDto;
import kr.cnsu.shortsapi.request.dto.ClarifyResponseDto;
import kr.cnsu.shortsapi.request.dto.ContentRequestResponseDto;
import kr.cnsu.shortsapi.request.dto.VideoVersionPlanSnapshotDto;
import kr.cnsu.shortsapi.request.dto.DashboardSummaryResponseDto;
import kr.cnsu.shortsapi.request.dto.DownloadUrlResponseDto;
import kr.cnsu.shortsapi.request.dto.GenerateProposalsRequestDto;
import kr.cnsu.shortsapi.request.dto.GenerateProposalsResponseDto;
import kr.cnsu.shortsapi.request.dto.PartialRegenRequestDto;
import kr.cnsu.shortsapi.request.dto.ProposalSceneDto;
import kr.cnsu.shortsapi.request.dto.ProposalVariantDto;
import kr.cnsu.shortsapi.request.dto.RequestDocumentDto;
import kr.cnsu.shortsapi.request.dto.RequestPhotoDto;
import kr.cnsu.shortsapi.request.dto.RequestProgressResponseDto;
import kr.cnsu.shortsapi.request.dto.RequestUpsertRequestDto;
import kr.cnsu.shortsapi.request.dto.ReviewEntryDto;
import kr.cnsu.shortsapi.request.dto.SelectProposalRequestDto;
import kr.cnsu.shortsapi.request.dto.StepStateDto;
import kr.cnsu.shortsapi.request.dto.SubmitReviewRequestDto;
import kr.cnsu.shortsapi.request.dto.SubtitleCueDto;
import kr.cnsu.shortsapi.request.dto.UpdateProposalRequestDto;
import kr.cnsu.shortsapi.request.dto.UpdateProposalSceneItemDto;
import kr.cnsu.shortsapi.request.dto.UpdateSubtitlesRequestDto;
import kr.cnsu.shortsapi.request.dto.VideoVersionDto;
import kr.cnsu.shortsapi.storage.service.MediaStorageService;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * S02 대시보드 · S03~S06 영상 요청 / 첨부 / 시안 선택 / 진행 / 검수 핵심 서비스.
 * - AI 외부 모델 호출(clarify / proposals 생성 / Kling 렌더링 워커)을 제외한
 *   모든 요청 상태 전이·RBAC·비용 가드레일·DB 영속화를 처리합니다.
 */
@Service
@RequiredArgsConstructor
public class ContentRequestService {

    private static final Logger log = LoggerFactory.getLogger(ContentRequestService.class);
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final DateTimeFormatter KST_MINUTE =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(KST);
    private static final Set<Integer> ALLOWED_DURATIONS = Set.of(10, 15, 20, 25, 30);
    private static final Set<RequestStatus> EDITABLE_STATUSES = EnumSet.of(
            RequestStatus.DRAFT, RequestStatus.PROPOSAL_READY, RequestStatus.REJECTED);
    private static final Set<RequestStatus> NON_DELETABLE_STATUSES = EnumSet.of(
            RequestStatus.QUEUED, RequestStatus.GENERATING, RequestStatus.PUBLISH_SCHEDULED, RequestStatus.PUBLISHED);
    private static final Set<RequestStatus> REQUESTER_DELETABLE_STATUSES = EnumSet.of(
            RequestStatus.DRAFT, RequestStatus.PROPOSAL_READY, RequestStatus.CANCELED);
    private static final List<PipelineStep> ORDERED_STEPS = List.of(
            PipelineStep.SCRIPT, PipelineStep.TTS, PipelineStep.CLIPS,
            PipelineStep.SUBTITLE, PipelineStep.COMPOSE);
    private static final int MAX_PAGE_SIZE = 200;
    private static final long IDEMPOTENCY_TTL_SECONDS = 300L;
    private static final int MAX_IDEMPOTENCY_ENTRIES = 1000;
    private static final int MAX_IDEMPOTENCY_KEY_LEN = 128;
    private static final int SUBTITLE_LOCK_STRIPES = 256;
    private static final BigDecimal PROPOSAL_GENERATION_EST_COST = new BigDecimal("0.01");
    private static final Pattern SAFE_LOCAL_IMAGE_FILENAME = Pattern.compile("^[A-Za-z0-9._-]{1,120}$");
    private static final Set<String> SAFE_PHOTO_EXTENSIONS = Set.of(".jpg", ".jpeg", ".png", ".webp");
    private static final Set<String> SAFE_SAMPLE_EXTENSIONS = Set.of(".jpg", ".jpeg", ".png", ".webp", ".svg");

    private final JdbcTemplate jdbcTemplate;
    private final UserRepository userRepository;
    private final AdminGuard adminGuard;
    private final AdminPolicyService policyService;
    private final AuditLogService auditLogService;
    private final NotificationService notificationService;
    private final MediaStorageService storageService;
    private final MediaUrlSigner mediaUrlSigner;
    private final ScriptPlannerAdapter scriptPlannerAdapter;
    private final SubtitleSrtService subtitleSrtService;
    private final SubtitleTimingAlignerService subtitleTimingAlignerService;
    private final FfmpegVideoComposerService composerService;
    private final AiPipelineProperties aiProperties;
    private final ObjectMapper objectMapper;
    private final PlatformTransactionManager transactionManager;

    private final Map<String, IdempotentEntry> idempotencyCache = new ConcurrentHashMap<>();
    /** 동일 요청에 대한 동시 POST /proposals 중복 과금 차단용 인플라이트 집합 (QA10 P2-7) */
    private final Set<Long> activeProposalRequests = ConcurrentHashMap.newKeySet();
    /** 동일 요청에 대한 동시 POST /regenerate LLM/비용 경합 차단용 인플라이트 집합 (v2.22) */
    private final Set<Long> activePartialRegenRequests = ConcurrentHashMap.newKeySet();
    /** 고정 크기 256-스트라이프 자막 재합성 락 (무제한 requestId 힙 고갈 DoS 원천 차단 — QA13 P1-5) */
    private final Object[] subtitleEditLockStripes = createLockStripes();

    private static Object[] createLockStripes() {
        Object[] stripes = new Object[SUBTITLE_LOCK_STRIPES];
        for (int i = 0; i < stripes.length; i++) {
            stripes[i] = new Object();
        }
        return stripes;
    }

    // =========================================================================
    // S02 대시보드 요약
    // =========================================================================

    @Transactional(readOnly = true)
    public DashboardSummaryResponseDto dashboardSummary(Long actorId) {
        User actor = loadActiveUser(actorId);
        SystemPolicyDto policy = policyService.get();

        Map<String, Long> countsByStatus = new HashMap<>();
        boolean viewAll = canViewAllRequests(actor);
        String countSql = viewAll
                ? "SELECT status, COUNT(*) AS cnt FROM content_requests GROUP BY status"
                : "SELECT status, COUNT(*) AS cnt FROM content_requests WHERE requester_id = ? GROUP BY status";
        if (!viewAll) {
            jdbcTemplate.query(countSql, rs -> {
                countsByStatus.put(rs.getString("status"), rs.getLong("cnt"));
            }, actor.getId());
        } else {
            jdbcTemplate.query(countSql, rs -> {
                countsByStatus.put(rs.getString("status"), rs.getLong("cnt"));
            });
        }

        long generating = countsByStatus.getOrDefault(RequestStatus.QUEUED.name(), 0L)
                + countsByStatus.getOrDefault(RequestStatus.GENERATING.name(), 0L);
        long reviewPending = countsByStatus.getOrDefault(RequestStatus.REVIEW_PENDING.name(), 0L);
        long publishPending = countsByStatus.getOrDefault(RequestStatus.PUBLISH_PENDING.name(), 0L)
                + countsByStatus.getOrDefault(RequestStatus.PUBLISH_SCHEDULED.name(), 0L);
        long published = countsByStatus.getOrDefault(RequestStatus.PUBLISHED.name(), 0L);
        long failed = countsByStatus.getOrDefault(RequestStatus.FAILED.name(), 0L);

        BigDecimal monthlySpent = calculateCurrentMonthSpentUsd().setScale(2, RoundingMode.HALF_UP);
        List<ContentRequestResponseDto> recent = list(actorId, null, null, null, "latest", 0, 12);

        return new DashboardSummaryResponseDto(
                generating,
                reviewPending,
                publishPending,
                published,
                failed,
                monthlySpent,
                policy.monthlyBudgetUsd(),
                recent
        );
    }

    // =========================================================================
    // S04 목록 · 단건 조회
    // =========================================================================

    @Transactional(readOnly = true)
    public List<ContentRequestResponseDto> list(
            Long actorId,
            String q,
            String dept,
            RequestStatus status,
            String sort,
            Integer page,
            Integer size
    ) {
        User actor = loadActiveUser(actorId);
        int pageSize = size == null || size < 1 ? 100 : Math.min(size, MAX_PAGE_SIZE);
        int pageNo = page == null || page < 0 ? 0 : Math.min(page, 500);

        StringBuilder sql = new StringBuilder("SELECT * FROM content_requests WHERE 1=1");
        List<Object> args = new ArrayList<>();

        if (!canViewAllRequests(actor)) {
            sql.append(" AND requester_id = ?");
            args.add(actor.getId());
        }
        if (dept != null && !dept.isBlank() && !"ALL".equalsIgnoreCase(dept)) {
            if (dept.indexOf('\u0000') >= 0) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_CHARACTER",
                        "검색 조건에 허용되지 않는 제어 문자(NUL)가 포함되어 있습니다.");
            }
            sql.append(" AND dept = ?");
            args.add(dept.trim());
        }
        if (status != null) {
            sql.append(" AND status = ?");
            args.add(status.name());
        }
        if (q != null && !q.isBlank()) {
            if (q.indexOf('\u0000') >= 0) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_CHARACTER",
                        "검색어에 허용되지 않는 제어 문자(NUL)가 포함되어 있습니다.");
            }
            String trimmedQ = q.trim();
            if (trimmedQ.length() > 100) {
                trimmedQ = trimmedQ.substring(0, 100);
            }
            sql.append(" AND (title ILIKE ? ESCAPE '\\' OR dept ILIKE ? ESCAPE '\\' OR requester_name ILIKE ? ESCAPE '\\' OR purpose ILIKE ? ESCAPE '\\')");
            String like = "%" + escapeLike(trimmedQ) + "%";
            args.add(like);
            args.add(like);
            args.add(like);
            args.add(like);
        }

        String orderClause = switch (sort == null ? "latest" : sort.trim().toLowerCase()) {
            case "date" -> " ORDER BY desired_publish_date ASC, updated_at DESC, id DESC";
            case "cost" -> " ORDER BY total_cost_usd DESC, updated_at DESC, id DESC";
            default -> " ORDER BY updated_at DESC, id DESC";
        };
        sql.append(orderClause).append(" LIMIT ? OFFSET ?");
        args.add(pageSize);
        args.add((long) pageNo * pageSize);

        List<RequestRow> rows = jdbcTemplate.query(sql.toString(), (rs, rowNum) -> mapRequestRow(rs), args.toArray());
        return hydrateAll(rows);
    }

    @Transactional(readOnly = true)
    public ContentRequestResponseDto getById(Long actorId, Long requestId) {
        User actor = loadActiveUser(actorId);
        RequestRow row = loadRequestRow(requestId);
        enforceCanView(actor, row);
        return hydrateOne(row);
    }

    // =========================================================================
    // S03 요청 생성 · 수정 · 복제 · 삭제 · 취소
    // =========================================================================

    @Transactional
    public ContentRequestResponseDto create(
            Long actorId,
            RequestUpsertRequestDto dto,
            String idempotencyKey
    ) {
        User actor = loadActiveUser(actorId);
        requireCreatorRole(actor);

        String cacheKey = null;
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            String trimmedKey = idempotencyKey.trim();
            if (trimmedKey.length() <= MAX_IDEMPOTENCY_KEY_LEN) {
                cacheKey = actor.getId() + ":" + trimmedKey;
                IdempotentEntry existing = idempotencyCache.get(cacheKey);
                if (existing != null) {
                    if (Instant.now().isBefore(existing.expiresAt())) {
                        RequestRow cachedRow = findRequestRow(existing.requestId());
                        if (cachedRow != null) {
                            return hydrateOne(cachedRow);
                        }
                    } else {
                        idempotencyCache.remove(cacheKey, existing);
                    }
                }
            }
        }

        ValidatedUpsert valid = validateUpsert(dto, true);
        SystemPolicyDto policy = policyService.get();
        boolean effectiveWatermark = policy.enforceAiWatermark() || dto.showAiWatermark();

        RequestStatus initialStatus = normalizeCreateStatus(dto.status());
        if (initialStatus == RequestStatus.QUEUED) {
            enforceBudgetBeforeEnqueue(BigDecimal.ZERO, valid.resolution(), valid.durationSec(), policy);
        }

        // 동시 요청·삭제 간 AB-BA 데드락 방지를 위해 uploaded_media 행 잠금을 오름차순으로 통합 선획득 (v2.25)
        prelockUploadedMediaKeysForUpdate(null, dto.photos(), dto.proposals());
        // 요청 생성 전 첨부 사진의 교차 사용자 storage_key 하이재킹 차단 (QA13 P0-1)
        assertPhotoListAllowed(actor, null, dto.photos());
        String thumbImageUrl = resolveThumbImageUrl(dto.photos(), null);
        String clarifyJson = serializeClarifyWithMeta(
                dto.clarifyAnswers(), null, valid.subtitleStyle(), null, dto.includeEndingCard());
        String factsJson = toJson(dto.selectedFacts() == null ? List.of() : dto.selectedFacts());
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO content_requests ("
                            + "title, dept, requester_id, requester_name, purpose, duration_sec, "
                            + "resolution, aspect_ratio, bgm_preset, script_mode, script_text, "
                            + "tts_voice, subtitle_style, show_ai_watermark, desired_publish_date, "
                            + "status, current_version, total_cost_usd, thumb_color, thumb_image_url, "
                            + "selected_proposal_id, clarify_answers_json, selected_facts_json"
                            + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, 0.0000, ?, ?, ?, ?::jsonb, ?::jsonb)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, valid.title());
            ps.setString(2, valid.dept());
            ps.setLong(3, actor.getId());
            ps.setString(4, actor.getName());
            ps.setString(5, valid.purpose());
            ps.setShort(6, (short) valid.durationSec());
            ps.setString(7, valid.resolution().getCode());
            ps.setString(8, valid.aspectRatio().getCode());
            ps.setString(9, valid.bgmPreset().getCode());
            ps.setString(10, valid.scriptMode().name());
            ps.setString(11, valid.scriptText());
            ps.setString(12, valid.ttsVoice());
            ps.setString(13, valid.subtitleStyle().toDbColumnCode());
            ps.setBoolean(14, effectiveWatermark);
            ps.setDate(15, Date.valueOf(valid.desiredPublishDate()));
            ps.setString(16, initialStatus.name());
            ps.setString(17, "#1B365D");
            ps.setString(18, thumbImageUrl);
            ps.setString(19, null);
            ps.setString(20, clarifyJson);
            ps.setString(21, factsJson);
            return ps;
        }, keyHolder);

        Long requestId = extractGeneratedId(keyHolder);
        syncInitialDocuments(requestId, dto.documents());
        Map<String, String> photoIdMap = syncPhotos(actor, requestId, dto.photos());
        String mappedSelectedProposalId = (dto.proposals() != null && !dto.proposals().isEmpty())
                ? syncProposals(actor, requestId, dto.proposals(), dto.selectedProposalId(), photoIdMap, valid.aspectRatio(), valid.durationSec())
                : null;
        if (mappedSelectedProposalId != null) {
            jdbcTemplate.update(
                    "UPDATE content_requests SET selected_proposal_id = ? WHERE id = ?",
                    mappedSelectedProposalId, requestId);
        }
        initializeSteps(requestId, initialStatus);

        if (initialStatus == RequestStatus.QUEUED) {
            assertProposalMatchesDuration(requestId, mappedSelectedProposalId, valid.durationSec());
            enqueuePipelineJob(requestId, 1, "FULL", null, List.of(), valid.resolution());
            auditLogService.record(actor.getId(), actor.getName(), "영상 제작 요청", "#" + requestId + " " + valid.title());
        } else {
            auditLogService.record(actor.getId(), actor.getName(), "영상 요청 저장", "#" + requestId + " " + valid.title());
        }

        if (cacheKey != null) {
            recordIdempotencyEntry(cacheKey, requestId);
        }

        return hydrateOne(loadRequestRow(requestId));
    }

    @Transactional
    public ContentRequestResponseDto update(Long actorId, Long requestId, RequestUpsertRequestDto dto) {
        User actor = loadActiveUser(actorId);
        requireCreatorRole(actor);
        RequestRow row = loadRequestRowForUpdate(requestId);
        enforceCanEdit(actor, row);

        ValidatedUpsert valid = validateUpsert(dto, false);
        SystemPolicyDto policy = policyService.get();
        boolean effectiveWatermark = policy.enforceAiWatermark() || dto.showAiWatermark();

        RequestStatus nextStatus = resolveUpdateStatus(row.status(), dto.status());
        boolean transitioningToQueued = nextStatus == RequestStatus.QUEUED && row.status() != RequestStatus.QUEUED;
        if (transitioningToQueued) {
            ensureNoActivePipelineJob(requestId);
            enforceBudgetBeforeEnqueue(row.totalCostUsd(), valid.resolution(), valid.durationSec(), policy);
        }

        // 교차 단계 AB-BA 데드락 차단: dto.photos(), 기존 request_assets, dto.proposals()의 모든 photos/* 키를 단일 오름차순으로 선잠금 (v2.24)
        prelockUploadedMediaKeysForUpdate(requestId, dto.photos(), dto.proposals());

        // 커버 사진(thumb_image_url) 교체를 먼저 반영해야 미참조 파일 즉시 정리에서 걸리지 않음 (QA14 P2-3)
        String thumbImageUrl;
        if (dto.photos() == null) {
            thumbImageUrl = row.thumbImageUrl();
        } else if (dto.photos().isEmpty()) {
            thumbImageUrl = null;
        } else {
            assertPhotoListAllowed(actor, requestId, dto.photos());
            thumbImageUrl = resolveThumbImageUrl(dto.photos(), null);
        }
        if (dto.photos() != null) {
            jdbcTemplate.update(
                    "UPDATE content_requests SET thumb_image_url = ?, updated_at = NOW() WHERE id = ?",
                    thumbImageUrl, requestId);
        }
        Set<String> deferredRemovedPhotoKeys = new LinkedHashSet<>();
        Map<String, String> photoIdMap = dto.photos() != null
                ? syncPhotos(actor, requestId, dto.photos(), deferredRemovedPhotoKeys)
                : Map.of();

        String mappedSelectedProposalId = row.selectedProposalId();
        if (dto.proposals() != null) {
            mappedSelectedProposalId = syncProposals(
                    actor, requestId, dto.proposals(), dto.selectedProposalId(), photoIdMap, valid.aspectRatio(), valid.durationSec());
        } else {
            if (valid.durationSec() < row.durationSec()) {
                // 영상 길이를 단축하면서 proposals를 생략한 경우 초과 컷을 정리해 2배 예산 우회·자막 길이 초과 차단
                jdbcTemplate.update(
                        "DELETE FROM proposal_scenes ps USING request_proposals rp "
                                + "WHERE ps.proposal_id = rp.id AND rp.request_id = ? AND ps.scene_no > ?",
                        requestId, cutCountForDuration(valid.durationSec()));
            }
            if (valid.aspectRatio() != row.aspectRatio()) {
                // 화면비율(16:9 <-> 9:16) 변경 시 기존 시안 컷의 영문 프롬프트 비율 토큰 동기화 (v2.28)
                resyncProposalSceneAspectRatio(requestId, valid.aspectRatio());
            }
            if (dto.selectedProposalId() != null) {
                String candidate = dto.selectedProposalId().trim();
                if (candidate.isEmpty()) {
                    mappedSelectedProposalId = null;
                } else {
                    Integer ownedProposal = jdbcTemplate.queryForObject(
                            "SELECT COUNT(*) FROM request_proposals WHERE id = ? AND request_id = ?",
                            Integer.class, candidate, requestId);
                    if (ownedProposal == null || ownedProposal == 0) {
                        throw new ApiException(HttpStatus.NOT_FOUND, "PROPOSAL_NOT_FOUND",
                                "선택한 시안을 찾을 수 없습니다.");
                    }
                    mappedSelectedProposalId = candidate;
                }
            }
            if (valid.durationSec() > row.durationSec() && !transitioningToQueued) {
                int expectedCuts = cutCountForDuration(valid.durationSec());
                // 길이 확장 저장 시 새 길이(expectedCuts)보다 컷 수가 부족한 구 시안을 정리해 selectProposal/재요청 우회 차단 (v2.28)
                jdbcTemplate.update(
                        "DELETE FROM request_proposals rp WHERE rp.request_id = ? "
                                + "AND (SELECT COUNT(*) FROM proposal_scenes ps WHERE ps.proposal_id = rp.id) < ?",
                        requestId, expectedCuts);
                if (mappedSelectedProposalId != null) {
                    Integer stillExists = jdbcTemplate.queryForObject(
                            "SELECT COUNT(*) FROM request_proposals WHERE id = ? AND request_id = ?",
                            Integer.class, mappedSelectedProposalId, requestId);
                    if (stillExists == null || stillExists == 0) {
                        mappedSelectedProposalId = null;
                    }
                }
                if (nextStatus == RequestStatus.PROPOSAL_READY) {
                    Integer remaining = jdbcTemplate.queryForObject(
                            "SELECT COUNT(*) FROM request_proposals WHERE request_id = ?",
                            Integer.class, requestId);
                    if (remaining == null || remaining == 0) {
                        nextStatus = RequestStatus.DRAFT;
                    }
                }
            }
        }
        if (transitioningToQueued) {
            assertProposalMatchesDuration(requestId, mappedSelectedProposalId, valid.durationSec());
        }
        // syncProposals 완료 후 제거된 사진의 미참조 여부를 판정해 proposal_scenes 구 참조로 인한 지연 정리 해소 (v2.24)
        cleanupUnreferencedRemovedPhotos(deferredRemovedPhotoKeys);

        String clarifyJson = serializeClarifyWithMeta(
                dto.clarifyAnswers() != null ? dto.clarifyAnswers() : parseClarifyAnswers(row.clarifyAnswersJson()),
                row.clarifyAnswersJson(),
                valid.subtitleStyle(),
                null,
                dto.includeEndingCard());
        String factsJson = dto.selectedFacts() != null
                ? toJson(dto.selectedFacts())
                : (row.selectedFactsJson() == null || row.selectedFactsJson().isBlank() ? "[]" : row.selectedFactsJson());

        int targetVersion = row.currentVersion();
        if (transitioningToQueued
                && (row.status() == RequestStatus.REJECTED || hasExistingVideoVersion(requestId, row.currentVersion()))) {
            targetVersion = row.currentVersion() + 1;
        }

        jdbcTemplate.update(
                "UPDATE content_requests SET title = ?, dept = ?, purpose = ?, duration_sec = ?, "
                        + "resolution = ?, aspect_ratio = ?, bgm_preset = ?, script_mode = ?, "
                        + "script_text = ?, tts_voice = ?, subtitle_style = ?, show_ai_watermark = ?, "
                        + "desired_publish_date = ?, status = ?, current_version = ?, thumb_image_url = ?, "
                        + "selected_proposal_id = ?, clarify_answers_json = ?::jsonb, "
                        + "selected_facts_json = ?::jsonb, updated_at = NOW() WHERE id = ?",
                valid.title(), valid.dept(), valid.purpose(), (short) valid.durationSec(),
                valid.resolution().getCode(), valid.aspectRatio().getCode(), valid.bgmPreset().getCode(),
                valid.scriptMode().name(), valid.scriptText(), valid.ttsVoice(),
                valid.subtitleStyle().toDbColumnCode(), effectiveWatermark,
                Date.valueOf(valid.desiredPublishDate()), nextStatus.name(), targetVersion, thumbImageUrl,
                mappedSelectedProposalId, clarifyJson, factsJson, requestId);

        if (transitioningToQueued) {
            initializeSteps(requestId, RequestStatus.QUEUED);
            enqueuePipelineJob(requestId, targetVersion, "FULL", null, List.of(), valid.resolution());
            auditLogService.record(actor.getId(), actor.getName(), "영상 제작 재요청",
                    "#" + requestId + " v" + targetVersion + " " + valid.title());
        } else {
            auditLogService.record(actor.getId(), actor.getName(), "영상 요청 수정", "#" + requestId + " " + valid.title());
        }

        return hydrateOne(loadRequestRow(requestId));
    }

    @Transactional
    public ContentRequestResponseDto duplicate(Long actorId, Long requestId) {
        User actor = loadActiveUser(actorId);
        requireCreatorRole(actor);
        // 동시 bulkDelete()의 공유 사진 조기 삭제 레이스를 막기 위해 원본 요청 행 잠금
        RequestRow src = loadRequestRowForUpdate(requestId);
        // 타인 요청의 첨부 사진·문서 복제 및 uploaded_media 소유권 승격 차단 (v2.25)
        if (actor.getRole() != UserRole.ADMIN && !actor.getId().equals(src.requesterId())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "본인이 작성한 요청만 복제할 수 있습니다.");
        }

        // 첨부 사진 메타데이터를 먼저 조회해 렌더 비디오 썸네일(/api/v1/files/videos/...) 오염 없이 복제 썸네일 산출 (v2.25)
        List<Map<String, Object>> srcAssets = jdbcTemplate.queryForList(
                "SELECT name, color, storage_key, image_url, mime_type, size_bytes, role, scene_tag, description FROM request_assets "
                        + "WHERE request_id = ? ORDER BY sort_order ASC, created_at ASC",
                src.id());
        String duplicatedThumbUrl = null;
        for (Map<String, Object> asset : srcAssets) {
            String candidate = (String) asset.get("image_url");
            if (candidate != null && !candidate.isBlank() && isSafeImageUrl(candidate.trim())) {
                duplicatedThumbUrl = candidate.trim();
                break;
            }
        }
        if (duplicatedThumbUrl == null && src.thumbImageUrl() != null) {
            String rawThumb = MediaUrlSigner.stripSignatureQuery(src.thumbImageUrl().trim());
            if (!rawThumb.startsWith("/api/v1/files/videos/") && isSafeImageUrl(rawThumb)) {
                duplicatedThumbUrl = rawThumb;
            }
        }
        final String finalDuplicatedThumbUrl = duplicatedThumbUrl;

        SystemPolicyDto policy = policyService.get();
        LocalDate today = LocalDate.now(KST);
        LocalDate safeDate = src.desiredPublishDate().isBefore(today)
                ? today.plusDays(7)
                : src.desiredPublishDate();
        String copyTitle = truncate(src.title() + " (복사본)", 160);

        String srcClarifyJson = src.clarifyAnswersJson() == null || src.clarifyAnswersJson().isBlank()
                ? "{}" : src.clarifyAnswersJson();
        String srcFactsJson = src.selectedFactsJson() == null || src.selectedFactsJson().isBlank()
                ? "[]" : src.selectedFactsJson();

        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO content_requests ("
                            + "title, dept, requester_id, requester_name, purpose, duration_sec, "
                            + "resolution, aspect_ratio, bgm_preset, script_mode, script_text, "
                            + "tts_voice, subtitle_style, show_ai_watermark, desired_publish_date, "
                            + "status, current_version, total_cost_usd, thumb_color, thumb_image_url, "
                            + "clarify_answers_json, selected_facts_json"
                            + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'DRAFT', 1, 0.0000, ?, ?, ?::jsonb, ?::jsonb)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, copyTitle);
            ps.setString(2, src.dept());
            ps.setLong(3, actor.getId());
            ps.setString(4, actor.getName());
            ps.setString(5, src.purpose());
            ps.setShort(6, (short) src.durationSec());
            ps.setString(7, src.resolution().getCode());
            ps.setString(8, src.aspectRatio().getCode());
            ps.setString(9, src.bgmPreset().getCode());
            ps.setString(10, src.scriptMode().name());
            ps.setString(11, src.scriptText());
            ps.setString(12, src.ttsVoice());
            ps.setString(13, src.subtitleStyle().toDbColumnCode());
            ps.setBoolean(14, policy.enforceAiWatermark() || src.showAiWatermark());
            ps.setDate(15, Date.valueOf(safeDate));
            ps.setString(16, src.thumbColor());
            ps.setString(17, finalDuplicatedThumbUrl);
            ps.setString(18, srcClarifyJson);
            ps.setString(19, srcFactsJson);
            return ps;
        }, keyHolder);

        Long newId = extractGeneratedId(keyHolder);

        // 첨부 사진 메타데이터 복제 (storage_key·mime_type·size_bytes·scene_tag·description 포함, 신규 고유 ID 발급)
        int sort = 0;
        for (Map<String, Object> asset : srcAssets) {
            String newPhotoId = "ph-" + newId + "-" + UUID.randomUUID().toString().substring(0, 8);
            jdbcTemplate.update(
                    "INSERT INTO request_assets (id, request_id, name, color, storage_key, image_url, mime_type, size_bytes, role, scene_tag, description, sort_order) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    newPhotoId, newId,
                    asset.get("name"),
                    safeColor((String) asset.get("color")),
                    asset.get("storage_key"),
                    asset.get("image_url"),
                    asset.get("mime_type"),
                    asset.get("size_bytes"),
                    asset.get("role") == null ? PhotoRole.I2V_REF.name() : asset.get("role").toString(),
                    asset.get("scene_tag"),
                    asset.get("description"),
                    sort++);
        }

        // 첨부 문서 메타데이터·추출 텍스트 복제 (원본 파일 삭제 영향 방지를 위해 storage_key는 비워둠)
        List<Map<String, Object>> srcDocs = jdbcTemplate.queryForList(
                "SELECT name, size_label, extracted_text, facts_json::text AS facts FROM request_documents "
                        + "WHERE request_id = ? ORDER BY created_at ASC, id ASC",
                src.id());
        for (Map<String, Object> d : srcDocs) {
            String newDocId = "doc-" + newId + "-" + UUID.randomUUID().toString().substring(0, 8);
            String docFacts = d.get("facts") == null ? "[]" : d.get("facts").toString();
            jdbcTemplate.update(
                    "INSERT INTO request_documents (id, request_id, name, size_label, extracted_text, facts_json) "
                            + "VALUES (?, ?, ?, ?, ?, ?::jsonb)",
                    newDocId, newId, d.get("name"), d.get("size_label"), d.get("extracted_text"), docFacts);
        }

        initializeSteps(newId, RequestStatus.DRAFT);
        auditLogService.record(actor.getId(), actor.getName(), "영상 요청 복제",
                "#" + src.id() + " → #" + newId + " " + copyTitle);
        return hydrateOne(loadRequestRow(newId));
    }

    @Transactional
    public void bulkDelete(Long actorId, BulkDeleteRequestDto dto) {
        User actor = loadActiveUser(actorId);
        requireCreatorRole(actor);

        List<Long> uniqueIds = dto.ids().stream().distinct().sorted().toList();
        for (Long id : uniqueIds) {
            RequestRow row = loadRequestRowForUpdate(id);
            if (actor.getRole() != UserRole.ADMIN && !actor.getId().equals(row.requesterId())) {
                throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                        "본인이 작성한 요청만 삭제할 수 있습니다.");
            }
            if (NON_DELETABLE_STATUSES.contains(row.status())) {
                throw new ApiException(HttpStatus.CONFLICT, "REQUEST_NOT_DELETABLE",
                        "제작 대기·진행 중이거나 배포 예약·완료된 요청(#" + id + ")은 삭제할 수 없습니다.");
            }
            if (actor.getRole() != UserRole.ADMIN && !REQUESTER_DELETABLE_STATUSES.contains(row.status())) {
                throw new ApiException(HttpStatus.CONFLICT, "REQUEST_NOT_DELETABLE",
                        "관리자 외 계정은 임시저장·시안준비·취소 상태의 요청만 삭제할 수 있습니다. (#" + id + ")");
            }
            if (actor.getRole() != UserRole.ADMIN) {
                Integer historyCount = jdbcTemplate.queryForObject(
                        "SELECT (SELECT COUNT(*) FROM video_versions WHERE request_id = ?) "
                                + "+ (SELECT COUNT(*) FROM reviews WHERE request_id = ?) "
                                + "+ (SELECT COUNT(*) FROM job_cut_tasks WHERE request_id = ?)",
                        Integer.class, id, id, id);
                if ((historyCount != null && historyCount > 0)
                        || (row.totalCostUsd() != null && row.totalCostUsd().compareTo(BigDecimal.ZERO) > 0)) {
                    throw new ApiException(HttpStatus.CONFLICT, "REQUEST_NOT_DELETABLE",
                            "영상 생성·검수 이력이 존재하는 요청(#" + id + ")은 관리자만 삭제할 수 있습니다.");
                }
            }
        }

        Set<String> candidateFiles = new LinkedHashSet<>();
        for (Long id : uniqueIds) {
            candidateFiles.addAll(jdbcTemplate.queryForList(
                    "SELECT storage_key FROM request_documents WHERE request_id = ? AND storage_key IS NOT NULL",
                    String.class, id));
            candidateFiles.addAll(jdbcTemplate.queryForList(
                    "SELECT storage_key FROM request_assets WHERE request_id = ? AND storage_key IS NOT NULL",
                    String.class, id));
            List<String> versionVideoKeys = jdbcTemplate.queryForList(
                    "SELECT video_s3_key FROM video_versions WHERE request_id = ? AND video_s3_key IS NOT NULL",
                    String.class, id);
            candidateFiles.addAll(versionVideoKeys);
            for (String videoKey : versionVideoKeys) {
                String thumbKey = FfmpegVideoComposerService.extractThumbnailKey(videoKey);
                if (thumbKey != null) {
                    candidateFiles.add(thumbKey);
                }
                String rawMasterKey = FfmpegVideoComposerService.extractRawMasterKey(videoKey);
                if (rawMasterKey != null) {
                    candidateFiles.add(rawMasterKey);
                }
            }
            candidateFiles.addAll(jdbcTemplate.queryForList(
                    "SELECT clip_s3_key FROM job_cut_tasks WHERE request_id = ? AND clip_s3_key IS NOT NULL",
                    String.class, id));
            candidateFiles.addAll(jdbcTemplate.queryForList(
                    "SELECT source_video_key FROM pipeline_jobs WHERE request_id = ? AND source_video_key IS NOT NULL",
                    String.class, id));
            Set<Integer> versionsToClean = new LinkedHashSet<>(jdbcTemplate.queryForList(
                    "SELECT version FROM video_versions WHERE request_id = ?", Integer.class, id));
            versionsToClean.addAll(jdbcTemplate.queryForList(
                    "SELECT DISTINCT target_version FROM pipeline_jobs WHERE request_id = ?", Integer.class, id));
            for (Integer ver : versionsToClean) {
                candidateFiles.add("videos/req-" + id + "-v" + ver + ".srt");
                candidateFiles.add("videos/req-" + id + "-v" + ver + "-tts.mp3");
            }
            List<String> audioUrls = jdbcTemplate.queryForList(
                    "SELECT audio_preview_url FROM job_steps WHERE request_id = ? AND audio_preview_url IS NOT NULL",
                    String.class, id);
            for (String audioUrl : audioUrls) {
                int marker = audioUrl.indexOf("/api/v1/files/");
                if (marker >= 0) {
                    String key = audioUrl.substring(marker + "/api/v1/files/".length());
                    int qIdx = key.indexOf('?');
                    if (qIdx >= 0) {
                        key = key.substring(0, qIdx);
                    }
                    if (!key.isBlank() && !key.contains("..")) {
                        candidateFiles.add(key);
                    }
                }
            }
            jdbcTemplate.update("DELETE FROM content_requests WHERE id = ?", id);
        }

        Set<String> unreferencedFiles = filterUnreferencedStorageKeys(candidateFiles);
        for (String key : unreferencedFiles) {
            if (key.startsWith("photos/")) {
                jdbcTemplate.update("DELETE FROM uploaded_media WHERE storage_key = ?", key);
            }
        }
        scheduleDeleteAfterCommit(unreferencedFiles);

        auditLogService.record(actor.getId(), actor.getName(), "영상 요청 삭제",
                uniqueIds.size() + "건 (" + uniqueIds + ")");
    }

    @Transactional
    public ContentRequestResponseDto cancel(Long actorId, Long requestId) {
        User actor = loadActiveUser(actorId);
        requireCreatorRole(actor);
        RequestRow row = loadRequestRowForUpdate(requestId);
        if (actor.getRole() != UserRole.ADMIN && !actor.getId().equals(row.requesterId())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "본인이 작성한 요청만 취소할 수 있습니다.");
        }
        if (row.status() != RequestStatus.QUEUED) {
            throw new ApiException(HttpStatus.CONFLICT, "CANNOT_CANCEL_REQUEST",
                    "대기열(QUEUED) 상태의 요청만 취소할 수 있습니다.");
        }

        int canceledJobs = jdbcTemplate.update(
                "UPDATE pipeline_jobs SET status = 'CANCELED', finished_at = NOW(), updated_at = NOW() "
                        + "WHERE request_id = ? AND status = 'QUEUED'",
                requestId);
        if (canceledJobs == 0) {
            throw new ApiException(HttpStatus.CONFLICT, "CANNOT_CANCEL_REQUEST",
                    "이미 제작 워커가 작업을 시작해 취소할 수 없습니다.");
        }

        // 기존 완료 버전(v1 등)이 존재하면 직전 완료 버전의 상태(반려본은 REJECTED, 정상본은 REVIEW_PENDING)와 해상도로 복귀
        Integer latestCompletedVer = jdbcTemplate.queryForObject(
                "SELECT MAX(version) FROM video_versions WHERE request_id = ?",
                Integer.class, requestId);
        if (row.currentVersion() > 1 && latestCompletedVer != null) {
            List<String> lastDecisions = jdbcTemplate.queryForList(
                    "SELECT decision FROM reviews WHERE request_id = ? AND version = ? "
                            + "AND decision IN ('APPROVED', 'REJECTED') "
                            + "ORDER BY created_at DESC, id DESC LIMIT 1",
                    String.class, requestId, latestCompletedVer);
            String restoredStatus = (!lastDecisions.isEmpty() && "REJECTED".equals(lastDecisions.get(0)))
                    ? RequestStatus.REJECTED.name()
                    : RequestStatus.REVIEW_PENDING.name();
            List<String> prevResList = jdbcTemplate.queryForList(
                    "SELECT resolution FROM video_versions WHERE request_id = ? AND version = ?",
                    String.class, requestId, latestCompletedVer);
            String restoredRes = (!prevResList.isEmpty() && prevResList.get(0) != null)
                    ? prevResList.get(0) : row.resolution().getCode();
            jdbcTemplate.update(
                    "UPDATE content_requests SET status = ?, current_version = ?, resolution = ?, updated_at = NOW() "
                            + "WHERE id = ?",
                    restoredStatus, latestCompletedVer, restoredRes, requestId);
            // v2+ 부분 재생성 대기 취소 시 PENDING으로 리셋된 job_steps를 직전 완료 상태로 복원 (v2.24)
            jdbcTemplate.update(
                    "UPDATE job_steps SET status = 'DONE', error_message = NULL, "
                            + "log = ?, updated_at = NOW() WHERE request_id = ? AND status <> 'DONE'",
                    "재생성 대기 취소 — v" + latestCompletedVer + " 버전 유지", requestId);
            // 취소된 상위 버전(version > latestCompletedVer)의 잔존 job_cut_tasks·원본 추적 키·고아 클립 파일 정리 (v2.25)
            Set<String> orphanCancelKeys = new LinkedHashSet<>();
            jdbcTemplate.queryForList(
                    "SELECT clip_s3_key FROM job_cut_tasks WHERE request_id = ? AND version > ? "
                            + "AND clip_s3_key IS NOT NULL AND clip_s3_key <> ''",
                    String.class, requestId, latestCompletedVer).forEach(orphanCancelKeys::add);
            jdbcTemplate.queryForList(
                    "SELECT source_video_key FROM pipeline_jobs WHERE request_id = ? AND target_version > ? "
                            + "AND source_video_key IS NOT NULL AND source_video_key <> ''",
                    String.class, requestId, latestCompletedVer).forEach(orphanCancelKeys::add);
            jdbcTemplate.update(
                    "DELETE FROM job_cut_tasks WHERE request_id = ? AND version > ?",
                    requestId, latestCompletedVer);
            jdbcTemplate.update(
                    "UPDATE pipeline_jobs SET source_video_key = NULL, source_task_id = NULL, source_duration_sec = NULL, updated_at = NOW() "
                            + "WHERE request_id = ? AND target_version > ? AND status IN ('CANCELED', 'FAILED')",
                    requestId, latestCompletedVer);
            if (!orphanCancelKeys.isEmpty()) {
                scheduleDeleteAfterCommit(filterUnreferencedStorageKeys(orphanCancelKeys));
            }
        } else {
            jdbcTemplate.update(
                    "UPDATE content_requests SET status = 'CANCELED', updated_at = NOW() WHERE id = ?",
                    requestId);
        }

        auditLogService.record(actor.getId(), actor.getName(), "제작 대기 취소",
                "#" + requestId + " " + row.title());
        return hydrateOne(loadRequestRow(requestId));
    }

    // =========================================================================
    // S03 참고 문서 업로드 / 삭제
    // =========================================================================

    /**
     * 참고 문서 업로드 (3단계 트랜잭션 분리 — v2.24):
     * 1단계(읽기 TX) 권한·첨부 상한 사전 검증 → 2단계(TX 밖) PDF/DOCX/HWPX 파싱·디스크 저장
     * → 3단계(FOR UPDATE 쓰기 TX) 재검증 및 INSERT (실패·롤백 시 저장 파일 즉시 정리).
     */
    public RequestDocumentDto uploadDocument(Long actorId, Long requestId, MultipartFile file) {
        TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
        txTemplate.executeWithoutResult(status -> {
            User actor = loadActiveUser(actorId);
            requireCreatorRole(actor);
            RequestRow row = loadRequestRow(requestId);
            enforceCanEdit(actor, row);

            Integer existingCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM request_documents WHERE request_id = ?", Integer.class, requestId);
            if (existingCount != null && existingCount >= 3) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "MAX_DOCUMENTS_EXCEEDED",
                        "참고 문서는 요청당 최대 3건까지 첨부할 수 있습니다.");
            }
        });

        MediaStorageService.StoredDocument stored = storageService.storeDocument(file);
        try {
            return txTemplate.execute(status -> {
                if (TransactionSynchronizationManager.isSynchronizationActive() && stored.storageKey() != null) {
                    final String storedKey = stored.storageKey();
                    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                        @Override
                        public void afterCompletion(int completionStatus) {
                            if (completionStatus != STATUS_COMMITTED) {
                                storageService.deleteQuietly(storedKey);
                            }
                        }
                    });
                }
                User actor = loadActiveUser(actorId);
                requireCreatorRole(actor);
                RequestRow lockedRow = loadRequestRowForUpdate(requestId);
                enforceCanEdit(actor, lockedRow);

                Integer existingCount = jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM request_documents WHERE request_id = ?", Integer.class, requestId);
                if (existingCount != null && existingCount >= 3) {
                    throw new ApiException(HttpStatus.BAD_REQUEST, "MAX_DOCUMENTS_EXCEEDED",
                            "참고 문서는 요청당 최대 3건까지 첨부할 수 있습니다.");
                }
                jdbcTemplate.update(
                        "INSERT INTO request_documents (id, request_id, name, size_label, storage_key, extracted_text, facts_json) "
                                + "VALUES (?, ?, ?, ?, ?, ?, ?::jsonb)",
                        stored.id(), requestId, stored.name(), stored.sizeLabel(),
                        stored.storageKey(), stored.extractedText(), toJson(stored.facts()));
                jdbcTemplate.update("UPDATE content_requests SET updated_at = NOW() WHERE id = ?", requestId);

                return new RequestDocumentDto(stored.id(), stored.name(), stored.sizeLabel(), stored.facts());
            });
        } catch (RuntimeException | Error e) {
            if (stored.storageKey() != null) {
                storageService.deleteQuietly(stored.storageKey());
            }
            throw e;
        }
    }

    @Transactional
    public void deleteDocument(Long actorId, Long requestId, String docId) {
        User actor = loadActiveUser(actorId);
        requireCreatorRole(actor);
        RequestRow row = loadRequestRowForUpdate(requestId);
        enforceCanEdit(actor, row);

        List<String> keys = jdbcTemplate.queryForList(
                "SELECT storage_key FROM request_documents WHERE id = ? AND request_id = ? AND storage_key IS NOT NULL",
                String.class, docId, requestId);
        int deleted = jdbcTemplate.update(
                "DELETE FROM request_documents WHERE id = ? AND request_id = ?",
                docId, requestId);
        if (deleted == 0) {
            throw new ApiException(HttpStatus.NOT_FOUND, "DOCUMENT_NOT_FOUND",
                    "첨부 문서를 찾을 수 없습니다.");
        }
        Set<String> unreferenced = filterUnreferencedStorageKeys(new LinkedHashSet<>(keys));
        scheduleDeleteAfterCommit(unreferenced);
        jdbcTemplate.update("UPDATE content_requests SET updated_at = NOW() WHERE id = ?", requestId);
    }

    // =========================================================================
    // S03 Step 2~3 AI 보충 질문 · 3안 시안 생성 (ScriptPlannerAdapter 위임)
    // =========================================================================

    public ClarifyResponseDto clarify(Long actorId, Long requestId, ClarifyRequestDto dto) {
        // 1단계(짧은 TX): 권한·문서 조회 및(사진 전달 시) 사진 메타 동기화 후 즉시 커밋해 로컬 GPU LLM 추론 중 DB 커넥션 점유 0ms 보장 (v2.16)
        TransactionTemplate readTx = new TransactionTemplate(transactionManager);
        readTx.setReadOnly(dto.photos() == null);
        ClarifyContext ctx = readTx.execute(status -> {
            User actor = loadActiveUser(actorId);
            requireCreatorRole(actor);
            RequestRow row = dto.photos() != null ? loadRequestRowForUpdate(requestId) : loadRequestRow(requestId);
            enforceCanEdit(actor, row);

            int durationSec = dto.durationSec() == null ? row.durationSec() : dto.durationSec();
            if (!ALLOWED_DURATIONS.contains(durationSec)) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_DURATION",
                        "영상 길이는 10초, 15초, 20초, 25초, 30초 중 하나여야 합니다.");
            }

            List<Map<String, Object>> docs = jdbcTemplate.queryForList(
                    "SELECT id, extracted_text, facts_json::text AS facts FROM request_documents "
                            + "WHERE request_id = ? ORDER BY created_at ASC, id ASC",
                    requestId);
            Set<String> filterIds = dto.documentIds() == null || dto.documentIds().isEmpty()
                    ? Set.of() : new HashSet<>(dto.documentIds());

            List<String> facts = new ArrayList<>();
            StringBuilder combinedText = new StringBuilder();
            for (Map<String, Object> doc : docs) {
                String docId = (String) doc.get("id");
                if (!filterIds.isEmpty() && !filterIds.contains(docId)) {
                    continue;
                }
                for (String f : parseStringList((String) doc.get("facts"))) {
                    if (!facts.contains(f)) {
                        facts.add(f);
                    }
                }
                String txt = (String) doc.get("extracted_text");
                if (txt != null && !txt.isBlank()) {
                    if (!combinedText.isEmpty()) {
                        combinedText.append("\n---\n");
                    }
                    combinedText.append(txt);
                }
            }
            List<RequestPhotoDto> effectivePhotos;
            if (dto.photos() != null) {
                prelockUploadedMediaKeysForUpdate(requestId, dto.photos(), null);
                assertPhotoListAllowed(actor, requestId, dto.photos());
                String syncedThumb = dto.photos().isEmpty() ? null : resolveThumbImageUrl(dto.photos(), null);
                jdbcTemplate.update(
                        "UPDATE content_requests SET thumb_image_url = ?, updated_at = NOW() WHERE id = ?",
                        syncedThumb, requestId);
                syncPhotos(actor, requestId, dto.photos());
                effectivePhotos = loadPhotos(requestId);
            } else {
                effectivePhotos = loadPhotos(requestId);
            }
            List<ScriptPlannerAdapter.PhotoContext> photoContexts = toPhotoContexts(effectivePhotos);
            int photoCount = dto.photoCount() != null
                    ? Math.max(0, Math.max(dto.photoCount(), photoContexts.size()))
                    : photoContexts.size();

            return new ClarifyContext(
                    durationSec,
                    facts,
                    combinedText.toString(),
                    dto.aspectRatio() != null && !dto.aspectRatio().isBlank() ? dto.aspectRatio().trim() : row.aspectRatio().getCode(),
                    dto.resolution() != null && !dto.resolution().isBlank() ? dto.resolution().trim() : row.resolution().getCode(),
                    dto.bgmPreset() != null && !dto.bgmPreset().isBlank() ? dto.bgmPreset().trim() : row.bgmPreset().getCode(),
                    dto.subtitleStyle() != null && !dto.subtitleStyle().isBlank() ? dto.subtitleStyle().trim() : row.subtitleStyle().getCode(),
                    photoCount,
                    photoContexts
            );
        });

        // 2단계(트랜잭션 밖): 로컬 GPU LLM(Ollama) 또는 스텁 다중 턴 프롬프트 보완 코치 실행
        return scriptPlannerAdapter.buildClarifyQuestions(new ScriptPlannerAdapter.ClarifyCommand(
                requestId,
                dto.title().trim(),
                dto.dept().trim(),
                dto.purpose() == null ? "" : dto.purpose().trim(),
                ctx.durationSec(),
                ctx.facts(),
                ctx.combinedText(),
                dto.draftPrompt() == null ? "" : dto.draftPrompt().trim(),
                ctx.aspectRatio(),
                ctx.resolution(),
                ctx.bgmPreset(),
                ctx.subtitleStyle(),
                ctx.photoCount(),
                Boolean.TRUE.equals(dto.autoFillRemaining()),
                dto.currentSlots() == null ? Map.of() : dto.currentSlots(),
                dto.conversation() == null ? List.of() : dto.conversation(),
                ctx.photos()
        ));
    }

    private record ClarifyContext(
            int durationSec,
            List<String> facts,
            String combinedText,
            String aspectRatio,
            String resolution,
            String bgmPreset,
            String subtitleStyle,
            int photoCount,
            List<ScriptPlannerAdapter.PhotoContext> photos
    ) {}

    public GenerateProposalsResponseDto generateProposals(
            Long actorId,
            Long requestId,
            GenerateProposalsRequestDto dto
    ) {
        if (!activeProposalRequests.add(requestId)) {
            throw new ApiException(HttpStatus.CONFLICT, "PROPOSAL_GENERATION_IN_PROGRESS",
                    "해당 요청의 AI 시안 생성이 이미 진행 중입니다. 잠시만 기다려 주세요.");
        }
        try {
            return generateProposalsInternal(actorId, requestId, dto);
        } finally {
            activeProposalRequests.remove(requestId);
        }
    }

    private GenerateProposalsResponseDto generateProposalsInternal(
            Long actorId,
            Long requestId,
            GenerateProposalsRequestDto dto
    ) {
        TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
        // 1단계(락 없는 짧은 TX): 권한·상태·대본 길이·예산 사전 점검만 수행해 외부 LLM 호출 중 system_policies(1) 행 락 점유 차단
        ProposalPrecheck pre = txTemplate.execute(status -> {
            User actor = loadActiveUser(actorId);
            requireCreatorRole(actor);
            RequestRow row = dto.photos() != null ? loadRequestRowForUpdate(requestId) : loadRequestRow(requestId);
            enforceCanEdit(actor, row);

            int durationSec = dto.durationSec() == null ? row.durationSec() : dto.durationSec();
            if (!ALLOWED_DURATIONS.contains(durationSec)) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_DURATION",
                        "영상 길이는 10초, 15초, 20초, 25초, 30초 중 하나여야 합니다.");
            }
            String scriptText = dto.scriptText() == null ? "" : dto.scriptText().trim();
            if (dto.scriptMode() == ScriptMode.MANUAL && !scriptText.isEmpty()) {
                int speechChars = countSpeechChars(scriptText);
                int hardMax = scriptHardMaxForDuration(durationSec);
                if (speechChars > hardMax) {
                    throw new ApiException(HttpStatus.BAD_REQUEST, "SCRIPT_TOO_LONG",
                            durationSec + "초 영상 기준 공백 제외 최대 " + hardMax + "자까지 입력할 수 있습니다. (현재 " + speechChars + "자)");
                }
            }

            SystemPolicyDto policy = policyService.get();
            BigDecimal estProposalCost = estimatedProposalCost();
            if (estProposalCost.compareTo(BigDecimal.ZERO) > 0) {
                precheckBudgetDelta(row.totalCostUsd(), estProposalCost, policy);
            }

            VideoResolution resolution = dto.resolution() != null ? dto.resolution() : row.resolution();
            AspectRatioCode aspectRatio = dto.aspectRatio() != null ? dto.aspectRatio() : row.aspectRatio();
            BgmPresetCode bgmPreset = dto.bgmPreset() != null ? dto.bgmPreset() : row.bgmPreset();
            Map<String, List<String>> clarifyAnswers = dto.clarifyAnswers() != null
                    ? dto.clarifyAnswers()
                    : parseClarifyAnswers(row.clarifyAnswersJson());
            List<String> selectedFacts = dto.selectedFacts() != null
                    ? dto.selectedFacts()
                    : parseStringList(row.selectedFactsJson());
            Instant baseUpdatedAt = row.updatedAt();
            if (dto.photos() != null) {
                prelockUploadedMediaKeysForUpdate(requestId, dto.photos(), null);
                assertPhotoListAllowed(actor, requestId, dto.photos());
                String syncedThumb = dto.photos().isEmpty() ? null : resolveThumbImageUrl(dto.photos(), null);
                jdbcTemplate.update(
                        "UPDATE content_requests SET thumb_image_url = ?, updated_at = NOW() WHERE id = ?",
                        syncedThumb, requestId);
                syncPhotos(actor, requestId, dto.photos());
                baseUpdatedAt = loadRequestRow(requestId).updatedAt();
            }
            List<ScriptPlannerAdapter.PhotoContext> photoContexts = toPhotoContexts(loadPhotos(requestId));
            return new ProposalPrecheck(
                    durationSec, scriptText, resolution, aspectRatio, bgmPreset,
                    clarifyAnswers, selectedFacts, photoContexts, baseUpdatedAt);
        });

        // 2단계(트랜잭션 밖): 외부 AI 시안 기획 호출 — DB 커넥션/락 점유 0ms
        ScriptPlannerAdapter.ProposalPlanResult plan = scriptPlannerAdapter.generateProposals(
                new ScriptPlannerAdapter.ProposalCommand(
                        requestId,
                        dto.title().trim(),
                        dto.dept().trim(),
                        dto.purpose() == null ? "" : dto.purpose().trim(),
                        pre.durationSec(),
                        pre.resolution(),
                        pre.aspectRatio(),
                        pre.bgmPreset(),
                        dto.scriptMode(),
                        pre.scriptText(),
                        pre.selectedFacts(),
                        pre.clarifyAnswers(),
                        aiProperties.getLipsyncMode(),
                        pre.photos()
                )
        );

        // 3단계(짧은 쓰기 TX): 요청 행 잠금 + 동시 수정 충돌 감지(updatedAt) + 최신 예산 재검증(FOR UPDATE) + 시안 저장
        return txTemplate.execute(status -> {
            User actor = loadActiveUser(actorId);
            requireCreatorRole(actor);
            RequestRow lockedRow = loadRequestRowForUpdate(requestId);
            enforceCanEdit(actor, lockedRow);
            if (pre.baseUpdatedAt() != null && !Objects.equals(lockedRow.updatedAt(), pre.baseUpdatedAt())) {
                throw new ApiException(HttpStatus.CONFLICT, "VERSION_CONFLICT",
                        "시안 생성 중 요청 내용이 다른 작업에 의해 변경되었습니다. 새로고침 후 다시 시도해 주세요.");
            }

            BigDecimal planCost = plan.generationCostUsd() == null ? BigDecimal.ZERO : plan.generationCostUsd();
            BigDecimal budgetCheckDelta = planCost.compareTo(BigDecimal.ZERO) > 0
                    ? planCost : estimatedProposalCost();
            if (budgetCheckDelta.compareTo(BigDecimal.ZERO) > 0) {
                SystemPolicyDto latestPolicy = policyService.get();
                enforceBudgetDelta(lockedRow.totalCostUsd(), budgetCheckDelta, latestPolicy);
            }

            syncProposals(actor, requestId, plan.proposals(), null, Map.of(), pre.aspectRatio(), pre.durationSec());
            jdbcTemplate.update(
                    "UPDATE content_requests SET title = ?, dept = ?, purpose = ?, duration_sec = ?, "
                            + "resolution = ?, aspect_ratio = ?, bgm_preset = ?, script_mode = ?, script_text = ?, "
                            + "clarify_answers_json = ?::jsonb, selected_facts_json = ?::jsonb, "
                            + "selected_proposal_id = NULL, status = 'PROPOSAL_READY', "
                            + "total_cost_usd = total_cost_usd + ?, updated_at = NOW() "
                            + "WHERE id = ?",
                    truncate(dto.title().trim(), 160),
                    truncate(dto.dept().trim(), 80),
                    dto.purpose() == null ? "" : dto.purpose().trim(),
                    (short) pre.durationSec(),
                    pre.resolution().getCode(),
                    pre.aspectRatio().getCode(),
                    pre.bgmPreset().getCode(),
                    dto.scriptMode().name(),
                    pre.scriptText(),
                    serializeClarifyWithMeta(pre.clarifyAnswers(), lockedRow.clarifyAnswersJson(), null, null),
                    toJson(pre.selectedFacts()),
                    planCost,
                    requestId);
            if (planCost.compareTo(BigDecimal.ZERO) > 0) {
                jdbcTemplate.update(
                        "INSERT INTO ai_cost_ledger (request_id, source, cost_usd) VALUES (?, 'PROPOSAL', ?)",
                        requestId, planCost.setScale(4, RoundingMode.HALF_UP));
            }

            auditLogService.record(actor.getId(), actor.getName(), "AI 3안 시안 생성",
                    "#" + requestId + " " + dto.title().trim() + " (" + pre.durationSec() + "초 · " + pre.aspectRatio().getCode() + ")");

            return new GenerateProposalsResponseDto(
                    RequestStatus.PROPOSAL_READY,
                    loadProposals(requestId),
                    planCost.setScale(2, RoundingMode.HALF_UP)
            );
        });
    }

    // =========================================================================
    // S03 Step 3 시안 편집 · 최종 시안 확정
    // =========================================================================

    @Transactional
    public ProposalVariantDto updateProposal(
            Long actorId,
            Long requestId,
            String proposalId,
            UpdateProposalRequestDto dto
    ) {
        User actor = loadActiveUser(actorId);
        requireCreatorRole(actor);
        RequestRow row = loadRequestRowForUpdate(requestId);
        enforceCanEdit(actor, row);

        Integer exists = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM request_proposals WHERE id = ? AND request_id = ?",
                Integer.class, proposalId, requestId);
        if (exists == null || exists == 0) {
            throw new ApiException(HttpStatus.NOT_FOUND, "PROPOSAL_NOT_FOUND",
                    "시안을 찾을 수 없습니다.");
        }

        Map<String, String> photoUrlById = new HashMap<>();
        jdbcTemplate.query(
                "SELECT id, image_url, storage_key FROM request_assets WHERE request_id = ?",
                rs -> {
                    String imgUrl = rs.getString("image_url");
                    String storageKey = rs.getString("storage_key");
                    String resolved = (imgUrl != null && !imgUrl.isBlank())
                            ? imgUrl
                            : (storageKey != null && !storageKey.isBlank()
                                    ? "/api/v1/files/" + storageKey.replaceFirst("^/+", "")
                                    : null);
                    photoUrlById.put(rs.getString("id"), resolved);
                },
                requestId);

        for (UpdateProposalSceneItemDto scene : dto.scenes()) {
            String safePhotoId = scene.photoId() != null && photoUrlById.containsKey(scene.photoId())
                    ? scene.photoId()
                    : null;
            String syncedImageUrl = safePhotoId == null ? null : photoUrlById.get(safePhotoId);
            String safeVisualPrompt = (scene.visualPromptEn() == null || scene.visualPromptEn().isBlank())
                    ? null
                    : enforceVisualPromptSafety(scene.visualPromptEn(), row.aspectRatio());
            int updated;
            if (syncedImageUrl != null) {
                updated = jdbcTemplate.update(
                        "UPDATE proposal_scenes SET narration_ko = ?, "
                                + "visual_prompt_en = COALESCE(CAST(? AS text), visual_prompt_en), "
                                + "photo_id = ?, image_url = ? "
                                + "WHERE proposal_id = ? AND scene_no = ?",
                        scene.narrationKo().trim(), safeVisualPrompt, safePhotoId, syncedImageUrl,
                        proposalId, scene.sceneNo());
            } else {
                updated = jdbcTemplate.update(
                        "UPDATE proposal_scenes SET narration_ko = ?, "
                                + "visual_prompt_en = COALESCE(CAST(? AS text), visual_prompt_en), "
                                + "photo_id = ?, "
                                + "image_url = CASE WHEN photo_id IS NULL AND image_url LIKE '/samples/%' THEN image_url ELSE NULL END "
                                + "WHERE proposal_id = ? AND scene_no = ?",
                        scene.narrationKo().trim(), safeVisualPrompt, safePhotoId,
                        proposalId, scene.sceneNo());
            }
            if (updated == 0) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "SCENE_NOT_FOUND",
                        scene.sceneNo() + "번 컷 정보를 찾을 수 없습니다.");
            }
        }
        jdbcTemplate.update("UPDATE content_requests SET updated_at = NOW() WHERE id = ?", requestId);

        return loadProposals(requestId).stream()
                .filter(p -> p.id().equals(proposalId))
                .findFirst()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "PROPOSAL_NOT_FOUND",
                        "시안을 찾을 수 없습니다."));
    }

    @Transactional
    public ContentRequestResponseDto selectProposal(
            Long actorId,
            Long requestId,
            String proposalId,
            SelectProposalRequestDto dto
    ) {
        User actor = loadActiveUser(actorId);
        requireCreatorRole(actor);
        RequestRow row = loadRequestRowForUpdate(requestId);
        enforceCanEdit(actor, row);
        ensureNoActivePipelineJob(requestId);

        Integer exists = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM request_proposals WHERE id = ? AND request_id = ?",
                Integer.class, proposalId, requestId);
        if (exists == null || exists == 0) {
            throw new ApiException(HttpStatus.NOT_FOUND, "PROPOSAL_NOT_FOUND",
                    "선택한 시안을 찾을 수 없습니다.");
        }
        assertProposalMatchesDuration(requestId, proposalId, row.durationSec());

        VideoResolution resolution = dto != null && dto.resolution() != null ? dto.resolution() : row.resolution();
        AspectRatioCode aspectRatio = dto != null && dto.aspectRatio() != null ? dto.aspectRatio() : row.aspectRatio();
        BgmPresetCode bgmPreset = dto != null && dto.bgmPreset() != null ? dto.bgmPreset() : row.bgmPreset();

        SystemPolicyDto policy = policyService.get();
        enforceBudgetBeforeEnqueue(row.totalCostUsd(), resolution, row.durationSec(), policy);

        int targetVersion = (row.status() == RequestStatus.REJECTED || hasExistingVideoVersion(requestId, row.currentVersion()))
                ? row.currentVersion() + 1
                : row.currentVersion();

        jdbcTemplate.update(
                "UPDATE content_requests SET selected_proposal_id = ?, resolution = ?, aspect_ratio = ?, "
                        + "bgm_preset = ?, status = 'QUEUED', current_version = ?, updated_at = NOW() WHERE id = ?",
                proposalId, resolution.getCode(), aspectRatio.getCode(), bgmPreset.getCode(), targetVersion, requestId);
        if (aspectRatio != row.aspectRatio()) {
            resyncProposalSceneAspectRatio(requestId, aspectRatio);
        }

        initializeSteps(requestId, RequestStatus.QUEUED);
        enqueuePipelineJob(requestId, targetVersion, "FULL", null, List.of(), resolution);

        auditLogService.record(actor.getId(), actor.getName(), "시안 확정 · 제작 대기 등록",
                "#" + requestId + " v" + targetVersion + " " + row.title() + " (" + resolution.getCode() + ")");
        return hydrateOne(loadRequestRow(requestId));
    }

    private void assertProposalMatchesDuration(Long requestId, String candidateProposalId, int durationSec) {
        String effectiveProposalId = candidateProposalId;
        if (effectiveProposalId == null || effectiveProposalId.isBlank()) {
            List<String> firstIds = jdbcTemplate.queryForList(
                    "SELECT id FROM request_proposals WHERE request_id = ? ORDER BY code ASC LIMIT 1",
                    String.class, requestId);
            if (!firstIds.isEmpty()) {
                effectiveProposalId = firstIds.get(0);
            }
        }
        if (effectiveProposalId == null || effectiveProposalId.isBlank()) {
            return;
        }
        int expectedCuts = cutCountForDuration(durationSec);
        Integer sceneCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM proposal_scenes WHERE proposal_id = ?",
                Integer.class, effectiveProposalId);
        if (sceneCount != null && sceneCount < expectedCuts) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "PROPOSAL_DURATION_MISMATCH",
                    "현재 시안의 컷 수(" + sceneCount + "컷)가 요청 길이(" + durationSec
                            + "초 · " + expectedCuts + "컷)와 맞지 않습니다. 새 길이에 맞게 AI 시안을 다시 생성해 주세요.");
        }
    }

    private void resyncProposalSceneAspectRatio(Long requestId, AspectRatioCode aspectRatio) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT ps.id, ps.visual_prompt_en FROM proposal_scenes ps "
                        + "JOIN request_proposals rp ON rp.id = ps.proposal_id "
                        + "WHERE rp.request_id = ? AND ps.visual_prompt_en IS NOT NULL AND ps.visual_prompt_en <> ''",
                requestId);
        for (Map<String, Object> r : rows) {
            Long sceneId = ((Number) r.get("id")).longValue();
            String raw = (String) r.get("visual_prompt_en");
            String updated = enforceVisualPromptSafety(raw, aspectRatio);
            if (!Objects.equals(raw, updated)) {
                jdbcTemplate.update("UPDATE proposal_scenes SET visual_prompt_en = ? WHERE id = ?",
                        updated, sceneId);
            }
        }
    }

    // =========================================================================
    // S05 진행 현황 조회 · 실패 수동 재시도
    // =========================================================================

    @Transactional(readOnly = true)
    public RequestProgressResponseDto getProgress(Long actorId, Long requestId) {
        User actor = loadActiveUser(actorId);
        RequestRow row = loadRequestRow(requestId);
        enforceCanView(actor, row);
        return new RequestProgressResponseDto(
                row.id(),
                row.status(),
                row.totalCostUsd().setScale(2, RoundingMode.HALF_UP),
                row.currentVersion(),
                formatInstant(row.updatedAt()),
                loadSteps(requestId)
        );
    }

    @Transactional
    public ContentRequestResponseDto retryFailed(Long actorId, Long requestId) {
        User admin = loadActiveUser(actorId);
        if (!policyService.hasPermission(admin.getRole(), RolePermissionsDto.FEATURE_RETRY_FAILED)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "실패 단계 수동 재시도 권한이 없습니다.");
        }
        RequestRow row = loadRequestRowForUpdate(requestId);
        enforceCanView(admin, row);
        if (row.status() != RequestStatus.FAILED) {
            throw new ApiException(HttpStatus.CONFLICT, "REQUEST_NOT_FAILED",
                    "실패(FAILED) 상태의 요청만 재시도할 수 있습니다.");
        }

        // 이전 실패 상태에서 미정리된 QUEUED/RUNNING 잡이 남아 있다면 FAILED로 정리
        jdbcTemplate.update(
                "UPDATE pipeline_jobs SET status = 'FAILED', "
                        + "error_message = COALESCE(error_message, '관리자 재시도로 대체됨'), "
                        + "finished_at = COALESCE(finished_at, NOW()), updated_at = NOW() "
                        + "WHERE request_id = ? AND status IN ('QUEUED', 'RUNNING')",
                requestId);

        // 현재 버전의 직전 비취소 파이프라인 잡 유형·대상 컷·해상도를 보존해 재시도 시 FULL/PARTIAL_REGEN 시맨틱이 뒤바뀌지 않도록 보장
        List<Map<String, Object>> origJobs = jdbcTemplate.queryForList(
                "SELECT job_type, target_step, target_scene_nos_json::text AS scene_nos, resolution "
                        + "FROM pipeline_jobs "
                        + "WHERE request_id = ? AND target_version = ? AND status <> 'CANCELED' "
                        + "ORDER BY id DESC LIMIT 1",
                requestId, row.currentVersion());
        String retryJobType = origJobs.isEmpty() || origJobs.get(0).get("job_type") == null
                ? "FULL"
                : String.valueOf(origJobs.get(0).get("job_type"));
        String origTargetStep = origJobs.isEmpty() ? null : (String) origJobs.get(0).get("target_step");
        List<Integer> retrySceneNos = ("PARTIAL_REGEN".equals(retryJobType) && !origJobs.isEmpty())
                ? parseIntList((String) origJobs.get(0).get("scene_nos"))
                : List.of();
        VideoResolution retryRes = (!origJobs.isEmpty() && origJobs.get(0).get("resolution") != null)
                ? VideoResolution.from(String.valueOf(origJobs.get(0).get("resolution")))
                : row.resolution();

        List<StepStateDto> steps = loadSteps(requestId);
        PipelineStep failedStep = steps.stream()
                .filter(s -> s.status() == StepStatus.FAILED)
                .map(StepStateDto::step)
                .findFirst()
                .orElseGet(() -> steps.stream()
                        .filter(s -> s.status() != StepStatus.DONE)
                        .map(StepStateDto::step)
                        .findFirst()
                        .orElse(PipelineStep.SCRIPT));

        boolean isIntentionalTtsOnlyRegen = "PARTIAL_REGEN".equals(retryJobType)
                && PipelineStep.TTS.name().equals(origTargetStep);
        PipelineStep retryTargetStep;
        if ("SUBTITLE_ONLY".equals(retryJobType)) {
            retryTargetStep = (failedStep == PipelineStep.COMPOSE) ? PipelineStep.COMPOSE : PipelineStep.SUBTITLE;
        } else if (isIntentionalTtsOnlyRegen && failedStep == PipelineStep.CLIPS) {
            retryTargetStep = PipelineStep.TTS;
        } else {
            retryTargetStep = failedStep;
        }

        // 이미 현재 버전에서 동일 해상도·화면비율로 DONE 처리·과금 완료된 컷만 재시도 예산에서 제외 (v2.28)
        Set<Integer> alreadyDoneScenes = new HashSet<>(jdbcTemplate.queryForList(
                "SELECT scene_no FROM job_cut_tasks "
                        + "WHERE request_id = ? AND version = ? AND status = 'DONE' "
                        + "AND resolution = ? AND aspect_ratio = ?",
                Integer.class, requestId, row.currentVersion(), retryRes.getCode(), row.aspectRatio().getCode()));
        Set<Integer> reusablePriorScenes = new HashSet<>(jdbcTemplate.queryForList(
                "SELECT DISTINCT scene_no FROM job_cut_tasks "
                        + "WHERE request_id = ? AND version < ? AND status = 'DONE' "
                        + "AND resolution = ? AND aspect_ratio = ?",
                Integer.class, requestId, row.currentVersion(), retryRes.getCode(), row.aspectRatio().getCode()));
        int activeCutCount = resolveActiveCutCount(requestId, row.selectedProposalId(), row.durationSec());
        BigDecimal projectedRetryCost;
        if ("SUBTITLE_ONLY".equals(retryJobType)
                || retryTargetStep == PipelineStep.SUBTITLE
                || retryTargetStep == PipelineStep.COMPOSE) {
            projectedRetryCost = BigDecimal.ZERO;
        } else {
            int remainingCuts = 0;
            if (isIntentionalTtsOnlyRegen) {
                for (int sc = 1; sc <= activeCutCount; sc++) {
                    if (!alreadyDoneScenes.contains(sc) && !reusablePriorScenes.contains(sc)) {
                        remainingCuts++;
                    }
                }
            } else if ("PARTIAL_REGEN".equals(retryJobType) && !retrySceneNos.isEmpty()) {
                Set<Integer> explicitRegen = new HashSet<>(retrySceneNos);
                for (int sc = 1; sc <= activeCutCount; sc++) {
                    if (explicitRegen.contains(sc)) {
                        if (!alreadyDoneScenes.contains(sc)) {
                            remainingCuts++;
                        }
                    } else if (!alreadyDoneScenes.contains(sc) && !reusablePriorScenes.contains(sc)) {
                        remainingCuts++;
                    }
                }
            } else {
                for (int sc = 1; sc <= activeCutCount; sc++) {
                    if (!alreadyDoneScenes.contains(sc)) {
                        remainingCuts++;
                    }
                }
            }
            BigDecimal ratePerSec = aiProperties.getKling().ratePerSecUsd(retryRes);
            BigDecimal clipCost = ratePerSec.multiply(BigDecimal.valueOf(remainingCuts * 5L))
                    .setScale(2, RoundingMode.HALF_UP);
            projectedRetryCost = retryTargetStep == PipelineStep.SCRIPT
                    ? clipCost.add(new BigDecimal("0.01"))
                    : clipCost;
        }

        SystemPolicyDto policy = policyService.get();
        if (projectedRetryCost.compareTo(BigDecimal.ZERO) > 0) {
            if (row.totalCostUsd().compareTo(policy.costLimitUsd()) >= 0) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "BUDGET_EXCEEDED",
                        "요청당 비용 상한($" + policy.costLimitUsd() + ")에 도달해 재시도할 수 없습니다.");
            }
            enforceBudgetDelta(row.totalCostUsd(), projectedRetryCost, policy);
        }

        int failedIdx = ORDERED_STEPS.indexOf(retryTargetStep);
        for (int i = Math.max(0, failedIdx); i < ORDERED_STEPS.size(); i++) {
            PipelineStep s = ORDERED_STEPS.get(i);
            jdbcTemplate.update(
                    "UPDATE job_steps SET status = 'PENDING', cost_usd = 0.0000, duration_sec = NULL, "
                            + "preview_text = NULL, "
                            + "log = '관리자 재시도 대기 중', error_message = NULL, updated_at = NOW() "
                            + "WHERE request_id = ? AND step = ?",
                    requestId, s.name());
        }
        jdbcTemplate.update(
                "UPDATE content_requests SET status = 'QUEUED', updated_at = NOW() WHERE id = ?",
                requestId);
        enqueuePipelineJob(requestId, row.currentVersion(), retryJobType, retryTargetStep, retrySceneNos, retryRes);

        auditLogService.record(admin.getId(), admin.getName(), "실패 단계 수동 재시도",
                "#" + requestId + " " + row.title() + " (" + retryTargetStep.name() + ")");
        return hydrateOne(loadRequestRow(requestId));
    }

    // =========================================================================
    // S06 검수실: 자막 경량 수정 · 승인/반려 · 다운로드 URL
    // =========================================================================

    /**
     * 검수실 $0 자막 교정 (QA10 P1-3, P1-4):
     * - 1단계 짧은 TX: 권한·상태·버전·타임코드 검증 후 기존 비디오 키 확보
     * - 2단계(TX 밖): 실MP4+FFmpeg 환경이면 클린 마스터 기반 자막 재합성 (DB 행 락 미점유)
     * - 3단계 짧은 TX: content_requests FOR UPDATE 후 REVIEW_PENDING·currentVersion 재검증 →
     *   신규 videoUrl까지 원자 반영하고 응답 반환 (구 URL 반환·배포본 덮어쓰기 원천 차단)
     */
    public ContentRequestResponseDto updateSubtitles(
            Long actorId,
            Long requestId,
            int version,
            UpdateSubtitlesRequestDto dto
    ) {
        Object lock = subtitleEditLockStripes[Math.floorMod(Long.hashCode(requestId), SUBTITLE_LOCK_STRIPES)];
        synchronized (lock) {
            return updateSubtitlesLocked(actorId, requestId, version, dto);
        }
    }

    private ContentRequestResponseDto updateSubtitlesLocked(
            Long actorId,
            Long requestId,
            int version,
            UpdateSubtitlesRequestDto dto
    ) {
        TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
        record SubtitlePrecheck(
                Long actorIdVal,
                String actorName,
                String title,
                String dept,
                int durationSec,
                AspectRatioCode aspectRatio,
                VideoResolution resolution,
                String desiredPublishDate,
                List<String> selectedFacts,
                String existingVideoKey,
                String sourceAudioKey,
                SubtitleStyleCode style,
                boolean styleChanged,
                boolean includeEndingCard,
                boolean endingCardChanged,
                boolean autoAlignRequested,
                boolean showWatermark,
                String watermarkText,
                List<SubtitleCueDto> cues
        ) {}

        SubtitlePrecheck pre = txTemplate.execute(status -> {
            User actor = loadActiveUser(actorId);
            requireReviewerOrAdmin(actor);
            RequestRow row = loadRequestRowForUpdate(requestId);
            enforceCanView(actor, row);
            if (row.status() != RequestStatus.REVIEW_PENDING) {
                throw new ApiException(HttpStatus.CONFLICT, "NOT_IN_REVIEW",
                        "검수 대기 상태의 영상만 자막을 수정할 수 있습니다.");
            }
            if (version != row.currentVersion()) {
                throw new ApiException(HttpStatus.CONFLICT, "STALE_VERSION",
                        "최신 버전(v" + row.currentVersion() + ")에서만 자막을 수정할 수 있습니다.");
            }

            List<SubtitleCueDto> normalized = new ArrayList<>();
            double prevEndSec = 0.0;
            for (int i = 0; i < dto.cues().size(); i++) {
                SubtitleCueDto cue = dto.cues().get(i);
                String rawText = cue.text() == null ? "" : cue.text();
                String rawLabel = cue.sceneLabel() == null ? "" : cue.sceneLabel();
                String rawSpeaker = cue.speaker() == null ? "" : cue.speaker();
                if (containsDisallowedControlChar(rawText)
                        || containsDisallowedControlChar(rawLabel)
                        || containsDisallowedControlChar(rawSpeaker)) {
                    throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_SUBTITLE_TEXT",
                            (i + 1) + "컷 자막에 허용되지 않는 제어 문자가 포함되어 있습니다.");
                }
                String speaker = SubtitleCueDto.normalizeSpeaker(rawSpeaker);
                if (rawSpeaker.trim().length() > 30) {
                    throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_SUBTITLE_TEXT",
                            (i + 1) + "컷 화자 이름은 30자 이내로 입력해 주세요.");
                }
                String text = rawText.trim();
                String visibleText = text.replaceAll("\\{[^}]*\\}|<[^>]*>", "").replace("\\", "").trim();
                if (text.isEmpty() || text.length() > 60 || visibleText.isEmpty()) {
                    throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_SUBTITLE_TEXT",
                            (i + 1) + "컷 자막은 서식 태그 제외 1~60자 사이로 입력해 주세요.");
                }
                double roundedStart = Math.round(cue.startSec() * 10.0) / 10.0;
                double roundedEnd = Math.round(cue.endSec() * 10.0) / 10.0;
                if (roundedStart < 0.0 || roundedEnd <= roundedStart) {
                    throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_SUBTITLE_TIMECODE",
                            (i + 1) + "컷 종료 시점은 시작 시점보다 커야 합니다.");
                }
                if (roundedStart + 0.001 < prevEndSec) {
                    throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_SUBTITLE_TIMECODE",
                            (i + 1) + "컷 시작 시점(" + roundedStart + "초)이 이전 컷 종료 시점(" + prevEndSec + "초)과 겹칩니다.");
                }
                if (roundedEnd > row.durationSec() + 0.6) {
                    throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_SUBTITLE_TIMECODE",
                            (i + 1) + "컷 종료 시점(" + roundedEnd + "초)이 영상 길이(" + row.durationSec() + "초)를 초과합니다.");
                }
                prevEndSec = roundedEnd;
                normalized.add(new SubtitleCueDto(
                        i + 1,
                        roundedStart,
                        roundedEnd,
                        cue.sceneLabel() == null || cue.sceneLabel().isBlank() ? (i + 1) + "컷" : cue.sceneLabel(),
                        text,
                        speaker
                ));
            }

            List<String> existingKeys = jdbcTemplate.queryForList(
                    "SELECT video_s3_key FROM video_versions WHERE request_id = ? AND version = ?",
                    String.class, requestId, version);
            if (existingKeys.isEmpty()) {
                throw new ApiException(HttpStatus.NOT_FOUND, "VERSION_NOT_FOUND",
                        "해당 영상 버전(v" + version + ")을 찾을 수 없습니다.");
            }
            // V7 연속 마스터(무자막·무BGM 원본 음성 트랙)가 있으면 음성 싱크 정렬 1순위로 사용
            List<String> sourceKeys = jdbcTemplate.queryForList(
                    "SELECT source_video_key FROM pipeline_jobs "
                            + "WHERE request_id = ? AND target_version = ? AND status = 'DONE' "
                            + "AND source_video_key IS NOT NULL AND source_video_key <> '' "
                            + "ORDER BY id DESC LIMIT 1",
                    String.class, requestId, version);
            String sourceAudioKey = sourceKeys.isEmpty() ? null : sourceKeys.get(0);

            SubtitleStyleCode effectiveStyle = dto.subtitleStyle() != null ? dto.subtitleStyle() : row.subtitleStyle();
            boolean styleChanged = dto.subtitleStyle() != null && dto.subtitleStyle() != row.subtitleStyle();
            boolean prevEndingCard = extractIncludeEndingCard(row.clarifyAnswersJson());
            boolean effectiveEndingCard = dto.includeEndingCard() != null ? dto.includeEndingCard() : prevEndingCard;
            boolean endingCardChanged = dto.includeEndingCard() != null && effectiveEndingCard != prevEndingCard;
            SystemPolicyDto policy = policyService.get();
            boolean showWatermark = policy.enforceAiWatermark() || row.showAiWatermark();
            return new SubtitlePrecheck(
                    actor.getId(), actor.getName(), row.title(), row.dept(), row.durationSec(),
                    row.aspectRatio(), row.resolution(),
                    row.desiredPublishDate().toString(), parseStringList(row.selectedFactsJson()),
                    existingKeys.get(0), sourceAudioKey, effectiveStyle, styleChanged,
                    effectiveEndingCard, endingCardChanged,
                    Boolean.TRUE.equals(dto.autoAlignTiming()),
                    showWatermark, policy.aiWatermarkText(), List.copyOf(normalized));
        });

        // 2단계(TX 밖): 요청 시 음성 싱크 자동 정렬($0) + 실MP4·FFmpeg 환경이면 클린 마스터 기반 자막·엔딩카드 재합성
        List<SubtitleCueDto> finalCues = pre.cues();
        String alignMethod = null;
        String speechQaNote = "";
        if (pre.autoAlignRequested()) {
            String audioKey = pre.sourceAudioKey();
            // 2구간/5초 슬라이스 등이 source_video_key로 잘못 기록된 경우 전체 길이(-raw.mp4)로 안전 폴백 (v2.21)
            if (audioKey != null && storageService.sizeBytes(audioKey) > 256L && composerService.isFfmpegAvailable()) {
                double probedSec = composerService.probeClipDurationSec(
                        storageService.resolveManagedPath(audioKey), pre.durationSec());
                if (probedSec < pre.durationSec() - 3.5) {
                    audioKey = null;
                }
            }
            boolean fellBackToBurnedVideo = false;
            if (audioKey == null || storageService.sizeBytes(audioKey) <= 256L) {
                String rawKey = FfmpegVideoComposerService.extractRawMasterKey(pre.existingVideoKey());
                if (rawKey != null && storageService.sizeBytes(rawKey) > 256L) {
                    audioKey = rawKey;
                } else {
                    audioKey = pre.existingVideoKey();
                    fellBackToBurnedVideo = true;
                }
            }
            if (audioKey != null && storageService.sizeBytes(audioKey) > 256L) {
                Path audioPath = storageService.resolveManagedPath(audioKey);
                // 엔딩카드(2.5초)가 포함된 최종 MP4로 폴백 정렬할 경우 자막이 엔딩카드 구간 및 S06 허용 상한(+0.6s)을 넘지 않도록 제한 (v2.29)
                double maxAlignEnd = fellBackToBurnedVideo ? pre.durationSec() : (pre.durationSec() + 0.5);
                var aligned = subtitleTimingAlignerService.alignCuesToSingleMedia(
                        audioPath, pre.cues(), pre.durationSec(), maxAlignEnd);
                finalCues = aligned.cues();
                alignMethod = aligned.method();
                speechQaNote = aligned.speechQaNote() == null ? "" : aligned.speechQaNote();
            }
        }
        final List<SubtitleCueDto> cuesToPersist = finalCues;
        String endingTag = pre.includeEndingCard() ? " + 공식 엔딩카드" : "";
        String qaTag = speechQaNote.isBlank() ? "" : " · " + speechQaNote;
        final String versionNote = truncate(
                pre.style() == SubtitleStyleCode.NONE
                        ? "자막 없음 반영" + endingTag + " ($0)"
                        : (alignMethod != null && !"planned-fixed".equals(alignMethod)
                                ? "음성 싱크 자동 정렬 (" + alignMethod + qaTag + ")" + endingTag + " ($0)"
                                : "자막 교정 반영" + endingTag + " ($0)"),
                255);

        FfmpegVideoComposerService.EndingCardSpec endingSpec = pre.includeEndingCard()
                ? FfmpegVideoComposerService.EndingCardSpec.forDepartment(
                        pre.dept(), pre.selectedFacts(), pre.desiredPublishDate())
                : null;
        var recomposed = composerService.recomposeSubtitlesOnly(
                requestId, version, pre.existingVideoKey(), pre.style(),
                pre.showWatermark(), pre.watermarkText(), cuesToPersist, endingSpec,
                pre.aspectRatio(), pre.resolution(), pre.durationSec());

        // 3단계(짧은 쓰기 TX): 상태·버전 재검증 + DB 갱신 + 신규 videoUrl 포함 응답 반환
        String[] oldKeyToDelete = { null };
        ContentRequestResponseDto response;
        try {
            response = txTemplate.execute(status -> {
                User actor = loadActiveUser(actorId);
                requireReviewerOrAdmin(actor);
                RequestRow lockedRow = loadRequestRowForUpdate(requestId);
                enforceCanView(actor, lockedRow);
                if (lockedRow.status() != RequestStatus.REVIEW_PENDING || lockedRow.currentVersion() != version) {
                    throw new ApiException(HttpStatus.CONFLICT, "NOT_IN_REVIEW",
                            "자막 반영 중 검수 상태 또는 버전이 변경되었습니다. 화면을 새로고침해 주세요.");
                }

                List<String> currentKeys = jdbcTemplate.queryForList(
                        "SELECT video_s3_key FROM video_versions WHERE request_id = ? AND version = ?",
                        String.class, requestId, version);
                if (currentKeys.isEmpty()) {
                    throw new ApiException(HttpStatus.NOT_FOUND, "VERSION_NOT_FOUND",
                            "해당 영상 버전(v" + version + ")을 찾을 수 없습니다.");
                }
                String currentKey = currentKeys.get(0);
                if (!java.util.Objects.equals(currentKey, pre.existingVideoKey())) {
                    throw new ApiException(HttpStatus.CONFLICT, "SUBTITLE_CONFLICT",
                            "다른 사용자가 방금 자막을 수정했습니다. 화면을 새로고침한 뒤 다시 시도해 주세요.");
                }

                String newThumbUrl = null;
                if (recomposed.isPresent()) {
                    var res = recomposed.get();
                    jdbcTemplate.update(
                            "UPDATE video_versions SET cues_json = ?::jsonb, note = ?, "
                                    + "video_s3_key = ?, video_url = ? WHERE request_id = ? AND version = ?",
                            toJson(cuesToPersist), versionNote, res.videoStorageKey(), res.videoPublicUrl(), requestId, version);
                    if (currentKey != null && !currentKey.equals(res.videoStorageKey())) {
                        oldKeyToDelete[0] = currentKey;
                        String oldThumbKey = FfmpegVideoComposerService.extractThumbnailKey(currentKey);
                        String oldThumbUrl = oldThumbKey == null ? null : "/api/v1/files/" + oldThumbKey;
                        if (res.thumbnailStorageKey() != null
                                && (lockedRow.thumbImageUrl() == null || lockedRow.thumbImageUrl().equals(oldThumbUrl))) {
                            newThumbUrl = "/api/v1/files/" + res.thumbnailStorageKey();
                        }
                    }
                } else {
                    jdbcTemplate.update(
                            "UPDATE video_versions SET cues_json = ?::jsonb, note = ? "
                                    + "WHERE request_id = ? AND version = ?",
                            toJson(cuesToPersist), versionNote, requestId, version);
                }
                boolean metaChanged = pre.styleChanged() || pre.endingCardChanged();
                String updatedClarifyJson = metaChanged
                        ? serializeClarifyWithMeta(parseClarifyAnswers(lockedRow.clarifyAnswersJson()),
                                lockedRow.clarifyAnswersJson(),
                                pre.styleChanged() ? pre.style() : null,
                                null,
                                pre.endingCardChanged() ? pre.includeEndingCard() : null)
                        : lockedRow.clarifyAnswersJson();
                if (newThumbUrl != null) {
                    jdbcTemplate.update(
                            "UPDATE content_requests SET thumb_image_url = ?, subtitle_style = ?, "
                                    + "clarify_answers_json = ?::jsonb, updated_at = NOW() WHERE id = ?",
                            newThumbUrl, pre.style().toDbColumnCode(),
                            updatedClarifyJson == null || updatedClarifyJson.isBlank() ? "{}" : updatedClarifyJson,
                            requestId);
                } else if (metaChanged) {
                    jdbcTemplate.update(
                            "UPDATE content_requests SET subtitle_style = ?, clarify_answers_json = ?::jsonb, "
                                    + "updated_at = NOW() WHERE id = ?",
                            pre.style().toDbColumnCode(),
                            updatedClarifyJson == null || updatedClarifyJson.isBlank() ? "{}" : updatedClarifyJson,
                            requestId);
                } else {
                    jdbcTemplate.update("UPDATE content_requests SET updated_at = NOW() WHERE id = ?", requestId);
                }
                auditLogService.record(actor.getId(), actor.getName(), versionNote,
                        "#" + requestId + " v" + version + " " + lockedRow.title());
                return hydrateOne(loadRequestRow(requestId));
            });
        } catch (RuntimeException e) {
            recomposed.ifPresent(res -> {
                storageService.deleteQuietly(res.videoStorageKey());
                storageService.deleteQuietly(res.thumbnailStorageKey());
                storageService.deleteQuietly(res.rawMasterStorageKey());
            });
            throw e;
        }

        // 커밋 성공 후: 대표 SRT 파일 갱신 및 교체된 구 파일 정리
        try {
            Path srtPath = storageService.resolveManagedPath("videos/req-" + requestId + "-v" + version + ".srt");
            subtitleSrtService.writeSrtFile(srtPath, cuesToPersist);
        } catch (Exception e) {
            log.warn("Failed to rewrite canonical SRT for request #{} v{}: {}", requestId, version, e.getMessage());
        }
        if (oldKeyToDelete[0] != null) {
            Set<String> oldFiles = new LinkedHashSet<>();
            oldFiles.add(oldKeyToDelete[0]);
            String oldThumb = FfmpegVideoComposerService.extractThumbnailKey(oldKeyToDelete[0]);
            if (oldThumb != null) {
                oldFiles.add(oldThumb);
            }
            String oldRaw = FfmpegVideoComposerService.extractRawMasterKey(oldKeyToDelete[0]);
            if (oldRaw != null) {
                oldFiles.add(oldRaw);
            }
            filterUnreferencedStorageKeys(oldFiles).forEach(storageService::deleteQuietly);
        }
        return response;
    }

    @Transactional
    public ContentRequestResponseDto submitReview(
            Long actorId,
            Long requestId,
            SubmitReviewRequestDto dto
    ) {
        User actor = loadActiveUser(actorId);
        requireReviewerOrAdmin(actor);
        RequestRow row = loadRequestRowForUpdate(requestId);
        enforceCanView(actor, row);
        if (row.status() != RequestStatus.REVIEW_PENDING) {
            throw new ApiException(HttpStatus.CONFLICT, "NOT_IN_REVIEW",
                    "검수 대기 상태의 영상만 승인 또는 반려할 수 있습니다.");
        }
        if (dto.decision() != ReviewDecision.APPROVED && dto.decision() != ReviewDecision.REJECTED) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_DECISION",
                    "검수 판정은 APPROVED 또는 REJECTED만 허용됩니다.");
        }
        if (dto.decision() == ReviewDecision.APPROVED
                && actor.getRole() != UserRole.ADMIN
                && actor.getId().equals(row.requesterId())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "SELF_APPROVAL_FORBIDDEN",
                    "본인이 요청한 영상은 직접 승인할 수 없습니다. 검수자 또는 관리자의 승인이 필요합니다.");
        }

        String trimmedComment = dto.comment() == null ? "" : dto.comment().trim();
        if (dto.decision() == ReviewDecision.REJECTED) {
            if (dto.reasonCode() == null) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "REJECT_REASON_REQUIRED",
                        "반려 사유를 선택해 주세요.");
            }
            if (trimmedComment.length() < 4) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "REVIEW_COMMENT_TOO_SHORT",
                        "반려 시 수정 안내 의견을 4자 이상 입력해 주세요.");
            }
        }

        RequestStatus nextStatus = dto.decision() == ReviewDecision.APPROVED
                ? RequestStatus.PUBLISH_PENDING
                : RequestStatus.REJECTED;
        String reviewId = "rv-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);

        jdbcTemplate.update(
                "INSERT INTO reviews (id, request_id, version, reviewer_id, reviewer_name, decision, reason_code, comment) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                reviewId, requestId, row.currentVersion(), actor.getId(), actor.getName(),
                dto.decision().name(),
                dto.decision() == ReviewDecision.REJECTED && dto.reasonCode() != null ? dto.reasonCode().name() : null,
                trimmedComment);
        jdbcTemplate.update(
                "UPDATE content_requests SET status = ?, updated_at = NOW() WHERE id = ?",
                nextStatus.name(), requestId);

        if (dto.decision() == ReviewDecision.APPROVED) {
            auditLogService.record(actor.getId(), actor.getName(), "검수 승인",
                    "#" + requestId + " " + row.title());
            notificationService.notifyUser(
                    row.requesterId(),
                    "‘" + row.title() + "’ 영상이 검수 승인되어 배포 대기 상태로 넘어갔습니다.",
                    "/requests/" + requestId + "/review");
            notificationService.notifyRoles(
                    List.of(UserRole.ADMIN),
                    "검수 승인 완료: ‘" + row.title() + "’ 영상을 배포 관리에서 게시할 수 있습니다.",
                    "/publications");
        } else {
            auditLogService.record(actor.getId(), actor.getName(), "검수 반려",
                    "#" + requestId + " " + row.title() + " (" + dto.reasonCode().name() + ")");
            notificationService.notifyUser(
                    row.requesterId(),
                    "‘" + row.title() + "’ 영상에 수정 요청(반려)이 도착했습니다: " + truncate(trimmedComment, 80),
                    "/requests/" + requestId + "/edit");
        }

        return hydrateOne(loadRequestRow(requestId));
    }

    /**
     * S06 부분 재생성 / 1차→2차 텍스트 지시 전체 수정 (v2.21 3단계 txTemplate 분리).
     * - 1단계(짧은 읽기 TX): 권한·상태·예산 사전 검증 및 LLM 입력 로드 (system_policies 전역 락 미점유)
     * - 2단계(TX 밖): 20~240초 걸릴 수 있는 로컬/외부 LLM 호출을 DB 커넥션 없이 수행
     * - 3단계(짧은 쓰기 TX): 행 잠금·버전 재확인·최종 예산 락·DB 반영 및 워커 잡 등록
     */
    public ContentRequestResponseDto requestPartialRegen(
            Long actorId,
            Long requestId,
            PartialRegenRequestDto dto
    ) {
        if (!activePartialRegenRequests.add(requestId)) {
            throw new ApiException(HttpStatus.CONFLICT, "PARTIAL_REGEN_IN_PROGRESS",
                    "해당 요청의 부분 재생성을 이미 처리 중입니다. 잠시 후 다시 시도해 주세요.");
        }
        try {
            return executePartialRegen(actorId, requestId, dto);
        } finally {
            activePartialRegenRequests.remove(requestId);
        }
    }

    private ContentRequestResponseDto executePartialRegen(
            Long actorId,
            Long requestId,
            PartialRegenRequestDto dto
    ) {
        TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
        // 1단계(짧은 읽기 TX): 전역 락 없이 사전 검증 및 수정 대상 스냅샷 로드
        PartialRegenPrecheck pre = txTemplate.execute(txStatus -> {
            User actor = loadActiveUser(actorId);
            requireReviewerOrAdmin(actor);
            RequestRow row = loadRequestRow(requestId);
            enforceCanView(actor, row);
            if (row.status() != RequestStatus.REVIEW_PENDING && row.status() != RequestStatus.REJECTED) {
                throw new ApiException(HttpStatus.CONFLICT, "NOT_REGENERATABLE",
                        "검수 대기(REVIEW_PENDING) 또는 반려(REJECTED) 상태에서만 부분 재생성을 요청할 수 있습니다.");
            }
            ensureNoActivePipelineJob(requestId);

            VideoResolution targetRes = dto.resolution() != null ? dto.resolution() : row.resolution();
            PipelineStep targetStep = PipelineStep.valueOf(dto.target().name());
            int cutCount = resolveActiveCutCount(requestId, row.selectedProposalId(), row.durationSec());
            int nextVersion = row.currentVersion() + 1;

            List<Integer> targetScenes = List.of();
            if (targetStep == PipelineStep.CLIPS && dto.sceneNos() != null && !dto.sceneNos().isEmpty()) {
                targetScenes = dto.sceneNos().stream().distinct().sorted().toList();
                for (Integer sceneNo : targetScenes) {
                    if (sceneNo == null || sceneNo < 1 || sceneNo > cutCount) {
                        throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_SCENE_NOS",
                                "유효한 장면 번호(1~" + cutCount + ")만 선택할 수 있습니다.");
                    }
                }
            }

            Set<Integer> existingPriorScenes = new HashSet<>(jdbcTemplate.queryForList(
                    "SELECT DISTINCT scene_no FROM job_cut_tasks "
                            + "WHERE request_id = ? AND version < ? AND status = 'DONE'",
                    Integer.class, requestId, nextVersion));
            int reusedCuts = 0;
            int generatedCuts = 0;
            if (targetStep == PipelineStep.SUBTITLE || targetStep == PipelineStep.COMPOSE) {
                for (int sNo = 1; sNo <= cutCount; sNo++) {
                    if (!existingPriorScenes.contains(sNo)) {
                        throw new ApiException(HttpStatus.CONFLICT, "MISSING_PRIOR_CLIPS",
                                "전체 장면(1~" + cutCount + "컷)의 기존 완성 영상이 없어 자막·합성만 재생성할 수 없습니다. 전체 영상 다시 만들기로 진행해 주세요.");
                    }
                }
                reusedCuts = cutCount;
                generatedCuts = 0;
            } else if (targetStep == PipelineStep.TTS) {
                for (int sNo = 1; sNo <= cutCount; sNo++) {
                    if (existingPriorScenes.contains(sNo)) {
                        reusedCuts++;
                    } else {
                        generatedCuts++;
                    }
                }
            } else if (targetStep == PipelineStep.CLIPS && !targetScenes.isEmpty()) {
                Set<Integer> targetSet = new HashSet<>(targetScenes);
                for (int sNo = 1; sNo <= cutCount; sNo++) {
                    if (!targetSet.contains(sNo) && existingPriorScenes.contains(sNo)) {
                        reusedCuts++;
                    } else {
                        generatedCuts++;
                    }
                }
            } else {
                generatedCuts = cutCount;
            }

            if ((reusedCuts > 0 || (targetStep == PipelineStep.CLIPS && !targetScenes.isEmpty()))
                    && dto.resolution() != null && dto.resolution() != row.resolution()) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "RESOLUTION_MISMATCH",
                        "기존 영상 컷을 재사용하는 부분 재생성은 현재 해상도(" + row.resolution().getCode() + ")와 동일해야 합니다.");
            }
            // 반려 상태에서 PUT으로 해상도·화면비율을 바꾼 뒤 기존 컷을 재사용하는 부분 재생성 차단 (v2.25)
            if (reusedCuts > 0) {
                Set<Integer> targetSceneSet = new HashSet<>(targetScenes);
                List<Map<String, Object>> priorCutSpecs = jdbcTemplate.queryForList(
                        "SELECT DISTINCT ON (scene_no) scene_no, resolution, aspect_ratio "
                                + "FROM job_cut_tasks "
                                + "WHERE request_id = ? AND version < ? AND status = 'DONE' "
                                + "ORDER BY scene_no ASC, version DESC",
                        requestId, nextVersion);
                for (Map<String, Object> spec : priorCutSpecs) {
                    int sNo = ((Number) spec.get("scene_no")).intValue();
                    if (sNo < 1 || sNo > cutCount) {
                        continue;
                    }
                    if (targetStep == PipelineStep.CLIPS && targetSceneSet.contains(sNo)) {
                        continue;
                    }
                    String prevRes = spec.get("resolution") == null ? null : String.valueOf(spec.get("resolution"));
                    String prevAr = spec.get("aspect_ratio") == null ? null : String.valueOf(spec.get("aspect_ratio"));
                    if ((prevRes != null && !prevRes.isBlank() && !prevRes.equalsIgnoreCase(targetRes.getCode()))
                            || (prevAr != null && !prevAr.isBlank() && !prevAr.equalsIgnoreCase(row.aspectRatio().getCode()))) {
                        throw new ApiException(HttpStatus.BAD_REQUEST, "RESOLUTION_MISMATCH",
                                "기존 영상 컷의 해상도/화면비율(" + prevRes + " · " + prevAr
                                        + ")이 현재 요청 설정(" + targetRes.getCode() + " · " + row.aspectRatio().getCode()
                                        + ")과 달라 부분 재생성할 수 없습니다. 전체 영상 다시 만들기로 진행해 주세요.");
                    }
                }
            }

            SystemPolicyDto policy = policyService.get();
            BigDecimal projectedAddCost = calculatePartialRegenCost(
                    targetStep, row.durationSec(), generatedCuts, targetScenes, targetRes);
            if (projectedAddCost.compareTo(BigDecimal.ZERO) > 0) {
                precheckBudgetDelta(row.totalCostUsd(), projectedAddCost, policy);
            }

            String revisionPrompt = dto.revisionPrompt() == null ? "" : dto.revisionPrompt().trim();
            boolean keepProtagonist = dto.keepProtagonist() == null || dto.keepProtagonist();
            boolean isIterativeFullRevision = !revisionPrompt.isEmpty()
                    && (targetStep == PipelineStep.SCRIPT || (targetStep == PipelineStep.CLIPS && targetScenes.isEmpty()));

            List<ProposalSceneDto> currentScenes = List.of();
            List<ScriptPlannerAdapter.PhotoContext> photoContexts = List.of();
            List<CutDirectiveInput> cutDirectiveInputs = new ArrayList<>();

            if (isIterativeFullRevision && row.selectedProposalId() != null && !row.selectedProposalId().isBlank()) {
                List<ProposalVariantDto> allProps = loadProposals(requestId);
                currentScenes = allProps.stream()
                        .filter(p -> row.selectedProposalId().equals(p.id()))
                        .findFirst()
                        .map(ProposalVariantDto::scenes)
                        .orElse(List.of());
                if (!currentScenes.isEmpty()) {
                    photoContexts = toPhotoContexts(loadPhotos(requestId));
                }
            } else if (targetStep == PipelineStep.CLIPS && dto.cutPrompts() != null && !dto.cutPrompts().isEmpty()
                    && row.selectedProposalId() != null && !row.selectedProposalId().isBlank()) {
                Set<Integer> allowedScenes = targetScenes.isEmpty() ? null : new HashSet<>(targetScenes);
                for (Map.Entry<Integer, String> entry : dto.cutPrompts().entrySet()) {
                    Integer sceneNo = entry.getKey();
                    String rawDir = entry.getValue();
                    if (sceneNo == null || sceneNo < 1 || sceneNo > cutCount || rawDir == null || rawDir.isBlank()) {
                        continue;
                    }
                    if (allowedScenes != null && !allowedScenes.contains(sceneNo)) {
                        continue;
                    }
                    String cleanedDir = rawDir.replaceAll("[\\r\\n\\u0000-\\u001F\\u007F]+", " ")
                            .replace('[', '(').replace(']', ')').trim();
                    if (cleanedDir.isEmpty()) {
                        continue;
                    }
                    List<Map<String, Object>> existingRows = jdbcTemplate.queryForList(
                            "SELECT ps.visual_prompt_en, ps.narration_ko FROM proposal_scenes ps "
                                    + "JOIN request_proposals rp ON rp.id = ps.proposal_id "
                                    + "WHERE rp.request_id = ? AND ps.proposal_id = ? AND ps.scene_no = ?",
                            requestId, row.selectedProposalId(), sceneNo);
                    if (existingRows.isEmpty()) {
                        continue;
                    }
                    String existing = existingRows.get(0).get("visual_prompt_en") == null
                            ? "" : existingRows.get(0).get("visual_prompt_en").toString().trim();
                    String existingNarration = existingRows.get(0).get("narration_ko") == null
                            ? "" : existingRows.get(0).get("narration_ko").toString().trim();
                    cutDirectiveInputs.add(new CutDirectiveInput(sceneNo, existing, existingNarration, cleanedDir));
                }
            }

            return new PartialRegenPrecheck(
                    row.title(), row.dept(), row.durationSec(), row.aspectRatio(),
                    row.status(), row.resolution(), row.updatedAt(),
                    row.currentVersion(), nextVersion, targetRes, targetStep,
                    generatedCuts, List.copyOf(targetScenes), projectedAddCost, revisionPrompt,
                    keepProtagonist, isIterativeFullRevision, row.selectedProposalId(),
                    parseClarifyAnswers(row.clarifyAnswersJson()),
                    List.copyOf(currentScenes), List.copyOf(photoContexts), List.copyOf(cutDirectiveInputs));
        });

        // 2단계(TX 밖): LLM 호출 수행 (DB 커넥션·전역 락 무점유)
        List<ProposalSceneDto> revisedScenes = List.of();
        Map<Integer, String> refinedCutMap = new LinkedHashMap<>();
        List<String> cutPromptLog = new ArrayList<>();

        if (pre.isIterativeFullRevision() && !pre.currentScenes().isEmpty()) {
            revisedScenes = scriptPlannerAdapter.reviseProposalScenes(
                    new ScriptPlannerAdapter.RevisionCommand(
                            requestId, pre.title(), pre.dept(), pre.durationSec(), pre.aspectRatio(),
                            pre.revisionPrompt(), pre.keepProtagonist(), pre.currentScenes(),
                            pre.clarifyAnswers(), pre.photoContexts()));
            cutPromptLog.add("2차 전체 수정(" + (pre.keepProtagonist() ? "주인공 유지" : "새 인물") + "): "
                    + truncate(pre.revisionPrompt(), 160));
        } else if (!pre.cutDirectiveInputs().isEmpty()) {
            for (CutDirectiveInput inp : pre.cutDirectiveInputs()) {
                String refinedDir = scriptPlannerAdapter.refineCutRevisionDirective(
                        new ScriptPlannerAdapter.CutDirectiveCommand(
                                requestId, pre.dept(), inp.sceneNo(),
                                inp.existingNarration(), inp.existingPrompt(), inp.cleanedDir()));
                String safeRefined = (refinedDir == null || refinedDir.isBlank() ? inp.cleanedDir() : refinedDir)
                        .replaceAll("[\\r\\n\\u0000-\\u001F\\u007F]+", " ")
                        .replace('[', '(').replace(']', ')').trim();
                String basePrompt = inp.existingPrompt().replaceAll("\\s*\\[Revision directive:[^\\]]*\\]", "").trim();
                String merged = basePrompt.isEmpty()
                        ? safeRefined
                        : basePrompt + " [Revision directive: " + safeRefined + "]";
                refinedCutMap.put(inp.sceneNo(), enforceVisualPromptSafety(merged, pre.aspectRatio()));
                cutPromptLog.add(inp.sceneNo() + "컷: " + truncate(inp.cleanedDir(), 120));
            }
        }

        final List<ProposalSceneDto> finalRevisedScenes = revisedScenes;
        final Map<Integer, String> finalRefinedCutMap = refinedCutMap;
        final List<String> finalCutPromptLog = cutPromptLog;

        // 3단계(짧은 쓰기 TX): 행 잠금·버전 재검증·최종 예산 락·DB 반영 및 워커 등록
        return txTemplate.execute(txStatus -> {
            User actor = loadActiveUser(actorId);
            requireReviewerOrAdmin(actor);
            RequestRow row = loadRequestRowForUpdate(requestId);
            enforceCanView(actor, row);
            if (row.status() != RequestStatus.REVIEW_PENDING && row.status() != RequestStatus.REJECTED) {
                throw new ApiException(HttpStatus.CONFLICT, "NOT_REGENERATABLE",
                        "검수 대기(REVIEW_PENDING) 또는 반려(REJECTED) 상태에서만 부분 재생성을 요청할 수 있습니다.");
            }
            if (row.currentVersion() != pre.baseVersion()
                    || row.status() != pre.baseStatus()
                    || row.durationSec() != pre.durationSec()
                    || row.resolution() != pre.baseResolution()
                    || !java.util.Objects.equals(row.selectedProposalId(), pre.selectedProposalId())
                    || !java.util.Objects.equals(row.updatedAt(), pre.baseUpdatedAt())) {
                throw new ApiException(HttpStatus.CONFLICT, "VERSION_CONFLICT",
                        "다른 사용자가 먼저 영상을 수정했습니다. 새로고침 후 다시 시도해 주세요.");
            }
            ensureNoActivePipelineJob(requestId);

            SystemPolicyDto policy = policyService.get();
            BigDecimal finalProjectedAddCost = calculatePartialRegenCost(
                    pre.targetStep(), row.durationSec(), pre.generatedCuts(), pre.targetScenes(), pre.targetRes());
            if (finalProjectedAddCost.compareTo(BigDecimal.ZERO) > 0) {
                enforceBudgetDelta(row.totalCostUsd(), finalProjectedAddCost, policy);
            }

            if (pre.isIterativeFullRevision() && !finalRevisedScenes.isEmpty()
                    && row.selectedProposalId() != null && !row.selectedProposalId().isBlank()) {
                Set<String> validAssetIds = new HashSet<>(jdbcTemplate.queryForList(
                        "SELECT id FROM request_assets WHERE request_id = ?", String.class, requestId));
                for (ProposalSceneDto sc : finalRevisedScenes) {
                    String safeVis = enforceVisualPromptSafety(sc.visualPromptEn(), row.aspectRatio());
                    String rawImg = sc.imageUrl() == null ? null : MediaUrlSigner.stripSignatureQuery(sc.imageUrl());
                    String safePhotoId = (sc.photoId() != null && validAssetIds.contains(sc.photoId()))
                            ? sc.photoId() : null;
                    jdbcTemplate.update(
                            "UPDATE proposal_scenes ps SET label = ?, narration_ko = ?, visual_prompt_en = ?, "
                                    + "photo_id = ?, image_url = COALESCE(?, ps.image_url) "
                                    + "FROM request_proposals rp "
                                    + "WHERE ps.proposal_id = rp.id AND rp.request_id = ? "
                                    + "AND ps.proposal_id = ? AND ps.scene_no = ?",
                            truncate(sc.label(), 80),
                            truncate(sc.narrationKo(), 200),
                            safeVis,
                            safePhotoId,
                            rawImg,
                            requestId, row.selectedProposalId(), sc.sceneNo());
                }
            } else if (!finalRefinedCutMap.isEmpty()
                    && row.selectedProposalId() != null && !row.selectedProposalId().isBlank()) {
                for (Map.Entry<Integer, String> entry : finalRefinedCutMap.entrySet()) {
                    jdbcTemplate.update(
                            "UPDATE proposal_scenes ps SET visual_prompt_en = ? "
                                    + "FROM request_proposals rp "
                                    + "WHERE ps.proposal_id = rp.id AND rp.request_id = ? "
                                    + "AND ps.proposal_id = ? AND ps.scene_no = ?",
                            entry.getValue(), requestId, row.selectedProposalId(), entry.getKey());
                }
            }

            String comment;
            if (dto.comment() != null && !dto.comment().isBlank()) {
                comment = dto.comment().trim();
                if (!finalCutPromptLog.isEmpty()) {
                    comment = truncate(comment + "\n[컷 수정 지시] " + String.join(" / ", finalCutPromptLog), 2000);
                }
            } else if (!finalCutPromptLog.isEmpty()) {
                comment = truncate("[컷 수정 지시] " + String.join(" / ", finalCutPromptLog), 2000);
            } else {
                comment = pre.targetStep().name()
                        + (pre.targetScenes().isEmpty() ? "" : " " + pre.targetScenes() + "컷")
                        + " 부분 재생성 요청";
            }

            String reviewId = "rv-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            jdbcTemplate.update(
                    "INSERT INTO reviews (id, request_id, version, reviewer_id, reviewer_name, decision, reason_code, comment) "
                            + "VALUES (?, ?, ?, ?, ?, 'PARTIAL_REGEN', NULL, ?)",
                    reviewId, requestId, row.currentVersion(), actor.getId(), actor.getName(), comment);

            int startIdx = pre.isIterativeFullRevision() ? 0 : ORDERED_STEPS.indexOf(pre.targetStep());
            for (int i = 0; i < ORDERED_STEPS.size(); i++) {
                PipelineStep s = ORDERED_STEPS.get(i);
                if (i >= startIdx) {
                    jdbcTemplate.update(
                            "INSERT INTO job_steps (request_id, step, status, attempts, cost_usd, log) "
                                    + "VALUES (?, ?, 'PENDING', 0, 0.0000, '부분 재생성 대기 중') "
                                    + "ON CONFLICT (request_id, step) DO UPDATE SET "
                                    + "status = 'PENDING', cost_usd = 0.0000, duration_sec = NULL, "
                                    + "preview_text = NULL, error_message = NULL, "
                                    + "log = '부분 재생성 대기 중', updated_at = NOW()",
                            requestId, s.name());
                }
            }

            String jobType = pre.isIterativeFullRevision()
                    ? "FULL"
                    : (pre.targetStep() == PipelineStep.SUBTITLE ? "SUBTITLE_ONLY" : "PARTIAL_REGEN");
            PipelineStep queuedTargetStep = pre.isIterativeFullRevision() ? null : pre.targetStep();
            List<Integer> queuedTargetScenes = pre.isIterativeFullRevision() ? List.of() : pre.targetScenes();
            String updatedClarify = serializeClarifyWithMeta(
                    parseClarifyAnswers(row.clarifyAnswersJson()),
                    row.clarifyAnswersJson(),
                    null,
                    pre.keepProtagonist());
            jdbcTemplate.update(
                    "UPDATE content_requests SET status = 'QUEUED', current_version = ?, resolution = ?, "
                            + "clarify_answers_json = ?::jsonb, updated_at = NOW() "
                            + "WHERE id = ?",
                    pre.nextVersion(), pre.targetRes().getCode(), updatedClarify, requestId);
            enqueuePipelineJob(requestId, pre.nextVersion(), jobType, queuedTargetStep, queuedTargetScenes, pre.targetRes());

            auditLogService.record(actor.getId(), actor.getName(), "부분 재생성 요청",
                    "#" + requestId + " v" + pre.nextVersion() + " " + pre.targetStep().name()
                            + (pre.targetScenes().isEmpty() ? "" : " cuts=" + pre.targetScenes()));
            notificationService.notifyUser(
                    row.requesterId(),
                    "‘" + row.title() + "’ 영상의 부분 재생성(v" + pre.nextVersion() + ")이 대기열에 등록되었습니다: "
                            + truncate(comment, 70),
                    "/requests/" + requestId + "/progress");

            return hydrateOne(loadRequestRow(requestId));
        });
    }

    private BigDecimal calculatePartialRegenCost(
            PipelineStep targetStep,
            int totalDurationSec,
            int generatedCuts,
            List<Integer> targetScenes,
            VideoResolution resolution
    ) {
        if (targetStep == PipelineStep.SUBTITLE || targetStep == PipelineStep.COMPOSE) {
            return BigDecimal.ZERO;
        }
        BigDecimal ratePerSec = aiProperties.getKling().ratePerSecUsd(resolution);
        int regenSec;
        if (generatedCuts >= 0) {
            regenSec = generatedCuts * 5;
        } else if (targetStep == PipelineStep.TTS) {
            regenSec = 0;
        } else if (targetStep == PipelineStep.CLIPS && !targetScenes.isEmpty()) {
            regenSec = targetScenes.size() * 5;
        } else {
            regenSec = totalDurationSec;
        }
        BigDecimal clipCost = regenSec <= 0
                ? BigDecimal.ZERO
                : ratePerSec.multiply(BigDecimal.valueOf(regenSec)).setScale(2, RoundingMode.HALF_UP);
        return targetStep == PipelineStep.SCRIPT ? clipCost.add(new BigDecimal("0.01")) : clipCost;
    }

    @Transactional
    public DownloadUrlResponseDto getDownloadUrl(Long actorId, Long requestId, int version) {
        User actor = loadActiveUser(actorId);
        if (!policyService.hasPermission(actor.getRole(), RolePermissionsDto.FEATURE_DOWNLOAD_MP4)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "MP4_DOWNLOAD_FORBIDDEN",
                    "영상 파일(MP4) 로컬 다운로드는 입학홍보처 관리자(또는 인가된 역할)만 수행할 수 있습니다.");
        }
        RequestRow row = loadRequestRow(requestId);
        // 공개 배포 완료(PUBLISHED) 상태라도 최종 배포 버전(currentVersion)만 타 사용자 접근 허용 (QA13 P2-12)
        if (row.status() != RequestStatus.PUBLISHED || version != row.currentVersion()) {
            enforceCanView(actor, row);
        }

        List<String> urls = jdbcTemplate.queryForList(
                "SELECT video_url FROM video_versions WHERE request_id = ? AND version = ?",
                String.class, requestId, version);
        if (urls.isEmpty() || urls.get(0) == null || urls.get(0).isBlank()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "VIDEO_NOT_READY",
                    "해당 버전(v" + version + ")의 완성 영상 파일이 아직 준비되지 않았습니다.");
        }
        String safeTitle = row.title()
                .replaceAll("[\\u0000-\\u001F\\u007F\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069]+", "")
                .replaceAll("[\\\\/:*?\"<>|\\s]+", "_")
                .replaceAll("^_+|_+$", "");
        if (safeTitle.isBlank()) {
            safeTitle = "cnsu_shorts_" + requestId;
        }
        String logicalFileName = safeTitle + "_v" + version + ".mp4";
        auditLogService.record(actor.getId(), actor.getName(), "MP4 파일 다운로드",
                "#" + requestId + " v" + version + " " + row.title());
        return new DownloadUrlResponseDto(
                mediaUrlSigner.signUrl(urls.get(0), "videos", MediaUrlSigner.DOWNLOAD_TTL_SECONDS),
                logicalFileName);
    }

    // =========================================================================
    // 내부 도우미 (권한 · 검증 · 하이드레이션)
    // =========================================================================

    private BigDecimal estimatedProposalCost() {
        String provider = aiProperties.getLlm().getProvider();
        if (provider == null || "ollama".equalsIgnoreCase(provider.trim())) {
            return BigDecimal.ZERO;
        }
        return PROPOSAL_GENERATION_EST_COST;
    }

    private boolean canViewAllRequests(User actor) {
        if (actor.getRole() == UserRole.ADMIN) {
            return true;
        }
        return actor.getRole() == UserRole.REVIEWER
                && policyService.hasPermission(actor.getRole(), RolePermissionsDto.FEATURE_REVIEW_VIDEO);
    }

    private User loadActiveUser(Long userId) {
        return userRepository.findById(userId)
                .filter(User::isActive)
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED",
                        "로그인이 필요합니다."));
    }

    private void requireCreatorRole(User actor) {
        if (!policyService.hasPermission(actor.getRole(), RolePermissionsDto.FEATURE_CREATE_REQUEST)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "현재 역할에는 영상 요청을 생성하거나 수정할 권한이 없습니다.");
        }
    }

    private void requireReviewerOrAdmin(User actor) {
        if (!policyService.hasPermission(actor.getRole(), RolePermissionsDto.FEATURE_REVIEW_VIDEO)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "현재 역할에는 검수 작업을 수행할 권한이 없습니다.");
        }
    }

    private void enforceCanView(User actor, RequestRow row) {
        if (!canViewAllRequests(actor) && !actor.getId().equals(row.requesterId())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "본인이 등록한 요청만 열람할 수 있습니다.");
        }
    }

    private static void enforceCanEdit(User actor, RequestRow row) {
        if (actor.getRole() != UserRole.ADMIN && !actor.getId().equals(row.requesterId())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "본인이 작성한 요청만 수정할 수 있습니다.");
        }
        if (!EDITABLE_STATUSES.contains(row.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "REQUEST_NOT_EDITABLE",
                    "현재 상태(" + row.status().name() + ")에서는 요청을 수정할 수 없습니다.");
        }
    }

    private ValidatedUpsert validateUpsert(RequestUpsertRequestDto dto, boolean isCreate) {
        String title = dto.title() == null ? "" : dto.title().trim();
        String dept = dto.dept() == null ? "" : dto.dept().trim();
        String purpose = dto.purpose() == null ? "" : dto.purpose().trim();
        if (title.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "TITLE_REQUIRED", "영상 제목을 입력해 주세요.");
        }
        if (dept.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "DEPT_REQUIRED", "학과·부서를 선택해 주세요.");
        }
        int durationSec = dto.durationSec() == null ? 20 : dto.durationSec();
        if (!ALLOWED_DURATIONS.contains(durationSec)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_DURATION",
                    "영상 길이는 10초, 15초, 20초, 25초, 30초 중 하나여야 합니다.");
        }
        LocalDate desiredDate = parseDate(dto.desiredPublishDate());
        VideoResolution resolution = dto.resolution() == null ? VideoResolution.P720 : dto.resolution();
        AspectRatioCode aspectRatio = dto.aspectRatio() == null ? AspectRatioCode.LANDSCAPE_16_9 : dto.aspectRatio();
        BgmPresetCode bgmPreset = dto.bgmPreset() == null ? BgmPresetCode.CAMPUS_BRIGHT : dto.bgmPreset();
        ScriptMode scriptMode = dto.scriptMode() == null ? ScriptMode.AI : dto.scriptMode();
        String scriptText = dto.scriptText() == null ? "" : dto.scriptText().trim();
        if (scriptMode == ScriptMode.MANUAL && !scriptText.isEmpty()) {
            int speechChars = countSpeechChars(scriptText);
            int hardMax = scriptHardMaxForDuration(durationSec);
            if (speechChars > hardMax) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "SCRIPT_TOO_LONG",
                        durationSec + "초 영상 기준 공백 제외 최대 " + hardMax + "자까지 입력할 수 있습니다. (현재 " + speechChars + "자)");
            }
        }
        String ttsVoice = dto.ttsVoice() == null || dto.ttsVoice().isBlank()
                ? "ko_female_bright" : dto.ttsVoice().trim();
        SubtitleStyleCode subtitleStyle = dto.subtitleStyle() == null
                ? SubtitleStyleCode.CLEAN_WHITE : dto.subtitleStyle();

        if (dto.photos() != null && dto.photos().size() > 6) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "TOO_MANY_PHOTOS",
                    "사진은 최대 6장까지 첨부할 수 있습니다.");
        }

        return new ValidatedUpsert(
                title, dept, purpose, durationSec, resolution, aspectRatio, bgmPreset,
                scriptMode, scriptText, ttsVoice, subtitleStyle, desiredDate);
    }

    private static RequestStatus normalizeCreateStatus(RequestStatus requested) {
        if (requested == null || requested == RequestStatus.DRAFT) {
            return RequestStatus.DRAFT;
        }
        if (requested == RequestStatus.PROPOSAL_READY) {
            return RequestStatus.PROPOSAL_READY;
        }
        if (requested == RequestStatus.GENERATING || requested == RequestStatus.QUEUED) {
            return RequestStatus.QUEUED;
        }
        throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_INITIAL_STATUS",
                "허용되지 않는 초기 요청 상태입니다.");
    }

    private static RequestStatus resolveUpdateStatus(RequestStatus current, RequestStatus requested) {
        if (requested == null) {
            return current;
        }
        if (requested == RequestStatus.DRAFT || requested == RequestStatus.PROPOSAL_READY) {
            return requested;
        }
        if (requested == RequestStatus.GENERATING || requested == RequestStatus.QUEUED) {
            return RequestStatus.QUEUED;
        }
        throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_STATUS_TRANSITION",
                "요청 수정 API에서는 DRAFT, PROPOSAL_READY, QUEUED 상태로만 전환할 수 있습니다.");
    }

    private void enforceBudgetBeforeEnqueue(
            BigDecimal currentRequestCost,
            VideoResolution resolution,
            int durationSec,
            SystemPolicyDto policy
    ) {
        BigDecimal ratePerSec = aiProperties.getKling().ratePerSecUsd(resolution);
        BigDecimal estClipCost = ratePerSec.multiply(BigDecimal.valueOf(durationSec))
                .setScale(2, RoundingMode.HALF_UP);
        enforceBudgetDelta(currentRequestCost, estClipCost, policy);
    }

    private void precheckBudgetDelta(
            BigDecimal currentRequestCost,
            BigDecimal projectedAddCost,
            SystemPolicyDto policy
    ) {
        if (projectedAddCost == null || projectedAddCost.compareTo(BigDecimal.ZERO) <= 0) {
            return;
        }
        BigDecimal projectedReqCost = currentRequestCost.add(projectedAddCost);
        if (projectedReqCost.compareTo(policy.costLimitUsd()) > 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "BUDGET_EXCEEDED",
                    "예상 비용($" + projectedReqCost.setScale(2, RoundingMode.HALF_UP)
                            + ")이 요청당 상한($" + policy.costLimitUsd() + ")을 초과합니다.");
        }
        BigDecimal committedMonthly = calculateCurrentMonthCommittedUsd();
        if (committedMonthly.add(projectedAddCost).compareTo(policy.monthlyBudgetUsd()) > 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "MONTHLY_BUDGET_EXCEEDED",
                    "이번 달 누적·진행 예정 AI 비용이 월 예산($" + policy.monthlyBudgetUsd() + ")을 초과합니다.");
        }
    }

    private void enforceBudgetDelta(
            BigDecimal currentRequestCost,
            BigDecimal projectedAddCost,
            SystemPolicyDto policy
    ) {
        if (projectedAddCost == null || projectedAddCost.compareTo(BigDecimal.ZERO) <= 0) {
            return;
        }
        // 동시 요청의 월 예산 초과 레이스 및 구 정책값 참조를 차단하기 위해 정책 행을 잠그고 최신 상한을 직접 조회
        List<Map<String, Object>> lockedRows = jdbcTemplate.queryForList(
                "SELECT cost_limit_usd, monthly_budget_usd FROM system_policies WHERE id = 1 FOR UPDATE");
        BigDecimal costLimitUsd = policy.costLimitUsd();
        BigDecimal monthlyBudgetUsd = policy.monthlyBudgetUsd();
        if (!lockedRows.isEmpty()) {
            Map<String, Object> locked = lockedRows.get(0);
            if (locked.get("cost_limit_usd") instanceof BigDecimal cl) {
                costLimitUsd = cl;
            }
            if (locked.get("monthly_budget_usd") instanceof BigDecimal mb) {
                monthlyBudgetUsd = mb;
            }
        }

        BigDecimal projectedReqCost = currentRequestCost.add(projectedAddCost);
        if (projectedReqCost.compareTo(costLimitUsd) > 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "BUDGET_EXCEEDED",
                    "예상 비용($" + projectedReqCost.setScale(2, RoundingMode.HALF_UP)
                            + ")이 요청당 상한($" + costLimitUsd + ")을 초과합니다.");
        }
        // 단일 PostgreSQL MVCC 스냅샷 쿼리로 당월 실발생 + 전월 경계 포함 활성(QUEUED/RUNNING) 예약액을 원자 집계 (QA10 P1-10)
        BigDecimal committedMonthly = calculateCurrentMonthCommittedUsd();
        if (committedMonthly.add(projectedAddCost).compareTo(monthlyBudgetUsd) > 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "MONTHLY_BUDGET_EXCEEDED",
                    "이번 달 누적·진행 예정 AI 비용이 월 예산($" + monthlyBudgetUsd + ")을 초과합니다.");
        }
    }

    private BigDecimal calculateCurrentMonthSpentUsd() {
        ZonedDateTime startOfMonth = ZonedDateTime.now(KST).withDayOfMonth(1).toLocalDate().atStartOfDay(KST);
        Timestamp monthStart = Timestamp.from(startOfMonth.toInstant());
        // live 요청·컷 합계와 삭제 이후에도 유지되는 Append-only ai_cost_ledger 합계의 최댓값으로 월 예산 우회 차단 (QA13 P2-9)
        BigDecimal sum = jdbcTemplate.queryForObject(
                "SELECT GREATEST("
                        + "COALESCE((SELECT SUM(total_cost_usd) FROM content_requests WHERE created_at >= ?), 0) "
                        + "+ COALESCE((SELECT SUM(jct.cost_usd) FROM job_cut_tasks jct "
                        + "  JOIN content_requests r ON r.id = jct.request_id "
                        + "  WHERE r.created_at < ? AND jct.created_at >= ?), 0), "
                        + "COALESCE((SELECT SUM(cost_usd) FROM ai_cost_ledger WHERE billed_at >= ?), 0))",
                BigDecimal.class, monthStart, monthStart, monthStart, monthStart);
        return sum == null ? BigDecimal.ZERO : sum;
    }

    /** 단일 MVCC 스냅샷으로 당월 누적 실발생(원장 포함) + 월 경계 포함 전체 활성 잡 미집행 예약액을 함께 집계 (QA10 P1-10 · QA13 P2-9) */
    private BigDecimal calculateCurrentMonthCommittedUsd() {
        ZonedDateTime startOfMonth = ZonedDateTime.now(KST).withDayOfMonth(1).toLocalDate().atStartOfDay(KST);
        Timestamp monthStart = Timestamp.from(startOfMonth.toInstant());
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "WITH spent AS ("
                        + "  SELECT GREATEST("
                        + "       COALESCE((SELECT SUM(total_cost_usd) FROM content_requests WHERE created_at >= ?), 0) "
                        + "       + COALESCE((SELECT SUM(jct.cost_usd) FROM job_cut_tasks jct "
                        + "           JOIN content_requests r2 ON r2.id = jct.request_id "
                        + "           WHERE r2.created_at < ? AND jct.created_at >= ?), 0), "
                        + "       COALESCE((SELECT SUM(cost_usd) FROM ai_cost_ledger WHERE billed_at >= ?), 0)"
                        + "  ) AS monthly_spent_usd"
                        + "), active_jobs AS ("
                        + "  SELECT j.id, j.request_id, j.target_version, j.job_type, j.target_step, "
                        + "         j.target_scene_nos_json::text AS scene_nos, j.resolution, r.duration_sec, "
                        + "         COALESCE((SELECT COUNT(DISTINCT jct2.scene_no) FROM job_cut_tasks jct2 "
                        + "           WHERE jct2.request_id = j.request_id AND jct2.version < j.target_version "
                        + "           AND jct2.status = 'DONE' "
                        + "           AND jct2.scene_no <= GREATEST(2, LEAST(6, r.duration_sec / 5))), 0) AS prior_done_cuts, "
                        + "         COALESCE((SELECT SUM(jct.cost_usd) FROM job_cut_tasks jct "
                        + "           WHERE jct.request_id = j.request_id AND jct.version = j.target_version "
                        + "           AND jct.status = 'DONE'), 0) AS version_billed_usd "
                        + "  FROM pipeline_jobs j "
                        + "  JOIN content_requests r ON r.id = j.request_id "
                        + "  WHERE j.status IN ('QUEUED', 'RUNNING')"
                        + ") "
                        + "SELECT s.monthly_spent_usd, a.id AS job_id, a.job_type, a.target_step, "
                        + "       a.scene_nos, a.resolution, a.duration_sec, a.prior_done_cuts, a.version_billed_usd "
                        + "FROM spent s LEFT JOIN active_jobs a ON TRUE",
                monthStart, monthStart, monthStart, monthStart);

        if (rows.isEmpty()) {
            return BigDecimal.ZERO;
        }
        BigDecimal monthlySpent = rows.get(0).get("monthly_spent_usd") instanceof BigDecimal bd
                ? bd : BigDecimal.ZERO;
        BigDecimal reservedTotal = BigDecimal.ZERO;
        for (Map<String, Object> job : rows) {
            if (job.get("job_id") == null) {
                continue;
            }
            String jobType = String.valueOf(job.get("job_type"));
            String targetStepRaw = (String) job.get("target_step");
            int durationSec = ((Number) job.get("duration_sec")).intValue();
            int cutCount = cutCountForDuration(durationSec);
            int priorDoneCuts = job.get("prior_done_cuts") instanceof Number n ? n.intValue() : 0;
            VideoResolution res = VideoResolution.from(String.valueOf(job.get("resolution")));
            List<Integer> sceneNos = parseIntList((String) job.get("scene_nos"));
            BigDecimal alreadyBilled = job.get("version_billed_usd") instanceof BigDecimal bd
                    ? bd : BigDecimal.ZERO;
            if ("SUBTITLE_ONLY".equals(jobType)) {
                continue;
            }
            BigDecimal estimated;
            if ("PARTIAL_REGEN".equals(jobType) && targetStepRaw != null) {
                PipelineStep step = PipelineStep.valueOf(targetStepRaw);
                int missingPrior = Math.max(0, cutCount - priorDoneCuts);
                int estGeneratedCuts = switch (step) {
                    case SUBTITLE, COMPOSE -> 0;
                    case TTS -> missingPrior;
                    case CLIPS -> sceneNos.isEmpty() ? cutCount : Math.min(cutCount, sceneNos.size() + missingPrior);
                    case SCRIPT -> cutCount;
                };
                estimated = calculatePartialRegenCost(step, durationSec, estGeneratedCuts, sceneNos, res);
            } else if (targetStepRaw != null && (PipelineStep.SUBTITLE.name().equals(targetStepRaw)
                    || PipelineStep.COMPOSE.name().equals(targetStepRaw))) {
                estimated = BigDecimal.ZERO;
            } else {
                BigDecimal rate = aiProperties.getKling().ratePerSecUsd(res);
                estimated = rate.multiply(BigDecimal.valueOf(durationSec)).setScale(2, RoundingMode.HALF_UP);
            }
            BigDecimal remaining = estimated.subtract(alreadyBilled);
            if (remaining.compareTo(BigDecimal.ZERO) > 0) {
                reservedTotal = reservedTotal.add(remaining);
            }
        }
        return monthlySpent.add(reservedTotal);
    }

    private void syncInitialDocuments(Long requestId, List<RequestDocumentDto> documents) {
        if (documents == null || documents.isEmpty()) {
            return;
        }
        int inserted = 0;
        for (RequestDocumentDto doc : documents) {
            if (inserted >= 3) {
                break;
            }
            if (doc == null) {
                continue;
            }
            String name = doc.name() == null || doc.name().isBlank() ? "참고문서" : truncate(doc.name().trim(), 255);
            String sizeLabel = doc.sizeLabel() == null || doc.sizeLabel().isBlank()
                    ? "-" : truncate(doc.sizeLabel().trim(), 32);
            List<String> safeFacts = new ArrayList<>();
            if (doc.facts() != null) {
                for (String fact : doc.facts()) {
                    if (fact != null && !fact.isBlank() && safeFacts.size() < 10) {
                        safeFacts.add(truncate(fact.trim(), 200));
                    }
                }
            }
            String newDocId = "doc-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            jdbcTemplate.update(
                    "INSERT INTO request_documents (id, request_id, name, size_label, storage_key, extracted_text, facts_json) "
                            + "VALUES (?, ?, ?, ?, NULL, NULL, ?::jsonb)",
                    newDocId, requestId, name, sizeLabel, toJson(safeFacts));
            inserted++;
        }
    }

    private Map<String, String> syncPhotos(User actor, Long requestId, List<RequestPhotoDto> photos) {
        return syncPhotos(actor, requestId, photos, null);
    }

    private Map<String, String> syncPhotos(
            User actor,
            Long requestId,
            List<RequestPhotoDto> photos,
            Set<String> deferredRemovedKeys
    ) {
        Map<String, String> idMap = new HashMap<>();
        if (photos == null) {
            return idMap;
        }
        Map<String, String> ownedStorageKeys = new HashMap<>();
        jdbcTemplate.query(
                "SELECT id, storage_key FROM request_assets WHERE request_id = ?",
                rs -> {
                    ownedStorageKeys.put(rs.getString("id"), rs.getString("storage_key"));
                },
                requestId);
        Set<String> keptIds = new HashSet<>();
        Set<String> seenIncomingIds = new HashSet<>();
        Set<String> removedKeys = new LinkedHashSet<>();

        int sortOrder = 0;
        for (RequestPhotoDto photo : photos) {
            if (sortOrder >= 6) {
                break;
            }
            if (photo == null) {
                continue;
            }
            String rawUrl = photo.imageUrl() == null ? "" : photo.imageUrl().trim();
            if (rawUrl.isEmpty() || rawUrl.startsWith("blob:")) {
                continue;
            }
            String imageUrl = MediaUrlSigner.stripSignatureQuery(rawUrl);
            if (!isSafeImageUrl(imageUrl)) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_IMAGE_URL",
                        "허용되지 않은 사진 URL 형식입니다.");
            }
            MediaStorageService.StoredFileMeta meta = storageService.resolvePhotoMetadata(imageUrl);
            assertPhotoStorageKeyAllowed(actor, requestId, meta.storageKey());
            String incomingId = photo.id() == null ? "" : photo.id().trim();
            if (!incomingId.isEmpty() && !seenIncomingIds.add(incomingId)) {
                continue;
            }
            String finalId;
            String normalizedTag = normalizeSceneTag(photo.sceneTag());
            String normalizedDesc = normalizePhotoDescription(photo.description());
            if (!incomingId.isEmpty() && ownedStorageKeys.containsKey(incomingId)) {
                finalId = incomingId;
                String oldKey = ownedStorageKeys.get(incomingId);
                if (oldKey != null && !oldKey.isBlank() && !oldKey.equals(meta.storageKey())) {
                    removedKeys.add(oldKey);
                }
                jdbcTemplate.update(
                        "UPDATE request_assets SET name = ?, color = ?, storage_key = ?, "
                                + "image_url = ?, mime_type = ?, size_bytes = ?, role = ?, "
                                + "scene_tag = ?, description = ?, sort_order = ? "
                                + "WHERE id = ? AND request_id = ?",
                        truncate(photo.name() == null ? "사진" : photo.name().trim(), 255),
                        safeColor(photo.color()),
                        meta.storageKey(),
                        imageUrl,
                        meta.mimeType(),
                        meta.sizeBytes(),
                        (photo.role() == null ? PhotoRole.I2V_REF : photo.role()).name(),
                        normalizedTag,
                        normalizedDesc,
                        sortOrder,
                        finalId,
                        requestId);
                // 사진 교체 시 동일 요청의 시안 컷(proposal_scenes.image_url)도 함께 동기화 (v2.28)
                jdbcTemplate.update(
                        "UPDATE proposal_scenes ps SET image_url = ? "
                                + "FROM request_proposals rp "
                                + "WHERE ps.proposal_id = rp.id AND rp.request_id = ? AND ps.photo_id = ?",
                        imageUrl, requestId, finalId);
            } else {
                finalId = "ph-" + requestId + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
                jdbcTemplate.update(
                        "INSERT INTO request_assets (id, request_id, name, color, storage_key, image_url, mime_type, size_bytes, role, scene_tag, description, sort_order) "
                                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                        finalId,
                        requestId,
                        truncate(photo.name() == null ? "사진" : photo.name().trim(), 255),
                        safeColor(photo.color()),
                        meta.storageKey(),
                        imageUrl,
                        meta.mimeType(),
                        meta.sizeBytes(),
                        (photo.role() == null ? PhotoRole.I2V_REF : photo.role()).name(),
                        normalizedTag,
                        normalizedDesc,
                        sortOrder);
            }
            if (!incomingId.isEmpty()) {
                idMap.put(incomingId, finalId);
            }
            keptIds.add(finalId);
            sortOrder++;
        }

        for (Map.Entry<String, String> entry : ownedStorageKeys.entrySet()) {
            if (!keptIds.contains(entry.getKey())) {
                String removedKey = entry.getValue();
                String removedFileUrl = (removedKey != null && !removedKey.isBlank())
                        ? "/api/v1/files/" + removedKey.replaceFirst("^/+", "")
                        : null;
                // 삭제된 사진이 proposal_scenes.image_url에 남아 서명 URL 노출·고아 정리를 막지 않도록 즉시 해제 (v2.28)
                if (removedFileUrl != null) {
                    jdbcTemplate.update(
                            "UPDATE proposal_scenes ps SET photo_id = NULL, image_url = NULL "
                                    + "FROM request_proposals rp "
                                    + "WHERE ps.proposal_id = rp.id AND rp.request_id = ? "
                                    + "AND (ps.photo_id = ? OR ps.image_url = ?)",
                            requestId, entry.getKey(), removedFileUrl);
                } else {
                    jdbcTemplate.update(
                            "UPDATE proposal_scenes ps SET photo_id = NULL, image_url = NULL "
                                    + "FROM request_proposals rp "
                                    + "WHERE ps.proposal_id = rp.id AND rp.request_id = ? "
                                    + "AND ps.photo_id = ?",
                            requestId, entry.getKey());
                }
                jdbcTemplate.update("DELETE FROM request_assets WHERE id = ? AND request_id = ?",
                        entry.getKey(), requestId);
                if (removedKey != null && !removedKey.isBlank()) {
                    removedKeys.add(removedKey);
                }
            }
        }
        if (deferredRemovedKeys != null) {
            deferredRemovedKeys.addAll(removedKeys);
        } else {
            cleanupUnreferencedRemovedPhotos(removedKeys);
        }
        return idMap;
    }

    private void cleanupUnreferencedRemovedPhotos(Set<String> removedKeys) {
        if (removedKeys == null || removedKeys.isEmpty()) {
            return;
        }
        Set<String> unreferenced = filterUnreferencedStorageKeys(removedKeys);
        for (String key : unreferenced) {
            jdbcTemplate.update("DELETE FROM uploaded_media WHERE storage_key = ?", key);
        }
        scheduleDeleteAfterCommit(unreferenced);
    }

    private void prelockUploadedMediaKeysForUpdate(
            Long requestId,
            List<RequestPhotoDto> incomingPhotos,
            List<ProposalVariantDto> incomingProposals
    ) {
        Set<String> keys = new LinkedHashSet<>();
        if (requestId != null) {
            List<String> existingKeys = jdbcTemplate.queryForList(
                    "SELECT storage_key FROM request_assets WHERE request_id = ? AND storage_key IS NOT NULL",
                    String.class, requestId);
            for (String k : existingKeys) {
                if (k != null && k.trim().startsWith("photos/")) {
                    keys.add(k.trim());
                }
            }
        }
        if (incomingPhotos != null) {
            for (RequestPhotoDto p : incomingPhotos) {
                if (p == null || p.imageUrl() == null || p.imageUrl().isBlank()
                        || p.imageUrl().trim().startsWith("blob:")) {
                    continue;
                }
                String stripped = MediaUrlSigner.stripSignatureQuery(p.imageUrl().trim());
                if (isSafeImageUrl(stripped)) {
                    MediaStorageService.StoredFileMeta meta = storageService.resolvePhotoMetadata(stripped);
                    if (meta.storageKey() != null && meta.storageKey().trim().startsWith("photos/")) {
                        keys.add(meta.storageKey().trim());
                    }
                }
            }
        }
        if (incomingProposals != null) {
            for (ProposalVariantDto v : incomingProposals) {
                if (v == null || v.scenes() == null) {
                    continue;
                }
                for (ProposalSceneDto sc : v.scenes()) {
                    if (sc == null || sc.imageUrl() == null || sc.imageUrl().isBlank()) {
                        continue;
                    }
                    String stripped = MediaUrlSigner.stripSignatureQuery(sc.imageUrl().trim());
                    if (isSafeImageUrl(stripped)) {
                        MediaStorageService.StoredFileMeta meta = storageService.resolvePhotoMetadata(stripped);
                        if (meta.storageKey() != null && meta.storageKey().trim().startsWith("photos/")) {
                            keys.add(meta.storageKey().trim());
                        }
                    }
                }
            }
        }
        keys.stream().sorted().forEach(k -> jdbcTemplate.queryForList(
                "SELECT storage_key FROM uploaded_media WHERE storage_key = ? FOR UPDATE",
                String.class, k));
    }

    private void assertPhotoListAllowed(User actor, Long requestId, List<RequestPhotoDto> photos) {
        if (photos == null) {
            return;
        }
        List<String> storageKeysToValidate = new ArrayList<>();
        for (RequestPhotoDto photo : photos) {
            if (photo == null || photo.imageUrl() == null || photo.imageUrl().isBlank()
                    || photo.imageUrl().trim().startsWith("blob:")) {
                continue;
            }
            String stripped = MediaUrlSigner.stripSignatureQuery(photo.imageUrl().trim());
            if (!isSafeImageUrl(stripped)) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_IMAGE_URL",
                        "허용되지 않은 사진 URL 형식입니다.");
            }
            MediaStorageService.StoredFileMeta meta = storageService.resolvePhotoMetadata(stripped);
            if (meta.storageKey() != null && !meta.storageKey().isBlank()) {
                storageKeysToValidate.add(meta.storageKey().trim());
            }
        }
        // 동시 요청·삭제 간 AB-BA 데드락 방지를 위해 uploaded_media 행 잠금을 오름차순으로 선획득 (v2.22)
        storageKeysToValidate.stream()
                .filter(k -> k.startsWith("photos/"))
                .distinct()
                .sorted()
                .forEach(k -> jdbcTemplate.queryForList(
                        "SELECT storage_key FROM uploaded_media WHERE storage_key = ? FOR UPDATE",
                        String.class, k));
        for (String key : storageKeysToValidate) {
            assertPhotoStorageKeyAllowed(actor, requestId, key);
        }
    }

    /**
     * 로컬 저장 사진(/api/v1/files/photos/...) 첨부 시 교차 사용자 storage_key 하이재킹·HMAC 서명 오라클·무단 삭제 차단 (QA13 P0-1).
     */
    private void assertPhotoStorageKeyAllowed(User actor, Long requestId, String storageKey) {
        if (storageKey == null || storageKey.isBlank()) {
            return;
        }
        String normalizedKey = storageKey.trim();
        // 동시 bulkDelete/syncPhotos/고아회수와 물리 파일 삭제 경합을 막기 위해 uploaded_media 행 잠금 (v2.22)
        if (normalizedKey.startsWith("photos/")) {
            jdbcTemplate.queryForList(
                    "SELECT storage_key FROM uploaded_media WHERE storage_key = ? FOR UPDATE",
                    String.class, normalizedKey);
        }
        if (actor.getRole() == UserRole.ADMIN) {
            return;
        }
        if (!normalizedKey.startsWith("photos/") || normalizedKey.startsWith("photos/autoref_")) {
            throw new ApiException(HttpStatus.FORBIDDEN, "PHOTO_ACCESS_DENIED",
                    "해당 사진 파일에 대한 접근 권한이 없습니다.");
        }
        if (requestId != null) {
            Integer onCurrentReq = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM request_assets WHERE request_id = ? AND storage_key = ?",
                    Integer.class, requestId, normalizedKey);
            if (onCurrentReq != null && onCurrentReq > 0) {
                return;
            }
        }
        Integer ownedUpload = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM uploaded_media WHERE storage_key = ? AND owner_id = ?",
                Integer.class, normalizedKey, actor.getId());
        if (ownedUpload != null && ownedUpload > 0) {
            return;
        }
        Integer ownedAsset = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM request_assets ra "
                        + "JOIN content_requests r ON r.id = ra.request_id "
                        + "WHERE ra.storage_key = ? AND r.requester_id = ?",
                Integer.class, normalizedKey, actor.getId());
        if (ownedAsset != null && ownedAsset > 0) {
            return;
        }
        throw new ApiException(HttpStatus.FORBIDDEN, "PHOTO_ACCESS_DENIED",
                "본인이 업로드했거나 권한이 있는 사진만 첨부할 수 있습니다.");
    }

    private String syncProposals(
            User actor,
            Long requestId,
            List<ProposalVariantDto> proposals,
            String selectedProposalId,
            Map<String, String> photoIdMap,
            AspectRatioCode aspectRatio,
            int durationSec
    ) {
        if (proposals == null) {
            return selectedProposalId;
        }
        int maxCuts = cutCountForDuration(durationSec);
        Set<ProposalCode> seenCodes = EnumSet.noneOf(ProposalCode.class);
        for (ProposalVariantDto variant : proposals) {
            if (variant == null) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_PROPOSAL", "시안 정보가 비어 있습니다.");
            }
            ProposalCode code = variant.code() == null ? ProposalCode.A : variant.code();
            if (!seenCodes.add(code)) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "DUPLICATE_PROPOSAL_CODE",
                        "동일한 시안 코드(" + code.name() + ")가 중복되었습니다.");
            }
            if (variant.scenes() != null) {
                if (variant.scenes().size() > maxCuts) {
                    throw new ApiException(HttpStatus.BAD_REQUEST, "TOO_MANY_SCENES",
                            durationSec + "초 영상은 최대 " + maxCuts + "컷까지만 구성할 수 있습니다.");
                }
                Set<Integer> seenScenes = new HashSet<>();
                for (ProposalSceneDto sc : variant.scenes()) {
                    if (sc == null || sc.sceneNo() < 1 || sc.sceneNo() > maxCuts) {
                        throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_SCENE_NO",
                                "장면 번호는 1~" + maxCuts + " 범위여야 합니다.");
                    }
                    if (!seenScenes.add(sc.sceneNo())) {
                        throw new ApiException(HttpStatus.BAD_REQUEST, "DUPLICATE_SCENE_NO",
                                "동일한 장면 번호(" + sc.sceneNo() + "컷)가 중복되었습니다.");
                    }
                }
            }
        }

        // 씬 이미지 storage_key를 오름차순으로 선잠금·권한검증해 AB-BA 데드락 차단 (v2.24)
        List<String> scenePhotoKeysToValidate = new ArrayList<>();
        for (ProposalVariantDto variant : proposals) {
            if (variant.scenes() == null) {
                continue;
            }
            for (ProposalSceneDto sc : variant.scenes()) {
                String strippedSceneImg = sc.imageUrl() == null
                        ? null : MediaUrlSigner.stripSignatureQuery(sc.imageUrl().trim());
                if (strippedSceneImg != null && isSafeImageUrl(strippedSceneImg)) {
                    MediaStorageService.StoredFileMeta meta = storageService.resolvePhotoMetadata(strippedSceneImg);
                    if (meta.storageKey() != null && !meta.storageKey().isBlank()) {
                        scenePhotoKeysToValidate.add(meta.storageKey().trim());
                    }
                }
            }
        }
        scenePhotoKeysToValidate.stream()
                .filter(k -> k.startsWith("photos/"))
                .distinct()
                .sorted()
                .forEach(k -> jdbcTemplate.queryForList(
                        "SELECT storage_key FROM uploaded_media WHERE storage_key = ? FOR UPDATE",
                        String.class, k));
        for (String key : scenePhotoKeysToValidate.stream().distinct().sorted().toList()) {
            assertPhotoStorageKeyAllowed(actor, requestId, key);
        }

        Set<String> validPhotoIds = new HashSet<>(jdbcTemplate.queryForList(
                "SELECT id FROM request_assets WHERE request_id = ?", String.class, requestId));
        jdbcTemplate.update("DELETE FROM request_proposals WHERE request_id = ?", requestId);

        String mappedSelected = null;
        for (ProposalVariantDto variant : proposals) {
            ProposalCode code = variant.code() == null ? ProposalCode.A : variant.code();
            String scopedId = "req-" + requestId + "-prop-" + code.name().toLowerCase();
            if (selectedProposalId != null
                    && (selectedProposalId.equals(variant.id()) || selectedProposalId.equals(scopedId))) {
                mappedSelected = scopedId;
            }
            jdbcTemplate.update(
                    "INSERT INTO request_proposals (id, request_id, code, name, tone) VALUES (?, ?, ?, ?, ?)",
                    scopedId,
                    requestId,
                    code.name(),
                    truncate(variant.name() == null ? code.name() + "안" : variant.name().trim(), 120),
                    truncate(variant.tone() == null ? "" : variant.tone().trim(), 200));

            if (variant.scenes() != null) {
                for (ProposalSceneDto sc : variant.scenes()) {
                    // 컷당 최대 5초 상한 강제 (12컷×15초 예산 우회 차단)
                    int dur = sc.durationSec() == null ? 5 : Math.max(3, Math.min(5, sc.durationSec()));
                    String rawPhotoId = sc.photoId();
                    String mappedPhotoId = rawPhotoId == null ? null : photoIdMap.getOrDefault(rawPhotoId, rawPhotoId);
                    if (mappedPhotoId != null && !validPhotoIds.contains(mappedPhotoId)) {
                        mappedPhotoId = null;
                    }
                    String strippedSceneImg = sc.imageUrl() == null
                            ? null : MediaUrlSigner.stripSignatureQuery(sc.imageUrl().trim());
                    String safeSceneImg = (strippedSceneImg != null && isSafeImageUrl(strippedSceneImg))
                            ? strippedSceneImg
                            : null;
                    String safePrompt = sc.visualPromptEn() == null
                            ? ""
                            : enforceVisualPromptSafety(sc.visualPromptEn(), aspectRatio);
                    jdbcTemplate.update(
                            "INSERT INTO proposal_scenes ("
                                    + "proposal_id, scene_no, duration_sec, time_range_label, label, bg, "
                                    + "image_url, narration_ko, visual_prompt_en, photo_id"
                                    + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                            scopedId,
                            sc.sceneNo(),
                            (short) dur,
                            truncate(sc.timeRangeLabel() == null ? "00:00~00:05" : sc.timeRangeLabel(), 32),
                            truncate(sc.label() == null ? "장면 " + sc.sceneNo() : sc.label(), 120),
                            safeColor(sc.bg()),
                            safeSceneImg,
                            sc.narrationKo() == null ? "" : sc.narrationKo(),
                            safePrompt,
                            mappedPhotoId);
                }
            }
        }
        return mappedSelected;
    }

    private void initializeSteps(Long requestId, RequestStatus status) {
        String logText = status == RequestStatus.QUEUED ? "대기열 등록 완료 · AI 워커 대기 중" : "대기 중";
        for (PipelineStep step : ORDERED_STEPS) {
            jdbcTemplate.update(
                    "INSERT INTO job_steps (request_id, step, status, attempts, cost_usd, log) "
                            + "VALUES (?, ?, 'PENDING', 0, 0.0000, ?) "
                            + "ON CONFLICT (request_id, step) DO UPDATE SET "
                            + "status = 'PENDING', cost_usd = 0.0000, duration_sec = NULL, "
                            + "preview_text = NULL, error_message = NULL, "
                            + "log = EXCLUDED.log, updated_at = NOW()",
                    requestId, step.name(), logText);
        }
    }

    private void ensureNoActivePipelineJob(Long requestId) {
        Integer activeCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM pipeline_jobs WHERE request_id = ? AND status IN ('QUEUED', 'RUNNING')",
                Integer.class, requestId);
        if (activeCount != null && activeCount > 0) {
            throw new ApiException(HttpStatus.CONFLICT, "JOB_ALREADY_ACTIVE",
                    "이미 대기 중이거나 실행 중인 제작 작업이 있습니다.");
        }
    }

    private boolean hasExistingVideoVersion(Long requestId, int version) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM video_versions WHERE request_id = ? AND version = ?",
                Integer.class, requestId, version);
        return count != null && count > 0;
    }

    private int resolveActiveCutCount(Long requestId, String selectedProposalId, int durationSec) {
        if (selectedProposalId != null && !selectedProposalId.isBlank()) {
            Integer sceneCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM proposal_scenes ps "
                            + "JOIN request_proposals rp ON rp.id = ps.proposal_id "
                            + "WHERE ps.proposal_id = ? AND rp.request_id = ?",
                    Integer.class, selectedProposalId, requestId);
            if (sceneCount != null && sceneCount > 0) {
                return sceneCount;
            }
        }
        return cutCountForDuration(durationSec);
    }

    private static int cutCountForDuration(int durationSec) {
        return Math.max(2, Math.min(6, durationSec / 5));
    }

    private Set<String> filterUnreferencedStorageKeys(Set<String> candidateKeys) {
        List<String> sortedKeys = candidateKeys.stream()
                .filter(k -> k != null && !k.isBlank())
                .distinct()
                .sorted()
                .toList();
        Set<String> unreferenced = new LinkedHashSet<>();
        for (String key : sortedKeys) {
            if (key.startsWith("photos/")) {
                jdbcTemplate.queryForList(
                        "SELECT storage_key FROM uploaded_media WHERE storage_key = ? FOR UPDATE",
                        String.class, key);
            }
            String publicThumbRef = "/api/v1/files/" + key.replaceFirst("^/+", "");
            Integer refs = jdbcTemplate.queryForObject(
                    "SELECT "
                            + "(SELECT COUNT(*) FROM request_documents WHERE storage_key = ?) + "
                            + "(SELECT COUNT(*) FROM request_assets WHERE storage_key = ?) + "
                            + "(SELECT COUNT(*) FROM video_versions WHERE video_s3_key = ?) + "
                            + "(SELECT COUNT(*) FROM job_cut_tasks WHERE clip_s3_key = ?) + "
                            + "(SELECT COUNT(*) FROM pipeline_jobs WHERE source_video_key = ?) + "
                            + "(SELECT COUNT(*) FROM content_requests WHERE thumb_image_url = ?) + "
                            + "(SELECT COUNT(*) FROM proposal_scenes WHERE image_url = ?)",
                    Integer.class, key, key, key, key, key, publicThumbRef, publicThumbRef);
            if (refs == null || refs == 0) {
                unreferenced.add(key);
            }
        }
        return unreferenced;
    }

    private void scheduleDeleteAfterCommit(Set<String> storageKeys) {
        if (storageKeys == null || storageKeys.isEmpty()) {
            return;
        }
        List<String> keysCopy = List.copyOf(storageKeys);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    keysCopy.forEach(storageService::deleteQuietly);
                }
            });
        } else {
            keysCopy.forEach(storageService::deleteQuietly);
        }
    }

    private void recordIdempotencyEntry(String cacheKey, Long requestId) {
        purgeExpiredIdempotency();
        if (idempotencyCache.size() >= MAX_IDEMPOTENCY_ENTRIES) {
            Iterator<String> it = idempotencyCache.keySet().iterator();
            if (it.hasNext()) {
                idempotencyCache.remove(it.next());
            }
        }
        IdempotentEntry entry = new IdempotentEntry(
                requestId, Instant.now().plusSeconds(IDEMPOTENCY_TTL_SECONDS));
        idempotencyCache.put(cacheKey, entry);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    if (status != STATUS_COMMITTED) {
                        idempotencyCache.remove(cacheKey, entry);
                    }
                }
            });
        }
    }

    private static boolean isSafeImageUrl(String url) {
        if (url == null || url.isBlank()) {
            return false;
        }
        String trimmed = url.trim();
        if (trimmed.length() > 2048) {
            return false;
        }
        String lower = trimmed.toLowerCase(java.util.Locale.ROOT);
        if (trimmed.contains("..") || lower.contains("-raw.mp4")) {
            return false;
        }
        if (trimmed.startsWith("/api/v1/files/photos/")) {
            return isSafeSingleImageFilename(trimmed.substring("/api/v1/files/photos/".length()), SAFE_PHOTO_EXTENSIONS);
        }
        if (trimmed.startsWith("/samples/campus/")) {
            return isSafeSingleImageFilename(trimmed.substring("/samples/campus/".length()), SAFE_SAMPLE_EXTENSIONS);
        }
        if (trimmed.startsWith("/samples/")) {
            return isSafeSingleImageFilename(trimmed.substring("/samples/".length()), SAFE_SAMPLE_EXTENSIONS);
        }
        // QA11 P0-1 & v2.21/v2.22 SSRF 방어: 외부 URL 내 /api/v1/files/ 서명 오라클·비보안 HTTP·사설/10진수/8진수/16진수/점 없는 IP·userinfo 원천 차단
        if (lower.contains("/api/v1/files/") || !lower.startsWith("https://")) {
            return false;
        }
        try {
            java.net.URI uri = java.net.URI.create(trimmed);
            if (uri.getRawUserInfo() != null) {
                return false;
            }
            String host = uri.getHost();
            if (host == null || host.isBlank()) {
                return false;
            }
            String h = host.toLowerCase(java.util.Locale.ROOT);
            while (h.endsWith(".")) {
                h = h.substring(0, h.length() - 1);
            }
            if (!h.contains(".")
                    || "localhost".equals(h) || h.endsWith(".local") || h.endsWith(".internal")
                    || h.endsWith(".localhost") || h.endsWith(".localdomain")
                    || h.equals("0.0.0.0") || h.startsWith("127.") || h.startsWith("10.")
                    || h.startsWith("169.254.") || h.startsWith("192.168.")
                    || h.matches("^172\\.(1[6-9]|2\\d|3[01])\\..*")
                    || h.contains(":") || h.matches("^[0-9.]+$")) {
                return false;
            }
            // 점으로 구분된 마지막 TLD가 순수 숫자이거나 16진수(0x...) 리터럴이면 IP 우회(0177.0.0.1, 0x7f.0.0.1 등)로 차단 (IDN xn-- 허용)
            String[] labels = h.split("\\.");
            String tld = labels[labels.length - 1];
            boolean validTld = tld.matches("^[a-z]{2,63}$")
                    || (tld.matches("^xn--[a-z0-9-]{2,59}$") && !tld.endsWith("-"));
            if (!validTld) {
                return false;
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private List<Integer> parseIntList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<List<Integer>>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private void enqueuePipelineJob(
            Long requestId,
            int targetVersion,
            String jobType,
            PipelineStep targetStep,
            List<Integer> sceneNos,
            VideoResolution resolution
    ) {
        jdbcTemplate.update(
                "INSERT INTO pipeline_jobs ("
                        + "request_id, target_version, job_type, target_step, target_scene_nos_json, resolution, status"
                        + ") VALUES (?, ?, ?, ?, ?::jsonb, ?, 'QUEUED')",
                requestId,
                targetVersion,
                jobType,
                targetStep == null ? null : targetStep.name(),
                toJson(sceneNos == null ? List.of() : sceneNos),
                resolution.getCode());
    }

    private RequestRow findRequestRow(Long requestId) {
        List<RequestRow> list = jdbcTemplate.query(
                "SELECT * FROM content_requests WHERE id = ?",
                (rs, rowNum) -> mapRequestRow(rs),
                requestId);
        return list.isEmpty() ? null : list.get(0);
    }

    private RequestRow loadRequestRow(Long requestId) {
        RequestRow row = findRequestRow(requestId);
        if (row == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "REQUEST_NOT_FOUND",
                    "영상 요청을 찾을 수 없습니다.");
        }
        return row;
    }

    private RequestRow loadRequestRowForUpdate(Long requestId) {
        List<RequestRow> list = jdbcTemplate.query(
                "SELECT * FROM content_requests WHERE id = ? FOR UPDATE",
                (rs, rowNum) -> mapRequestRow(rs),
                requestId);
        if (list.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "REQUEST_NOT_FOUND",
                    "영상 요청을 찾을 수 없습니다.");
        }
        return list.get(0);
    }

    /**
     * 다건 목록 하이드레이션 7N+1 쿼리 폭주 해소: request_id = ANY(?) 7회 고정 배치 조회로 O(1)화 (v2.23).
     */
    private List<ContentRequestResponseDto> hydrateAll(List<RequestRow> rows) {
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        if (rows.size() == 1) {
            return List.of(hydrateOne(rows.get(0)));
        }

        Long[] idArray = rows.stream().map(RequestRow::id).toArray(Long[]::new);
        Map<Long, List<RequestDocumentDto>> docsByReq = new HashMap<>();
        Map<Long, List<RequestPhotoDto>> photosByReq = new HashMap<>();
        Map<Long, List<ProposalHeader>> proposalHeadersByReq = new HashMap<>();
        Map<String, List<ProposalSceneDto>> scenesByProposal = new LinkedHashMap<>();
        Map<Long, Map<PipelineStep, StepStateDto>> stepsByReq = new HashMap<>();
        Map<Long, List<VideoVersionDto>> versionsByReq = new HashMap<>();
        Map<Long, List<ReviewEntryDto>> reviewsByReq = new HashMap<>();

        // 1) request_documents
        jdbcTemplate.query(con -> {
            var ps = con.prepareStatement(
                    "SELECT request_id, id, name, size_label, facts_json::text AS facts FROM request_documents "
                            + "WHERE request_id = ANY(?) ORDER BY request_id ASC, created_at ASC, id ASC");
            ps.setArray(1, con.createArrayOf("bigint", idArray));
            return ps;
        }, rs -> {
            long reqId = rs.getLong("request_id");
            docsByReq.computeIfAbsent(reqId, k -> new ArrayList<>()).add(new RequestDocumentDto(
                    rs.getString("id"),
                    rs.getString("name"),
                    rs.getString("size_label"),
                    parseStringList(rs.getString("facts"))));
        });

        // 2) request_assets (photos)
        jdbcTemplate.query(con -> {
            var ps = con.prepareStatement(
                    "SELECT request_id, id, name, color, storage_key, image_url, role, scene_tag, description "
                            + "FROM request_assets WHERE request_id = ANY(?) ORDER BY request_id ASC, sort_order ASC, created_at ASC");
            ps.setArray(1, con.createArrayOf("bigint", idArray));
            return ps;
        }, rs -> {
            long reqId = rs.getLong("request_id");
            String imageUrl = rs.getString("image_url");
            String storageKey = rs.getString("storage_key");
            String resolvedUrl = (imageUrl != null && !imageUrl.isBlank())
                    ? imageUrl
                    : (storageKey != null && !storageKey.isBlank()
                            ? "/api/v1/files/" + storageKey.replaceFirst("^/+", "")
                            : null);
            photosByReq.computeIfAbsent(reqId, k -> new ArrayList<>()).add(new RequestPhotoDto(
                    rs.getString("id"),
                    rs.getString("name"),
                    rs.getString("color"),
                    mediaUrlSigner.signUrl(resolvedUrl, "photos", MediaUrlSigner.PORTAL_TTL_SECONDS),
                    PhotoRole.valueOf(rs.getString("role")),
                    rs.getString("scene_tag"),
                    rs.getString("description")));
        });

        // 3) request_proposals
        jdbcTemplate.query(con -> {
            var ps = con.prepareStatement(
                    "SELECT request_id, id, code, name, tone FROM request_proposals "
                            + "WHERE request_id = ANY(?) ORDER BY request_id ASC, code ASC");
            ps.setArray(1, con.createArrayOf("bigint", idArray));
            return ps;
        }, rs -> {
            long reqId = rs.getLong("request_id");
            ProposalHeader h = new ProposalHeader(
                    rs.getString("id"),
                    ProposalCode.valueOf(rs.getString("code").trim()),
                    rs.getString("name"),
                    rs.getString("tone"));
            proposalHeadersByReq.computeIfAbsent(reqId, k -> new ArrayList<>()).add(h);
            scenesByProposal.put(h.id(), new ArrayList<>());
        });

        // 4) proposal_scenes
        if (!scenesByProposal.isEmpty()) {
            jdbcTemplate.query(con -> {
                var ps = con.prepareStatement(
                        "SELECT ps.proposal_id, ps.scene_no, ps.duration_sec, ps.time_range_label, ps.label, "
                                + "ps.bg, ps.image_url, ps.narration_ko, ps.visual_prompt_en, ps.photo_id "
                                + "FROM proposal_scenes ps "
                                + "JOIN request_proposals rp ON rp.id = ps.proposal_id "
                                + "WHERE rp.request_id = ANY(?) ORDER BY ps.proposal_id ASC, ps.scene_no ASC");
                ps.setArray(1, con.createArrayOf("bigint", idArray));
                return ps;
            }, rs -> {
                List<ProposalSceneDto> list = scenesByProposal.get(rs.getString("proposal_id"));
                if (list != null) {
                    list.add(new ProposalSceneDto(
                            rs.getInt("scene_no"),
                            rs.getInt("duration_sec"),
                            rs.getString("time_range_label"),
                            rs.getString("label"),
                            rs.getString("bg"),
                            mediaUrlSigner.signUrl(rs.getString("image_url"), "photos", MediaUrlSigner.PORTAL_TTL_SECONDS),
                            rs.getString("narration_ko"),
                            rs.getString("visual_prompt_en"),
                            rs.getString("photo_id")));
                }
            });
        }

        // 5) job_steps
        jdbcTemplate.query(con -> {
            var ps = con.prepareStatement(
                    "SELECT request_id, step, status, attempts, cost_usd, duration_sec, log, preview_text, "
                            + "audio_preview_url, error_message FROM job_steps WHERE request_id = ANY(?)");
            ps.setArray(1, con.createArrayOf("bigint", idArray));
            return ps;
        }, rs -> {
            long reqId = rs.getLong("request_id");
            PipelineStep step = PipelineStep.valueOf(rs.getString("step"));
            int dur = rs.getInt("duration_sec");
            Integer durBoxed = rs.wasNull() ? null : dur;
            stepsByReq.computeIfAbsent(reqId, k -> new HashMap<>()).put(step, new StepStateDto(
                    step,
                    StepStatus.valueOf(rs.getString("status")),
                    rs.getInt("attempts"),
                    rs.getBigDecimal("cost_usd"),
                    durBoxed,
                    rs.getString("log"),
                    rs.getString("preview_text"),
                    mediaUrlSigner.signUrl(rs.getString("audio_preview_url"), MediaUrlSigner.PORTAL_TTL_SECONDS),
                    rs.getString("error_message")));
        });

        // 6) video_versions (V8 plan_snapshot_json 포함)
        jdbcTemplate.query(con -> {
            var ps = con.prepareStatement(
                    "SELECT request_id, version, created_at, video_s3_key, video_url, resolution, "
                            + "cues_json::text AS cues, note, plan_snapshot_json::text AS plan_snapshot "
                            + "FROM video_versions WHERE request_id = ANY(?) ORDER BY request_id ASC, version ASC");
            ps.setArray(1, con.createArrayOf("bigint", idArray));
            return ps;
        }, rs -> {
            long reqId = rs.getLong("request_id");
            String videoKey = rs.getString("video_s3_key");
            String thumbKey = FfmpegVideoComposerService.extractThumbnailKey(videoKey);
            String thumbUrl = (thumbKey != null && storageService.exists(thumbKey))
                    ? "/api/v1/files/" + thumbKey
                    : null;
            versionsByReq.computeIfAbsent(reqId, k -> new ArrayList<>()).add(new VideoVersionDto(
                    rs.getInt("version"),
                    formatTimestamp(rs.getTimestamp("created_at")),
                    mediaUrlSigner.signUrl(rs.getString("video_url"), "videos", MediaUrlSigner.PORTAL_TTL_SECONDS),
                    mediaUrlSigner.signUrl(thumbUrl, "videos", MediaUrlSigner.PORTAL_TTL_SECONDS),
                    VideoResolution.from(rs.getString("resolution")),
                    parseCueList(rs.getString("cues")),
                    rs.getString("note"),
                    parsePlanSnapshot(rs.getString("plan_snapshot"))));
        });

        // 7) reviews
        jdbcTemplate.query(con -> {
            var ps = con.prepareStatement(
                    "SELECT request_id, id, version, reviewer_name, decision, reason_code, comment, created_at "
                            + "FROM reviews WHERE request_id = ANY(?) ORDER BY request_id ASC, created_at DESC, id DESC");
            ps.setArray(1, con.createArrayOf("bigint", idArray));
            return ps;
        }, rs -> {
            long reqId = rs.getLong("request_id");
            String reasonRaw = rs.getString("reason_code");
            reviewsByReq.computeIfAbsent(reqId, k -> new ArrayList<>()).add(new ReviewEntryDto(
                    rs.getString("id"),
                    rs.getInt("version"),
                    rs.getString("reviewer_name"),
                    ReviewDecision.valueOf(rs.getString("decision")),
                    reasonRaw == null ? null : RejectReasonCode.valueOf(reasonRaw),
                    rs.getString("comment"),
                    formatTimestamp(rs.getTimestamp("created_at"))));
        });

        List<ContentRequestResponseDto> result = new ArrayList<>(rows.size());
        for (RequestRow row : rows) {
            List<ProposalHeader> headers = proposalHeadersByReq.getOrDefault(row.id(), List.of());
            List<ProposalVariantDto> proposals = new ArrayList<>(headers.size());
            for (ProposalHeader h : headers) {
                proposals.add(new ProposalVariantDto(h.id(), h.code(), h.name(), h.tone(),
                        scenesByProposal.getOrDefault(h.id(), List.of())));
            }
            Map<PipelineStep, StepStateDto> stepMap = stepsByReq.getOrDefault(row.id(), Map.of());
            List<StepStateDto> orderedSteps = new ArrayList<>(ORDERED_STEPS.size());
            for (PipelineStep step : ORDERED_STEPS) {
                orderedSteps.add(stepMap.getOrDefault(step, new StepStateDto(
                        step, StepStatus.PENDING, 0, BigDecimal.ZERO, null, "대기 중", null, null, null)));
            }
            result.add(new ContentRequestResponseDto(
                    row.id(),
                    row.title(),
                    row.dept(),
                    row.requesterName(),
                    row.requesterId(),
                    row.purpose(),
                    row.durationSec(),
                    row.resolution(),
                    row.aspectRatio(),
                    row.bgmPreset(),
                    row.scriptMode(),
                    row.scriptText(),
                    row.ttsVoice(),
                    row.subtitleStyle(),
                    row.showAiWatermark(),
                    row.desiredPublishDate().toString(),
                    row.status(),
                    row.currentVersion(),
                    row.totalCostUsd().setScale(2, RoundingMode.HALF_UP),
                    row.thumbColor(),
                    mediaUrlSigner.signUrl(row.thumbImageUrl(), MediaUrlSigner.PORTAL_TTL_SECONDS),
                    formatInstant(row.createdAt()),
                    formatInstant(row.updatedAt()),
                    docsByReq.getOrDefault(row.id(), List.of()),
                    photosByReq.getOrDefault(row.id(), List.of()),
                    proposals,
                    row.selectedProposalId(),
                    parseClarifyAnswers(row.clarifyAnswersJson()),
                    parseStringList(row.selectedFactsJson()),
                    orderedSteps,
                    versionsByReq.getOrDefault(row.id(), List.of()),
                    reviewsByReq.getOrDefault(row.id(), List.of()),
                    extractIncludeEndingCard(row.clarifyAnswersJson())
            ));
        }
        return result;
    }

    private ContentRequestResponseDto hydrateOne(RequestRow row) {
        return new ContentRequestResponseDto(
                row.id(),
                row.title(),
                row.dept(),
                row.requesterName(),
                row.requesterId(),
                row.purpose(),
                row.durationSec(),
                row.resolution(),
                row.aspectRatio(),
                row.bgmPreset(),
                row.scriptMode(),
                row.scriptText(),
                row.ttsVoice(),
                row.subtitleStyle(),
                row.showAiWatermark(),
                row.desiredPublishDate().toString(),
                row.status(),
                row.currentVersion(),
                row.totalCostUsd().setScale(2, RoundingMode.HALF_UP),
                row.thumbColor(),
                mediaUrlSigner.signUrl(row.thumbImageUrl(), MediaUrlSigner.PORTAL_TTL_SECONDS),
                formatInstant(row.createdAt()),
                formatInstant(row.updatedAt()),
                loadDocuments(row.id()),
                loadPhotos(row.id()),
                loadProposals(row.id()),
                row.selectedProposalId(),
                parseClarifyAnswers(row.clarifyAnswersJson()),
                parseStringList(row.selectedFactsJson()),
                loadSteps(row.id()),
                loadVersions(row.id()),
                loadReviews(row.id()),
                extractIncludeEndingCard(row.clarifyAnswersJson())
        );
    }

    private List<RequestDocumentDto> loadDocuments(Long requestId) {
        return jdbcTemplate.query(
                "SELECT id, name, size_label, facts_json::text AS facts FROM request_documents "
                        + "WHERE request_id = ? ORDER BY created_at ASC, id ASC",
                (rs, rowNum) -> new RequestDocumentDto(
                        rs.getString("id"),
                        rs.getString("name"),
                        rs.getString("size_label"),
                        parseStringList(rs.getString("facts"))),
                requestId);
    }

    private List<RequestPhotoDto> loadPhotos(Long requestId) {
        return jdbcTemplate.query(
                "SELECT id, name, color, storage_key, image_url, role, scene_tag, description FROM request_assets "
                        + "WHERE request_id = ? ORDER BY sort_order ASC, created_at ASC",
                (rs, rowNum) -> {
                    String imageUrl = rs.getString("image_url");
                    String storageKey = rs.getString("storage_key");
                    String resolvedUrl = (imageUrl != null && !imageUrl.isBlank())
                            ? imageUrl
                            : (storageKey != null && !storageKey.isBlank()
                                    ? "/api/v1/files/" + storageKey.replaceFirst("^/+", "")
                                    : null);
                    return new RequestPhotoDto(
                            rs.getString("id"),
                            rs.getString("name"),
                            rs.getString("color"),
                            mediaUrlSigner.signUrl(resolvedUrl, "photos", MediaUrlSigner.PORTAL_TTL_SECONDS),
                            PhotoRole.valueOf(rs.getString("role")),
                            rs.getString("scene_tag"),
                            rs.getString("description"));
                },
                requestId);
    }

    private static List<ScriptPlannerAdapter.PhotoContext> toPhotoContexts(List<RequestPhotoDto> photos) {
        if (photos == null || photos.isEmpty()) {
            return List.of();
        }
        List<ScriptPlannerAdapter.PhotoContext> out = new ArrayList<>(photos.size());
        for (RequestPhotoDto p : photos) {
            if (p == null || p.id() == null || p.id().isBlank()) {
                continue;
            }
            out.add(new ScriptPlannerAdapter.PhotoContext(
                    p.id().trim(),
                    p.name() == null ? "사진" : p.name().trim(),
                    normalizeSceneTag(p.sceneTag()),
                    normalizePhotoDescription(p.description()),
                    p.imageUrl() == null ? null : MediaUrlSigner.stripSignatureQuery(p.imageUrl())
            ));
        }
        return out;
    }

    private static final Set<String> ALLOWED_SCENE_TAGS = Set.of(
            "CAMPUS_AERIAL", "CLASSROOM_LAB", "FACILITY", "CHARACTER", "EVENT"
    );

    private static String normalizeSceneTag(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String upper = raw.trim().toUpperCase(java.util.Locale.ROOT);
        return ALLOWED_SCENE_TAGS.contains(upper) ? upper : null;
    }

    private static String normalizePhotoDescription(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String clean = raw.replaceAll("[\\r\\n\\u0000]+", " ").trim();
        return clean.isEmpty() ? null : truncate(clean, 300);
    }

    private List<ProposalVariantDto> loadProposals(Long requestId) {
        List<ProposalHeader> headers = jdbcTemplate.query(
                "SELECT id, code, name, tone FROM request_proposals WHERE request_id = ? ORDER BY code ASC",
                (rs, rowNum) -> new ProposalHeader(
                        rs.getString("id"),
                        ProposalCode.valueOf(rs.getString("code").trim()),
                        rs.getString("name"),
                        rs.getString("tone")),
                requestId);
        if (headers.isEmpty()) {
            return List.of();
        }

        Map<String, List<ProposalSceneDto>> scenesByProposal = new LinkedHashMap<>();
        for (ProposalHeader h : headers) {
            scenesByProposal.put(h.id(), new ArrayList<>());
        }
        jdbcTemplate.query(
                "SELECT ps.proposal_id, ps.scene_no, ps.duration_sec, ps.time_range_label, ps.label, "
                        + "ps.bg, ps.image_url, ps.narration_ko, ps.visual_prompt_en, ps.photo_id "
                        + "FROM proposal_scenes ps "
                        + "JOIN request_proposals rp ON rp.id = ps.proposal_id "
                        + "WHERE rp.request_id = ? ORDER BY ps.scene_no ASC",
                rs -> {
                    String pid = rs.getString("proposal_id");
                    List<ProposalSceneDto> list = scenesByProposal.get(pid);
                    if (list != null) {
                        list.add(new ProposalSceneDto(
                                rs.getInt("scene_no"),
                                rs.getInt("duration_sec"),
                                rs.getString("time_range_label"),
                                rs.getString("label"),
                                rs.getString("bg"),
                                mediaUrlSigner.signUrl(rs.getString("image_url"), "photos", MediaUrlSigner.PORTAL_TTL_SECONDS),
                                rs.getString("narration_ko"),
                                rs.getString("visual_prompt_en"),
                                rs.getString("photo_id")));
                    }
                },
                requestId);

        List<ProposalVariantDto> result = new ArrayList<>(headers.size());
        for (ProposalHeader h : headers) {
            result.add(new ProposalVariantDto(h.id(), h.code(), h.name(), h.tone(), scenesByProposal.get(h.id())));
        }
        return result;
    }

    private List<StepStateDto> loadSteps(Long requestId) {
        Map<PipelineStep, StepStateDto> byStep = new HashMap<>();
        jdbcTemplate.query(
                "SELECT step, status, attempts, cost_usd, duration_sec, log, preview_text, "
                        + "audio_preview_url, error_message FROM job_steps WHERE request_id = ?",
                rs -> {
                    PipelineStep step = PipelineStep.valueOf(rs.getString("step"));
                    int dur = rs.getInt("duration_sec");
                    Integer durBoxed = rs.wasNull() ? null : dur;
                    byStep.put(step, new StepStateDto(
                            step,
                            StepStatus.valueOf(rs.getString("status")),
                            rs.getInt("attempts"),
                            rs.getBigDecimal("cost_usd"),
                            durBoxed,
                            rs.getString("log"),
                            rs.getString("preview_text"),
                            mediaUrlSigner.signUrl(rs.getString("audio_preview_url"), MediaUrlSigner.PORTAL_TTL_SECONDS),
                            rs.getString("error_message")));
                },
                requestId);

        List<StepStateDto> ordered = new ArrayList<>(ORDERED_STEPS.size());
        for (PipelineStep step : ORDERED_STEPS) {
            ordered.add(byStep.getOrDefault(step, new StepStateDto(
                    step, StepStatus.PENDING, 0, BigDecimal.ZERO, null, "대기 중", null, null, null)));
        }
        return ordered;
    }

    private List<VideoVersionDto> loadVersions(Long requestId) {
        return jdbcTemplate.query(
                "SELECT version, created_at, video_s3_key, video_url, resolution, "
                        + "cues_json::text AS cues, note, plan_snapshot_json::text AS plan_snapshot "
                        + "FROM video_versions WHERE request_id = ? ORDER BY version ASC",
                (rs, rowNum) -> {
                    String videoKey = rs.getString("video_s3_key");
                    String thumbKey = FfmpegVideoComposerService.extractThumbnailKey(videoKey);
                    String thumbUrl = (thumbKey != null && storageService.exists(thumbKey))
                            ? "/api/v1/files/" + thumbKey
                            : null;
                    return new VideoVersionDto(
                            rs.getInt("version"),
                            formatTimestamp(rs.getTimestamp("created_at")),
                            mediaUrlSigner.signUrl(rs.getString("video_url"), "videos", MediaUrlSigner.PORTAL_TTL_SECONDS),
                            mediaUrlSigner.signUrl(thumbUrl, "videos", MediaUrlSigner.PORTAL_TTL_SECONDS),
                            VideoResolution.from(rs.getString("resolution")),
                            parseCueList(rs.getString("cues")),
                            rs.getString("note"),
                            parsePlanSnapshot(rs.getString("plan_snapshot")));
                },
                requestId);
    }

    private List<ReviewEntryDto> loadReviews(Long requestId) {
        return jdbcTemplate.query(
                "SELECT id, version, reviewer_name, decision, reason_code, comment, created_at "
                        + "FROM reviews WHERE request_id = ? ORDER BY created_at DESC, id DESC",
                (rs, rowNum) -> {
                    String reasonRaw = rs.getString("reason_code");
                    return new ReviewEntryDto(
                            rs.getString("id"),
                            rs.getInt("version"),
                            rs.getString("reviewer_name"),
                            ReviewDecision.valueOf(rs.getString("decision")),
                            reasonRaw == null ? null : RejectReasonCode.valueOf(reasonRaw),
                            rs.getString("comment"),
                            formatTimestamp(rs.getTimestamp("created_at")));
                },
                requestId);
    }

    private static RequestRow mapRequestRow(ResultSet rs) throws SQLException {
        return new RequestRow(
                rs.getLong("id"),
                rs.getString("title"),
                rs.getString("dept"),
                rs.getLong("requester_id"),
                rs.getString("requester_name"),
                rs.getString("purpose"),
                rs.getShort("duration_sec"),
                VideoResolution.from(rs.getString("resolution")),
                AspectRatioCode.from(rs.getString("aspect_ratio")),
                BgmPresetCode.from(rs.getString("bgm_preset")),
                ScriptMode.valueOf(rs.getString("script_mode")),
                rs.getString("script_text"),
                rs.getString("tts_voice"),
                SubtitleStyleCode.fromDbWithClarifyJson(rs.getString("subtitle_style"), rs.getString("clarify_answers_json")),
                rs.getBoolean("show_ai_watermark"),
                rs.getDate("desired_publish_date").toLocalDate(),
                RequestStatus.valueOf(rs.getString("status")),
                rs.getInt("current_version"),
                rs.getBigDecimal("total_cost_usd"),
                rs.getString("thumb_color"),
                rs.getString("thumb_image_url"),
                rs.getString("selected_proposal_id"),
                rs.getString("clarify_answers_json"),
                rs.getString("selected_facts_json"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant()
        );
    }

    private String toJson(Object value) {
        return objectMapper.writeValueAsString(value);
    }

    private Map<String, List<String>> parseClarifyAnswersRaw(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, List<String>> parsed = objectMapper.readValue(json, new TypeReference<Map<String, List<String>>>() {});
            return parsed == null ? Map.of() : parsed;
        } catch (Exception e) {
            return Map.of();
        }
    }

    /** 내부 메타 키(_subtitleMode, _keepProtagonist 등)를 제외한 사용자 응답만 반환합니다 (API 10키 상한 호환). */
    private Map<String, List<String>> parseClarifyAnswers(String json) {
        Map<String, List<String>> raw = parseClarifyAnswersRaw(json);
        if (raw.isEmpty()) {
            return Map.of();
        }
        Map<String, List<String>> visible = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> e : raw.entrySet()) {
            if (e.getKey() != null && !e.getKey().startsWith("_")) {
                visible.put(e.getKey(), e.getValue());
            }
        }
        return visible;
    }

    private boolean extractIncludeEndingCard(String rawJson) {
        if (rawJson == null || rawJson.isBlank() || !rawJson.contains("\"_endingCard\"")) {
            return false;
        }
        List<String> vals = parseClarifyAnswersRaw(rawJson).get("_endingCard");
        return vals != null && !vals.isEmpty() && "true".equalsIgnoreCase(vals.get(0));
    }

    /** V1~V7 DB 스키마를 건드리지 않고 자막 없음(_subtitleMode)·주인공 유지(_keepProtagonist)·공식 엔딩카드(_endingCard) 메타를 안전 보존합니다. */
    private String serializeClarifyWithMeta(
            Map<String, List<String>> publicAnswers,
            String existingRawJson,
            SubtitleStyleCode subtitleStyle,
            Boolean keepProtagonist
    ) {
        return serializeClarifyWithMeta(publicAnswers, existingRawJson, subtitleStyle, keepProtagonist, null);
    }

    private String serializeClarifyWithMeta(
            Map<String, List<String>> publicAnswers,
            String existingRawJson,
            SubtitleStyleCode subtitleStyle,
            Boolean keepProtagonist,
            Boolean includeEndingCard
    ) {
        Map<String, List<String>> merged = new LinkedHashMap<>();
        if (existingRawJson != null && !existingRawJson.isBlank()) {
            for (Map.Entry<String, List<String>> e : parseClarifyAnswersRaw(existingRawJson).entrySet()) {
                if (e.getKey() != null && e.getKey().startsWith("_")) {
                    merged.put(e.getKey(), e.getValue());
                }
            }
        }
        if (publicAnswers != null) {
            for (Map.Entry<String, List<String>> e : publicAnswers.entrySet()) {
                if (e.getKey() != null && !e.getKey().startsWith("_")) {
                    merged.put(e.getKey(), e.getValue());
                }
            }
        }
        if (subtitleStyle == SubtitleStyleCode.NONE) {
            merged.put(SubtitleStyleCode.CLARIFY_SUBTITLE_MODE_KEY, List.of("none"));
        } else if (subtitleStyle != null) {
            merged.remove(SubtitleStyleCode.CLARIFY_SUBTITLE_MODE_KEY);
        }
        if (Boolean.FALSE.equals(keepProtagonist)) {
            merged.put("_keepProtagonist", List.of("false"));
        } else if (Boolean.TRUE.equals(keepProtagonist)) {
            merged.remove("_keepProtagonist");
        }
        if (Boolean.TRUE.equals(includeEndingCard)) {
            merged.put("_endingCard", List.of("true"));
        } else if (Boolean.FALSE.equals(includeEndingCard)) {
            merged.remove("_endingCard");
        }
        return toJson(merged);
    }

    private List<String> parseStringList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<List<String>>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private List<SubtitleCueDto> parseCueList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<List<SubtitleCueDto>>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private VideoVersionPlanSnapshotDto parsePlanSnapshot(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        String trimmed = json.trim();
        if ("{}".equals(trimmed) || "null".equals(trimmed)) {
            return null;
        }
        try {
            VideoVersionPlanSnapshotDto dto = objectMapper.readValue(trimmed, VideoVersionPlanSnapshotDto.class);
            if (dto == null || (dto.title() == null && (dto.scenes() == null || dto.scenes().isEmpty()))) {
                return null;
            }
            return dto;
        } catch (Exception e) {
            return null;
        }
    }

    private static Long extractGeneratedId(KeyHolder keyHolder) {
        Map<String, Object> keys = keyHolder.getKeys();
        if (keys != null && keys.get("id") instanceof Number num) {
            return num.longValue();
        }
        Number key = keyHolder.getKey();
        if (key != null) {
            return key.longValue();
        }
        throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "ID_GENERATION_FAILED",
                "요청 ID 생성에 실패했습니다.");
    }

    private static LocalDate parseDate(String value) {
        if (value == null || value.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_DATE",
                    "희망 배포일을 YYYY-MM-DD 형식으로 입력해 주세요.");
        }
        try {
            LocalDate parsed = LocalDate.parse(value.trim());
            if (parsed.getYear() < 2000 || parsed.getYear() > 2100) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_DATE",
                        "희망 배포일은 2000~2100년 사이의 날짜로 입력해 주세요.");
            }
            return parsed;
        } catch (DateTimeParseException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_DATE",
                    "날짜는 YYYY-MM-DD 형식으로 입력해 주세요.");
        }
    }

    private static String resolveThumbImageUrl(List<RequestPhotoDto> photos, String fallback) {
        if (photos != null) {
            for (RequestPhotoDto p : photos) {
                if (p != null && p.imageUrl() != null && !p.imageUrl().isBlank() && !p.imageUrl().startsWith("blob:")) {
                    String candidate = MediaUrlSigner.stripSignatureQuery(p.imageUrl().trim());
                    if (isSafeImageUrl(candidate)) {
                        return candidate;
                    }
                }
            }
        }
        return fallback;
    }

    private static String safeColor(String color) {
        if (color != null && color.matches("^#[0-9a-fA-F]{6}$")) {
            return color;
        }
        return "#1B365D";
    }

    private static String formatInstant(Instant instant) {
        return instant == null ? "-" : KST_MINUTE.format(instant);
    }

    private static String formatTimestamp(Timestamp ts) {
        return ts == null ? "-" : KST_MINUTE.format(ts.toInstant());
    }

    private static String escapeLike(String s) {
        return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private static int countSpeechChars(String text) {
        String compact = text.replaceAll("\\s+", "");
        return compact.codePointCount(0, compact.length());
    }

    private static int scriptHardMaxForDuration(int durationSec) {
        return switch (durationSec) {
            case 10 -> 48;
            case 15 -> 72;
            case 20 -> 96;
            case 25 -> 120;
            default -> 144;
        };
    }

    /**
     * 영문 영상 프롬프트 서버측 안전 정규화 (v2.6):
     * - 선택된 화면비율(16:9 / 9:16)과 충돌하는 비율 리터럴 자동 치환
     * - 고교 교복 오출력·화면 내 문자 깨짐·워터마크 생성 방지 제약 보장
     */
    private static String enforceVisualPromptSafety(String prompt, AspectRatioCode aspectRatio) {
        if (prompt == null) {
            return null;
        }
        String normalized = prompt.trim();
        if (normalized.isEmpty()) {
            return "";
        }
        if (aspectRatio == AspectRatioCode.PORTRAIT_9_16) {
            normalized = normalized
                    .replaceAll("(?i)\\bwidescreen\\s+16:9\\b", "vertical 9:16")
                    .replaceAll("\\b16:9\\b", "9:16");
        } else {
            normalized = normalized
                    .replaceAll("(?i)\\bvertical\\s+9:16\\b", "widescreen 16:9")
                    .replaceAll("\\b9:16\\b", "16:9");
        }
        String lower = normalized.toLowerCase();
        List<String> missing = new ArrayList<>();
        if (!lower.contains("no high school uniforms") && !lower.contains("no school uniforms")) {
            missing.add("no high school uniforms");
        }
        if (!lower.contains("no text on screen") && !lower.contains("no text")) {
            missing.add("no text on screen, no letters, no logos");
        }
        if (!lower.contains("no watermark")) {
            missing.add("no watermark");
        }
        if (missing.isEmpty()) {
            return normalized;
        }
        return normalized.replaceAll("[.\\s]+$", "") + ". " + String.join(", ", missing) + ".";
    }

    private static boolean isSafeSingleImageFilename(String filename, Set<String> allowedExts) {
        if (filename == null || filename.isBlank() || filename.contains("..")) {
            return false;
        }
        if (!SAFE_LOCAL_IMAGE_FILENAME.matcher(filename).matches()) {
            return false;
        }
        String lower = filename.toLowerCase(java.util.Locale.ROOT);
        for (String ext : allowedExts) {
            if (lower.endsWith(ext) && lower.length() > ext.length()) {
                return true;
            }
        }
        return false;
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }

    private void purgeExpiredIdempotency() {
        Instant now = Instant.now();
        idempotencyCache.entrySet().removeIf(e -> now.isAfter(e.getValue().expiresAt()));
    }

    private record IdempotentEntry(Long requestId, Instant expiresAt) {}

    private record ProposalPrecheck(
            int durationSec,
            String scriptText,
            VideoResolution resolution,
            AspectRatioCode aspectRatio,
            BgmPresetCode bgmPreset,
            Map<String, List<String>> clarifyAnswers,
            List<String> selectedFacts,
            List<ScriptPlannerAdapter.PhotoContext> photos,
            Instant baseUpdatedAt
    ) {}

    private record CutDirectiveInput(
            int sceneNo,
            String existingPrompt,
            String existingNarration,
            String cleanedDir
    ) {}

    private record PartialRegenPrecheck(
            String title,
            String dept,
            int durationSec,
            AspectRatioCode aspectRatio,
            RequestStatus baseStatus,
            VideoResolution baseResolution,
            Instant baseUpdatedAt,
            int baseVersion,
            int nextVersion,
            VideoResolution targetRes,
            PipelineStep targetStep,
            int generatedCuts,
            List<Integer> targetScenes,
            BigDecimal projectedAddCost,
            String revisionPrompt,
            boolean keepProtagonist,
            boolean isIterativeFullRevision,
            String selectedProposalId,
            Map<String, List<String>> clarifyAnswers,
            List<ProposalSceneDto> currentScenes,
            List<ScriptPlannerAdapter.PhotoContext> photoContexts,
            List<CutDirectiveInput> cutDirectiveInputs
    ) {}

    private static boolean containsDisallowedControlChar(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\u0000' || (c < 0x20 && c != '\n' && c != '\r' && c != '\t') || c == 0x7F) {
                return true;
            }
        }
        return false;
    }

    private record ProposalHeader(String id, ProposalCode code, String name, String tone) {}

    private record ValidatedUpsert(
            String title,
            String dept,
            String purpose,
            int durationSec,
            VideoResolution resolution,
            AspectRatioCode aspectRatio,
            BgmPresetCode bgmPreset,
            ScriptMode scriptMode,
            String scriptText,
            String ttsVoice,
            SubtitleStyleCode subtitleStyle,
            LocalDate desiredPublishDate
    ) {}

    private record RequestRow(
            Long id,
            String title,
            String dept,
            Long requesterId,
            String requesterName,
            String purpose,
            int durationSec,
            VideoResolution resolution,
            AspectRatioCode aspectRatio,
            BgmPresetCode bgmPreset,
            ScriptMode scriptMode,
            String scriptText,
            String ttsVoice,
            SubtitleStyleCode subtitleStyle,
            boolean showAiWatermark,
            LocalDate desiredPublishDate,
            RequestStatus status,
            int currentVersion,
            BigDecimal totalCostUsd,
            String thumbColor,
            String thumbImageUrl,
            String selectedProposalId,
            String clarifyAnswersJson,
            String selectedFactsJson,
            Instant createdAt,
            Instant updatedAt
    ) {}
}
