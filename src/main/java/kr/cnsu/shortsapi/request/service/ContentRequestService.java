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
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import kr.cnsu.shortsapi.admin.dto.RolePermissionsDto;
import kr.cnsu.shortsapi.admin.dto.SystemPolicyDto;
import kr.cnsu.shortsapi.admin.service.AdminGuard;
import kr.cnsu.shortsapi.admin.service.AdminPolicyService;
import kr.cnsu.shortsapi.ai.adapter.ScriptPlannerAdapter;
import kr.cnsu.shortsapi.ai.adapter.SupertonicTtsAdapter;
import kr.cnsu.shortsapi.ai.adapter.TtsSynthesizerAdapter;
import kr.cnsu.shortsapi.ai.config.AiPipelineProperties;
import kr.cnsu.shortsapi.ai.service.FfmpegVideoComposerService;
import kr.cnsu.shortsapi.ai.service.SubtitleSrtService;
import kr.cnsu.shortsapi.ai.service.SubtitleTimingAlignerService;
import kr.cnsu.shortsapi.ai.service.TvcfMotionOrchestratorService;
import kr.cnsu.shortsapi.ai.service.VisualFrameQaService;
import kr.cnsu.shortsapi.audit.service.AuditLogService;
import kr.cnsu.shortsapi.campusmedia.dto.CampusMediaAssetDto;
import kr.cnsu.shortsapi.campusmedia.dto.CampusPhotoRecommendedResponseDto;
import kr.cnsu.shortsapi.campusmedia.dto.DepartmentDnaResponseDto;
import kr.cnsu.shortsapi.campusmedia.service.CampusMediaService;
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
import kr.cnsu.shortsapi.common.enums.TvcfTemplateCode;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.common.enums.VideoResolution;
import kr.cnsu.shortsapi.common.exception.ApiException;
import kr.cnsu.shortsapi.notification.service.NotificationService;
import kr.cnsu.shortsapi.request.dto.BulkDeleteRequestDto;
import kr.cnsu.shortsapi.request.dto.ClarifyRequestDto;
import kr.cnsu.shortsapi.request.dto.ClarifyResponseDto;
import kr.cnsu.shortsapi.request.dto.CloneDepartmentRequestDto;
import kr.cnsu.shortsapi.request.dto.ContentRequestResponseDto;
import kr.cnsu.shortsapi.request.dto.VideoVersionPlanSnapshotDto;
import kr.cnsu.shortsapi.request.dto.DashboardSummaryResponseDto;
import kr.cnsu.shortsapi.request.dto.DownloadUrlResponseDto;
import kr.cnsu.shortsapi.request.dto.ExportAspectRequestDto;
import kr.cnsu.shortsapi.request.dto.GenerateProposalsRequestDto;
import kr.cnsu.shortsapi.request.dto.GenerateProposalsResponseDto;
import kr.cnsu.shortsapi.request.dto.PartialRegenRequestDto;
import kr.cnsu.shortsapi.request.dto.ProposalAppealAuditResponseDto;
import kr.cnsu.shortsapi.request.dto.ProposalSceneDto;
import kr.cnsu.shortsapi.request.dto.ProposalStoryBoostResponseDto;
import kr.cnsu.shortsapi.request.dto.ProposalVariantDto;
import kr.cnsu.shortsapi.request.dto.RecomposeMotionRequestDto;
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
 * 충남도립대학교 AI 입시 홍보영상 제작 포털의 핵심 영상 요청 오케스트레이터 서비스 (S02~S06).
 *
 * <p><b>전체 시스템에서의 역할</b>
 * 프론트엔드 S02(대시보드) · S03(요청 작성/10항목 AI 코치/3안 시안) · S04(요청 목록) ·
 * S05(생성 진행 현황) · S06(검수실/자막 무료 교정/부분·연속 재생성)의 모든 비즈니스 규칙,
 * 상태 머신 전이, RBAC 접근 통제, 비용·예산 가드레일, 미디어 파일 정합성 및 DB 영속화를 담당합니다.
 * 외부 AI 모델(LLM 코치·시안 기획) 호출은 {@link ScriptPlannerAdapter}로, 실제 영상 렌더링은
 * {@code pipeline_jobs} 큐를 통해 비동기 워커로, 검수실 $0 자막 재합성은 {@link FfmpegVideoComposerService}로 위임합니다.
 *
 * <p><b>연결되는 주요 구성요소 및 테이블</b>
 * <ul>
 *   <li>상위 진입점: {@code ContentRequestController} (REST API {@code /api/v1/requests/**})</li>
 *   <li>주요 DB 테이블: {@code content_requests}, {@code request_documents}, {@code request_assets},
 *       {@code uploaded_media}, {@code request_proposals}, {@code proposal_scenes}, {@code job_steps},
 *       {@code pipeline_jobs}, {@code job_cut_tasks}, {@code video_versions}, {@code reviews},
 *       {@code ai_cost_ledger}, {@code system_policies}</li>
 *   <li>연계 서비스: {@link AdminPolicyService}(정책·권한), {@link AuditLogService}(감사 로그),
 *       {@link NotificationService}(알림), {@link MediaStorageService}/{@link MediaUrlSigner}(저장소·HMAC 서명 URL),
 *       {@link SubtitleTimingAlignerService}/{@link SubtitleSrtService}(음성 싱크 정렬·SRT)</li>
 * </ul>
 *
 * <p><b>파일 구성 목차 (영상 요청 전체 생애주기)</b>
 * <ol>
 *   <li>상수 · 의존성 · 인메모리 동시성 제어(멱등성/인플라이트 집합/256-스트라이프 락)</li>
 *   <li>S02 대시보드 요약 ({@code dashboardSummary})</li>
 *   <li>S04 목록 · 단건 조회 ({@code list}, {@code getById})</li>
 *   <li>S03 요청 생성 · 수정 · 복제 · 일괄 삭제 · 대기 취소 ({@code create}, {@code update}, {@code duplicate}, {@code bulkDelete}, {@code cancel})</li>
 *   <li>S03 참고 문서 업로드 · 삭제 ({@code uploadDocument}, {@code deleteDocument})</li>
 *   <li>S03 Step 2~3 AI 보충 질문(10항목 코치) · 3안 시안 생성 ({@code clarify}, {@code generateProposals})</li>
 *   <li>S03 Step 3 시안 편집 · 최종 시안 확정 및 잡 등록 ({@code updateProposal}, {@code selectProposal})</li>
 *   <li>S05 진행 현황 조회 · 실패 단계 수동 재시도 ({@code getProgress}, {@code retryFailed})</li>
 *   <li>S06 검수실 — $0 자막 교정/재합성 · 승인/반려 · 부분/연속 재생성 · MP4 다운로드 ({@code updateSubtitles}, {@code submitReview}, {@code requestPartialRegen}, {@code getDownloadUrl})</li>
 *   <li>내부 도우미 — 권한(RBAC) · 입력 검증 · 상태 전이 규칙</li>
 *   <li>내부 도우미 — 비용 가드레일 · 월 예산 원자 집계</li>
 *   <li>내부 도우미 — 문서 · 사진 · 시안 동기화 및 교차 사용자 하이재킹/데드락 방어</li>
 *   <li>내부 도우미 — 파이프라인 잡 · 단계 초기화 · 고아 파일 정리 · 멱등성 · SSRF 방어</li>
 *   <li>내부 도우미 — DB 행 조회 · 배치 하이드레이션(7N+1 → O(1)) · 하위 엔티티 로더</li>
 *   <li>내부 도우미 — JSON/V8 스냅샷/메타 직렬화 · 프롬프트 안전 정규화 · 내부 레코드</li>
 * </ol>
 *
 * <p><b>핵심 불변식(Invariants) · 보안 · 비용 가드레일</b>
 * <ul>
 *   <li><b>3단계 트랜잭션 분리</b>: 문서 파싱, LLM 호출, FFmpeg 재합성 등 장기 I/O·연산은 반드시 트랜잭션 밖에서 수행하여 DB 커넥션 풀 고갈과 행 락 장기 점유를 원천 차단합니다.</li>
 *   <li><b>이중 예산 가드레일</b>: {@code system_policies(id=1) FOR UPDATE} 직렬화 + Append-only {@code ai_cost_ledger} 원장 + 활성 잡({@code QUEUED/RUNNING}) 미집행 예약액 단일 MVCC 스냅샷 집계로 동시 요청·삭제 후 재요청을 통한 월 예산 우회를 차단합니다.</li>
 *   <li><b>교차 사용자 미디어 격리 &amp; 데드락 방지</b>: 로컬 사진 첨부 시 {@code uploaded_media} 키를 오름차순 {@code FOR UPDATE}로 선잠금하고 소유권을 검증하며, 외부 URL은 SSRF 규칙({@code isSafeImageUrl})으로 필터링합니다.</li>
 *   <li><b>RBAC &amp; 자기 승인 금지</b>: 검수 승인 시 비관리자 요청자의 자기 승인({@code SELF_APPROVAL_FORBIDDEN})을 차단하고, 생성·검수 이력이나 비용이 발생한 요청은 관리자만 삭제할 수 있습니다.</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class ContentRequestService {

    // =========================================================================
    // 1. 상수 · 의존성 · 인메모리 동시성 제어
    // =========================================================================

    private static final Logger log = LoggerFactory.getLogger(ContentRequestService.class);
    /** 모든 화면 표시 날짜·월 예산 경계 계산에 사용하는 기준 타임존 (한국 표준시) */
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final DateTimeFormatter KST_MINUTE =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(KST);
    /** 허용 영상 길이(초): 5초 단위 컷 구성(2~6컷)에 대응 */
    private static final Set<Integer> ALLOWED_DURATIONS = Set.of(10, 15, 20, 25, 30);
    /** 요청 본문·첨부·시안 수정이 허용되는 상태 집합 */
    private static final Set<RequestStatus> EDITABLE_STATUSES = EnumSet.of(
            RequestStatus.DRAFT, RequestStatus.PROPOSAL_READY, RequestStatus.REJECTED);
    /** 워커 실행 중이거나 배포 파이프라인에 진입해 관리자도 삭제할 수 없는 보호 상태 */
    private static final Set<RequestStatus> NON_DELETABLE_STATUSES = EnumSet.of(
            RequestStatus.QUEUED, RequestStatus.GENERATING, RequestStatus.PUBLISH_SCHEDULED, RequestStatus.PUBLISHED);
    /** 일반 요청자(비관리자)가 본인 요청을 삭제할 수 있는 상태(단, 비용/이력이 없어야 함) */
    private static final Set<RequestStatus> REQUESTER_DELETABLE_STATUSES = EnumSet.of(
            RequestStatus.DRAFT, RequestStatus.PROPOSAL_READY, RequestStatus.CANCELED);
    /** S05 진행 현황 및 단계 리셋 기준 파이프라인 5단계 고정 순서 */
    private static final List<PipelineStep> ORDERED_STEPS = List.of(
            PipelineStep.SCRIPT, PipelineStep.TTS, PipelineStep.CLIPS,
            PipelineStep.SUBTITLE, PipelineStep.COMPOSE);
    /** 목록 API 1회 최대 조회 건수(대량 조회 부하 방어) */
    private static final int MAX_PAGE_SIZE = 200;
    /** POST /requests Idempotency-Key 캐시 유지 시간(5분) */
    private static final long IDEMPOTENCY_TTL_SECONDS = 300L;
    /** 멱등성 캐시 메모리 상한(무제한 증가 방지) */
    private static final int MAX_IDEMPOTENCY_ENTRIES = 1000;
    private static final int MAX_IDEMPOTENCY_KEY_LEN = 128;
    /** 자막 재합성 직렬화용 고정 락 스트라이프 개수 */
    private static final int SUBTITLE_LOCK_STRIPES = 256;
    /** 외부 상용 LLM 시안 3안 생성 시 사전 예산 검증용 추정 비용(USD) */
    private static final BigDecimal PROPOSAL_GENERATION_EST_COST = new BigDecimal("0.01");
    /** 로컬 사진/샘플 파일명 화이트리스트(경로 역참조·특수문자 차단) */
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
    private final TtsSynthesizerAdapter ttsSynthesizerAdapter;
    private final SubtitleSrtService subtitleSrtService;
    private final SubtitleTimingAlignerService subtitleTimingAlignerService;
    private final FfmpegVideoComposerService composerService;
    private final TvcfMotionOrchestratorService tvcfMotionOrchestratorService;
    private final VisualFrameQaService visualFrameQaService;
    private final CampusMediaService campusMediaService;
    private final AiPipelineProperties aiProperties;
    private final ObjectMapper objectMapper;
    private final PlatformTransactionManager transactionManager;

    /** 요청 생성 API 중복 클릭·재전송 방어용 인메모리 멱등성 캐시 (key = "{actorId}:{idempotencyKey}") */
    private final Map<String, IdempotentEntry> idempotencyCache = new ConcurrentHashMap<>();
    /** 동일 요청에 대한 동시 POST /proposals 중복 과금 차단용 인플라이트 집합 (QA10 P2-7) */
    private final Set<Long> activeProposalRequests = ConcurrentHashMap.newKeySet();
    /** 동일 요청에 대한 동시 POST /regenerate LLM/비용 경합 차단용 인플라이트 집합 (v2.22) */
    private final Set<Long> activePartialRegenRequests = ConcurrentHashMap.newKeySet();
    /** v6.1 동일 요청에 대한 동시 $0 AI 정밀 검수(Whisper+Vision GPU) 폭주 차단용 인플라이트 집합 */
    private final Set<Long> activeQaRequests = ConcurrentHashMap.newKeySet();
    /** v6.1 동일 요청에 대한 동시 Step 3 AI 사전 심사·자동 강화 중복 추론 차단용 인플라이트 집합 */
    private final Set<Long> activeProposalAiRequests = ConcurrentHashMap.newKeySet();
    /** v6.1 요청당 생성 가능한 최대 영상 버전 수 상한 (스토리지·GPU 자원 고갈 방지) */
    private static final int MAX_VERSIONS_PER_REQUEST = 12;
    /** v6.1 motionSpec 허용 키 화이트리스트 및 CSS 인젝션 차단용 엄격 Hex 색상 패턴 */
    private static final Pattern STRICT_HEX_COLOR_PATTERN = Pattern.compile("^#[0-9a-fA-F]{6}$");
    private static final Set<String> ALLOWED_MOTION_SPEC_KEYS = Set.of(
            "template", "deptBadge", "brandTitle", "accentColor", "sfxEnabled",
            "colorLook", "upscaleTo1080p", "foleyEnabled", "endingCard",
            "beats", "aspectRatio", "reframedFromVersion", "subjectCenterX",
            "cutPointsSec", "audioEnvelope", "visualCutsRawKey", "voiceoverMode"
    );
    /** 고정 크기 256-스트라이프 자막 재합성 락 (무제한 requestId 힙 고갈 DoS 원천 차단 — QA13 P1-5) */
    private final Object[] subtitleEditLockStripes = createLockStripes();

    /** 자막 편집 스트라이프 락 풀을 초기화합니다. */
    private static Object[] createLockStripes() {
        Object[] stripes = new Object[SUBTITLE_LOCK_STRIPES];
        for (int i = 0; i < stripes.length; i++) {
            stripes[i] = new Object();
        }
        return stripes;
    }

    // =========================================================================
    // 2. S02 대시보드 요약
    // =========================================================================

    /**
     * S02 대시보드 상단 상태별 KPI 카운트, 당월 AI 누적 비용/예산, 최근 요청 12건을 집계합니다.
     *
     * <p>관리자 및 검수 권한이 있는 검수자는 전체 요청을 기준으로, 일반 요청자는 본인이 작성한
     * 요청만 기준으로 상태 카운트와 최근 목록을 산출합니다. 단, 당월 누적 비용은 시스템 전체 월 예산
     * 관리 지표이므로 전체 원장 기준으로 계산합니다.
     */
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

        // 대시보드 KPI 카드 정의에 맞춰 대기+진행(QUEUED+GENERATING), 배포대기+예약(PUBLISH_PENDING+PUBLISH_SCHEDULED)을 합산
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
    // 3. S04 목록 · 단건 조회
    // =========================================================================

    /**
     * S04 영상 요청 목록을 검색어·부서·상태·정렬·페이지 조건으로 조회하고 하위 연관 데이터를 배치 하이드레이션합니다.
     *
     * <p>보안 및 성능 가드:
     * <ul>
     *   <li>일반 요청자는 {@code requester_id = actor.id} 필터가 강제됩니다.</li>
     *   <li>PostgreSQL 텍스트 컬럼 에러를 유발하는 NUL 제어 문자({@code \u0000})를 사전 차단하고 LIKE 와일드카드를 이스케이프합니다.</li>
     *   <li>{@code size <= 200}, {@code page <= 500} 상한과 정렬 키 화이트리스트로 과도한 OFFSET 스캔·SQL 인젝션을 방어합니다.</li>
     * </ul>
     */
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
        // 페이지 크기(최대 200)와 페이지 번호(최대 500)를 제한해 대용량 OFFSET 스캔 DoS 방지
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

    /**
     * 단건 영상 요청 상세(문서·사진·시안·진행단계·영상버전·검수이력 포함)를 권한 검증 후 조회합니다.
     */
    @Transactional(readOnly = true)
    public ContentRequestResponseDto getById(Long actorId, Long requestId) {
        User actor = loadActiveUser(actorId);
        RequestRow row = loadRequestRow(requestId);
        enforceCanView(actor, row);
        return hydrateOne(row);
    }

    // =========================================================================
    // 4. S03 요청 생성 · 수정 · 복제 · 일괄 삭제 · 대기 취소
    // =========================================================================

    /**
     * 신규 영상 요청을 생성합니다(초안 저장 {@code DRAFT} · 시안 준비 {@code PROPOSAL_READY} · 즉시 제작 대기 {@code QUEUED}).
     *
     * <p>주요 처리 순서:
     * <ol>
     *   <li>{@code Idempotency-Key} 캐시 조회(사용자 ID 스코프 격리)로 중복 클릭에 의한 중복 생성·이중 과금 차단</li>
     *   <li>입력값 검증 및 시스템 강제 AI 워터마크 정책 적용</li>
     *   <li>즉시 {@code QUEUED} 생성 시 요청당 상한 및 월 예산 직렬화 검증({@code system_policies FOR UPDATE})</li>
     *   <li>첨부 사진의 {@code uploaded_media} 오름차순 선잠금 및 소유권 검증(교차 사용자 하이재킹·데드락 차단)</li>
     *   <li>{@code content_requests} INSERT → 초기 문서/사진/시안 동기화 → {@code job_steps} 초기화 → 필요 시 {@code FULL} 워커 잡 등록</li>
     * </ol>
     */
    @Transactional
    public ContentRequestResponseDto create(
            Long actorId,
            RequestUpsertRequestDto dto,
            String idempotencyKey
    ) {
        User actor = loadActiveUser(actorId);
        requireCreatorRole(actor);

        // Idempotency-Key에 actorId를 접두어로 결합해 다른 사용자의 키 충돌 및 요청 정보 노출을 차단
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
        // 정책상 AI 워터마크 강제가 켜져 있으면 클라이언트 선택값과 무관하게 강제 활성화
        boolean effectiveWatermark = policy.enforceAiWatermark() || dto.showAiWatermark();

        RequestStatus initialStatus = normalizeCreateStatus(dto.status());
        if (initialStatus == RequestStatus.QUEUED) {
            enforceBudgetBeforeEnqueue(BigDecimal.ZERO, valid.resolution(), valid.videoModel(), valid.durationSec(), policy);
        }

        // 동시 요청·삭제 간 AB-BA 데드락 방지를 위해 uploaded_media 행 잠금을 오름차순으로 통합 선획득 (v2.25)
        prelockUploadedMediaKeysForUpdate(null, dto.photos(), dto.proposals());
        // 요청 생성 전 첨부 사진의 교차 사용자 storage_key 하이재킹 차단 (QA13 P0-1)
        assertPhotoListAllowed(actor, null, dto.photos());
        String thumbImageUrl = resolveThumbImageUrl(dto.photos(), null);
        String clarifyJson = serializeClarifyWithMeta(
                dto.clarifyAnswers(), null, valid.subtitleStyle(), null, dto.includeEndingCard());
        String factsJson = toJson(dto.selectedFacts() == null ? List.of() : dto.selectedFacts());
        String motionSpecJson = toJson(valid.motionSpec());
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO content_requests ("
                            + "title, dept, requester_id, requester_name, purpose, duration_sec, "
                            + "resolution, aspect_ratio, bgm_preset, script_mode, script_text, "
                            + "tts_voice, subtitle_style, show_ai_watermark, desired_publish_date, "
                            + "status, current_version, total_cost_usd, thumb_color, thumb_image_url, "
                            + "selected_proposal_id, clarify_answers_json, selected_facts_json, "
                            + "tvcf_template, motion_spec_json, video_model"
                            + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, 0.0000, ?, ?, ?, ?::jsonb, ?::jsonb, ?, ?::jsonb, ?)",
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
            ps.setString(22, valid.tvcfTemplate().getCode());
            ps.setString(23, motionSpecJson);
            ps.setString(24, valid.videoModel());
            return ps;
        }, keyHolder);

        Long requestId = extractGeneratedId(keyHolder);
        syncInitialDocuments(requestId, dto.documents());
        // syncPhotos가 반환한 (클라이언트 임시 ID -> DB 발급 photoId) 매핑을 시안 컷에 연결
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

    /**
     * 편집 가능 상태({@code DRAFT}, {@code PROPOSAL_READY}, {@code REJECTED})의 요청 본문·사진·시안을 수정합니다.
     *
     * <p>핵심 정합성 처리:
     * <ul>
     *   <li>{@code content_requests FOR UPDATE} 잠금으로 동시 수정·삭제·시안 확정 레이스를 직렬화합니다.</li>
     *   <li>{@code dto.proposals()} 생략 시에도 영상 길이 축소(초과 컷 제거), 화면비율 변경(영문 프롬프트 비율 토큰 동기화),
     *       길이 확장(컷 수 부족 구 시안 정리 및 필요 시 {@code DRAFT} 강등)을 자동 처리해 예산/컷 수 불일치를 차단합니다.</li>
     *   <li>제거된 사진은 {@code syncProposals}가 구 참조를 비운 뒤({@code deferredRemovedPhotoKeys}) 일괄 미참조 정리합니다.</li>
     *   <li>{@code QUEUED}로 전환 시 반려 상태이거나 기존 영상 버전이 존재하면 {@code current_version + 1}로 새 버전을 부여합니다.</li>
     * </ul>
     */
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
        String effectiveVideoModel = dto.videoModel() != null && !dto.videoModel().isBlank()
                ? valid.videoModel() : row.videoModel();
        if (transitioningToQueued) {
            ensureNoActivePipelineJob(requestId);
            enforceBudgetBeforeEnqueue(row.totalCostUsd(), valid.resolution(), effectiveVideoModel, valid.durationSec(), policy);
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
        // syncPhotos에서 제거된 키를 즉시 지우지 않고 수집해, syncProposals가 proposal_scenes 참조를 비운 뒤 정리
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

        // 반려 후 재요청이거나 현재 버전에 완성 영상이 이미 있으면 기존 이력을 보존하기 위해 다음 버전 번호 발급
        int targetVersion = row.currentVersion();
        if (transitioningToQueued
                && (row.status() == RequestStatus.REJECTED || hasExistingVideoVersion(requestId, row.currentVersion()))) {
            targetVersion = row.currentVersion() + 1;
        }

        TvcfTemplateCode effectiveTemplate = dto.tvcfTemplate() != null ? dto.tvcfTemplate() : row.tvcfTemplate();
        String effectiveMotionSpecJson = dto.motionSpec() != null
                ? toJson(dto.motionSpec())
                : (row.motionSpecJson() == null || row.motionSpecJson().isBlank() ? "{}" : row.motionSpecJson());

        jdbcTemplate.update(
                "UPDATE content_requests SET title = ?, dept = ?, purpose = ?, duration_sec = ?, "
                        + "resolution = ?, aspect_ratio = ?, bgm_preset = ?, script_mode = ?, "
                        + "script_text = ?, tts_voice = ?, subtitle_style = ?, show_ai_watermark = ?, "
                        + "desired_publish_date = ?, status = ?, current_version = ?, thumb_image_url = ?, "
                        + "selected_proposal_id = ?, clarify_answers_json = ?::jsonb, "
                        + "selected_facts_json = ?::jsonb, tvcf_template = ?, motion_spec_json = ?::jsonb, "
                        + "video_model = ?, updated_at = NOW() WHERE id = ?",
                valid.title(), valid.dept(), valid.purpose(), (short) valid.durationSec(),
                valid.resolution().getCode(), valid.aspectRatio().getCode(), valid.bgmPreset().getCode(),
                valid.scriptMode().name(), valid.scriptText(), valid.ttsVoice(),
                valid.subtitleStyle().toDbColumnCode(), effectiveWatermark,
                Date.valueOf(valid.desiredPublishDate()), nextStatus.name(), targetVersion, thumbImageUrl,
                mappedSelectedProposalId, clarifyJson, factsJson,
                effectiveTemplate.getCode(), effectiveMotionSpecJson, effectiveVideoModel, requestId);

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

    /**
     * 기존 영상 요청을 새 {@code DRAFT} 초안으로 복제합니다(본인 요청 또는 관리자만 허용).
     *
     * <p>비용·버전·검수 이력·시안은 초기화하고 기본 설정, 첨부 사진 메타데이터, 문서 추출 텍스트만 복제합니다.
     * 복제된 문서는 원본 삭제 영향을 격리하기 위해 {@code storage_key}를 비우고, 과거 희망 배포일은 오늘+7일로 보정합니다.
     */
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

        String srcMotionSpecJson = src.motionSpecJson() == null || src.motionSpecJson().isBlank()
                ? "{}" : src.motionSpecJson();
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO content_requests ("
                            + "title, dept, requester_id, requester_name, purpose, duration_sec, "
                            + "resolution, aspect_ratio, bgm_preset, script_mode, script_text, "
                            + "tts_voice, subtitle_style, show_ai_watermark, desired_publish_date, "
                            + "status, current_version, total_cost_usd, thumb_color, thumb_image_url, "
                            + "clarify_answers_json, selected_facts_json, tvcf_template, motion_spec_json, video_model"
                            + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'DRAFT', 1, 0.0000, ?, ?, ?::jsonb, ?::jsonb, ?, ?::jsonb, ?)",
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
            ps.setString(20, src.tvcfTemplate().getCode());
            ps.setString(21, srcMotionSpecJson);
            ps.setString(22, src.videoModel());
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

    /**
     * v5.0 1클릭 학과 시리즈 복제("이 컨셉으로 다른 학과 버전 만들기").
     *
     * <p>우수 영상(본인 요청 또는 승인·배포 완료된 전사 템플릿)의 검증된 스튜디오 스타일
     * ({@code tvcfTemplate}, {@code motionSpec}, {@code subtitleStyle}, {@code bgmPreset}, {@code aspectRatio},
     * {@code durationSec}, {@code ttsVoice})을 그대로 계승하고, 대상 학과의 공식 DSLR 사진과
     * 학과 스토리텔링 DNA({@code CnsuDepartmentDnaCatalog})로 새 초안을 즉시 구성합니다.
     * 타인의 비공개 업로드 사진·문서는 절대 복사하지 않습니다.</p>
     */
    @Transactional
    public ContentRequestResponseDto cloneForDepartment(
            Long actorId,
            Long requestId,
            CloneDepartmentRequestDto dto
    ) {
        User actor = loadActiveUser(actorId);
        requireCreatorRole(actor);
        RequestRow src = loadRequestRowForUpdate(requestId);
        boolean isOwnerOrReviewerOrAdmin = actor.getRole() == UserRole.ADMIN
                || actor.getId().equals(src.requesterId())
                || canViewAllRequests(actor);
        boolean isPublishedTemplate = src.status() == RequestStatus.PUBLISHED;
        if (!isOwnerOrReviewerOrAdmin && !isPublishedTemplate) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "본인이 작성한 영상 또는 공개 배포 완료된 우수 영상만 다른 학과 버전으로 복제할 수 있습니다.");
        }

        String targetDept = CampusMediaService.canonicalDepartmentName(dto.targetDept().trim());
        boolean autoSwapPhotos = dto.autoSwapOfficialPhotos() == null || dto.autoSwapOfficialPhotos();
        // v6.1 BOLA 차단: 타인 요청을 템플릿 복제할 때는 원본 제목·기획의도·대본을 절대 복사하지 않고 대상 학과 DNA로 강제 전환
        boolean autoAdaptScript = !isOwnerOrReviewerOrAdmin
                || dto.autoAdaptScript() == null
                || dto.autoAdaptScript();

        DepartmentDnaResponseDto dna = campusMediaService.getDepartmentDna(targetDept);
        String newTitle;
        String newPurpose;
        String newScript;
        if (autoAdaptScript) {
            newTitle = truncate(dna.suggestedTitle(), 160);
            newPurpose = truncate(dna.suggestedPurpose(), 2000);
            newScript = truncate(dna.suggestedScript(), 2000);
        } else {
            String replacedTitle = src.dept() != null && !src.dept().isBlank() && src.title().contains(src.dept())
                    ? src.title().replace(src.dept(), targetDept)
                    : targetDept + " — " + src.title();
            newTitle = truncate(replacedTitle, 160);
            newPurpose = src.purpose();
            newScript = src.scriptText();
        }

        // 원본 motionSpec에서 색보정·1080p·SFX·Foley 스타일만 계승하고 이전 학과의 beats/endingCard는 새 학과로 초기화
        Map<String, Object> inheritedStyle = new LinkedHashMap<>();
        Map<String, Object> srcSpec = tvcfMotionOrchestratorService.parseMotionSpecJson(src.motionSpecJson());
        for (String styleKey : List.of("colorLook", "upscaleTo1080p", "sfxEnabled", "foleyEnabled", "accentColor")) {
            if (srcSpec.containsKey(styleKey)) {
                inheritedStyle.put(styleKey, srcSpec.get(styleKey));
            }
        }
        String newMotionSpecJson = inheritedStyle.isEmpty() ? "{}" : toJson(inheritedStyle);

        List<CampusMediaAssetDto> recommendedPhotos = autoSwapPhotos
                ? campusMediaService.recommendForDepartment(targetDept, 4).items()
                : List.of();
        String newThumbUrl = recommendedPhotos.isEmpty() ? null : recommendedPhotos.get(0).imageUrl();

        SystemPolicyDto policy = policyService.get();
        LocalDate today = LocalDate.now(KST);
        LocalDate safeDate = src.desiredPublishDate().isBefore(today)
                ? today.plusDays(7)
                : src.desiredPublishDate();

        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO content_requests ("
                            + "title, dept, requester_id, requester_name, purpose, duration_sec, "
                            + "resolution, aspect_ratio, bgm_preset, script_mode, script_text, "
                            + "tts_voice, subtitle_style, show_ai_watermark, desired_publish_date, "
                            + "status, current_version, total_cost_usd, thumb_color, thumb_image_url, "
                            + "clarify_answers_json, selected_facts_json, tvcf_template, motion_spec_json, video_model"
                            + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'DRAFT', 1, 0.0000, ?, ?, '{}'::jsonb, '[]'::jsonb, ?, ?::jsonb, ?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, newTitle);
            ps.setString(2, targetDept);
            ps.setLong(3, actor.getId());
            ps.setString(4, actor.getName());
            ps.setString(5, newPurpose);
            ps.setShort(6, (short) src.durationSec());
            ps.setString(7, src.resolution().getCode());
            ps.setString(8, src.aspectRatio().getCode());
            ps.setString(9, src.bgmPreset().getCode());
            ps.setString(10, src.scriptMode().name());
            ps.setString(11, newScript);
            ps.setString(12, src.ttsVoice());
            ps.setString(13, src.subtitleStyle().toDbColumnCode());
            ps.setBoolean(14, policy.enforceAiWatermark() || src.showAiWatermark());
            ps.setDate(15, Date.valueOf(safeDate));
            ps.setString(16, src.thumbColor());
            ps.setString(17, newThumbUrl);
            ps.setString(18, src.tvcfTemplate().getCode());
            ps.setString(19, newMotionSpecJson);
            ps.setString(20, src.videoModel());
            return ps;
        }, keyHolder);

        Long newId = extractGeneratedId(keyHolder);
        int sort = 0;
        for (CampusMediaAssetDto photo : recommendedPhotos) {
            String newPhotoId = "ph-" + newId + "-" + UUID.randomUUID().toString().substring(0, 8);
            String sceneTag = (photo.sceneTag() == null || photo.sceneTag().isBlank()) ? "CLASSROOM_LAB" : photo.sceneTag();
            jdbcTemplate.update(
                    "INSERT INTO request_assets (id, request_id, name, color, storage_key, image_url, mime_type, size_bytes, role, scene_tag, description, sort_order) "
                            + "VALUES (?, ?, ?, ?, NULL, ?, 'image/jpeg', 0, ?, ?, ?, ?)",
                    newPhotoId, newId,
                    truncate(photo.title() == null || photo.title().isBlank() ? targetDept + " 공식 사진.jpg" : photo.title() + ".jpg", 120),
                    "#1B365D",
                    photo.imageUrl(),
                    PhotoRole.I2V_REF.name(),
                    sceneTag,
                    truncate(photo.description() == null ? "" : photo.description(), 240),
                    sort++);
        }

        initializeSteps(newId, RequestStatus.DRAFT);
        auditLogService.record(actor.getId(), actor.getName(), "학과 시리즈 복제",
                "#" + src.id() + " (" + src.dept() + ") → #" + newId + " (" + targetDept + ")");
        return hydrateOne(loadRequestRow(newId));
    }

    /**
     * 선택한 영상 요청 여러 건을 일괄 삭제하고, 다른 요청에서 더 이상 참조하지 않는 관련 물리 파일(문서·사진·영상·썸네일·클린 마스터·SRT·TTS)을 커밋 후 안전 정리합니다.
     *
     * <p>안전 규칙:
     * <ul>
     *   <li>요청 ID를 오름차순 정렬 후 {@code FOR UPDATE}로 잠가 다건 삭제 간 데드락을 방지합니다.</li>
     *   <li>실행 중·배포 보호 상태({@code NON_DELETABLE_STATUSES})는 관리자도 삭제할 수 없습니다.</li>
     *   <li>비관리자는 본인 요청 중 {@code DRAFT/PROPOSAL_READY/CANCELED} 상태이면서 영상/검수/컷 이력 및 비용이 전혀 없는 경우에만 삭제 가능합니다(비용 기록 은폐 차단).</li>
     * </ul>
     */
    @Transactional
    public void bulkDelete(Long actorId, BulkDeleteRequestDto dto) {
        User actor = loadActiveUser(actorId);
        requireCreatorRole(actor);

        // 데드락 방지를 위해 ID를 중복 제거·오름차순 정렬한 순서대로 행 잠금 획득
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
            // 생성·검수 이력이나 AI 과금이 발생한 요청은 감사 추적 보존을 위해 관리자만 삭제 허용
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

        // DB CASCADE 삭제 전 연관된 모든 물리 스토리지 키(문서·사진·완성MP4·썸네일·클린마스터·컷클립·연속원본·SRT·TTS) 수집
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
            // v6.1 디스크 누수 차단: RVM 인물 분리 매트(-matte.mp4)도 함께 정리 대상에 포함
            candidateFiles.addAll(jdbcTemplate.queryForList(
                    "SELECT matte_video_key FROM video_versions WHERE request_id = ? AND matte_video_key IS NOT NULL",
                    String.class, id));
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
            // 버전 덮어쓰기 등으로 분리된 content_requests.thumb_image_url(videos/*.jpg)도 일괄 삭제 대상에 포함
            List<String> reqThumbs = jdbcTemplate.queryForList(
                    "SELECT thumb_image_url FROM content_requests WHERE id = ? AND thumb_image_url LIKE '/api/v1/files/videos/%'",
                    String.class, id);
            for (String thumbUrl : reqThumbs) {
                String cleanUrl = MediaUrlSigner.stripSignatureQuery(thumbUrl);
                if (cleanUrl != null && cleanUrl.startsWith("/api/v1/files/")) {
                    candidateFiles.add(cleanUrl.substring("/api/v1/files/".length()));
                }
            }
            Set<Integer> versionsToClean = new LinkedHashSet<>(jdbcTemplate.queryForList(
                    "SELECT version FROM video_versions WHERE request_id = ?", Integer.class, id));
            versionsToClean.addAll(jdbcTemplate.queryForList(
                    "SELECT DISTINCT target_version FROM pipeline_jobs WHERE request_id = ?", Integer.class, id));
            for (Integer ver : versionsToClean) {
                candidateFiles.add("videos/req-" + id + "-v" + ver + ".srt");
                candidateFiles.add("videos/req-" + id + "-v" + ver + "-tts.mp3");
                candidateFiles.add("bgm/req-" + id + "-v" + ver + ".wav");
            }
            // v6.1 디스크 누수 차단: v6.0 버전 무관 캐시 BGM WAV(bgm/req-{id}-*.wav) 일괄 수집
            try {
                Path bgmDir = storageService.rootDirectory().resolve("bgm");
                if (java.nio.file.Files.isDirectory(bgmDir)) {
                    String prefix = "req-" + id + "-";
                    try (var stream = java.nio.file.Files.list(bgmDir)) {
                        stream.filter(java.nio.file.Files::isRegularFile)
                                .map(p -> p.getFileName().toString())
                                .filter(name -> name.startsWith(prefix) && name.endsWith(".wav"))
                                .forEach(name -> candidateFiles.add("bgm/" + name));
                    }
                }
            } catch (Exception ignored) {
                // 스토리지 미초기화 환경에서는 기존 키 목록만 정리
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

        // 복제본 등 타 요청에서 공유 중인 파일은 보호하고 완전히 미참조된 키만 커밋 후 물리 삭제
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

    /**
     * 아직 워커가 집어 가지 않은 대기열({@code QUEUED}) 요청을 취소합니다.
     *
     * <p>최초 제작(v1) 대기 취소면 {@code CANCELED}로 전환하지만, 이미 완성된 이전 버전(v1 등)이 있는
     * v2+ 재생성 대기 취소면 직전 완료 버전의 상태({@code REJECTED} 또는 {@code REVIEW_PENDING})·해상도·단계 상태를
     * 복원하고 상위 버전의 잔존 클립·원본 추적 키를 정리합니다.
     */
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

        // 워커와 경합 시 status = 'QUEUED' 조건부 UPDATE로 이미 RUNNING에 진입한 잡의 오취소를 방지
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
    // 5. S03 참고 문서 업로드 · 삭제
    // =========================================================================

    /**
     * 참고 문서 업로드 (3단계 트랜잭션 분리 — v2.24):
     * 1단계(읽기 TX) 권한·첨부 상한(최대 3건) 사전 검증 → 2단계(TX 밖) PDF/DOCX/HWPX 파싱·디스크 저장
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
                // 쓰기 트랜잭션이 예외·롤백으로 끝나면 2단계에서 디스크에 저장한 파일이 고아로 남지 않도록 회수 등록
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

    /**
     * 요청에 첨부된 참고 문서 1건을 삭제하고, 타 요청에서 참조하지 않는 원본 파일은 커밋 후 물리 삭제합니다.
     */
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
    // 6. S03 Step 2~3 AI 보충 질문(10항목 코치) · 3안 시안 생성
    // =========================================================================

    /**
     * S03 Step 2 10항목 AI 프롬프트 보완 코치를 실행해 누락 슬롯 질문 또는 자동 보완 결과를 반환합니다.
     *
     * <p>1단계 짧은 트랜잭션에서 첨부 문서의 팩트·본문 텍스트와(전달된 경우) 사진 메타를 동기화·로드한 뒤
     * 즉시 커밋하고, 2단계 트랜잭션 밖에서 {@link ScriptPlannerAdapter#buildClarifyQuestions}를 호출해
     * 로컬 GPU LLM(Ollama) 추론 중 DB 커넥션을 점유하지 않도록 보장합니다.
     */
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

    /** 1단계 트랜잭션에서 추출해 2단계 LLM 코치 호출로 넘기는 불변 컨텍스트 */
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

    /**
     * S03 Step 3 AI 3안 시안(A/B/C) 생성 진입점.
     *
     * <p>동일 요청에 대한 중복 클릭·동시 요청으로 LLM 과금이 두 번 발생하는 것을 막기 위해
     * JVM 인플라이트 집합({@code activeProposalRequests})으로 즉시 409 차단한 뒤 내부 3단계 흐름으로 위임합니다.
     */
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

    /**
     * AI 3안 시안 생성 3단계 트랜잭션 분리 구현:
     * <ol>
     *   <li><b>1단계(짧은 TX)</b>: 권한·편집 가능 상태·수동 대본 길이 상한·락 없는 사전 예산 검증({@code precheckBudgetDelta}) 및(사진 전달 시) 사진 동기화</li>
     *   <li><b>2단계(TX 밖)</b>: {@link ScriptPlannerAdapter#generateProposals} 호출 — 외부/로컬 LLM 응답 대기 중 DB 커넥션·행 락 점유 0ms</li>
     *   <li><b>3단계(짧은 쓰기 TX)</b>: {@code FOR UPDATE} + {@code updatedAt} 낙관적 충돌 감지({@code VERSION_CONFLICT}) +
     *       {@code system_policies(1) FOR UPDATE} 최종 예산 검증 + 시안 저장 + 상태 {@code PROPOSAL_READY} + {@code ai_cost_ledger} 과금 원장 기록</li>
     * </ol>
     */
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
    // 7. S03 Step 3 시안 편집 · 최종 시안 확정 및 잡 등록
    // =========================================================================

    /**
     * 생성된 특정 시안(A/B/C안)의 컷별 한국어 나레이션, 영문 비주얼 프롬프트, 매핑 사진을 수정합니다.
     *
     * <p>전달된 {@code photoId}가 현재 요청의 {@code request_assets}에 실제로 존재할 때만 연결하며,
     * 사진을 해제할 때 기존 내장 샘플 이미지({@code /samples/%})는 유지하고 사용자 업로드 사진 참조만 비웁니다.
     * 영문 프롬프트는 {@link #enforceVisualPromptSafety}로 화면비율·교복/문자/워터마크 금지 규칙을 재적용합니다.
     */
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

        // 현재 요청이 소유한 첨부 사진(id -> 공개/서명 전 URL) 맵을 구성해 타 요청 사진 ID 주입을 차단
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
            String normalizedSpeaker = normalizeProposalSpeaker(scene.speaker());
            String normalizedSpeakerLabel = normalizedSpeaker == null
                    ? null
                    : ("NARRATOR".equals(normalizedSpeaker)
                            ? ""
                            : (scene.speakerLabel() != null && !scene.speakerLabel().isBlank()
                                    ? truncate(scene.speakerLabel().trim(), 32)
                                    : ("B".equals(normalizedSpeaker) ? "선배" : "진행자")));
            int updated;
            if (syncedImageUrl != null) {
                updated = jdbcTemplate.update(
                        "UPDATE proposal_scenes SET narration_ko = ?, "
                                + "visual_prompt_en = COALESCE(CAST(? AS text), visual_prompt_en), "
                                + "photo_id = ?, image_url = ? "
                                + "WHERE proposal_id = ? AND scene_no = ?",
                        scene.narrationKo().trim(), safeVisualPrompt, safePhotoId, syncedImageUrl,
                        proposalId, scene.sceneNo());
            } else if (scene.photoId() != null && !scene.photoId().isBlank()) {
                // v7.2: 클라이언트가 구/임시 photoId를 보냈더라도 기존에 유효하게 매핑된 실사 학교 사진 참조가 있으면 덮어쓰지 않고 보존!
                updated = jdbcTemplate.update(
                        "UPDATE proposal_scenes SET narration_ko = ?, "
                                + "visual_prompt_en = COALESCE(CAST(? AS text), visual_prompt_en) "
                                + "WHERE proposal_id = ? AND scene_no = ?",
                        scene.narrationKo().trim(), safeVisualPrompt,
                        proposalId, scene.sceneNo());
            } else {
                // 사진 매핑 명시 해제(photoId=null) 시: 원래 내장 캠퍼스 샘플(/samples/...)이었던 컷만 보존하고 사용자 업로드 사진 URL은 초기화
                updated = jdbcTemplate.update(
                        "UPDATE proposal_scenes SET narration_ko = ?, "
                                + "visual_prompt_en = COALESCE(CAST(? AS text), visual_prompt_en), "
                                + "photo_id = ?, "
                                + "image_url = CASE WHEN photo_id IS NULL AND image_url LIKE '/samples/%' THEN image_url ELSE NULL END "
                                + "WHERE proposal_id = ? AND scene_no = ?",
                        scene.narrationKo().trim(), safeVisualPrompt, safePhotoId,
                        proposalId, scene.sceneNo());
            }
            if (updated > 0 && normalizedSpeaker != null) {
                jdbcTemplate.update(
                        "UPDATE proposal_scenes SET speaker = ?, speaker_label = ? "
                                + "WHERE proposal_id = ? AND scene_no = ?",
                        normalizedSpeaker,
                        normalizedSpeakerLabel.isEmpty() ? null : normalizedSpeakerLabel,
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

    /**
     * v6.0 Step 3 결제 전 $0 Pre-Flight 수험생·공모전 심사위원 스토리 사전 진단:
     * 유료 Kling 크레딧을 쓰기 전에 선택 시안의 5대 공모전 항목(훅·스토리·시각액션·입학매력·대학정체성)과
     * L-Cut 몰입 비율·의상 잠금·브로슈어 감점 경고를 즉시 진단합니다 (트랜잭션 밖 LLM 호출 → DB 락 0ms).
     */
    public ProposalAppealAuditResponseDto auditProposalAppeal(
            Long actorId,
            Long requestId,
            String proposalId
    ) {
        if (!activeProposalAiRequests.add(requestId)) {
            throw new ApiException(HttpStatus.CONFLICT, "PROPOSAL_AI_IN_PROGRESS",
                    "해당 요청의 AI 사전 심사 또는 스토리 강화가 이미 진행 중입니다. 잠시 후 다시 시도해 주세요.");
        }
        try {
            TransactionTemplate readTx = new TransactionTemplate(transactionManager);
            readTx.setReadOnly(true);
            record AuditCtx(RequestRow row, ProposalVariantDto proposal) {}
            AuditCtx ctx = readTx.execute(status -> {
                User actor = loadActiveUser(actorId);
                requireCreatorRole(actor);
                RequestRow row = loadRequestRow(requestId);
                enforceCanView(actor, row);
                ProposalVariantDto proposal = loadProposals(requestId).stream()
                        .filter(p -> p.id().equals(proposalId))
                        .findFirst()
                        .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "PROPOSAL_NOT_FOUND",
                                "시안을 찾을 수 없습니다."));
                return new AuditCtx(row, proposal);
            });

            VisualFrameQaService.PreFlightProposalAudit audit = visualFrameQaService.evaluateProposalPreFlight(
                    ctx.row().dept(), ctx.row().title(), ctx.row().durationSec(), ctx.proposal().scenes());
            return toProposalAuditDto(proposalId, audit);
        } finally {
            activeProposalAiRequests.remove(requestId);
        }
    }

    /**
     * v6.0 Step 3 결제 전 $0 1클릭 대상급 스토리 자동 강화:
     * Pre-Flight 심사 피드백과 학과 스토리텔링 DNA를 반영해 안내문·정면 낭독 시안을
     * 0초 공감 훅 + 중반 L-Cut 몰입 액션 + 잠금 무지 의상 시안으로 업그레이드하고,
     * DB에 즉시 저장한 뒤 강화 전/후 점수 변화를 함께 반환합니다.
     */
    public ProposalStoryBoostResponseDto boostProposalStory(
            Long actorId,
            Long requestId,
            String proposalId
    ) {
        if (!activeProposalAiRequests.add(requestId)) {
            throw new ApiException(HttpStatus.CONFLICT, "PROPOSAL_AI_IN_PROGRESS",
                    "해당 요청의 AI 사전 심사 또는 스토리 강화가 이미 진행 중입니다. 잠시 후 다시 시도해 주세요.");
        }
        try {
            return executeBoostProposalStory(actorId, requestId, proposalId);
        } finally {
            activeProposalAiRequests.remove(requestId);
        }
    }

    private ProposalStoryBoostResponseDto executeBoostProposalStory(
            Long actorId,
            Long requestId,
            String proposalId
    ) {
        TransactionTemplate readTx = new TransactionTemplate(transactionManager);
        readTx.setReadOnly(true);
        record BoostCtx(
                RequestRow row,
                ProposalVariantDto proposal,
                List<String> selectedFacts,
                Map<String, List<String>> clarifyAnswers,
                List<ScriptPlannerAdapter.PhotoContext> photos
        ) {}
        BoostCtx ctx = readTx.execute(status -> {
            User actor = loadActiveUser(actorId);
            requireCreatorRole(actor);
            RequestRow row = loadRequestRow(requestId);
            enforceCanEdit(actor, row);
            ProposalVariantDto proposal = loadProposals(requestId).stream()
                    .filter(p -> p.id().equals(proposalId))
                    .findFirst()
                    .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "PROPOSAL_NOT_FOUND",
                            "시안을 찾을 수 없습니다."));
            List<String> facts = parseStringList(row.selectedFactsJson());
            Map<String, List<String>> clarify = parseClarifyAnswers(row.clarifyAnswersJson());
            List<ScriptPlannerAdapter.PhotoContext> photos = toPhotoContexts(loadPhotos(requestId));
            return new BoostCtx(row, proposal, facts, clarify, photos);
        });

        // 1) 강화 전 사전 진단 ($0)
        VisualFrameQaService.PreFlightProposalAudit beforeAudit = visualFrameQaService.evaluateProposalPreFlight(
                ctx.row().dept(), ctx.row().title(), ctx.row().durationSec(), ctx.proposal().scenes());

        // 2) 트랜잭션 밖 $0 LLM 대상급 스토리 자동 리라이트 + v7.4 단조 비퇴보(Monotonic Non-Regression) 가드:
        //    강화 결과 점수가 강화 전보다 낮아지면 1회 자동 재강화를 시도하고, 끝내 기존 시안보다 낮으면 기존 고득점 시안을 보존합니다!
        List<ProposalSceneDto> bestScenes = ctx.proposal().scenes();
        VisualFrameQaService.PreFlightProposalAudit bestAudit = beforeAudit;
        boolean acceptedBoost = false;

        VisualFrameQaService.PreFlightProposalAudit refAudit = beforeAudit;
        List<ProposalSceneDto> refScenes = ctx.proposal().scenes();
        for (int attempt = 1; attempt <= 2; attempt++) {
            List<ProposalSceneDto> candidateScenes = scriptPlannerAdapter.boostProposalStory(
                    new ScriptPlannerAdapter.StoryBoostCommand(
                            requestId,
                            ctx.row().title(),
                            ctx.row().dept(),
                            ctx.row().purpose(),
                            ctx.row().durationSec(),
                            ctx.row().aspectRatio(),
                            ctx.proposal().code().name(),
                            refScenes,
                            ctx.selectedFacts(),
                            ctx.clarifyAnswers(),
                            ctx.photos(),
                            refAudit.appealScore(),
                            refAudit.teenReaction(),
                            refAudit.topImprovements()
                    ));
            VisualFrameQaService.PreFlightProposalAudit candidateAudit = visualFrameQaService.evaluateProposalPreFlight(
                    ctx.row().dept(), ctx.row().title(), ctx.row().durationSec(), candidateScenes);
            if (candidateAudit.appealScore() > bestAudit.appealScore()
                    || (attempt == 1 && candidateAudit.appealScore() == bestAudit.appealScore())) {
                bestScenes = candidateScenes;
                bestAudit = candidateAudit;
                acceptedBoost = true;
            }
            if (bestAudit.appealScore() >= Math.max(beforeAudit.appealScore() + 3, 82)) {
                break;
            }
            refAudit = candidateAudit;
            refScenes = candidateScenes;
        }

        if (!acceptedBoost) {
            // 기존 시안이 이미 더 높은 점수이므로 원안을 보존해 점수 하락 원천 차단
            return new ProposalStoryBoostResponseDto(
                    ctx.proposal(),
                    toProposalAuditDto(proposalId, beforeAudit),
                    toProposalAuditDto(proposalId, beforeAudit)
            );
        }

        final List<ProposalSceneDto> boostedScenes = bestScenes;
        final VisualFrameQaService.PreFlightProposalAudit afterAudit = bestAudit;

        // 3) 짧은 쓰기 TX로 강화된 컷 대본·영문 연출·L-Cut·사진 매칭 영속화 (낙관적 버전 확인 + 서명 쿼리 제거)
        TransactionTemplate writeTx = new TransactionTemplate(transactionManager);
        ProposalVariantDto savedProposal = writeTx.execute(status -> {
            User actor = loadActiveUser(actorId);
            requireCreatorRole(actor);
            RequestRow locked = loadRequestRowForUpdate(requestId);
            enforceCanEdit(actor, locked);
            if (ctx.row().updatedAt() != null && locked.updatedAt() != null
                    && !ctx.row().updatedAt().equals(locked.updatedAt())) {
                throw new ApiException(HttpStatus.CONFLICT, "VERSION_CONFLICT",
                        "스토리 강화 도중 요청 내용이 변경되었습니다. 최신 시안을 확인한 뒤 다시 시도해 주세요.");
            }

            Map<String, String> photoUrlById = new HashMap<>();
            jdbcTemplate.query(
                    "SELECT id, image_url, storage_key FROM request_assets WHERE request_id = ?",
                    rs -> {
                        String imgUrl = MediaUrlSigner.stripSignatureQuery(rs.getString("image_url"));
                        String storageKey = rs.getString("storage_key");
                        String resolved = (imgUrl != null && !imgUrl.isBlank())
                                ? imgUrl
                                : (storageKey != null && !storageKey.isBlank()
                                        ? "/api/v1/files/" + storageKey.replaceFirst("^/+", "")
                                        : null);
                        photoUrlById.put(rs.getString("id"), resolved);
                    },
                    requestId);

            for (ProposalSceneDto sc : boostedScenes) {
                String safePhotoId = sc.photoId() != null && photoUrlById.containsKey(sc.photoId())
                        ? sc.photoId() : null;
                String rawFallbackUrl = MediaUrlSigner.stripSignatureQuery(sc.imageUrl());
                String safeFallbackUrl = isSafeImageUrl(rawFallbackUrl) ? rawFallbackUrl : null;
                String syncedUrl = safePhotoId == null ? safeFallbackUrl : photoUrlById.get(safePhotoId);
                String safeVisual = (sc.visualPromptEn() == null || sc.visualPromptEn().isBlank())
                        ? null : enforceVisualPromptSafety(sc.visualPromptEn(), locked.aspectRatio());
                String normSpk = normalizeProposalSpeaker(sc.speaker());
                String safeLabel = (sc.label() == null || sc.label().isBlank()) ? "장면 " + sc.sceneNo() : truncate(sc.label().trim(), 48);
                jdbcTemplate.update(
                        "UPDATE proposal_scenes SET label = ?, narration_ko = ?, "
                                + "visual_prompt_en = COALESCE(CAST(? AS text), visual_prompt_en), "
                                + "photo_id = COALESCE(CAST(? AS text), photo_id), "
                                + "image_url = COALESCE(CAST(? AS text), image_url), "
                                + "speaker = COALESCE(CAST(? AS text), speaker), speaker_label = ? "
                                + "WHERE proposal_id = ? AND scene_no = ?",
                        safeLabel,
                        sc.narrationKo() == null ? "" : sc.narrationKo().trim(),
                        safeVisual,
                        safePhotoId,
                        syncedUrl,
                        normSpk,
                        (normSpk == null || "NARRATOR".equals(normSpk)) ? null : sc.speakerLabel(),
                        proposalId,
                        sc.sceneNo());
            }
            jdbcTemplate.update("UPDATE content_requests SET updated_at = NOW() WHERE id = ?", requestId);
            auditLogService.record(actor.getId(), actor.getName(), "AI 스토리 사전 강화 ($0)",
                    "#" + requestId + " " + ctx.proposal().code() + "안 ("
                            + beforeAudit.appealScore() + "점 → " + afterAudit.appealScore() + "점 강화 적용)");
            return loadProposals(requestId).stream()
                    .filter(p -> p.id().equals(proposalId))
                    .findFirst()
                    .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "PROPOSAL_NOT_FOUND",
                            "시안을 찾을 수 없습니다."));
        });

        // 4) 강화 전/후 검증 점수 비교 반환
        return new ProposalStoryBoostResponseDto(
                savedProposal,
                toProposalAuditDto(proposalId, beforeAudit),
                toProposalAuditDto(proposalId, afterAudit)
        );
    }

    private static ProposalAppealAuditResponseDto toProposalAuditDto(
            String proposalId,
            VisualFrameQaService.PreFlightProposalAudit a
    ) {
        return new ProposalAppealAuditResponseDto(
                proposalId, a.model(), a.appealScore(), a.grade(),
                a.hookPower(), a.storyEmotion(), a.visualAction(), a.enrollDesire(), a.schoolIdentity(),
                a.lcutActionCount(), a.totalSceneCount(), a.wardrobeLocked(),
                a.brochureWarnings(), a.teenReaction(), a.judgeVerdict(), a.topImprovements()
        );
    }

    /**
     * 3안 중 최종 시안 1개를 확정하고 전체 제작 파이프라인 잡({@code FULL})을 대기열({@code QUEUED})에 등록합니다.
     *
     * <p>실행 중인 중복 잡 부재, 시안 컷 수와 영상 길이 일치, 요청당·월간 예산 직렬화 검증을 모두 통과해야
     * 큐에 진입하며, 확정 단계에서 해상도·화면비율·BGM을 최종 조정할 수 있습니다.
     */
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
        String requestedVideoModel = dto != null ? AiPipelineProperties.KlingProperties.normalizeRequestedModel(dto.videoModel()) : null;
        String videoModel = requestedVideoModel != null ? requestedVideoModel : row.videoModel();

        SystemPolicyDto policy = policyService.get();
        enforceBudgetBeforeEnqueue(row.totalCostUsd(), resolution, videoModel, row.durationSec(), policy);

        int targetVersion = (row.status() == RequestStatus.REJECTED || hasExistingVideoVersion(requestId, row.currentVersion()))
                ? row.currentVersion() + 1
                : row.currentVersion();

        jdbcTemplate.update(
                "UPDATE content_requests SET selected_proposal_id = ?, resolution = ?, aspect_ratio = ?, "
                        + "bgm_preset = ?, video_model = ?, status = 'QUEUED', current_version = ?, updated_at = NOW() WHERE id = ?",
                proposalId, resolution.getCode(), aspectRatio.getCode(), bgmPreset.getCode(), videoModel, targetVersion, requestId);
        if (aspectRatio != row.aspectRatio()) {
            resyncProposalSceneAspectRatio(requestId, aspectRatio);
        }

        initializeSteps(requestId, RequestStatus.QUEUED);
        enqueuePipelineJob(requestId, targetVersion, "FULL", null, List.of(), resolution);

        auditLogService.record(actor.getId(), actor.getName(), "시안 확정 · 제작 대기 등록",
                "#" + requestId + " v" + targetVersion + " " + row.title() + " (" + resolution.getCode() + ")");
        return hydrateOne(loadRequestRow(requestId));
    }

    /**
     * 제작 대기 등록 전, 선택(또는 첫 번째) 시안의 컷 수가 요청 길이({@code durationSec / 5}컷)를 충족하는지 검증합니다.
     *
     * <p>영상 길이를 늘린 뒤 시안을 재생성하지 않고 구 시안으로 큐에 진입해 컷 수·비용이 어긋나는 문제를 차단합니다.
     */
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

    /**
     * 화면비율(16:9 ↔ 9:16) 변경 시 해당 요청의 모든 시안 컷 영문 프롬프트 내 비율 표현을 새 비율로 동기화합니다.
     */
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
    // 8. S05 진행 현황 조회 · 실패 단계 수동 재시도
    // =========================================================================

    /**
     * S05 진행 현황 화면의 폴링 요청에 응답해 현재 상태·누적 비용·버전·5단계 진행 내역을 반환합니다.
     */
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

    /**
     * {@code FAILED} 상태의 요청을 실패한 파이프라인 단계부터 수동 재시도 큐에 재등록합니다(재시도 권한 필요).
     *
     * <p>핵심 보존·과금 로직:
     * <ul>
     *   <li>직전 비취소 잡의 {@code job_type(FULL / PARTIAL_REGEN / SUBTITLE_ONLY)}, {@code target_step},
     *       {@code target_scene_nos_json}, {@code resolution}을 승계하여 재시도 시 원래 작업 의도가 훼손되지 않도록 보장합니다.</li>
     *   <li>현재 버전에서 동일 해상도·화면비율로 이미 {@code DONE} 처리·과금된 컷(및 부분 재생성 시 재사용 가능한 직전 버전 컷)은
     *       예상 재시도 비용 계산에서 제외해 이중 예산 차단을 방지합니다.</li>
     *   <li>실패 단계({@code retryTargetStep})부터 마지막 단계까지만 {@code PENDING}으로 리셋해 이전 성공 단계 결과를 재사용합니다.</li>
     * </ul>
     */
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

        PipelineStep retryTargetStep;
        if ("SUBTITLE_ONLY".equals(retryJobType)) {
            retryTargetStep = (failedStep == PipelineStep.COMPOSE) ? PipelineStep.COMPOSE : PipelineStep.SUBTITLE;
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
            if ("PARTIAL_REGEN".equals(retryJobType) && !retrySceneNos.isEmpty()) {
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
            BigDecimal ratePerSec = aiProperties.getKling().ratePerSecUsd(retryRes, row.videoModel());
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
    // 9. S06 검수실: $0 자막 교정/재합성 · 승인/반려 · 부분/연속 재생성 · MP4 다운로드
    // =========================================================================

    /**
     * 검수실 $0 자막 교정 · 음성 싱크 자동 정렬 · FFmpeg 클린 마스터 재합성 (QA10 P1-3, P1-4):
     * <ul>
     *   <li><b>진입 직렬화</b>: 고정 크기 256-스트라이프 락으로 동일 요청의 동시 자막 재합성 경합을 방지하면서 무제한 락 맵 OOM DoS를 차단합니다.</li>
     *   <li><b>1단계(짧은 TX)</b>: 권한·{@code REVIEW_PENDING} 상태·최신 버전·화자명({@code normalizeSpeaker})/서식 태그 제외 1~60자/타임코드 검증 후 기존 비디오·원본 음성 키 확보</li>
     *   <li><b>2단계(TX 밖)</b>: 요청 시 음성 싱크 자동 정렬($0) + 클린 마스터({@code -raw.mp4}) 기반 FFmpeg 자막·공식 엔딩카드 재합성(DB 락 미점유)</li>
     *   <li><b>3단계(짧은 쓰기 TX)</b>: {@code FOR UPDATE} 후 상태·버전·{@code existingVideoKey} 낙관적 충돌({@code SUBTITLE_CONFLICT}) 재검증 →
     *       신규 {@code video_url}·{@code cues_json}·내부 메타 원자 반영(실패 시 신규 합성 파일 즉시 정리, 커밋 후 대표 SRT 갱신 및 구 파일 정리)</li>
     * </ul>
     */
    /**
     * S06 검수실 $0 TVCF 모션그래픽·자막·SFX 즉시 재합성 (Step 2).
     *
     * <p>Kling AI를 재호출하지 않고 클린 마스터({@code -raw.mp4}) + 캐시된 RVM 인물 매트({@code -matte.mp4})에
     * Remotion 키네틱 타이포·9종 ASS 자막·방송 SFX·엔딩카드만 약 10~15초 만에 재합성합니다.</p>
     */
    public ContentRequestResponseDto recomposeMotion(
            Long actorId,
            Long requestId,
            int version,
            RecomposeMotionRequestDto dto
    ) {
        Object lock = subtitleEditLockStripes[Math.floorMod(Long.hashCode(requestId), SUBTITLE_LOCK_STRIPES)];
        synchronized (lock) {
            return recomposeMotionLocked(actorId, requestId, version, dto);
        }
    }

    private ContentRequestResponseDto recomposeMotionLocked(
            Long actorId,
            Long requestId,
            int version,
            RecomposeMotionRequestDto dto
    ) {
        TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
        record MotionPrecheck(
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
                String existingMatteKey,
                String sourceAudioKey,
                TvcfTemplateCode template,
                SubtitleStyleCode subtitleStyle,
                boolean includeEndingCard,
                boolean sfxEnabled,
                boolean refreshMatte,
                BgmPresetCode effectiveBgmPreset,
                boolean showWatermark,
                String watermarkText,
                Map<String, Object> mergedMotionSpec,
                Map<String, String> endingCardOverrides,
                List<SubtitleCueDto> cues,
                boolean cuesSupplied,
                boolean autoAlignRequested,
                boolean reRecordVoiceoverRequested,
                String targetTtsVoice
        ) {}

        MotionPrecheck pre = txTemplate.execute(status -> {
            User actor = loadActiveUser(actorId);
            RequestRow row = loadRequestRowForUpdate(requestId);
            enforceCanView(actor, row);
            requirePostProductionAccess(actor, row, false);
            List<Map<String, Object>> verRows = jdbcTemplate.queryForList(
                    "SELECT video_s3_key, matte_video_key, cues_json::text AS cues_json, motion_spec_json::text AS motion_spec_json "
                            + "FROM video_versions WHERE request_id = ? AND version = ?",
                    requestId, version);
            if (verRows.isEmpty()) {
                throw new ApiException(HttpStatus.NOT_FOUND, "VERSION_NOT_FOUND",
                        "해당 영상 버전(v" + version + ")을 찾을 수 없습니다.");
            }
            Map<String, Object> vr = verRows.get(0);
            String existingKey = (String) vr.get("video_s3_key");
            String existingMatte = (String) vr.get("matte_video_key");
            String existingVerSpecJson = (String) vr.get("motion_spec_json");
            String cuesRaw = (String) vr.get("cues_json");
            // v6.0.1: 멀티포맷(16:9 v1 + 9:16 v2) 공존 시 각 화면비의 최신 버전도 독립 $0 리마스터 허용!
            if (version != row.currentVersion()
                    && !isLatestVersionForItsAspect(requestId, version, existingVerSpecJson, row.aspectRatio())) {
                throw new ApiException(HttpStatus.CONFLICT, "STALE_VERSION",
                        "각 화면비의 최신 버전(v" + row.currentVersion() + " 등)에서만 무료 리마스터를 적용할 수 있습니다.");
            }
            boolean cuesSupplied = dto.cues() != null && !dto.cues().isEmpty();
            List<SubtitleCueDto> cues = cuesSupplied
                    ? validateAndNormalizeCues(dto.cues(), row.durationSec())
                    : parseCueList(cuesRaw);

            List<String> srcKeys = jdbcTemplate.queryForList(
                    "SELECT source_video_key FROM pipeline_jobs "
                            + "WHERE request_id = ? AND target_version = ? AND status = 'DONE' "
                            + "AND source_video_key IS NOT NULL AND source_video_key <> '' "
                            + "ORDER BY id DESC LIMIT 1",
                    String.class, requestId, version);
            String sourceAudioKey = srcKeys.isEmpty() ? null : srcKeys.get(0);

            TvcfTemplateCode targetTemplate = dto.tvcfTemplate() != null ? dto.tvcfTemplate() : row.tvcfTemplate();
            SubtitleStyleCode targetStyle = dto.subtitleStyle() != null ? dto.subtitleStyle() : row.subtitleStyle();
            boolean prevEnding = extractIncludeEndingCard(row.clarifyAnswersJson());
            boolean targetEnding = dto.includeEndingCard() != null ? dto.includeEndingCard() : prevEnding;
            // v5.0: 기존 persisted motionSpec + 버전 motionSpec + 신규 override를 깊게 병합해 색보정·1080p·비트·엔딩카드 손실 원천 차단!
            Map<String, Object> verOnlySpec = tvcfMotionOrchestratorService.parseMotionSpecJson(existingVerSpecJson);
            AspectRatioCode versionAspect = resolveVersionAspectRatio(verOnlySpec, row.aspectRatio());
            Map<String, Object> mergedSpec = mergeMotionSpec(
                    row.motionSpecJson(), existingVerSpecJson, dto.motionSpec(), dto.endingCard(), dto.foleyEnabled());
            mergedSpec.put("aspectRatio", versionAspect.getCode());
            // 템플릿이 바뀌었고 사용자가 커스텀 accentColor를 명시하지 않았으면 새 템플릿의 대표 악센트 컬러를 자연 반영
            if (dto.tvcfTemplate() != null && dto.tvcfTemplate() != row.tvcfTemplate()
                    && (dto.motionSpec() == null || !dto.motionSpec().containsKey("accentColor"))) {
                mergedSpec.remove("accentColor");
            }
            boolean sfxEnabled = dto.sfxEnabled() != null
                    ? dto.sfxEnabled()
                    : (mergedSpec.get("sfxEnabled") instanceof Boolean sb ? sb : aiProperties.getTvcf().isSfxEnabled());
            mergedSpec.put("sfxEnabled", sfxEnabled);
            boolean refreshMatte = Boolean.TRUE.equals(dto.refreshMatte());
            BgmPresetCode effectiveBgm = dto.bgmPreset() != null ? dto.bgmPreset() : row.bgmPreset();
            Map<String, String> endingCardOverrides = extractEndingCardMap(mergedSpec);
            SystemPolicyDto policy = policyService.get();
            boolean showWatermark = policy.enforceAiWatermark() || row.showAiWatermark();

            boolean reRecordVoiceoverRequested = Boolean.TRUE.equals(dto.reRecordVoiceover());
            String requestedVoice = (dto.ttsVoice() != null && !dto.ttsVoice().isBlank())
                    ? dto.ttsVoice().trim()
                    : (SupertonicTtsAdapter.isExternalVoiceoverVoice(row.ttsVoice()) ? row.ttsVoice() : "supertonic_f1");
            if (reRecordVoiceoverRequested && !SupertonicTtsAdapter.isExternalVoiceoverVoice(requestedVoice)) {
                requestedVoice = "supertonic_f1";
            }
            // v7.1: 방송 성우 보이스오버 영상은 무음 Kling source_video_key 대신 -raw.mp4(한국어 성우 트랙)로 정렬·검수
            boolean isExternalVo = reRecordVoiceoverRequested
                    || SupertonicTtsAdapter.isExternalVoiceoverVoice(row.ttsVoice())
                    || Boolean.TRUE.equals(mergedSpec.get("voiceoverMode"));
            if (isExternalVo) {
                sourceAudioKey = null;
                mergedSpec.put("voiceoverMode", true);
            }
            if (reRecordVoiceoverRequested && (dto.motionSpec() == null || !dto.motionSpec().containsKey("beats"))) {
                mergedSpec.remove("beats");
            }

            return new MotionPrecheck(
                    actor.getId(), actor.getName(), row.title(), row.dept(), row.durationSec(),
                    versionAspect, row.resolution(),
                    row.desiredPublishDate().toString(), parseStringList(row.selectedFactsJson()),
                    existingKey, existingMatte, sourceAudioKey, targetTemplate, targetStyle, targetEnding,
                    sfxEnabled, refreshMatte, effectiveBgm, showWatermark, policy.aiWatermarkText(),
                    mergedSpec, endingCardOverrides, cues, cuesSupplied, Boolean.TRUE.equals(dto.autoAlignTiming()),
                    reRecordVoiceoverRequested, requestedVoice);
        });

        // 2단계(TX 밖): v7.0 선택적 $0 방송 성우 재녹음(Supertonic 3) + 음성 싱크 정렬 + 단일 패스 $0 리마스터
        List<SubtitleCueDto> finalCues = pre.cues();
        String speechQaJsonToPersist = null;
        String rawKey = FfmpegVideoComposerService.extractRawMasterKey(pre.existingVideoKey());
        String sourceKey = (rawKey != null && storageService.sizeBytes(rawKey) > 256L) ? rawKey : pre.existingVideoKey();
        String tempRedubWavKey = null;
        String tempRedubRawKey = null;
        boolean voiceoverRedubbed = false;

        try {
        if (pre.reRecordVoiceoverRequested()) {
            if (finalCues == null || finalCues.isEmpty()) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "EMPTY_SUBTITLES",
                        "음성을 다시 녹음할 자막 대본이 없습니다.");
            }
            List<TtsSynthesizerAdapter.CutNarration> cutNarrations = new ArrayList<>(finalCues.size());
            for (SubtitleCueDto c : finalCues) {
                double span = Math.max(1.0, c.endSec() - c.startSec());
                cutNarrations.add(new TtsSynthesizerAdapter.CutNarration(c.index(), c.text(), span));
            }
            // v7.1: 실제 영상(-raw.mp4)의 FFmpeg scdet 시각 컷 전환 경계에 맞춰 컷별 방송 성우 녹음 구간을 0.00초 정밀 잠금!
            double effectiveVoDur = pre.durationSec();
            List<TtsSynthesizerAdapter.CutNarration> effectiveCutNarrations = cutNarrations;
            if (sourceKey != null && storageService.sizeBytes(sourceKey) > 256L && composerService.isFfmpegAvailable()) {
                Path sourcePath = storageService.resolveManagedPath(sourceKey);
                effectiveVoDur = composerService.probeClipDurationSec(sourcePath, pre.durationSec());
                List<Double> detectedVisualCuts = tvcfMotionOrchestratorService.detectVisualCutBoundaries(
                        sourcePath, pre.mergedMotionSpec(), sourceKey, finalCues.size(), effectiveVoDur);
                if (detectedVisualCuts.size() == finalCues.size() - 1) {
                    effectiveCutNarrations = SupertonicTtsAdapter.applyVisualCutWindows(
                            cutNarrations, detectedVisualCuts, effectiveVoDur);
                    log.info("v7.1 recompose-motion visual-cut-locked redub for req #{} v{}: cuts={}",
                            requestId, version, detectedVisualCuts);
                }
            }
            TtsSynthesizerAdapter.TimedTtsResult redub = ttsSynthesizerAdapter.synthesizeCuts(
                    requestId, version, pre.targetTtsVoice(), effectiveCutNarrations,
                    (int) Math.max(5, Math.round(effectiveVoDur)));
            if (!redub.externalVoiceover() || redub.audioStorageKey() == null
                    || !storageService.exists(redub.audioStorageKey())) {
                throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "TTS_WORKER_UNAVAILABLE",
                        "방송 성우 음성 서버가 준비 중입니다. '음성 재녹음' 체크를 해제하면 자막·스타일만 무료로 즉시 반영할 수 있습니다.");
            }
            tempRedubWavKey = redub.audioStorageKey();
            Path wavPath = storageService.resolveManagedPath(tempRedubWavKey);
            Optional<String> swappedRawOpt = composerService.replaceVideoAudioTrack(sourceKey, wavPath, pre.durationSec());
            if (swappedRawOpt.isPresent()) {
                tempRedubRawKey = swappedRawOpt.get();
                sourceKey = tempRedubRawKey;
                voiceoverRedubbed = true;
                if (redub.exactCues() != null && !redub.exactCues().isEmpty()) {
                    List<SubtitleCueDto> exactList = new ArrayList<>(redub.exactCues().size());
                    int seq = 1;
                    for (TtsSynthesizerAdapter.TimedCutCue tc : redub.exactCues()) {
                        double st = Math.max(0.0, Math.min(pre.durationSec() - 0.4, tc.startSec()));
                        double en = Math.max(st + 0.4, Math.min(pre.durationSec(), tc.endSec()));
                        SubtitleCueDto orig = (seq - 1 < finalCues.size()) ? finalCues.get(seq - 1) : null;
                        String sceneLabel = (orig != null && orig.sceneLabel() != null && !orig.sceneLabel().isBlank())
                                ? orig.sceneLabel()
                                : ("컷 " + seq);
                        String speaker = orig != null ? orig.speaker() : null;
                        exactList.add(new SubtitleCueDto(seq, st, en, sceneLabel, tc.text(), speaker));
                        seq++;
                    }
                    finalCues = exactList;
                }
            }
        }

        if (!voiceoverRedubbed && pre.autoAlignRequested() && finalCues != null && !finalCues.isEmpty()) {
            String audioKey = pre.sourceAudioKey();
            if (audioKey != null && storageService.sizeBytes(audioKey) > 256L && composerService.isFfmpegAvailable()) {
                double probedSec = composerService.probeClipDurationSec(
                        storageService.resolveManagedPath(audioKey), pre.durationSec());
                if (probedSec < pre.durationSec() - 3.5) {
                    audioKey = null;
                }
            }
            boolean fellBackToBurned = false;
            if (audioKey == null || storageService.sizeBytes(audioKey) <= 256L) {
                String rawAudioKey = FfmpegVideoComposerService.extractRawMasterKey(pre.existingVideoKey());
                if (rawAudioKey != null && storageService.sizeBytes(rawAudioKey) > 256L) {
                    audioKey = rawAudioKey;
                } else {
                    audioKey = pre.existingVideoKey();
                    fellBackToBurned = true;
                }
            }
            if (audioKey != null && storageService.sizeBytes(audioKey) > 256L) {
                double maxAlignEnd = fellBackToBurned ? pre.durationSec() : (pre.durationSec() + 0.5);
                var aligned = subtitleTimingAlignerService.alignCuesToSingleMedia(
                        storageService.resolveManagedPath(audioKey), finalCues, pre.durationSec(), maxAlignEnd);
                finalCues = aligned.cues();
                if (aligned.speechQa() != null) {
                    speechQaJsonToPersist = toJson(aligned.speechQa());
                }
            }
        }

        FfmpegVideoComposerService.EndingCardSpec endingSpec = pre.includeEndingCard()
                ? FfmpegVideoComposerService.EndingCardSpec.forDepartment(
                        pre.dept(), pre.selectedFacts(), pre.desiredPublishDate())
                        .withOverrides(pre.endingCardOverrides())
                : null;
        String effectiveExistingMatte = pre.refreshMatte() ? null : pre.existingMatteKey();
        var renderedOpt = tvcfMotionOrchestratorService.renderTvcfMaster(
                new TvcfMotionOrchestratorService.TvcfRenderRequest(
                        requestId, version, sourceKey, effectiveExistingMatte,
                        pre.template(), pre.mergedMotionSpec(),
                        pre.title(), pre.dept(), pre.selectedFacts(),
                        List.of(), finalCues, pre.subtitleStyle(),
                        pre.showWatermark(), pre.watermarkText(),
                        pre.sfxEnabled(), endingSpec,
                        pre.aspectRatio(), pre.resolution(), pre.durationSec(),
                        pre.effectiveBgmPreset()));

        Map<String, Object> resolvedSpec = renderedOpt.isPresent()
                ? renderedOpt.get().resolvedMotionSpec()
                : tvcfMotionOrchestratorService.buildEffectiveMotionSpec(
                        pre.template(), pre.mergedMotionSpec(), pre.title(), pre.dept(),
                        pre.selectedFacts(), List.of(), finalCues, pre.durationSec());
        String resolvedSpecJson = toJson(resolvedSpec);
        List<SubtitleCueDto> cuesToPersist = (renderedOpt.isPresent()
                && renderedOpt.get().resolvedCues() != null && !renderedOpt.get().resolvedCues().isEmpty())
                ? renderedOpt.get().resolvedCues() : finalCues;
        String bgmNote = (pre.effectiveBgmPreset() != null && pre.effectiveBgmPreset() != BgmPresetCode.NONE)
                ? ", 배경음악 " + pre.effectiveBgmPreset().getCode() : "";
        String cueNote = voiceoverRedubbed
                ? " + 성우 재녹음·자막"
                : (pre.cuesSupplied() ? " + 자막 교정" : "");
        String versionNote = truncate("무료 리마스터 (" + pre.template().getCode()
                + ", 자막 " + pre.subtitleStyle().getCode() + cueNote + bgmNote + ") ($0)", 255);
        final String finalQaJson = speechQaJsonToPersist;
        final boolean persistVoice = voiceoverRedubbed;

        String[] oldKeyToDelete = { null };
        String[] oldMatteToDelete = { null };
        ContentRequestResponseDto response;
        try {
            response = txTemplate.execute(status -> {
                User actor = loadActiveUser(actorId);
                RequestRow lockedRow = loadRequestRowForUpdate(requestId);
                enforceCanView(actor, lockedRow);
                requirePostProductionAccess(actor, lockedRow, false);
                if (lockedRow.currentVersion() != version
                        && !isLatestVersionForItsAspect(requestId, version, null, lockedRow.aspectRatio())) {
                    throw new ApiException(HttpStatus.CONFLICT, "STALE_VERSION",
                            "재합성 중 최신 버전이 변경되었습니다.");
                }
                List<String> curKeys = jdbcTemplate.queryForList(
                        "SELECT video_s3_key FROM video_versions WHERE request_id = ? AND version = ?",
                        String.class, requestId, version);
                if (curKeys.isEmpty() || !Objects.equals(curKeys.get(0), pre.existingVideoKey())) {
                    throw new ApiException(HttpStatus.CONFLICT, "SUBTITLE_CONFLICT",
                            "다른 사용자가 방금 영상을 수정했습니다. 새로고침 후 다시 시도해 주세요.");
                }
                String newThumbUrl = null;
                String updatedCuesJson = (cuesToPersist != null && !cuesToPersist.isEmpty())
                        ? toJson(cuesToPersist) : null;
                if (renderedOpt.isPresent()) {
                    var res = renderedOpt.get();
                    jdbcTemplate.update(
                            "UPDATE video_versions SET video_s3_key = ?, video_url = ?, note = ?, "
                                    + "cues_json = COALESCE(CAST(? AS jsonb), cues_json), "
                                    + "matte_video_key = COALESCE(?, matte_video_key), motion_spec_json = ?::jsonb, "
                                    + "speech_qa_json = COALESCE(CAST(? AS jsonb), speech_qa_json) "
                                    + "WHERE request_id = ? AND version = ?",
                            res.videoStorageKey(), res.videoPublicUrl(), versionNote,
                            updatedCuesJson, res.matteVideoKey(), resolvedSpecJson, finalQaJson, requestId, version);
                    if (!Objects.equals(pre.existingVideoKey(), res.videoStorageKey())) {
                        oldKeyToDelete[0] = pre.existingVideoKey();
                        if (res.thumbnailStorageKey() != null) {
                            newThumbUrl = "/api/v1/files/" + res.thumbnailStorageKey();
                        }
                    }
                    if (pre.existingMatteKey() != null && res.matteVideoKey() != null
                            && !Objects.equals(pre.existingMatteKey(), res.matteVideoKey())) {
                        oldMatteToDelete[0] = pre.existingMatteKey();
                    }
                } else {
                    jdbcTemplate.update(
                            "UPDATE video_versions SET note = ?, cues_json = COALESCE(CAST(? AS jsonb), cues_json), "
                                    + "motion_spec_json = ?::jsonb, speech_qa_json = COALESCE(CAST(? AS jsonb), speech_qa_json) "
                                    + "WHERE request_id = ? AND version = ?",
                            versionNote, updatedCuesJson, resolvedSpecJson, finalQaJson, requestId, version);
                }
                String updatedClarifyJson = serializeClarifyWithMeta(
                        parseClarifyAnswers(lockedRow.clarifyAnswersJson()),
                        lockedRow.clarifyAnswersJson(),
                        pre.subtitleStyle(), null, pre.includeEndingCard());
                String effectiveBgmCode = pre.effectiveBgmPreset() != null
                        ? pre.effectiveBgmPreset().getCode()
                        : lockedRow.bgmPreset().getCode();
                jdbcTemplate.update(
                        "UPDATE content_requests SET tvcf_template = ?, motion_spec_json = ?::jsonb, "
                                + "subtitle_style = ?, bgm_preset = ?, tts_voice = COALESCE(?, tts_voice), "
                                + "clarify_answers_json = ?::jsonb, "
                                + "thumb_image_url = COALESCE(?, thumb_image_url), updated_at = NOW() WHERE id = ?",
                        pre.template().getCode(), resolvedSpecJson, pre.subtitleStyle().toDbColumnCode(),
                        effectiveBgmCode, persistVoice ? pre.targetTtsVoice() : null,
                        updatedClarifyJson == null || updatedClarifyJson.isBlank() ? "{}" : updatedClarifyJson,
                        newThumbUrl, requestId);
                auditLogService.record(actor.getId(), actor.getName(), versionNote,
                        "#" + requestId + " v" + version + " " + lockedRow.title());
                return hydrateOne(loadRequestRow(requestId));
            });
        } catch (RuntimeException e) {
            renderedOpt.ifPresent(res -> {
                storageService.deleteQuietly(res.videoStorageKey());
                storageService.deleteQuietly(res.thumbnailStorageKey());
                storageService.deleteQuietly(res.rawMasterStorageKey());
            });
            throw e;
        }
        if (cuesToPersist != null && !cuesToPersist.isEmpty()) {
            try {
                Path srtPath = storageService.resolveManagedPath("videos/req-" + requestId + "-v" + version + ".srt");
                subtitleSrtService.writeSrtFile(srtPath, cuesToPersist);
            } catch (Exception e) {
                log.warn("Failed to rewrite SRT after unified remaster #{} v{}: {}", requestId, version, e.getMessage());
            }
        }
        if (oldKeyToDelete[0] != null || oldMatteToDelete[0] != null) {
            Set<String> oldFiles = new LinkedHashSet<>();
            if (oldKeyToDelete[0] != null) {
                oldFiles.add(oldKeyToDelete[0]);
                String oldThumb = FfmpegVideoComposerService.extractThumbnailKey(oldKeyToDelete[0]);
                if (oldThumb != null) oldFiles.add(oldThumb);
                String oldRaw = FfmpegVideoComposerService.extractRawMasterKey(oldKeyToDelete[0]);
                if (oldRaw != null) oldFiles.add(oldRaw);
            }
            if (oldMatteToDelete[0] != null) {
                oldFiles.add(oldMatteToDelete[0]);
            }
            filterUnreferencedStorageKeys(oldFiles).forEach(storageService::deleteQuietly);
        }
        return response;
        } finally {
            if (tempRedubWavKey != null) {
                storageService.deleteQuietly(tempRedubWavKey);
            }
            if (tempRedubRawKey != null) {
                storageService.deleteQuietly(tempRedubRawKey);
            }
        }
    }

    /**
     * v5.0 S06 검수실 $0 1클릭 멀티포맷 마스터 변환 ({@code 16:9 ↔ 9:16}).
     *
     * <p>기존 영상의 클린 마스터({@code *-raw.mp4}) 및 RVM 인물 매트({@code *-matte.mp4})를
     * 대상 화면비로 스마트 리프레임한 뒤 대상 화면비 전용 Remotion 타이포·안전영역 ASS 자막·엔딩카드를
     * 단일 패스로 합성해 신규 버전({@code currentVersion + 1})으로 저장합니다.
     * 기존 버전({@code v1})은 그대로 보존되므로 16:9 유튜브 마스터와 9:16 쇼츠/릴스 마스터를
     * Kling 추가 결제 $0으로 모두 다운로드할 수 있습니다.</p>
     */
    public ContentRequestResponseDto exportAspectRatio(
            Long actorId,
            Long requestId,
            int version,
            ExportAspectRequestDto dto
    ) {
        Object lock = subtitleEditLockStripes[Math.floorMod(Long.hashCode(requestId), SUBTITLE_LOCK_STRIPES)];
        synchronized (lock) {
            return exportAspectRatioLocked(actorId, requestId, version, dto);
        }
    }

    private ContentRequestResponseDto exportAspectRatioLocked(
            Long actorId,
            Long requestId,
            int version,
            ExportAspectRequestDto dto
    ) {
        TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
        record AspectPrecheck(
                Long actorIdVal,
                String actorName,
                String title,
                String dept,
                int durationSec,
                VideoResolution resolution,
                String desiredPublishDate,
                List<String> selectedFacts,
                String existingVideoKey,
                String existingMatteKey,
                String existingPlanSnapshotJson,
                TvcfTemplateCode template,
                SubtitleStyleCode subtitleStyle,
                boolean includeEndingCard,
                boolean sfxEnabled,
                BgmPresetCode bgmPreset,
                boolean showWatermark,
                String watermarkText,
                Map<String, Object> mergedMotionSpec,
                Map<String, String> endingCardOverrides,
                List<SubtitleCueDto> cues,
                AspectRatioCode targetAspect,
                boolean upscale1080p,
                int nextVersion
        ) {}

        AspectPrecheck pre = txTemplate.execute(status -> {
            User actor = loadActiveUser(actorId);
            RequestRow row = loadRequestRowForUpdate(requestId);
            enforceCanView(actor, row);
            requirePostProductionAccess(actor, row, true);
            ensureNoActivePipelineJob(requestId);
            Integer versionCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM video_versions WHERE request_id = ?",
                    Integer.class, requestId);
            if (versionCount != null && versionCount >= MAX_VERSIONS_PER_REQUEST) {
                throw new ApiException(HttpStatus.CONFLICT, "VERSION_LIMIT_REACHED",
                        "요청당 최대 버전 수(" + MAX_VERSIONS_PER_REQUEST + "개)에 도달했습니다.");
            }
            List<Map<String, Object>> verRows = jdbcTemplate.queryForList(
                    "SELECT video_s3_key, matte_video_key, cues_json::text AS cues_json, "
                            + "motion_spec_json::text AS motion_spec_json, plan_snapshot_json::text AS plan_snapshot_json "
                            + "FROM video_versions WHERE request_id = ? AND version = ?",
                    requestId, version);
            if (verRows.isEmpty()) {
                throw new ApiException(HttpStatus.NOT_FOUND, "VERSION_NOT_FOUND",
                        "원본 영상 버전(v" + version + ")을 찾을 수 없습니다.");
            }
            Map<String, Object> vr = verRows.get(0);
            String existingKey = (String) vr.get("video_s3_key");
            String existingMatte = (String) vr.get("matte_video_key");
            String existingVerSpecJson = (String) vr.get("motion_spec_json");
            String existingPlanJson = (String) vr.get("plan_snapshot_json");
            List<SubtitleCueDto> cues = parseCueList((String) vr.get("cues_json"));
            Map<String, Object> mergedSpec = mergeMotionSpec(
                    row.motionSpecJson(), existingVerSpecJson, null, null, null);
            boolean upscale = dto.upscaleTo1080p() != null ? dto.upscaleTo1080p() : true;
            mergedSpec.put("upscaleTo1080p", upscale);
            mergedSpec.put("aspectRatio", dto.targetAspectRatio().getCode());
            // 리프레임 새 버전은 대상 비율에 맞게 RVM placement를 자동 재계산하도록 기존 placement 제거
            if (mergedSpec.get("beats") instanceof List<?> beatList) {
                for (Object item : beatList) {
                    if (item instanceof Map<?, ?> bm) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> mutableBeat = (Map<String, Object>) bm;
                        mutableBeat.remove("placement");
                    }
                }
            }
            Integer maxVer = jdbcTemplate.queryForObject(
                    "SELECT COALESCE(MAX(version), 0) FROM video_versions WHERE request_id = ?",
                    Integer.class, requestId);
            int nextVer = Math.max(row.currentVersion(), maxVer == null ? 0 : maxVer) + 1;
            SystemPolicyDto policy = policyService.get();
            boolean showWatermark = policy.enforceAiWatermark() || row.showAiWatermark();
            boolean includeEnding = extractIncludeEndingCard(row.clarifyAnswersJson());
            boolean sfxEnabled = mergedSpec.get("sfxEnabled") instanceof Boolean sb
                    ? sb : aiProperties.getTvcf().isSfxEnabled();
            return new AspectPrecheck(
                    actor.getId(), actor.getName(), row.title(), row.dept(), row.durationSec(),
                    row.resolution(), row.desiredPublishDate().toString(),
                    parseStringList(row.selectedFactsJson()),
                    existingKey, existingMatte, existingPlanJson, row.tvcfTemplate(), row.subtitleStyle(),
                    includeEnding, sfxEnabled, row.bgmPreset(), showWatermark, policy.aiWatermarkText(),
                    mergedSpec, extractEndingCardMap(mergedSpec), cues, dto.targetAspectRatio(), upscale, nextVer);
        });

        String rawKey = FfmpegVideoComposerService.extractRawMasterKey(pre.existingVideoKey());
        String sourceKey = (rawKey != null && storageService.sizeBytes(rawKey) > 256L) ? rawKey : pre.existingVideoKey();
        if (sourceKey == null || storageService.sizeBytes(sourceKey) <= 256L) {
            throw new ApiException(HttpStatus.CONFLICT, "RAW_MASTER_MISSING",
                    "원본 영상 파일이 없어 멀티포맷 변환을 진행할 수 없습니다.");
        }

        // 2단계(TX 밖): RVM 인물 중심 스마트 리프레임 + 대상 화면비 TVCF/Remotion/ASS 단일 패스 렌더링 ($0)
        var reframeOpt = composerService.reframeMasterToAspect(
                sourceKey, pre.existingMatteKey(), pre.targetAspect(), pre.upscale1080p());
        if (reframeOpt.isEmpty()) {
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "ASPECT_REFRAME_FAILED",
                    "멀티포맷 영상 변환에 실패했습니다. 잠시 후 다시 시도해 주세요.");
        }
        var reframed = reframeOpt.get();
        boolean tempRawCreated = !Objects.equals(reframed.reframedRawKey(), sourceKey);
        boolean tempMatteCreated = reframed.reframedMatteKey() != null
                && !Objects.equals(reframed.reframedMatteKey(), pre.existingMatteKey());
        FfmpegVideoComposerService.EndingCardSpec endingSpec = pre.includeEndingCard()
                ? FfmpegVideoComposerService.EndingCardSpec.forDepartment(
                        pre.dept(), pre.selectedFacts(), pre.desiredPublishDate())
                        .withOverrides(pre.endingCardOverrides())
                : null;
        Optional<TvcfMotionOrchestratorService.TvcfRenderResult> renderedOpt;
        try {
            renderedOpt = tvcfMotionOrchestratorService.renderTvcfMaster(
                    new TvcfMotionOrchestratorService.TvcfRenderRequest(
                            requestId, pre.nextVersion(), reframed.reframedRawKey(), reframed.reframedMatteKey(),
                            pre.template(), pre.mergedMotionSpec(),
                            pre.title(), pre.dept(), pre.selectedFacts(),
                            List.of(), pre.cues(), pre.subtitleStyle(),
                            pre.showWatermark(), pre.watermarkText(),
                            pre.sfxEnabled(), endingSpec,
                            pre.targetAspect(), pre.resolution(), pre.durationSec(),
                            pre.bgmPreset()));
        } finally {
            if (tempRawCreated) {
                storageService.deleteQuietly(reframed.reframedRawKey());
            }
        }
        if (renderedOpt.isEmpty()) {
            if (tempMatteCreated) {
                storageService.deleteQuietly(reframed.reframedMatteKey());
            }
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "ASPECT_RENDER_FAILED",
                    "대상 화면비 마스터 합성에 실패했습니다.");
        }

        var res = renderedOpt.get();
        Map<String, Object> resolvedSpec = new LinkedHashMap<>(res.resolvedMotionSpec());
        resolvedSpec.put("aspectRatio", pre.targetAspect().getCode());
        resolvedSpec.put("reframedFromVersion", version);
        resolvedSpec.put("subjectCenterX", Math.round(reframed.subjectCenterX() * 100.0) / 100.0);
        String resolvedSpecJson = toJson(resolvedSpec);
        List<SubtitleCueDto> finalCues = (res.resolvedCues() != null && !res.resolvedCues().isEmpty())
                ? res.resolvedCues() : pre.cues();
        String ratioLabel = pre.targetAspect() == AspectRatioCode.PORTRAIT_9_16
                ? "쇼츠·릴스(9:16) 멀티포맷 무료 변환" : "유튜브 가로(16:9) 멀티포맷 무료 변환";
        String versionNote = truncate(ratioLabel + " (v" + version + " 기반 · $0)", 255);
        String resCode = pre.upscale1080p() ? "1080p" : pre.resolution().getCode();

        final int[] committedVersion = { pre.nextVersion() };
        ContentRequestResponseDto response;
        try {
            response = txTemplate.execute(status -> {
                User actor = loadActiveUser(actorId);
                RequestRow lockedRow = loadRequestRowForUpdate(requestId);
                enforceCanView(actor, lockedRow);
                requirePostProductionAccess(actor, lockedRow, true);
                ensureNoActivePipelineJob(requestId);
                Integer curCount = jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM video_versions WHERE request_id = ?",
                        Integer.class, requestId);
                if (curCount != null && curCount >= MAX_VERSIONS_PER_REQUEST) {
                    throw new ApiException(HttpStatus.CONFLICT, "VERSION_LIMIT_REACHED",
                            "요청당 최대 버전 수(" + MAX_VERSIONS_PER_REQUEST + "개)에 도달했습니다.");
                }
                // v6.1 동시성 보호: Step 3 FOR UPDATE 트랜잭션 안에서 최신 버전 번호를 재계산해 partial-regen과의 충돌 원천 차단
                Integer curMaxVer = jdbcTemplate.queryForObject(
                        "SELECT COALESCE(MAX(version), 0) FROM video_versions WHERE request_id = ?",
                        Integer.class, requestId);
                int actualNextVer = Math.max(lockedRow.currentVersion(), curMaxVer == null ? 0 : curMaxVer) + 1;
                committedVersion[0] = actualNextVer;
                jdbcTemplate.update(
                        "INSERT INTO video_versions (request_id, version, resolution, video_s3_key, video_url, cues_json, note, matte_video_key, motion_spec_json, plan_snapshot_json) "
                                + "VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?::jsonb, CAST(? AS jsonb))",
                        requestId, actualNextVer, resCode,
                        res.videoStorageKey(), res.videoPublicUrl(),
                        toJson(finalCues), versionNote, res.matteVideoKey(), resolvedSpecJson, pre.existingPlanSnapshotJson());
                // v6.1 직무분리(SoD) 무결성 보호: 승인 완료(PUBLISH_PENDING/PUBLISHED) 상태에서 일반 작성자가 변환한 경우
                // 검수자가 승인한 대표 마스터(current_version)를 덮어쓰지 않고 파생 버전으로만 등록
                boolean postApproved = lockedRow.status() == RequestStatus.PUBLISH_PENDING
                        || lockedRow.status() == RequestStatus.PUBLISHED;
                boolean isReviewerOrAdmin = policyService.hasPermission(actor.getRole(), RolePermissionsDto.FEATURE_REVIEW_VIDEO);
                if (!postApproved || isReviewerOrAdmin) {
                    jdbcTemplate.update(
                            "UPDATE content_requests SET current_version = ?, updated_at = NOW() WHERE id = ?",
                            actualNextVer, requestId);
                } else {
                    jdbcTemplate.update("UPDATE content_requests SET updated_at = NOW() WHERE id = ?", requestId);
                }
                auditLogService.record(actor.getId(), actor.getName(), ratioLabel + " ($0)",
                        "#" + requestId + " v" + version + " → v" + actualNextVer + " (" + pre.targetAspect().getCode() + ")");
                return hydrateOne(loadRequestRow(requestId));
            });
        } catch (RuntimeException e) {
            storageService.deleteQuietly(res.videoStorageKey());
            storageService.deleteQuietly(res.thumbnailStorageKey());
            storageService.deleteQuietly(res.rawMasterStorageKey());
            if (tempMatteCreated) {
                storageService.deleteQuietly(reframed.reframedMatteKey());
            }
            throw e;
        }
        if (finalCues != null && !finalCues.isEmpty()) {
            try {
                Path srtPath = storageService.resolveManagedPath("videos/req-" + requestId + "-v" + committedVersion[0] + ".srt");
                subtitleSrtService.writeSrtFile(srtPath, finalCues);
            } catch (Exception e) {
                log.warn("Failed to write SRT for reframed #{} v{}: {}", requestId, committedVersion[0], e.getMessage());
            }
        }
        return response;
    }

    /**
     * S06 검수실 $0 온디맨드 AI 정밀 품질 검수 (Whisper 음성/발음 + scdet 시각 컷 + RTX 4090 qwen2.5vl:7b 화면 검수).
     *
     * <p>3단계 트랜잭션 분리로 장시간 AI 추론 중 DB 커넥션을 점유하지 않으며,
     * 분석 결과를 {@code video_versions.speech_qa_json}에 저장해 검수실 QA 배너와 2차 Video-Aware 수정에 즉시 활용합니다.</p>
     */
    public ContentRequestResponseDto runVersionQa(Long actorId, Long requestId, int version) {
        if (!activeQaRequests.add(requestId)) {
            throw new ApiException(HttpStatus.CONFLICT, "QA_IN_PROGRESS",
                    "해당 요청의 AI 음성·화면 정밀 검수가 이미 진행 중입니다. 잠시 후 다시 시도해 주세요.");
        }
        try {
            return executeRunVersionQa(actorId, requestId, version);
        } finally {
            activeQaRequests.remove(requestId);
        }
    }

    private ContentRequestResponseDto executeRunVersionQa(Long actorId, Long requestId, int version) {
        TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
        record QaPrecheck(
                Long actorIdVal,
                String actorName,
                String title,
                String dept,
                int durationSec,
                String videoKey,
                String sourceAudioKey,
                String existingSpeechQaJson,
                List<SubtitleCueDto> cues
        ) {}

        QaPrecheck pre = txTemplate.execute(status -> {
            User actor = loadActiveUser(actorId);
            RequestRow row = loadRequestRow(requestId);
            enforceCanView(actor, row);
            requirePostProductionAccess(actor, row, true);
            List<Map<String, Object>> verRows = jdbcTemplate.queryForList(
                    "SELECT video_s3_key, cues_json::text AS cues_json, speech_qa_json::text AS speech_qa_json, "
                            + "motion_spec_json::text AS motion_spec_json, note "
                            + "FROM video_versions WHERE request_id = ? AND version = ?",
                    requestId, version);
            if (verRows.isEmpty()) {
                throw new ApiException(HttpStatus.NOT_FOUND, "VERSION_NOT_FOUND",
                        "해당 영상 버전(v" + version + ")을 찾을 수 없습니다.");
            }
            Map<String, Object> vr = verRows.get(0);
            String videoKey = (String) vr.get("video_s3_key");
            String existingQa = (String) vr.get("speech_qa_json");
            String verNote = (String) vr.get("note");
            Map<String, Object> verSpec = tvcfMotionOrchestratorService.parseMotionSpecJson(
                    (String) vr.get("motion_spec_json"));
            List<SubtitleCueDto> cues = parseCueList((String) vr.get("cues_json"));
            boolean usesExternalVo = SupertonicTtsAdapter.isExternalVoiceoverVoice(row.ttsVoice())
                    || Boolean.TRUE.equals(verSpec.get("voiceoverMode"))
                    || (verNote != null && verNote.contains("성우"));
            String srcAudioKey = null;
            // v7.1 버그 수정: 방송 성우(Supertonic 3) 보이스오버 영상은 무음 Kling 원본(source_video_key) 대신
            // 순수 한국어 성우 오디오가 담긴 클린 마스터(-raw.mp4)로 Whisper 음성 검수를 수행합니다!
            if (!usesExternalVo) {
                List<String> srcKeys = jdbcTemplate.queryForList(
                        "SELECT source_video_key FROM pipeline_jobs "
                                + "WHERE request_id = ? AND target_version = ? AND status = 'DONE' "
                                + "AND source_video_key IS NOT NULL AND source_video_key <> '' "
                                + "ORDER BY id DESC LIMIT 1",
                        String.class, requestId, version);
                srcAudioKey = srcKeys.isEmpty() ? null : srcKeys.get(0);
            }
            return new QaPrecheck(
                    actor.getId(), actor.getName(), row.title(), row.dept(), row.durationSec(),
                    videoKey, srcAudioKey, existingQa, cues);
        });

        String mergedQaJson = (pre.existingSpeechQaJson() == null || pre.existingSpeechQaJson().isBlank())
                ? "{}" : pre.existingSpeechQaJson();

        // 1) Whisper + scdet 음성·발음·시각컷 검수 (TX 밖)
        String audioKey = pre.sourceAudioKey();
        if (audioKey == null || storageService.sizeBytes(audioKey) <= 256L) {
            String rawKey = FfmpegVideoComposerService.extractRawMasterKey(pre.videoKey());
            audioKey = (rawKey != null && storageService.sizeBytes(rawKey) > 256L) ? rawKey : pre.videoKey();
        }
        if (audioKey != null && storageService.sizeBytes(audioKey) > 256L && pre.cues() != null && !pre.cues().isEmpty()) {
            Path audioPath = storageService.resolveManagedPath(audioKey);
            var aligned = subtitleTimingAlignerService.alignCuesToSingleMedia(
                    audioPath, pre.cues(), pre.durationSec(), pre.durationSec() + 0.5);
            if (aligned.speechQa() != null) {
                mergedQaJson = toJson(aligned.speechQa());
            }
        }

        // 2) RTX 4090 로컬 Vision LLM(qwen2.5vl:7b · $0) 완성 MP4 키프레임 검수 (TX 밖)
        if (pre.videoKey() != null && storageService.sizeBytes(pre.videoKey()) > 256L) {
            Path finalMp4 = storageService.resolveManagedPath(pre.videoKey());
            var visualQaOpt = visualFrameQaService.inspectVideo(
                    finalMp4, pre.durationSec(), pre.cues(), pre.dept(), pre.title());
            if (visualQaOpt.isPresent()) {
                mergedQaJson = visualFrameQaService.mergeVisualQaIntoSpeechQaJson(mergedQaJson, visualQaOpt.get());
            }
        }

        final String finalQaJson = mergedQaJson;
        return txTemplate.execute(status -> {
            User actor = loadActiveUser(actorId);
            RequestRow row = loadRequestRowForUpdate(requestId);
            enforceCanView(actor, row);
            requirePostProductionAccess(actor, row, true);
            jdbcTemplate.update(
                    "UPDATE video_versions SET speech_qa_json = ?::jsonb WHERE request_id = ? AND version = ?",
                    finalQaJson, requestId, version);
            auditLogService.record(actor.getId(), actor.getName(), "AI 음성·화면 정밀 검수 ($0)",
                    "#" + requestId + " v" + version + " " + row.title());
            return hydrateOne(loadRequestRow(requestId));
        });
    }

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

    /** 스트라이프 락 내부에서 실행되는 3단계 자막 검증·정렬·FFmpeg 재합성·DB 반영 본체 */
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
                String existingMatteKey,
                TvcfTemplateCode tvcfTemplate,
                BgmPresetCode bgmPreset,
                Map<String, Object> mergedMotionSpec,
                Map<String, String> endingCardOverrides,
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
            RequestRow row = loadRequestRowForUpdate(requestId);
            enforceCanView(actor, row);
            requirePostProductionAccess(actor, row, false);
            if (version != row.currentVersion()) {
                throw new ApiException(HttpStatus.CONFLICT, "STALE_VERSION",
                        "최신 버전(v" + row.currentVersion() + ")에서만 자막을 수정할 수 있습니다.");
            }

            List<SubtitleCueDto> normalized = validateAndNormalizeCues(dto.cues(), row.durationSec());

            List<Map<String, Object>> verInfoRows = jdbcTemplate.queryForList(
                    "SELECT video_s3_key, matte_video_key, motion_spec_json::text AS motion_spec_json FROM video_versions WHERE request_id = ? AND version = ?",
                    requestId, version);
            if (verInfoRows.isEmpty()) {
                throw new ApiException(HttpStatus.NOT_FOUND, "VERSION_NOT_FOUND",
                        "해당 영상 버전(v" + version + ")을 찾을 수 없습니다.");
            }
            String existingKey = (String) verInfoRows.get(0).get("video_s3_key");
            String existingMatte = (String) verInfoRows.get(0).get("matte_video_key");
            String existingVerSpecJson = (String) verInfoRows.get(0).get("motion_spec_json");
            // v5.0: 자막 저장 시 기존 색보정·1080p CAS·커스텀 비트·엔딩카드·AI 덕킹 BGM이 증발하지 않도록 깊은 병합 보존!
            Map<String, Object> mergedSpec = mergeMotionSpec(row.motionSpecJson(), existingVerSpecJson, null, null, null);
            Map<String, String> endingOverrides = extractEndingCardMap(mergedSpec);
            AspectRatioCode versionAspect = resolveVersionAspectRatio(mergedSpec, row.aspectRatio());
            // V7 연속 마스터(무자막·무BGM 원본 음성 트랙)가 있으면 음성 싱크 정렬 1순위로 사용 (단, 방송 성우 보이스오버 영상은 -raw.mp4 우선)
            boolean isExternalVo = SupertonicTtsAdapter.isExternalVoiceoverVoice(row.ttsVoice())
                    || Boolean.TRUE.equals(mergedSpec.get("voiceoverMode"));
            String sourceAudioKey = null;
            if (!isExternalVo) {
                List<String> sourceKeys = jdbcTemplate.queryForList(
                        "SELECT source_video_key FROM pipeline_jobs "
                                + "WHERE request_id = ? AND target_version = ? AND status = 'DONE' "
                                + "AND source_video_key IS NOT NULL AND source_video_key <> '' "
                                + "ORDER BY id DESC LIMIT 1",
                        String.class, requestId, version);
                sourceAudioKey = sourceKeys.isEmpty() ? null : sourceKeys.get(0);
            }

            SubtitleStyleCode effectiveStyle = dto.subtitleStyle() != null ? dto.subtitleStyle() : row.subtitleStyle();
            boolean styleChanged = dto.subtitleStyle() != null && dto.subtitleStyle() != row.subtitleStyle();
            boolean prevEndingCard = extractIncludeEndingCard(row.clarifyAnswersJson());
            boolean effectiveEndingCard = dto.includeEndingCard() != null ? dto.includeEndingCard() : prevEndingCard;
            boolean endingCardChanged = dto.includeEndingCard() != null && effectiveEndingCard != prevEndingCard;
            SystemPolicyDto policy = policyService.get();
            boolean showWatermark = policy.enforceAiWatermark() || row.showAiWatermark();
            return new SubtitlePrecheck(
                    actor.getId(), actor.getName(), row.title(), row.dept(), row.durationSec(),
                    versionAspect, row.resolution(),
                    row.desiredPublishDate().toString(), parseStringList(row.selectedFactsJson()),
                    existingKey, existingMatte, row.tvcfTemplate(), row.bgmPreset(),
                    mergedSpec, endingOverrides, sourceAudioKey, effectiveStyle, styleChanged,
                    effectiveEndingCard, endingCardChanged,
                    Boolean.TRUE.equals(dto.autoAlignTiming()),
                    showWatermark, policy.aiWatermarkText(), List.copyOf(normalized));
        });

        // 2단계(TX 밖): 요청 시 음성 싱크 자동 정렬($0) + 실MP4·FFmpeg 환경이면 클린 마스터 기반 자막·TVCF·엔딩카드 재합성
        List<SubtitleCueDto> finalCues = pre.cues();
        String alignMethod = null;
        String speechQaNote = "";
        String speechQaJson = null;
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
                if (aligned.speechQa() != null) {
                    speechQaJson = toJson(aligned.speechQa());
                }
            }
        }
        final List<SubtitleCueDto> cuesToPersist = finalCues;
        final String speechQaJsonToPersist = speechQaJson;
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
                        .withOverrides(pre.endingCardOverrides())
                : null;
        // v5.0: TVCF 템플릿·색보정·1080p CAS·AI 덕킹 BGM·엔딩카드 커스텀을 100% 보존하기 위해 항상 TVCF 오케스트레이터로 통합 라우팅!
        java.util.Optional<FfmpegVideoComposerService.SubtitleRecomposeResult> recomposed;
        String updatedMotionSpecJson = null;
        String updatedMatteKey = null;
        String rawKey = FfmpegVideoComposerService.extractRawMasterKey(pre.existingVideoKey());
        String sourceKey = (rawKey != null && storageService.sizeBytes(rawKey) > 256L) ? rawKey : pre.existingVideoKey();
        boolean sfxEnabled = pre.mergedMotionSpec().get("sfxEnabled") instanceof Boolean sb
                ? sb : aiProperties.getTvcf().isSfxEnabled();
        var tvcfOpt = tvcfMotionOrchestratorService.renderTvcfMaster(
                new TvcfMotionOrchestratorService.TvcfRenderRequest(
                        requestId, version, sourceKey, pre.existingMatteKey(),
                        pre.tvcfTemplate() == null ? TvcfTemplateCode.NONE : pre.tvcfTemplate(),
                        pre.mergedMotionSpec(),
                        pre.title(), pre.dept(), pre.selectedFacts(),
                        List.of(), cuesToPersist, pre.style(),
                        pre.showWatermark(), pre.watermarkText(),
                        sfxEnabled, endingSpec,
                        pre.aspectRatio(), pre.resolution(), pre.durationSec(),
                        pre.bgmPreset()));
        if (tvcfOpt.isPresent()) {
            var r = tvcfOpt.get();
            updatedMotionSpecJson = toJson(r.resolvedMotionSpec());
            updatedMatteKey = r.matteVideoKey();
            recomposed = java.util.Optional.of(new FfmpegVideoComposerService.SubtitleRecomposeResult(
                    r.videoStorageKey(), r.videoPublicUrl(), r.thumbnailStorageKey(), r.rawMasterStorageKey()));
        } else {
            recomposed = composerService.recomposeSubtitlesOnly(
                    requestId, version, pre.existingVideoKey(), pre.style(),
                    pre.showWatermark(), pre.watermarkText(), cuesToPersist, endingSpec,
                    pre.aspectRatio(), pre.resolution(), pre.durationSec());
        }
        final String finalUpdatedMotionSpecJson = updatedMotionSpecJson;
        final String finalUpdatedMatteKey = updatedMatteKey;

        // 3단계(짧은 쓰기 TX): 상태·버전 재검증 + DB 갱신 + 신규 videoUrl 포함 응답 반환
        String[] oldKeyToDelete = { null };
        ContentRequestResponseDto response;
        try {
            response = txTemplate.execute(status -> {
                User actor = loadActiveUser(actorId);
                RequestRow lockedRow = loadRequestRowForUpdate(requestId);
                enforceCanView(actor, lockedRow);
                requirePostProductionAccess(actor, lockedRow, false);
                if (lockedRow.currentVersion() != version) {
                    throw new ApiException(HttpStatus.CONFLICT, "STALE_VERSION",
                            "자막 반영 중 최신 버전이 변경되었습니다. 화면을 새로고침해 주세요.");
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
                                    + "video_s3_key = ?, video_url = ?, "
                                    + "matte_video_key = COALESCE(?, matte_video_key), "
                                    + "motion_spec_json = COALESCE(CAST(? AS jsonb), motion_spec_json), "
                                    + "speech_qa_json = COALESCE(CAST(? AS jsonb), speech_qa_json) "
                                    + "WHERE request_id = ? AND version = ?",
                            toJson(cuesToPersist), versionNote, res.videoStorageKey(), res.videoPublicUrl(),
                            finalUpdatedMatteKey, finalUpdatedMotionSpecJson, speechQaJsonToPersist,
                            requestId, version);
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
                            "UPDATE video_versions SET cues_json = ?::jsonb, note = ?, "
                                    + "speech_qa_json = COALESCE(CAST(? AS jsonb), speech_qa_json) "
                                    + "WHERE request_id = ? AND version = ?",
                            toJson(cuesToPersist), versionNote, speechQaJsonToPersist, requestId, version);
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

    /**
     * 검수 대기({@code REVIEW_PENDING}) 영상을 최종 승인({@code PUBLISH_PENDING}) 또는 반려({@code REJECTED}) 처리합니다.
     *
     * <p>내부 통제 규칙:
     * <ul>
     *   <li>비관리자 요청자가 본인이 신청한 영상을 직접 승인하는 자기 승인({@code SELF_APPROVAL_FORBIDDEN})을 차단합니다.</li>
     *   <li>반려 시 반려 사유 코드와 4자 이상의 수정 안내 의견이 필수입니다.</li>
     *   <li>승인 시 요청자·관리자에게 배포 대기 알림을, 반려 시 요청자에게 수정 요청 알림을 발송합니다.</li>
     * </ul>
     */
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
        // 직무 분리(SoD): 관리자를 제외한 계정은 본인 요청 영상의 자기 승인을 원천 차단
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
                    "‘" + row.title() + "’ 영상이 최종 승인되었습니다. 완성 영상 보관함에서 MP4를 내려받을 수 있습니다.",
                    "/requests/" + requestId + "/review");
            notificationService.notifyRoles(
                    List.of(UserRole.ADMIN),
                    "검수 승인 완료: ‘" + row.title() + "’ 영상을 완성 영상 보관함에서 다운로드할 수 있습니다.",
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
     * S06 부분 재생성 / 1차→2차 텍스트 지시 전체·연속 수정 (v2.21 3단계 txTemplate 분리).
     * <ul>
     *   <li><b>진입 가드</b>: {@code activePartialRegenRequests}로 동일 요청 동시 재생성 LLM/과금 경합을 409 차단합니다.</li>
     *   <li><b>1단계(짧은 읽기 TX)</b>: 권한·상태·재사용 컷 해상도/비율 호환성·예산 사전 검증 및 LLM 입력 스냅샷 로드({@code system_policies} 전역 락 미점유)</li>
     *   <li><b>2단계(TX 밖)</b>: 20~240초 걸릴 수 있는 로컬/외부 LLM 시안 개정 또는 컷 수정 지시 영문 정제를 DB 커넥션 없이 수행</li>
     *   <li><b>3단계(짧은 쓰기 TX)</b>: 행 잠금·6개 필드 낙관적 충돌 재확인({@code VERSION_CONFLICT})·최종 예산 락·{@code proposal_scenes}/이력 반영 및 워커 잡 등록</li>
     * </ul>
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

    /** 부분·연속 재생성 3단계 트랜잭션 분리 실행 본체 */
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
                    targetStep, row.durationSec(), generatedCuts, targetScenes, targetRes, row.videoModel());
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

            String latestSpeechQaJson = null;
            if (isIterativeFullRevision) {
                List<String> qaRows = jdbcTemplate.queryForList(
                        "SELECT speech_qa_json::text FROM video_versions WHERE request_id = ? AND version = ?",
                        String.class, requestId, row.currentVersion());
                if (!qaRows.isEmpty()) {
                    latestSpeechQaJson = qaRows.get(0);
                }
            }

            return new PartialRegenPrecheck(
                    row.title(), row.dept(), row.durationSec(), row.aspectRatio(),
                    row.status(), row.resolution(), row.updatedAt(),
                    row.currentVersion(), nextVersion, targetRes, targetStep,
                    generatedCuts, List.copyOf(targetScenes), projectedAddCost, revisionPrompt,
                    keepProtagonist, isIterativeFullRevision, row.selectedProposalId(),
                    parseClarifyAnswers(row.clarifyAnswersJson()),
                    List.copyOf(currentScenes), List.copyOf(photoContexts), List.copyOf(cutDirectiveInputs),
                    latestSpeechQaJson);
        });

        // 2단계(TX 밖): LLM 호출 수행 (DB 커넥션·전역 락 무점유)
        List<ProposalSceneDto> revisedScenes = List.of();
        Map<Integer, String> refinedCutMap = new LinkedHashMap<>();
        List<String> cutPromptLog = new ArrayList<>();

        if (pre.isIterativeFullRevision() && !pre.currentScenes().isEmpty()) {
            // v2.2 Video-Aware Revision: 직전 버전의 RTX 4090 Vision QA 화면 묘사·결함 및 음성 경고를 자동 주입
            String videoAwareCtx = visualFrameQaService.buildVideoAwareRevisionContext(pre.latestSpeechQaJson());
            String enrichedRevisionPrompt = videoAwareCtx.isBlank()
                    ? pre.revisionPrompt()
                    : pre.revisionPrompt() + "\n\n" + videoAwareCtx;
            revisedScenes = scriptPlannerAdapter.reviseProposalScenes(
                    new ScriptPlannerAdapter.RevisionCommand(
                            requestId, pre.title(), pre.dept(), pre.durationSec(), pre.aspectRatio(),
                            enrichedRevisionPrompt, pre.keepProtagonist(), pre.currentScenes(),
                            pre.clarifyAnswers(), pre.photoContexts()));
            cutPromptLog.add("2차 전체 수정(" + (pre.keepProtagonist() ? "주인공 유지" : "새 인물") + "): "
                    + truncate(pre.revisionPrompt(), 160));
        } else if (!pre.cutDirectiveInputs().isEmpty()) {
            // v5.0: Plan A 단컷 재생성에도 RTX 4090 Vision/수험생 심사 QA 맥락을 자동 주입
            String videoAwareCtx = visualFrameQaService.buildVideoAwareRevisionContext(pre.latestSpeechQaJson());
            for (CutDirectiveInput inp : pre.cutDirectiveInputs()) {
                String enrichedDir = videoAwareCtx.isBlank()
                        ? inp.cleanedDir()
                        : inp.cleanedDir() + " (참고 QA 진단: " + truncate(videoAwareCtx.replace('\n', ' '), 320) + ")";
                String refinedDir = scriptPlannerAdapter.refineCutRevisionDirective(
                        new ScriptPlannerAdapter.CutDirectiveCommand(
                                requestId, pre.dept(), inp.sceneNo(),
                                inp.existingNarration(), inp.existingPrompt(), enrichedDir));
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
            // 2단계 LLM 호출 동안 다른 요청이 상태·버전·길이·해상도·시안을 바꿨는지 낙관적 충돌 검증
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
                    pre.targetStep(), row.durationSec(), pre.generatedCuts(), pre.targetScenes(), pre.targetRes(), row.videoModel());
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
                                    + "speaker = COALESCE(CAST(? AS text), ps.speaker), speaker_label = ?, "
                                    + "photo_id = COALESCE(CAST(? AS text), ps.photo_id), "
                                    + "image_url = COALESCE(?, ps.image_url) "
                                    + "FROM request_proposals rp "
                                    + "WHERE ps.proposal_id = rp.id AND rp.request_id = ? "
                                    + "AND ps.proposal_id = ? AND ps.scene_no = ?",
                            truncate(sc.label(), 80),
                            truncate(sc.narrationKo(), 200),
                            safeVis,
                            sc.speaker(),
                            sc.speakerLabel() == null ? null : truncate(sc.speakerLabel(), 40),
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

    /**
     * 부분 재생성 대상 단계와 실제 신규 렌더링 컷 수({@code generatedCuts})를 기준으로 예상 추가 AI 비용(USD)을 산출합니다.
     *
     * <p>{@code SUBTITLE}/{@code COMPOSE}는 FFmpeg 로컬 작업이므로 $0이며,
     * 클립 생성이 필요한 경우 {@code 컷 수 × 5초 × Kling 해상도별 초당 단가}로 계산하고 {@code SCRIPT} 재실행 시 $0.01을 가산합니다.
     */
    private BigDecimal calculatePartialRegenCost(
            PipelineStep targetStep,
            int totalDurationSec,
            int generatedCuts,
            List<Integer> targetScenes,
            VideoResolution resolution,
            String videoModel
    ) {
        if (targetStep == PipelineStep.SUBTITLE || targetStep == PipelineStep.COMPOSE) {
            return BigDecimal.ZERO;
        }
        BigDecimal ratePerSec = aiProperties.getKling().ratePerSecUsd(resolution, videoModel);
        int regenSec = generatedCuts > 0
                ? generatedCuts * 5
                : (targetStep == PipelineStep.CLIPS && !targetScenes.isEmpty() ? targetScenes.size() * 5 : totalDurationSec);
        BigDecimal clipCost = regenSec <= 0
                ? BigDecimal.ZERO
                : ratePerSec.multiply(BigDecimal.valueOf(regenSec)).setScale(2, RoundingMode.HALF_UP);
        return targetStep == PipelineStep.SCRIPT ? clipCost.add(new BigDecimal("0.01")) : clipCost;
    }

    /**
     * 특정 영상 버전의 MP4 로컬 다운로드용 단기 서명 URL과 안전한 논리 파일명을 발급하고 감사 로그를 기록합니다.
     */
    @Transactional
    public DownloadUrlResponseDto getDownloadUrl(Long actorId, Long requestId, int version) {
        User actor = loadActiveUser(actorId);
        RequestRow row = loadRequestRow(requestId);
        boolean isOwnerApproved = actor.getId().equals(row.requesterId())
                && (row.status() == RequestStatus.PUBLISH_PENDING || row.status() == RequestStatus.PUBLISHED);
        if (!isOwnerApproved && !policyService.hasPermission(actor.getRole(), RolePermissionsDto.FEATURE_DOWNLOAD_MP4)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "MP4_DOWNLOAD_FORBIDDEN",
                    "미승인 영상 파일(MP4) 로컬 다운로드는 관리자 또는 다운로드 권한이 부여된 계정만 수행할 수 있습니다. 승인 완료 후에는 작성자 본인도 바로 다운로드할 수 있습니다.");
        }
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
        // Content-Disposition 헤더 인젝션·BiDi 스푸핑·OS 금지 경로 문자를 제거해 안전한 파일명 생성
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
    // 10. 내부 도우미 — 권한(RBAC) · 입력 검증 · 상태 전이
    // =========================================================================

    /**
     * 현재 설정된 LLM 제공자 기준으로 AI 3안 시안 생성 1회 예상 비용(USD)을 반환합니다.
     * 로컬 Ollama는 무료($0), 외부 상용 LLM은 사전 예산 점검용 추정 단가($0.01)를 사용합니다.
     */
    private BigDecimal estimatedProposalCost() {
        String provider = aiProperties.getLlm().getProvider();
        if (provider == null || "ollama".equalsIgnoreCase(provider.trim())) {
            return BigDecimal.ZERO;
        }
        return PROPOSAL_GENERATION_EST_COST;
    }

    /** 관리자 또는 검수 권한({@code FEATURE_REVIEW_VIDEO})을 가진 검수자라면 전사 요청 열람을 허용합니다. */
    private boolean canViewAllRequests(User actor) {
        if (actor.getRole() == UserRole.ADMIN) {
            return true;
        }
        return actor.getRole() == UserRole.REVIEWER
                && policyService.hasPermission(actor.getRole(), RolePermissionsDto.FEATURE_REVIEW_VIDEO);
    }

    /** 활성 상태인 사용자 계정을 로드하고, 미존재·비활성 계정이면 401을 반환합니다. */
    private User loadActiveUser(Long userId) {
        return userRepository.findById(userId)
                .filter(User::isActive)
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED",
                        "로그인이 필요합니다."));
    }

    /** 현재 역할에 영상 요청 생성·수정 권한({@code FEATURE_CREATE_REQUEST})이 있는지 검증합니다. */
    private void requireCreatorRole(User actor) {
        if (!policyService.hasPermission(actor.getRole(), RolePermissionsDto.FEATURE_CREATE_REQUEST)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "현재 역할에는 영상 요청을 생성하거나 수정할 권한이 없습니다.");
        }
    }

    /** 현재 역할에 영상 검수·자막 교정·부분 재생성 권한({@code FEATURE_REVIEW_VIDEO})이 있는지 검증합니다. */
    private void requireReviewerOrAdmin(User actor) {
        if (!policyService.hasPermission(actor.getRole(), RolePermissionsDto.FEATURE_REVIEW_VIDEO)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "현재 역할에는 검수 작업을 수행할 권한이 없습니다.");
        }
    }

    /**
     * v5.0 $0 후편집(자막·TVCF 리마스터·멀티포맷 변환·AI QA) 셀프서비스 권한 검증.
     * <ul>
     *   <li>최종 승인/반려(SoD)는 여전히 {@code REVIEWER/ADMIN} 전용이지만, Kling 비용이 들지 않는 $0 후편집과 AI QA는
     *       <b>요청 작성자 본인(REQUESTER)</b>도 {@code REVIEW_PENDING} 상태에서 직접 다듬을 수 있도록 개방합니다.</li>
     *   <li>{@code REVIEWER/ADMIN}은 승인 완료({@code PUBLISH_PENDING/PUBLISHED}) 후에도 $0 리마스터 및 멀티포맷 변환이 가능합니다.</li>
     * </ul>
     */
    private void requirePostProductionAccess(User actor, RequestRow row, boolean allowOwnerAfterApproval) {
        boolean isReviewerOrAdmin = policyService.hasPermission(actor.getRole(), RolePermissionsDto.FEATURE_REVIEW_VIDEO);
        boolean isOwner = actor.getId().equals(row.requesterId());
        if (!isReviewerOrAdmin && !isOwner) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "본인이 작성한 영상 또는 검수 권한이 있는 계정만 무료 리마스터를 실행할 수 있습니다.");
        }
        if (row.status() == RequestStatus.REVIEW_PENDING) {
            return;
        }
        boolean postApprovedStatus = row.status() == RequestStatus.PUBLISH_PENDING
                || row.status() == RequestStatus.PUBLISHED;
        if (postApprovedStatus && (isReviewerOrAdmin || (allowOwnerAfterApproval && isOwner))) {
            return;
        }
        throw new ApiException(HttpStatus.CONFLICT, "NOT_IN_REVIEW",
                "검수 대기 상태(또는 승인 완료 영상의 관리자/작성자 멀티포맷 변환)에서만 무료 리마스터를 수행할 수 있습니다.");
    }

    /** v5.0 자막 큐 검증·정규화 공용 헬퍼 ({@code updateSubtitles} 및 통합 {@code recomposeMotion} 공용). */
    private List<SubtitleCueDto> validateAndNormalizeCues(List<SubtitleCueDto> rawCues, int durationSec) {
        List<SubtitleCueDto> normalized = new ArrayList<>();
        double prevEndSec = 0.0;
        for (int i = 0; i < rawCues.size(); i++) {
            SubtitleCueDto cue = rawCues.get(i);
            if (cue == null) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_SUBTITLE_TEXT",
                        (i + 1) + "컷 자막 항목이 비어 있습니다.");
            }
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
            String text = rawText.replaceAll("[\\u3000\\u00A0]+", " ").strip();
            String visibleText = text
                    .replaceAll("\\{[^}]*\\}", "")
                    .replaceAll("<[^>]*>", "")
                    .replaceAll("[<>{}\\\\]", "")
                    .strip();
            if (text.isEmpty() || text.length() > 60 || visibleText.isEmpty()) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_SUBTITLE_TEXT",
                        (i + 1) + "컷 자막은 서식 태그 제외 1~60자 사이로 입력해 주세요.");
            }
            String cleanSceneLabel = rawLabel
                    .replaceAll("[\\r\\n\\t]+", " ")
                    .replaceAll("[\\s\\u3000\\u00A0]+", " ")
                    .strip();
            if (cleanSceneLabel.isEmpty()) {
                cleanSceneLabel = (i + 1) + "컷";
            } else if (cleanSceneLabel.length() > 60) {
                cleanSceneLabel = cleanSceneLabel.substring(0, 60).strip();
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
            if (roundedEnd > durationSec + 0.6) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_SUBTITLE_TIMECODE",
                        (i + 1) + "컷 종료 시점(" + roundedEnd + "초)이 영상 길이(" + durationSec + "초)를 초과합니다.");
            }
            prevEndSec = roundedEnd;
            normalized.add(new SubtitleCueDto(i + 1, roundedStart, roundedEnd, cleanSceneLabel, text, speaker));
        }
        return List.copyOf(normalized);
    }

    /** v5.0 기존 요청/버전 {@code motionSpec}과 신규 수정값을 깊게 병합해 색보정·1080p·비트·엔딩카드 손실을 방지합니다. */
    private Map<String, Object> mergeMotionSpec(
            String rowMotionSpecJson,
            String versionMotionSpecJson,
            Map<String, Object> incomingOverride,
            Map<String, String> endingCardOverride,
            Boolean foleyEnabledOverride
    ) {
        Map<String, Object> merged = new LinkedHashMap<>();
        merged.putAll(tvcfMotionOrchestratorService.parseMotionSpecJson(rowMotionSpecJson));
        merged.putAll(tvcfMotionOrchestratorService.parseMotionSpecJson(versionMotionSpecJson));
        if (incomingOverride != null && !incomingOverride.isEmpty()) {
            for (Map.Entry<String, Object> entry : incomingOverride.entrySet()) {
                String key = entry.getKey();
                Object val = entry.getValue();
                if (key == null || val == null || !ALLOWED_MOTION_SPEC_KEYS.contains(key)) {
                    continue;
                }
                // v6.1 CSS 인젝션·Chromium Blind SSRF 차단: accentColor는 엄격 #RRGGBB Hex만 허용
                if ("accentColor".equals(key)) {
                    String hex = String.valueOf(val).trim();
                    if (STRICT_HEX_COLOR_PATTERN.matcher(hex).matches()) {
                        merged.put(key, hex);
                    }
                    continue;
                }
                if (("deptBadge".equals(key) || "brandTitle".equals(key) || "colorLook".equals(key))
                        && val instanceof String sv) {
                    merged.put(key, truncate(sv.trim(), 80));
                    continue;
                }
                if ("beats".equals(key) && val instanceof List<?> rawBeats) {
                    merged.put(key, rawBeats.size() > 8 ? rawBeats.subList(0, 8) : rawBeats);
                    continue;
                }
                merged.put(key, val);
            }
        }
        if (endingCardOverride != null && !endingCardOverride.isEmpty()) {
            Map<String, String> ec = new LinkedHashMap<>(extractEndingCardMap(merged));
            for (Map.Entry<String, String> entry : endingCardOverride.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    String k = entry.getKey().trim();
                    String cleanVal = entry.getValue().trim();
                    if ("accentColor".equals(k)) {
                        if (cleanVal.isEmpty()) {
                            ec.remove(k);
                        } else if (STRICT_HEX_COLOR_PATTERN.matcher(cleanVal).matches()) {
                            ec.put(k, cleanVal);
                        }
                        continue;
                    }
                    if (!Set.of("badge", "headline", "subline", "cta").contains(k)) {
                        continue;
                    }
                    if (cleanVal.isEmpty()) {
                        ec.remove(k);
                    } else {
                        ec.put(k, truncate(cleanVal, 120));
                    }
                }
            }
            if (!ec.isEmpty()) {
                merged.put("endingCard", ec);
            } else {
                merged.remove("endingCard");
            }
        }
        // 기존 저장분에서도 비정상 accentColor가 내려오지 않도록 최종 정화
        if (merged.get("accentColor") != null
                && !STRICT_HEX_COLOR_PATTERN.matcher(String.valueOf(merged.get("accentColor")).trim()).matches()) {
            merged.remove("accentColor");
        }
        if (foleyEnabledOverride != null) {
            merged.put("foleyEnabled", foleyEnabledOverride);
        }
        return merged;
    }

    private static Map<String, String> extractEndingCardMap(Map<String, Object> spec) {
        if (spec == null || !(spec.get("endingCard") instanceof Map<?, ?> raw)) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                String v = entry.getValue().toString().trim();
                if (!v.isEmpty()) {
                    out.put(entry.getKey().toString().trim(), v);
                }
            }
        }
        return out;
    }

    private static AspectRatioCode resolveVersionAspectRatio(Map<String, Object> spec, AspectRatioCode fallback) {
        if (spec != null && spec.get("aspectRatio") instanceof String s) {
            if ("9:16".equals(s.trim())) return AspectRatioCode.PORTRAIT_9_16;
            if ("16:9".equals(s.trim())) return AspectRatioCode.LANDSCAPE_16_9;
        }
        return fallback == null ? AspectRatioCode.LANDSCAPE_16_9 : fallback;
    }

    /** v6.0.1: 멀티포맷(16:9 + 9:16) 공존 시 요청 버전이 자기 화면비에서 가장 최신 버전인지 판별합니다. */
    private boolean isLatestVersionForItsAspect(
            Long requestId,
            int version,
            String knownVerSpecJson,
            AspectRatioCode requestDefaultAspect
    ) {
        List<Map<String, Object>> allVers = jdbcTemplate.queryForList(
                "SELECT version, motion_spec_json::text AS motion_spec_json FROM video_versions WHERE request_id = ?",
                requestId);
        AspectRatioCode targetAspect = null;
        if (knownVerSpecJson != null) {
            targetAspect = resolveVersionAspectRatio(
                    tvcfMotionOrchestratorService.parseMotionSpecJson(knownVerSpecJson), requestDefaultAspect);
        } else {
            for (Map<String, Object> r : allVers) {
                if (((Number) r.get("version")).intValue() == version) {
                    targetAspect = resolveVersionAspectRatio(
                            tvcfMotionOrchestratorService.parseMotionSpecJson((String) r.get("motion_spec_json")),
                            requestDefaultAspect);
                    break;
                }
            }
        }
        if (targetAspect == null) {
            return false;
        }
        int maxForAspect = version;
        for (Map<String, Object> r : allVers) {
            int v = ((Number) r.get("version")).intValue();
            AspectRatioCode va = resolveVersionAspectRatio(
                    tvcfMotionOrchestratorService.parseMotionSpecJson((String) r.get("motion_spec_json")),
                    requestDefaultAspect);
            if (va == targetAspect && v > maxForAspect) {
                maxForAspect = v;
            }
        }
        return version >= maxForAspect;
    }

    private static String normalizeProposalSpeaker(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        if ("NARRATOR".equals(upper) || "A".equals(upper) || "B".equals(upper)) {
            return upper;
        }
        return null;
    }

    /** 전사 열람 권한이 없는 사용자는 본인이 작성한 요청만 열람할 수 있도록 강제합니다. */
    private void enforceCanView(User actor, RequestRow row) {
        if (!canViewAllRequests(actor) && !actor.getId().equals(row.requesterId())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "본인이 등록한 요청만 열람할 수 있습니다.");
        }
    }

    /** 요청 편집 권한(작성자 본인 또는 관리자)과 편집 가능 상태({@code DRAFT/PROPOSAL_READY/REJECTED})를 검증합니다. */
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

    /**
     * 요청 생성·수정 페이로드의 필수값, 허용 길이(10~30초), 수동 대본 길이 상한, 첨부 사진 수(최대 6장)를
     * 검증하고 누락된 옵션에 기본값을 채운 {@link ValidatedUpsert}를 반환합니다.
     */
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
        BgmPresetCode bgmPreset = dto.bgmPreset() == null ? BgmPresetCode.NONE : dto.bgmPreset();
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
                ? SubtitleStyleCode.CINEMA_WHITE : dto.subtitleStyle();
        TvcfTemplateCode tvcfTemplate = dto.tvcfTemplate() == null
                ? TvcfTemplateCode.NONE : dto.tvcfTemplate();
        Map<String, Object> motionSpec = dto.motionSpec() == null ? Map.of() : dto.motionSpec();
        String normalizedModel = AiPipelineProperties.KlingProperties.normalizeRequestedModel(dto.videoModel());
        String videoModel = normalizedModel != null ? normalizedModel : "kling-4.0";

        if (dto.photos() != null && dto.photos().size() > 6) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "TOO_MANY_PHOTOS",
                    "사진은 최대 6장까지 첨부할 수 있습니다.");
        }

        return new ValidatedUpsert(
                title, dept, purpose, durationSec, resolution, aspectRatio, bgmPreset,
                scriptMode, scriptText, ttsVoice, subtitleStyle, desiredDate, tvcfTemplate, motionSpec, videoModel);
    }

    /** 생성 시 요청 상태를 정규화합니다. 클라이언트가 {@code GENERATING}을 보내도 워커 큐 진입 규칙에 따라 {@code QUEUED}로 강제 변환합니다. */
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

    /** 수정 API에서 허용하는 상태 전이({@code DRAFT/PROPOSAL_READY/QUEUED})만 통과시키고 {@code GENERATING}은 {@code QUEUED}로 정규화합니다. */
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

    // =========================================================================
    // 11. 내부 도우미 — 비용 가드레일 · 월 예산 원자 집계
    // =========================================================================

    /**
     * 전체 영상 제작({@code FULL}) 큐 등록 직전, 해상도별 Kling 초당 단가 × 영상 길이로 예상 비용을 산출해
     * 요청당 상한 및 당월 월 예산 한도를 직렬화 검증합니다.
     */
    private void enforceBudgetBeforeEnqueue(
            BigDecimal currentRequestCost,
            VideoResolution resolution,
            String videoModel,
            int durationSec,
            SystemPolicyDto policy
    ) {
        BigDecimal ratePerSec = aiProperties.getKling().ratePerSecUsd(resolution, videoModel);
        BigDecimal estClipCost = ratePerSec.multiply(BigDecimal.valueOf(durationSec))
                .setScale(2, RoundingMode.HALF_UP);
        enforceBudgetDelta(currentRequestCost, estClipCost, policy);
    }

    /**
     * 장기 LLM 호출 전 1단계 사전 점검용 락 없는(lock-free) 예산 검증.
     *
     * <p>{@code system_policies(1)} 행 락을 잡지 않으므로 동시 요청 경합은 3단계 {@link #enforceBudgetDelta}에서
     * 최종 직렬화하며, 여기서는 명백한 예산 초과 요청이 불필요한 LLM 추론을 실행하지 않도록 빠르게 차단합니다.
     */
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

    /**
     * 큐 등록 또는 과금 직전 최종 예산 가드레일({@code system_policies(1) FOR UPDATE} 직렬화).
     *
     * <p>단일 정책 행을 비관적 잠금으로 직렬화하고 DB의 최신 {@code cost_limit_usd}/{@code monthly_budget_usd}를
     * 다시 읽어, 다수의 동시 요청이 월 예산 잔여분을 동시에 통과해 예산을 초과하는 레이스 컨디션을 원천 차단합니다.
     */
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

    /**
     * KST 기준 이번 달 1일 00:00 이후 실제 집행된 AI 누적 비용(USD)을 집계합니다.
     *
     * <p>요청 삭제 후에도 영구 보존되는 Append-only {@code ai_cost_ledger} 합계와
     * 라이브 테이블(당월 생성 요청 + 전월 생성 요청의 당월 컷 과금) 합계 중 최댓값을 취해
     * 요청 삭제로 월 예산을 초기화하는 우회를 차단합니다.
     */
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

    /**
     * 단일 MVCC 스냅샷으로 당월 누적 실발생(원장 포함) + 월 경계 포함 전체 활성 잡({@code QUEUED/RUNNING})의
     * 미집행 예약액({@code 예상 비용 - 현재 버전 기집행액})을 원자적으로 합산합니다 (QA10 P1-10 · QA13 P2-9).
     */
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
                        + "         j.target_scene_nos_json::text AS scene_nos, j.resolution, r.duration_sec, r.video_model, "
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
                        + "       a.scene_nos, a.resolution, a.duration_sec, a.video_model, a.prior_done_cuts, a.version_billed_usd "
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
            String jobVideoModel = job.get("video_model") == null ? null : String.valueOf(job.get("video_model"));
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
                estimated = calculatePartialRegenCost(step, durationSec, estGeneratedCuts, sceneNos, res, jobVideoModel);
            } else if (targetStepRaw != null && (PipelineStep.SUBTITLE.name().equals(targetStepRaw)
                    || PipelineStep.COMPOSE.name().equals(targetStepRaw))) {
                estimated = BigDecimal.ZERO;
            } else {
                BigDecimal rate = aiProperties.getKling().ratePerSecUsd(res, jobVideoModel);
                estimated = rate.multiply(BigDecimal.valueOf(durationSec)).setScale(2, RoundingMode.HALF_UP);
            }
            BigDecimal remaining = estimated.subtract(alreadyBilled);
            if (remaining.compareTo(BigDecimal.ZERO) > 0) {
                reservedTotal = reservedTotal.add(remaining);
            }
        }
        return monthlySpent.add(reservedTotal);
    }

    // =========================================================================
    // 12. 내부 도우미 — 문서 · 사진 · 시안 동기화 및 교차 사용자 보안/데드락 방지
    // =========================================================================

    /**
     * 요청 최초 생성 시 JSON으로 함께 전달된 참고 문서 메타(최대 3건, 문서당 팩트 최대 10건)를 저장합니다.
     * (실제 파일 업로드 기반 문서는 {@link #uploadDocument} 경로를 사용합니다.)
     */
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

    /** 첨부 사진 목록을 {@code request_assets}에 동기화하고 제거된 미참조 파일을 즉시 정리합니다. */
    private Map<String, String> syncPhotos(User actor, Long requestId, List<RequestPhotoDto> photos) {
        return syncPhotos(actor, requestId, photos, null);
    }

    /**
     * 요청의 첨부 사진 목록(최대 6장)을 {@code request_assets}와 동기화하고
     * {@code (클라이언트 임시/기존 ID -> DB 확정 photoId)} 매핑을 반환합니다.
     *
     * <p>핵심 규칙:
     * <ul>
     *   <li>{@code blob:} 미리보기 URL은 무시하고, 로컬/외부 URL은 서명 쿼리를 제거한 뒤 {@link #isSafeImageUrl}과
     *       {@link #assertPhotoStorageKeyAllowed}로 SSRF·교차 사용자 하이재킹을 검증합니다.</li>
     *   <li>기존 사진 교체 시 동일 요청의 {@code proposal_scenes.image_url}을 즉시 동기화하고, 삭제된 사진은
     *       {@code proposal_scenes}의 참조를 비워 서명 URL 잔존·고아 파일 누수를 차단합니다.</li>
     *   <li>{@code deferredRemovedKeys}가 주어지면 {@code syncProposals}가 구 참조를 정리한 뒤 일괄 삭제할 수 있도록 수집만 수행합니다.</li>
     * </ul>
     */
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

    /** 제거된 사진 키 중 더 이상 어느 테이블에서도 참조하지 않는 키만 {@code uploaded_media}와 디스크(커밋 후)에서 정리합니다. */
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

    /**
     * 교차 트랜잭션 AB-BA 데드락 방지용 {@code uploaded_media} 통합 선잠금 도우미.
     *
     * <p>기존 {@code request_assets}, 신규 {@code incomingPhotos}, {@code incomingProposals} 내 씬 이미지에서
     * 모든 {@code photos/*} 스토리지 키를 수집한 뒤 사전순(오름차순)으로 정렬하여 {@code FOR UPDATE} 잠금을 일괄 획득합니다.
     */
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

    /** 첨부 사진 목록의 URL 안전성({@link #isSafeImageUrl}), 오름차순 행 잠금, 교차 사용자 소유권을 일괄 검증합니다. */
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
     * 로컬 저장 사진({@code /api/v1/files/photos/...}) 첨부 시 교차 사용자 {@code storage_key} 하이재킹·HMAC 서명 오라클·무단 삭제를 차단합니다 (QA13 P0-1).
     *
     * <p>허용 조건: 관리자이거나, 시스템 내부 자동참조({@code photos/autoref_*})가 아닌 키 중에서
     * ① 현재 요청에 이미 첨부된 자산 ② 본인이 업로드한 {@code uploaded_media} ③ 본인 작성 타 요청의 자산 중 하나에 해당해야 합니다.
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
        // 관리자가 활성 시나리오 프리셋(V11)에 등록해 둔 공용 프리셋 사진은 모든 로그인 사용자 첨부 허용
        Integer presetSharedPhoto = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM scenario_presets sp WHERE sp.active = TRUE AND EXISTS ("
                        + "SELECT 1 FROM jsonb_array_elements(sp.preset_photos_json) elem "
                        + "WHERE elem->>'imageUrl' = ?)",
                Integer.class, "/api/v1/files/" + normalizedKey);
        if (presetSharedPhoto != null && presetSharedPhoto > 0) {
            return;
        }
        throw new ApiException(HttpStatus.FORBIDDEN, "PHOTO_ACCESS_DENIED",
                "본인이 업로드했거나 권한이 있는 사진만 첨부할 수 있습니다.");
    }

    /**
     * 요청의 3안 시안({@code request_proposals})과 컷 목록({@code proposal_scenes})을 전량 교체 동기화하고,
     * 서버 결정적 ID({@code req-{requestId}-prop-{code}})로 매핑된 선택 시안 ID를 반환합니다.
     *
     * <p>검증 항목: 시안 코드(A/B/C) 중복, 요청 길이 대비 최대 컷 수 초과, 장면 번호 범위·중복,
     * 컷 이미지 {@code photos/*} 소유권, 컷당 3~5초 길이 클램핑, 영문 프롬프트 안전 정규화.
     */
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
                    // 가변 비트 길이 지원 (3~12초, V1 CHECK 3~15초 이내)
                    int dur = sc.durationSec() == null ? 5 : Math.max(3, Math.min(12, sc.durationSec()));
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
                    String safeSpeaker = sc.speaker() == null || sc.speaker().isBlank()
                            ? null : truncate(sc.speaker().trim(), 32);
                    String safeSpeakerLabel = sc.speakerLabel() == null || sc.speakerLabel().isBlank()
                            ? null : truncate(sc.speakerLabel().trim(), 40);
                    jdbcTemplate.update(
                            "INSERT INTO proposal_scenes ("
                                    + "proposal_id, scene_no, duration_sec, time_range_label, label, bg, "
                                    + "image_url, narration_ko, visual_prompt_en, photo_id, speaker, speaker_label"
                                    + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                            scopedId,
                            sc.sceneNo(),
                            (short) dur,
                            truncate(sc.timeRangeLabel() == null ? "00:00~00:05" : sc.timeRangeLabel(), 32),
                            truncate(sc.label() == null ? "장면 " + sc.sceneNo() : sc.label(), 120),
                            safeColor(sc.bg()),
                            safeSceneImg,
                            sc.narrationKo() == null ? "" : sc.narrationKo(),
                            safePrompt,
                            mappedPhotoId,
                            safeSpeaker,
                            safeSpeakerLabel);
                }
            }
        }
        return mappedSelected;
    }

    // =========================================================================
    // 13. 내부 도우미 — 파이프라인 잡 · 단계 · 고아 파일 정리 · 멱등성 · SSRF 방어
    // =========================================================================

    /** 파이프라인 5단계({@code job_steps})를 {@code PENDING} 상태로 생성 또는 초기화합니다. */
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

    /** 동일 요청에 이미 대기 중({@code QUEUED})이거나 실행 중({@code RUNNING})인 잡이 있으면 409 충돌을 발생시킵니다. */
    private void ensureNoActivePipelineJob(Long requestId) {
        Integer activeCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM pipeline_jobs WHERE request_id = ? AND status IN ('QUEUED', 'RUNNING')",
                Integer.class, requestId);
        if (activeCount != null && activeCount > 0) {
            throw new ApiException(HttpStatus.CONFLICT, "JOB_ALREADY_ACTIVE",
                    "이미 대기 중이거나 실행 중인 제작 작업이 있습니다.");
        }
    }

    /** 해당 요청의 지정 버전이 이미 완성 영상({@code video_versions})을 보유하고 있는지 확인합니다. */
    private boolean hasExistingVideoVersion(Long requestId, int version) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM video_versions WHERE request_id = ? AND version = ?",
                Integer.class, requestId, version);
        return count != null && count > 0;
    }

    /** 선택 시안의 실제 컷 수(미선택·비어 있으면 영상 길이 기준 기본 컷 수)를 반환합니다. */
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

    /** 영상 길이(초)에 대응하는 표준 5초 컷 개수(최소 2컷 ~ 최대 6컷)를 계산합니다. */
    private static int cutCountForDuration(int durationSec) {
        return Math.max(2, Math.min(6, durationSec / 5));
    }

    /**
     * 삭제 후보 스토리지 키 목록 중 7개 참조 테이블(문서·사진·영상·컷·원본추적·커버썸네일·시안컷) 어디에도
     * 남아 있지 않은 완전히 미참조된 키만 골라 반환합니다.
     * ({@code photos/*} 키는 오름차순 {@code uploaded_media FOR UPDATE} 잠금 아래 판정해 동시 첨부와 경합을 막습니다.)
     */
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
                            + "(SELECT COUNT(*) FROM video_versions WHERE matte_video_key = ?) + "
                            + "(SELECT COUNT(*) FROM job_cut_tasks WHERE clip_s3_key = ?) + "
                            + "(SELECT COUNT(*) FROM pipeline_jobs WHERE source_video_key = ?) + "
                            + "(SELECT COUNT(*) FROM content_requests WHERE thumb_image_url = ?) + "
                            + "(SELECT COUNT(*) FROM proposal_scenes WHERE image_url = ?) + "
                            + "(SELECT COUNT(*) FROM scenario_presets sp WHERE EXISTS ("
                            + "SELECT 1 FROM jsonb_array_elements(sp.preset_photos_json) elem "
                            + "WHERE elem->>'imageUrl' = ?))",
                    Integer.class, key, key, key, key, key, key, publicThumbRef, publicThumbRef, publicThumbRef);
            if (refs == null || refs == 0) {
                unreferenced.add(key);
            }
        }
        return unreferenced;
    }

    /**
     * DB 트랜잭션이 정상 커밋된 직후({@code afterCommit})에만 물리 스토리지 파일을 삭제하도록 예약합니다.
     * 롤백 시 살아 있어야 할 DB 참조의 파일이 먼저 지워지는 사고를 방지합니다.
     */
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

    /**
     * 요청 생성 멱등성 캐시에 신규 항목(TTL 5분, 상한 1,000건)을 기록합니다.
     * 트랜잭션이 커밋되지 않고 롤백되면 {@code afterCompletion}에서 해당 엔트리를 제거해 재시도가 막히지 않게 합니다.
     */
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

    /**
     * 사진·시안 컷 이미지 URL의 보안 화이트리스트 및 SSRF 방어 검증.
     *
     * <p>로컬 파일은 {@code /api/v1/files/photos/}, {@code /samples/campus/}, {@code /samples/}의 단일 안전 파일명만
     * 허용하며 클린 마스터({@code -raw.mp4}) 및 경로 역참조({@code ..})를 차단합니다.
     * 외부 URL은 {@code https://}만 허용하고 사설/루프백/링크로컬/IPv6/8·10·16진수 IP 우회·userinfo·내부 서명 경로를 원천 차단합니다.
     */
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
        if (trimmed.matches("^/api/v1/campus-photos/[A-Za-z0-9._-]{2,120}/(image|thumb)$")) {
            return true;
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

    /** JSON 정수 배열({@code target_scene_nos_json} 등)을 안전하게 역직렬화합니다. */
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

    /** 비동기 영상 제작 워커가 폴링해 소비할 {@code pipeline_jobs(status='QUEUED')} 레코드를 적재합니다. */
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

    // =========================================================================
    // 14. 내부 도우미 — DB 행 조회 · 배치 하이드레이션(7N+1 → O(1)) · 하위 엔티티 로더
    // =========================================================================

    /** {@code content_requests} 단건을 조회하며 없으면 {@code null}을 반환합니다. */
    private RequestRow findRequestRow(Long requestId) {
        List<RequestRow> list = jdbcTemplate.query(
                "SELECT * FROM content_requests WHERE id = ?",
                (rs, rowNum) -> mapRequestRow(rs),
                requestId);
        return list.isEmpty() ? null : list.get(0);
    }

    /** {@code content_requests} 단건을 조회하며 없으면 404({@code REQUEST_NOT_FOUND})를 발생시킵니다. */
    private RequestRow loadRequestRow(Long requestId) {
        RequestRow row = findRequestRow(requestId);
        if (row == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "REQUEST_NOT_FOUND",
                    "영상 요청을 찾을 수 없습니다.");
        }
        return row;
    }

    /** 상태 전이·수정·삭제·검수 전 동시성 경합을 직렬화하기 위해 {@code FOR UPDATE} 배타 행 잠금으로 조회합니다. */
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
     * 다건 목록 하이드레이션 7N+1 쿼리 폭주 해소: {@code request_id = ANY(?)} 7회 고정 배치 조회로 O(1)화 (v2.23).
     *
     * <p>문서·사진·시안헤더·시안컷·진행단계·영상버전(V8 {@code plan_snapshot_json} 포함)·검수이력을
     * 한 번씩만 배치 조회한 뒤 메모리에서 조립하고, 모든 로컬 미디어 URL에는 포털 열람용 HMAC 서명을 부여합니다.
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
                                + "ps.bg, ps.image_url, ps.narration_ko, ps.visual_prompt_en, ps.photo_id, "
                                + "ps.speaker, ps.speaker_label "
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
                            rs.getString("photo_id"),
                            rs.getString("speaker"),
                            rs.getString("speaker_label")));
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

        // 6) video_versions (V8 plan_snapshot_json + V13 motion_spec_json + V14 speech_qa_json 포함)
        jdbcTemplate.query(con -> {
            var ps = con.prepareStatement(
                    "SELECT request_id, version, created_at, video_s3_key, video_url, resolution, "
                            + "cues_json::text AS cues, note, plan_snapshot_json::text AS plan_snapshot, "
                            + "motion_spec_json::text AS motion_spec, speech_qa_json::text AS speech_qa "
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
                    parsePlanSnapshot(rs.getString("plan_snapshot")),
                    parseGenericJsonObject(rs.getString("motion_spec")),
                    parseGenericJsonObject(rs.getString("speech_qa"))));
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
                    extractIncludeEndingCard(row.clarifyAnswersJson()),
                    row.tvcfTemplate(),
                    parseGenericJsonObject(row.motionSpecJson()),
                    row.videoModel()
            ));
        }
        return result;
    }

    /** 단건 요청 행에 7개 하위 연관 컬렉션과 서명된 미디어 URL을 채워 응답 DTO로 변환합니다. */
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
                extractIncludeEndingCard(row.clarifyAnswersJson()),
                row.tvcfTemplate(),
                parseGenericJsonObject(row.motionSpecJson()),
                row.videoModel()
        );
    }

    /** 요청에 첨부된 참고 문서 메타·추출 팩트 목록을 등록순으로 로드합니다. */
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

    /** 요청의 첨부 사진 목록을 {@code sort_order} 순으로 로드하고 포털 열람용 HMAC 서명 URL을 부여합니다. */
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

    /** 첨부 사진 DTO를 AI 프롬프트 코치·시안 기획 어댑터가 이해하는 {@code PhotoContext}(서명 쿼리 제거)로 변환합니다. */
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

    /** 첨부 사진의 AI 컷 자동 배정용 장면 태그 화이트리스트 */
    private static final Set<String> ALLOWED_SCENE_TAGS = Set.of(
            "CAMPUS_AERIAL", "CLASSROOM_LAB", "FACILITY", "CHARACTER", "EVENT"
    );

    /** 허용된 장면 태그 화이트리스트에 속할 때만 대문자 정규화 값을 반환하고 그 외는 {@code null} 처리합니다. */
    private static String normalizeSceneTag(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String upper = raw.trim().toUpperCase(java.util.Locale.ROOT);
        return ALLOWED_SCENE_TAGS.contains(upper) ? upper : null;
    }

    /** 사진 설명 텍스트에서 줄바꿈·NUL 제어 문자를 제거하고 최대 300자로 정리합니다. */
    private static String normalizePhotoDescription(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String clean = raw.replaceAll("[\\r\\n\\u0000]+", " ").trim();
        return clean.isEmpty() ? null : truncate(clean, 300);
    }

    /** 요청의 3안 시안(A/B/C)과 각 시안의 컷 목록({@code proposal_scenes})을 조합해 반환합니다. */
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
                        + "ps.bg, ps.image_url, ps.narration_ko, ps.visual_prompt_en, ps.photo_id, "
                        + "ps.speaker, ps.speaker_label "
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
                                rs.getString("photo_id"),
                                rs.getString("speaker"),
                                rs.getString("speaker_label")));
                    }
                },
                requestId);

        List<ProposalVariantDto> result = new ArrayList<>(headers.size());
        for (ProposalHeader h : headers) {
            result.add(new ProposalVariantDto(h.id(), h.code(), h.name(), h.tone(), scenesByProposal.get(h.id())));
        }
        return result;
    }

    /** 파이프라인 5단계 진행 상태를 {@link #ORDERED_STEPS} 고정 순서로 로드하며, 미등록 단계는 기본 {@code PENDING}으로 채웁니다. */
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

    /** 완성된 영상 버전 목록(v1, v2...)을 자막 큐, V8 {@code planSnapshot}, V13 {@code motionSpec}, V14 {@code speechQa}와 함께 로드합니다. */
    private List<VideoVersionDto> loadVersions(Long requestId) {
        return jdbcTemplate.query(
                "SELECT version, created_at, video_s3_key, video_url, resolution, "
                        + "cues_json::text AS cues, note, plan_snapshot_json::text AS plan_snapshot, "
                        + "motion_spec_json::text AS motion_spec, speech_qa_json::text AS speech_qa "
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
                            parsePlanSnapshot(rs.getString("plan_snapshot")),
                            parseGenericJsonObject(rs.getString("motion_spec")),
                            parseGenericJsonObject(rs.getString("speech_qa")));
                },
                requestId);
    }

    /** 검수 승인·반려·부분 재생성 이력을 최신순으로 로드합니다. */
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

    /** {@code content_requests} ResultSet 1행을 내부 {@link RequestRow} 레코드로 매핑합니다. */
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
                rs.getTimestamp("updated_at").toInstant(),
                TvcfTemplateCode.from(rs.getString("tvcf_template")),
                rs.getString("motion_spec_json"),
                rs.getString("video_model") == null || rs.getString("video_model").isBlank()
                        ? "kling-4.0" : rs.getString("video_model").trim()
        );
    }

    /** 임의 JSONB 객체 문자열을 Map으로 안전하게 역직렬화합니다. */
    private Map<String, Object> parseGenericJsonObject(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = objectMapper.readValue(json, new TypeReference<Map<String, Object>>() {});
            return parsed == null ? Map.of() : parsed;
        } catch (Exception e) {
            return Map.of();
        }
    }

    // =========================================================================
    // 15. 내부 도우미 — JSON/V8 스냅샷/메타 직렬화 · 프롬프트 안전 정규화 · 내부 레코드
    // =========================================================================

    private String toJson(Object value) {
        return objectMapper.writeValueAsString(value);
    }

    /** {@code clarify_answers_json}을 내부 메타 키({@code _*}) 포함 원본 맵 그대로 역직렬화합니다. */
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

    /** 내부 메타 키(_subtitleMode, _keepProtagonist, _endingCard 등)를 제외한 사용자 응답만 반환합니다 (API 10키 상한 호환). */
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

    /** {@code clarify_answers_json} 내부의 {@code _endingCard} 메타 플래그에서 공식 엔딩카드 포함 여부를 추출합니다. */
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

    /**
     * 사용자 10항목 보충 응답과 시스템 내부 메타 키({@code _subtitleMode}, {@code _keepProtagonist}, {@code _endingCard})를
     * 하나의 JSONB 문자열로 병합 직렬화합니다.
     *
     * <p>기존 {@code _*} 메타 키를 먼저 보존하고, 외부 입력의 {@code _*} 키는 무시하여 클라이언트가 내부 메타를
     * 임의 변조하는 경로를 차단합니다.
     */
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

    /** JSON 문자열 배열({@code facts_json}, {@code selected_facts_json})을 안전하게 파싱합니다. */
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

    /** {@code video_versions.cues_json}을 {@link SubtitleCueDto} 리스트(V8 {@code speaker}·구버전 index 보정 포함)로 파싱합니다. */
    private List<SubtitleCueDto> parseCueList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<SubtitleCueDto> raw = objectMapper.readValue(json, new TypeReference<List<SubtitleCueDto>>() {});
            if (raw == null || raw.isEmpty()) {
                return List.of();
            }
            List<SubtitleCueDto> out = new ArrayList<>(raw.size());
            for (int i = 0; i < raw.size(); i++) {
                SubtitleCueDto c = raw.get(i);
                if (c == null) {
                    continue;
                }
                int idx = c.index() >= 1 ? c.index() : (i + 1);
                out.add(new SubtitleCueDto(
                        idx,
                        c.startSec(),
                        c.endSec(),
                        c.sceneLabel() == null || c.sceneLabel().isBlank() ? (idx + "컷") : c.sceneLabel().strip(),
                        c.text() == null ? "" : c.text().strip(),
                        SubtitleCueDto.normalizeSpeaker(c.speaker())
                ));
            }
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    /**
     * V8 {@code video_versions.plan_snapshot_json}을 파싱해 버전별 기획 스냅샷(제목·컷별 나레이션/프롬프트)으로 복원합니다.
     *
     * <p>V8 이전 구버전 영상의 기본값({@code "{}"} / {@code null})이나 빈 스냅샷은 {@code null}로 정규화해
     * 검수실 UI가 불필요한 빈 기획 비교 패널을 렌더링하지 않도록 합니다.
     */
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

    /** PostgreSQL {@code INSERT ... RETURNING} 키홀더에서 생성된 PK {@code id}를 안전하게 추출합니다. */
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

    /** 희망 배포일 문자열(YYYY-MM-DD, 2000~2100년 범위)을 파싱·검증합니다. */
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

    /** 첨부 사진 중 첫 번째 유효·안전 URL을 대표 커버 썸네일 URL(서명 쿼리 제거 상태)로 선택합니다. */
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

    /** 6자리 HEX 색상 코드만 통과시키고 그 외에는 충남도립대학교 기본 네이비({@code #1B365D})로 폴백합니다. */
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

    /** PostgreSQL {@code ILIKE ... ESCAPE '\'} 검색에서 메타문자({@code \}, {@code %}, {@code _})를 이스케이프합니다. */
    private static String escapeLike(String s) {
        return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    /** 공백을 제외한 발화 글자 수를 유니코드 코드포인트 기준으로 정확히 집계합니다(이모지 등 서로게이트 페어 보정). */
    private static int countSpeechChars(String text) {
        String compact = text.replaceAll("\\s+", "");
        return compact.codePointCount(0, compact.length());
    }

    /** 영상 길이(10~30초)별 한국어 자연 발화 속도(초당 약 4.8자)에 따른 수동 대본 공백 제외 최대 글자수 상한을 반환합니다. */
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
        String normalized = kr.cnsu.shortsapi.ai.adapter.LiveScriptPlannerAdapter.stripForbiddenOnScreenText(prompt.trim());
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
            missing.add("no text on screen, no letters, no banners, no placards, no signs, no logos");
        } else if (!lower.contains("no banners") && !lower.contains("no placards")) {
            missing.add("no banners, no placards, no signs");
        }
        if (!lower.contains("no watermark")) {
            missing.add("no watermark");
        }
        if (missing.isEmpty()) {
            return normalized;
        }
        return normalized.replaceAll("[.\\s]+$", "") + ". " + String.join(", ", missing) + ".";
    }

    /** 로컬 경로 접두어 뒤의 단일 파일명이 경로 구분자/역참조 없이 허용 확장자 화이트리스트를 만족하는지 확인합니다. */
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

    /** TTL이 지난 멱등성 캐시 항목을 정리합니다. */
    private void purgeExpiredIdempotency() {
        Instant now = Instant.now();
        idempotencyCache.entrySet().removeIf(e -> now.isAfter(e.getValue().expiresAt()));
    }

    /** 멱등성 캐시 값 레코드(생성된 요청 ID + 만료 시각) */
    private record IdempotentEntry(Long requestId, Instant expiresAt) {}

    /** AI 3안 시안 생성 1단계(짧은 TX)에서 확보해 2단계(LLM) · 3단계(쓰기 TX)로 전달하는 스냅샷 */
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

    /** 특정 컷 수정 지시 영문 정제(2단계 LLM)에 전달할 컷별 원본·지시 입력 */
    private record CutDirectiveInput(
            int sceneNo,
            String existingPrompt,
            String existingNarration,
            String cleanedDir
    ) {}

    /** 부분·연속 재생성 1단계(읽기 TX)에서 수집해 2단계(LLM) · 3단계(쓰기 TX 낙관적 검증)로 전달하는 스냅샷 */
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
            List<CutDirectiveInput> cutDirectiveInputs,
            String latestSpeechQaJson
    ) {}

    /** NUL(\u0000), DEL(0x7F) 및 줄바꿈/탭을 제외한 ASCII 제어 문자 포함 여부를 검사합니다. */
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

    /** {@code request_proposals} 헤더 조회용 내부 레코드 */
    private record ProposalHeader(String id, ProposalCode code, String name, String tone) {}

    /** 요청 생성·수정 입력 검증 완료 후 정규화된 필드 묶음 */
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
            LocalDate desiredPublishDate,
            TvcfTemplateCode tvcfTemplate,
            Map<String, Object> motionSpec,
            String videoModel
    ) {}

    /** {@code content_requests} 테이블 1행 매핑 내부 레코드 */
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
            Instant updatedAt,
            TvcfTemplateCode tvcfTemplate,
            String motionSpecJson,
            String videoModel
    ) {}
}
