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
import kr.cnsu.shortsapi.ai.adapter.TtsSynthesizerAdapter;
import kr.cnsu.shortsapi.ai.adapter.VideoGeneratorAdapter;
import kr.cnsu.shortsapi.ai.config.AiPipelineProperties;
import kr.cnsu.shortsapi.ai.service.BgmAssetResolver;
import kr.cnsu.shortsapi.ai.service.FfmpegVideoComposerService;
import kr.cnsu.shortsapi.ai.service.SubtitleSrtService;
import kr.cnsu.shortsapi.ai.service.SubtitleTimingAlignerService;
import kr.cnsu.shortsapi.audit.service.AuditLogService;
import kr.cnsu.shortsapi.common.enums.AspectRatioCode;
import kr.cnsu.shortsapi.common.enums.BgmPresetCode;
import kr.cnsu.shortsapi.common.enums.PipelineStep;
import kr.cnsu.shortsapi.common.enums.SubtitleStyleCode;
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
 * 비동기 5단계 파이프라인 큐 워커 (WBS A3 — PostgreSQL FOR UPDATE SKIP LOCKED).
 * - QA Round 7 보강:
 *   1. TransactionTemplate으로 잡 선점/단계 갱신/완료/실패를 짧은 개별 트랜잭션으로 분리 (AOP 자기호출 우회 및 25P02 무한루프 원천 차단)
 *   2. AtomicReference<PipelineStep>으로 실제 실패 단계를 정확히 추적
 *   3. loadActiveScenes()에 request_id 소유권 조인 강제 (타인 시안 IDOR 차단)
 *   4. loadPreviousVersionCuts()에서 version < targetVersion 최신 DONE 컷을 조회해 v3 연속 부분 재생성·TTS 재사용 지원
 *   5. v2+ 부분 재생성(SCRIPT 제외) 시 직전 버전의 $0 수정 자막(cues_json) 보존
 *   6. 서버 비정상 종료로 15분 이상 RUNNING에 멈춘 좀비 잡 자동 FAILED 복구
 */
@Service
public class PipelineJobWorker {

    private static final Logger log = LoggerFactory.getLogger(PipelineJobWorker.class);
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
    private final BgmAssetResolver bgmAssetResolver;
    private final MediaStorageService storageService;
    private final NotificationService notificationService;
    private final AuditLogService auditLogService;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate txTemplate;

    public PipelineJobWorker(
            JdbcTemplate jdbcTemplate,
            AdminPolicyService policyService,
            AiPipelineProperties aiProperties,
            TtsSynthesizerAdapter ttsAdapter,
            VideoGeneratorAdapter videoGeneratorAdapter,
            SubtitleSrtService subtitleSrtService,
            SubtitleTimingAlignerService subtitleTimingAlignerService,
            FfmpegVideoComposerService composerService,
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
        this.bgmAssetResolver = bgmAssetResolver;
        this.storageService = storageService;
        this.notificationService = notificationService;
        this.auditLogService = auditLogService;
        this.objectMapper = objectMapper;
        this.txTemplate = new TransactionTemplate(transactionManager);
    }

    @Scheduled(fixedDelayString = "${app.scheduler.pipeline-poll-ms:3000}")
    public void pollQueue() {
        try {
            recoverStaleRunningJobs();
            processNextQueuedJob();
        } catch (Exception e) {
            log.error("PipelineJobWorker poll cycle failed: {}", e.getMessage(), e);
        }
    }

