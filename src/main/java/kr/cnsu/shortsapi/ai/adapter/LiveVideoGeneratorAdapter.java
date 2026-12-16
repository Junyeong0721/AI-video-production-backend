package kr.cnsu.shortsapi.ai.adapter;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.imageio.ImageIO;
import kr.cnsu.shortsapi.ai.config.AiPipelineProperties;
import kr.cnsu.shortsapi.common.enums.VideoResolution;
import kr.cnsu.shortsapi.request.dto.ProposalSceneDto;
import kr.cnsu.shortsapi.storage.service.MediaStorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 실외부 Kling 영상 생성·네이티브 음성 비동기 어댑터 (app.ai.mode=live, v2.15).
 * - Kling 4.0 / Kling 4.0 Flash 공식 경로 기반 API(`https://api-singapore.klingai.com`, Bearer `KLING_API_KEY`):
 *   - 텍스트 전용: `POST /text-to-video/{model}` (`prompt` + `settings` + `options`)
 *   - 캠퍼스/인물 참조 사진 포함: `POST /omni-video/{model}` (`contents` `refer_image` Base64 + `settings.aspect_ratio` + `settings.audio="native"`)
 *   - 상태·과금 조회: `GET /tasks?task_ids={id}` (`data[0].status`, `outputs[0].url`, `billing[]`)
 * - 레거시 모델(`kling-v2-*` 등) 지정 시 기존 `/v1/videos/*` + HS256 JWT(AK/SK) 프로토콜도 하위 호환 유지합니다.
 * - 외부 MP4 다운로드 시 Redirect.NEVER + 수동 홉(최대 3회) 사설 IP/루프백/메타데이터 SSRF 검증 + 100MB 스트리밍 상한을 강제합니다.
 */
@Component("liveVideoGeneratorAdapter")
@ConditionalOnProperty(prefix = "app.ai", name = "mode", havingValue = "live")
public class LiveVideoGeneratorAdapter implements VideoGeneratorAdapter {

    private static final Logger log = LoggerFactory.getLogger(LiveVideoGeneratorAdapter.class);
    private static final long MAX_DOWNLOAD_BYTES = 100L * 1024 * 1024;
    private static final long MAX_JSON_BYTES = 10L * 1024 * 1024;
    private static final long MAX_REF_IMAGE_BYTES = 30L * 1024 * 1024;
    private static final long MAX_TOTAL_REF_BASE64_BYTES = 24L * 1024 * 1024;
    private static final int MAX_KLING4_PROMPT_CHARS = 2400;
    private static final int MAX_CONTINUOUS_CUT_NARRATION_CHARS = 80;
    private static final int MIN_REF_IMAGE_PX = 300;
    private static final int MAX_REDIRECTS = 3;
    private static final int MAX_CONSECUTIVE_POLL_ERRORS = 3;
    private static final int MAX_SUBMIT_CONCURRENCY_RETRIES = 3;
    private static final BigDecimal FLAGSHIP_TRIAL_UNIT_USD = new BigDecimal("0.157");
    private static final DateTimeFormatter PHYSICAL_TS_FMT =
            DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(ZoneId.of("Asia/Seoul"));
    private static final String NEGATIVE_PROMPT =
            "high school uniform, school uniform, text on screen, subtitle, watermark, logo, distorted hands, extra fingers";
    /** LLM·이전 단계가 붙인 대사 지시(… speaks/says … "대사") 한 덩어리. 앞 구분자(쉼표 등)는 group(1)로 보존합니다. */
    private static final Pattern SPEECH_CLAUSE_PATTERN = Pattern.compile(
            "(?i)(^|[,.;]\\s*)[^,.;]*?\\b(speaks?|says?|narrat\\w*|voice-?over)\\b[^\"\u201C]*[\"\u201C][^\"\u201D]*[\"\u201D]");
    private static final Pattern VOICE_PROFILE_PATTERN =
            Pattern.compile("\\(([^()]*\\bvoice\\b[^()]*)\\)", Pattern.CASE_INSENSITIVE);
    private static final String DEFAULT_SPEECH_VOICE = "young Korean voice, clear standard Seoul accent";
    private static final Pattern PERSON_WORD_PATTERN = Pattern.compile(
            "(?i)\\b(students?|person|people|man|men|woman|women|boy|girl|backpack|character|protagonist)\\b");
    private static final String OPENING_CAMPUS_ONLY_GUARD =
            "empty campus scenery only with no people in the foreground, no person seen from behind, nobody standing in front of the camera";

    private final AiPipelineProperties aiProperties;
    private final MediaStorageService storageService;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public LiveVideoGeneratorAdapter(
            AiPipelineProperties aiProperties,
            MediaStorageService storageService,
            ObjectMapper objectMapper
    ) {
        this.aiProperties = aiProperties;
        this.storageService = storageService;
        this.objectMapper = objectMapper;
        int timeoutSec = Math.max(10, aiProperties.getKling().getTimeoutSeconds());
        // SSRF 방어: 자동 리다이렉트 추적 금지(Redirect.NEVER), 매 홉 수동 호스트·IP 재검증 (QA10 P0-1)
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(Math.min(15, timeoutSec)))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    @Override
    public CutGenerationResult generateCut(CutGenerationCommand command) {
        return generateCut(command, CutTaskTracker.NONE);
    }

    @Override
    public CutGenerationResult generateCut(CutGenerationCommand command, CutTaskTracker tracker) {
        CutTaskTracker safeTracker = tracker == null ? CutTaskTracker.NONE : tracker;
        VideoResolution resolution = command.resolution() == null ? VideoResolution.P720 : command.resolution();
        String baseUrl = aiProperties.getKling().getBaseUrl();
        if (baseUrl == null || baseUrl.isBlank()) {
            baseUrl = "https://api-singapore.klingai.com";
        }
        baseUrl = baseUrl.trim().replaceAll("/+$", "");

        String configuredModel = aiProperties.getKling().getModel();
        String effectiveModel = aiProperties.getKling().resolveEffectiveModel(resolution);
        if (configuredModel != null && !configuredModel.trim().equalsIgnoreCase(effectiveModel)) {
            log.info("Kling model auto-promoted from {} to {} for {} request (req={} cut={})",
                    configuredModel.trim(), effectiveModel, resolution.getCode(), command.requestId(), command.sceneNo());
        }
        boolean pathBased = AiPipelineProperties.KlingProperties.isPathBasedModel(effectiveModel);
        boolean isFlash = AiPipelineProperties.KlingProperties.isFlashModel(effectiveModel);

        String authHeader = resolveAuthHeader(pathBased);
        String primaryRefBase64 = prepareReferenceImageBase64(command.refPhotoStorageKey(), pathBased);
        String secondaryKey = command.secondaryRefPhotoStorageKey();
        if (secondaryKey != null && secondaryKey.equals(command.refPhotoStorageKey())) {
            secondaryKey = null;
        }
        String secondaryRefBase64 = pathBased
                ? prepareReferenceImageBase64(secondaryKey, true)
                : null;
        // 1차 장소 사진 없이 인물 참조(@ref_2)만 있을 경우 @ref_1로 승격
        boolean promotedCharToRef1 = false;
        if (primaryRefBase64 == null && secondaryRefBase64 != null) {
            primaryRefBase64 = secondaryRefBase64;
            secondaryRefBase64 = null;
            promotedCharToRef1 = true;
        }
        boolean effectiveRefImage = primaryRefBase64 != null;
        boolean hasMultiRef = primaryRefBase64 != null && secondaryRefBase64 != null;

        String submitPath;
        Map<String, Object> payload;
        if (pathBased) {
            payload = buildKling4Payload(
                    command, effectiveModel, isFlash, resolution,
                    primaryRefBase64, secondaryRefBase64, promotedCharToRef1);
            submitPath = effectiveRefImage
                    ? "/omni-video/" + effectiveModel
                    : "/text-to-video/" + effectiveModel;
        } else {
            payload = buildLegacyV1Payload(command, effectiveModel, resolution, primaryRefBase64);
            submitPath = effectiveRefImage ? "/v1/videos/image2video" : "/v1/videos/text2video";
        }

        String taskId = null;
        PollResult pollResult = null;
        // 이전 시도에서 제출해 둔 작업이 있으면 새로 제출하지 않고 결과를 이어받아 이중 과금을 막습니다.
        String resumeTaskId = safeTracker.resumableTaskId();
        if (resumeTaskId != null && !resumeTaskId.isBlank()) {
            String resumeId = resumeTaskId.trim();
            try {
                pollResult = pollUntilDone(
                        buildPollUrl(baseUrl, submitPath, resumeId, pathBased), resumeId, pathBased, true, safeTracker);
                taskId = resumeId;
                log.info("Resumed existing Kling task {} without resubmitting (req={} v{} cut={})",
                        resumeId, command.requestId(), command.version(), command.sceneNo());
            } catch (KlingTaskNotReusableException e) {
                log.warn("Stored Kling task {} cannot be resumed ({}); submitting a new task (req={} v{} cut={})",
                        resumeId, e.getMessage(), command.requestId(), command.version(), command.sceneNo());
            }
        }
        if (pollResult == null) {
            URI submitUri = parseUriSafe(baseUrl + submitPath, "Kling API 엔드포인트");
            taskId = submitTask(submitUri, authHeader, payload, pathBased);
            // 결과를 기다리기 전에 작업 ID부터 기록해, 대기 중 실패해도 재시도 때 이어받을 수 있게 합니다.
            safeTracker.onTaskSubmitted(taskId);
            pollResult = pollUntilDone(
                    buildPollUrl(baseUrl, submitPath, taskId, pathBased), taskId, pathBased, false, safeTracker);
        }
        String originalApiFileName = extractOriginalFileName(pollResult.videoUrl());
        String ts = PHYSICAL_TS_FMT.format(Instant.now());
        String token = ts + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String clipKey = "videos/" + token + ".mp4";
        downloadVideoToStorage(pollResult.videoUrl(), clipKey);
        String modeLabel = hasMultiRef ? "omni-multi-ref"
                : (effectiveRefImage ? (pathBased ? "omni-ref" : "i2v") : "t2v");
        log.info("Stored Kling clip req={} v{} cut={} model={} mode={} physical={} original={} billing={}",
                command.requestId(), command.version(), command.sceneNo(), effectiveModel,
                modeLabel, clipKey, originalApiFileName, pollResult.billingSummary());

        int billedDuration = clampDurationSec(command.durationSec(), pathBased, isFlash);
        BigDecimal fallbackCost = aiProperties.getKling().ratePerSecUsd(resolution)
                .multiply(BigDecimal.valueOf(billedDuration))
                .setScale(4, RoundingMode.HALF_UP);
        BigDecimal finalCost = pollResult.actualCostUsd() != null
                ? pollResult.actualCostUsd().setScale(4, RoundingMode.HALF_UP)
                : fallbackCost;

        StringBuilder summary = new StringBuilder();
        summary.append("kling-live(").append(effectiveModel)
                .append(", ").append(modeLabel)
                .append(", ").append(resolution.getCode())
                .append(", ").append(billedDuration).append("s")
                .append(", lipsync=").append(command.lipsyncMode());
        if (pollResult.billingSummary() != null && !pollResult.billingSummary().isBlank()) {
            summary.append(", ").append(pollResult.billingSummary());
        }
        if (originalApiFileName != null) {
            summary.append(", orig=").append(originalApiFileName);
        }
        summary.append(")");

        return new CutGenerationResult(
                taskId,
                clipKey,
                "/api/v1/files/" + clipKey,
                finalCost,
                summary.toString()
        );
    }

