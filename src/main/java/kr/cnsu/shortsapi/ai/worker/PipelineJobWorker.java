package kr.cnsu.shortsapi.ai.worker;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import kr.cnsu.shortsapi.admin.dto.SystemPolicyDto;
import kr.cnsu.shortsapi.admin.service.AdminPolicyService;
import kr.cnsu.shortsapi.ai.adapter.TtsSynthesizerAdapter;
import kr.cnsu.shortsapi.ai.adapter.VideoGeneratorAdapter;
import kr.cnsu.shortsapi.ai.config.AiPipelineProperties;
import kr.cnsu.shortsapi.ai.service.FfmpegVideoComposerService;
import kr.cnsu.shortsapi.ai.service.SubtitleSrtService;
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
import kr.cnsu.shortsapi.storage.service.LocalFileStorageService;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * 비동기 5단계 파이프라인 큐 워커 (WBS A3 — PostgreSQL FOR UPDATE SKIP LOCKED).
 * - pipeline_jobs에서 QUEUED 잡을 선점하여 SCRIPT → TTS → CLIPS(job_cut_tasks) → SUBTITLE → COMPOSE를 실행합니다.
 * - 부분 재생성(PARTIAL_REGEN + target_scene_nos_json) 시 선택된 컷만 재생성하고 정상 컷은 이전 버전에서 재사용합니다.
 */