    /** 비정상 종료로 15분 이상 RUNNING 상태에 머문 좀비 잡을 FAILED로 복구해 관리자가 재시도할 수 있게 합니다. */
    public int recoverStaleRunningJobs() {
        Integer recovered = txTemplate.execute(status -> {
            // 정상 폴링 중인 장기 Live Kling 잡 강제 종료 방지를 위해 updated_at 하트비트 기준으로 15분 고착만 판별 (QA10 P1-6)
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
     * 대기열(pipeline_jobs.status = 'QUEUED')에서 1건을 SKIP LOCKED로 선점해 실행합니다.
     *
     * @return 처리한 잡이 있으면 true, 큐가 비어 있으면 false
     */
    public boolean processNextQueuedJob() {
        QueuedJob job = txTemplate.execute(status -> claimNextQueuedJob());
        if (job == null) {
            return false;
        }

        PipelineStep startStep = resolveStartStep(job);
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
     * 비관리자 사용자에게 SQL 문·서버 절대 경로·NUL(\u0000) 바이트가 노출되거나 FAILED 상태 저장이 실패하지 않도록 오류 메시지를 정제합니다 (v2.23).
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

        // STEP 1: SCRIPT
        if (startIdx <= 0) {
            activeStep.set(PipelineStep.SCRIPT);
            txTemplate.executeWithoutResult(s -> markStepRunning(
                    job.requestId(), job.id(), PipelineStep.SCRIPT, "장면별 대본과 영문 프롬프트를 정리 중입니다."));
            String preview = "5초 × " + scenes.size() + "컷 대본 구성 완료 (" + ctx.aspectRatio().getCode() + ")";
            txTemplate.executeWithoutResult(s -> markStepDone(
                    job.requestId(), job.id(), PipelineStep.SCRIPT, BigDecimal.ZERO, 1,
                    "장면별 대본 나누기 완료", preview, null));
        }

        // STEP 2: TTS (v2.13 — Kling 네이티브 한국어 음성 구성 · 별도 외부 유료 TTS 미사용)
        String ttsAudioKey = null;
        if (startIdx <= 1) {
            activeStep.set(PipelineStep.TTS);
            txTemplate.executeWithoutResult(s -> markStepRunning(
                    job.requestId(), job.id(), PipelineStep.TTS, "Kling 네이티브 한국어 음성·대사 규칙을 구성 중입니다."));
            String fullNarration = scenes.stream()
                    .map(s -> s.narrationKo() == null ? "" : s.narrationKo().trim())
                    .filter(s -> !s.isEmpty())
                    .reduce((a, b) -> a + " " + b)
                    .orElse(ctx.title());
            TtsSynthesizerAdapter.TtsResult tts = ttsAdapter.synthesize(new TtsSynthesizerAdapter.TtsCommand(
                    job.requestId(), job.targetVersion(), ctx.ttsVoice(), fullNarration, ctx.durationSec()));
            ttsAudioKey = tts.audioStorageKey();
            BigDecimal ttsCost = tts.costUsd() == null ? BigDecimal.ZERO : tts.costUsd().setScale(4, RoundingMode.HALF_UP);
            String replacedTtsKey;
            try {
                replacedTtsKey = txTemplate.execute(s -> {
                    touchJobHeartbeat(job.id());
                    List<String> prevUrls = jdbcTemplate.queryForList(
                            "SELECT audio_preview_url FROM job_steps WHERE request_id = ? AND step = 'TTS' AND audio_preview_url IS NOT NULL",
                            String.class, job.requestId());
                    String oldKey = (!prevUrls.isEmpty() && prevUrls.get(0) != null
                            && prevUrls.get(0).trim().startsWith("/api/v1/files/"))
                            ? prevUrls.get(0).trim().substring("/api/v1/files/".length()) : null;
                    markStepDone(job.requestId(), job.id(), PipelineStep.TTS, ttsCost, 1,
                            "Kling 네이티브 음성 설정 완료", tts.summaryLog(), tts.audioPublicUrl());
                    if (ttsCost.compareTo(BigDecimal.ZERO) > 0) {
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
        }

        // STEP 3: CLIPS (Kling 4.0 연속 멀티샷 생성 또는 5초 컷별 병렬 생성 · 부분 재생성/재시도 시 정상 컷 $0 재사용)
        boolean includeTargetVersionCuts = startIdx > 2;
        Map<Integer, PreviousCut> prevCuts = txTemplate.execute(
                s -> loadLatestPreviousCuts(job.requestId(), job.targetVersion(), includeTargetVersionCuts));
        Map<Integer, PreviousCut> targetVersionDoneCuts = startIdx <= 2
                ? txTemplate.execute(s -> loadDoneCutsForVersion(
                        job.requestId(), job.targetVersion(), job.resolution(), ctx.aspectRatio(), scenes))
                : Map.of();
        List<FfmpegVideoComposerService.ClipInput> clipInputs = new ArrayList<>();
        List<String> ephemeralSegmentKeys = new ArrayList<>();
        List<SubtitleCueDto> cues;
        FfmpegVideoComposerService.ComposeResult composed;
        try {
        if (startIdx <= 2) {
            activeStep.set(PipelineStep.CLIPS);
            Map<String, RequestPhotoRef> photoRefs = txTemplate.execute(s -> loadRequestPhotos(job.requestId()));
            String explicitCharRefKey = findExplicitCharacterRefKey(photoRefs);
            Set<Integer> regenTargetScenes = job.targetSceneNos().isEmpty()
                    ? Set.of() : new HashSet<>(job.targetSceneNos());
            boolean isTtsOnlyRegen = "PARTIAL_REGEN".equals(job.jobType())
                    && PipelineStep.TTS.name().equals(job.targetStep())
                    && prevCuts != null && !prevCuts.isEmpty();
            boolean isPartialCutRegen = "PARTIAL_REGEN".equals(job.jobType())
                    && !regenTargetScenes.isEmpty() && prevCuts != null && !prevCuts.isEmpty();

            int maxSingleClipSec = aiProperties.getKling().resolveMaxSingleClipSec(job.resolution());
            List<List<ProposalSceneDto>> continuousSegments = partitionScenesIntoContinuousSegments(scenes, maxSingleClipSec);
            boolean canUseContinuousMode = aiProperties.getKling().isContinuousMode()
                    && maxSingleClipSec >= 10
                    && !"PARTIAL_REGEN".equals(job.jobType())
                    && scenes.size() > 1
                    && hasCleanSegmentResumeBoundary(continuousSegments, targetVersionDoneCuts);

            if (canUseContinuousMode) {
                String startMsg = continuousSegments.size() == 1
                        ? "Kling 4.0 연속 멀티샷(" + ctx.durationSec() + "초 1편 · 5초 끊김 방지)을 생성 중입니다."
                        : "Kling 4.0 연속 멀티샷(" + continuousSegments.size() + "막 · 총 " + ctx.durationSec() + "초)을 생성 중입니다.";
                txTemplate.executeWithoutResult(s -> markStepRunning(
                        job.requestId(), job.id(), PipelineStep.CLIPS, startMsg));
                ContinuousBatchOutcome outcome = executeContinuousSegments(
                        job, ctx, photoRefs, explicitCharRefKey, prevCuts, targetVersionDoneCuts, continuousSegments);
                clipInputs.addAll(outcome.clipInputs());
                ephemeralSegmentKeys.addAll(outcome.ephemeralSegmentKeys());
                txTemplate.executeWithoutResult(s -> markStepDone(
                        job.requestId(), job.id(), PipelineStep.CLIPS, outcome.totalCost(), 12,
                        "AI 연속 멀티샷 영상 만들기 완료", outcome.previewText(), null));
            } else {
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
                        boolean talking = isTalkingCut(ctx.talkingVideo(), sc.sceneNo(), sc.visualPromptEn());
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
                        boolean reusePrev = hasPrev && (isTtsOnlyRegen || (isPartialCutRegen && !regenTargetScenes.contains(sc.sceneNo())));

                        if (reusePrev) {
                            PreviousCut prev = prevCuts.get(sc.sceneNo());
                            txTemplate.executeWithoutResult(s -> {
                                ensureJobStillRunning(job.id());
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
            // SUBTITLE/COMPOSE 재시도 및 SUBTITLE_ONLY/COMPOSE 재생성 시 직전 버전 컷 보존 + V7 연속 마스터 우선 재사용 (v2.29)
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

        // STEP 4: SUBTITLE — 부분 재생성(현재 버전에서 SCRIPT가 실행되지 않은 경우)에만 직전 버전 $0 자막 보존
        activeStep.set(PipelineStep.SUBTITLE);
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
                        c != null && c.startSec() >= 0.0 && c.endSec() > c.startSec() && c.endSec() <= ctx.durationSec() + 1.0);
        cues = validCarriedCues
                ? subtitleTimingAlignerService.clampCuesToClipsDuration(clipInputs, carriedCues, ctx.durationSec())
                : subtitleSrtService.buildCuesFromScenes(scenes, ctx.durationSec(), ctx.twoPersonDialogue());
        String alignSuffix = "";
        if (!validCarriedCues && !clipInputs.isEmpty()) {
            if (startIdx <= 3) {
                SubtitleTimingAlignerService.AlignmentResult aligned =
                        subtitleTimingAlignerService.alignCuesToClips(clipInputs, cues, ctx.durationSec());
                cues = aligned.cues();
                if (!"planned-fixed".equals(aligned.method())) {
                    String qaPart = (aligned.speechQaNote() != null && !aligned.speechQaNote().isBlank())
                            ? " · " + aligned.speechQaNote() : "";
                    alignSuffix = " · 음성 싱크 자동 정렬(" + aligned.method() + qaPart + ")";
                }
            } else {
                // COMPOSE 단계 재시도 시에도 실제 컷 길이에 맞춰 자막 초과 방지 (v2.21)
                cues = subtitleTimingAlignerService.clampCuesToClipsDuration(clipInputs, cues, ctx.durationSec());
            }
        }
        if (startIdx <= 3) {
            final String subPreview = ctx.subtitleStyle() == kr.cnsu.shortsapi.common.enums.SubtitleStyleCode.NONE
                    ? "자막 없음 설정 적용 (대본 " + cues.size() + "개 구간 보관 · 검수실서 언제든 자막 켜기 가능)" + alignSuffix
                    : "총 " + cues.size() + "개 컷 자막 SRT 생성 완료" + alignSuffix;
            txTemplate.executeWithoutResult(s -> markStepRunning(
                    job.requestId(), job.id(), PipelineStep.SUBTITLE, "한글 자막 타임코드를 정렬 중입니다."));
            txTemplate.executeWithoutResult(s -> markStepDone(
                    job.requestId(), job.id(), PipelineStep.SUBTITLE, BigDecimal.ZERO, 1,
                    "한글 자막 시간 맞추기 완료", subPreview, null));
        }

        // STEP 5: COMPOSE
        activeStep.set(PipelineStep.COMPOSE);
        txTemplate.executeWithoutResult(s -> markStepRunning(
                job.requestId(), job.id(), PipelineStep.COMPOSE, "클립·BGM·자막·AI 표기를 합성 중입니다."));
        boolean showWatermark = policy.enforceAiWatermark() || ctx.showAiWatermark();
        Path bgmPath = bgmAssetResolver.resolve(ctx.bgmPreset());
        boolean attachTtsTrack = (!ctx.talkingVideo()
                || !"kling-native".equalsIgnoreCase(aiProperties.getLipsyncMode()))
                && ttsAudioKey != null
                && storageService.exists(ttsAudioKey);
        Path ttsPath = attachTtsTrack ? safePathOrNull(ttsAudioKey) : null;
        FfmpegVideoComposerService.EndingCardSpec endingCardSpec = ctx.includeEndingCard()
                ? FfmpegVideoComposerService.EndingCardSpec.forDepartment(
                        ctx.dept(), ctx.selectedFacts(), ctx.desiredPublishDate())
                : null;
        composed = composerService.compose(
                new FfmpegVideoComposerService.ComposeRequest(
                        job.requestId(), job.targetVersion(), job.resolution(), ctx.aspectRatio(),
                        ctx.bgmPreset(), bgmPath, ttsPath, ctx.subtitleStyle(),
                        showWatermark, policy.aiWatermarkText(), clipInputs, cues, endingCardSpec
                ));
        } finally {
            // 2막 분할(segments>=2) 연속 마스터 MP4 중 DB 미참조 임시 파일 즉시 회수 (v2.22 디스크 누수 방지)
            for (String ephemeralKey : ephemeralSegmentKeys) {
                storageService.deleteQuietly(ephemeralKey);
            }
        }

        final String cuesJson = objectMapper.writeValueAsString(cues);
        final String planSnapshotJson = buildPlanSnapshotJson(ctx, scenes);
        String versionNote = switch (job.jobType()) {
            case "SUBTITLE_ONLY" -> "자막 경량 재합성 ($0)";
            case "PARTIAL_REGEN" -> job.targetSceneNos().isEmpty()
                    ? "부분 재생성 v" + job.targetVersion()
                    : "선택 컷(" + job.targetSceneNos() + ") 부분 재생성 v" + job.targetVersion();
            default -> job.targetVersion() == 1 ? "최초 생성본" : "수정 후 재생성 v" + job.targetVersion();
        };

        // 단일 완료 TX: content_requests -> pipeline_jobs 순으로 잠그고 RUNNING 상태일 때만 원자적 커밋 + 고아/교체 파일 완전 정리 (QA10 P1-8)
        String[] replacedVideoKeyHolder = { null };
        boolean committed = false;
        try {
            committed = Boolean.TRUE.equals(txTemplate.execute(s -> {
                jdbcTemplate.queryForList(
                        "SELECT id FROM content_requests WHERE id = ? FOR UPDATE",
                        job.requestId());
                int updatedJob = jdbcTemplate.update(
                        "UPDATE pipeline_jobs SET status = 'DONE', finished_at = NOW(), updated_at = NOW() "
                                + "WHERE id = ? AND status = 'RUNNING'",
                        job.id());
                if (updatedJob == 0) {
                    log.warn("Pipeline job #{} (request #{}) was superseded before completion; discarding late output",
                            job.id(), job.requestId());
                    return false;
                }

                List<String> prevVideoKeys = jdbcTemplate.queryForList(
                        "SELECT video_s3_key FROM video_versions WHERE request_id = ? AND version = ? AND video_s3_key IS NOT NULL",
                        String.class, job.requestId(), job.targetVersion());
                if (!prevVideoKeys.isEmpty() && !prevVideoKeys.get(0).equals(composed.videoStorageKey())) {
                    replacedVideoKeyHolder[0] = prevVideoKeys.get(0);
                }

                markStepDoneUnchecked(job.requestId(), job.id(), PipelineStep.COMPOSE, BigDecimal.ZERO, 3,
                        "배경음악·자막 하나로 합치기 완료", composed.summaryLog(), null);

                jdbcTemplate.update(
                        "INSERT INTO video_versions (request_id, version, resolution, video_s3_key, video_url, cues_json, note, plan_snapshot_json) "
                                + "VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?::jsonb) "
                                + "ON CONFLICT (request_id, version) DO UPDATE SET "
                                + "resolution = EXCLUDED.resolution, video_s3_key = EXCLUDED.video_s3_key, "
                                + "video_url = EXCLUDED.video_url, cues_json = EXCLUDED.cues_json, note = EXCLUDED.note, "
                                + "plan_snapshot_json = CASE "
                                + "WHEN video_versions.plan_snapshot_json = '{}'::jsonb OR ? <> 'SUBTITLE_ONLY' "
                                + "THEN EXCLUDED.plan_snapshot_json ELSE video_versions.plan_snapshot_json END",
                        job.requestId(), job.targetVersion(), job.resolution().getCode(),
                        composed.videoStorageKey(), composed.videoPublicUrl(), cuesJson, versionNote,
                        planSnapshotJson, job.jobType());

                jdbcTemplate.update(
                        "UPDATE content_requests SET status = 'REVIEW_PENDING', current_version = ?, "
                                + "thumb_image_url = COALESCE(thumb_image_url, ?), updated_at = NOW() "
                                + "WHERE id = ? AND status = 'GENERATING'",
                        job.targetVersion(), composed.thumbnailPublicUrl(), job.requestId());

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
            storageService.deleteQuietly(composed.videoStorageKey());
            storageService.deleteQuietly(composed.thumbnailStorageKey());
            storageService.deleteQuietly(composed.rawMasterStorageKey());
            throw e;
        }
        if (!committed) {
            storageService.deleteQuietly(composed.videoStorageKey());
            storageService.deleteQuietly(composed.thumbnailStorageKey());
            storageService.deleteQuietly(composed.rawMasterStorageKey());
        } else if (replacedVideoKeyHolder[0] != null) {
            storageService.deleteQuietly(replacedVideoKeyHolder[0]);
            storageService.deleteQuietly(FfmpegVideoComposerService.extractThumbnailKey(replacedVideoKeyHolder[0]));
            storageService.deleteQuietly(FfmpegVideoComposerService.extractRawMasterKey(replacedVideoKeyHolder[0]));
        }
    }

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

    private record PendingCut(int slot, ProposalSceneDto scene, int cutDur, boolean talking) {}

    private record GeneratedCut(int slot, String clipStorageKey, int cutDur, boolean talking, BigDecimal cost) {}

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

    /** 이전 개별 5초 컷 실행 도중 일부 컷만 DONE된 상태라면 연속 모드로 덮어쓰지 않고 기존 컷 재개 경로를 보존합니다. */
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
     * Kling 4.0 연속 멀티샷 세그먼트 실행 + V7 원본 추적(source_task_id/source_video_key/source_duration_sec)
     * + FFmpeg 5초 분할 슬라이스 저장(S06 구간별 $0 부분 재생성 호환).
     */
    private ContinuousBatchOutcome executeContinuousSegments(
            QueuedJob job,
            RequestContext ctx,
            Map<String, RequestPhotoRef> photoRefs,
            String explicitCharRefKey,
            Map<Integer, PreviousCut> prevCuts,
            Map<Integer, PreviousCut> targetVersionDoneCuts,
            List<List<ProposalSceneDto>> segments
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
                    if (isTalkingCut(ctx.talkingVideo(), sc.sceneNo(), sc.visualPromptEn())) {
                        anyTalking = true;
                    }
                }

                boolean allScenesAlreadyDone = targetVersionDoneCuts != null
                        && segScenes.stream().allMatch(sc -> targetVersionDoneCuts.containsKey(sc.sceneNo()));
                if (allScenesAlreadyDone) {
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
                List<VideoGeneratorAdapter.MultiShotRefImage> refImages = new ArrayList<>();
                Map<String, String> keyToRefId = new LinkedHashMap<>();
                Map<Integer, String> sceneRefIdMap = new LinkedHashMap<>();
                for (ProposalSceneDto sc : segScenes) {
                    if (photoRefs == null || sc.photoId() == null) {
                        continue;
                    }
                    RequestPhotoRef photo = photoRefs.get(sc.photoId());
                    if (photo == null || photo.refKeyOrSampleUrl() == null || photo.refKeyOrSampleUrl().isBlank()) {
                        continue;
                    }
                    String refId = keyToRefId.get(photo.refKeyOrSampleUrl());
                    if (refId == null && refImages.size() < 9) {
                        refId = "ref_" + (refImages.size() + 1);
                        keyToRefId.put(photo.refKeyOrSampleUrl(), refId);
                        refImages.add(new VideoGeneratorAdapter.MultiShotRefImage(
                                refId, photo.refKeyOrSampleUrl(), photo.sceneTag(), photo.description()));
                    }
                    if (refId != null) {
                        sceneRefIdMap.put(sc.sceneNo(), refId);
                    }
                }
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
                        txTemplate.executeWithoutResult(s -> touchJobHeartbeat(job.id()));
                    }
                };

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
                                ctx.storyScenarioMode()
                        ),
                        tracker
                );

                BigDecimal segCost = generated.costUsd() == null
                        ? BigDecimal.ZERO : generated.costUsd().setScale(4, RoundingMode.HALF_UP);
                Path segmentClipPath = safePathOrNull(generated.clipStorageKey());

                // 3) FFmpeg로 실측 길이에 비례한 5초 단위 슬라이스를 추출해 job_cut_tasks에 보관 (EOF 초과 시 30초 마스터 오염 방지 — v2.23)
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
                double offsetSec = 0.0;
                for (int idx = 0; idx < segScenes.size(); idx++) {
                    ProposalSceneDto sc = segScenes.get(idx);
                    int beatDur = (sc.durationSec() != null && sc.durationSec() > 0) ? Math.min(sc.durationSec(), 5) : 5;
                    double scaledDur = Math.max(0.5, beatDur * durationScale);
                    if (idx == segScenes.size() - 1 && actualSegDur > offsetSec + 0.5) {
                        scaledDur = Math.min(scaledDur, actualSegDur - offsetSec);
                    }
                    String candidateSliceKey = "videos/" + FfmpegVideoComposerService.newPhysicalMediaToken() + ".mp4";
                    String actualSliceKey = composerService.sliceClipSegment(segmentClipPath, offsetSec, scaledDur, candidateSliceKey);
                    if (actualSliceKey != null) {
                        slicedKeysForCleanup.add(actualSliceKey);
                        sceneClipKeys.put(sc.sceneNo(), actualSliceKey);
                    } else if (!realSegmentClip || segScenes.size() == 1) {
                        sceneClipKeys.put(sc.sceneNo(), generated.clipStorageKey());
                    } else {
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
                    storageService.deleteQuietly(generated.clipStorageKey());
                    for (String k : slicedKeysForCleanup) {
                        storageService.deleteQuietly(k);
                    }
                    throw e;
                }
                for (String oldKey : replacedOldClips) {
                    deleteStorageKeyIfUnreferenced(oldKey);
                }

                // 최종 합성(STEP 5)에는 5초로 자르지 않은 연속 마스터 세그먼트 클립 그대로 투입 → 5초 끊김 0회!
                clipInputs.add(new FfmpegVideoComposerService.ClipInput(segmentClipPath, segDurationSec, anyTalking));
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
            int firstDur = segments.get(0).stream()
                    .mapToInt(sc -> (sc.durationSec() != null && sc.durationSec() > 0) ? Math.min(sc.durationSec(), 5) : 5)
                    .sum();
            previewText = reusedSegments > 0
                    ? firstDur + "초 × " + segments.size() + "막 연속 멀티샷 완료 (" + reusedSegments + "막 재사용 · " + job.resolution().getCode() + ")"
                    : firstDur + "초 × " + segments.size() + "막 연속 멀티샷 생성 완료 (" + job.resolution().getCode() + ")";
        }
        return new ContinuousBatchOutcome(clipInputs, totalCost, previewText, List.copyOf(ephemeralSegmentKeys));
    }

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

    private record ReusableContinuousSource(String taskId, String videoKey, int durationSec) {}

    /**
     * SUBTITLE/COMPOSE 재시도 또는 SUBTITLE_ONLY/COMPOSE 재생성 시 재사용 가능한 V7 연속 마스터 영상을 조회합니다 (v2.29).
     * - FULL 재시도: 동일 버전의 직전 FAILED 잡에 저장된 연속 마스터
     * - PARTIAL_REGEN(SUBTITLE/COMPOSE): 직전 최신 완성 버전 자체가 연속 마스터(DONE)인 경우에만 재사용 (중간 컷 수정본 덮어쓰기 방지)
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
        if (videoKey == null || videoKey.isBlank() || storageService.sizeBytes(videoKey) <= 256L) {
            return null;
        }
        List<String> storedAspects = jdbcTemplate.queryForList(
                "SELECT DISTINCT aspect_ratio FROM job_cut_tasks WHERE request_id = ? AND version = ? AND aspect_ratio IS NOT NULL",
                String.class, job.requestId(), srcVer);
        if (!storedAspects.isEmpty()
                && storedAspects.stream().noneMatch(a -> ctx.aspectRatio().getCode().equalsIgnoreCase(a))) {
            return null;
        }
        return new ReusableContinuousSource(taskId, videoKey, srcDur);
    }

    /** 다른 컷 행·연속 마스터·완성 버전에서 참조 중이지 않을 때만 교체된 물리 파일을 삭제합니다 (v2.29). */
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
                    "SELECT COUNT(*) FROM video_versions WHERE video_s3_key = ?",
                    Integer.class, storageKey);
            return verRefs != null && verRefs > 0;
        });
        if (!Boolean.TRUE.equals(stillReferenced)) {
            storageService.deleteQuietly(storageKey);
        }
    }

    /**
     * 직전 버전(v1 등) 완성 영상에서 주인공 기준 프레임을 선제 추출해 @ref_char/@ref_2로 고정합니다 (v2.18).
     * - 1순위: 이번 수정 대상에서 제외된 기존 말하기 컷(sceneNo >= 2)
     * - 2순위: 직전 버전의 아무 말하기 컷(sceneNo >= 2)
     * - 3순위: 직전 버전의 V7 연속 마스터 영상(pipeline_jobs.source_video_key) 7초 지점(2컷 중앙)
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
     * 생성이 필요한 컷들을 app.ai.kling.max-parallel-cuts(기본 3) 범위에서 함께 생성합니다.
     * - 1이면(또는 컷이 1개면) 예전처럼 순서대로 생성하고 첫 실패에서 멈춥니다.
     * - live 모드에서 명시적 인물 사진(CHARACTER)이 없고 말하는 인물 컷이 2개 이상이면,
     *   첫 말하는 인물 컷이 포함된 앞 배치(Wave 0)를 먼저 완료해 @ref_2 주인공 프레임을 확보한 뒤 나머지 컷을 병렬 실행합니다 (QA13 P2-8).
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

    /** 컷 1개를 생성(또는 이전 작업 이어받기)하고 결과를 저장합니다. 여러 스레드에서 동시에 호출될 수 있습니다. */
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
        VideoGeneratorAdapter.CutGenerationResult generated = videoGeneratorAdapter.generateCut(
                new VideoGeneratorAdapter.CutGenerationCommand(
                        job.requestId(), job.targetVersion(), sc.sceneNo(), cutDur,
                        job.resolution(), ctx.aspectRatio(),
                        sc.visualPromptEn() == null ? "" : sc.visualPromptEn(),
                        sc.narrationKo() == null ? "" : sc.narrationKo(),
                        refPhotoKey, aiProperties.getLipsyncMode(), talking,
                        secondaryRefKey, refSceneTag, refDesc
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
     * 같은 요청·버전·컷에 대해 이미 외부 작업을 제출해 두었고(RUNNING), 프롬프트·참조 사진·해상도·비율·길이가 그대로이면
     * 그 작업 ID를 돌려줍니다. 하루가 지난 작업은 외부 보관 기간을 고려해 이어받지 않습니다.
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

    /** 외부 작업 제출 직후 작업 ID를 RUNNING으로 기록합니다. 이미 완료(DONE)된 컷 행은 건드리지 않습니다. */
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

    private void touchJobHeartbeat(Long jobId) {
        jdbcTemplate.update(
                "UPDATE pipeline_jobs SET updated_at = NOW() WHERE id = ? AND status = 'RUNNING'",
                jobId);
    }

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

    private void markStepDone(
            Long requestId, Long jobId, PipelineStep step, BigDecimal costUsd,
            int durationSec, String logMsg, String previewText, String audioPreviewUrl
    ) {
        ensureJobStillRunning(jobId);
        markStepDoneUnchecked(requestId, jobId, step, costUsd, durationSec, logMsg, previewText, audioPreviewUrl);
    }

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

    private RequestContext loadRequestContext(Long requestId) {
        List<RequestContext> list = jdbcTemplate.query(
                "SELECT id, title, dept, purpose, script_mode, script_text, requester_id, duration_sec, aspect_ratio, bgm_preset, tts_voice, "
                        + "subtitle_style, show_ai_watermark, selected_proposal_id, desired_publish_date, "
                        + "clarify_answers_json::text AS qa, selected_facts_json::text AS facts "
                        + "FROM content_requests WHERE id = ?",
                (rs, rowNum) -> {
                    String title = rs.getString("title");
                    String purpose = rs.getString("purpose");
                    String scriptMode = rs.getString("script_mode");
                    String scriptText = rs.getString("script_text");
                    String qaRaw = rs.getString("qa");
                    boolean talking = isTalkingVideoFromClarifyJson(qaRaw);
                    boolean twoPerson = isTwoPersonFromClarifyJson(qaRaw, title, purpose);
                    boolean storyMode = isStoryScenarioText(title, purpose, qaRaw);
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

    private boolean isTwoPersonFromClarifyJson(String qaRaw, String title, String purpose) {
        if (qaRaw != null && !qaRaw.isBlank()) {
            try {
                Map<String, List<String>> qa = objectMapper.readValue(
                        qaRaw, new TypeReference<Map<String, List<String>>>() {});
                String charAns = firstNonBlankAnswer(qa, "charactersAndOutfit", "q5");
                String voiceAns = firstNonBlankAnswer(qa, "voiceAndDialogueStyle", "q4");
                if (kr.cnsu.shortsapi.ai.adapter.PromptChecklistSupport.isTwoPersonDialogue(voiceAns, charAns)) {
                    return true;
                }
            } catch (Exception ignored) {
                // fallback to title/purpose check below
            }
        }
        return kr.cnsu.shortsapi.ai.adapter.PromptChecklistSupport.isTwoPersonDialogue(title, purpose);
    }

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
        int maxCuts = ctx.durationSec() == 15 ? 3 : (ctx.durationSec() == 20 ? 4 : 6);
        if (proposalId != null) {
            // request_proposals.request_id 조인 강제(IDOR 차단) + 요청 길이 상한(maxCuts) 클램프
            List<ProposalSceneDto> scenes = jdbcTemplate.query(
                    "SELECT ps.scene_no, ps.duration_sec, ps.time_range_label, ps.label, ps.bg, "
                            + "ps.image_url, ps.narration_ko, ps.visual_prompt_en, ps.photo_id "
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
                            rs.getString("photo_id")),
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
     * 각 컷(scene_no)의 가장 최근 DONE 결과를 조회합니다.
     * - includeTargetVersion=true(SUBTITLE/COMPOSE 재시도 등): version <= targetVersion까지 포함해 v1/v2 완성 클립 보존
     * - includeTargetVersion=false(CLIPS 부분 재생성): version < targetVersion만 조회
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

    private boolean wasScriptExecutedForVersion(Long requestId, int targetVersion) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM pipeline_jobs "
                        + "WHERE request_id = ? AND target_version = ? AND status <> 'CANCELED' "
                        + "AND (job_type = 'FULL' OR target_step = 'SCRIPT')",
                Integer.class, requestId, targetVersion);
        return count != null && count > 0;
    }

    private List<SubtitleCueDto> loadLatestPreviousCues(Long requestId, int targetVersion) {
        List<String> rows = jdbcTemplate.queryForList(
                "SELECT cues_json::text FROM video_versions WHERE request_id = ? AND version < ? "
                        + "ORDER BY version DESC LIMIT 1",
                String.class, requestId, targetVersion);
        if (rows.isEmpty() || rows.get(0) == null || rows.get(0).isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(rows.get(0), new TypeReference<List<SubtitleCueDto>>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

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
                            : (imageUrl != null && imageUrl.trim().startsWith("/samples/campus/")
                                    ? imageUrl.trim()
                                    : null);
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

    private record RequestPhotoRef(
            String id,
            String refKeyOrSampleUrl,
            String sceneTag,
            String description
    ) {}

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

    private record QueuedJob(
            Long id,
            Long requestId,
            int targetVersion,
            String jobType,
            String targetStep,
            List<Integer> targetSceneNos,
            VideoResolution resolution
    ) {}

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

    private record PreviousCut(int version, String interactionId, String clipS3Key, String clipPublicUrl) {}

    private static final class JobSupersededException extends RuntimeException {
        JobSupersededException(String message) {
            super(message);
        }
    }
}