    /**
     * Kling 4.0 / 4.0 Flash 연속 멀티샷(10~30초 단일 패스) 생성 (v2.17 — 5초 끊김 해소).
     * - 최대 10장의 캠퍼스·강의실·인물 참조 이미지(@ref_1..@ref_10)와 시간대별(0-5s, 5-10s, ...)
     *   인라인 타임라인을 하나의 /omni-video 또는 /text-to-video 호출로 전달합니다.
     * - 작업 제출 직후 tracker.onTaskSubmitted()로 외부 task_id를 영속화하고, 재시도 시 resumableTaskId()로 이어받습니다.
     */
    @Override
    public CutGenerationResult generateContinuous(ContinuousGenerationCommand command, CutTaskTracker tracker) {
        CutTaskTracker safeTracker = tracker == null ? CutTaskTracker.NONE : tracker;
        VideoResolution resolution = command.resolution() == null ? VideoResolution.P720 : command.resolution();
        String baseUrl = aiProperties.getKling().getBaseUrl();
        if (baseUrl == null || baseUrl.isBlank()) {
            baseUrl = "https://api-singapore.klingai.com";
        }
        baseUrl = baseUrl.trim().replaceAll("/+$", "");

        String effectiveModel = aiProperties.getKling().resolveEffectiveModel(resolution);
        boolean pathBased = AiPipelineProperties.KlingProperties.isPathBasedModel(effectiveModel);
        boolean isFlash = AiPipelineProperties.KlingProperties.isFlashModel(effectiveModel);
        if (!pathBased) {
            return VideoGeneratorAdapter.super.generateContinuous(command, safeTracker);
        }

        String authHeader = resolveAuthHeader(true);
        List<PreparedRefImage> preparedRefs = new ArrayList<>();
        long totalRefB64Bytes = 0L;
        if (command.refImages() != null) {
            for (MultiShotRefImage ref : command.refImages()) {
                if (preparedRefs.size() >= 10) {
                    break;
                }
                if (ref == null || ref.storageKey() == null || ref.storageKey().isBlank()) {
                    continue;
                }
                String b64 = prepareReferenceImageBase64(ref.storageKey(), true);
                if (b64 != null) {
                    if (!preparedRefs.isEmpty() && totalRefB64Bytes + b64.length() > MAX_TOTAL_REF_BASE64_BYTES) {
                        log.warn("Continuous Kling ref Base64 budget exceeded ({} + {} > {}), skipping extra ref {}",
                                totalRefB64Bytes, b64.length(), MAX_TOTAL_REF_BASE64_BYTES, ref.storageKey());
                        continue;
                    }
                    String refId = (ref.refId() == null || ref.refId().isBlank())
                            ? "ref_" + (preparedRefs.size() + 1)
                            : ref.refId().trim();
                    preparedRefs.add(new PreparedRefImage(refId, b64, ref.sceneTag(), ref.description()));
                    totalRefB64Bytes += b64.length();
                }
            }
        }

        boolean effectiveRefImage = !preparedRefs.isEmpty();
        Map<String, Object> payload = buildKling4ContinuousPayload(
                command, effectiveModel, isFlash, resolution, preparedRefs);
        String submitPath = effectiveRefImage
                ? "/omni-video/" + effectiveModel
                : "/text-to-video/" + effectiveModel;

        String taskId = null;
        PollResult pollResult = null;
        String resumeTaskId = safeTracker.resumableTaskId();
        if (resumeTaskId != null && !resumeTaskId.isBlank()) {
            String resumeId = resumeTaskId.trim();
            try {
                pollResult = pollUntilDone(
                        buildPollUrl(baseUrl, submitPath, resumeId, true), resumeId, true, true, safeTracker);
                taskId = resumeId;
                log.info("Resumed existing continuous Kling task {} without resubmitting (req={} v{} seg={})",
                        resumeId, command.requestId(), command.version(), command.segmentIndex());
            } catch (KlingTaskNotReusableException e) {
                log.warn("Stored continuous Kling task {} cannot be resumed ({}); submitting a new task (req={} v{} seg={})",
                        resumeId, e.getMessage(), command.requestId(), command.version(), command.segmentIndex());
            }
        }
        if (pollResult == null) {
            URI submitUri = parseUriSafe(baseUrl + submitPath, "Kling API 엔드포인트");
            taskId = submitTask(submitUri, authHeader, payload, true);
            safeTracker.onTaskSubmitted(taskId);
            pollResult = pollUntilDone(
                    buildPollUrl(baseUrl, submitPath, taskId, true), taskId, true, false, safeTracker);
        }

        String originalApiFileName = extractOriginalFileName(pollResult.videoUrl());
        String ts = PHYSICAL_TS_FMT.format(Instant.now());
        String token = ts + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String clipKey = "videos/" + token + ".mp4";
        downloadVideoToStorage(pollResult.videoUrl(), clipKey);
        String modeLabel = effectiveRefImage
                ? (preparedRefs.size() > 1 ? "omni-multishot-" + preparedRefs.size() + "ref" : "omni-multishot-ref")
                : "t2v-multishot";
        int billedDuration = clampDurationSec(command.totalDurationSec(), true, isFlash);
        log.info("Stored continuous Kling clip req={} v{} seg={} dur={}s model={} mode={} physical={} original={} billing={}",
                command.requestId(), command.version(), command.segmentIndex(), billedDuration,
                effectiveModel, modeLabel, clipKey, originalApiFileName, pollResult.billingSummary());

        BigDecimal fallbackCost = aiProperties.getKling().ratePerSecUsd(resolution)
                .multiply(BigDecimal.valueOf(billedDuration))
                .setScale(4, RoundingMode.HALF_UP);
        BigDecimal finalCost = pollResult.actualCostUsd() != null
                ? pollResult.actualCostUsd().setScale(4, RoundingMode.HALF_UP)
                : fallbackCost;

        StringBuilder summary = new StringBuilder();
        summary.append("kling-continuous(").append(effectiveModel)
                .append(", ").append(modeLabel)
                .append(", ").append(resolution.getCode())
                .append(", ").append(billedDuration).append("s")
                .append(", lipsync=").append(command.lipsyncMode());
        if (pollResult.billingSummary() != null && !pollResult.billingSummary().isBlank()) {
            summary.append(", ").append(pollResult.billingSummary());
        }
        if (originalApiFileName != null) {
            summary.append(", orig=").append(originalApiFileName);
        }
        summary.append(")");

        return new CutGenerationResult(
                taskId,
                clipKey,
                "/api/v1/files/" + clipKey,
                finalCost,
                summary.toString()
        );
    }

    private record PreparedRefImage(String refId, String base64, String sceneTag, String description) {}