@Service
@RequiredArgsConstructor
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
    private final FfmpegVideoComposerService composerService;
    private final LocalFileStorageService storageService;
    private final NotificationService notificationService;
    private final AuditLogService auditLogService;
    private final ObjectMapper objectMapper;

    @Scheduled(fixedDelayString = "${app.scheduler.pipeline-poll-ms:3000}")
    public void pollQueue() {
        try {
            processNextQueuedJob();
        } catch (Exception e) {
            log.error("PipelineJobWorker poll cycle failed: {}", e.getMessage(), e);
        }
    }

    /**
     * 대기열(pipeline_jobs.status = 'QUEUED')에서 1건을 SKIP LOCKED로 선점해 실행합니다.
     *
     * @return 처리한 잡이 있으면 true, 큐가 비어 있으면 false
     */
    @Transactional
    public boolean processNextQueuedJob() {
        List<QueuedJob> jobs = jdbcTemplate.query(
                "SELECT id, request_id, target_version, job_type, target_step, target_scene_nos_json::text AS scene_nos, resolution "
                        + "FROM pipeline_jobs WHERE status = 'QUEUED' "
                        + "ORDER BY created_at ASC, id ASC FOR UPDATE SKIP LOCKED LIMIT 1",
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
            return false;
        }

        QueuedJob job = jobs.get(0);
        jdbcTemplate.update(
                "UPDATE pipeline_jobs SET status = 'RUNNING', started_at = NOW(), updated_at = NOW() WHERE id = ?",
                job.id());
        jdbcTemplate.update(
                "UPDATE content_requests SET status = 'GENERATING', updated_at = NOW() WHERE id = ?",
                job.requestId());

        PipelineStep currentStep = resolveStartStep(job);
        try {
            executeJob(job, currentStep);
            jdbcTemplate.update(
                    "UPDATE pipeline_jobs SET status = 'DONE', finished_at = NOW(), updated_at = NOW() WHERE id = ?",
                    job.id());
            return true;
        } catch (Exception e) {
            String msg = e.getMessage() == null ? "파이프라인 처리 중 오류가 발생했습니다." : e.getMessage();
            log.warn("Pipeline job #{} (request #{}) failed at {}: {}", job.id(), job.requestId(), currentStep, msg);
            jdbcTemplate.update(
                    "UPDATE job_steps SET status = 'FAILED', error_message = ?, log = ?, updated_at = NOW() "
                            + "WHERE request_id = ? AND step = ?",
                    msg, "단계 실행 실패: " + msg, job.requestId(), currentStep.name());
            jdbcTemplate.update(
                    "UPDATE pipeline_jobs SET status = 'FAILED', error_message = ?, finished_at = NOW(), updated_at = NOW() "
                            + "WHERE id = ?",
                    msg, job.id());
            jdbcTemplate.update(
                    "UPDATE content_requests SET status = 'FAILED', updated_at = NOW() WHERE id = ?",
                    job.requestId());
            return true;
        }
    }

    private void executeJob(QueuedJob job, PipelineStep startStep) throws Exception {
        RequestContext ctx = loadRequestContext(job.requestId());
        SystemPolicyDto policy = policyService.get();
        List<ProposalSceneDto> scenes = loadActiveScenes(ctx);
        int startIdx = ORDERED_STEPS.indexOf(startStep);
        BigDecimal addedCost = BigDecimal.ZERO;

        // STEP 1: SCRIPT
        if (startIdx <= 0) {
            markStepRunning(job.requestId(), job.id(), PipelineStep.SCRIPT, "장면별 대본과 영문 프롬프트를 정리 중입니다.");
            String preview = "5초 × " + scenes.size() + "컷 대본 구성 완료 (" + ctx.aspectRatio().getCode() + ")";
            markStepDone(job.requestId(), job.id(), PipelineStep.SCRIPT, BigDecimal.ZERO, 1,
                    "장면별 대본 나누기 완료", preview, null);
        }

        // STEP 2: TTS
        if (startIdx <= 1) {
            markStepRunning(job.requestId(), job.id(), PipelineStep.TTS, "한국어 안내 음성을 생성 중입니다.");
            String fullNarration = scenes.stream()
                    .map(s -> s.narrationKo() == null ? "" : s.narrationKo().trim())
                    .filter(s -> !s.isEmpty())
                    .reduce((a, b) -> a + " " + b)
                    .orElse(ctx.title());
            TtsSynthesizerAdapter.TtsResult tts = ttsAdapter.synthesize(new TtsSynthesizerAdapter.TtsCommand(
                    job.requestId(), job.targetVersion(), ctx.ttsVoice(), fullNarration, ctx.durationSec()));
            addedCost = addedCost.add(tts.costUsd());
            markStepDone(job.requestId(), job.id(), PipelineStep.TTS, tts.costUsd(), 2,
                    "안내 목소리 녹음 완료", tts.summaryLog(), tts.audioPublicUrl());
        }

        // STEP 3: CLIPS (job_cut_tasks 컷별 생성 또는 부분 재생성 시 정상 컷 재사용)
        List<FfmpegVideoComposerService.ClipInput> clipInputs = new ArrayList<>();
        if (startIdx <= 2) {
            markStepRunning(job.requestId(), job.id(), PipelineStep.CLIPS,
                    "AI 장면 영상(" + scenes.size() + "컷)을 생성 중입니다.");
            Map<Integer, PreviousCut> prevCuts = loadPreviousVersionCuts(job.requestId(), job.targetVersion() - 1);
            Map<String, String> photoKeys = loadPhotoStorageKeys(job.requestId());
            Set<Integer> regenTargetScenes = job.targetSceneNos().isEmpty()
                    ? Set.of() : new HashSet<>(job.targetSceneNos());
            boolean isPartialCutRegen = "PARTIAL_REGEN".equals(job.jobType())
                    && !regenTargetScenes.isEmpty() && !prevCuts.isEmpty();

            BigDecimal clipsCost = BigDecimal.ZERO;
            int regeneratedCount = 0;
            int reusedCount = 0;

            for (ProposalSceneDto sc : scenes) {
                int cutDur = sc.durationSec() != null && sc.durationSec() > 0 ? sc.durationSec() : 5;
                boolean talking = ctx.talkingVideo() && sc.sceneNo() > 1;
                boolean reusePrev = isPartialCutRegen && !regenTargetScenes.contains(sc.sceneNo())
                        && prevCuts.containsKey(sc.sceneNo());

                if (reusePrev) {
                    PreviousCut prev = prevCuts.get(sc.sceneNo());
                    upsertCutTask(job, ctx, sc, cutDur, prev.interactionId(), prev.clipS3Key(),
                            prev.clipPublicUrl(), BigDecimal.ZERO);
                    clipInputs.add(new FfmpegVideoComposerService.ClipInput(
                            safePathOrNull(prev.clipS3Key()), cutDur, talking));
                    reusedCount++;
                } else {
                    String refPhotoKey = sc.photoId() == null ? null : photoKeys.get(sc.photoId());
                    VideoGeneratorAdapter.CutGenerationResult generated = videoGeneratorAdapter.generateCut(
                            new VideoGeneratorAdapter.CutGenerationCommand(
                                    job.requestId(), job.targetVersion(), sc.sceneNo(), cutDur,
                                    job.resolution(), ctx.aspectRatio(),
                                    sc.visualPromptEn() == null ? "" : sc.visualPromptEn(),
                                    sc.narrationKo() == null ? "" : sc.narrationKo(),
                                    refPhotoKey, aiProperties.getLipsyncMode(), talking
                            ));
                    upsertCutTask(job, ctx, sc, cutDur, generated.interactionId(), generated.clipStorageKey(),
                            generated.clipPublicUrl(), generated.costUsd());
                    clipsCost = clipsCost.add(generated.costUsd());
                    clipInputs.add(new FfmpegVideoComposerService.ClipInput(
                            safePathOrNull(generated.clipStorageKey()), cutDur, talking));
                    regeneratedCount++;
                }
            }

            addedCost = addedCost.add(clipsCost);
            String clipsPreview = reusedCount > 0
                    ? regeneratedCount + "컷 재생성 · " + reusedCount + "컷 재사용 완료 (" + job.resolution().getCode() + ")"
                    : "5초 × " + scenes.size() + "컷 영상 생성 완료 (" + job.resolution().getCode() + ")";
            markStepDone(job.requestId(), job.id(), PipelineStep.CLIPS, clipsCost, 12,
                    "AI 장면 영상 만들기 완료", clipsPreview, null);
        } else {
            Map<Integer, PreviousCut> prevCuts = loadPreviousVersionCuts(job.requestId(), job.targetVersion() - 1);
            for (ProposalSceneDto sc : scenes) {
                int cutDur = sc.durationSec() != null && sc.durationSec() > 0 ? sc.durationSec() : 5;
                PreviousCut prev = prevCuts.get(sc.sceneNo());
                clipInputs.add(new FfmpegVideoComposerService.ClipInput(
                        prev == null ? null : safePathOrNull(prev.clipS3Key()),
                        cutDur, ctx.talkingVideo() && sc.sceneNo() > 1));
            }
        }

        // STEP 4: SUBTITLE
        List<SubtitleCueDto> cues = subtitleSrtService.buildCuesFromScenes(scenes, ctx.durationSec());
        if (startIdx <= 3) {
            markStepRunning(job.requestId(), job.id(), PipelineStep.SUBTITLE, "한글 자막 타임코드를 정렬 중입니다.");
            markStepDone(job.requestId(), job.id(), PipelineStep.SUBTITLE, BigDecimal.ZERO, 1,
                    "한글 자막 시간 맞추기 완료", "총 " + cues.size() + "개 컷 자막 SRT 생성 완료", null);
        }

        // STEP 5: COMPOSE
        markStepRunning(job.requestId(), job.id(), PipelineStep.COMPOSE, "클립·BGM·자막·AI 표기를 합성 중입니다.");
        boolean showWatermark = policy.enforceAiWatermark() || ctx.showAiWatermark();
        FfmpegVideoComposerService.ComposeResult composed = composerService.compose(
                new FfmpegVideoComposerService.ComposeRequest(
                        job.requestId(), job.targetVersion(), job.resolution(), ctx.aspectRatio(),
                        ctx.bgmPreset(), null, ctx.subtitleStyle(),
                        showWatermark, policy.aiWatermarkText(), clipInputs, cues
                ));
        markStepDone(job.requestId(), job.id(), PipelineStep.COMPOSE, BigDecimal.ZERO, 3,
                "배경음악·자막 하나로 합치기 완료", composed.summaryLog(), null);

        String versionNote = switch (job.jobType()) {
            case "SUBTITLE_ONLY" -> "자막 경량 재합성 ($0)";
            case "PARTIAL_REGEN" -> job.targetSceneNos().isEmpty()
                    ? "부분 재생성 v" + job.targetVersion()
                    : "선택 컷(" + job.targetSceneNos() + ") 부분 재생성 v" + job.targetVersion();
            default -> job.targetVersion() == 1 ? "최초 생성본" : "재생성 v" + job.targetVersion();
        };

        jdbcTemplate.update(
                "INSERT INTO video_versions (request_id, version, resolution, video_s3_key, video_url, cues_json, note) "
                        + "VALUES (?, ?, ?, ?, ?, ?::jsonb, ?) "
                        + "ON CONFLICT (request_id, version) DO UPDATE SET "
                        + "resolution = EXCLUDED.resolution, video_s3_key = EXCLUDED.video_s3_key, "
                        + "video_url = EXCLUDED.video_url, cues_json = EXCLUDED.cues_json, note = EXCLUDED.note",
                job.requestId(), job.targetVersion(), job.resolution().getCode(),
                composed.videoStorageKey(), composed.videoPublicUrl(),
                objectMapper.writeValueAsString(cues), versionNote);

        jdbcTemplate.update(
                "UPDATE content_requests SET status = 'REVIEW_PENDING', current_version = ?, "
                        + "total_cost_usd = total_cost_usd + ?, updated_at = NOW() WHERE id = ?",
                job.targetVersion(), addedCost.setScale(4, RoundingMode.HALF_UP), job.requestId());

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
    }

    private void upsertCutTask(
            QueuedJob job,
            RequestContext ctx,
            ProposalSceneDto sc,
            int cutDur,
            String interactionId,
            String clipKey,
            String clipUrl,
            BigDecimal costUsd
    ) {
        jdbcTemplate.update(
                "INSERT INTO job_cut_tasks ("
                        + "request_id, job_id, version, scene_no, interaction_id, prompt_en, ref_photo_id, "
                        + "duration_str, resolution, aspect_ratio, status, attempts, clip_s3_key, clip_public_url, cost_usd"
                        + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'DONE', 1, ?, ?, ?) "
                        + "ON CONFLICT (request_id, version, scene_no) DO UPDATE SET "
                        + "job_id = EXCLUDED.job_id, interaction_id = EXCLUDED.interaction_id, "
                        + "prompt_en = EXCLUDED.prompt_en, status = 'DONE', attempts = job_cut_tasks.attempts + 1, "
                        + "clip_s3_key = EXCLUDED.clip_s3_key, clip_public_url = EXCLUDED.clip_public_url, "
                        + "cost_usd = EXCLUDED.cost_usd, error_message = NULL, updated_at = NOW()",
                job.requestId(), job.id(), job.targetVersion(), sc.sceneNo(), interactionId,
                sc.visualPromptEn() == null ? "" : sc.visualPromptEn(),
                sc.photoId(), cutDur + "s", job.resolution().getCode(), ctx.aspectRatio().getCode(),
                clipKey, clipUrl, costUsd.setScale(4, RoundingMode.HALF_UP));
    }

    private void markStepRunning(Long requestId, Long jobId, PipelineStep step, String logMsg) {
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

    private RequestContext loadRequestContext(Long requestId) {
        return jdbcTemplate.queryForObject(
                "SELECT id, title, dept, requester_id, duration_sec, aspect_ratio, bgm_preset, tts_voice, "
                        + "subtitle_style, show_ai_watermark, selected_proposal_id, clarify_answers_json::text AS qa "
                        + "FROM content_requests WHERE id = ?",
                (rs, rowNum) -> {
                    String qaRaw = rs.getString("qa");
                    boolean talking = qaRaw != null && qaRaw.contains("예 · 주인공이 직접 말하는 영상");
                    return new RequestContext(
                            rs.getLong("id"),
                            rs.getString("title"),
                            rs.getString("dept"),
                            rs.getLong("requester_id"),
                            rs.getShort("duration_sec"),
                            AspectRatioCode.from(rs.getString("aspect_ratio")),
                            BgmPresetCode.from(rs.getString("bgm_preset")),
                            rs.getString("tts_voice"),
                            SubtitleStyleCode.from(rs.getString("subtitle_style")),
                            rs.getBoolean("show_ai_watermark"),
                            rs.getString("selected_proposal_id"),
                            talking
                    );
                },
                requestId);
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
        if (proposalId != null) {
            List<ProposalSceneDto> scenes = jdbcTemplate.query(
                    "SELECT scene_no, duration_sec, time_range_label, label, bg, image_url, narration_ko, visual_prompt_en, photo_id "
                            + "FROM proposal_scenes WHERE proposal_id = ? ORDER BY scene_no ASC",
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
                    proposalId);
            if (!scenes.isEmpty()) {
                return scenes;
            }
        }

        int cutCount = ctx.durationSec() == 15 ? 3 : (ctx.durationSec() == 20 ? 4 : 6);
        List<ProposalSceneDto> fallback = new ArrayList<>();
        for (int i = 0; i < cutCount; i++) {
            String range = String.format("00:%02d~00:%02d", i * 5, (i + 1) * 5);
            fallback.add(new ProposalSceneDto(
                    i + 1, 5, range, "장면 " + (i + 1), "#1B365D", null,
                    ctx.title() + " 안내 장면 " + (i + 1),
                    "Korean university campus cinematic shot, no high school uniforms, no text on screen, no watermark.",
                    null));
        }
        return fallback;
    }

    private Map<Integer, PreviousCut> loadPreviousVersionCuts(Long requestId, int prevVersion) {
        if (prevVersion < 1) {
            return Map.of();
        }
        Map<Integer, PreviousCut> map = new HashMap<>();
        jdbcTemplate.query(
                "SELECT scene_no, interaction_id, clip_s3_key, clip_public_url FROM job_cut_tasks "
                        + "WHERE request_id = ? AND version = ? AND status = 'DONE'",
                rs -> {
                    map.put(rs.getInt("scene_no"), new PreviousCut(
                            rs.getString("interaction_id"),
                            rs.getString("clip_s3_key"),
                            rs.getString("clip_public_url")));
                },
                requestId, prevVersion);
        return map;
    }

    private Map<String, String> loadPhotoStorageKeys(Long requestId) {
        Map<String, String> map = new HashMap<>();
        jdbcTemplate.query(
                "SELECT id, storage_key FROM request_assets WHERE request_id = ? AND storage_key IS NOT NULL",
                rs -> {
                    map.put(rs.getString("id"), rs.getString("storage_key"));
                },
                requestId);
        return map;
    }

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
            Long requesterId,
            int durationSec,
            AspectRatioCode aspectRatio,
            BgmPresetCode bgmPreset,
            String ttsVoice,
            SubtitleStyleCode subtitleStyle,
            boolean showAiWatermark,
            String selectedProposalId,
            boolean talkingVideo
    ) {}

    private record PreviousCut(String interactionId, String clipS3Key, String clipPublicUrl) {}
}
