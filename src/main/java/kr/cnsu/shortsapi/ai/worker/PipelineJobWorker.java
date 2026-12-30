package kr.cnsu.shortsapi.ai.worker;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import kr.cnsu.shortsapi.admin.dto.SystemPolicyDto;
import kr.cnsu.shortsapi.admin.service.AdminPolicyService;
import kr.cnsu.shortsapi.ai.adapter.SupertonicTtsAdapter;
import kr.cnsu.shortsapi.ai.adapter.TtsSynthesizerAdapter;
import kr.cnsu.shortsapi.ai.adapter.VideoGeneratorAdapter;
import kr.cnsu.shortsapi.ai.config.AiPipelineProperties;
import kr.cnsu.shortsapi.ai.service.BgmAssetResolver;
import kr.cnsu.shortsapi.ai.service.FfmpegVideoComposerService;
import kr.cnsu.shortsapi.ai.service.SubtitleSrtService;
import kr.cnsu.shortsapi.ai.service.SubtitleTimingAlignerService;
import kr.cnsu.shortsapi.ai.service.TvcfMotionOrchestratorService;
import kr.cnsu.shortsapi.ai.service.VisualFrameQaService;
import kr.cnsu.shortsapi.audit.service.AuditLogService;
import kr.cnsu.shortsapi.common.enums.AspectRatioCode;
import kr.cnsu.shortsapi.common.enums.BgmPresetCode;
import kr.cnsu.shortsapi.common.enums.PipelineStep;
import kr.cnsu.shortsapi.common.enums.SubtitleStyleCode;
import kr.cnsu.shortsapi.common.enums.TvcfTemplateCode;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.common.enums.VideoResolution;
import kr.cnsu.shortsapi.notification.service.NotificationService;
import kr.cnsu.shortsapi.request.dto.ProposalSceneDto;
import kr.cnsu.shortsapi.request.dto.SubtitleCueDto;
import kr.cnsu.shortsapi.request.dto.VideoVersionPlanSnapshotDto;
import kr.cnsu.shortsapi.storage.service.MediaStorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * 비동기 5단계 AI 숏폼 영상 제작 파이프라인 큐 워커 (WBS A3 — PostgreSQL {@code FOR UPDATE SKIP LOCKED}).
 *
 * <h3>1. 시스템 내 역할 및 연결 구조</h3>
 * <ul>
 *   <li><b>앞단(큐 등록)</b>: 요청/검수/운영 서비스가 {@code pipeline_jobs(status='QUEUED')}에 적재한
 *       전체 생성({@code FULL}), 구간 부분 재생성({@code PARTIAL_REGEN}), $0 자막 경량 재합성({@code SUBTITLE_ONLY}) 잡을 소비합니다.</li>
 *   <li><b>실행 모델</b>: Spring 4스레드 스케줄러 풀({@code spring.task.scheduling.pool.size=4}, {@code shorts-sched-*})이
 *       {@code app.scheduler.pipeline-poll-ms}(기본 3초) 간격으로 {@link #pollQueue()}를 호출해 잡을 선점합니다.
 *       5초 개별 컷 병렬 생성 시에는 잡별 임시 스레드 풀({@code kling-cut-*}, 최대 {@code max-parallel-cuts})을 추가로 사용합니다.</li>
 *   <li><b>연동 모듈</b>: {@link TtsSynthesizerAdapter}(Kling 네이티브 한국어 음성 설정), {@link VideoGeneratorAdapter}(Kling 4.0 영상 생성),
 *       {@link SubtitleSrtService}/{@link SubtitleTimingAlignerService}(자막 생성·음성 싱크 정렬),
 *       {@link FfmpegVideoComposerService}(클립·BGM·자막·워터마크·엔딩카드 합성), {@link MediaStorageService}(스토리지 관리),
 *       {@link NotificationService}/{@link AuditLogService}(검수 알림·감사 로그).</li>
 *   <li><b>주요 테이블</b>: {@code content_requests}, {@code pipeline_jobs}, {@code job_steps}, {@code job_cut_tasks},
 *       {@code video_versions}, {@code ai_cost_ledger}, {@code request_proposals}, {@code proposal_scenes}, {@code request_assets}.</li>
 * </ul>
 *
 * <h3>2. 5단계 파이프라인 흐름</h3>
 * <pre>
 *   SCRIPT(대본·프롬프트 확정) → TTS(한국어 음성 규칙/트랙 준비) → CLIPS(AI 영상 생성 또는 기존 컷 재사용)
 *     → SUBTITLE(자막 타임코드 생성·음성 싱크 정렬) → COMPOSE(FFmpeg 최종 합성·버전 등록·검수 알림)
 * </pre>
 *
 * <h3>3. 핵심 아키텍처 및 안전 규칙</h3>
 * <ol>
 *   <li><b>짧은 개별 트랜잭션({@link TransactionTemplate}) &amp; DB 하트비트 리스 복구</b>:
 *       외부 AI 폴링과 FFmpeg 인코딩은 수 분이 걸리므로 DB 커넥션을 점유하지 않도록 트랜잭션 밖에서 수행합니다.
 *       잡 선점·단계 전이·폴링 하트비트({@code pipeline_jobs.updated_at})·완료/실패 기록만 짧은 트랜잭션으로 분리해
 *       AOP 자기호출 문제와 PostgreSQL {@code 25P02} 연쇄 실패를 차단합니다.
 *       서버 비정상 종료 등으로 15분 이상 하트비트가 갱신되지 않은 {@code RUNNING} 좀비 잡은 {@link #recoverStaleRunningJobs()}가 자동 {@code FAILED} 복구합니다.</li>
 *   <li><b>락 순서 통일 &amp; 대체 잡(Superseded) 방어</b>:
 *       취소/타임아웃 복구/완료/실패 모두 {@code content_requests → pipeline_jobs} 순서로 행 잠금을 획득해 AB-BA 데드락을 방지합니다.
 *       장기 작업 중간마다 {@code RUNNING} 상태를 재검증({@link JobSupersededException})해 이미 중단·재시도된 구 워커가 신규 결과를 덮어쓰지 못하게 합니다.</li>
 *   <li><b>Kling 4.0 연속 멀티샷(V7 {@code source_video_key}) vs 5초 슬라이스 부분 재생성 호환</b>:
 *       신규 전체 생성 시 15~30초 연속 멀티샷으로 5초 끊김을 없애고 단일 마스터를 V7 컬럼({@code source_task_id}, {@code source_video_key}, {@code source_duration_sec})에 기록합니다.
 *       동시에 FFmpeg로 5초 단위 슬라이스를 잘라 {@code job_cut_tasks}에 보관하므로 이후 S06 검수실에서 특정 컷만 고치는 {@code PARTIAL_REGEN} 시 정상 컷을 $0로 재사용할 수 있습니다.
 *       {@code SUBTITLE_ONLY}($0 경량 재합성) 및 {@code SUBTITLE}/{@code COMPOSE} 재시도 시에는 V7 연속 마스터를 우선 재사용합니다.</li>
 *   <li><b>이중 과금 방지(Task-ID Resume) &amp; 주인공 외형 일관성({@code @ref_2})</b>:
 *       외부 Kling 제출 직후 {@code interaction_id}를 {@code job_cut_tasks(RUNNING)}에 즉시 저장해, 24시간 내 동일 조건 재시도 시 재제출 없이 기존 작업을 이어받습니다.
 *       명시적 인물 사진({@code CHARACTER})이 없을 때는 선행 말하기 컷 또는 직전 버전에서 주인공 프레임을 {@code tmp/autoref_*.jpg}로 자동 추출해 후속 컷에 {@code @ref_2}로 전달합니다.</li>
 *   <li><b>V8 {@code plan_snapshot_json} 기획 스냅샷 보존</b>:
 *       버전 완료 시점의 기획·시안·장면 대본을 {@code video_versions.plan_snapshot_json}에 저장하되,
 *       {@code SUBTITLE_ONLY} 재합성 시에는 기존 기획 스냅샷을 덮어쓰지 않고 보존합니다.</li>
 *   <li><b>비용 원장({@code ai_cost_ledger}) 정산 &amp; 스토리지 누수 차단</b>:
 *       TTS 및 컷/세그먼트 생성 완료 시 {@code content_requests.total_cost_usd} 누적과 {@code ai_cost_ledger} 기록을 단일 트랜잭션으로 처리합니다.
 *       교체·실패·대체로 버려지는 파일은 DB 참조 여부 확인({@link #deleteStorageKeyIfUnreferenced(String)}) 후 고아 파일 없이 정리합니다.</li>
 *   <li><b>QA 보강 이력 요약</b>:
 *       {@code AtomicReference<PipelineStep>}으로 실제 실패 단계를 정확히 추적하고, {@code loadActiveScenes()}에 {@code request_id} 소유권 조인을 강제(IDOR 차단)하며,
 *       v2+ 부분 재생성({@code SCRIPT} 제외) 시 직전 버전의 $0 수정 자막({@code cues_json})을 보존합니다.</li>
 * </ol>
 */
@Service
public class PipelineJobWorker {

    // ==========================================================================
    // 1. 상수, 의존성 필드 및 생성자
    // ==========================================================================

    private static final Logger log = LoggerFactory.getLogger(PipelineJobWorker.class);
    /** 파이프라인 표준 실행 순서 — 단계 인덱스 비교(startIdx)와 첫 미완료 단계 판별의 기준입니다. */
    private static final List<PipelineStep> ORDERED_STEPS = List.of(
            PipelineStep.SCRIPT, PipelineStep.TTS, PipelineStep.CLIPS,
            PipelineStep.SUBTITLE, PipelineStep.COMPOSE);

    private final JdbcTemplate jdbcTemplate;
    private final AdminPolicyService policyService;
    private final AiPipelineProperties aiProperties;
    private final TtsSynthesizerAdapter ttsAdapter;
    private final VideoGeneratorAdapter videoGeneratorAdapter;
    private final SubtitleSrtService subtitleSrtService;
    private final SubtitleTimingAlignerService subtitleTimingAlignerService;
    private final FfmpegVideoComposerService composerService;
    private final TvcfMotionOrchestratorService tvcfMotionOrchestratorService;
    private final VisualFrameQaService visualFrameQaService;
    private final BgmAssetResolver bgmAssetResolver;
    private final MediaStorageService storageService;
    private final NotificationService notificationService;
    private final AuditLogService auditLogService;
    private final ObjectMapper objectMapper;
    /** 장시간 AI 호출과 DB 상태 전이를 분리해 짧은 개별 트랜잭션으로 커밋하기 위한 프로그래밍 방식 트랜잭션 템플릿 */
    private final TransactionTemplate txTemplate;

    /**
     * 파이프라인 실행에 필요한 AI 어댑터·합성 서비스·스토리지·트랜잭션 관리자를 주입받아 워커를 초기화합니다.
     */
    @org.springframework.beans.factory.annotation.Autowired
    public PipelineJobWorker(
            JdbcTemplate jdbcTemplate,
            AdminPolicyService policyService,
            AiPipelineProperties aiProperties,
            TtsSynthesizerAdapter ttsAdapter,
            VideoGeneratorAdapter videoGeneratorAdapter,
            SubtitleSrtService subtitleSrtService,
            SubtitleTimingAlignerService subtitleTimingAlignerService,
            FfmpegVideoComposerService composerService,
            TvcfMotionOrchestratorService tvcfMotionOrchestratorService,
            VisualFrameQaService visualFrameQaService,
            BgmAssetResolver bgmAssetResolver,
            MediaStorageService storageService,
            NotificationService notificationService,
            AuditLogService auditLogService,
            ObjectMapper objectMapper,
            PlatformTransactionManager transactionManager
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.policyService = policyService;
        this.aiProperties = aiProperties;
        this.ttsAdapter = ttsAdapter;
        this.videoGeneratorAdapter = videoGeneratorAdapter;
        this.subtitleSrtService = subtitleSrtService;
        this.subtitleTimingAlignerService = subtitleTimingAlignerService;
        this.composerService = composerService;
        this.tvcfMotionOrchestratorService = tvcfMotionOrchestratorService;
        this.visualFrameQaService = visualFrameQaService;
        this.bgmAssetResolver = bgmAssetResolver;
        this.storageService = storageService;
        this.notificationService = notificationService;
        this.auditLogService = auditLogService;
        this.objectMapper = objectMapper;
        this.txTemplate = new TransactionTemplate(transactionManager);
    }

    /** 단위 테스트 하위 호환용 15-인자 생성자. */
    public PipelineJobWorker(
            JdbcTemplate jdbcTemplate,
            AdminPolicyService policyService,
            AiPipelineProperties aiProperties,
            TtsSynthesizerAdapter ttsAdapter,
            VideoGeneratorAdapter videoGeneratorAdapter,
            SubtitleSrtService subtitleSrtService,
            SubtitleTimingAlignerService subtitleTimingAlignerService,
            FfmpegVideoComposerService composerService,
            TvcfMotionOrchestratorService tvcfMotionOrchestratorService,
            BgmAssetResolver bgmAssetResolver,
            MediaStorageService storageService,
            NotificationService notificationService,
            AuditLogService auditLogService,
            ObjectMapper objectMapper,
            PlatformTransactionManager transactionManager
    ) {
        this(jdbcTemplate, policyService, aiProperties, ttsAdapter, videoGeneratorAdapter,
                subtitleSrtService, subtitleTimingAlignerService, composerService,
                tvcfMotionOrchestratorService, null, bgmAssetResolver, storageService,
                notificationService, auditLogService, objectMapper, transactionManager);
    }

    // ==========================================================================
    // 2. 스케줄러 폴링, 좀비 잡 하트비트 복구 및 잡 선점/실패 처리
    // ==========================================================================

    /**
     * 고정 지연 스케줄러 진입점(기본 3초 간격, 4스레드 스케줄러 풀 중 1스레드 사용).
     * 매 주기마다 (1) 15분 이상 하트비트가 끊긴 좀비 잡을 먼저 복구한 뒤 (2) 대기열에서 다음 잡 1건을 선점·실행합니다.
     * 예외를 내부에서 삼켜 로깅함으로써 스케줄러 루프가 예기치 않게 중단되지 않도록 보호합니다.
     */
    @Scheduled(fixedDelayString = "${app.scheduler.pipeline-poll-ms:3000}")
    public void pollQueue() {
        try {
            recoverStaleRunningJobs();
            processNextQueuedJob();
        } catch (Exception e) {
            log.error("PipelineJobWorker poll cycle failed: {}", e.getMessage(), e);
        }
    }

    /**
     * 서버 비정상 종료·네트워크 단절 등으로 15분 이상 하트비트({@code updated_at})가 갱신되지 않은
     * {@code RUNNING} 좀비 잡을 {@code FAILED}로 자동 복구해 관리자/요청자가 재시도할 수 있게 합니다.
     *
     * <p>단순 {@code started_at} 대신 {@code COALESCE(updated_at, started_at)}을 기준으로 삼아,
     * 정상적으로 Kling 폴링 하트비트를 보내고 있는 장기 작업이 오탐으로 강제 중단되는 사고를 막습니다.</p>
     *
     * @return 이번 복구 사이클에서 {@code FAILED}로 전환한 좀비 잡 건수
     */
    public int recoverStaleRunningJobs() {
        Integer recovered = txTemplate.execute(status -> {
            // 정상 폴링 중인 장기 Live Kling 잡 강제 종료 방지를 위해 updated_at 하트비트 기준으로 15분 고착만 판별 (QA10 P1-6)
            // 취소/완료 트랜잭션과 동일한 락 순서(content_requests -> pipeline_jobs) + SKIP LOCKED로 동시 경합 차단
            List<Map<String, Object>> stale = jdbcTemplate.queryForList(
                    "SELECT j.id, j.request_id FROM content_requests r "
                            + "JOIN pipeline_jobs j ON j.request_id = r.id "
                            + "WHERE j.status = 'RUNNING' AND COALESCE(j.updated_at, j.started_at) < NOW() - INTERVAL '15 minutes' "
                            + "ORDER BY COALESCE(j.updated_at, j.started_at) ASC, j.id ASC FOR UPDATE OF r, j SKIP LOCKED");
            int count = 0;
            for (Map<String, Object> row : stale) {
                Long jobId = ((Number) row.get("id")).longValue();
                Long reqId = ((Number) row.get("request_id")).longValue();
                jdbcTemplate.update(
                        "UPDATE content_requests SET status = 'FAILED', updated_at = NOW() "
                                + "WHERE id = ? AND status = 'GENERATING'",
                        reqId);
                jdbcTemplate.update(
                        "UPDATE pipeline_jobs SET status = 'FAILED', error_message = '작업 시간 초과(15분)로 자동 중단되었습니다.', "
                                + "finished_at = NOW(), updated_at = NOW() WHERE id = ?",
                        jobId);
                int markedRunning = jdbcTemplate.update(
                        "UPDATE job_steps SET status = 'FAILED', error_message = '작업 시간 초과로 중단됨', updated_at = NOW() "
                                + "WHERE request_id = ? AND status = 'RUNNING'",
                        reqId);
                if (markedRunning == 0) {
                    // markStepRunning() 직전 크래시 시 첫 미완료(PENDING) 단계를 FAILED로 표시해 재시도 누락 방지
                    List<String> nonDone = jdbcTemplate.queryForList(
                            "SELECT step FROM job_steps WHERE request_id = ? AND status <> 'DONE'",
                            String.class, reqId);
                    PipelineStep firstIncomplete = ORDERED_STEPS.stream()
                            .filter(s -> nonDone.contains(s.name()))
                            .findFirst()
                            .orElse(PipelineStep.SCRIPT);
                    jdbcTemplate.update(
                            "UPDATE job_steps SET status = 'FAILED', error_message = '작업 시간 초과로 중단됨', updated_at = NOW() "
                                    + "WHERE request_id = ? AND step = ?",
                            reqId, firstIncomplete.name());
                }
                count++;
            }
            return count;
        });
        // 복구 주기에 맞춰 1시간 이상 잔류한 내부 임시 주인공 참조 프레임도 함께 청소
        cleanupStaleAutoRefFrames();
        return recovered == null ? 0 : recovered;
    }

    /** 프로세스 비정상 종료 등으로 남은 1시간 경과 내부 주인공 참조 프레임(tmp/autoref_*)을 자동 정리합니다 (QA13 P2-8). */
    private void cleanupStaleAutoRefFrames() {
        try {
            Path tmpDir = storageService.rootDirectory().resolve("tmp");
            if (!Files.isDirectory(tmpDir)) {
                return;
            }
            Instant cutoff = Instant.now().minusSeconds(3600);
            try (var stream = Files.list(tmpDir)) {
                stream.filter(p -> {
                    String name = p.getFileName() == null ? "" : p.getFileName().toString();
                    return name.startsWith("autoref_") && name.endsWith(".jpg") && Files.isRegularFile(p);
                }).forEach(p -> {
                    try {
                        if (Files.getLastModifiedTime(p).toInstant().isBefore(cutoff)) {
                            Files.deleteIfExists(p);
                        }
                    } catch (Exception ignored) {
                    }
                });
            }
        } catch (Exception ignored) {
        }
    }

    /**
     * 대기열({@code pipeline_jobs.status = 'QUEUED'})에서 1건을 {@code SKIP LOCKED}로 선점해 실행합니다.
     *
     * <p>실행 중 예외 처리 정책:
     * <ul>
     *   <li>{@link JobSupersededException}: 사용자가 취소했거나 타임아웃 후 재시도 잡이 이미 대체한 정상 조기 종료 → DB를 건드리지 않고 종료.</li>
     *   <li>그 외 {@link Exception}: {@link #sanitizeWorkerErrorMessage(Throwable)}로 민감 경로·SQL을 가린 뒤
     *       {@code content_requests → pipeline_jobs} 락 순서로 {@code FAILED} 상태와 정확한 실패 단계({@code activeStep})를 원자적으로 기록.</li>
     * </ul>
     * </p>
     *
     * @return 처리한 잡이 있으면 true, 큐가 비어 있으면 false
     */
    public boolean processNextQueuedJob() {
        QueuedJob job = txTemplate.execute(status -> claimNextQueuedJob());
        if (job == null) {
            return false;
        }

        PipelineStep startStep = resolveStartStep(job);
        // executeJob 내부 어느 지점에서 예외가 터지더라도 실제 실패 단계를 정확히 job_steps에 기록하기 위해 AtomicReference로 추적
        AtomicReference<PipelineStep> activeStep = new AtomicReference<>(startStep);
        try {
            executeJob(job, startStep, activeStep);
            return true;
        } catch (JobSupersededException e) {
            log.info("Pipeline job #{} (request #{}) stopped early: {}", job.id(), job.requestId(), e.getMessage());
            return true;
        } catch (Exception e) {
            String rawMsg = e.getMessage() == null ? "파이프라인 처리 중 오류가 발생했습니다." : e.getMessage();
            String safeMsg = sanitizeWorkerErrorMessage(e);
            PipelineStep failedStep = activeStep.get();
            log.warn("Pipeline job #{} (request #{}) failed at {}: {}", job.id(), job.requestId(), failedStep, rawMsg);
            try {
                txTemplate.executeWithoutResult(status -> {
                    // content_requests -> pipeline_jobs 순으로 잠가 AB-BA 데드락 및 타임아웃 대체 잡 덮어쓰기 차단
                    jdbcTemplate.queryForList(
                            "SELECT id FROM content_requests WHERE id = ? FOR UPDATE",
                            job.requestId());
                    int updatedJob = jdbcTemplate.update(
                            "UPDATE pipeline_jobs SET status = 'FAILED', error_message = ?, finished_at = NOW(), updated_at = NOW() "
                                    + "WHERE id = ? AND status IN ('QUEUED', 'RUNNING')",
                            safeMsg, job.id());
                    if (updatedJob == 0) {
                        // 이미 취소·타임아웃 복구·재시도로 대체된 잡이므로 content_requests/job_steps를 덮어쓰지 않고 스킵
                        log.info("Skipping stale FAILED mark for superseded pipeline job #{} (request #{})",
                                job.id(), job.requestId());
                        return;
                    }
                    jdbcTemplate.update(
                            "UPDATE content_requests SET status = 'FAILED', updated_at = NOW() "
                                    + "WHERE id = ? AND status IN ('QUEUED', 'GENERATING')",
                            job.requestId());
                    jdbcTemplate.update(
                            "UPDATE job_steps SET status = 'FAILED', error_message = ?, log = ?, updated_at = NOW() "
                                    + "WHERE request_id = ? AND step = ?",
                            safeMsg, "단계 실행 실패: " + safeMsg, job.requestId(), failedStep.name());
                });
            } catch (Exception markEx) {
                log.error("Failed to persist FAILED state for job #{}: {}", job.id(), markEx.getMessage());
            }
            return true;
        }
    }

    /**
     * 비관리자 사용자에게 SQL 문·서버 절대 경로·내부 URL·NUL(\u0000) 바이트가 노출되거나
     * PostgreSQL 텍스트 컬럼에 NUL 바이트가 들어가 FAILED 상태 저장 자체가 실패하는 문제를 막기 위해 오류 메시지를 정제합니다 (v2.23).
     *
     * @param e 파이프라인 실행 중 발생한 원본 예외
     * @return UI와 DB {@code error_message} 컬럼에 안전하게 저장·표시할 수 있는 최대 300자 메시지
     */
    public static String sanitizeWorkerErrorMessage(Throwable e) {
        if (e == null) {
            return "파이프라인 처리 중 오류가 발생했습니다.";
        }
        if (e instanceof org.springframework.dao.DataAccessException || e instanceof java.sql.SQLException) {
            return "데이터베이스 처리 중 일시적인 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.";
        }
        String raw = e.getMessage();
        if (raw == null || raw.isBlank()) {
            return "파이프라인 처리 중 오류가 발생했습니다.";
        }
        // PostgreSQL UTF-8은 \u0000(NUL) 삽입 시 즉시 예외가 나므로 제어문자·OS 절대경로·외부 URL을 일괄 마스킹
        String cleaned = raw.replace('\u0000', ' ')
                .replaceAll("[\\p{Cntrl}]+", " ")
                .replaceAll("[A-Za-z]:\\\\[^\\s,;\"'()]+", "[경로 숨김]")
                .replaceAll("/(?:home|var|tmp|opt|etc|usr|srv|Users)/[^\\s,;\"'()]+", "[경로 숨김]")
                .replaceAll("https?://[^\\s,;\"'()]+", "[URL 숨김]")
                .replaceAll("\\s+", " ")
                .trim();
        if (cleaned.isEmpty()) {
            return "파이프라인 처리 중 오류가 발생했습니다.";
        }
        String lower = cleaned.toLowerCase(java.util.Locale.ROOT);
        // 래핑된 예외 메시지 안에 SQL 문이나 제약조건명이 섞여 들어온 경우 일반 메시지로 치환
        if ((lower.contains("select ") && lower.contains(" from "))
                || (lower.contains("update ") && lower.contains(" set "))
                || lower.contains("insert into ")
                || lower.contains("delete from ")
                || lower.contains("preparedstatement")
                || lower.contains("psqlexception")
                || lower.matches(".*violates\\s+[^\\s]+\\s+constraint.*")) {
            return "데이터베이스 처리 중 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.";
        }
        if (cleaned.length() > 300) {
            cleaned = cleaned.substring(0, 300).trim() + "…";
        }
        return cleaned;
    }

    /**
     * 대기열에서 가장 오래된 {@code QUEUED} 잡 1건을 PostgreSQL {@code FOR UPDATE OF r, j SKIP LOCKED}로 선점합니다.
     * 요청 상태를 {@code QUEUED → GENERATING}, 잡 상태를 {@code QUEUED → RUNNING}으로 원자적으로 전환해
     * 다중 워커 스레드가 같은 잡을 중복 실행하지 못하도록 보장합니다.
     *
     * @return 선점한 잡 정보, 처리할 대기 잡이 없으면 {@code null}
     */
    private QueuedJob claimNextQueuedJob() {
        // cancel()과 동일한 락 순서(content_requests -> pipeline_jobs)로 AB-BA 데드락 원천 차단
        List<QueuedJob> jobs = jdbcTemplate.query(
                "SELECT j.id, j.request_id, j.target_version, j.job_type, j.target_step, "
                        + "j.target_scene_nos_json::text AS scene_nos, j.resolution "
                        + "FROM content_requests r "
                        + "JOIN pipeline_jobs j ON j.request_id = r.id "
                        + "WHERE r.status = 'QUEUED' AND j.status = 'QUEUED' "
                        + "ORDER BY j.created_at ASC, j.id ASC FOR UPDATE OF r, j SKIP LOCKED LIMIT 1",
                (rs, rowNum) -> new QueuedJob(
                        rs.getLong("id"),
                        rs.getLong("request_id"),
                        rs.getInt("target_version"),
                        rs.getString("job_type"),
                        rs.getString("target_step"),
                        parseIntList(rs.getString("scene_nos")),
                        VideoResolution.from(rs.getString("resolution"))
                ));
        if (jobs.isEmpty()) {
            return null;
        }
        QueuedJob job = jobs.get(0);
        int updatedReq = jdbcTemplate.update(
                "UPDATE content_requests SET status = 'GENERATING', updated_at = NOW() WHERE id = ? AND status = 'QUEUED'",
                job.requestId());
        if (updatedReq == 0) {
            return null;
        }
        jdbcTemplate.update(
                "UPDATE pipeline_jobs SET status = 'RUNNING', started_at = NOW(), updated_at = NOW() WHERE id = ? AND status = 'QUEUED'",
                job.id());
        return job;
    }

    // ==========================================================================
    // 3. 5단계 파이프라인 메인 오케스트레이터 (SCRIPT → TTS → CLIPS → SUBTITLE → COMPOSE)
    // ==========================================================================

    /**
     * 선점된 잡 1건에 대해 {@code startStep}부터 {@code COMPOSE}까지 5단계 파이프라인을 순차 오케스트레이션합니다.
     *
     * <p>재시도({@code target_step} 지정), 부분 재생성({@code PARTIAL_REGEN}), $0 자막 재합성({@code SUBTITLE_ONLY})은
     * {@code startIdx}를 앞당겨 불필요한 선행 유료 단계를 건너뛰고 직전 버전의 클립·연속 마스터·수정 자막을 재사용합니다.
     * 마지막 완료 트랜잭션에서 {@code video_versions}(V8 {@code plan_snapshot_json} 포함)와 {@code REVIEW_PENDING} 전이,
     * 검수자/요청자 알림, 감사 로그를 한 번에 커밋하며, 선점 해제·실패 시 생성된 고아 파일을 즉시 회수합니다.</p>
     *
     * @param job        선점한 파이프라인 잡 메타데이터
     * @param startStep  이번 잡이 실행을 시작할 첫 단계
     * @param activeStep 예외 발생 시 실제 실패 단계를 외부 catch 블록으로 전달하기 위한 추적기
     */
    private void executeJob(
            QueuedJob job,
            PipelineStep startStep,
            AtomicReference<PipelineStep> activeStep
    ) throws Exception {
        RequestContext ctx = txTemplate.execute(s -> loadRequestContext(job.requestId()));
        if (ctx == null) {
            throw new IllegalStateException("요청(#" + job.requestId() + ")이 삭제되었거나 존재하지 않습니다.");
        }
        SystemPolicyDto policy = policyService.get();
        List<ProposalSceneDto> scenes = txTemplate.execute(s -> loadActiveScenes(ctx));
        int startIdx = ORDERED_STEPS.indexOf(startStep);

        // STEP 1: SCRIPT — 선택 시안의 5초×N컷 대본·영문 프롬프트 구성을 완료 단계로 기록
        if (startIdx <= 0) {
            activeStep.set(PipelineStep.SCRIPT);
            txTemplate.executeWithoutResult(s -> markStepRunning(
                    job.requestId(), job.id(), PipelineStep.SCRIPT, "장면별 대본과 영문 프롬프트를 정리 중입니다."));
            String preview = "5초 × " + scenes.size() + "컷 대본 구성 완료 (" + ctx.aspectRatio().getCode() + ")";
            txTemplate.executeWithoutResult(s -> markStepDone(
                    job.requestId(), job.id(), PipelineStep.SCRIPT, BigDecimal.ZERO, 1,
                    "장면별 대본 나누기 완료", preview, null));
        }

        // STEP 2: TTS (v7.0 — 방송 성우 Supertonic 3 보이스오버 $0 또는 Kling 네이티브 음성 자동 분기)
        // startIdx > 1(CLIPS/SUBTITLE/COMPOSE 재시도 또는 부분 재생성)이면 기존 job_steps에 기록된 오디오 키만 읽어 재사용
        String ttsAudioKey = null;
        boolean useExternalVoiceover = false;
        List<TtsSynthesizerAdapter.TimedCutCue> exactVoiceoverCues = List.of();
        if (startIdx <= 1) {
            activeStep.set(PipelineStep.TTS);
            boolean wantsBroadcastVoiceover = SupertonicTtsAdapter.isExternalVoiceoverVoice(ctx.ttsVoice());
            txTemplate.executeWithoutResult(s -> markStepRunning(
                    job.requestId(), job.id(), PipelineStep.TTS,
                    wantsBroadcastVoiceover
                            ? "방송 성우 보이스오버 음성을 합성 중입니다 ($0)."
                            : "자연어 통합 한국어 음성·대사 규칙을 구성 중입니다."));
            List<TtsSynthesizerAdapter.CutNarration> cutNarrations = new ArrayList<>();
            for (ProposalSceneDto sc : scenes) {
                String line = sc.narrationKo() == null ? "" : sc.narrationKo().trim();
                double targetSec = (sc.durationSec() != null && sc.durationSec() > 0) ? sc.durationSec() : 5.0;
                cutNarrations.add(new TtsSynthesizerAdapter.CutNarration(sc.sceneNo(), line, targetSec));
            }
            if (cutNarrations.stream().allMatch(c -> c.text() == null || c.text().isBlank())) {
                cutNarrations = List.of(new TtsSynthesizerAdapter.CutNarration(1, ctx.title(), ctx.durationSec()));
            }
            TtsSynthesizerAdapter.TimedTtsResult tts = ttsAdapter.synthesizeCuts(
                    job.requestId(), job.targetVersion(), ctx.ttsVoice(), cutNarrations, ctx.durationSec());
            ttsAudioKey = tts.audioStorageKey();
            useExternalVoiceover = tts.externalVoiceover()
                    && ttsAudioKey != null && !ttsAudioKey.isBlank()
                    && storageService.exists(ttsAudioKey);
            if (useExternalVoiceover && tts.exactCues() != null) {
                exactVoiceoverCues = tts.exactCues();
            }
            BigDecimal ttsCost = tts.costUsd() == null ? BigDecimal.ZERO : tts.costUsd().setScale(4, RoundingMode.HALF_UP);
            String replacedTtsKey;
            try {
                final String stepDoneTitle = useExternalVoiceover
                        ? "방송 성우 보이스오버 녹음 완료"
                        : "자연어 통합 한국어 음성 설정 완료";
                replacedTtsKey = txTemplate.execute(s -> {
                    touchJobHeartbeat(job.id());
                    List<String> prevUrls = jdbcTemplate.queryForList(
                            "SELECT audio_preview_url FROM job_steps WHERE request_id = ? AND step = 'TTS' AND audio_preview_url IS NOT NULL",
                            String.class, job.requestId());
                    String oldKey = (!prevUrls.isEmpty() && prevUrls.get(0) != null
                            && prevUrls.get(0).trim().startsWith("/api/v1/files/"))
                            ? prevUrls.get(0).trim().substring("/api/v1/files/".length()) : null;
                    markStepDone(job.requestId(), job.id(), PipelineStep.TTS, ttsCost, 1,
                            stepDoneTitle, tts.summaryLog(), tts.audioPublicUrl());
                    if (ttsCost.compareTo(BigDecimal.ZERO) > 0) {
                        // 유료 TTS가 활성화된 어댑터일 때만 요청 누적 비용과 비용 원장(ai_cost_ledger)을 원자적 반영
                        jdbcTemplate.update(
                                "UPDATE content_requests SET total_cost_usd = total_cost_usd + ?, updated_at = NOW() WHERE id = ?",
                                ttsCost, job.requestId());
                        jdbcTemplate.update(
                                "INSERT INTO ai_cost_ledger (request_id, source, cost_usd) VALUES (?, 'TTS', ?)",
                                job.requestId(), ttsCost);
                    }
                    return (oldKey != null && !oldKey.equals(tts.audioStorageKey())) ? oldKey : null;
                });
            } catch (RuntimeException e) {
                // 선점 해제/DB 오류 시 방금 생성된 고아 TTS 파일 즉시 회수 (QA10 P1-8)
                storageService.deleteQuietly(tts.audioStorageKey());
                throw e;
            }
            // DB 커밋 성공 후에만 이전 TTS 파일 삭제(트랜잭션 롤백 시 기존 파일 유실 방지)
            if (replacedTtsKey != null) {
                storageService.deleteQuietly(replacedTtsKey);
            }
        } else {
            ttsAudioKey = txTemplate.execute(s -> {
                List<String> urls = jdbcTemplate.queryForList(
                        "SELECT audio_preview_url FROM job_steps WHERE request_id = ? AND step = 'TTS' AND audio_preview_url IS NOT NULL",
                        String.class, job.requestId());
                if (urls.isEmpty() || urls.get(0) == null) {
                    return null;
                }
                String url = urls.get(0).trim();
                return url.startsWith("/api/v1/files/") ? url.substring("/api/v1/files/".length()) : null;
            });
            useExternalVoiceover = ttsAudioKey != null && storageService.exists(ttsAudioKey)
                    && SupertonicTtsAdapter.isExternalVoiceoverVoice(ctx.ttsVoice());
        }

        // STEP 3: CLIPS (Kling 4.0 연속 멀티샷 생성 또는 5초 컷별 병렬 생성 · 부분 재생성/재시도 시 정상 컷 $0 재사용)
        // startIdx > 2(SUBTITLE/COMPOSE 재시도 또는 SUBTITLE_ONLY)이면 현재 버전의 이미 완료된 컷까지 포함해 조회
        boolean includeTargetVersionCuts = startIdx > 2;
        Map<Integer, PreviousCut> prevCuts = txTemplate.execute(
                s -> loadLatestPreviousCuts(job.requestId(), job.targetVersion(), includeTargetVersionCuts));
        // 같은 targetVersion에서 직전 시도가 일부 컷만 성공 후 실패한 경우, 완료 컷은 재시도 시 $0 재사용하기 위해 별도 로드
        Map<Integer, PreviousCut> targetVersionDoneCuts = startIdx <= 2
                ? txTemplate.execute(s -> loadDoneCutsForVersion(
                        job.requestId(), job.targetVersion(), job.resolution(), ctx.aspectRatio(), scenes))
                : Map.of();
        List<FfmpegVideoComposerService.ClipInput> clipInputs = new ArrayList<>();
        // 2막 분할(예: Flash 30초 = 15초×2막) 시 DB에 참조되지 않는 연속 세그먼트 임시 파일 키 목록 — COMPOSE 완료 후 finally에서 반드시 정리
        List<String> ephemeralSegmentKeys = new ArrayList<>();
        List<SubtitleCueDto> cues;
        FfmpegVideoComposerService.ComposeResult composed;
        String tvcfMatteKey = null;
        String tvcfMotionSpecJson = "{}";
        String speechQaJson = "{}";
        try {
        if (startIdx <= 2) {
            activeStep.set(PipelineStep.CLIPS);
            Map<String, RequestPhotoRef> photoRefs = txTemplate.execute(s -> loadRequestPhotos(job.requestId()));
            String explicitCharRefKey = findExplicitCharacterRefKey(photoRefs);
            Set<Integer> regenTargetScenes = job.targetSceneNos().isEmpty()
                    ? Set.of() : new HashSet<>(job.targetSceneNos());
            boolean isPartialCutRegen = "PARTIAL_REGEN".equals(job.jobType())
                    && !regenTargetScenes.isEmpty() && prevCuts != null && !prevCuts.isEmpty();

            int maxSingleClipSec = aiProperties.getKling().resolveMaxSingleClipSec(job.resolution(), ctx.videoModel());
            List<List<ProposalSceneDto>> continuousSegments = partitionScenesIntoContinuousSegments(scenes, maxSingleClipSec);
            // 연속 멀티샷 모드 진입 조건: 설정 활성 + 1회 10초 이상 지원 + PARTIAL_REGEN 아님 + 2컷 이상 + 직전 부분 실패 컷과 세그먼트 경계가 엇갈리지 않음
            boolean canUseContinuousMode = aiProperties.getKling().isContinuousMode()
                    && maxSingleClipSec >= 10
                    && !"PARTIAL_REGEN".equals(job.jobType())
                    && scenes.size() > 1
                    && hasCleanSegmentResumeBoundary(continuousSegments, targetVersionDoneCuts);

            if (canUseContinuousMode) {
                String modelBadge = describeVideoModelLabel(aiProperties.getKling().resolveEffectiveModel(job.resolution(), ctx.videoModel()));
                String startMsg = continuousSegments.size() == 1
                        ? modelBadge + " 연속 멀티샷(" + ctx.durationSec() + "초 1편 · 5초 끊김 방지)을 생성 중입니다."
                        : modelBadge + " 연속 멀티샷(" + continuousSegments.size() + "막 · 총 " + ctx.durationSec() + "초)을 생성 중입니다.";
                txTemplate.executeWithoutResult(s -> markStepRunning(
                        job.requestId(), job.id(), PipelineStep.CLIPS, startMsg));
                ContinuousBatchOutcome outcome = executeContinuousSegments(
                        job, ctx, photoRefs, explicitCharRefKey, prevCuts, targetVersionDoneCuts, continuousSegments, useExternalVoiceover);
                clipInputs.addAll(outcome.clipInputs());
                ephemeralSegmentKeys.addAll(outcome.ephemeralSegmentKeys());
                txTemplate.executeWithoutResult(s -> markStepDone(
                        job.requestId(), job.id(), PipelineStep.CLIPS, outcome.totalCost(), 12,
                        "AI 연속 멀티샷 영상 만들기 완료", outcome.previewText(), null));
            } else {
                // 5초 컷별 개별/병렬 생성 경로 (부분 재생성, continuous-mode 비활성, 또는 직전 컷 단위 부분 실패 복구)
                txTemplate.executeWithoutResult(s -> markStepRunning(
                        job.requestId(), job.id(), PipelineStep.CLIPS,
                        "AI 장면 영상(" + scenes.size() + "컷)을 생성 중입니다."));
                BigDecimal clipsCost = BigDecimal.ZERO;
                int regeneratedCount = 0;
                int reusedCount = 0;
                AtomicReference<String> autoProtagonistFrameRef = new AtomicReference<>();

                FfmpegVideoComposerService.ClipInput[] orderedInputs = new FfmpegVideoComposerService.ClipInput[scenes.size()];
                List<PendingCut> pendingCuts = new ArrayList<>();
                try {
                    // v2+ 부분 재생성 시 1차 영상의 주인공 외형(@ref_2)을 미리 확보해 모든 수정 컷에서 동일 인물 유지 (v2.18)
                    seedProtagonistAnchorFromPreviousVersion(
                            job, ctx, prevCuts, regenTargetScenes, explicitCharRefKey, autoProtagonistFrameRef);
                    for (int slot = 0; slot < scenes.size(); slot++) {
                        ProposalSceneDto sc = scenes.get(slot);
                        int cutDur = sc.durationSec() != null && sc.durationSec() > 0 ? Math.min(sc.durationSec(), 5) : 5;
                        boolean talking = !useExternalVoiceover && isTalkingCut(ctx.talkingVideo(), sc.sceneNo(), sc.visualPromptEn());
                        // 동일 버전에서 이미 DONE 처리·과금 완료된 컷은 재시도 시 중복 생성·이중 과금 없이 그대로 재사용
                        PreviousCut alreadyDone = targetVersionDoneCuts == null ? null : targetVersionDoneCuts.get(sc.sceneNo());
                        if (alreadyDone != null) {
                            Path donePath = safePathOrNull(alreadyDone.clipS3Key());
                            orderedInputs[slot] = new FfmpegVideoComposerService.ClipInput(donePath, cutDur, talking);
                            tryCaptureProtagonistFrame(job, explicitCharRefKey, autoProtagonistFrameRef, talking, sc.sceneNo(), donePath);
                            reusedCount++;
                            continue;
                        }
                        boolean hasPrev = prevCuts != null && prevCuts.containsKey(sc.sceneNo());
                        boolean reusePrev = hasPrev && (isPartialCutRegen && !regenTargetScenes.contains(sc.sceneNo()));

                        if (reusePrev) {
                            PreviousCut prev = prevCuts.get(sc.sceneNo());
                            txTemplate.executeWithoutResult(s -> {
                                ensureJobStillRunning(job.id());
                                // 직전 버전의 정상 컷을 $0 비용으로 현재 버전 job_cut_tasks에 복제 등록해 향후 v3+에서도 연속 재사용 가능하게 유지
                                upsertCutTask(
                                        job, ctx, sc, cutDur, prev.interactionId(), prev.clipS3Key(),
                                        prev.clipPublicUrl(), BigDecimal.ZERO);
                            });
                            Path prevPath = safePathOrNull(prev.clipS3Key());
                            orderedInputs[slot] = new FfmpegVideoComposerService.ClipInput(prevPath, cutDur, talking);
                            tryCaptureProtagonistFrame(job, explicitCharRefKey, autoProtagonistFrameRef, talking, sc.sceneNo(), prevPath);
                            reusedCount++;
                        } else {
                            pendingCuts.add(new PendingCut(slot, sc, cutDur, talking));
                        }
                    }

                    // 새로 만들어야 하는 컷은 Kling 동시 생성 한도 안에서 함께 제출해 대기 시간을 줄입니다.
                    // 한 컷이 실패하면 아직 시작하지 않은 컷은 제출하지 않고, 이미 진행 중인 컷은 끝까지 받아 저장합니다
                    // (재시도 때 그대로 재사용되어 이중 과금이 없도록).
                    for (GeneratedCut generated : generatePendingCuts(
                            job, ctx, photoRefs, explicitCharRefKey, autoProtagonistFrameRef, pendingCuts)) {
                        orderedInputs[generated.slot()] = new FfmpegVideoComposerService.ClipInput(
                                safePathOrNull(generated.clipStorageKey()), generated.cutDur(), generated.talking());
                        clipsCost = clipsCost.add(generated.cost());
                        regeneratedCount++;
                    }
                } finally {
                    // 자동 추출한 내부 tmp/autoref_*.jpg 파일은 CLIPS 종료 즉시 삭제해 디스크 누수 차단
                    String extractedKey = autoProtagonistFrameRef.get();
                    if (extractedKey != null) {
                        storageService.deleteQuietly(extractedKey);
                    }
                }
                clipInputs.addAll(Arrays.asList(orderedInputs));

                final BigDecimal finalClipsCost = clipsCost;
                String clipsPreview = reusedCount > 0
                        ? (regeneratedCount == 0
                                ? "기존 " + reusedCount + "컷 영상 재사용 완료 ($0)"
                                : regeneratedCount + "컷 재생성 · " + reusedCount + "컷 재사용 완료 (" + job.resolution().getCode() + ")")
                        : "5초 × " + scenes.size() + "컷 영상 생성 완료 (" + job.resolution().getCode() + ")";
                txTemplate.executeWithoutResult(s -> markStepDone(
                        job.requestId(), job.id(), PipelineStep.CLIPS, finalClipsCost, 12,
                        "AI 장면 영상 만들기 완료", clipsPreview, null));
            }
        } else {
            // SUBTITLE/COMPOSE 재시도 및 SUBTITLE_ONLY/COMPOSE 재생성($0 경량 재인코딩):
            // 1) 직전 버전 컷 행을 현재 targetVersion으로 이월 보존하고
            // 2) V7 연속 마스터(source_video_key)가 유효하면 5초 슬라이스 대신 통짜 마스터를 투입해 5초 끊김 없이 재합성 (v2.29)
            for (ProposalSceneDto sc : scenes) {
                int cutDur = sc.durationSec() != null && sc.durationSec() > 0 ? Math.min(sc.durationSec(), 5) : 5;
                PreviousCut prev = prevCuts == null ? null : prevCuts.get(sc.sceneNo());
                if (prev != null && prev.version() < job.targetVersion()) {
                    txTemplate.executeWithoutResult(s -> {
                        ensureJobStillRunning(job.id());
                        upsertCutTask(
                                job, ctx, sc, cutDur, prev.interactionId(), prev.clipS3Key(),
                                prev.clipPublicUrl(), BigDecimal.ZERO);
                    });
                }
            }
            ReusableContinuousSource reusableSource = txTemplate.execute(s -> loadReusableContinuousSource(job, ctx));
            Path reusableSourcePath = reusableSource == null ? null : safePathOrNull(reusableSource.videoKey());
            if (reusableSource != null && reusableSourcePath != null) {
                if ("FULL".equals(job.jobType())) {
                    // FULL 재시도 잡이 직전 실패 잡의 V7 연속 마스터를 물려받았을 때, 새 DONE 잡 행에도 V7 컬럼을 이어받아 후속 SUBTITLE_ONLY에서 재인식 가능하게 유지
                    txTemplate.executeWithoutResult(s -> {
                        ensureJobStillRunning(job.id());
                        persistJobSourceCompleted(
                                job.id(), reusableSource.taskId(), reusableSource.videoKey(), reusableSource.durationSec());
                    });
                }
                boolean anyTalking = scenes.stream()
                        .anyMatch(sc -> isTalkingCut(ctx.talkingVideo(), sc.sceneNo(), sc.visualPromptEn()));
                clipInputs.add(new FfmpegVideoComposerService.ClipInput(
                        reusableSourcePath, ctx.durationSec(), anyTalking));
            } else {
                for (ProposalSceneDto sc : scenes) {
                    int cutDur = sc.durationSec() != null && sc.durationSec() > 0 ? Math.min(sc.durationSec(), 5) : 5;
                    PreviousCut prev = prevCuts == null ? null : prevCuts.get(sc.sceneNo());
                    clipInputs.add(new FfmpegVideoComposerService.ClipInput(
                            prev == null ? null : safePathOrNull(prev.clipS3Key()),
                            cutDur,
                            isTalkingCut(ctx.talkingVideo(), sc.sceneNo(), sc.visualPromptEn())));
                }
            }
        }

        // STEP 4: SUBTITLE — 부분 재생성 시에도 새 클립이 생성된 경우(PARTIAL_REGEN CLIPS) 음성 싱크를 재정렬해 밀림 방지
        activeStep.set(PipelineStep.SUBTITLE);
        // v7.1: Kling 연속 멀티샷 실영상의 실제 시각 컷 경계를 감지해 Supertonic 3 방송 성우 보이스오버를 $0 정밀 재동기화!
        if (useExternalVoiceover && startIdx <= 2 && clipInputs.size() == 1
                && clipInputs.get(0).clipPath() != null && Files.isRegularFile(clipInputs.get(0).clipPath())
                && scenes.size() > 1 && tvcfMotionOrchestratorService != null) {
            try {
                Path continuousClipPath = clipInputs.get(0).clipPath();
                double actualClipDur = composerService.probeClipDurationSec(continuousClipPath, ctx.durationSec());
                List<Double> detectedVisualCuts = tvcfMotionOrchestratorService.detectVisualCutBoundaries(
                        continuousClipPath, Map.of(), null, scenes.size(), actualClipDur);
                if (detectedVisualCuts.size() == scenes.size() - 1) {
                    List<TtsSynthesizerAdapter.CutNarration> baseNarrations = new ArrayList<>(scenes.size());
                    for (ProposalSceneDto sc : scenes) {
                        String line = sc.narrationKo() == null ? "" : sc.narrationKo().trim();
                        double targetSec = (sc.durationSec() != null && sc.durationSec() > 0) ? sc.durationSec() : 5.0;
                        baseNarrations.add(new TtsSynthesizerAdapter.CutNarration(sc.sceneNo(), line, targetSec));
                    }
                    List<TtsSynthesizerAdapter.CutNarration> windowedNarrations =
                            SupertonicTtsAdapter.applyVisualCutWindows(baseNarrations, detectedVisualCuts, actualClipDur);
                    TtsSynthesizerAdapter.TimedTtsResult resynced = ttsAdapter.synthesizeCuts(
                            job.requestId(), job.targetVersion(), ctx.ttsVoice(),
                            windowedNarrations, (int) Math.max(5, Math.round(actualClipDur)));
                    if (resynced.externalVoiceover() && resynced.audioStorageKey() != null
                            && storageService.exists(resynced.audioStorageKey())
                            && resynced.exactCues() != null && !resynced.exactCues().isEmpty()) {
                        String prevTtsKey = ttsAudioKey;
                        ttsAudioKey = resynced.audioStorageKey();
                        exactVoiceoverCues = resynced.exactCues();
                        final String newAudioUrl = resynced.audioPublicUrl();
                        final String resyncSummary = resynced.summaryLog() + " · 시각컷 0.00초 락인";
                        txTemplate.executeWithoutResult(s -> {
                            ensureJobStillRunning(job.id());
                            jdbcTemplate.update(
                                    "UPDATE job_steps SET audio_preview_url = ?, preview_text = ?, updated_at = NOW() "
                                            + "WHERE request_id = ? AND step = 'TTS'",
                                    newAudioUrl, resyncSummary, job.requestId());
                        });
                        if (prevTtsKey != null && !prevTtsKey.equals(ttsAudioKey)) {
                            storageService.deleteQuietly(prevTtsKey);
                        }
                        log.info("v7.1 visual-cut-locked Supertonic 3 resync complete for req #{} v{}: cuts={}",
                                job.requestId(), job.targetVersion(), detectedVisualCuts);
                    }
                }
            } catch (JobSupersededException e) {
                throw e;
            } catch (Exception e) {
                log.warn("v7.1 visual-cut-locked TTS resync skipped for req #{}: {}", job.requestId(), e.getMessage());
            }
        }
        boolean clipsRegeneratedThisJob = startIdx <= 2 && !"SUBTITLE_ONLY".equals(job.jobType());
        boolean shouldCarryPrevCues = job.targetVersion() > 1
                && startIdx > 0
                && !Boolean.TRUE.equals(txTemplate.execute(
                        s -> wasScriptExecutedForVersion(job.requestId(), job.targetVersion())));
        List<SubtitleCueDto> carriedCues = shouldCarryPrevCues
                ? txTemplate.execute(s -> loadLatestPreviousCues(job.requestId(), job.targetVersion()))
                : List.of();
        boolean validCarriedCues = carriedCues != null && !carriedCues.isEmpty()
                && carriedCues.size() <= Math.max(12, scenes.size() * 2)
                && carriedCues.stream().allMatch(c ->
                        c != null && c.index() >= 1 && c.text() != null && !c.text().isBlank()
                                && c.startSec() >= 0.0 && c.endSec() > c.startSec() && c.endSec() <= ctx.durationSec() + 1.0);
        String alignSuffix = "";
        if (useExternalVoiceover && !exactVoiceoverCues.isEmpty() && !validCarriedCues) {
            // v7.0: Supertonic 3 방송 성우가 반환한 0.01초 단위 샘플 정밀 타임코드를 그대로 자막에 적용 (Whisper 추측 오차 0초!)
            List<SubtitleCueDto> voCues = new ArrayList<>(exactVoiceoverCues.size());
            int seq = 1;
            for (TtsSynthesizerAdapter.TimedCutCue tc : exactVoiceoverCues) {
                double st = Math.max(0.0, Math.min(ctx.durationSec() - 0.4, tc.startSec()));
                double en = Math.max(st + 0.4, Math.min(ctx.durationSec(), tc.endSec()));
                String sceneLabel = (seq - 1 < scenes.size() && scenes.get(seq - 1).label() != null
                        && !scenes.get(seq - 1).label().isBlank())
                        ? scenes.get(seq - 1).label()
                        : ("컷 " + seq);
                voCues.add(new SubtitleCueDto(seq, st, en, sceneLabel, tc.text()));
                seq++;
            }
            cues = voCues;
            alignSuffix = " · 방송 성우 정밀 타임코드 100% 동기화";
        } else {
            cues = validCarriedCues
                    ? subtitleTimingAlignerService.clampCuesToClipsDuration(clipInputs, carriedCues, ctx.durationSec())
                    : subtitleSrtService.buildCuesFromScenes(scenes, ctx.durationSec(), ctx.twoPersonDialogue());
            if ((!validCarriedCues || clipsRegeneratedThisJob) && !clipInputs.isEmpty()) {
                if (startIdx <= 3) {
                    SubtitleTimingAlignerService.AlignmentResult aligned =
                            subtitleTimingAlignerService.alignCuesToClips(clipInputs, cues, ctx.durationSec());
                    cues = aligned.cues();
                    if (aligned.speechQa() != null) {
                        try {
                            speechQaJson = objectMapper.writeValueAsString(aligned.speechQa());
                        } catch (Exception ignored) {
                        }
                    }
                    if (!"planned-fixed".equals(aligned.method())) {
                        String qaPart = (aligned.speechQaNote() != null && !aligned.speechQaNote().isBlank())
                                ? " · " + aligned.speechQaNote() : "";
                        alignSuffix = " · 음성 싱크 자동 정렬(" + aligned.method() + qaPart + ")";
                    }
                } else {
                    cues = subtitleTimingAlignerService.clampCuesToClipsDuration(clipInputs, cues, ctx.durationSec());
                }
            }
        }
        if (startIdx <= 3) {
            final String subPreview = ctx.subtitleStyle() == kr.cnsu.shortsapi.common.enums.SubtitleStyleCode.NONE
                    ? "자막 없음 설정 적용 (대본 " + cues.size() + "개 구간 보관 · 검수실서 언제든 자막 켜기 가능)" + alignSuffix
                    : "총 " + cues.size() + "개 컷 자막 파일 생성 완료" + alignSuffix;
            txTemplate.executeWithoutResult(s -> markStepRunning(
                    job.requestId(), job.id(), PipelineStep.SUBTITLE, "한글 자막 타임코드를 정렬 중입니다."));
            txTemplate.executeWithoutResult(s -> markStepDone(
                    job.requestId(), job.id(), PipelineStep.SUBTITLE, BigDecimal.ZERO, 1,
                    "한글 자막 시간 맞추기 완료", subPreview, null));
        }

        // STEP 5: COMPOSE — 최종 클립·BGM·자막·AI 표기 워터마크·엔딩카드를 FFmpeg로 1편 MP4로 합성
        activeStep.set(PipelineStep.COMPOSE);
        txTemplate.executeWithoutResult(s -> markStepRunning(
                job.requestId(), job.id(), PipelineStep.COMPOSE, "클립·BGM·자막·AI 표기를 합성 중입니다."));
        // 관리자 시스템 정책(enforceAiWatermark)이 켜져 있으면 개별 요청 설정과 무관하게 AI 워터마크 강제 표시
        boolean showWatermark = policy.enforceAiWatermark() || ctx.showAiWatermark();
        List<String> narrationSnippets = cues.stream()
                .map(SubtitleCueDto::text)
                .filter(t -> t != null && !t.isBlank())
                .toList();
        Path bgmPath = bgmAssetResolver.resolveForRequest(new BgmAssetResolver.BgmCompositionRequest(
                job.requestId(),
                job.targetVersion(),
                ctx.bgmPreset(),
                ctx.title(),
                ctx.dept(),
                ctx.purpose(),
                ctx.durationSec(),
                narrationSnippets
        ));
        // v7.0: 방송 성우 보이스오버 모드(useExternalVoiceover) 또는 비발화 영상은 합성된 TTS WAV 트랙을 마스터에 믹싱!
        boolean attachTtsTrack = (useExternalVoiceover
                || !ctx.talkingVideo()
                || !"kling-native".equalsIgnoreCase(aiProperties.getLipsyncMode()))
                && ttsAudioKey != null
                && storageService.exists(ttsAudioKey);
        Path ttsPath = attachTtsTrack ? safePathOrNull(ttsAudioKey) : null;
        FfmpegVideoComposerService.EndingCardSpec endingCardSpec = ctx.includeEndingCard()
                ? FfmpegVideoComposerService.EndingCardSpec.forDepartment(
                        ctx.dept(), ctx.selectedFacts(), ctx.desiredPublishDate())
                : null;
        // v6.0 / v7.2: TVCF 템플릿이 NONE(클린 풀스크린 시네마)이어도 renderTvcfMaster()가
        // 1080p Lanczos+CAS 업스케일 · 시네마 색보정 · 44.1kHz 덕킹 BGM · Remotion 2.5초 공식 엔딩카드를
        // 단 1회 인코딩으로 마스터링하므로(테두리·모션 배지만 생략) 실영상·FFmpeg 환경이면 항상 TVCF 마스터 경로를 탑니다!
        boolean willRunTvcfPost = tvcfMotionOrchestratorService != null && composerService.isFfmpegAvailable();
        composed = composerService.compose(
                new FfmpegVideoComposerService.ComposeRequest(
                        job.requestId(), job.targetVersion(), job.resolution(), ctx.aspectRatio(),
                        willRunTvcfPost ? BgmPresetCode.NONE : ctx.bgmPreset(),
                        willRunTvcfPost ? null : bgmPath,
                        ttsPath, ctx.subtitleStyle(),
                        showWatermark, policy.aiWatermarkText(), clipInputs, cues,
                        willRunTvcfPost ? null : endingCardSpec
                ));
        // Step 2 TVCF 템플릿 활성화 시: 클린 마스터(-raw.mp4) 위에 RVM 인물 분리 + Remotion 키네틱 타이포 + SFX + ASS 단일 패스 합성
        if (willRunTvcfPost
                && composed != null && !composed.placeholder()
                && composed.rawMasterStorageKey() != null && !composed.rawMasterStorageKey().isBlank()) {
            Map<String, Object> specOverride = new LinkedHashMap<>(
                    tvcfMotionOrchestratorService.parseMotionSpecJson(ctx.motionSpecJson()));
            if (useExternalVoiceover) {
                specOverride.put("voiceoverMode", true);
            }
            var tvcfOpt = tvcfMotionOrchestratorService.renderTvcfMaster(
                    new TvcfMotionOrchestratorService.TvcfRenderRequest(
                            job.requestId(), job.targetVersion(),
                            composed.rawMasterStorageKey(), null,
                            ctx.tvcfTemplate(), specOverride,
                            ctx.title(), ctx.dept(), ctx.selectedFacts(),
                            scenes, cues, ctx.subtitleStyle(),
                            showWatermark, policy.aiWatermarkText(),
                            aiProperties.getTvcf().isSfxEnabled(),
                            endingCardSpec, ctx.aspectRatio(), job.resolution(), ctx.durationSec(),
                            ctx.bgmPreset()));
            if (tvcfOpt.isPresent()) {
                var tvcfRes = tvcfOpt.get();
                // 이전 plain 합성 산출물을 정리하고 TVCF 마스터로 교체
                storageService.deleteQuietly(composed.videoStorageKey());
                storageService.deleteQuietly(composed.thumbnailStorageKey());
                storageService.deleteQuietly(composed.rawMasterStorageKey());
                tvcfMatteKey = tvcfRes.matteVideoKey();
                tvcfMotionSpecJson = objectMapper.writeValueAsString(tvcfRes.resolvedMotionSpec());
                if (tvcfRes.resolvedCues() != null && !tvcfRes.resolvedCues().isEmpty()) {
                    cues = tvcfRes.resolvedCues();
                }
                String tvcfTag = "TVCF(" + ctx.tvcfTemplate().getCode()
                        + (tvcfRes.usedRvmMatte() ? "+인물분리" : "")
                        + (tvcfRes.usedRemotion() ? "+키네틱타이포" : "")
                        + (tvcfRes.sfxCount() > 0 ? "+SFX " + tvcfRes.sfxCount() + "건" : "") + ")";
                composed = new FfmpegVideoComposerService.ComposeResult(
                        tvcfRes.videoStorageKey(), tvcfRes.videoPublicUrl(),
                        composed.srtStorageKey(),
                        tvcfRes.thumbnailStorageKey(),
                        tvcfRes.thumbnailStorageKey() == null ? null : "/api/v1/files/" + tvcfRes.thumbnailStorageKey(),
                        tvcfRes.rawMasterStorageKey(),
                        false,
                        composed.summaryLog() + " · " + tvcfTag);
            } else if (ctx.bgmPreset() != BgmPresetCode.NONE || (endingCardSpec != null && endingCardSpec.enabled())) {
                // v6.1 폴백 무결성 보장: TVCF 워커가 오프라인이라 폴백한 경우에도 사용자 BGM과
                // AI 기본법 필수 고지 워터마크가 포함된 공식 엔딩카드를 누락 없이 재합성
                var fallbackComposed = composerService.compose(
                        new FfmpegVideoComposerService.ComposeRequest(
                                job.requestId(), job.targetVersion(), job.resolution(), ctx.aspectRatio(),
                                ctx.bgmPreset(), bgmPath,
                                ttsPath, ctx.subtitleStyle(),
                                showWatermark, policy.aiWatermarkText(), clipInputs, cues,
                                endingCardSpec
                        ));
                if (fallbackComposed != null && !fallbackComposed.placeholder()) {
                    storageService.deleteQuietly(composed.videoStorageKey());
                    storageService.deleteQuietly(composed.thumbnailStorageKey());
                    storageService.deleteQuietly(composed.rawMasterStorageKey());
                    composed = fallbackComposed;
                }
            }
        } else if (willRunTvcfPost) {
            Map<String, Object> spec = tvcfMotionOrchestratorService.buildEffectiveMotionSpec(
                    ctx.tvcfTemplate(), tvcfMotionOrchestratorService.parseMotionSpecJson(ctx.motionSpecJson()),
                    ctx.title(), ctx.dept(), ctx.selectedFacts(), scenes, cues, ctx.durationSec());
            tvcfMotionSpecJson = objectMapper.writeValueAsString(spec);
        }
        // v7.1: 방송 성우 보이스오버 영상은 클린 마스터(-raw.mp4 · 순수 한국어 성우 트랙)에 대해 자동 Whisper 음성 QA를 채워
        // 검수실에서 Kling 무음 트랙 오진 없이 정확한 한국어 발화 확인률을 즉시 표시합니다.
        if (useExternalVoiceover && "{}".equals(speechQaJson) && composed != null && !composed.placeholder()
                && composed.rawMasterStorageKey() != null && storageService.sizeBytes(composed.rawMasterStorageKey()) > 256L
                && cues != null && !cues.isEmpty()) {
            try {
                Path cleanVoMaster = storageService.resolveManagedPath(composed.rawMasterStorageKey());
                var voQa = subtitleTimingAlignerService.alignCuesToSingleMedia(
                        cleanVoMaster, cues, ctx.durationSec(), ctx.durationSec() + 0.5);
                if (voQa.speechQa() != null) {
                    speechQaJson = objectMapper.writeValueAsString(voQa.speechQa());
                }
            } catch (Exception e) {
                log.debug("Auto Supertonic voiceover Speech QA skipped for req #{}: {}", job.requestId(), e.getMessage());
            }
        }
        // v2.2: 완성 MP4를 학교 RTX 4090 로컬 Vision LLM(qwen2.5vl:7b · $0)으로 자동 화면 검수해 speech_qa_json.visualQa에 병합
        if (visualFrameQaService != null && composed != null && !composed.placeholder()
                && composed.videoStorageKey() != null && !composed.videoStorageKey().isBlank()) {
            try {
                Path finalMp4Path = storageService.resolveManagedPath(composed.videoStorageKey());
                var visualQaOpt = visualFrameQaService.inspectVideo(
                        finalMp4Path, ctx.durationSec(), cues, ctx.dept(), ctx.title());
                if (visualQaOpt.isPresent()) {
                    speechQaJson = visualFrameQaService.mergeVisualQaIntoSpeechQaJson(speechQaJson, visualQaOpt.get());
                    log.info("Auto Vision QA for req #{} v{}: score={} severity={}",
                            job.requestId(), job.targetVersion(), visualQaOpt.get().visualScore(), visualQaOpt.get().severity());
                }
            } catch (Exception e) {
                log.debug("Auto Vision QA skipped for req #{}: {}", job.requestId(), e.getMessage());
            }
        }
        } finally {
            // 2막 분할(segments>=2) 연속 마스터 MP4 중 DB 미참조 임시 파일 즉시 회수 (v2.22 디스크 누수 방지)
            for (String ephemeralKey : ephemeralSegmentKeys) {
                storageService.deleteQuietly(ephemeralKey);
            }
        }

        final String cuesJson = objectMapper.writeValueAsString(cues);
        // V8 기획 스냅샷: 이 버전이 어떤 제목·학과·시안·장면 대본으로 만들어졌는지 불변 기록으로 남김
        final String planSnapshotJson = buildPlanSnapshotJson(ctx, scenes);
        String versionNote = switch (job.jobType()) {
            case "SUBTITLE_ONLY" -> "자막 경량 재합성 ($0)";
            case "PARTIAL_REGEN" -> job.targetSceneNos().isEmpty()
                    ? "부분 재생성 v" + job.targetVersion()
                    : "선택 컷(" + job.targetSceneNos() + ") 부분 재생성 v" + job.targetVersion();
            default -> job.targetVersion() == 1 ? "최초 생성본" : "수정 후 재생성 v" + job.targetVersion();
        };

        final FfmpegVideoComposerService.ComposeResult finalComposed = composed;
        final String finalTvcfMatteKey = tvcfMatteKey;
        final String finalTvcfMotionSpecJson = tvcfMotionSpecJson;
        final String finalSpeechQaJson = speechQaJson;

        // 단일 완료 TX: content_requests -> pipeline_jobs 순으로 잠그고 RUNNING 상태일 때만 원자적 커밋 + 고아/교체 파일 완전 정리 (QA10 P1-8)
        String[] replacedVideoKeyHolder = { null };
        String[] replacedThumbKeyHolder = { null };
        boolean committed = false;
        try {
            committed = Boolean.TRUE.equals(txTemplate.execute(s -> {
                List<String> prevThumbs = jdbcTemplate.queryForList(
                        "SELECT thumb_image_url FROM content_requests WHERE id = ? FOR UPDATE",
                        String.class, job.requestId());
                if (!prevThumbs.isEmpty() && prevThumbs.get(0) != null
                        && prevThumbs.get(0).startsWith("/api/v1/files/videos/")
                        && finalComposed.thumbnailPublicUrl() != null
                        && !prevThumbs.get(0).equals(finalComposed.thumbnailPublicUrl())) {
                    replacedThumbKeyHolder[0] = prevThumbs.get(0).substring("/api/v1/files/".length());
                }
                int updatedJob = jdbcTemplate.update(
                        "UPDATE pipeline_jobs SET status = 'DONE', finished_at = NOW(), updated_at = NOW() "
                                + "WHERE id = ? AND status = 'RUNNING'",
                        job.id());
                if (updatedJob == 0) {
                    // 합성 도중 취소되거나 재시도 잡에 의해 대체된 경우 늦게 도착한 산출물을 폐기
                    log.warn("Pipeline job #{} (request #{}) was superseded before completion; discarding late output",
                            job.id(), job.requestId());
                    return false;
                }

                List<String> prevVideoKeys = jdbcTemplate.queryForList(
                        "SELECT video_s3_key FROM video_versions WHERE request_id = ? AND version = ? AND video_s3_key IS NOT NULL",
                        String.class, job.requestId(), job.targetVersion());
                if (!prevVideoKeys.isEmpty() && !prevVideoKeys.get(0).equals(finalComposed.videoStorageKey())) {
                    replacedVideoKeyHolder[0] = prevVideoKeys.get(0);
                }

                markStepDoneUnchecked(job.requestId(), job.id(), PipelineStep.COMPOSE, BigDecimal.ZERO, 3,
                        "배경음악·자막 하나로 합치기 완료", finalComposed.summaryLog(), null);

                // V8 plan_snapshot_json + V13 matte_video_key / motion_spec_json + V14 speech_qa_json 영속화
                jdbcTemplate.update(
                        "INSERT INTO video_versions (request_id, version, resolution, video_s3_key, video_url, cues_json, note, plan_snapshot_json, matte_video_key, motion_spec_json, speech_qa_json) "
                                + "VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?::jsonb, ?, ?::jsonb, ?::jsonb) "
                                + "ON CONFLICT (request_id, version) DO UPDATE SET "
                                + "resolution = EXCLUDED.resolution, video_s3_key = EXCLUDED.video_s3_key, "
                                + "video_url = EXCLUDED.video_url, cues_json = EXCLUDED.cues_json, note = EXCLUDED.note, "
                                + "matte_video_key = COALESCE(EXCLUDED.matte_video_key, video_versions.matte_video_key), "
                                + "motion_spec_json = EXCLUDED.motion_spec_json, "
                                + "speech_qa_json = CASE WHEN EXCLUDED.speech_qa_json <> '{}'::jsonb THEN EXCLUDED.speech_qa_json ELSE video_versions.speech_qa_json END, "
                                + "plan_snapshot_json = CASE "
                                + "WHEN video_versions.plan_snapshot_json = '{}'::jsonb OR ? <> 'SUBTITLE_ONLY' "
                                + "THEN EXCLUDED.plan_snapshot_json ELSE video_versions.plan_snapshot_json END",
                        job.requestId(), job.targetVersion(), job.resolution().getCode(),
                        finalComposed.videoStorageKey(), finalComposed.videoPublicUrl(), cuesJson, versionNote,
                        planSnapshotJson, finalTvcfMatteKey, finalTvcfMotionSpecJson, finalSpeechQaJson, job.jobType());

                jdbcTemplate.update(
                        "UPDATE content_requests SET status = 'REVIEW_PENDING', current_version = ?, "
                                + "thumb_image_url = COALESCE(?, thumb_image_url), "
                                + "updated_at = NOW() "
                                + "WHERE id = ? AND status = 'GENERATING'",
                        job.targetVersion(), finalComposed.thumbnailPublicUrl(), job.requestId());

                // 완료 커밋과 동일 트랜잭션에서 검수자/관리자·요청자 알림과 감사 로그를 기록해 알림 유실 방지
                notificationService.notifyRoles(
                        List.of(UserRole.REVIEWER, UserRole.ADMIN),
                        "검수 요청: ‘" + ctx.title() + "’ v" + job.targetVersion() + " 영상이 완성되었습니다.",
                        "/requests/" + job.requestId() + "/review");
                notificationService.notifyUser(
                        ctx.requesterId(),
                        "요청하신 ‘" + ctx.title() + "’ v" + job.targetVersion() + " 영상 제작이 완료되어 검수 대기 중입니다.",
                        "/requests/" + job.requestId() + "/review");
                auditLogService.record(null, "시스템 워커", "영상 파이프라인 완료",
                        "#" + job.requestId() + " v" + job.targetVersion() + " " + ctx.title());
                return true;
            }));
        } catch (RuntimeException e) {
            // DB 커밋 예외 시 방금 합성한 최종 MP4·썸네일·무자막 원본 마스터를 즉시 삭제
            storageService.deleteQuietly(composed.videoStorageKey());
            storageService.deleteQuietly(composed.thumbnailStorageKey());
            storageService.deleteQuietly(composed.rawMasterStorageKey());
            throw e;
        }
        if (!committed) {
            // 대체된 잡의 늦은 산출물 즉시 회수
            storageService.deleteQuietly(composed.videoStorageKey());
            storageService.deleteQuietly(composed.thumbnailStorageKey());
            storageService.deleteQuietly(composed.rawMasterStorageKey());
        } else {
            if (replacedVideoKeyHolder[0] != null) {
                // 같은 버전을 덮어쓴 경우 참조가 남은 썸네일/원본을 지워 404가 나지 않도록 미참조 검증 후 안전 삭제
                deleteStorageKeyIfUnreferenced(replacedVideoKeyHolder[0]);
                deleteStorageKeyIfUnreferenced(FfmpegVideoComposerService.extractThumbnailKey(replacedVideoKeyHolder[0]));
                deleteStorageKeyIfUnreferenced(FfmpegVideoComposerService.extractRawMasterKey(replacedVideoKeyHolder[0]));
            }
            if (replacedThumbKeyHolder[0] != null) {
                deleteStorageKeyIfUnreferenced(replacedThumbKeyHolder[0]);
            }
        }
    }

    // ==========================================================================
    // 4. 컷 작업 영속화 및 Kling 4.0 연속 멀티샷(V7 마스터 · 5초 슬라이스) 실행
    // ==========================================================================

    /**
     * 완료된 컷 결과를 {@code job_cut_tasks}에 UPSERT({@code (request_id, version, scene_no)} 유일 키 기준)합니다.
     * 기존에 다른 클립 키가 저장되어 있었다면 호출자가 DB 커밋 이후 고아 파일 정리({@link #deleteStorageKeyIfUnreferenced})할 수 있도록
     * 이전 {@code clip_s3_key}를 반환합니다.
     *
     * @return 교체된 이전 클립 스토리지 키(신규 등록이거나 동일 키면 {@code null})
     */
    private String upsertCutTask(
            QueuedJob job,
            RequestContext ctx,
            ProposalSceneDto sc,
            int cutDur,
            String interactionId,
            String clipKey,
            String clipUrl,
            BigDecimal costUsd
    ) {
        List<String> prevKeys = jdbcTemplate.queryForList(
                "SELECT clip_s3_key FROM job_cut_tasks WHERE request_id = ? AND version = ? AND scene_no = ? AND clip_s3_key IS NOT NULL",
                String.class, job.requestId(), job.targetVersion(), sc.sceneNo());
        String oldKey = (!prevKeys.isEmpty() && !prevKeys.get(0).equals(clipKey)) ? prevKeys.get(0) : null;
        jdbcTemplate.update(
                "INSERT INTO job_cut_tasks ("
                        + "request_id, job_id, version, scene_no, interaction_id, prompt_en, ref_photo_id, "
                        + "duration_str, resolution, aspect_ratio, status, attempts, clip_s3_key, clip_public_url, cost_usd"
                        + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'DONE', 1, ?, ?, ?) "
                        + "ON CONFLICT (request_id, version, scene_no) DO UPDATE SET "
                        + "job_id = EXCLUDED.job_id, interaction_id = EXCLUDED.interaction_id, "
                        + "prompt_en = EXCLUDED.prompt_en, ref_photo_id = EXCLUDED.ref_photo_id, "
                        + "duration_str = EXCLUDED.duration_str, resolution = EXCLUDED.resolution, "
                        + "aspect_ratio = EXCLUDED.aspect_ratio, status = 'DONE', attempts = job_cut_tasks.attempts + 1, "
                        + "clip_s3_key = EXCLUDED.clip_s3_key, clip_public_url = EXCLUDED.clip_public_url, "
                        + "cost_usd = EXCLUDED.cost_usd, error_message = NULL, updated_at = NOW()",
                job.requestId(), job.id(), job.targetVersion(), sc.sceneNo(), interactionId,
                sc.visualPromptEn() == null ? "" : sc.visualPromptEn(),
                sc.photoId(), cutDur + "s", job.resolution().getCode(), ctx.aspectRatio().getCode(),
                clipKey, clipUrl, costUsd.setScale(4, RoundingMode.HALF_UP));
        return oldKey;
    }

    /** 병렬 생성 큐에 투입할 5초 컷 작업 단위 (원래 배치 슬롯 인덱스를 보존해 순서대로 합칩니다). */
    private record PendingCut(int slot, ProposalSceneDto scene, int cutDur, boolean talking) {}

    /** 개별 5초 컷 생성·저장 완료 결과 (원래 슬롯·저장 키·길이·발화 여부·과금액). */
    private record GeneratedCut(int slot, String clipStorageKey, int cutDur, boolean talking, BigDecimal cost) {}

    /** 연속 멀티샷 배치 실행 결과 (COMPOSE 투입 클립 목록, 총 과금액, 단계 요약 문구, COMPOSE 후 삭제할 임시 세그먼트 키 목록). */
    private record ContinuousBatchOutcome(
            List<FfmpegVideoComposerService.ClipInput> clipInputs,
            BigDecimal totalCost,
            String previewText,
            List<String> ephemeralSegmentKeys
    ) {}

    /**
     * 전체 5초 비트 목록을 Kling 4.0 실효 모델의 1회 최대 연속 생성 초수(kling-4.0=30초, kling-4.0-flash=20초)에 맞춰
     * 균등한 연속 막(Segment)으로 분할합니다 (v2.17).
     * - kling-4.0: 15초→[15초], 20초→[20초], 30초→[30초] (1편 연속, 5초 끊김 0회)
     * - kling-4.0-flash: 15초→[15초], 20초→[20초], 30초→[15초, 15초] (균등 2막, 전환 단 1회)
     *
     * @param scenes           순서대로 정렬된 장면(5초 비트) 목록
     * @param maxSingleClipSec 현재 모델·해상도의 1회 연속 생성 상한 초수
     * @return 각 원소가 1회 Kling 연속 호출 단위가 되는 세그먼트 목록
     */
    public static List<List<ProposalSceneDto>> partitionScenesIntoContinuousSegments(
            List<ProposalSceneDto> scenes,
            int maxSingleClipSec
    ) {
        if (scenes == null || scenes.isEmpty()) {
            return List.of();
        }
        int safeMax = Math.max(5, maxSingleClipSec);
        int totalSec = 0;
        for (ProposalSceneDto sc : scenes) {
            totalSec += (sc.durationSec() != null && sc.durationSec() > 0) ? Math.min(sc.durationSec(), 5) : 5;
        }
        if (totalSec <= safeMax) {
            return List.of(List.copyOf(scenes));
        }
        // 전체 길이가 모델 1회 상한을 넘으면 올림 나눗셈으로 최소 막 수를 구해 각 막의 길이가 최대한 균등해지도록 배분
        int segmentCount = Math.max(2, (totalSec + safeMax - 1) / safeMax);
        List<List<ProposalSceneDto>> result = new ArrayList<>(segmentCount);
        int n = scenes.size();
        int baseSize = n / segmentCount;
        int extra = n % segmentCount;
        int cursor = 0;
        for (int i = 0; i < segmentCount && cursor < n; i++) {
            int take = baseSize + (i < extra ? 1 : 0);
            if (take <= 0) {
                continue;
            }
            List<ProposalSceneDto> chunk = new ArrayList<>();
            int chunkSec = 0;
            while (cursor < n && chunk.size() < take) {
                ProposalSceneDto sc = scenes.get(cursor);
                int d = (sc.durationSec() != null && sc.durationSec() > 0) ? Math.min(sc.durationSec(), 5) : 5;
                if (!chunk.isEmpty() && chunkSec + d > safeMax) {
                    break;
                }
                chunk.add(sc);
                chunkSec += d;
                cursor++;
            }
            if (!chunk.isEmpty()) {
                result.add(chunk);
            }
        }
        // 가변 길이 컷 때문에 앞 루프에서 safeMax 제한으로 남은 꼬리 컷이 있으면 추가 세그먼트로 수거
        while (cursor < n) {
            List<ProposalSceneDto> tail = new ArrayList<>();
            int tailSec = 0;
            while (cursor < n) {
                ProposalSceneDto sc = scenes.get(cursor);
                int d = (sc.durationSec() != null && sc.durationSec() > 0) ? Math.min(sc.durationSec(), 5) : 5;
                if (!tail.isEmpty() && tailSec + d > safeMax) {
                    break;
                }
                tail.add(sc);
                tailSec += d;
                cursor++;
            }
            result.add(tail);
        }
        return result;
    }

    /**
     * 이전 개별 5초 컷 실행 도중 세그먼트 내부의 일부 컷만 DONE된 상태라면,
     * 연속 멀티샷 모드로 전환해 이미 과금된 컷을 덮어쓰지 않고 기존 5초 컷 재개 경로를 유지하도록 경계 무결성을 검사합니다.
     *
     * @return 모든 세그먼트가 '전부 미완료' 또는 '전부 완료' 상태이면 {@code true}
     */
    private static boolean hasCleanSegmentResumeBoundary(
            List<List<ProposalSceneDto>> segments,
            Map<Integer, PreviousCut> targetVersionDoneCuts
    ) {
        if (targetVersionDoneCuts == null || targetVersionDoneCuts.isEmpty()) {
            return true;
        }
        for (List<ProposalSceneDto> seg : segments) {
            long doneCount = seg.stream().filter(sc -> targetVersionDoneCuts.containsKey(sc.sceneNo())).count();
            if (doneCount > 0 && doneCount < seg.size()) {
                return false;
            }
        }
        return true;
    }

    /**
     * Kling 4.0 연속 멀티샷 세그먼트 실행 + V7 원본 추적({@code source_task_id}/{@code source_video_key}/{@code source_duration_sec})
     * + FFmpeg 5초 분할 슬라이스 저장(S06 구간별 $0 부분 재생성 호환).
     *
     * <p>세그먼트별 처리 순서:
     * <ol>
     *   <li>이미 완료된 세그먼트(재시도 시)는 5초 슬라이스를 재사용해 중복 과금 차단.</li>
     *   <li>첨부 사진과 주인공 기준 프레임을 중복 없이 {@code @ref_1 .. @ref_10}으로 매핑.</li>
     *   <li>직전 시도에서 제출만 된 {@code RUNNING} 앵커 작업 ID가 있으면 재제출 대신 이어받기(이중 과금 방지).</li>
     *   <li>생성 완료 후 실측 길이 비율에 맞춰 5초 슬라이스를 잘라 {@code job_cut_tasks}에 적재하고,
     *       비용을 컷 수로 정확히 분배(마지막 컷 반올림 잔차 보정)해 {@code ai_cost_ledger}와 원자적 기록.</li>
     *   <li>최종 COMPOSE에는 자르지 않은 연속 마스터 세그먼트 클립 그대로 투입해 5초 끊김을 없애며,
     *       2막 분할 시 1막 후반부 주인공 프레임을 자동 추출해 2막 {@code @ref}로 체이닝.</li>
     * </ol>
     * </p>
     */
    private ContinuousBatchOutcome executeContinuousSegments(
            QueuedJob job,
            RequestContext ctx,
            Map<String, RequestPhotoRef> photoRefs,
            String explicitCharRefKey,
            Map<Integer, PreviousCut> prevCuts,
            Map<Integer, PreviousCut> targetVersionDoneCuts,
            List<List<ProposalSceneDto>> segments,
            boolean useExternalVoiceover
    ) {
        List<FfmpegVideoComposerService.ClipInput> clipInputs = new ArrayList<>();
        List<String> sourceTaskIds = new ArrayList<>();
        List<String> ephemeralSegmentKeys = new ArrayList<>();
        String primarySourceVideoKey = null;
        BigDecimal totalCost = BigDecimal.ZERO;
        int reusedSegments = 0;
        AtomicReference<String> autoProtagonistFrameRef = new AtomicReference<>();
        boolean completedAllSegments = false;

        try {
            // v2+ 1차→2차 연속 수정 시 1차 영상의 주인공 외형(@ref_char)을 자동 추출·고정 (v2.18)
            if (job.targetVersion() > 1 && ctx.keepProtagonist()) {
                seedProtagonistAnchorFromPreviousVersion(
                        job, ctx, prevCuts, Set.of(), explicitCharRefKey, autoProtagonistFrameRef);
            }
            for (int segIdx = 1; segIdx <= segments.size(); segIdx++) {
                List<ProposalSceneDto> segScenes = segments.get(segIdx - 1);
                int segDurationSec = 0;
                boolean anyTalking = false;
                for (ProposalSceneDto sc : segScenes) {
                    segDurationSec += (sc.durationSec() != null && sc.durationSec() > 0) ? Math.min(sc.durationSec(), 5) : 5;
                    if (!useExternalVoiceover && isTalkingCut(ctx.talkingVideo(), sc.sceneNo(), sc.visualPromptEn())) {
                        anyTalking = true;
                    }
                }

                boolean allScenesAlreadyDone = targetVersionDoneCuts != null
                        && segScenes.stream().allMatch(sc -> targetVersionDoneCuts.containsKey(sc.sceneNo()));
                if (allScenesAlreadyDone) {
                    // 재시도 시 이미 완료된 막(예: 2막 중 1막)은 기존 저장 컷을 그대로 투입해 이중 과금 방지
                    reusedSegments++;
                    for (ProposalSceneDto sc : segScenes) {
                        PreviousCut done = targetVersionDoneCuts.get(sc.sceneNo());
                        int d = (sc.durationSec() != null && sc.durationSec() > 0) ? Math.min(sc.durationSec(), 5) : 5;
                        boolean talking = isTalkingCut(ctx.talkingVideo(), sc.sceneNo(), sc.visualPromptEn());
                        Path donePath = safePathOrNull(done.clipS3Key());
                        clipInputs.add(new FfmpegVideoComposerService.ClipInput(donePath, d, talking));
                        if (segIdx < segments.size() && explicitCharRefKey == null && autoProtagonistFrameRef.get() == null) {
                            tryCaptureProtagonistFrame(job, explicitCharRefKey, autoProtagonistFrameRef, talking, sc.sceneNo(), donePath);
                        }
                    }
                    continue;
                }

                txTemplate.executeWithoutResult(s -> {
                    ensureJobStillRunning(job.id());
                    touchJobHeartbeat(job.id());
                });

                // 1) 세그먼트 내 첨부 사진들을 @ref_1 .. @ref_10으로 중복 없이 정리
                //    장소 사진은 최대 9개(@ref_1..@ref_9)까지만 채워 마지막 1슬롯(@ref_10)을 주인공 캐릭터용으로 확보
                //    v7.2 안전장치: 요청에 실제 학교 사진(photoRefs)이 첨부되어 있는데 시안 장면에 photoId가 누락(null)된 경우에도
                //    첨부 사진을 장면 성격(드론/야외 vs 실내/실습)에 맞춰 자동 바인딩해 Kling T2V 허구 건물 생성을 100% 원천 차단!
                List<VideoGeneratorAdapter.MultiShotRefImage> refImages = new ArrayList<>();
                Map<String, String> keyToRefId = new LinkedHashMap<>();
                Map<Integer, String> sceneRefIdMap = new LinkedHashMap<>();
                bindSegmentReferencePhotos(segScenes, photoRefs, refImages, keyToRefId, sceneRefIdMap);
                String characterRefId = null;
                String charKey = explicitCharRefKey != null ? explicitCharRefKey : autoProtagonistFrameRef.get();
                if (charKey != null && !charKey.isBlank()) {
                    characterRefId = keyToRefId.get(charKey);
                    if (characterRefId == null && refImages.size() < 10) {
                        characterRefId = "ref_" + (refImages.size() + 1);
                        keyToRefId.put(charKey, characterRefId);
                        refImages.add(new VideoGeneratorAdapter.MultiShotRefImage(
                                characterRefId, charKey, "CHARACTER", "Main Korean university student protagonist"));
                    }
                }

                // 2) 이전 시도에서 제출만 완료된 연속 세그먼트 작업 ID 재개(이중 과금 방지)
                //    세그먼트의 첫 컷(anchorScene) 행을 세그먼트 전체의 interaction_id 보관 지점으로 사용
                ProposalSceneDto anchorScene = segScenes.get(0);
                final int finalSegDur = segDurationSec;
                final int finalSegIdx = segIdx;
                String resumableTaskId = txTemplate.execute(
                        s -> findResumableContinuousTask(job, ctx, anchorScene, finalSegDur));

                VideoGeneratorAdapter.CutTaskTracker tracker = new VideoGeneratorAdapter.CutTaskTracker() {
                    @Override
                    public String resumableTaskId() {
                        return resumableTaskId;
                    }

                    @Override
                    public void onTaskSubmitted(String taskId) {
                        txTemplate.executeWithoutResult(s -> {
                            // 행 잠금으로 RUNNING 재확인 후 즉시 interaction_id와 V7 source_task_id를 기록해 크래시 후 재개 보장
                            ensureJobStillRunningForUpdate(job.id());
                            markCutTaskSubmitted(job, ctx, anchorScene, finalSegDur, taskId);
                            if (finalSegIdx == 1) {
                                persistJobSourceTaskSubmitted(job.id(), taskId, ctx.durationSec());
                            }
                            touchJobHeartbeat(job.id());
                        });
                    }

                    @Override
                    public void onPollHeartbeat() {
                        // Kling 장기 생성(최대 ~10분) 중 15분 좀비 판정에 걸리지 않도록 폴링마다 updated_at 하트비트 갱신
                        txTemplate.executeWithoutResult(s -> touchJobHeartbeat(job.id()));
                    }
                };

                boolean allowNativeBgm = !useExternalVoiceover
                        && (ctx.bgmPreset() == null || ctx.bgmPreset() == BgmPresetCode.NONE);
                VideoGeneratorAdapter.CutGenerationResult generated = videoGeneratorAdapter.generateContinuous(
                        new VideoGeneratorAdapter.ContinuousGenerationCommand(
                                job.requestId(),
                                job.targetVersion(),
                                segIdx,
                                segDurationSec,
                                job.resolution(),
                                ctx.aspectRatio(),
                                segScenes,
                                refImages,
                                sceneRefIdMap,
                                characterRefId,
                                aiProperties.getLipsyncMode(),
                                anyTalking,
                                ctx.storyScenarioMode(),
                                allowNativeBgm,
                                ctx.videoModel()
                        ),
                        tracker
                );

                BigDecimal segCost = generated.costUsd() == null
                        ? BigDecimal.ZERO : generated.costUsd().setScale(4, RoundingMode.HALF_UP);
                Path segmentClipPath = safePathOrNull(generated.clipStorageKey());

                // 3) FFmpeg로 실측 길이에 비례한 5초 단위 슬라이스를 추출해 job_cut_tasks에 보관 (EOF 초과 시 30초 마스터 오염 방지 — v2.23)
                //    Kling 반환 영상이 요청 초수보다 미세하게 짧을 수 있으므로 durationScale로 각 컷 길이를 비례 축소
                List<String> slicedKeysForCleanup = new ArrayList<>();
                Map<Integer, String> sceneClipKeys = new LinkedHashMap<>();
                boolean realSegmentClip = segmentClipPath != null
                        && storageService.sizeBytes(generated.clipStorageKey()) > 256L;
                double actualSegDur = realSegmentClip
                        ? composerService.probeClipDurationSec(segmentClipPath, segDurationSec)
                        : segDurationSec;
                int totalNominalBeat = segScenes.stream()
                        .mapToInt(sc -> (sc.durationSec() != null && sc.durationSec() > 0) ? Math.min(sc.durationSec(), 5) : 5)
                        .sum();
                double durationScale = (totalNominalBeat > 0 && actualSegDur > 0.5 && actualSegDur < totalNominalBeat - 0.1)
                        ? actualSegDur / totalNominalBeat
                        : 1.0;
                // 실제 화면 전환점을 먼저 탐지해 유효하면 그 지점으로 자르고, 실패 시 계획 길이 비율로 안전 폴백
                List<Double> visualCutBoundaries = List.of();
                if (realSegmentClip && segScenes.size() > 1 && tvcfMotionOrchestratorService != null) {
                    try {
                        List<Double> detected = tvcfMotionOrchestratorService.detectVisualCutBoundaries(
                                segmentClipPath, Map.of(), null, segScenes.size(), actualSegDur);
                        if (validCuts(detected, segScenes.size(), actualSegDur)) {
                            visualCutBoundaries = detected;
                        }
                    } catch (RuntimeException failure) {
                        log.warn("Visual cut boundary detection unavailable, falling back to nominal split", failure);
                    }
                }
                double offsetSec = 0.0;
                for (int idx = 0; idx < segScenes.size(); idx++) {
                    ProposalSceneDto sc = segScenes.get(idx);
                    int beatDur = (sc.durationSec() != null && sc.durationSec() > 0) ? Math.min(sc.durationSec(), 5) : 5;
                    double scaledDur = Math.max(0.5, beatDur * durationScale);
                    if (!visualCutBoundaries.isEmpty() && idx < visualCutBoundaries.size()) {
                        scaledDur = visualCutBoundaries.get(idx) - offsetSec;
                    } else if (idx == segScenes.size() - 1 && actualSegDur > offsetSec + 0.5) {
                        scaledDur = !visualCutBoundaries.isEmpty()
                                ? actualSegDur - offsetSec
                                : Math.min(scaledDur, actualSegDur - offsetSec);
                    }
                    String candidateSliceKey = "videos/" + FfmpegVideoComposerService.newPhysicalMediaToken() + ".mp4";
                    String actualSliceKey = composerService.sliceClipSegment(segmentClipPath, offsetSec, scaledDur, candidateSliceKey);
                    if (actualSliceKey != null) {
                        slicedKeysForCleanup.add(actualSliceKey);
                        sceneClipKeys.put(sc.sceneNo(), actualSliceKey);
                    } else if (!realSegmentClip || segScenes.size() == 1) {
                        // stub 더미 파일이거나 1컷짜리 세그먼트인 경우에만 원본 키를 그대로 매핑
                        sceneClipKeys.put(sc.sceneNo(), generated.clipStorageKey());
                    } else {
                        // 실 영상 슬라이스 실패 시 30초 통짜 마스터를 5초 컷에 넣어버리면 부분 재생성 때 30초가 반복되므로 의도적으로 누락
                        log.warn("Continuous clip slice failed at cut #{} (offset={}s, actualDur={}s); omitting full master from job_cut_tasks to prevent partial-regen duplication",
                                sc.sceneNo(), offsetSec, actualSegDur);
                    }
                    offsetSec += scaledDur;
                }

                // 4) 단일 트랜잭션으로 모든 컷 행·원본 추적 컬럼(V7)·비용 원장(V6) 원자적 기록
                if (generated.interactionId() != null && !generated.interactionId().isBlank()) {
                    sourceTaskIds.add(generated.interactionId().trim());
                }
                // 2구간 분할(Flash 30s = 15s×2막) 시 15초짜리 1막 파일이 30초 전체 source_video_key로 오저장되지 않도록 단일 세그먼트일 때만 기록 (v2.21)
                if (segments.size() == 1 && primarySourceVideoKey == null && generated.clipStorageKey() != null) {
                    primarySourceVideoKey = generated.clipStorageKey();
                }
                final String mergedSourceTaskId = String.join(",", sourceTaskIds);
                final String finalPrimaryVideoKey = primarySourceVideoKey;
                List<String> replacedOldClips = new ArrayList<>();
                try {
                    txTemplate.executeWithoutResult(s -> {
                        ensureJobStillRunning(job.id());
                        touchJobHeartbeat(job.id());
                        int count = segScenes.size();
                        // 소수점 4자리 절사 후 마지막 컷에 잔차를 몰아줘 컷별 비용 합계 == 세그먼트 실제 과금액(segCost) 불변식 유지
                        BigDecimal perSceneBase = count > 0
                                ? segCost.divide(BigDecimal.valueOf(count), 4, RoundingMode.DOWN)
                                : BigDecimal.ZERO;
                        BigDecimal distributed = BigDecimal.ZERO;
                        for (int i = 0; i < count; i++) {
                            ProposalSceneDto sc = segScenes.get(i);
                            int beatDur = (sc.durationSec() != null && sc.durationSec() > 0) ? Math.min(sc.durationSec(), 5) : 5;
                            BigDecimal sceneCost = (i == count - 1)
                                    ? segCost.subtract(distributed).setScale(4, RoundingMode.HALF_UP)
                                    : perSceneBase;
                            distributed = distributed.add(sceneCost);
                            String clipKey = sceneClipKeys.get(sc.sceneNo());
                            if (clipKey != null || !realSegmentClip) {
                                String clipUrl = clipKey == null ? null : "/api/v1/files/" + clipKey;
                                String oldClip = upsertCutTask(
                                        job, ctx, sc, beatDur, generated.interactionId(),
                                        clipKey, clipUrl, sceneCost);
                                if (oldClip != null && !oldClip.equals(generated.clipStorageKey())) {
                                    replacedOldClips.add(oldClip);
                                }
                            }
                        }
                        persistJobSourceCompleted(job.id(), mergedSourceTaskId, finalPrimaryVideoKey, ctx.durationSec());
                        if (segCost.compareTo(BigDecimal.ZERO) > 0) {
                            jdbcTemplate.update(
                                    "UPDATE content_requests SET total_cost_usd = total_cost_usd + ?, updated_at = NOW() WHERE id = ?",
                                    segCost, job.requestId());
                            jdbcTemplate.update(
                                    "INSERT INTO ai_cost_ledger (request_id, source, cost_usd) VALUES (?, 'CUT', ?)",
                                    job.requestId(), segCost);
                        }
                    });
                } catch (RuntimeException e) {
                    // DB 기록 실패·선점 해제 시 방금 생성한 마스터·슬라이스 고아 파일 전부 즉시 회수
                    storageService.deleteQuietly(generated.clipStorageKey());
                    for (String k : slicedKeysForCleanup) {
                        storageService.deleteQuietly(k);
                    }
                    throw e;
                }
                // 커밋 완료 후 교체된 구 클립은 다른 버전/잡에서 참조하지 않을 때만 안전 삭제
                for (String oldKey : replacedOldClips) {
                    deleteStorageKeyIfUnreferenced(oldKey);
                }

                // 최종 합성(STEP 5)에는 5초로 자르지 않은 연속 마스터 세그먼트 클립 그대로 투입 → 5초 끊김 0회!
                clipInputs.add(new FfmpegVideoComposerService.ClipInput(segmentClipPath, segDurationSec, anyTalking));
                // 2막 분할 등으로 DB(source_video_key, job_cut_tasks) 어디에도 영구 참조되지 않는 마스터는 COMPOSE 직후 삭제 목록에 등록
                if (generated.clipStorageKey() != null
                        && !generated.clipStorageKey().equals(primarySourceVideoKey)
                        && !sceneClipKeys.containsValue(generated.clipStorageKey())) {
                    ephemeralSegmentKeys.add(generated.clipStorageKey());
                }
                totalCost = totalCost.add(segCost);

                // 2막(Flash 30초 = 15초×2막) 시 1막 후반부 주인공 프레임을 추출해 2막 @ref로 자동 체이닝
                if (segIdx < segments.size() && explicitCharRefKey == null
                        && autoProtagonistFrameRef.get() == null && anyTalking && segmentClipPath != null) {
                    String candidateRef = "tmp/autoref_" + job.requestId() + "_v" + job.targetVersion() + "_"
                            + UUID.randomUUID().toString().replace("-", "").substring(0, 8) + ".jpg";
                    String extracted = composerService.extractLateReferenceFrameKey(segmentClipPath, candidateRef, segDurationSec);
                    if (extracted != null && !autoProtagonistFrameRef.compareAndSet(null, extracted)) {
                        storageService.deleteQuietly(extracted);
                    }
                }
            }
            completedAllSegments = true;
        } finally {
            String extractedKey = autoProtagonistFrameRef.get();
            if (extractedKey != null) {
                storageService.deleteQuietly(extractedKey);
            }
            // 중간 막에서 실패해 COMPOSE까지 못 갈 경우 앞선 막의 미참조 임시 마스터를 여기서 바로 정리
            if (!completedAllSegments) {
                for (String ephemeralKey : ephemeralSegmentKeys) {
                    storageService.deleteQuietly(ephemeralKey);
                }
            }
        }

        String previewText;
        if (segments.size() == 1) {
            previewText = ctx.durationSec() + "초 연속 멀티샷 1편 생성 완료 (" + job.resolution().getCode() + " · 5초 끊김 없음)";
        } else {
            String segBreakdown = segments.stream()
                    .map(seg -> seg.stream()
                            .mapToInt(sc -> (sc.durationSec() != null && sc.durationSec() > 0) ? Math.min(sc.durationSec(), 5) : 5)
                            .sum() + "초")
                    .collect(java.util.stream.Collectors.joining("+"));
            previewText = reusedSegments > 0
                    ? ctx.durationSec() + "초 (" + segBreakdown + " · " + segments.size() + "막) 연속 멀티샷 완료 (" + reusedSegments + "막 재사용 · " + job.resolution().getCode() + ")"
                    : ctx.durationSec() + "초 (" + segBreakdown + " · " + segments.size() + "막) 연속 멀티샷 생성 완료 (" + job.resolution().getCode() + ")";
        }
        return new ContinuousBatchOutcome(clipInputs, totalCost, previewText, List.copyOf(ephemeralSegmentKeys));
    }

    /**
     * 연속 멀티샷 세그먼트의 앵커 컷({@code anchorScene})에 대해 직전 시도가 외부 Kling에 이미 제출해 둔
     * {@code RUNNING} 작업 ID가 24시간 이내·동일 파라미터로 존재하는지 조회합니다(이중 과금 방지).
     */
    private String findResumableContinuousTask(QueuedJob job, RequestContext ctx, ProposalSceneDto anchorScene, int segDurationSec) {
        List<String> ids = jdbcTemplate.queryForList(
                "SELECT interaction_id FROM job_cut_tasks "
                        + "WHERE request_id = ? AND version = ? AND scene_no = ? AND status = 'RUNNING' "
                        + "AND interaction_id IS NOT NULL AND interaction_id <> '' "
                        + "AND prompt_en = ? AND ref_photo_id IS NOT DISTINCT FROM ? "
                        + "AND resolution = ? AND aspect_ratio = ? AND duration_str = ? "
                        + "AND updated_at > NOW() - INTERVAL '24 hours'",
                String.class,
                job.requestId(), job.targetVersion(), anchorScene.sceneNo(),
                anchorScene.visualPromptEn() == null ? "" : anchorScene.visualPromptEn(),
                anchorScene.photoId(),
                job.resolution().getCode(), ctx.aspectRatio().getCode(), segDurationSec + "s");
        return ids.isEmpty() ? null : ids.get(0);
    }

    /**
     * 연속 멀티샷 1막이 외부 Kling에 제출된 직후 V7 추적 컬럼({@code source_task_id}, {@code source_duration_sec})을
     * {@code pipeline_jobs}에 기록합니다({@code FULL}·{@code RUNNING} 상태 한정).
     */
    private void persistJobSourceTaskSubmitted(Long jobId, String taskId, int totalDurationSec) {
        if (taskId == null || taskId.isBlank()) {
            return;
        }
        int clampedDur = Math.max(5, Math.min(30, totalDurationSec));
        String safeTask = taskId.trim().length() > 256 ? taskId.trim().substring(0, 256) : taskId.trim();
        jdbcTemplate.update(
                "UPDATE pipeline_jobs SET source_task_id = ?, source_duration_sec = ?, updated_at = NOW() "
                        + "WHERE id = ? AND job_type = 'FULL' AND status = 'RUNNING'",
                safeTask, clampedDur, jobId);
    }

    /**
     * 연속 멀티샷 생성 완료 시 V7 컬럼({@code source_task_id}, {@code source_video_key}, {@code source_duration_sec})을 확정 저장합니다.
     * 이후 {@code SUBTITLE_ONLY} 재합성이나 {@code SUBTITLE}/{@code COMPOSE} 재시도 시 이 마스터 영상을 0원 재사용합니다.
     */
    private void persistJobSourceCompleted(Long jobId, String sourceTaskId, String sourceVideoKey, int totalDurationSec) {
        if (sourceTaskId == null || sourceTaskId.isBlank()) {
            return;
        }
        int clampedDur = Math.max(5, Math.min(30, totalDurationSec));
        String safeTask = sourceTaskId.trim().length() > 256 ? sourceTaskId.trim().substring(0, 256) : sourceTaskId.trim();
        String safeKey = (sourceVideoKey == null || sourceVideoKey.isBlank())
                ? null
                : (sourceVideoKey.trim().length() > 512 ? sourceVideoKey.trim().substring(0, 512) : sourceVideoKey.trim());
        jdbcTemplate.update(
                "UPDATE pipeline_jobs SET source_task_id = ?, source_video_key = ?, source_duration_sec = ?, updated_at = NOW() "
                        + "WHERE id = ? AND job_type = 'FULL' AND status = 'RUNNING'",
                safeTask, safeKey, clampedDur, jobId);
    }

    /** V7 연속 마스터 재사용 조회 결과 (외부 작업 ID, 원본 MP4 스토리지 키, 전체 초수). */
    private record ReusableContinuousSource(String taskId, String videoKey, int durationSec) {}

    /**
     * SUBTITLE/COMPOSE 재시도 또는 SUBTITLE_ONLY/COMPOSE 재생성 시 재사용 가능한 V7 연속 마스터 영상을 조회합니다 (v2.29).
     * - FULL 재시도: 동일 버전의 직전 FAILED 잡에 저장된 연속 마스터
     * - PARTIAL_REGEN(SUBTITLE/COMPOSE) / SUBTITLE_ONLY: 직전 최신 완성 버전 자체가 연속 마스터(DONE)인 경우에만 재사용
     *   (중간에 개별 컷 부분 재생성을 거친 버전이나 해상도·길이·화면비가 바뀐 경우 덮어쓰기를 막기 위해 {@code null} 반환)
     */
    private ReusableContinuousSource loadReusableContinuousSource(QueuedJob job, RequestContext ctx) {
        List<Map<String, Object>> rows;
        if ("FULL".equals(job.jobType())) {
            rows = jdbcTemplate.queryForList(
                    "SELECT source_task_id, source_video_key, source_duration_sec, target_version "
                            + "FROM pipeline_jobs "
                            + "WHERE request_id = ? AND target_version = ? AND id <> ? "
                            + "AND job_type = 'FULL' AND status = 'FAILED' AND resolution = ? "
                            + "AND source_task_id IS NOT NULL AND LENGTH(TRIM(source_task_id)) > 0 "
                            + "AND source_video_key IS NOT NULL AND LENGTH(TRIM(source_video_key)) > 0 "
                            + "AND source_duration_sec = ? "
                            + "ORDER BY id DESC LIMIT 1",
                    job.requestId(), job.targetVersion(), job.id(), job.resolution().getCode(), ctx.durationSec());
        } else {
            if (!job.targetSceneNos().isEmpty()) {
                return null;
            }
            // 현재 버전에서 이미 SCRIPT/TTS/CLIPS 단계 잡이 돌았다면 이전 버전 마스터를 덮어쓰면 안 되므로 재사용 제외
            Integer clipStageJobs = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM pipeline_jobs "
                            + "WHERE request_id = ? AND target_version = ? AND status <> 'CANCELED' "
                            + "AND (job_type = 'FULL' OR target_step IS NULL OR target_step IN ('SCRIPT', 'TTS', 'CLIPS'))",
                    Integer.class, job.requestId(), job.targetVersion());
            if (clipStageJobs != null && clipStageJobs > 0) {
                return null;
            }
            Integer latestPriorVer = jdbcTemplate.queryForObject(
                    "SELECT MAX(version) FROM video_versions WHERE request_id = ? AND version < ?",
                    Integer.class, job.requestId(), job.targetVersion());
            if (latestPriorVer == null) {
                return null;
            }
            rows = jdbcTemplate.queryForList(
                    "SELECT source_task_id, source_video_key, source_duration_sec, target_version "
                            + "FROM pipeline_jobs "
                            + "WHERE request_id = ? AND target_version = ? "
                            + "AND job_type = 'FULL' AND status = 'DONE' AND resolution = ? "
                            + "AND source_task_id IS NOT NULL AND LENGTH(TRIM(source_task_id)) > 0 "
                            + "AND source_video_key IS NOT NULL AND LENGTH(TRIM(source_video_key)) > 0 "
                            + "AND source_duration_sec = ? "
                            + "ORDER BY id DESC LIMIT 1",
                    job.requestId(), latestPriorVer, job.resolution().getCode(), ctx.durationSec());
        }
        if (rows.isEmpty()) {
            return null;
        }
        Map<String, Object> r = rows.get(0);
        String videoKey = (String) r.get("source_video_key");
        String taskId = (String) r.get("source_task_id");
        int srcDur = ((Number) r.get("source_duration_sec")).intValue();
        int srcVer = ((Number) r.get("target_version")).intValue();
        // 실제 물리 파일이 존재하고 더미(<=256B)가 아닌지 확인
        if (videoKey == null || videoKey.isBlank() || storageService.sizeBytes(videoKey) <= 256L) {
            return null;
        }
        // 화면비(9:16 vs 16:9)가 변경된 경우 기존 마스터를 그대로 쓰면 화면비가 틀어지므로 컷 목록 폴백
        List<String> storedAspects = jdbcTemplate.queryForList(
                "SELECT DISTINCT aspect_ratio FROM job_cut_tasks WHERE request_id = ? AND version = ? AND aspect_ratio IS NOT NULL",
                String.class, job.requestId(), srcVer);
        if (!storedAspects.isEmpty()
                && storedAspects.stream().noneMatch(a -> ctx.aspectRatio().getCode().equalsIgnoreCase(a))) {
            return null;
        }
        return new ReusableContinuousSource(taskId, videoKey, srcDur);
    }

    /**
     * 교체된 물리 미디어 파일을 삭제하기 전 {@code job_cut_tasks}, {@code pipeline_jobs}, {@code video_versions}
     * 어느 테이블에서도 해당 키를 참조하고 있지 않은지 검증한 뒤 삭제합니다 (v2.29).
     * 이전 버전과 클립을 공유(재사용)하는 상태에서 파일이 조기 삭제되어 과거 버전 재생이 깨지는 사고를 방지합니다.
     */
    private void deleteStorageKeyIfUnreferenced(String storageKey) {
        if (storageKey == null || storageKey.isBlank()) {
            return;
        }
        Boolean stillReferenced = txTemplate.execute(s -> {
            Integer cutRefs = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM job_cut_tasks WHERE clip_s3_key = ?",
                    Integer.class, storageKey);
            if (cutRefs != null && cutRefs > 0) {
                return true;
            }
            Integer jobRefs = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM pipeline_jobs WHERE source_video_key = ?",
                    Integer.class, storageKey);
            if (jobRefs != null && jobRefs > 0) {
                return true;
            }
            Integer verRefs = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM video_versions WHERE video_s3_key = ? OR matte_video_key = ?",
                    Integer.class, storageKey, storageKey);
            if (verRefs != null && verRefs > 0) {
                return true;
            }
            // content_requests.thumb_image_url 참조 확인 (404 썸네일 방지)
            Integer reqThumbRefs = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM content_requests WHERE thumb_image_url = ?",
                    Integer.class, "/api/v1/files/" + storageKey);
            if (reqThumbRefs != null && reqThumbRefs > 0) {
                return true;
            }
            // 파생 썸네일(.jpg) 또는 클린 마스터(-raw.mp4)는 형제 video_versions(.mp4/.webm)가 남아 있으면 삭제 보류
            if (storageKey.endsWith(".jpg")) {
                String stem = storageKey.substring(0, storageKey.length() - 4);
                Integer siblingRefs = jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM video_versions WHERE video_s3_key IN (?, ?)",
                        Integer.class, stem + ".mp4", stem + ".webm");
                if (siblingRefs != null && siblingRefs > 0) {
                    return true;
                }
            } else if (storageKey.endsWith("-raw.mp4")) {
                String stem = storageKey.substring(0, storageKey.length() - 8);
                Integer siblingRefs = jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM video_versions WHERE video_s3_key IN (?, ?)",
                        Integer.class, stem + ".mp4", stem + ".webm");
                if (siblingRefs != null && siblingRefs > 0) {
                    return true;
                }
            }
            return false;
        });
        if (!Boolean.TRUE.equals(stillReferenced)) {
            storageService.deleteQuietly(storageKey);
        }
    }

    // ==========================================================================
    // 5. 주인공 외형 일관성(@ref_2) 자동 앵커링 및 5초 컷 병렬 생성(Wave 실행)
    // ==========================================================================

    /**
     * 직전 버전(v1 등) 완성 영상에서 주인공 기준 프레임을 선제 추출해 {@code @ref_char}/{@code @ref_2}로 고정합니다 (v2.18).
     * - 1순위: 이번 수정 대상에서 제외된 기존 말하기 컷({@code sceneNo >= 2}) — 실제 최종 영상에 남는 얼굴과 100% 일치
     * - 2순위: 직전 버전의 아무 말하기 컷({@code sceneNo >= 2})
     * - 3순위: 직전 버전의 V7 연속 마스터 영상({@code pipeline_jobs.source_video_key}) 7초 지점(2컷 중앙)
     */
    private void seedProtagonistAnchorFromPreviousVersion(
            QueuedJob job,
            RequestContext ctx,
            Map<Integer, PreviousCut> prevCuts,
            Set<Integer> regenTargetScenes,
            String explicitCharRefKey,
            AtomicReference<String> autoProtagonistFrameRef
    ) {
        if (explicitCharRefKey != null || autoProtagonistFrameRef.get() != null
                || !ctx.talkingVideo() || job.targetVersion() <= 1) {
            return;
        }
        if (prevCuts != null && !prevCuts.isEmpty()) {
            // 1순위: 재사용되는 말하기 컷(2컷 이후)
            for (Map.Entry<Integer, PreviousCut> entry : prevCuts.entrySet()) {
                int sNo = entry.getKey();
                if (sNo > 1 && (regenTargetScenes == null || !regenTargetScenes.contains(sNo))) {
                    Path p = safePathOrNull(entry.getValue().clipS3Key());
                    tryCaptureProtagonistFrame(job, explicitCharRefKey, autoProtagonistFrameRef, true, sNo, p);
                    if (autoProtagonistFrameRef.get() != null) {
                        log.info("Locked v{} protagonist anchor from untouched cut {} (req={} -> v{})",
                                entry.getValue().version(), sNo, job.requestId(), job.targetVersion());
                        return;
                    }
                }
            }
            // 2순위: 수정 대상 포함 직전 버전의 말하기 컷(2컷 이후)
            for (Map.Entry<Integer, PreviousCut> entry : prevCuts.entrySet()) {
                int sNo = entry.getKey();
                if (sNo > 1) {
                    Path p = safePathOrNull(entry.getValue().clipS3Key());
                    tryCaptureProtagonistFrame(job, explicitCharRefKey, autoProtagonistFrameRef, true, sNo, p);
                    if (autoProtagonistFrameRef.get() != null) {
                        log.info("Locked v{} protagonist anchor from prior cut {} (req={} -> v{})",
                                entry.getValue().version(), sNo, job.requestId(), job.targetVersion());
                        return;
                    }
                }
            }
        }
        // 3순위: V7 연속 마스터 source_video_key 7초(2컷 중앙)에서 추출
        String prevSourceKey = txTemplate.execute(s -> {
            List<String> keys = jdbcTemplate.queryForList(
                    "SELECT source_video_key FROM pipeline_jobs "
                            + "WHERE request_id = ? AND target_version < ? AND status = 'DONE' "
                            + "AND source_video_key IS NOT NULL AND source_video_key <> '' "
                            + "ORDER BY target_version DESC, id DESC LIMIT 1",
                    String.class, job.requestId(), job.targetVersion());
            return keys.isEmpty() ? null : keys.get(0);
        });
        Path sourcePath = safePathOrNull(prevSourceKey);
        if (sourcePath != null) {
            String candidateKey = "tmp/autoref_" + job.requestId() + "_v" + job.targetVersion() + "_"
                    + UUID.randomUUID().toString().replace("-", "").substring(0, 8) + ".jpg";
            String extracted = composerService.extractReferenceFrameKey(sourcePath, candidateKey, "00:00:07");
            if (extracted != null && !autoProtagonistFrameRef.compareAndSet(null, extracted)) {
                storageService.deleteQuietly(extracted);
            } else if (extracted != null) {
                log.info("Locked prior continuous protagonist anchor from source_video_key (req={} -> v{})",
                        job.requestId(), job.targetVersion());
            }
        }
    }

    /**
     * 말하기 컷(2컷 이후)의 2초 지점 정지 프레임을 내부 임시 경로({@code tmp/autoref_*.jpg})로 추출해
     * {@code autoProtagonistFrameRef}에 CAS(compareAndSet)로 최초 1회만 등록합니다.
     * 병렬 스레드가 동시에 추출하더라도 후발 스레드의 중복 파일은 즉시 삭제합니다.
     */
    private void tryCaptureProtagonistFrame(
            QueuedJob job,
            String explicitCharRefKey,
            AtomicReference<String> autoProtagonistFrameRef,
            boolean talking,
            int sceneNo,
            Path clipPath
    ) {
        if (explicitCharRefKey != null || autoProtagonistFrameRef.get() != null || !talking || sceneNo <= 1 || clipPath == null) {
            return;
        }
        // 외부 HTTP 서빙이 불가능한 내부 tmp/ 경로에 보관해 타 사용자 URL 노출·삭제 위험 원천 차단 (QA13 P0-1 · P2-8)
        String candidateKey = "tmp/autoref_" + job.requestId() + "_v" + job.targetVersion() + "_"
                + UUID.randomUUID().toString().replace("-", "").substring(0, 8) + ".jpg";
        String extracted = composerService.extractReferenceFrameKey(clipPath, candidateKey, "00:00:02");
        if (extracted != null && !autoProtagonistFrameRef.compareAndSet(null, extracted)) {
            storageService.deleteQuietly(extracted);
        }
    }

    /**
     * 생성이 필요한 컷들을 {@code app.ai.kling.max-parallel-cuts}(기본 3) 범위에서 함께 생성합니다.
     * - 1이면(또는 컷이 1개면) 예전처럼 순서대로 생성하고 첫 실패에서 멈춥니다.
     * - live 모드에서 명시적 인물 사진({@code CHARACTER})이 없고 말하는 인물 컷이 2개 이상이면,
     *   첫 말하는 인물 컷이 포함된 앞 배치(Wave 0)를 먼저 완료해 {@code @ref_2} 주인공 프레임을 확보한 뒤 나머지 컷(Wave 1)을 병렬 실행합니다 (QA13 P2-8).
     * - 하나가 실패하면 아직 시작하지 않은 컷은 건너뛰고 이미 진행 중인 컷은 끝까지 받아 저장한 뒤 첫 실패를 다시 던집니다.
     */
    private List<GeneratedCut> generatePendingCuts(
            QueuedJob job,
            RequestContext ctx,
            Map<String, RequestPhotoRef> photoRefs,
            String explicitCharRefKey,
            AtomicReference<String> autoProtagonistFrameRef,
            List<PendingCut> pendingCuts
    ) {
        if (pendingCuts.isEmpty()) {
            return List.of();
        }
        int parallel = Math.max(1, Math.min(aiProperties.getKling().getMaxParallelCuts(), pendingCuts.size()));
        if (parallel == 1) {
            List<GeneratedCut> results = new ArrayList<>();
            for (PendingCut pending : pendingCuts) {
                results.add(generateAndStoreCut(job, ctx, photoRefs, explicitCharRefKey, autoProtagonistFrameRef, pending));
            }
            return results;
        }

        // live 모드 + 명시적 CHARACTER 사진 미첨부 시 첫 등장 말하는 컷 완료 후 후속 컷에 @ref_2 일관 체이닝
        if ("live".equalsIgnoreCase(aiProperties.getMode())
                && explicitCharRefKey == null
                && autoProtagonistFrameRef.get() == null) {
            int firstTalkingIdx = -1;
            int talkingCount = 0;
            for (int i = 0; i < pendingCuts.size(); i++) {
                PendingCut pc = pendingCuts.get(i);
                if (pc.talking() && pc.scene().sceneNo() > 1) {
                    if (firstTalkingIdx < 0) {
                        firstTalkingIdx = i;
                    }
                    talkingCount++;
                }
            }
            if (firstTalkingIdx >= 0 && talkingCount >= 2 && firstTalkingIdx < pendingCuts.size() - 1) {
                // Wave 0(첫 등장 말하기 컷까지) 먼저 완주 → 주인공 프레임 자동 추출 완료 → Wave 1(나머지 컷)에 @ref_2 일괄 전달
                List<PendingCut> anchorWave = pendingCuts.subList(0, firstTalkingIdx + 1);
                List<PendingCut> followWave = pendingCuts.subList(firstTalkingIdx + 1, pendingCuts.size());
                List<GeneratedCut> combined = new ArrayList<>(pendingCuts.size());
                combined.addAll(runParallelWave(job, ctx, photoRefs, explicitCharRefKey, autoProtagonistFrameRef, anchorWave, parallel));
                combined.addAll(runParallelWave(job, ctx, photoRefs, explicitCharRefKey, autoProtagonistFrameRef, followWave, parallel));
                return combined;
            }
        }
        return runParallelWave(job, ctx, photoRefs, explicitCharRefKey, autoProtagonistFrameRef, pendingCuts, parallel);
    }

    /**
     * 한 웨이브(배치)에 속한 컷들을 잡 전용 데몬 스레드 풀({@code kling-cut-{jobId}-{seq}})에서 병렬 생성합니다.
     *
     * <p>오류 시 이중 과금 방지 전략: 한 컷에서 예외가 나면 {@code abort} 플래그를 세워 아직 시작하지 않은 대기 컷만 건너뛰고,
     * 이미 Kling에 제출되어 실행 중인 형제 스레드는 {@code future.get()}으로 끝까지 수확해 DB에 {@code DONE} 저장합니다.
     * 덕분에 사용자가 재시도할 때 이미 완료된 컷을 다시 결제하지 않고 $0 재사용할 수 있습니다.</p>
     */
    private List<GeneratedCut> runParallelWave(
            QueuedJob job,
            RequestContext ctx,
            Map<String, RequestPhotoRef> photoRefs,
            String explicitCharRefKey,
            AtomicReference<String> autoProtagonistFrameRef,
            List<PendingCut> batch,
            int maxParallel
    ) {
        if (batch.isEmpty()) {
            return List.of();
        }
        int threads = Math.max(1, Math.min(maxParallel, batch.size()));
        List<GeneratedCut> results = new ArrayList<>();
        if (threads == 1) {
            for (PendingCut pending : batch) {
                results.add(generateAndStoreCut(job, ctx, photoRefs, explicitCharRefKey, autoProtagonistFrameRef, pending));
            }
            return results;
        }

        AtomicBoolean abort = new AtomicBoolean(false);
        AtomicInteger threadSeq = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "kling-cut-" + job.id() + "-" + threadSeq.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        try {
            List<Future<GeneratedCut>> futures = new ArrayList<>();
            for (PendingCut pending : batch) {
                futures.add(pool.submit(() -> {
                    if (abort.get()) {
                        // 형제 컷이 이미 실패했으므로 미시작 컷은 불필요한 Kling 과금을 막기 위해 즉시 스킵
                        return null;
                    }
                    try {
                        return generateAndStoreCut(job, ctx, photoRefs, explicitCharRefKey, autoProtagonistFrameRef, pending);
                    } catch (RuntimeException e) {
                        abort.set(true);
                        throw e;
                    }
                }));
            }
            RuntimeException firstFailure = null;
            // 모든 Future를 끝까지 대기해 이미 결제·제출된 인플라이트 컷의 결과는 DB에 보존한 뒤 첫 실패를 전파
            for (Future<GeneratedCut> future : futures) {
                try {
                    GeneratedCut generated = future.get();
                    if (generated != null) {
                        results.add(generated);
                    }
                } catch (ExecutionException e) {
                    if (firstFailure == null) {
                        firstFailure = e.getCause() instanceof RuntimeException re
                                ? re
                                : new IllegalStateException("AI 장면 영상 생성 중 오류가 발생했습니다.", e.getCause());
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    abort.set(true);
                    if (firstFailure == null) {
                        firstFailure = new IllegalStateException("AI 장면 영상 생성 대기 중 중단되었습니다.", e);
                    }
                }
            }
            if (firstFailure != null) {
                throw firstFailure;
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * 5초 컷 1개를 생성(또는 24시간 내 동일 {@code RUNNING} 작업 이어받기)하고,
     * 결과 클립·비용 원장({@code ai_cost_ledger})·요청 누적 비용을 단일 트랜잭션으로 영속화합니다.
     * {@link #runParallelWave}를 통해 여러 스레드에서 동시에 호출될 수 있으므로 모든 DB 조작은 짧은 개별 트랜잭션으로 격리합니다.
     */
    private GeneratedCut generateAndStoreCut(
            QueuedJob job,
            RequestContext ctx,
            Map<String, RequestPhotoRef> photoRefs,
            String explicitCharRefKey,
            AtomicReference<String> autoProtagonistFrameRef,
            PendingCut pending
    ) {
        ProposalSceneDto sc = pending.scene();
        int cutDur = pending.cutDur();
        boolean talking = pending.talking();
        txTemplate.executeWithoutResult(s -> {
            ensureJobStillRunning(job.id());
            touchJobHeartbeat(job.id());
        });
        RequestPhotoRef primaryPhoto = (photoRefs == null || sc.photoId() == null)
                ? null : photoRefs.get(sc.photoId());
        String refPhotoKey = primaryPhoto == null ? null : primaryPhoto.refKeyOrSampleUrl();
        String refSceneTag = primaryPhoto == null ? null : primaryPhoto.sceneTag();
        String refDesc = primaryPhoto == null ? null : primaryPhoto.description();
        // 2컷 이후 말하는 인물 컷: 장소 사진(@ref_1, 캠퍼스 항공 포함) + 주인공 인물(@ref_2) 동시 전달 (v2.18)
        String secondaryRefKey = null;
        if (talking && sc.sceneNo() > 1 && !"CHARACTER".equalsIgnoreCase(refSceneTag)) {
            secondaryRefKey = explicitCharRefKey != null ? explicitCharRefKey : autoProtagonistFrameRef.get();
        }
        // 이전 시도에서 제출만 하고 결과를 못 받은 같은 컷 작업이 있으면 재제출 대신 이어받습니다 (이중 과금 방지)
        String resumableTaskId = txTemplate.execute(s -> findResumableCutTask(job, ctx, sc, cutDur));
        VideoGeneratorAdapter.CutTaskTracker cutTracker = new VideoGeneratorAdapter.CutTaskTracker() {
            @Override
            public String resumableTaskId() {
                return resumableTaskId;
            }

            @Override
            public void onTaskSubmitted(String taskId) {
                txTemplate.executeWithoutResult(s -> {
                    ensureJobStillRunningForUpdate(job.id());
                    markCutTaskSubmitted(job, ctx, sc, cutDur, taskId);
                    touchJobHeartbeat(job.id());
                });
            }

            @Override
            public void onPollHeartbeat() {
                txTemplate.executeWithoutResult(s -> touchJobHeartbeat(job.id()));
            }
        };
        boolean allowNativeBgm = !SupertonicTtsAdapter.isExternalVoiceoverVoice(ctx.ttsVoice())
                && (ctx.bgmPreset() == null || ctx.bgmPreset() == BgmPresetCode.NONE);
        boolean partialRegenCut = "PARTIAL_REGEN".equals(job.jobType());
        VideoGeneratorAdapter.CutGenerationResult generated = videoGeneratorAdapter.generateCut(
                new VideoGeneratorAdapter.CutGenerationCommand(
                        job.requestId(), job.targetVersion(), sc.sceneNo(), cutDur,
                        job.resolution(), ctx.aspectRatio(),
                        sc.visualPromptEn() == null ? "" : sc.visualPromptEn(),
                        sc.narrationKo() == null ? "" : sc.narrationKo(),
                        refPhotoKey, aiProperties.getLipsyncMode(), talking,
                        secondaryRefKey, refSceneTag, refDesc,
                        allowNativeBgm, partialRegenCut, ctx.videoModel(), sc.speaker()
                ), cutTracker);
        BigDecimal cutCost = generated.costUsd() == null
                ? BigDecimal.ZERO : generated.costUsd().setScale(4, RoundingMode.HALF_UP);
        // 중간 컷 실패/선점 해제 시 고아 클립 정리 + 덮어쓰기 이전 클립 정리 + 하트비트 갱신 (QA10 P1-6, P1-8)
        String replacedClipKey;
        try {
            replacedClipKey = txTemplate.execute(s -> {
                ensureJobStillRunning(job.id());
                touchJobHeartbeat(job.id());
                String oldClip = upsertCutTask(job, ctx, sc, cutDur, generated.interactionId(),
                        generated.clipStorageKey(), generated.clipPublicUrl(), cutCost);
                if (cutCost.compareTo(BigDecimal.ZERO) > 0) {
                    jdbcTemplate.update(
                            "UPDATE content_requests SET total_cost_usd = total_cost_usd + ?, updated_at = NOW() WHERE id = ?",
                            cutCost, job.requestId());
                    jdbcTemplate.update(
                            "INSERT INTO ai_cost_ledger (request_id, source, cost_usd) VALUES (?, 'CUT', ?)",
                            job.requestId(), cutCost);
                }
                return oldClip;
            });
        } catch (RuntimeException e) {
            storageService.deleteQuietly(generated.clipStorageKey());
            throw e;
        }
        if (replacedClipKey != null) {
            deleteStorageKeyIfUnreferenced(replacedClipKey);
        }
        // 첫 등장 말하는 컷 완료 직후 주인공 프레임을 자동 추출해 후속 컷 @ref_2로 체이닝
        tryCaptureProtagonistFrame(
                job, explicitCharRefKey, autoProtagonistFrameRef, talking, sc.sceneNo(),
                safePathOrNull(generated.clipStorageKey()));
        return new GeneratedCut(pending.slot(), generated.clipStorageKey(), cutDur, talking, cutCost);
    }

    /**
     * 같은 요청·버전·컷에 대해 이미 외부 작업을 제출해 두었고({@code RUNNING}), 프롬프트·참조 사진·해상도·비율·길이가 그대로이면
     * 그 작업 ID({@code interaction_id})를 돌려줍니다. 하루(24시간)가 지난 작업은 외부 보관 기간을 고려해 이어받지 않습니다.
     */
    private String findResumableCutTask(QueuedJob job, RequestContext ctx, ProposalSceneDto sc, int cutDur) {
        List<String> ids = jdbcTemplate.queryForList(
                "SELECT interaction_id FROM job_cut_tasks "
                        + "WHERE request_id = ? AND version = ? AND scene_no = ? AND status = 'RUNNING' "
                        + "AND interaction_id IS NOT NULL AND interaction_id <> '' "
                        + "AND prompt_en = ? AND ref_photo_id IS NOT DISTINCT FROM ? "
                        + "AND resolution = ? AND aspect_ratio = ? AND duration_str = ? "
                        + "AND updated_at > NOW() - INTERVAL '24 hours'",
                String.class,
                job.requestId(), job.targetVersion(), sc.sceneNo(),
                sc.visualPromptEn() == null ? "" : sc.visualPromptEn(),
                sc.photoId(), job.resolution().getCode(), ctx.aspectRatio().getCode(), cutDur + "s");
        return ids.isEmpty() ? null : ids.get(0);
    }

    /**
     * 외부 작업 제출 직후 작업 ID({@code interaction_id})를 {@code RUNNING}으로 즉시 기록합니다.
     * {@code WHERE job_cut_tasks.status <> 'DONE'} 가드로 이미 완료된 컷 행이 뒤늦은 재제출로 덮어씌워지는 일을 막습니다.
     */
    private void markCutTaskSubmitted(QueuedJob job, RequestContext ctx, ProposalSceneDto sc, int cutDur, String taskId) {
        jdbcTemplate.update(
                "INSERT INTO job_cut_tasks ("
                        + "request_id, job_id, version, scene_no, interaction_id, prompt_en, ref_photo_id, "
                        + "duration_str, resolution, aspect_ratio, status, attempts"
                        + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'RUNNING', 0) "
                        + "ON CONFLICT (request_id, version, scene_no) DO UPDATE SET "
                        + "job_id = EXCLUDED.job_id, interaction_id = EXCLUDED.interaction_id, "
                        + "prompt_en = EXCLUDED.prompt_en, ref_photo_id = EXCLUDED.ref_photo_id, "
                        + "duration_str = EXCLUDED.duration_str, resolution = EXCLUDED.resolution, "
                        + "aspect_ratio = EXCLUDED.aspect_ratio, status = 'RUNNING', error_message = NULL, updated_at = NOW() "
                        + "WHERE job_cut_tasks.status <> 'DONE'",
                job.requestId(), job.id(), job.targetVersion(), sc.sceneNo(), taskId,
                sc.visualPromptEn() == null ? "" : sc.visualPromptEn(),
                sc.photoId(), cutDur + "s", job.resolution().getCode(), ctx.aspectRatio().getCode());
    }

    // ==========================================================================
    // 6. 하트비트·선점 유효성 검증 및 단계(job_steps) 상태 전이 헬퍼
    // ==========================================================================

    /**
     * 현재 실행 중인 잡의 {@code updated_at} 타임스탬프를 갱신해 하트비트 리스(15분)를 연장합니다.
     * {@link #recoverStaleRunningJobs()}가 정상 폴링 중인 장기 잡을 좀비로 오판하지 않도록 막는 핵심 장치입니다.
     */
    private void touchJobHeartbeat(Long jobId) {
        jdbcTemplate.update(
                "UPDATE pipeline_jobs SET updated_at = NOW() WHERE id = ? AND status = 'RUNNING'",
                jobId);
    }

    /**
     * 이 워커가 선점한 잡이 여전히 {@code RUNNING} 상태인지 검증합니다.
     * 사용자 취소·타임아웃 복구·재시도로 이미 종료되었으면 {@link JobSupersededException}을 던져 작업을 즉시 중단합니다.
     */
    private void ensureJobStillRunning(Long jobId) {
        List<String> statuses = jdbcTemplate.queryForList(
                "SELECT status FROM pipeline_jobs WHERE id = ?",
                String.class, jobId);
        if (statuses.isEmpty() || !"RUNNING".equals(statuses.get(0))) {
            throw new JobSupersededException("잡 #" + jobId + " 이(가) 이미 중단되거나 재시도로 대체되었습니다.");
        }
    }

    /**
     * onTaskSubmitted() 전용 행 잠금 검증: content_requests를 만지지 않는 짧은 TX에서 pipeline_jobs 행만 잠그고
     * RUNNING 상태를 재확인해 recoverStaleRunningJobs()·재시도와 interaction_id 덮어쓰기 경합을 차단합니다 (v2.25).
     */
    private void ensureJobStillRunningForUpdate(Long jobId) {
        List<String> statuses = jdbcTemplate.queryForList(
                "SELECT status FROM pipeline_jobs WHERE id = ? FOR UPDATE",
                String.class, jobId);
        if (statuses.isEmpty() || !"RUNNING".equals(statuses.get(0))) {
            throw new JobSupersededException("잡 #" + jobId + " 이(가) 이미 중단되거나 재시도로 대체되었습니다.");
        }
    }

    /**
     * {@code job_steps}의 지정 단계를 {@code RUNNING}으로 전이하고 시도 횟수({@code attempts})를 1 증가시킵니다.
     * 전이 직전에 {@link #ensureJobStillRunning(Long)}으로 선점 유효성을 먼저 확인합니다.
     */
    private void markStepRunning(Long requestId, Long jobId, PipelineStep step, String logMsg) {
        ensureJobStillRunning(jobId);
        jdbcTemplate.update(
                "INSERT INTO job_steps (request_id, job_id, step, status, attempts, cost_usd, log) "
                        + "VALUES (?, ?, ?, 'RUNNING', 1, 0.0000, ?) "
                        + "ON CONFLICT (request_id, step) DO UPDATE SET "
                        + "job_id = EXCLUDED.job_id, status = 'RUNNING', attempts = job_steps.attempts + 1, "
                        + "log = EXCLUDED.log, error_message = NULL, updated_at = NOW()",
                requestId, jobId, step.name(), logMsg);
    }

    /**
     * 선점 유효성 검증 후 {@code job_steps}의 지정 단계를 {@code DONE}으로 기록합니다.
     */
    private void markStepDone(
            Long requestId, Long jobId, PipelineStep step, BigDecimal costUsd,
            int durationSec, String logMsg, String previewText, String audioPreviewUrl
    ) {
        ensureJobStillRunning(jobId);
        markStepDoneUnchecked(requestId, jobId, step, costUsd, durationSec, logMsg, previewText, audioPreviewUrl);
    }

    /**
     * 이미 상위 완료 트랜잭션에서 {@code content_requests → pipeline_jobs} 행 잠금과 {@code RUNNING → DONE} 전이를
     * 완료한 직후 호출하는 검증 생략형 단계 완료 기록 헬퍼입니다.
     */
    private void markStepDoneUnchecked(
            Long requestId, Long jobId, PipelineStep step, BigDecimal costUsd,
            int durationSec, String logMsg, String previewText, String audioPreviewUrl
    ) {
        jdbcTemplate.update(
                "INSERT INTO job_steps (request_id, job_id, step, status, attempts, cost_usd, duration_sec, log, preview_text, audio_preview_url) "
                        + "VALUES (?, ?, ?, 'DONE', 1, ?, ?, ?, ?, ?) "
                        + "ON CONFLICT (request_id, step) DO UPDATE SET "
                        + "job_id = EXCLUDED.job_id, status = 'DONE', cost_usd = EXCLUDED.cost_usd, "
                        + "duration_sec = EXCLUDED.duration_sec, log = EXCLUDED.log, "
                        + "preview_text = EXCLUDED.preview_text, audio_preview_url = EXCLUDED.audio_preview_url, "
                        + "error_message = NULL, updated_at = NOW()",
                requestId, jobId, step.name(), costUsd.setScale(4, RoundingMode.HALF_UP),
                durationSec, logMsg, previewText, audioPreviewUrl);
    }

    // ==========================================================================
    // 7. V8 기획 스냅샷 빌더 및 요청 컨텍스트·시안·과거 컷/자막/사진 조회
    // ==========================================================================

    /**
     * 버전 완성 시점의 기획 정보(제목·학과·목적·초수·대본·선택 시안 메타·장면별 대본/프롬프트)를
     * V8 {@code video_versions.plan_snapshot_json} JSON 문자열로 직렬화합니다.
     *
     * <p>후속 버전(v2+)에서 사용자가 대본이나 시안을 수정하더라도 과거 버전(v1)을 열었을 때
     * 당시 기획 원안을 그대로 복원·비교할 수 있게 해주며, 직렬화 실패 시 {@code "{}"}를 반환해
     * V8 DB 트리거 폴백으로 파이프라인 완료가 막히지 않도록 방어합니다.</p>
     */
    private String buildPlanSnapshotJson(RequestContext ctx, List<ProposalSceneDto> scenes) {
        try {
            record ProposalMeta(String id, String code, String name, String tone) {}
            List<ProposalMeta> metas = jdbcTemplate.query(
                    "SELECT rp.id, rp.code, rp.name, rp.tone "
                            + "FROM request_proposals rp "
                            + "WHERE rp.request_id = ? "
                            + "AND (NULLIF(btrim(?), '') IS NULL OR rp.id = ?) "
                            + "ORDER BY rp.code ASC LIMIT 1",
                    (rs, rowNum) -> new ProposalMeta(
                            rs.getString("id"),
                            rs.getString("code"),
                            rs.getString("name"),
                            rs.getString("tone")),
                    ctx.id(), ctx.selectedProposalId(), ctx.selectedProposalId());
            ProposalMeta meta = metas.isEmpty() ? null : metas.get(0);
            List<VideoVersionPlanSnapshotDto.SceneSnapshot> sceneSnapshots = new ArrayList<>();
            if (scenes != null) {
                for (ProposalSceneDto sc : scenes) {
                    sceneSnapshots.add(new VideoVersionPlanSnapshotDto.SceneSnapshot(
                            sc.sceneNo(),
                            sc.durationSec(),
                            sc.timeRangeLabel(),
                            sc.label(),
                            sc.narrationKo(),
                            sc.visualPromptEn(),
                            sc.photoId(),
                            sc.bg()));
                }
            }
            VideoVersionPlanSnapshotDto snapshot = new VideoVersionPlanSnapshotDto(
                    ctx.title(),
                    ctx.dept(),
                    ctx.purpose(),
                    ctx.durationSec(),
                    ctx.scriptMode(),
                    ctx.scriptText(),
                    meta == null ? ctx.selectedProposalId() : meta.id(),
                    meta == null ? null : meta.code(),
                    meta == null ? null : meta.name(),
                    meta == null ? null : meta.tone(),
                    sceneSnapshots);
            return objectMapper.writeValueAsString(snapshot);
        } catch (Exception e) {
            log.warn("Failed to build plan_snapshot_json for request #{}, falling back to V8 DB trigger: {}",
                    ctx.id(), e.getMessage());
            return "{}";
        }
    }

    /**
     * {@code content_requests}에서 파이프라인 실행에 필요한 요청 설정 전체와
     * {@code clarify_answers_json} 내부 파생 플래그(말하는 영상·2인 대화·스토리 모드·주인공 유지·엔딩카드)를 로드합니다.
     */
    private RequestContext loadRequestContext(Long requestId) {
        List<RequestContext> list = jdbcTemplate.query(
                "SELECT id, title, dept, purpose, script_mode, script_text, requester_id, duration_sec, aspect_ratio, bgm_preset, tts_voice, "
                        + "subtitle_style, tvcf_template, motion_spec_json::text AS motion_spec, video_model, "
                        + "show_ai_watermark, selected_proposal_id, desired_publish_date, "
                        + "clarify_answers_json::text AS qa, selected_facts_json::text AS facts "
                        + "FROM content_requests WHERE id = ?",
                (rs, rowNum) -> {
                    String title = rs.getString("title");
                    String purpose = rs.getString("purpose");
                    String scriptMode = rs.getString("script_mode");
                    String scriptText = rs.getString("script_text");
                    String qaRaw = rs.getString("qa");
                    boolean offScreenNarrationOnly = kr.cnsu.shortsapi.ai.adapter.PromptChecklistSupport
                            .isOffScreenVoiceoverOnly(qaRaw, purpose, scriptText);
                    boolean talking = isTalkingVideoFromClarifyJson(qaRaw);
                    boolean twoPerson = !offScreenNarrationOnly
                            && isTwoPersonFromClarifyJson(qaRaw, title, purpose, scriptText);
                    boolean storyMode = isStoryScenarioText(title, purpose, scriptText, qaRaw);
                    boolean keepProtagonist = readClarifyTopLevelFlag(qaRaw, "_keepProtagonist", true);
                    boolean includeEndingCard = readClarifyTopLevelFlag(qaRaw, "_endingCard", false);
                    List<String> selectedFacts = parseStringListQuietly(rs.getString("facts"));
                    String publishDate = rs.getDate("desired_publish_date") == null
                            ? "" : rs.getDate("desired_publish_date").toLocalDate().toString();
                    return new RequestContext(
                            rs.getLong("id"),
                            title,
                            rs.getString("dept"),
                            purpose,
                            scriptMode,
                            scriptText,
                            rs.getLong("requester_id"),
                            rs.getShort("duration_sec"),
                            AspectRatioCode.from(rs.getString("aspect_ratio")),
                            BgmPresetCode.from(rs.getString("bgm_preset")),
                            rs.getString("tts_voice"),
                            SubtitleStyleCode.fromDbWithClarifyJson(rs.getString("subtitle_style"), qaRaw),
                            TvcfTemplateCode.from(rs.getString("tvcf_template")),
                            rs.getString("motion_spec"),
                            rs.getString("video_model"),
                            rs.getBoolean("show_ai_watermark"),
                            rs.getString("selected_proposal_id"),
                            talking,
                            twoPerson,
                            storyMode,
                            keepProtagonist,
                            includeEndingCard,
                            selectedFacts,
                            publishDate
                    );
                },
                requestId);
        return list.isEmpty() ? null : list.get(0);
    }

    /** 코칭 답변 JSON(또는 제목·목적·직접대본 텍스트)에서 2인 대화형(티키타카/인터뷰) 영상인지 판별합니다. */
    private boolean isTwoPersonFromClarifyJson(String qaRaw, String title, String purpose, String scriptText) {
        if (qaRaw != null && !qaRaw.isBlank()) {
            try {
                Map<String, List<String>> qa = objectMapper.readValue(
                        qaRaw, new TypeReference<Map<String, List<String>>>() {});
                String charAns = firstNonBlankAnswer(qa, "charactersAndOutfit", "q5");
                String voiceAns = firstNonBlankAnswer(qa, "voiceAndDialogueStyle", "q4");
                if (kr.cnsu.shortsapi.ai.adapter.PromptChecklistSupport.isTwoPersonDialogue(
                        voiceAns, charAns, title, purpose, scriptText)) {
                    return true;
                }
                if (voiceAns != null || charAns != null) {
                    return false;
                }
            } catch (Exception ignored) {
                // fallback to title/purpose/scriptText check below
            }
        }
        return kr.cnsu.shortsapi.ai.adapter.PromptChecklistSupport.isTwoPersonDialogue(title, purpose, scriptText);
    }

    /** JSON 문자열 배열을 안전하게 파싱하며, null·손상 입력 시 빈 리스트를 반환합니다. */
    private List<String> parseStringListQuietly(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<String> parsed = objectMapper.readValue(json, new TypeReference<List<String>>() {});
            return parsed == null ? List.of() : parsed;
        } catch (Exception ignored) {
            return List.of();
        }
    }

    /** 제목·목적·코칭 답변에 시나리오/스토리/드라마/브이로그 등 서사형 키워드가 포함되어 있는지 검사합니다. */
    static boolean isStoryScenarioText(String... texts) {
        if (texts == null) {
            return false;
        }
        for (String t : texts) {
            if (t == null || t.isBlank()) {
                continue;
            }
            if (t.contains("시나리오") || t.contains("스토리") || t.contains("드라마")
                    || t.contains("기승전결") || t.contains("브이로그") || t.contains("단편")) {
                return true;
            }
        }
        return false;
    }

    /** 탐지된 시각 컷 전환점 목록의 개수·단조 증가 순서·최소 0.5초 간격·총 길이 범위를 검증합니다. */
    static boolean validCuts(List<Double> cuts, int count, double duration) {
        if (cuts == null || cuts.size() != count - 1 || !Double.isFinite(duration)) {
            return false;
        }
        double previous = 0.0;
        for (Double end : cuts) {
            if (end == null || !Double.isFinite(end) || end - previous < 0.5) {
                return false;
            }
            previous = end;
        }
        return duration - previous >= 0.5;
    }

    /** {@code clarify_answers_json} 문자열을 파싱해 주인공이 직접 말하는 영상(음성/립싱크 활성)인지 판별합니다. */
    public boolean isTalkingVideoFromClarifyJson(String qaRaw) {
        if (qaRaw == null || qaRaw.isBlank()) {
            return false;
        }
        try {
            Map<String, List<String>> qa = objectMapper.readValue(
                    qaRaw, new TypeReference<Map<String, List<String>>>() {});
            return isTalkingVideoFromClarifyMap(qa);
        } catch (Exception ignored) {
            return qaRaw.contains("예 · 주인공이 직접 말하는 영상");
        }
    }

    /** 파싱된 코칭 답변 맵에서 인물·음성 항목을 확인해 말하는 영상 여부를 반환합니다. */
    public static boolean isTalkingVideoFromClarifyMap(Map<String, List<String>> qa) {
        if (qa == null || qa.isEmpty()) {
            return false;
        }
        String charAns = firstNonBlankAnswer(qa, "charactersAndOutfit", "q5");
        String voiceAns = firstNonBlankAnswer(qa, "voiceAndDialogueStyle", "q4");
        return kr.cnsu.shortsapi.ai.adapter.PromptChecklistSupport.isTalkingVoicePreference(voiceAns, charAns, false);
    }

    /**
     * 말하는 영상이면 모든 컷(1컷 포함)의 소리를 살립니다. 1컷은 Kling 요청 시 화면 밖 내레이션으로 말하게 하므로,
     * 예전처럼 1컷을 음소거하면 자막만 나오고 목소리가 없는 구간이 생깁니다.
     */
    public static boolean isTalkingCut(boolean talkingVideo, int sceneNo, String visualPromptEn) {
        return talkingVideo || hasExplicitSpeechDirective(visualPromptEn);
    }

    /** 영문 비주얼 프롬프트 안에 한국어 발화/내레이션 지시어가 명시적으로 포함되어 있는지 검사합니다. */
    public static boolean hasExplicitSpeechDirective(String visualPromptEn) {
        if (visualPromptEn == null || visualPromptEn.isBlank()) {
            return false;
        }
        String lower = visualPromptEn.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("in korean")
                || lower.contains("speaks clearly")
                || lower.contains("voiceover")
                || lower.contains("narration:");
    }

    /** 코칭 답변 맵에서 우선순위 키 목록 중 가장 먼저 발견되는 비공백 답변 문자열을 반환합니다. */
    private static String firstNonBlankAnswer(Map<String, List<String>> qa, String... keys) {
        for (String key : keys) {
            List<String> values = qa.get(key);
            if (values != null) {
                for (String item : values) {
                    if (item != null && !item.isBlank()) {
                        return item.trim();
                    }
                }
            }
        }
        return null;
    }

    /**
     * 선택된 기획 시안의 5초 단위 장면({@code proposal_scenes}) 목록을 조회합니다.
     *
     * <p>보안 및 안전장치:
     * <ul>
     *   <li>{@code request_proposals.request_id = ?} 조인을 강제해 타인의 {@code proposal_id}를 참조하는 IDOR을 원천 차단합니다.</li>
     *   <li>요청 길이({@code durationSec / 5}, 최소 2~최대 6컷) 상한으로 {@code LIMIT} 클램핑해 과잉 과금을 막습니다.</li>
     *   <li>시안이 비어 있는 예외 상황에서는 기본 캠퍼스 안내 컷을 폴백 생성해 파이프라인 중단을 방지합니다.</li>
     * </ul>
     * </p>
     */
    private List<ProposalSceneDto> loadActiveScenes(RequestContext ctx) {
        String proposalId = ctx.selectedProposalId();
        if (proposalId == null || proposalId.isBlank()) {
            List<String> ids = jdbcTemplate.queryForList(
                    "SELECT id FROM request_proposals WHERE request_id = ? ORDER BY code ASC LIMIT 1",
                    String.class, ctx.id());
            if (!ids.isEmpty()) {
                proposalId = ids.get(0);
            }
        }
        int maxCuts = Math.max(2, Math.min(6, ctx.durationSec() / 5));
        if (proposalId != null) {
            // request_proposals.request_id 조인 강제(IDOR 차단) + 요청 길이 상한(maxCuts) 클램프
            List<ProposalSceneDto> scenes = jdbcTemplate.query(
                    "SELECT ps.scene_no, ps.duration_sec, ps.time_range_label, ps.label, ps.bg, "
                            + "ps.image_url, ps.narration_ko, ps.visual_prompt_en, ps.photo_id, "
                            + "ps.speaker, ps.speaker_label "
                            + "FROM proposal_scenes ps "
                            + "JOIN request_proposals rp ON rp.id = ps.proposal_id "
                            + "WHERE ps.proposal_id = ? AND rp.request_id = ? ORDER BY ps.scene_no ASC LIMIT ?",
                    (rs, rowNum) -> new ProposalSceneDto(
                            rs.getInt("scene_no"),
                            rs.getInt("duration_sec"),
                            rs.getString("time_range_label"),
                            rs.getString("label"),
                            rs.getString("bg"),
                            rs.getString("image_url"),
                            rs.getString("narration_ko"),
                            rs.getString("visual_prompt_en"),
                            rs.getString("photo_id"),
                            rs.getString("speaker"),
                            rs.getString("speaker_label")),
                    proposalId, ctx.id(), maxCuts);
            if (!scenes.isEmpty()) {
                return scenes;
            }
        }

        List<ProposalSceneDto> fallback = new ArrayList<>();
        for (int i = 0; i < maxCuts; i++) {
            String range = String.format("00:%02d~00:%02d", i * 5, (i + 1) * 5);
            fallback.add(new ProposalSceneDto(
                    i + 1, 5, range, "장면 " + (i + 1), "#1B365D", null,
                    ctx.title() + " 안내 장면 " + (i + 1),
                    "Korean university campus cinematic shot, no high school uniforms, no text on screen, no watermark.",
                    null));
        }
        return fallback;
    }

    /**
     * 각 컷({@code scene_no})의 가장 최근 {@code DONE} 결과를 조회합니다.
     * - {@code includeTargetVersion=true}(SUBTITLE/COMPOSE 재시도, SUBTITLE_ONLY 등): {@code version <= targetVersion}까지 포함해 현재/직전 완성 클립 보존
     * - {@code includeTargetVersion=false}(CLIPS 부분 재생성): {@code version < targetVersion}만 조회해 v2/v3 연속 부분 재생성·$0 재사용 지원
     */
    private Map<Integer, PreviousCut> loadLatestPreviousCuts(
            Long requestId, int targetVersion, boolean includeTargetVersion
    ) {
        if (!includeTargetVersion && targetVersion <= 1) {
            return Map.of();
        }
        String comparator = includeTargetVersion ? "<=" : "<";
        Map<Integer, PreviousCut> map = new HashMap<>();
        jdbcTemplate.query(
                "SELECT DISTINCT ON (scene_no) scene_no, version, interaction_id, clip_s3_key, clip_public_url "
                        + "FROM job_cut_tasks "
                        + "WHERE request_id = ? AND version " + comparator + " ? AND status = 'DONE' "
                        + "ORDER BY scene_no ASC, version DESC",
                rs -> {
                    map.put(rs.getInt("scene_no"), new PreviousCut(
                            rs.getInt("version"),
                            rs.getString("interaction_id"),
                            rs.getString("clip_s3_key"),
                            rs.getString("clip_public_url")));
                },
                requestId, targetVersion);
        return map;
    }

    /**
     * 동일 {@code version}에서 이미 {@code DONE} 처리된 컷 중 현재 요청의 해상도·화면비·컷 길이와 일치하는 컷만 조회합니다.
     * 직전 잡이 일부 컷 성공 후 실패해 재시도할 때, 이미 과금·저장된 컷을 중복 호출 없이 $0 재사용하기 위해 사용합니다.
     */
    private Map<Integer, PreviousCut> loadDoneCutsForVersion(
            Long requestId,
            int version,
            VideoResolution resolution,
            AspectRatioCode aspectRatio,
            List<ProposalSceneDto> currentScenes
    ) {
        Map<Integer, ProposalSceneDto> sceneByNo = new HashMap<>();
        if (currentScenes != null) {
            for (ProposalSceneDto sc : currentScenes) {
                sceneByNo.put(sc.sceneNo(), sc);
            }
        }
        Map<Integer, PreviousCut> map = new HashMap<>();
        jdbcTemplate.query(
                "SELECT scene_no, version, interaction_id, clip_s3_key, clip_public_url, duration_str "
                        + "FROM job_cut_tasks "
                        + "WHERE request_id = ? AND version = ? AND status = 'DONE' "
                        + "AND resolution = ? AND aspect_ratio = ?",
                rs -> {
                    int sceneNo = rs.getInt("scene_no");
                    ProposalSceneDto sc = sceneByNo.get(sceneNo);
                    if (sc != null) {
                        int expectedDur = sc.durationSec() != null && sc.durationSec() > 0
                                ? Math.min(sc.durationSec(), 5) : 5;
                        String storedDur = rs.getString("duration_str");
                        if (storedDur != null && !storedDur.isBlank() && !storedDur.equals(expectedDur + "s")) {
                            return;
                        }
                    }
                    map.put(sceneNo, new PreviousCut(
                            rs.getInt("version"),
                            rs.getString("interaction_id"),
                            rs.getString("clip_s3_key"),
                            rs.getString("clip_public_url")));
                },
                requestId, version, resolution.getCode(), aspectRatio.getCode());
        return map;
    }

    /** clarify_answers_json 최상위 내부 플래그(_keepProtagonist, _endingCard)를 구조 파싱으로 안전 조회합니다 (v2.25). */
    private boolean readClarifyTopLevelFlag(String qaRaw, String key, boolean defaultValue) {
        if (qaRaw == null || qaRaw.isBlank()) {
            return defaultValue;
        }
        try {
            tools.jackson.databind.JsonNode root = objectMapper.readTree(qaRaw);
            if (root == null || !root.isObject()) {
                return defaultValue;
            }
            tools.jackson.databind.JsonNode node = root.get(key);
            if (node == null || node.isNull()) {
                return defaultValue;
            }
            if (node.isBoolean()) {
                return node.asBoolean();
            }
            if (node.isTextual()) {
                String txt = node.asText().trim();
                if ("true".equalsIgnoreCase(txt)) return true;
                if ("false".equalsIgnoreCase(txt)) return false;
            }
            if (node.isArray() && !node.isEmpty()) {
                for (tools.jackson.databind.JsonNode item : node) {
                    if (item == null || item.isNull()) continue;
                    if (item.isBoolean()) return item.asBoolean();
                    if (item.isTextual()) {
                        String txt = item.asText().trim();
                        if ("true".equalsIgnoreCase(txt)) return true;
                        if ("false".equalsIgnoreCase(txt)) return false;
                    }
                }
            }
        } catch (Exception ignored) {
            // 손상된 JSON이면 기본값 폴백
        }
        return defaultValue;
    }

    /**
     * 해당 {@code targetVersion}에 대해 취소되지 않은 {@code FULL} 또는 {@code SCRIPT} 시작 잡이 실행된 이력이 있는지 확인합니다.
     * {@code false}인 부분 재생성/자막 재합성일 때만 직전 버전의 $0 수정 자막({@code cues_json})을 승계할 수 있습니다.
     */
    private boolean wasScriptExecutedForVersion(Long requestId, int targetVersion) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM pipeline_jobs "
                        + "WHERE request_id = ? AND target_version = ? AND status <> 'CANCELED' "
                        + "AND (job_type = 'FULL' OR target_step = 'SCRIPT')",
                Integer.class, requestId, targetVersion);
        return count != null && count > 0;
    }

    /** 직전 최신 완성 버전({@code version < targetVersion})에 저장된 수정 자막({@code cues_json})을 V8 제약에 맞게 정규화해 반환합니다. */
    private List<SubtitleCueDto> loadLatestPreviousCues(Long requestId, int targetVersion) {
        List<String> rows = jdbcTemplate.queryForList(
                "SELECT cues_json::text FROM video_versions WHERE request_id = ? AND version < ? "
                        + "ORDER BY version DESC LIMIT 1",
                String.class, requestId, targetVersion);
        if (rows.isEmpty() || rows.get(0) == null || rows.get(0).isBlank()) {
            return List.of();
        }
        try {
            List<SubtitleCueDto> raw = objectMapper.readValue(rows.get(0), new TypeReference<List<SubtitleCueDto>>() {});
            if (raw == null || raw.isEmpty()) {
                return List.of();
            }
            List<SubtitleCueDto> normalized = new ArrayList<>(raw.size());
            for (int i = 0; i < raw.size(); i++) {
                SubtitleCueDto c = raw.get(i);
                if (c == null || c.text() == null) {
                    return List.of();
                }
                String cleanText = c.text().strip();
                if (cleanText.isEmpty()) {
                    return List.of();
                }
                int idx = c.index() >= 1 ? c.index() : (i + 1);
                String label = (c.sceneLabel() == null || c.sceneLabel().isBlank()) ? (idx + "컷") : c.sceneLabel().strip();
                normalized.add(new SubtitleCueDto(
                        idx,
                        c.startSec(),
                        c.endSec(),
                        label,
                        cleanText,
                        SubtitleCueDto.normalizeSpeaker(c.speaker())
                ));
            }
            return normalized;
        } catch (Exception e) {
            return List.of();
        }
    }

    /**
     * 요청에 첨부된 사진 자산({@code request_assets})을 정렬 순서대로 로드합니다.
     * 업로드된 {@code storage_key}가 우선이며, 없을 때는 화이트리스트 경로({@code /samples/campus/})의 내장 캠퍼스 샘플만 허용합니다.
     */
    private Map<String, RequestPhotoRef> loadRequestPhotos(Long requestId) {
        Map<String, RequestPhotoRef> map = new LinkedHashMap<>();
        jdbcTemplate.query(
                "SELECT id, storage_key, image_url, scene_tag, description FROM request_assets "
                        + "WHERE request_id = ? ORDER BY sort_order ASC, created_at ASC",
                rs -> {
                    String storageKey = rs.getString("storage_key");
                    String imageUrl = rs.getString("image_url");
                    String refKey = (storageKey != null && !storageKey.isBlank())
                            ? storageKey.trim()
                            : resolveOfficialOrSamplePhotoRefKey(imageUrl);
                    if (refKey != null) {
                        map.put(rs.getString("id"), new RequestPhotoRef(
                                rs.getString("id"),
                                refKey,
                                rs.getString("scene_tag"),
                                rs.getString("description")));
                    }
                },
                requestId);
        return map;
    }

    /** {@code /samples/campus/...} 또는 {@code /api/v1/campus-photos/{id}/image} 공식 사진 URL을 로컬 스토리지 키로 해석합니다. */
    private String resolveOfficialOrSamplePhotoRefKey(String imageUrl) {
        if (imageUrl == null || imageUrl.isBlank()) {
            return null;
        }
        String trimmed = imageUrl.trim();
        if (trimmed.startsWith("/samples/campus/")) {
            return trimmed;
        }
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("^/api/v1/campus-photos/([A-Za-z0-9._-]+)/(?:image|thumb)$")
                .matcher(trimmed);
        if (m.matches()) {
            String assetId = m.group(1);
            List<String> keys = jdbcTemplate.queryForList(
                    "SELECT storage_key FROM campus_media_assets WHERE id = ? AND is_active = TRUE",
                    String.class, assetId);
            if (!keys.isEmpty() && keys.get(0) != null && !keys.get(0).isBlank()) {
                return keys.get(0).trim();
            }
        }
        return null;
    }

    /** 첨부 사진 목록 중 사용자가 명시적으로 {@code CHARACTER} 태그를 지정한 주인공 참조 사진 키를 찾아 반환합니다. */
    private static String findExplicitCharacterRefKey(Map<String, RequestPhotoRef> photoRefs) {
        if (photoRefs == null || photoRefs.isEmpty()) {
            return null;
        }
        for (RequestPhotoRef ref : photoRefs.values()) {
            if ("CHARACTER".equalsIgnoreCase(ref.sceneTag())) {
                return ref.refKeyOrSampleUrl();
            }
        }
        return null;
    }

    /** 첨부 사진 1건의 참조 메타데이터(자산 ID, 스토리지 키 또는 캠퍼스 샘플 URL, 장면 태그, 설명). */
    public record RequestPhotoRef(
            String id,
            String refKeyOrSampleUrl,
            String sceneTag,
            String description
    ) {}

    /**
     * v7.2 실제 학교 사진 100% 바인딩 안전장치:
     * 1) 장면에 명시된 {@code photoId}가 유효하면 우선 매핑하고,
     * 2) 요청에 학교 사진({@code photoRefs})이 첨부되어 있는데 일부/전체 장면의 {@code photoId}가 비어 있으면
     *    드론·야외 컷에는 {@code CAMPUS_AERIAL/CAMPUS_EXTERIOR} 사진을, 실내·실습 컷에는 {@code CLASSROOM_LAB/FACILITY} 사진을
     *    순차 자동 연결해 Kling이 실제 학교 사진을 버리고 가짜 건물을 지어내는(t2v-multishot) 사고를 원천 차단합니다.
     */
    public static void bindSegmentReferencePhotos(
            List<ProposalSceneDto> segScenes,
            Map<String, RequestPhotoRef> photoRefs,
            List<VideoGeneratorAdapter.MultiShotRefImage> refImages,
            Map<String, String> keyToRefId,
            Map<Integer, String> sceneRefIdMap
    ) {
        if (segScenes == null || segScenes.isEmpty() || photoRefs == null || photoRefs.isEmpty()) {
            return;
        }
        // 1차 패스: 명시적으로 지정된 유효 photoId 바인딩
        for (ProposalSceneDto sc : segScenes) {
            if (sc == null || sc.photoId() == null || sc.photoId().isBlank()) {
                continue;
            }
            RequestPhotoRef photo = photoRefs.get(sc.photoId());
            if (photo == null || photo.refKeyOrSampleUrl() == null || photo.refKeyOrSampleUrl().isBlank()) {
                continue;
            }
            String refId = ensureRefImageRegistered(photo, refImages, keyToRefId);
            if (refId != null) {
                sceneRefIdMap.put(sc.sceneNo(), refId);
            }
        }

        // 2차 패스: photoId가 누락된 장면을 첨부된 실사 학교 사진(비-CHARACTER)에 스마트 자동 연결
        List<RequestPhotoRef> exteriorPhotos = new ArrayList<>();
        List<RequestPhotoRef> facilityPhotos = new ArrayList<>();
        List<RequestPhotoRef> interiorPhotos = new ArrayList<>();
        List<RequestPhotoRef> allNonCharPhotos = new ArrayList<>();
        for (RequestPhotoRef p : photoRefs.values()) {
            if (p == null || p.refKeyOrSampleUrl() == null || p.refKeyOrSampleUrl().isBlank()) {
                continue;
            }
            String tag = p.sceneTag() == null ? "" : p.sceneTag().trim().toUpperCase(java.util.Locale.ROOT);
            if ("CHARACTER".equals(tag)) {
                continue;
            }
            allNonCharPhotos.add(p);
            if ("CAMPUS_AERIAL".equals(tag) || "CAMPUS_EXTERIOR".equals(tag)) {
                exteriorPhotos.add(p);
            } else if ("FACILITY".equals(tag)) {
                facilityPhotos.add(p);
                interiorPhotos.add(p);
            } else {
                interiorPhotos.add(p);
            }
        }
        if (allNonCharPhotos.isEmpty()) {
            return;
        }
        int extCursor = 0;
        int facCursor = 0;
        int intCursor = 0;
        int allCursor = 0;
        int autoBoundCount = 0;
        for (int idx = 0; idx < segScenes.size(); idx++) {
            ProposalSceneDto sc = segScenes.get(idx);
            if (sc == null || sceneRefIdMap.containsKey(sc.sceneNo())) {
                continue;
            }
            String hint = ((sc.label() == null ? "" : sc.label()) + " "
                    + (sc.visualPromptEn() == null ? "" : sc.visualPromptEn()) + " "
                    + (sc.narrationKo() == null ? "" : sc.narrationKo())).toLowerCase(java.util.Locale.ROOT);
            boolean wantsFacility = hint.contains("기숙사") || hint.contains("생활관") || hint.contains("열정관")
                    || hint.contains("청춘관") || hint.contains("도서관") || hint.contains("면암관")
                    || hint.contains("dormitory") || hint.contains("library");
            boolean wantsExterior = !wantsFacility && (hint.contains("aerial") || hint.contains("drone") || hint.contains("exterior")
                    || hint.contains("campus") || hint.contains("outdoor") || hint.contains("드론")
                    || hint.contains("전경") || hint.contains("캠퍼스") || hint.contains("야외")
                    || (idx == segScenes.size() - 1 && !exteriorPhotos.isEmpty()));
            RequestPhotoRef chosen;
            if (wantsFacility && !facilityPhotos.isEmpty()) {
                chosen = facilityPhotos.get(facCursor++ % facilityPhotos.size());
            } else if (wantsExterior && !exteriorPhotos.isEmpty()) {
                chosen = exteriorPhotos.get(extCursor++ % exteriorPhotos.size());
            } else if (!wantsExterior && !interiorPhotos.isEmpty()) {
                chosen = interiorPhotos.get(intCursor++ % interiorPhotos.size());
            } else {
                chosen = allNonCharPhotos.get(allCursor++ % allNonCharPhotos.size());
            }
            String refId = ensureRefImageRegistered(chosen, refImages, keyToRefId);
            if (refId != null) {
                sceneRefIdMap.put(sc.sceneNo(), refId);
                autoBoundCount++;
            }
        }
        if (autoBoundCount > 0) {
            log.info("v7.2 real-photo grounding safeguard: auto-bound {} unmapped scenes to {} attached CNSU photo refs",
                    autoBoundCount, refImages.size());
        }
    }

    private static String ensureRefImageRegistered(
            RequestPhotoRef photo,
            List<VideoGeneratorAdapter.MultiShotRefImage> refImages,
            Map<String, String> keyToRefId
    ) {
        String refId = keyToRefId.get(photo.refKeyOrSampleUrl());
        if (refId == null && refImages.size() < 9) {
            refId = "ref_" + (refImages.size() + 1);
            keyToRefId.put(photo.refKeyOrSampleUrl(), refId);
            refImages.add(new VideoGeneratorAdapter.MultiShotRefImage(
                    refId, photo.refKeyOrSampleUrl(), photo.sceneTag(), photo.description()));
        }
        return refId;
    }

    /** 스토리지 키를 관리 루트 하위 절대 {@link Path}로 안전하게 변환하며, 비정상·누락 키면 {@code null}을 반환합니다. */
    private Path safePathOrNull(String storageKey) {
        if (storageKey == null || storageKey.isBlank()) {
            return null;
        }
        try {
            return storageService.resolveManagedPath(storageKey);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 잡 유형({@code jobType})과 지정 단계({@code targetStep})로부터 이번 실행의 시작 단계를 결정합니다.
     * {@code SUBTITLE_ONLY}($0 자막 경량 재합성)는 유료 AI 단계(SCRIPT/TTS/CLIPS)로 잘못 진입하지 않도록
     * {@code SUBTITLE} 또는 {@code COMPOSE}로만 시작을 강제 제한합니다.
     */
    private static PipelineStep resolveStartStep(QueuedJob job) {
        if ("SUBTITLE_ONLY".equals(job.jobType())) {
            if (job.targetStep() != null && !job.targetStep().isBlank()) {
                try {
                    PipelineStep parsed = PipelineStep.valueOf(job.targetStep());
                    if (parsed == PipelineStep.SUBTITLE || parsed == PipelineStep.COMPOSE) {
                        return parsed;
                    }
                } catch (IllegalArgumentException ignored) {
                    // fall through to SUBTITLE
                }
            }
            return PipelineStep.SUBTITLE;
        }
        if (job.targetStep() != null && !job.targetStep().isBlank()) {
            try {
                return PipelineStep.valueOf(job.targetStep());
            } catch (IllegalArgumentException ignored) {
                return PipelineStep.SCRIPT;
            }
        }
        return PipelineStep.SCRIPT;
    }

    /** {@code target_scene_nos_json} JSON 정수 배열을 안전하게 파싱합니다(부분 재생성 대상 컷 번호 목록). */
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

    // ==========================================================================
    // 8. 내부 DTO 레코드 및 제어 흐름 예외
    // ==========================================================================

    /** {@code pipeline_jobs}에서 선점한 대기 잡 스냅샷(버전·잡 유형·시작 단계·부분 재생성 컷 번호·해상도). */
    private record QueuedJob(
            Long id,
            Long requestId,
            int targetVersion,
            String jobType,
            String targetStep,
            List<Integer> targetSceneNos,
            VideoResolution resolution
    ) {}

    private static String describeVideoModelLabel(String modelCode) {
        if (modelCode == null || modelCode.isBlank()) {
            return "Kling 4.0";
        }
        return switch (modelCode.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "kling-4.5-preview-draft" -> "Kling 4.5 초안(480p)";
            case "kling-4.5-preview" -> "Kling 4.5 Preview(1080p)";
            case "kling-4.0-flash" -> "Kling 4.0 Flash(720p)";
            default -> "Kling 4.0";
        };
    }

    /** {@code content_requests}와 코칭 답변에서 조합한 파이프라인 실행 컨텍스트(불변 값 객체). */
    private record RequestContext(
            Long id,
            String title,
            String dept,
            String purpose,
            String scriptMode,
            String scriptText,
            Long requesterId,
            int durationSec,
            AspectRatioCode aspectRatio,
            BgmPresetCode bgmPreset,
            String ttsVoice,
            SubtitleStyleCode subtitleStyle,
            TvcfTemplateCode tvcfTemplate,
            String motionSpecJson,
            String videoModel,
            boolean showAiWatermark,
            String selectedProposalId,
            boolean talkingVideo,
            boolean twoPersonDialogue,
            boolean storyScenarioMode,
            boolean keepProtagonist,
            boolean includeEndingCard,
            List<String> selectedFacts,
            String desiredPublishDate
    ) {}

    /** 과거 또는 동일 버전에서 이미 {@code DONE} 완료되어 재사용 가능한 컷 클립 요약. */
    private record PreviousCut(int version, String interactionId, String clipS3Key, String clipPublicUrl) {}

    /**
     * 워커가 실행 중인 잡이 사용자 취소·타임아웃 복구·재시도 등으로 이미 {@code RUNNING} 상태를 잃었을 때
     * 에러({@code FAILED})로 오기록하지 않고 조용히 조기 중단하기 위한 내부 제어 예외입니다.
     */
    private static final class JobSupersededException extends RuntimeException {
        JobSupersededException(String message) {
            super(message);
        }
    }
}