    private Map<String, Object> buildKling4ContinuousPayload(
            ContinuousGenerationCommand command,
            String effectiveModel,
            boolean isFlash,
            VideoResolution resolution,
            List<PreparedRefImage> preparedRefs
    ) {
        int duration = clampDurationSec(command.totalDurationSec(), true, isFlash);
        String ratio = command.aspectRatio() == null ? "16:9" : command.aspectRatio().getCode();
        String resCode = isFlash ? "720p" : (resolution == VideoResolution.P1080 ? "1080p" : "720p");
        String promptText = buildKling4ContinuousPrompt(command, preparedRefs, duration);

        Map<String, Object> settings = new LinkedHashMap<>();
        if (!preparedRefs.isEmpty()) {
            settings.put("audio", "native");
        }
        settings.put("resolution", resCode);
        if (!isFlash && effectiveModel.toLowerCase(Locale.ROOT).startsWith("kling-4.0")) {
            settings.put("dynamic_range", "sdr");
        }
        settings.put("aspect_ratio", ratio);
        settings.put("duration", duration);

        String externalTaskId = "cnsu-r" + command.requestId() + "-v" + command.version()
                + "-s" + command.segmentIndex() + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        Map<String, Object> options = new LinkedHashMap<>();
        options.put("external_task_id", externalTaskId);
        options.put("watermark_info", Map.of("enabled", false));

        Map<String, Object> payload = new LinkedHashMap<>();
        if (!preparedRefs.isEmpty()) {
            List<Map<String, Object>> contents = new ArrayList<>();
            contents.add(Map.of("type", "prompt", "text", promptText));
            for (PreparedRefImage ref : preparedRefs) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("type", "refer_image");
                item.put("url", ref.base64());
                item.put("id", ref.refId());
                contents.add(item);
            }
            payload.put("contents", contents);
        } else {
            payload.put("prompt", promptText);
        }
        payload.put("settings", settings);
        payload.put("options", options);
        return payload;
    }

    /**
     * Kling 4.0 네이티브 인라인 멀티샷 프롬프트 조립 (v2.19 — 30초 6컷 2,400자 잘림 원천 해소).
     * - [Asset Roles]와 [Voice] 프로필을 헤더에 1회만 압축 선언해 컷별 중복(~400자)을 제거하고,
     * - 남은 글자 예산을 전체 컷 수로 동적 균등 배분해 1컷~6컷(엔딩 포함) 타임스탬프·@ref·한국어 대사가
     *   단 한 글자도 잘리지 않도록 보장합니다.
     */
    static String buildKling4ContinuousPrompt(
            ContinuousGenerationCommand command,
            List<PreparedRefImage> preparedRefs,
            int clampedDurationSec
    ) {
        final int maxPromptChars = 2400;
        java.util.Set<String> availableRefIds = new java.util.HashSet<>();
        StringBuilder roles = new StringBuilder();
        if (preparedRefs != null && !preparedRefs.isEmpty()) {
            roles.append("[Asset Roles] ");
            for (PreparedRefImage ref : preparedRefs) {
                availableRefIds.add(ref.refId());
                String tag = ref.sceneTag() == null ? "" : ref.sceneTag().trim().toUpperCase(Locale.ROOT);
                roles.append("@").append(ref.refId()).append("=");
                switch (tag) {
                    case "CAMPUS_AERIAL" -> roles.append("CNSU red-brick campus aerial; ");
                    case "CLASSROOM_LAB" -> roles.append("university lab interior(slow push-in zoom, shallow DoF blur background text/bystanders); ");
                    case "CHARACTER" -> roles.append("main Korean university student(keep exact face & hair; keep clothes unless outfit change specified); ");
                    case "FACILITY" -> roles.append("university facility interior; ");
                    case "EVENT" -> roles.append("campus event(blur background banners); ");
                    default -> roles.append("campus reference; ");
                }
            }
        }

        List<ProposalSceneDto> scenes = command.scenes() == null ? List.of() : command.scenes();
        boolean anyTwoPerson = false;
        String primaryVoice = null;
        String secondaryVoice = null;
        for (ProposalSceneDto sc : scenes) {
            String rv = sc.visualPromptEn() == null ? "" : sc.visualPromptEn();
            String lv = rv.toLowerCase(Locale.ROOT);
            if (lv.contains("two korean university students") || lv.contains("speaker a")
                    || lv.contains("speaker b") || lv.contains("listens silently")) {
                anyTwoPerson = true;
            }
            Matcher vm = VOICE_PROFILE_PATTERN.matcher(rv);
            if (vm.find()) {
                String found = vm.group(1).trim();
                if (lv.contains("speaker b") || found.toLowerCase(Locale.ROOT).contains("male senior")) {
                    if (secondaryVoice == null) {
                        secondaryVoice = found;
                    }
                } else if (primaryVoice == null) {
                    primaryVoice = found;
                }
            }
        }
        if (primaryVoice == null) {
            primaryVoice = DEFAULT_SPEECH_VOICE;
        }
        if (anyTwoPerson && secondaryVoice == null) {
            secondaryVoice = "warm Korean male senior voice, standard Seoul accent";
        }

        String intro = command.storyScenarioMode()
                ? "[Continuous Story Film — " + clampedDurationSec + "s] Cohesive seamless multi-shot Korean university promo, smooth transitions, consistent protagonist & lighting. "
                : "[Continuous Multi-Shot — " + clampedDurationSec + "s] Seamless Korean university promo, smooth transitions, consistent protagonist & pacing. ";
        String voiceHeader = "";
        if (command.anyTalkingScene() && "kling-native".equalsIgnoreCase(command.lipsyncMode())) {
            voiceHeader = anyTwoPerson
                    ? "[Voice] Speaker A(student): " + primaryVoice + "; Speaker B(senior): " + secondaryVoice
                            + "; when one speaks the other stays silent. "
                    : "[Voice] " + primaryVoice + ". ";
        }

        String tailGuard = "No high school uniforms, no text/logos/watermark, no background music; any campus sign must read \"충남도립대학교\".";
        int maxBodyChars = maxPromptChars - tailGuard.length() - 2;
        String header = (roles.toString() + intro + voiceHeader).trim();

        String charRefId = (command.characterRefId() != null && availableRefIds.contains(command.characterRefId()))
                ? command.characterRefId() : null;

        // 1패스: 각 컷의 고정 필수 요소(타임스탬프·@ref·한국어 대사)와 정리된 시각 묘사를 분리 계산
        record CutParts(String prefix, String visual, String speechSuffix) {}
        List<CutParts> cutPartsList = new ArrayList<>(scenes.size());
        int elapsed = 0;
        int fixedTimelineChars = 0;

        for (int idx = 0; idx < scenes.size(); idx++) {
            ProposalSceneDto sc = scenes.get(idx);
            int beatDur = sc.durationSec() != null && sc.durationSec() > 0 ? Math.min(sc.durationSec(), 10) : 5;
            int start = elapsed;
            int end = Math.min(clampedDurationSec, elapsed + beatDur);
            if (idx == scenes.size() - 1) {
                end = clampedDurationSec;
            }
            elapsed = end;

            String rawVisual = sc.visualPromptEn() == null ? "" : sc.visualPromptEn().trim();
            if (sc.sceneNo() <= 1) {
                rawVisual = enforceOpeningCampusOnly(rawVisual, sc.sceneNo());
            }
            String cleanVisual = SPEECH_CLAUSE_PATTERN.matcher(rawVisual).replaceAll("$1")
                    .replaceAll("(?i),?\\s*college students in casual clothes or college varsity jackets", "")
                    .replaceAll("(?i),?\\s*two korean university students in natural conversation where[^,.;]*", "")
                    .replaceAll("(?i),?\\s*no high school uniforms", "")
                    .replaceAll("(?i),?\\s*no school uniforms", "")
                    .replaceAll("(?i),?\\s*no text on screen", "")
                    .replaceAll("(?i),?\\s*no logos?", "")
                    .replaceAll("(?i),?\\s*no watermark", "")
                    .replaceAll("(?i),?\\s*no background music", "")
                    .replaceAll("(?i),?\\s*widescreen\\s*16:9", "")
                    .replaceAll("(?i),?\\s*vertical\\s*9:16", "")
                    .replaceAll("\\s*([,.;])(\\s*[,.;])+", "$1")
                    .replaceAll("^[\\s,.;]+", "")
                    .replaceAll("[\\s,.;]+$", "");
            cleanVisual = LiveScriptPlannerAdapter.normalizeSchoolName(cleanVisual);
            if (cleanVisual.isBlank()) {
                cleanVisual = "cinematic Korean university campus shot";
            }

            String mappedRef = command.sceneRefIdMap() == null ? null : command.sceneRefIdMap().get(sc.sceneNo());
            if (mappedRef != null && !availableRefIds.contains(mappedRef)) {
                mappedRef = null;
            }
            StringBuilder prefix = new StringBuilder();
            prefix.append(start).append("-").append(end).append("s: ");
            if (mappedRef != null && !cleanVisual.contains("@" + mappedRef)) {
                prefix.append("@").append(mappedRef).append(" ");
            }
            if (sc.sceneNo() > 1 && charRefId != null && !charRefId.equals(mappedRef)
                    && !cleanVisual.contains("@" + charRefId)) {
                prefix.append("@").append(charRefId).append(" ");
            }

            StringBuilder speech = new StringBuilder();
            String narration = sc.narrationKo() == null ? "" : sc.narrationKo().trim().replaceAll("\\s+", " ").replace("\"", "'");
            narration = LiveScriptPlannerAdapter.normalizeSchoolName(narration);
            if (narration.length() > MAX_CONTINUOUS_CUT_NARRATION_CHARS) {
                narration = narration.substring(0, MAX_CONTINUOUS_CUT_NARRATION_CHARS)
                        .replaceAll("\\s+\\S*$", "").trim();
            }
            if (command.anyTalkingScene() && !narration.isBlank()
                    && "kling-native".equalsIgnoreCase(command.lipsyncMode())) {
                if (sc.sceneNo() <= 1) {
                    speech.append(" [VO:\"").append(narration).append("\"]");
                } else {
                    String lowerRaw = rawVisual.toLowerCase(Locale.ROOT);
                    boolean twoPersonBeat = anyTwoPerson || lowerRaw.contains("two korean university students")
                            || lowerRaw.contains("speaker a") || lowerRaw.contains("speaker b");
                    if (twoPersonBeat) {
                        String who = lowerRaw.contains("speaker b") ? "Speaker B" : "Speaker A";
                        speech.append(" [").append(who).append(":\"").append(narration).append("\"]");
                    } else {
                        speech.append(" [Says:\"").append(narration).append("\"]");
                    }
                }
            }
            speech.append(". ");

            cutPartsList.add(new CutParts(prefix.toString(), cleanVisual, speech.toString()));
            fixedTimelineChars += prefix.length() + speech.length();
        }

        // 2패스: 남은 글자 예산을 모든 컷에 균등 분배해 마지막 6컷 대사·따옴표까지 100% 보존 (v2.27)
        if (header.length() + 1 + fixedTimelineChars > maxBodyChars && !roles.isEmpty()) {
            header = (intro + voiceHeader).trim();
        }
        int visualPool = Math.max(0, maxBodyChars - header.length() - 1 - fixedTimelineChars);
        int perCutVisualMax = scenes.isEmpty()
                ? 120
                : Math.max(0, Math.min(165, visualPool / scenes.size()));

        StringBuilder timeline = new StringBuilder();
        for (CutParts cp : cutPartsList) {
            String vis = cp.visual();
            if (perCutVisualMax <= 0) {
                vis = "";
            } else if (vis.length() > perCutVisualMax) {
                vis = vis.substring(0, perCutVisualMax).replaceAll("\\s+\\S*$", "").replaceAll("[,.;\\s]+$", "").trim();
            }
            timeline.append(cp.prefix());
            if (!vis.isEmpty()) {
                timeline.append(vis);
            }
            timeline.append(cp.speechSuffix());
        }

        String body = (header + " " + timeline.toString()).trim();
        if (body.length() > maxBodyChars) {
            body = body.substring(0, Math.max(120, maxBodyChars)).replaceAll("\\s+\\S*$", "").trim();
            // 극단적 절단 시에도 미닫힘 따옴표가 남지 않도록 보정
            long quoteCount = body.chars().filter(ch -> ch == '"').count();
            if (quoteCount % 2 == 1) {
                int lastQuote = body.lastIndexOf('"');
                if (lastQuote > 0) {
                    body = body.substring(0, lastQuote).replaceAll("[\\s\\[:A-Za-z0-9_-]*$", "").trim();
                }
            }
        }
        return (body + " " + tailGuard).trim();
    }

    /** Kling 4.0 / Kling 4.0 Flash 공식 요청 JSON 구성 (다중 참조 @ref_1 장소 + @ref_2 인물 지원, v2.16). */
    private Map<String, Object> buildKling4Payload(
            CutGenerationCommand command,
            String effectiveModel,
            boolean isFlash,
            VideoResolution resolution,
            String primaryRefBase64,
            String secondaryRefBase64,
            boolean promotedCharToRef1
    ) {
        int duration = clampDurationSec(command.durationSec(), true, isFlash);
        String ratio = command.aspectRatio() == null ? "16:9" : command.aspectRatio().getCode();
        String resCode = isFlash ? "720p" : (resolution == VideoResolution.P1080 ? "1080p" : "720p");
        String effectiveTag = promotedCharToRef1 ? "CHARACTER" : command.refSceneTag();
        String promptText = buildKling4Prompt(
                syncSpeechDirective(enforceOpeningCampusOnly(command.visualPromptEn(), command.sceneNo()),
                        command.narrationKo(), command.talkingScene(), command.sceneNo(), command.lipsyncMode()),
                primaryRefBase64 != null,
                secondaryRefBase64 != null,
                effectiveTag,
                command.refPhotoDescription()
        );

        Map<String, Object> settings = new LinkedHashMap<>();
        if (primaryRefBase64 != null) {
            // /omni-video/kling-4.0* 공식 오디오 설정 (기본 "native": 영상과 함께 스테레오 한국어 음성·환경음 동시 생성)
            settings.put("audio", "native");
        }
        settings.put("resolution", resCode);
        if (!isFlash && effectiveModel.toLowerCase(Locale.ROOT).startsWith("kling-4.0")) {
            settings.put("dynamic_range", "sdr");
        }
        settings.put("aspect_ratio", ratio);
        settings.put("duration", duration);

        String externalTaskId = "cnsu-r" + command.requestId() + "-v" + command.version()
                + "-c" + command.sceneNo() + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        Map<String, Object> options = new LinkedHashMap<>();
        options.put("external_task_id", externalTaskId);
        options.put("watermark_info", Map.of("enabled", false));

        Map<String, Object> payload = new LinkedHashMap<>();
        if (primaryRefBase64 != null) {
            List<Map<String, Object>> contents = new ArrayList<>();
            contents.add(Map.of("type", "prompt", "text", promptText));
            Map<String, Object> ref1 = new LinkedHashMap<>();
            ref1.put("type", "refer_image");
            ref1.put("url", primaryRefBase64);
            ref1.put("id", "ref_1");
            contents.add(ref1);
            if (secondaryRefBase64 != null) {
                Map<String, Object> ref2 = new LinkedHashMap<>();
                ref2.put("type", "refer_image");
                ref2.put("url", secondaryRefBase64);
                ref2.put("id", "ref_2");
                contents.add(ref2);
            }
            payload.put("contents", contents);
        } else {
            payload.put("prompt", promptText);
        }
        payload.put("settings", settings);
        payload.put("options", options);
        return payload;
    }

    /** 레거시 `/v1/videos/text2video` · `/v1/videos/image2video` 하위 호환 페이로드 구성. */
    private Map<String, Object> buildLegacyV1Payload(
            CutGenerationCommand command,
            String effectiveModel,
            VideoResolution resolution,
            String refBase64
    ) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model_name", effectiveModel);
        payload.put("prompt", syncSpeechDirective(enforceOpeningCampusOnly(command.visualPromptEn(), command.sceneNo()),
                command.narrationKo(), command.talkingScene(), command.sceneNo(), command.lipsyncMode()));
        payload.put("negative_prompt", NEGATIVE_PROMPT);
        payload.put("duration", String.valueOf(Math.max(5, command.durationSec())));
        payload.put("aspect_ratio", command.aspectRatio() == null ? "16:9" : command.aspectRatio().getCode());
        payload.put("mode", resolution == VideoResolution.P1080 ? "pro" : "std");
        if (command.talkingScene() && "kling-native".equalsIgnoreCase(command.lipsyncMode())) {
            payload.put("sound", "on");
        }
        if (refBase64 != null) {
            payload.put("image", refBase64);
        }
        return payload;
    }

    /**
     * 말하는 컷의 대사 지시를 Kling 요청 직전에 다시 씁니다.
     * - 기존 대사 지시(끝에 붙어 있어 Kling이 B-roll을 먼저 보여 주고 중간부터 말하게 되던 문장)를 지우고,
     *   현재 자막 대사로 "첫 1초부터, 컷 전환 없이" 말하는 지시를 프롬프트 맨 앞에 둡니다.
     *   화면에서 대사를 고쳐도 영문 지시 속 옛 대사가 남아 목소리와 자막이 달라지는 문제도 함께 막습니다.
     * - 1컷(드론 오프닝 등 말하는 인물이 없는 장면)은 화면 밖 내레이션으로 말하게 합니다.
     */
    static String syncSpeechDirective(
            String visualPrompt, String narrationKo, boolean talkingScene, int sceneNo, String lipsyncMode) {
        if (!talkingScene || narrationKo == null || narrationKo.isBlank()
                || !"kling-native".equalsIgnoreCase(lipsyncMode)) {
            return visualPrompt;
        }
        String base = visualPrompt == null ? "" : visualPrompt.trim();
        Matcher voiceMatcher = VOICE_PROFILE_PATTERN.matcher(base);
        String voice = voiceMatcher.find() ? voiceMatcher.group(1).trim() : DEFAULT_SPEECH_VOICE;
        String scene = SPEECH_CLAUSE_PATTERN.matcher(base).replaceAll("$1")
                .replaceAll("\\s*([,.;])(\\s*[,.;])+", "$1")
                .replaceAll("^[\\s,.;]+", "")
                .replaceAll("[\\s,.;]+$", "");
        String line = narrationKo.trim().replaceAll("\\s+", " ").replace("\"", "'");
        String directive = sceneNo <= 1
                ? "An off-screen narrator (" + voice + ") speaks in Korean from the very first second: \""
                        + line + "\", while nobody on screen talks."
                : "One continuous shot with no cutaways or scene changes: from the very first second the student is on screen, "
                        + "faces the camera and speaks in Korean (" + voice + "): \"" + line + "\".";
        return scene.isEmpty() ? directive : directive + " " + scene;
    }

    /**
     * 1컷(오프닝)은 사람 없이 캠퍼스 전경만 보여 줍니다.
     * LLM이 쓴 "a student with a backpack …", "college students in casual clothes …" 같은 인물 묘사 구절을 빼고
     * 사람 금지 지시를 붙입니다(대사·괄호 안 목소리 설명이 든 구절은 건드리지 않음). 대사는 화면 밖 내레이션으로 나갑니다.
     */
    static String enforceOpeningCampusOnly(String prompt, int sceneNo) {
        if (sceneNo > 1 || prompt == null || prompt.isBlank()) {
            return prompt;
        }
        List<String> kept = new ArrayList<>();
        for (String segment : splitPromptClauses(prompt)) {
            String s = segment.trim();
            if (s.isEmpty()) {
                continue;
            }
            boolean hasQuoteOrParen = s.indexOf('"') >= 0 || s.indexOf('(') >= 0 || s.indexOf('“') >= 0;
            if (!hasQuoteOrParen && PERSON_WORD_PATTERN.matcher(s).find()) {
                continue;
            }
            kept.add(s);
        }
        String base = String.join(", ", kept).replaceAll("[\\s,.;]+$", "");
        return base.isEmpty() ? OPENING_CAMPUS_ONLY_GUARD : base + ", " + OPENING_CAMPUS_ONLY_GUARD;
    }

    /** 쉼표·마침표·세미콜론(+공백) 기준으로 나누되, 따옴표·괄호 안은 나누지 않습니다. */
    private static List<String> splitPromptClauses(String prompt) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQuote = false;
        int parenDepth = 0;
        for (int i = 0; i < prompt.length(); i++) {
            char ch = prompt.charAt(i);
            if (ch == '"' || ch == '“' || ch == '”') {
                inQuote = ch == '“' || (ch == '"' && !inQuote);
                if (ch == '”') {
                    inQuote = false;
                }
            } else if (!inQuote && ch == '(') {
                parenDepth++;
            } else if (!inQuote && ch == ')' && parenDepth > 0) {
                parenDepth--;
            }
            boolean separator = (ch == ',' || ch == '.' || ch == ';')
                    && !inQuote && parenDepth == 0
                    && (i + 1 >= prompt.length() || Character.isWhitespace(prompt.charAt(i + 1)));
            if (separator) {
                out.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(ch);
            }
        }
        out.add(cur.toString());
        return out;
    }

    static String buildKling4Prompt(
            String rawVisualPrompt,
            boolean hasRef1,
            boolean hasRef2,
            String refSceneTag,
            String refDescription
    ) {
        String p = rawVisualPrompt == null ? "" : rawVisualPrompt.trim();
        if (p.isBlank()) {
            p = "Cinematic shot of Chungnam State University campus in golden hour";
        }
        // 다른 대학인 "충남대(학교)"가 대사·간판에 그려지지 않도록 정식 이름으로 바로잡습니다(화면에서 고친 지시 포함).
        p = LiveScriptPlannerAdapter.normalizeSchoolName(p);
        String lower = p.toLowerCase(Locale.ROOT);
        String tag = refSceneTag == null ? "" : refSceneTag.trim().toUpperCase(Locale.ROOT);
        StringBuilder prefix = new StringBuilder();
        if (hasRef1 && !lower.contains("@ref_1")) {
            switch (tag) {
                case "CAMPUS_AERIAL" -> prefix.append(
                        "Using @ref_1 as exact visual reference for the Chungnam State University campus red-brick buildings, athletic field, and hillside architecture, ");
                case "CLASSROOM_LAB" -> prefix.append(
                        "Using @ref_1 as the authentic university classroom/computer lab environment, desks, and monitor layout with a smooth slow camera push-in zoom toward the speaking student (use shallow depth of field to softly blur background banners and screen text so no warped text appears, without copying bystanders' faces), ");
                case "CHARACTER" -> prefix.append(
                        "Preserving the exact protagonist's facial features, hairstyle, and university outfit from @ref_1, ");
                case "FACILITY" -> prefix.append(
                        "Using @ref_1 as authentic visual reference for the university facility interior and bright campus atmosphere, ");
                case "EVENT" -> prefix.append(
                        "Using @ref_1 as authentic visual reference for the university campus lecture/event atmosphere (softly blurring background banners so no text warps), ");
                default -> prefix.append(
                        "Using @ref_1 as visual reference for the authentic campus environment/subject, ");
            }
        }
        StringBuilder suffix = new StringBuilder();
        if (hasRef2 && !lower.contains("@ref_2")) {
            boolean explicitOutfitChange = lower.contains("varsity jacket")
                    || lower.contains("hoodie")
                    || lower.contains("blazer")
                    || lower.contains("cardigan")
                    || lower.contains("sweater")
                    || lower.contains("outfit")
                    || lower.contains("clothing")
                    || lower.contains("wearing a ")
                    || lower.contains("changed into")
                    || lower.contains("switch to");
            if (explicitOutfitChange) {
                suffix.append(", preserving the exact protagonist's facial features and hairstyle from @ref_2 while following the scene's specified outfit");
            } else {
                suffix.append(", preserving the exact protagonist's facial features, hairstyle, and university outfit consistently from @ref_2");
            }
        }
        // Kling 4.0은 별도 negative_prompt 필드가 없으므로 필수 금지 항목이 누락된 경우 본문에 자연스럽게 보강
        if (!lower.contains("no high school uniforms") && !lower.contains("no school uniforms")) {
            suffix.append(", no high school uniforms");
        }
        if (!lower.contains("no text")) {
            suffix.append(", no text on screen");
        }
        if (!lower.contains("watermark")) {
            suffix.append(", no logos, no watermark");
        }
        // Kling 4.0은 기본으로 배경음악을 넣을 수 있고 끄는 스위치가 없어(프롬프트 지시만 가능),
        // 빠지면 컷마다 서로 다른 음악이 생성되어 합친 영상에서 노래가 계속 바뀝니다. BGM은 FFmpeg에서 한 곡으로 깝니다.
        if (!lower.contains("no background music") && !lower.contains("no music")) {
            suffix.append(", no background music");
        }
        if (!p.contains("\"충남도립대학교\"")) {
            suffix.append(", if the university name appears on any sign, banner or tent, write it exactly as \"충남도립대학교\" (Chungnam State University)");
        }
        String middle = p.replaceAll("[\\s.,]+$", "");
        // 단일 컷 / S06 부분 재생성도 Kling 4.0 2,500자 상한 이내(<= 2,400자)로 안전 클램핑 (v2.27)
        int maxMiddle = Math.max(80, MAX_KLING4_PROMPT_CHARS - prefix.length() - suffix.length());
        if (middle.length() > maxMiddle) {
            middle = middle.substring(0, maxMiddle).replaceAll("\\s+\\S*$", "").replaceAll("[\\s.,]+$", "").trim();
            long quoteCount = middle.chars().filter(ch -> ch == '"').count();
            if (quoteCount % 2 == 1) {
                middle = middle + "\"";
            }
        }
        return (prefix.toString() + middle + suffix.toString()).trim();
    }

    /**
     * Kling 참조 이미지 전처리 (raw Base64 반환, data:image/... 접두사 금지).
     * - 업로드 사진(photos/...)과 내장 충남도립대 공식 사진함(/samples/campus/*.jpg) 모두 실바이트 로드 지원 (v2.16).
     * - Kling 4.0 규격: `.jpg`/`.jpeg`/`.png`만 허용(`.webp` 불가), 30MB 이하, 가로·세로 300px 이상.
     * - JPEG/PNG는 무손실 그대로 인코딩하고, 기타 포맷(WebP 등)은 안전한 해상도 상한 내에서 PNG 변환을 시도하며, 규격 미달 시 T2V로 안전 폴백합니다.
     */
    private String prepareReferenceImageBase64(String refKeyOrSampleUrl, boolean enforceKling4ImageSpec) {
        if (refKeyOrSampleUrl == null || refKeyOrSampleUrl.isBlank()) {
            return null;
        }
        try {
            byte[] rawBytes;
            if (refKeyOrSampleUrl.trim().startsWith("/samples/campus/")) {
                rawBytes = storageService.readBuiltInSampleBytes(refKeyOrSampleUrl);
                if (rawBytes == null || rawBytes.length == 0) {
                    return null;
                }
            } else {
                if (!storageService.exists(refKeyOrSampleUrl)) {
                    return null;
                }
                Path photoPath = storageService.resolveManagedPath(refKeyOrSampleUrl);
                long fileSize = Files.size(photoPath);
                if (fileSize <= 0L || fileSize > MAX_REF_IMAGE_BYTES) {
                    log.warn("Ref photo {} exceeds Kling 30MB limit or is empty (bytes={}), falling back to T2V",
                            refKeyOrSampleUrl, fileSize);
                    return null;
                }
                rawBytes = Files.readAllBytes(photoPath);
            }
            if (rawBytes.length == 0 || rawBytes.length > MAX_REF_IMAGE_BYTES) {
                log.warn("Ref photo {} exceeds Kling 30MB limit or is empty (bytes={}), falling back to T2V",
                        refKeyOrSampleUrl, rawBytes.length);
                return null;
            }
            if (!enforceKling4ImageSpec) {
                return Base64.getEncoder().encodeToString(rawBytes);
            }
            boolean isJpegOrPng = isJpeg(rawBytes) || isPng(rawBytes);
            // QA11 P2-3: 픽셀 전체 디코딩(ImageIO.read) OOM 폭탄 방지를 위해 헤더 전용 ImageReader로 해상도만 먼저 측정
            int[] dims = readImageDimensionsSafe(rawBytes);
            if (dims != null && (dims[0] < MIN_REF_IMAGE_PX || dims[1] < MIN_REF_IMAGE_PX)) {
                log.warn("Ref photo {} is smaller than Kling 4.0 minimum 300px ({}x{}), falling back to T2V",
                        refKeyOrSampleUrl, dims[0], dims[1]);
                return null;
            }
            if (isJpegOrPng) {
                return Base64.getEncoder().encodeToString(rawBytes);
            }
            // WebP 등 비-JPEG/PNG 파일은 안전한 해상도 상한(<=8192px, <=33MP) 내에서만 PNG 변환해 OOM 방지
            if (dims != null && dims[0] <= 8192 && dims[1] <= 8192 && ((long) dims[0] * dims[1]) <= 33_554_432L) {
                BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(rawBytes));
                if (decoded != null) {
                    ByteArrayOutputStream pngOut = new ByteArrayOutputStream();
                    if (ImageIO.write(decoded, "png", pngOut)) {
                        byte[] pngBytes = pngOut.toByteArray();
                        if (pngBytes.length <= MAX_REF_IMAGE_BYTES) {
                            log.info("Converted non-JPEG/PNG ref photo {} to PNG ({} bytes) for Kling 4.0",
                                    refKeyOrSampleUrl, pngBytes.length);
                            return Base64.getEncoder().encodeToString(pngBytes);
                        }
                    }
                }
            }
            log.warn("Ref photo {} is not JPEG/PNG (e.g. WebP) or exceeds safe transcode bounds, falling back to T2V",
                    refKeyOrSampleUrl);
            return null;
        } catch (Exception e) {
            log.warn("Failed to prepare ref photo {} for Kling, falling back to T2V: {}",
                    refKeyOrSampleUrl, e.getMessage());
            return null;
        }
    }

    /** 픽셀 버퍼를 할당하지 않고 이미지 헤더에서만 가로·세로(px)를 안전하게 읽습니다. */
    private static int[] readImageDimensionsSafe(byte[] rawBytes) {
        try (javax.imageio.stream.ImageInputStream iis =
                ImageIO.createImageInputStream(new ByteArrayInputStream(rawBytes))) {
            if (iis == null) {
                return null;
            }
            java.util.Iterator<javax.imageio.ImageReader> readers = ImageIO.getImageReaders(iis);
            if (!readers.hasNext()) {
                return null;
            }
            javax.imageio.ImageReader reader = readers.next();
            try {
                reader.setInput(iis, true, true);
                int w = reader.getWidth(0);
                int h = reader.getHeight(0);
                return (w > 0 && h > 0) ? new int[] { w, h } : null;
            } finally {
                reader.dispose();
            }
        } catch (Exception ignored) {
            return null;
        }
    }

    private static boolean isJpeg(byte[] b) {
        return b.length >= 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF;
    }

    private static boolean isPng(byte[] b) {
        return b.length >= 8
                && (b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G'
                && (b[4] & 0xFF) == 0x0D && (b[5] & 0xFF) == 0x0A
                && (b[6] & 0xFF) == 0x1A && (b[7] & 0xFF) == 0x0A;
    }

    private static int clampDurationSec(int requestedSec, boolean pathBased, boolean isFlash) {
        if (!pathBased) {
            return Math.max(5, requestedSec);
        }
        int maxSec = isFlash ? 20 : 30;
        return Math.max(3, Math.min(maxSec, requestedSec));
    }

    private String submitTask(URI submitUri, String authHeader, Map<String, Object> payload, boolean pathBased) {
        long baseBackoffMs = Math.max(10L, Math.min(3000L, aiProperties.getKling().getPollIntervalMs()));
        try {
            String bodyJson = objectMapper.writeValueAsString(payload);
            for (int attempt = 1; attempt <= MAX_SUBMIT_CONCURRENCY_RETRIES; attempt++) {
                HttpRequest req = HttpRequest.newBuilder(submitUri)
                        .timeout(Duration.ofSeconds(Math.max(10, aiProperties.getKling().getTimeoutSeconds())))
                        .header("Content-Type", "application/json")
                        .header("Authorization", authHeader)
                        .POST(HttpRequest.BodyPublishers.ofString(bodyJson, StandardCharsets.UTF_8))
                        .build();

                BoundedHttpReader.BoundedResponse resp = BoundedHttpReader.sendBytes(httpClient, req, MAX_JSON_BYTES);
                String bodyStr = resp.bodyAsString();
                JsonNode root = parseJsonQuietly(bodyStr);
                int klingCode = root != null && root.has("code") ? root.path("code").asInt(0) : 0;
                String klingMsg = root != null ? root.path("message").asText("").trim() : "";

                // 동시 생성 한도(5건, code=1303/1302 또는 HTTP 429) 초과 시 짧은 백오프 재시도
                boolean concurrencyHit = resp.statusCode() == 429 || klingCode == 1303 || klingCode == 1302;
                if (concurrencyHit && attempt < MAX_SUBMIT_CONCURRENCY_RETRIES) {
                    log.warn("Kling submit hit rate/concurrency limit (http={}, code={}, attempt={}/{}), backing off",
                            resp.statusCode(), klingCode, attempt, MAX_SUBMIT_CONCURRENCY_RETRIES);
                    Thread.sleep(baseBackoffMs * attempt);
                    continue;
                }

                if (resp.statusCode() < 200 || resp.statusCode() >= 300 || (klingCode != 0)) {
                    String previewBody = bodyStr == null ? "" : (bodyStr.length() > 400 ? bodyStr.substring(0, 400) : bodyStr);
                    log.warn("Kling submit error uri={} http={} code={} msg={} body={}",
                            submitUri.getPath(), resp.statusCode(), klingCode, klingMsg, previewBody);
                    throw new IllegalStateException(formatKlingError(
                            "Kling 작업 제출 실패", resp.statusCode(), klingCode, klingMsg));
                }
                if (root == null) {
                    throw new IllegalStateException("Kling 작업 제출 응답을 JSON으로 파싱할 수 없습니다.");
                }

                // Kling 4.0은 data.id 반환, 레거시 /v1/은 data.task_id 반환
                String taskId = firstNonBlank(
                        root.path("data").path("id").asText(""),
                        root.path("data").path("task_id").asText(""),
                        root.path("task_id").asText(""),
                        root.path("request_id").asText("")
                );
                if (taskId == null) {
                    throw new IllegalStateException("Kling 응답에 task_id(id)가 없습니다.");
                }
                return taskId;
            }
            throw new IllegalStateException("Kling 동시 생성 한도 초과로 작업 제출에 실패했습니다. 잠시 후 다시 시도해 주세요.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Kling 작업 제출이 중단되었습니다.", e);
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Kling task submit exception (pathBased={}): {}", pathBased, e.getMessage());
            throw new IllegalStateException("Kling API 호출 중 오류가 발생했습니다.", e);
        }
    }

    private static String buildPollUrl(String baseUrl, String submitPath, String taskId, boolean pathBased) {
        String encodedTaskId = URLEncoder.encode(taskId, StandardCharsets.UTF_8);
        return pathBased
                ? baseUrl + "/tasks?task_ids=" + encodedTaskId
                : baseUrl + submitPath + "/" + encodedTaskId;
    }

    /**
     * @param resuming 이전 시도에서 저장해 둔 작업을 이어받는 중이면 true.
     *                 이때 작업이 없거나(404·빈 목록) Kling에서 실패로 끝난 경우에만
     *                 {@link KlingTaskNotReusableException}을 던져 새 작업 제출로 넘어가게 합니다.
     *                 네트워크 오류·대기 시간 초과처럼 결과를 알 수 없는 경우는 새로 제출하지 않도록 일반 예외로 남깁니다.
     */
    private PollResult pollUntilDone(
            String statusUrl, String taskId, boolean pathBased, boolean resuming, CutTaskTracker tracker) {
        long intervalMs = Math.max(10L, aiProperties.getKling().getPollIntervalMs());
        int maxAttempts = Math.max(1, aiProperties.getKling().getMaxPollAttempts());
        URI statusUri = parseUriSafe(statusUrl, "Kling 상태 조회 URL");
        int consecutiveTransientErrors = 0;
        long lastHeartbeatMs = System.currentTimeMillis();

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            if (Thread.currentThread().isInterrupted()) {
                throw new IllegalStateException("Kling 폴링이 취소/중단되었습니다. (taskId=" + taskId + ")");
            }
            long nowMs = System.currentTimeMillis();
            if (tracker != null && nowMs - lastHeartbeatMs >= 60_000L) {
                try {
                    tracker.onPollHeartbeat();
                    lastHeartbeatMs = nowMs;
                } catch (Exception ignored) {
                }
            }
            try {
                // 30분 이상 장기 렌더링 시 만료를 방지하기 위해 폴링마다 최신 인증 헤더 발급 (QA10 P2-6)
                String freshAuth = resolveAuthHeader(pathBased);
                HttpRequest req = HttpRequest.newBuilder(statusUri)
                        .timeout(Duration.ofSeconds(Math.max(10, aiProperties.getKling().getTimeoutSeconds())))
                        .header("Authorization", freshAuth)
                        .GET()
                        .build();
                BoundedHttpReader.BoundedResponse resp = BoundedHttpReader.sendBytes(httpClient, req, MAX_JSON_BYTES);
                if (resp.statusCode() == 429 || resp.statusCode() >= 500) {
                    consecutiveTransientErrors++;
                    if (consecutiveTransientErrors > MAX_CONSECUTIVE_POLL_ERRORS) {
                        throw new IllegalStateException("Kling 상태 조회 일시 오류 반복 (HTTP " + resp.statusCode() + ")");
                    }
                    if (attempt < maxAttempts) {
                        Thread.sleep(intervalMs);
                    }
                    continue;
                }
                if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                    JsonNode errNode = parseJsonQuietly(resp.bodyAsString());
                    int code = errNode != null ? errNode.path("code").asInt(0) : 0;
                    String msg = errNode != null ? errNode.path("message").asText("") : "";
                    if (resuming && (resp.statusCode() == 400 || resp.statusCode() == 404 || resp.statusCode() == 410)) {
                        throw new KlingTaskNotReusableException("저장된 Kling 작업을 이어받을 수 없습니다. (HTTP " + resp.statusCode() + ", taskId=" + taskId + ")");
                    }
                    throw new IllegalStateException(formatKlingError("Kling 상태 조회 실패", resp.statusCode(), code, msg));
                }
                JsonNode root = objectMapper.readTree(resp.bodyAsString());
                int topCode = root.has("code") ? root.path("code").asInt(0) : 0;
                if (topCode == 1302 || topCode == 1303) {
                    consecutiveTransientErrors++;
                    log.warn("Transient Kling polling rate limit (code={}) for task {} (count={})",
                            topCode, taskId, consecutiveTransientErrors);
                    if (consecutiveTransientErrors > MAX_CONSECUTIVE_POLL_ERRORS) {
                        throw new IllegalStateException(formatKlingError(
                                "Kling 상태 조회 요청 한도 초과", resp.statusCode(), topCode, root.path("message").asText("")));
                    }
                    if (attempt < maxAttempts) {
                        Thread.sleep(intervalMs);
                    }
                    continue;
                }
                if (topCode != 0) {
                    // 허용 목록(명시적 작업 없음·만료 코드 1200~1203)일 때만 새 작업 제출 허용 — 미확인 오류 코드로 인한 이중 과금 차단 (QA14 P1-1)
                    if (resuming && (topCode == 1200 || topCode == 1201 || topCode == 1202 || topCode == 1203)) {
                        throw new KlingTaskNotReusableException("저장된 Kling 작업이 만료되었거나 존재하지 않습니다.(code=" + topCode + ", taskId=" + taskId + ")");
                    }
                    throw new IllegalStateException(formatKlingError(
                            "Kling 상태 조회 실패", resp.statusCode(), topCode, root.path("message").asText("")));
                }
                consecutiveTransientErrors = 0;

                // Kling 4.0 `GET /tasks?task_ids=...`는 data 배열 반환, 레거시 `/v1/`은 data 단일 객체 반환
                JsonNode dataNode = root.path("data");
                if (resuming && dataNode.isArray() && !containsTask(dataNode, taskId)) {
                    throw new KlingTaskNotReusableException("저장된 Kling 작업이 조회되지 않습니다. (taskId=" + taskId + ")");
                }
                JsonNode taskNode = dataNode.isArray()
                        ? findMatchingTaskNode(dataNode, taskId)
                        : dataNode;

                String status = firstNonBlank(
                        taskNode.path("status").asText(""),
                        taskNode.path("task_status").asText(""),
                        root.path("status").asText("")
                );
                String normalized = status == null ? "" : status.trim().toLowerCase(Locale.ROOT);
                if ("succeed".equals(normalized) || "succeeded".equals(normalized) || "completed".equals(normalized)) {
                    String videoUrl = extractVideoOutputUrl(taskNode, root);
                    if (videoUrl == null) {
                        throw new IllegalStateException("Kling 완료 응답에 영상 URL이 없습니다. (taskId=" + taskId + ")");
                    }
                    BillingInfo billing = parseBillingInfo(taskNode.path("billing"));
                    return new PollResult(videoUrl, billing.costUsd(), billing.summary());
                }
                if ("failed".equals(normalized) || "error".equals(normalized) || "canceled".equals(normalized)) {
                    String msg = sanitizeExternalMsg(firstNonBlank(
                            taskNode.path("message").asText(""),
                            taskNode.path("task_status_msg").asText(""),
                            root.path("message").asText(""),
                            "원인 미상"
                    ));
                    String failMessage = "Kling 영상 생성 실패 (" + msg + ", taskId=" + taskId + ")";
                    if (resuming) {
                        // 실패로 끝난 작업은 결과가 없으므로 새로 제출해야 합니다.
                        throw new KlingTaskNotReusableException(failMessage);
                    }
                    throw new IllegalStateException(failMessage);
                }
                if (attempt < maxAttempts) {
                    Thread.sleep(intervalMs);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Kling 폴링 대기 중 중단되었습니다. (taskId=" + taskId + ")", e);
            } catch (IOException | tools.jackson.core.JacksonException e) {
                consecutiveTransientErrors++;
                log.warn("Transient IO/JSON error polling Kling task {} (count={}): {}",
                        taskId, consecutiveTransientErrors, e.getMessage());
                if (consecutiveTransientErrors > MAX_CONSECUTIVE_POLL_ERRORS) {
                    throw new IllegalStateException("Kling 상태 조회 네트워크/응답 오류가 반복되었습니다.", e);
                }
                try {
                    if (attempt < maxAttempts) {
                        Thread.sleep(intervalMs);
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Kling 폴링 대기 중 중단되었습니다. (taskId=" + taskId + ")", ie);
                }
            } catch (IllegalStateException e) {
                throw e;
            } catch (Exception e) {
                log.warn("Unexpected error polling Kling task {}: {}", taskId, e.getMessage());
                throw new IllegalStateException("Kling 상태 조회 중 오류가 발생했습니다.", e);
            }
        }
        throw new IllegalStateException("Kling 영상 생성 대기 시간을 초과했습니다. (taskId=" + taskId + ")");
    }

    private static boolean containsTask(JsonNode dataArray, String taskId) {
        if (taskId == null) {
            return false;
        }
        for (JsonNode item : dataArray) {
            if (taskId.equals(item.path("id").asText("")) || taskId.equals(item.path("task_id").asText(""))) {
                return true;
            }
        }
        return false;
    }

    private static JsonNode findMatchingTaskNode(JsonNode dataArray, String taskId) {
        if (!dataArray.isArray() || dataArray.isEmpty()) {
            return dataArray;
        }
        for (JsonNode item : dataArray) {
            if (taskId != null && (taskId.equals(item.path("id").asText("")) || taskId.equals(item.path("task_id").asText("")))) {
                return item;
            }
        }
        return dataArray.path(0);
    }

    private static String extractVideoOutputUrl(JsonNode taskNode, JsonNode root) {
        // 1) Kling 4.0 공식 응답: data[0].outputs[] 중 type == "video" 의 url
        JsonNode outputs = taskNode.path("outputs");
        if (outputs.isArray()) {
            for (JsonNode out : outputs) {
                if ("video".equalsIgnoreCase(out.path("type").asText(""))) {
                    String u = out.path("url").asText("").trim();
                    if (!u.isBlank()) {
                        return u;
                    }
                }
            }
            if (!outputs.isEmpty()) {
                String u = outputs.path(0).path("url").asText("").trim();
                if (!u.isBlank()) {
                    return u;
                }
            }
        }
        // 2) 레거시 /v1/ 및 일반 폴백 경로
        return firstNonBlank(
                taskNode.path("task_result").path("videos").path(0).path("url").asText(""),
                taskNode.path("video_url").asText(""),
                root.path("data").path("task_result").path("videos").path(0).path("url").asText(""),
                root.path("data").path("video_url").asText(""),
                root.path("video").path("url").asText(""),
                root.path("video_url").asText("")
        );
    }

    /** Kling 4.0 `GET /tasks` 응답의 `billing[]` 배열에서 실제 소모 유닛 또는 USD 금액을 추출합니다. */
    private static BillingInfo parseBillingInfo(JsonNode billingArray) {
        if (billingArray == null || !billingArray.isArray() || billingArray.isEmpty()) {
            return new BillingInfo(null, null);
        }
        BigDecimal totalUsd = BigDecimal.ZERO;
        BigDecimal totalUnits = BigDecimal.ZERO;
        boolean hasParsed = false;
        for (JsonNode entry : billingArray) {
            String chargeType = entry.path("charge_type").asText("").trim().toLowerCase(Locale.ROOT);
            String amountRaw = entry.path("amount").asText("").trim();
            if (amountRaw.isBlank()) {
                continue;
            }
            try {
                BigDecimal amt = new BigDecimal(amountRaw);
                if (amt.compareTo(BigDecimal.ZERO) < 0) {
                    continue;
                }
                if ("unit".equals(chargeType)) {
                    totalUnits = totalUnits.add(amt);
                    totalUsd = totalUsd.add(amt.multiply(FLAGSHIP_TRIAL_UNIT_USD));
                    hasParsed = true;
                } else if ("cash".equals(chargeType) && "USD".equalsIgnoreCase(entry.path("currency").asText(""))) {
                    totalUsd = totalUsd.add(amt);
                    hasParsed = true;
                }
            } catch (NumberFormatException ignored) {
                // 비숫자 포맷은 무시하고 기본 단가 폴백
            }
        }
        if (!hasParsed) {
            return new BillingInfo(null, null);
        }
        String summary = totalUnits.compareTo(BigDecimal.ZERO) > 0
                ? "units=" + totalUnits.stripTrailingZeros().toPlainString()
                : "billed=$" + totalUsd.setScale(4, RoundingMode.HALF_UP);
        return new BillingInfo(totalUsd.setScale(4, RoundingMode.HALF_UP), summary);
    }

    private static String formatKlingError(String prefix, int httpStatus, int klingCode, String klingMsg) {
        String detail = switch (klingCode) {
            case 1000, 1001, 1002, 1003, 1004 ->
                    "Kling API 인증에 실패했습니다. 신규 API Key(KLING_API_KEY)를 확인해 주세요.";
            case 1102 ->
                    "Kling API 리소스 패키지(유닛)가 소진되었거나 만료되었습니다.";
            case 1103 ->
                    "현재 계정의 리소스 패키지에서 지원하지 않는 모델입니다. (Trial 패키지는 kling-4.0 / kling-4.0-flash 전용)";
            case 1300, 1301 ->
                    "Kling 콘텐츠 안전 정책에 의해 프롬프트 또는 참조 이미지가 차단되었습니다.";
            case 1302, 1303 ->
                    "Kling 동시 생성 한도(5건)를 초과했습니다. 잠시 후 다시 시도해 주세요.";
            case 1305 ->
                    "현재 서버 공인 IP가 Kling API Key 허용 목록(IP Allowlist)에 등록되어 있지 않습니다.";
            default -> "";
        };
        if (!detail.isBlank()) {
            return prefix + ": " + detail + " (HTTP " + httpStatus + ", code=" + klingCode + ")";
        }
        if (klingMsg != null && !klingMsg.isBlank()) {
            return prefix + " (HTTP " + httpStatus + (klingCode != 0 ? ", code=" + klingCode : "")
                    + ": " + sanitizeExternalMsg(klingMsg) + ")";
        }
        return prefix + " (HTTP " + httpStatus + (klingCode != 0 ? ", code=" + klingCode : "") + ")";
    }

    private static String sanitizeExternalMsg(String raw) {
        if (raw == null || raw.isBlank()) {
            return "원인 미상";
        }
        String cleaned = raw.replace('\u0000', ' ')
                .replaceAll("[\\p{Cntrl}]+", " ")
                .replaceAll("\\s+", " ")
                .trim();
        if (cleaned.length() > 200) {
            cleaned = cleaned.substring(0, 200).trim() + "…";
        }
        return cleaned.isEmpty() ? "원인 미상" : cleaned;
    }

    private JsonNode parseJsonQuietly(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readTree(raw);
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * 외부 MP4를 힙에 전체 적재하지 않고 임시 파일로 직접 스트리밍 저장합니다 (QA13 P2-13 OOM 방어 + SSRF 방어).
     */
    void downloadVideoToStorage(String videoUrl, String clipKey) {
        URI currentUri = parseUriSafe(videoUrl, "영상 다운로드 URL");
        Path target = storageService.resolveManagedPath(clipKey);
        Path tmp = null;
        try {
            Files.createDirectories(target.getParent());
            tmp = Files.createTempFile(target.getParent(), "kling-dl-", ".tmp");
            for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
                validateDownloadUri(currentUri);
                HttpRequest req = HttpRequest.newBuilder(currentUri)
                        .timeout(Duration.ofSeconds(Math.max(15, aiProperties.getKling().getTimeoutSeconds())))
                        .GET()
                        .build();
                BoundedHttpReader.BoundedFileResponse resp =
                        BoundedHttpReader.sendToFile(httpClient, req, tmp, MAX_DOWNLOAD_BYTES);
                int status = resp.statusCode();
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    if (hop >= MAX_REDIRECTS) {
                        throw new IllegalStateException("영상 다운로드 리다이렉트 횟수 상한(3회)을 초과했습니다.");
                    }
                    String location = resp.headers().firstValue("Location").orElse("");
                    if (location.isBlank()) {
                        throw new IllegalStateException("영상 다운로드 리다이렉트 대상이 비어 있습니다.");
                    }
                    currentUri = currentUri.resolve(location.trim());
                    continue;
                }
                if (status < 200 || status >= 300) {
                    throw new IllegalStateException("생성 영상 다운로드 실패 (HTTP " + status + ")");
                }
                if (resp.bytesWritten() < 12) {
                    throw new IllegalStateException("다운로드된 생성 영상이 비어 있거나 비정상적으로 작습니다.");
                }
                String ct = resp.headers().firstValue("Content-Type").orElse("").toLowerCase(Locale.ROOT);
                if (ct.contains("text/html") || ct.contains("application/json") || ct.contains("text/plain")) {
                    throw new IllegalStateException("생성 영상 대신 비정상 응답(" + ct + ")이 반환되었습니다.");
                }
                if (!hasValidVideoContainerMagic(tmp)) {
                    throw new IllegalStateException("다운로드된 파일이 유효한 MP4/WebM 영상 형식이 아닙니다.");
                }
                Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                tmp = null;
                return;
            }
            throw new IllegalStateException("영상 다운로드 리다이렉트 처리에 실패했습니다.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("영상 다운로드가 중단되었습니다.", e);
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Video download error: {}", e.getMessage());
            throw new IllegalStateException("영상 다운로드 중 오류가 발생했습니다.", e);
        } finally {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (Exception ignored) {
                }
            }
        }
    }

    /**
     * 외부 MP4 다운로드 (QA10 P0-1 SSRF 방어 + P1-1 스트리밍 100MB 상한).
     * - Redirect.NEVER 상태에서 최대 3홉까지 수동 리다이렉트하며 매 홉 호스트/DNS IP를 재검증합니다.
     */
    byte[] downloadVideoBytes(String videoUrl) {
        URI currentUri = parseUriSafe(videoUrl, "영상 다운로드 URL");
        try {
            for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
                validateDownloadUri(currentUri);
                HttpRequest req = HttpRequest.newBuilder(currentUri)
                        .timeout(Duration.ofSeconds(Math.max(15, aiProperties.getKling().getTimeoutSeconds())))
                        .GET()
                        .build();
                BoundedHttpReader.BoundedResponse resp = BoundedHttpReader.sendBytes(httpClient, req, MAX_DOWNLOAD_BYTES);
                int status = resp.statusCode();
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    if (hop >= MAX_REDIRECTS) {
                        throw new IllegalStateException("영상 다운로드 리다이렉트 횟수 상한(3회)을 초과했습니다.");
                    }
                    String location = resp.headers().firstValue("Location").orElse("");
                    if (location.isBlank()) {
                        throw new IllegalStateException("영상 다운로드 리다이렉트 대상이 비어 있습니다.");
                    }
                    currentUri = currentUri.resolve(location.trim());
                    continue;
                }
                if (status < 200 || status >= 300) {
                    throw new IllegalStateException("생성 영상 다운로드 실패 (HTTP " + status + ")");
                }
                byte[] bytes = resp.body();
                if (bytes == null || bytes.length == 0) {
                    throw new IllegalStateException("다운로드된 생성 영상이 비어 있습니다.");
                }
                return bytes;
            }
            throw new IllegalStateException("영상 다운로드 리다이렉트 처리에 실패했습니다.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("영상 다운로드가 중단되었습니다.", e);
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Video download error: {}", e.getMessage());
            throw new IllegalStateException("영상 다운로드 중 오류가 발생했습니다.", e);
        }
    }

    void validateDownloadUri(URI uri) {
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IllegalStateException("허용되지 않은 영상 다운로드 URL 스킴입니다.");
        }
        if (uri.getUserInfo() != null) {
            throw new IllegalStateException("자격 증명이 포함된 다운로드 URL은 허용되지 않습니다.");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalStateException("유효하지 않은 영상 다운로드 호스트입니다.");
        }
        if (aiProperties.getKling().isAllowPrivateDownloadUrls()) {
            return;
        }
        if (!"https".equals(scheme)) {
            throw new IllegalStateException("보안 정책상 외부 영상 다운로드는 HTTPS만 허용됩니다.");
        }
        try {
            InetAddress[] resolved = InetAddress.getAllByName(host);
            if (resolved.length == 0) {
                throw new IllegalStateException("다운로드 호스트의 DNS 해석 결과가 비어 있습니다.");
            }
            for (InetAddress addr : resolved) {
                if (isBlockedPrivateAddress(addr)) {
                    throw new IllegalStateException("보안 정책상 내부망/사설 IP 주소에서는 영상을 다운로드할 수 없습니다.");
                }
            }
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("다운로드 호스트 DNS 확인에 실패했습니다.", e);
        }
    }

    public static boolean isBlockedPrivateAddress(InetAddress addr) {
        if (addr == null
                || addr.isAnyLocalAddress()
                || addr.isLoopbackAddress()
                || addr.isLinkLocalAddress()
                || addr.isSiteLocalAddress()
                || addr.isMulticastAddress()) {
            return true;
        }
        byte[] raw = addr.getAddress();
        if (addr instanceof Inet4Address && raw.length == 4) {
            return isBlockedIpv4Bytes(raw);
        }
        if (addr instanceof Inet6Address && raw.length == 16) {
            int b0 = raw[0] & 0xFF;
            int b1 = raw[1] & 0xFF;
            int b2 = raw[2] & 0xFF;
            int b3 = raw[3] & 0xFF;
            // IPv6 Unique Local Address (fc00::/7)
            if ((b0 & 0xFE) == 0xFC) {
                return true;
            }
            // Discard-Only (100::/64)
            if (b0 == 0x01 && b1 == 0x00 && b2 == 0x00 && b3 == 0x00
                    && raw[4] == 0 && raw[5] == 0 && raw[6] == 0 && raw[7] == 0) {
                return true;
            }
            // Teredo (2001:0000::/32) & Documentation (2001:0db8::/32)
            if (b0 == 0x20 && b1 == 0x01 && ((b2 == 0x00 && b3 == 0x00) || (b2 == 0x0D && b3 == 0xB8))) {
                return true;
            }
            // 6to4 (2002::/16) — 내장 IPv4는 바이트 2..5
            if (b0 == 0x20 && b1 == 0x02) {
                return isBlockedIpv4Bytes(new byte[] { raw[2], raw[3], raw[4], raw[5] });
            }
            // NAT64 Well-Known (64:ff9b::/96) 및 Local-Use (64:ff9b:1::/48)
            if (b0 == 0x00 && b1 == 0x64 && b2 == 0xFF && b3 == 0x9B) {
                if ((raw[4] == 0 && raw[5] == 0 && raw[6] == 0 && raw[7] == 0
                        && raw[8] == 0 && raw[9] == 0 && raw[10] == 0 && raw[11] == 0)
                        || (raw[4] == 0 && raw[5] == 1)) {
                    return true;
                }
            }
            // IPv4-compatible (::/96), IPv4-mapped (::ffff:0:0/96), IPv4-translated (::ffff:0:0:0/96)
            boolean first8Zero = true;
            for (int i = 0; i < 8; i++) {
                if (raw[i] != 0) {
                    first8Zero = false;
                    break;
                }
            }
            if (first8Zero) {
                boolean compat = raw[8] == 0 && raw[9] == 0 && raw[10] == 0 && raw[11] == 0;
                boolean mapped = raw[8] == 0 && raw[9] == 0 && (raw[10] & 0xFF) == 0xFF && (raw[11] & 0xFF) == 0xFF;
                boolean translated = (raw[8] & 0xFF) == 0xFF && (raw[9] & 0xFF) == 0xFF && raw[10] == 0 && raw[11] == 0;
                if (compat || mapped || translated) {
                    return isBlockedIpv4Bytes(new byte[] { raw[12], raw[13], raw[14], raw[15] });
                }
            }
        }
        return false;
    }

    private static boolean hasValidVideoContainerMagic(Path file) {
        try (var in = Files.newInputStream(file)) {
            byte[] head = in.readNBytes(12);
            if (head.length < 8) {
                return false;
            }
            // ISO-BMFF MP4/MOV ('ftyp' at offset 4..7)
            if (head[4] == 'f' && head[5] == 't' && head[6] == 'y' && head[7] == 'p') {
                return true;
            }
            // WebM/Matroska EBML header (1A 45 DF A3)
            if ((head[0] & 0xFF) == 0x1A && (head[1] & 0xFF) == 0x45
                    && (head[2] & 0xFF) == 0xDF && (head[3] & 0xFF) == 0xA3) {
                return true;
            }
            return false;
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean isBlockedIpv4Bytes(byte[] b) {
        int b0 = b[0] & 0xFF;
        int b1 = b[1] & 0xFF;
        // 0.0.0.0/8, 10.0.0.0/8, 127.0.0.0/8
        if (b0 == 0 || b0 == 10 || b0 == 127) {
            return true;
        }
        // 100.64.0.0/10 (CGNAT)
        if (b0 == 100 && (b1 & 0xC0) == 64) {
            return true;
        }
        // 169.254.0.0/16 (Link-local / Cloud Metadata)
        if (b0 == 169 && b1 == 254) {
            return true;
        }
        // 172.16.0.0/12
        if (b0 == 172 && b1 >= 16 && b1 <= 31) {
            return true;
        }
        // 192.168.0.0/16
        if (b0 == 192 && b1 == 168) {
            return true;
        }
        // 198.18.0.0/15 (Benchmark), 224.0.0.0/4 (Multicast), 240.0.0.0/4 (Reserved)
        if ((b0 == 198 && (b1 == 18 || b1 == 19)) || b0 >= 224) {
            return true;
        }
        return false;
    }

    private static URI parseUriSafe(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalStateException(label + "이(가) 비어 있습니다.");
        }
        try {
            return URI.create(raw.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(label + " 형식이 올바르지 않습니다.");
        }
    }

    String resolveAuthHeader() {
        return resolveAuthHeader(AiPipelineProperties.KlingProperties.isPathBasedModel(
                aiProperties.getKling().getModel()));
    }

    String resolveAuthHeader(boolean pathBased) {
        String apiKey = aiProperties.getKling().getApiKey();
        if (pathBased) {
            if (apiKey != null && !apiKey.isBlank()) {
                return "Bearer " + apiKey.trim();
            }
            throw new IllegalStateException(
                    "Kling 4.0 / 4.0 Flash API는 신규 API Key(KLING_API_KEY)가 필요합니다. "
                            + "(구 Access Key / Secret Key는 레거시 /v1/ 경로 전용)");
        }
        String accessKey = aiProperties.getKling().getAccessKey();
        String secretKey = aiProperties.getKling().getSecretKey();
        if (accessKey != null && !accessKey.isBlank() && secretKey != null && !secretKey.isBlank()) {
            return "Bearer " + signKlingJwt(accessKey.trim(), secretKey.trim());
        }
        if (apiKey != null && !apiKey.isBlank()) {
            return "Bearer " + apiKey.trim();
        }
        throw new IllegalStateException(
                "live 모드에서는 KLING_API_KEY 또는 KLING_ACCESS_KEY/KLING_SECRET_KEY 설정이 필요합니다.");
    }

    /** Kling 레거시 `/v1/` 공식 API 표준 HS256 JWT 발급 (30분 유효, 30초 클럭 스큐 허용, ObjectMapper JSON 직렬화) */
    String signKlingJwt(String accessKey, String secretKey) {
        try {
            long now = Instant.now().getEpochSecond();
            Map<String, Object> header = Map.of("alg", "HS256", "typ", "JWT");
            Map<String, Object> claims = new LinkedHashMap<>();
            claims.put("iss", accessKey);
            claims.put("exp", now + 1800);
            claims.put("nbf", now - 30);

            String headerJson = objectMapper.writeValueAsString(header);
            String payloadJson = objectMapper.writeValueAsString(claims);
            Base64.Encoder urlEnc = Base64.getUrlEncoder().withoutPadding();
            String signingInput = urlEnc.encodeToString(headerJson.getBytes(StandardCharsets.UTF_8))
                    + "." + urlEnc.encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8));
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secretKey.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            String sig = urlEnc.encodeToString(mac.doFinal(signingInput.getBytes(StandardCharsets.UTF_8)));
            return signingInput + "." + sig;
        } catch (Exception e) {
            throw new IllegalStateException("Kling JWT 서명에 실패했습니다.", e);
        }
    }

    private static String extractOriginalFileName(String videoDownloadUrl) {
        if (videoDownloadUrl == null || videoDownloadUrl.isBlank()) {
            return null;
        }
        try {
            String path = URI.create(videoDownloadUrl.trim()).getPath();
            if (path == null || path.isBlank()) {
                return null;
            }
            int slash = path.lastIndexOf('/');
            String base = slash >= 0 ? path.substring(slash + 1) : path;
            String cleaned = base.replaceAll("[^A-Za-z0-9._-]", "");
            return cleaned.isBlank() ? null : (cleaned.length() > 80 ? cleaned.substring(0, 80) : cleaned);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String firstNonBlank(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isBlank()) {
                return c.trim();
            }
        }
        return null;
    }

    private record PollResult(String videoUrl, BigDecimal actualCostUsd, String billingSummary) {}

    /** 이어받으려던 작업이 없거나 실패로 끝나 새로 제출해야 할 때만 쓰는 예외 */
    static final class KlingTaskNotReusableException extends IllegalStateException {
        KlingTaskNotReusableException(String message) {
            super(message);
        }
    }

    private record BillingInfo(BigDecimal costUsd, String summary) {}
}
