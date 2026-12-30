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
 * 실외부 Kling 영상 생성·네이티브 음성 비동기 어댑터 ({@code app.ai.mode=live}, v2.15~v2.27).
 *
 * <p>영상 제작 파이프라인 <b>STEP 3(영상 생성)</b>의 운영 구현체로, {@link VideoGeneratorAdapter}를 구현해
 * <b>개별 컷 생성({@link #generateCut})</b>과 <b>10~30초 연속 멀티샷 생성({@link #generateContinuous})</b>을 모두 담당합니다.
 *
 * <h3>지원 프로토콜</h3>
 * <ul>
 *   <li><b>Kling 4.0 / Kling 4.0 Flash (경로 기반 공식 API, Bearer {@code KLING_API_KEY})</b>:
 *       <ul>
 *         <li>텍스트 전용: {@code POST /text-to-video/{model}} ({@code prompt} + {@code settings} + {@code options})</li>
 *         <li>참조 사진 포함: {@code POST /omni-video/{model}} ({@code contents}의 {@code refer_image} raw Base64 + {@code settings.audio="native"})</li>
 *         <li>상태·실과금 조회: {@code GET /tasks?task_ids={id}} ({@code data[0].status}, {@code outputs[0].url}, {@code billing[]})</li>
 *       </ul>
 *   </li>
 *   <li><b>레거시 모델({@code kling-v2-*} 등)</b>: 기존 {@code /v1/videos/text2video}·{@code image2video} +
 *       HS256 JWT(AK/SK, 30분 만료) 프로토콜 하위 호환 유지</li>
 * </ul>
 *
 * <h3>핵심 안전·운영 가드</h3>
 * <ul>
 *   <li><b>이중 과금 방지(Task Resume)</b>: 제출 직후 {@link CutTaskTracker#onTaskSubmitted(String)}로 외부 작업 ID를
 *       DB에 선기록하고, 재시도 시 {@link CutTaskTracker#resumableTaskId()}를 이어받아 폴링합니다.
 *       명시적 재사용 불가 상태(404/410, 코드 1200~1203, 작업 실패 등)가 아닌 일시 오류에서는 절대 재제출하지 않습니다.</li>
 *   <li><b>2,400자 프롬프트 예산 보호</b>: Kling 4.0 2,500자 상한 초과를 막기 위해 2패스 동적 분배와
 *       미닫힘 따옴표 보정으로 30초 6컷 엔딩 대사까지 안전하게 보존합니다.</li>
 *   <li><b>BGM 억제 &amp; 강의실 얕은 심도 가드</b>: Kling 자체 배경음악 생성을 프롬프트로 차단({@code no background music},
 *       단일 BGM은 후단 FFmpeg에서 합성)하고, 강의실({@code CLASSROOM_LAB})은 얕은 심도로 배경 글자·행인 왜곡을 방지합니다.</li>
 *   <li><b>SSRF·OOM·무결성 방어</b>: {@code Redirect.NEVER} + 최대 3홉 수동 리다이렉트마다 HTTPS·DNS 사설/루프백/메타데이터 IP 차단,
 *       {@link BoundedHttpReader} 기반 100MB 임시파일 스트리밍, MP4/WebM 매직 바이트 검증 후 원자적 저장을 강제합니다.</li>
 * </ul>
 */
@Component("liveVideoGeneratorAdapter")
@ConditionalOnProperty(prefix = "app.ai", name = "mode", havingValue = "live")
public class LiveVideoGeneratorAdapter implements VideoGeneratorAdapter {

    // ==========================================================================
    // 1. 상수 · 정규식 · 의존성 및 HttpClient 초기화
    // ==========================================================================

    private static final Logger log = LoggerFactory.getLogger(LiveVideoGeneratorAdapter.class);
    /** 외부 생성 MP4 다운로드 허용 상한 (100MB) — OOM 및 악성 대용량 응답 차단. */
    private static final long MAX_DOWNLOAD_BYTES = 100L * 1024 * 1024;
    /** Kling API JSON 응답 수신 허용 상한 (10MB). */
    private static final long MAX_JSON_BYTES = 10L * 1024 * 1024;
    /** Kling 4.0 공식 참조 이미지 단일 파일 상한 (30MB). */
    private static final long MAX_REF_IMAGE_BYTES = 30L * 1024 * 1024;
    /** 연속 멀티샷 다중 참조 Base64 합산 예산 (24MB) — HTTP 요청 페이로드 과대(413) 방지. */
    private static final long MAX_TOTAL_REF_BASE64_BYTES = 24L * 1024 * 1024;
    /** Kling 4.0 공식 8,000자 한도 대비 안전 여유(400자)를 둔 시네마틱 프롬프트 최대 글자 수 (기존 2,400자 → 7,600자 해방). */
    private static final int MAX_KLING4_PROMPT_CHARS = 7600;
    /** 연속 멀티샷 내 단일 컷 한국어 대사 절단 상한(120자). */
    private static final int MAX_CONTINUOUS_CUT_NARRATION_CHARS = 120;
    /** Kling 4.0 참조 이미지 최소 가로·세로 해상도(px); 미달 시 API 거절을 피하기 위해 T2V로 폴백. */
    private static final int MIN_REF_IMAGE_PX = 300;
    /** 수동 리다이렉트 추적 허용 최대 홉 수 (매 홉 SSRF 재검증). */
    private static final int MAX_REDIRECTS = 3;
    /** 폴링 중 연속 일시 오류(429/5xx/IO/JSON) 허용 횟수; 초과 시 즉시 실패해 무한 루프 방지. */
    private static final int MAX_CONSECUTIVE_POLL_ERRORS = 3;
    /** 작업 제출 시 동시 생성 한도(5건, 429/1302/1303) 초과 백오프 재시도 횟수. */
    private static final int MAX_SUBMIT_CONCURRENCY_RETRIES = 3;
    /** Kling Flagship Trial 패키지의 유닛당 USD 환산 단가 (`billing[].charge_type=unit` 정산용). */
    private static final BigDecimal FLAGSHIP_TRIAL_UNIT_USD = new BigDecimal("0.157");
    /** 로컬 스토리지 물리 MP4 파일명 접두 타임스탬프 포맷 (KST 기준). */
    private static final DateTimeFormatter PHYSICAL_TS_FMT =
            DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(ZoneId.of("Asia/Seoul"));
    /** 레거시 `/v1/` API 전용 negative_prompt (Kling 4.0은 별도 필드가 없어 본문 꼬리 가드로 주입). */
    private static final String NEGATIVE_PROMPT =
            "high school uniform, school uniform, text on screen, subtitle, floating text, caption, title card, "
                    + "banner, placard, poster, signboard, billboard, wall text, garbled text, distorted letters, "
                    + "watermark, logo, distorted hands, extra fingers";
    /** LLM·이전 단계가 붙인 대사 지시(… speaks/says … "대사") 한 덩어리. 앞 구분자(쉼표 등)는 group(1)로 보존합니다. */
    private static final Pattern SPEECH_CLAUSE_PATTERN = Pattern.compile(
            "(?i)(^|[,.;]\\s*)[^,.;]*?\\b(speaks?|says?|narrat\\w*|voice-?over)\\b[^\"\u201C]*[\"\u201C][^\"\u201D]*[\"\u201D]");
    /** 영문 프롬프트 괄호 안에 선언된 화자 목소리 프로필(예: {@code (warm Korean female voice)}) 추출 패턴. */
    private static final Pattern VOICE_PROFILE_PATTERN =
            Pattern.compile("\\(([^()]*\\bvoice\\b[^()]*)\\)", Pattern.CASE_INSENSITIVE);
    /** 프롬프트에 명시적 목소리 프로필이 없을 때 적용할 기본 한국어 표준 발화 톤. */
    private static final String DEFAULT_SPEECH_VOICE = "young Korean voice, clear standard Seoul accent";
    /** 1컷(캠퍼스 드론 오프닝)에서 제거할 인물·주인공 묘사 영어 키워드 패턴. */
    private static final Pattern PERSON_WORD_PATTERN = Pattern.compile(
            "(?i)\\b(students?|person|people|man|men|woman|women|boy|girl|backpack|character|protagonist)\\b");
    /** 1컷(오프닝) 전면에 사람·뒷모습이 나타나지 않도록 강제하는 캠퍼스 전용 가드 문구. */
    private static final String OPENING_CAMPUS_ONLY_GUARD =
            "empty campus scenery only with no people in the foreground, no person seen from behind, nobody standing in front of the camera";

    private final AiPipelineProperties aiProperties;
    private final MediaStorageService storageService;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    /**
     * 설정·스토리지·JSON 직렬화기를 주입받고 SSRF 방어가 적용된 공용 {@link HttpClient}를 초기화합니다.
     * 자동 리다이렉트를 끄고({@link HttpClient.Redirect#NEVER}), 다운로드 시 매 홉마다 수동으로 호스트/IP를 재검증합니다.
     */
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

    // ==========================================================================
    // 2. 단일 컷 생성 진입점 (generateCut — 재개 / 제출 / 폴링 / 저장 / 과금 정산)
    // ==========================================================================

    @Override
    public CutGenerationResult generateCut(CutGenerationCommand command) {
        return generateCut(command, CutTaskTracker.NONE);
    }

    /**
     * 단일 영상 컷(5~10초) 또는 S06 부분 재생성 컷을 Kling 비동기 API로 생성하고 로컬 스토리지에 저장합니다.
     *
     * <p>전체 실행 흐름:
     * <ol>
     *   <li>해상도에 따른 유효 모델 승격(예: 1080p 요청 시 Flash → Kling 4.0) 및 프로토콜(경로 기반 vs 레거시 v1) 판별</li>
     *   <li>1차 장소 사진({@code @ref_1})·2차 인물 사진({@code @ref_2}) 전처리 및 중복 제거/단독 인물 {@code @ref_1} 승격</li>
     *   <li>이전 시도에서 기록된 {@code resumableTaskId}가 있으면 재제출 없이 이어받아 폴링(이중 과금 방지)</li>
     *   <li>새 작업 제출 직후 {@code tracker.onTaskSubmitted(taskId)} 선기록 후 완료까지 폴링</li>
     *   <li>완성 MP4를 SSRF/100MB 상한/매직 바이트 검증을 거쳐 스토리지에 저장하고 실과금(`billing[]`) 또는 추정 비용 정산</li>
     * </ol>
     */
    @Override
    public CutGenerationResult generateCut(CutGenerationCommand command, CutTaskTracker tracker) {
        CutTaskTracker safeTracker = tracker == null ? CutTaskTracker.NONE : tracker;
        VideoResolution resolution = command.resolution() == null ? VideoResolution.P720 : command.resolution();
        String baseUrl = aiProperties.getKling().getBaseUrl();
        if (baseUrl == null || baseUrl.isBlank()) {
            baseUrl = "https://api-singapore.klingai.com";
        }
        baseUrl = baseUrl.trim().replaceAll("/+$", "");

        String configuredModel = command.videoModel() != null && !command.videoModel().isBlank()
                ? command.videoModel() : aiProperties.getKling().getModel();
        String effectiveModel = aiProperties.getKling().resolveEffectiveModel(resolution, command.videoModel());
        if (configuredModel != null && !configuredModel.trim().equalsIgnoreCase(effectiveModel)) {
            log.info("Kling model auto-promoted from {} to {} for {} request (req={} cut={})",
                    configuredModel.trim(), effectiveModel, resolution.getCode(), command.requestId(), command.sceneNo());
        }
        boolean pathBased = AiPipelineProperties.KlingProperties.isPathBasedModel(effectiveModel);
        boolean isFlash = AiPipelineProperties.KlingProperties.isFlashModel(effectiveModel);
        boolean isKling45 = AiPipelineProperties.KlingProperties.isKling45Model(effectiveModel);
        String apiModel = AiPipelineProperties.KlingProperties.toApiModelName(effectiveModel);

        String authHeader = resolveAuthHeader(pathBased);
        String primaryRefBase64 = prepareReferenceImageBase64(command.refPhotoStorageKey(), pathBased);
        String secondaryKey = command.secondaryRefPhotoStorageKey();
        // 장소 사진과 인물 사진이 동일한 키를 가리키면 중복 @ref 전송을 막기 위해 2차 참조를 비웁니다.
        if (secondaryKey != null && secondaryKey.equals(command.refPhotoStorageKey())) {
            secondaryKey = null;
        }
        String secondaryRefBase64 = pathBased
                ? prepareReferenceImageBase64(secondaryKey, true)
                : null;
        // 1차 장소 사진 없이 인물 참조(@ref_2)만 있을 경우 @ref_1로 승격 (omni-video는 ref_1부터 연속 배치가 안정적)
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
                    ? (isKling45 ? "/image-to-video/" : "/omni-video/") + apiModel
                    : "/text-to-video/" + apiModel;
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

        int billedDuration = clampDurationSec(command.durationSec(), pathBased, isFlash, isKling45);
        BigDecimal fallbackCost = aiProperties.getKling().ratePerSecUsd(resolution, command.videoModel())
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

    // ==========================================================================
    // 3. 연속 멀티샷 생성 진입점 (generateContinuous — 10~30초 단일 패스)
    // ==========================================================================

    /**
     * Kling 4.0 / 4.0 Flash 연속 멀티샷(10~30초 단일 패스) 생성 (v2.17 — 5초 끊김 해소).
     * - 최대 10장의 캠퍼스·강의실·인물 참조 이미지(@ref_1..@ref_10)와 시간대별(0-5s, 5-10s, ...)
     *   인라인 타임라인을 하나의 /omni-video 또는 /text-to-video 호출로 전달합니다.
     * - 총 Base64 크기가 {@link #MAX_TOTAL_REF_BASE64_BYTES}(24MB)를 넘지 않도록 방어하며,
     *   레거시 비-경로 기반 모델로 설정된 경우 인터페이스의 단일 컷 폴백({@code super.generateContinuous})으로 위임합니다.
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

        String effectiveModel = aiProperties.getKling().resolveEffectiveModel(resolution, command.videoModel());
        boolean pathBased = AiPipelineProperties.KlingProperties.isPathBasedModel(effectiveModel);
        boolean isFlash = AiPipelineProperties.KlingProperties.isFlashModel(effectiveModel);
        boolean isKling45 = AiPipelineProperties.KlingProperties.isKling45Model(effectiveModel);
        String apiModel = AiPipelineProperties.KlingProperties.toApiModelName(effectiveModel);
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
                    // 첫 참조 이미지는 반드시 포함하되, 2번째 이후부터는 총 Base64 페이로드 24MB 상한을 넘지 않게 차단
                    if (!preparedRefs.isEmpty() && totalRefB64Bytes + b64.length() > MAX_TOTAL_REF_BASE64_BYTES) {
                        log.warn("Continuous Kling ref Base64 budget exceeded ({} + {} > {}), skipping extra ref {}",
                                totalRefB64Bytes, b64.length(), MAX_TOTAL_REF_BASE64_BYTES, ref.storageKey());
                        continue;
                    }
                    // 명시적 refId가 없으면 실제 인코딩에 성공한 순서대로 ref_1..ref_N을 빈틈없이 부여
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
                ? (isKling45 ? "/image-to-video/" : "/omni-video/") + apiModel
                : "/text-to-video/" + apiModel;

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
        int billedDuration = clampDurationSec(command.totalDurationSec(), true, isFlash, isKling45);
        log.info("Stored continuous Kling clip req={} v{} seg={} dur={}s model={} mode={} physical={} original={} billing={}",
                command.requestId(), command.version(), command.segmentIndex(), billedDuration,
                effectiveModel, modeLabel, clipKey, originalApiFileName, pollResult.billingSummary());

        BigDecimal fallbackCost = aiProperties.getKling().ratePerSecUsd(resolution, command.videoModel())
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

    // ==========================================================================
    // 4. Kling 4.0 연속 멀티샷 페이로드 및 2,400자 예산 보호 프롬프트 조립
    // ==========================================================================

    /** 전처리·검증을 통과한 참조 이미지 내부 모델 (프롬프트 {@code @refId} 바인딩 및 {@code contents[]} 직렬화용). */
    private record PreparedRefImage(String refId, String base64, String sceneTag, String description) {}

    /**
     * Kling 4.0 연속 멀티샷 요청 JSON 본문을 구성합니다.
     * 참조 이미지가 1장 이상이면 {@code /omni-video} 규격({@code contents[]} + {@code settings.audio="native"})을,
     * 없으면 {@code /text-to-video} 규격({@code prompt})을 사용합니다.
     * Flash 모델은 720p 고정이며, Kling 4.0 표준 모델에는 HDR 톤 왜곡 방지를 위해 {@code dynamic_range="sdr"}을 명시합니다.
     */
    private Map<String, Object> buildKling4ContinuousPayload(
            ContinuousGenerationCommand command,
            String effectiveModel,
            boolean isFlash,
            VideoResolution resolution,
            List<PreparedRefImage> preparedRefs
    ) {
        boolean isKling45 = AiPipelineProperties.KlingProperties.isKling45Model(effectiveModel);
        boolean isKling45Draft = AiPipelineProperties.KlingProperties.isKling45DraftModel(effectiveModel);
        int duration = clampDurationSec(command.totalDurationSec(), true, isFlash, isKling45);
        String ratio = command.aspectRatio() == null ? "16:9" : command.aspectRatio().getCode();
        String resCode = isKling45Draft ? "480p" : (isFlash ? "720p" : (isKling45 || resolution == VideoResolution.P1080 ? "1080p" : "720p"));
        String promptText = buildKling4ContinuousPrompt(command, preparedRefs, duration);

        Map<String, Object> settings = new LinkedHashMap<>();
        // Kling 4.0 / 4.5은 참조 사진 유무와 무관하게 오디오 네이티브 설정을 일관 적용 (0장 누락 버그 수정)
        if (command.anyTalkingScene() || command.allowNativeBgm()) {
            settings.put("audio", "native");
        }
        settings.put("resolution", resCode);
        if (!isFlash && (effectiveModel.toLowerCase(Locale.ROOT).startsWith("kling-4.0") || isKling45)) {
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
    public static String buildKling4ContinuousPrompt(
            ContinuousGenerationCommand command,
            List<PreparedRefImage> preparedRefs,
            int clampedDurationSec
    ) {
        final int maxPromptChars = MAX_KLING4_PROMPT_CHARS;
        java.util.Set<String> availableRefIds = new java.util.HashSet<>();
        StringBuilder roles = new StringBuilder();
        if (preparedRefs != null && !preparedRefs.isEmpty()) {
            roles.append("[Asset Roles] ");
            for (PreparedRefImage ref : preparedRefs) {
                availableRefIds.add(ref.refId());
                String tag = ref.sceneTag() == null ? "" : ref.sceneTag().trim().toUpperCase(Locale.ROOT);
                String descNote = sanitizeRefDescription(ref.description());
                roles.append("@").append(ref.refId()).append("=");
                switch (tag) {
                    case "CAMPUS_AERIAL", "CAMPUS_EXTERIOR" -> roles.append("REAL Chungnam State University (Cheongyang, Korea) campus exterior & hillside scenery — STRICTLY preserve the EXACT red-brick building facade, roof color, ivy walls, mountain ridgeline, and authentic layout from @").append(ref.refId()).append("; NEVER invent fictional foreign universities, fake city skylines, non-existent buildings, or garbled English/Latin letters above building entrances (clean text-free building facades, sky, and ground");
                    case "CLASSROOM_LAB" -> {
                        boolean techLab = isTechMonitorLabContext(descNote, command.scenes());
                        roles.append("REAL Chungnam State University room/lab architecture & authentic equipment shown in @").append(ref.refId())
                                .append(" — STRICTLY preserve the exact room walls, real department apparatus/pipes/furniture, and authentic scale (NEVER invent fictional fantasy props or imaginary machinery); replace background bystanders cleanly with our locked protagonist inside this relit real room(")
                                .append(techLab
                                        ? "desktop monitors powered ON glowing with vibrant abstract 3D/code graphics and zero readable text — NEVER blank black screens, "
                                        : "clean authentic department practice environment with zero random computer monitors unless pictured, ")
                                .append("pristine clutter-free desks with ZERO drink bottles/cans/cups/bags/cables/banners, slow dolly-in, shallow 85mm DoF");
                    }
                    case "CHARACTER" -> roles.append("Korean university student character reference(keep exact face & hair; keep exact same outfit unless uniform arc specified");
                    case "FACILITY" -> roles.append("REAL CNSU facility architecture shown in @").append(ref.refId()).append(" — STRICTLY preserve the exact real interior layout and authentic fixtures; place ONLY our locked protagonist(pristine clutter-free interior, blank unprinted walls, zero bottles/bags/banners/signs, soft cinematic natural light");
                    case "EVENT" -> roles.append("REAL CNSU campus space atmosphere from @").append(ref.refId()).append("(preserve real architecture, clean background, zero hanging banners/placards/signs, shallow cinematic DoF");
                    default -> roles.append("REAL CNSU campus environment from @").append(ref.refId()).append(" — strictly preserve exact real buildings and authentic fixtures(clean clutter-free surfaces, cinematic lighting");
                }
                if (!descNote.isEmpty()) {
                    roles.append("; context: ").append(descNote);
                }
                roles.append("); ");
            }
        }

        List<ProposalSceneDto> scenes = command.scenes() == null ? List.of() : command.scenes();
        boolean anyTwoPerson = false;
        String primaryVoice = null;
        String secondaryVoice = null;
        for (ProposalSceneDto sc : scenes) {
            String spk = sc.speaker() == null ? "" : sc.speaker().trim().toUpperCase(Locale.ROOT);
            String rv = sc.visualPromptEn() == null ? "" : sc.visualPromptEn();
            String lv = rv.toLowerCase(Locale.ROOT);
            if ("B".equals(spk) || (spk.isBlank() && (lv.contains("two korean university students")
                    || lv.contains("speaker b") || lv.contains("listens silently") || lv.contains("over-the-shoulder")))) {
                anyTwoPerson = true;
            }
            Matcher vm = VOICE_PROFILE_PATTERN.matcher(rv);
            if (vm.find()) {
                String found = vm.group(1).trim();
                boolean isB = "B".equals(spk) || (!"A".equals(spk) && (lv.contains("speaker b") || found.toLowerCase(Locale.ROOT).contains("male senior")));
                if (isB) {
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
            // 1화자 음성이 남성이면 2화자는 여성, 여성이면 남성을 대조해 동성 붕괴 방지 (BUG-4 수정)
            secondaryVoice = primaryVoice.toLowerCase(Locale.ROOT).contains("male") && !primaryVoice.toLowerCase(Locale.ROOT).contains("female")
                    ? "bright clear young Korean female voice, natural reassuring tone, standard Seoul accent"
                    : "warm Korean male senior tenor voice, friendly reassuring tone, standard Seoul accent";
        }

        String lockedWardrobeEn = resolveLockedProtagonistWardrobe(scenes);
        boolean fastCutCinemaMode = !command.anyTalkingScene();
        String protagonistContract = fastCutCinemaMode
                ? "[Visual Cinema Cast Lock] Expressive Korean university student(s) with consistent face, hairstyle, AND LOCKED IDENTICAL OUTFIT (" + lockedWardrobeEn + ") absorbed naturally in hands-on campus & lab action — NEVER stare blankly at camera, NEVER move lips to speak, ZERO news-anchor posing; carry hand position, props, and light across cuts; NEVER copy bystander clothing from any @ref photo"
                : (anyTwoPerson
                        ? "consistent dual Korean university students (Speaker A & Speaker B with distinct faces, locked outfits, preserved screen sides and natural eyelines across all cuts, and shot-reverse-shot over-the-shoulder framing; carry hand position, props, and light smoothly across cuts; NEVER copy bystander clothing from any @ref photo; NEVER let both speak at once, natural micro-acting with organic blinks/head tilts, crisp 0.35s reaction beat between turns)"
                        : "[Protagonist Continuity Lock] ONE identical Korean university protagonist with exact same face, hairstyle, AND LOCKED IDENTICAL OUTFIT (" + lockedWardrobeEn + ") from first appearance to final shot — carry hand position, props, posture, and light smoothly across cuts; NEVER copy or drift into shirt/jacket colors of any real people visible inside background @ref photos; change outfit ONLY when an explicit department uniform/practice attire match-cut is directed; natural cinematic micro-acting, NEVER a frozen static news anchor");
        String cinemaGrammar = fastCutCinemaMode
                ? "Cinematography rule (v7.0 Fast-Cut Commercial Master): award-winning K-TVCF high-energy visual rhythm — pack crisp 2-3 second micro-beats inside each scene via dynamic camera moves (snappy whip-pan, low-angle gimbal push-in, macro hands/equipment detail pull-back, sunlit rack-focus reveal), optical match-cuts linking motion, props, and light across shots, unified warm golden-hour key light, authentic 35mm/50mm optical bokeh, pure visual storytelling with zero talking-head stiffness"
                : "Cinematography rule: award-winning K-commercial short film craft — 1 shot = 1 deliberate camera move (slow dolly-in, smooth gimbal glide, macro detail push, or gentle rack-focus), keep plausible timing for gaze -> contact -> physical response -> reaction, optical match-cuts linking motion, hand position, props, and light across shots, unified warm directional key light, authentic 35mm/50mm optical bokeh, zero jittery hyper-zoom, fluid L-cut audio bridges";
        String intro = fastCutCinemaMode
                ? "[Single Continuous Fast-Cut Cinema Film — " + clampedDurationSec + "s, 24fps, 35mm TVCF grade] Direct as ONE seamless high-energy silent commercial reel with punchy 2-3s fast-cut visual beats (thumb-stopping macro/action opening hook -> rapid vivid hands-on proof -> triumphant sunlit campus hero reveal; NOT slow static slides); " + cinemaGrammar + ", " + protagonistContract + ". "
                : (command.storyScenarioMode()
                        ? "[Single Continuous Cinema Film — " + clampedDurationSec + "s, 24fps, 35mm filmic grade] Direct as ONE seamless unbroken short film with dynamic commercial pacing (fast 3-second opening hook -> immersive story beats -> warm resolution; NOT flat disconnected 5-second clips); " + cinemaGrammar + ", " + protagonistContract + ". "
                        : "[Single Continuous Commercial Film — " + clampedDurationSec + "s, 24fps, cinematic TVCF grade] Direct as ONE cohesive seamless commercial with dynamic TVCF pacing (punchy 3-second opening hook -> rich visual proof -> warm smile CTA; NOT flat stitched 5-second slides); " + cinemaGrammar + ", " + protagonistContract + ". ");
        String voiceHeader = "";
        if (command.anyTalkingScene() && "kling-native".equalsIgnoreCase(command.lipsyncMode())) {
            voiceHeader = anyTwoPerson
                    ? "[Voice Cast] Speaker A: " + primaryVoice + " | Speaker B: " + secondaryVoice
                            + " | STRICT TURN-TAKING: only the active speaker moves lips while the listener listens silently with closed lips; keep natural conversational timing (0.35s beat between speaker turns, NO long silent gap before speaking), zero gibberish filler after line finishes. "
                    : "[Single Voice Lock] ONE identical speaker voice from 0s to " + clampedDurationSec + "s: " + primaryVoice
                            + " (keep exact same gender, timbre, pitch, and warm close-mic clarity across ALL shots; opening voiceover or hook speech glides seamlessly into on-camera speech of the exact same person with natural conversational intonation and crisp 0.3s rhythm, NEVER switch voice gender or reset vocal tone at shot cuts, zero filler mumbling). ";
        }

        String bgmTail = command.allowNativeBgm()
                ? "one continuous cohesive warm Korean TV commercial instrumental underscore flowing smoothly from 0s to " + clampedDurationSec + "s with natural musical phrasing and gentle swells across transitions, always kept soft beneath crystal-clear Korean speech."
                : "no background music.";
        String tailGuard = "Pristine clutter-free cinematic set (strictly zero soda bottles, plastic bottles, drink cans, paper cups, messy cables, cluttered backpacks, or stray desk junk); clean blank unprinted walls; plain unbranded casual outfits with ZERO chest logos, patches, name tags, or pocket embroidery; strictly zero on-screen text, zero floating captions, zero banners, zero placards, zero posters, zero signs, zero logos, zero watermarks, no high school uniforms, " + bgmTail;
        int maxBodyChars = maxPromptChars - tailGuard.length() - 2;
        String header = (roles.toString() + intro + voiceHeader).trim();

        String charRefId = (command.characterRefId() != null && availableRefIds.contains(command.characterRefId()))
                ? command.characterRefId() : null;

        record CutParts(String prefix, String visual, String speechSuffix) {}
        List<CutParts> cutPartsList = new ArrayList<>(scenes.size());
        double[] dynamicEnds = computeDynamicCutEndSeconds(scenes, clampedDurationSec);
        double elapsedSec = 0.0;
        int fixedTimelineChars = 0;
        String prevSpeakerKey = null;

        for (int idx = 0; idx < scenes.size(); idx++) {
            ProposalSceneDto sc = scenes.get(idx);
            double start = elapsedSec;
            double end = (idx < dynamicEnds.length) ? dynamicEnds[idx] : clampedDurationSec;
            elapsedSec = end;
            String rangeLabel = formatBeatSec(start) + "-" + formatBeatSec(end) + "s";

            String rawVisual = sc.visualPromptEn() == null ? "" : sc.visualPromptEn().trim();
            // v3.0: 1컷이 '사람·질문 직구 클로즈업 훅'(speaker="A"/"B")이면 인물을 보존하고,
            // 빈 캠퍼스 항공 오프닝(NARRATOR 또는 미지정)일 때만 전경 인물 제거 가드 적용!
            String explicitSpk = sc.speaker() == null ? "" : sc.speaker().trim().toUpperCase(Locale.ROOT);
            boolean openingPersonHook = sc.sceneNo() <= 1 && ("A".equals(explicitSpk) || "B".equals(explicitSpk));
            if (sc.sceneNo() <= 1 && !openingPersonHook) {
                rawVisual = enforceOpeningCampusOnly(rawVisual, sc.sceneNo());
            }
            rawVisual = LiveScriptPlannerAdapter.stripForbiddenOnScreenText(rawVisual);
            // BUG-1 수정: 2인 대화 침묵·OTS 지시는 절대 삭제하지 않고, 중복 가드 문구만 정리
            String cleanVisual = SPEECH_CLAUSE_PATTERN.matcher(rawVisual).replaceAll("$1")
                    .replaceAll("(?i),?\\s*college students in casual clothes or college varsity jackets", "")
                    .replaceAll("(?i),?\\s*no high school uniforms", "")
                    .replaceAll("(?i),?\\s*no school uniforms", "")
                    .replaceAll("(?i),?\\s*no text on screen", "")
                    .replaceAll("(?i),?\\s*no banners", "")
                    .replaceAll("(?i),?\\s*no placards", "")
                    .replaceAll("(?i),?\\s*no signs", "")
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
            String spkKey = openingPersonHook ? explicitSpk : resolveStructuredSpeakerKey(sc, rawVisual, anyTwoPerson);
            StringBuilder prefix = new StringBuilder();
            if (fastCutCinemaMode) {
                if (idx == 0) {
                    prefix.append("Shot 1 (").append(rangeLabel)
                            .append(", punchy 2-3s fast-cut visual hook — dynamic macro/action opener with energetic camera push-in, pure visual cinema, zero speaking): ");
                } else {
                    String moveCue = (idx % 2 == 1)
                            ? "snappy whip-pan match-cut into vivid hands-on action (2-3s micro-beat cut inside shot, pure visual energy, zero lip movement)"
                            : "smooth low-angle gimbal glide & rack-focus detail reveal (dynamic 2-3s visual rhythm, natural genuine smile, zero speaking to camera)";
                    prefix.append("-> Shot ").append(idx + 1).append(" (").append(rangeLabel)
                            .append(", ").append(moveCue).append("): ");
                }
            } else if (idx == 0) {
                prefix.append("Shot 1 (").append(rangeLabel)
                        .append(openingPersonHook
                                ? ", punchy 3s thumb-stop opening hook — medium chest-up framing with generous clean top 32% headroom above head, natural micro-acting (lively expressive eyes, slight head tilt, genuine emotion), start speaking warmly at 0.2s): "
                                : ", punchy 3s kinetic cinema opening hook): ");
            } else if (anyTwoPerson && prevSpeakerKey != null && spkKey != null && !prevSpeakerKey.equals(spkKey) && !"VO".equals(spkKey)) {
                prefix.append("-> Shot ").append(idx + 1).append(" (").append(rangeLabel)
                        .append(", smooth reverse OTS cut maintaining eyeline and screen sides across turns, natural eye contact and micro-acting from frame 1, crisp 0.35s beat then speak immediately): ");
            } else if ("VO".equals(spkKey)) {
                // v4.1 Show-Don't-Tell L-Cut Action-VO + 즉각 발화 리듬: 2~3초 무음 공백(LRA 폭증) 없이 +0.3초에 부드럽게 보이스오버 진입!
                prefix.append("-> Shot ").append(idx + 1).append(" (").append(rangeLabel)
                        .append(", seamless optical match-cut into vivid hands-on department action — character stays naturally absorbed in real activity without staring at the camera, begin warm L-cut voiceover smoothly at +0.3s into this shot with ZERO dead silence stall): ");
            } else {
                prefix.append("-> Shot ").append(idx + 1).append(" (").append(rangeLabel)
                        .append(", seamless optical match-cut, natural micro-acting (organic posture shift, genuine warm expression — NOT a stiff news anchor stare), begins speaking promptly at +0.35s into this shot with ZERO awkward silent walk-in): ");
            }
            if (mappedRef != null && !cleanVisual.contains("@" + mappedRef)) {
                prefix.append("@").append(mappedRef).append(" ");
            }
            // BUG-2 수정: 2인 대화에서 단일 주인공 @ref를 Speaker B 컷에 강제 덮어쓰지 않음 (오프닝 훅 인물 컷은 허용)
            boolean allowCharRef = !anyTwoPerson || "A".equals(spkKey);
            if (allowCharRef && (sc.sceneNo() > 1 || openingPersonHook) && charRefId != null && !charRefId.equals(mappedRef)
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
            // v3.1.3: Kling 발음 전용 한국어 숫자 표기 보정 ("2027"->"이천이십칠", "0원"->"영원")
            // 하단 ASS 자막과 Remotion 타이포는 "2027"·"0원" 원문을 유지하고, Kling 음성 발음만 정확히 교정해 "이켄 27" 오발음 원천 차단!
            String spokenNarration = normalizeKoreanSpeechNumbersForKling(narration);
            if (command.anyTalkingScene() && !spokenNarration.isBlank()
                    && "kling-native".equalsIgnoreCase(command.lipsyncMode())) {
                if ("VO".equals(spkKey)) {
                    if (idx == 0) {
                        speech.append(anyTwoPerson ? " [Opening VO:\"" : " [Same speaker VO:\"")
                                .append(spokenNarration).append("\"]");
                    } else {
                        speech.append(" [Same speaker warm L-cut voiceover over live action (exact same voice, character stays absorbed in action with closed lips without staring at lens):\"")
                                .append(spokenNarration).append("\"]");
                    }
                } else if (openingPersonHook) {
                    speech.append(" [Opening Hook — faces camera warmly and speaks immediately:\"").append(spokenNarration).append("\"]");
                } else if (anyTwoPerson) {
                    String who = "B".equals(spkKey) ? "Speaker B" : "Speaker A";
                    speech.append(" [Camera faces ").append(who)
                            .append("'s face directly from behind listener's blurred shoulder; ")
                            .append(who).append(" speaks solo immediately, listener silent:\"").append(spokenNarration).append("\"]");
                } else {
                    speech.append(" [Same speaker continues naturally on camera:\"").append(spokenNarration).append("\"]");
                }
            }
            prevSpeakerKey = spkKey;
            speech.append(". ");

            cutPartsList.add(new CutParts(prefix.toString(), cleanVisual, speech.toString()));
            fixedTimelineChars += prefix.length() + speech.length();
        }

        if (header.length() + 1 + fixedTimelineChars > maxBodyChars && !roles.isEmpty()) {
            header = (intro + voiceHeader).trim();
        }
        int visualPool = Math.max(0, maxBodyChars - header.length() - 1 - fixedTimelineChars);
        // 기존 165자 강제 절단 해제 → Kling 4.0 8,000자 예산 내에서 컷당 최대 720자까지 풍부한 시네마 연출 보존
        int perCutVisualMax = scenes.isEmpty()
                ? 400
                : Math.max(0, Math.min(720, visualPool / scenes.size()));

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

    /**
     * v3.0 상업 TVCF 가변 비트 디렉터 (게리 프로보스트 리듬 · 5초 메트로놈 탈출):
     * 균등 5초-5초-5초 슬라이드쇼 대신 첫 3초 초고속 훅 → 중반 몰입 클라이맥스 → 마무리 CTA의
     * 유기적인 시간 배분(예: 10초=3.2/6.8s, 15초=3.0/6.0/6.0s, 30초=3.0/5.0/5.5/6.0/5.5/5.0s)을 계산합니다.
     */
    static double[] computeDynamicCutEndSeconds(List<ProposalSceneDto> scenes, int clampedDurationSec) {
        if (scenes == null || scenes.isEmpty()) {
            return new double[0];
        }
        int n = scenes.size();
        boolean uniformFiveSec = n >= 2 && clampedDurationSec >= 10
                && scenes.stream().allMatch(s -> s.durationSec() == null || s.durationSec() == 5);
        if (uniformFiveSec) {
            if (n == 2 && clampedDurationSec == 10) {
                return new double[] { 3.2, 10.0 };
            }
            if (n == 3 && clampedDurationSec == 15) {
                return new double[] { 3.0, 9.0, 15.0 };
            }
            if (n == 4 && clampedDurationSec == 20) {
                return new double[] { 3.0, 8.0, 14.0, 20.0 };
            }
            if (n == 5 && clampedDurationSec == 25) {
                return new double[] { 3.0, 8.0, 13.5, 19.5, 25.0 };
            }
            if (n == 6 && clampedDurationSec == 30) {
                return new double[] { 3.0, 8.0, 13.5, 19.5, 25.0, 30.0 };
            }
        }
        double[] ends = new double[n];
        double elapsed = 0.0;
        for (int i = 0; i < n; i++) {
            ProposalSceneDto sc = scenes.get(i);
            double d = (sc.durationSec() != null && sc.durationSec() > 0) ? Math.min(sc.durationSec(), 12) : 5.0;
            elapsed = (i == n - 1) ? clampedDurationSec : Math.min(clampedDurationSec, elapsed + d);
            ends[i] = elapsed;
        }
        return ends;
    }

    private static String formatBeatSec(double sec) {
        if (Math.abs(sec - Math.rint(sec)) < 0.05) {
            return String.valueOf((int) Math.rint(sec));
        }
        return String.format(Locale.US, "%.1f", sec);
    }

    /**
     * v3.1.3 Kling 한국어 발음 전용 숫자 정규화:
     * Kling 네이티브 음성이 아라비아 숫자 {@code 2027}을 {@code "이켄 27"} 등으로 영문 혼용 오발음하는 현상을
     * 원천 차단하기 위해 Kling 발화 프롬프트 내부에서만 한국어 음독 표기로 변환합니다.
     * (화면 하단 ASS 자막과 Remotion 타이포그래피는 원본 {@code 2027}·{@code 0원} 표기를 그대로 유지합니다.)
     */
    static String normalizeKoreanSpeechNumbersForKling(String text) {
        if (text == null || text.isBlank()) {
            return text == null ? "" : text;
        }
        return text
                .replaceAll("(?<!\\d)2026(?!\\d)", "이천이십육")
                .replaceAll("(?<!\\d)2027(?!\\d)", "이천이십칠")
                .replaceAll("(?<!\\d)2028(?!\\d)", "이천이십팔")
                .replaceAll("(?<!\\d)2029(?!\\d)", "이천이십구")
                .replaceAll("(?<!\\d)0원", "영원");
    }

    // ==========================================================================
    // 5. Kling 4.0 단일 컷 및 레거시 v1 페이로드 조립
    // ==========================================================================

    /**
     * Kling 4.0 / Kling 4.0 Flash 단일 컷 공식 요청 JSON 구성 (다중 참조 {@code @ref_1} 장소 + {@code @ref_2} 인물 지원, v2.16).
     * 1차 장소 사진 없이 인물 사진이 {@code @ref_1}로 승격된 경우 {@code effectiveTag}를 {@code "CHARACTER"}로 교정해
     * 인물 얼굴·헤어 보존 접두사가 정확히 붙도록 합니다.
     */
    private Map<String, Object> buildKling4Payload(
            CutGenerationCommand command,
            String effectiveModel,
            boolean isFlash,
            VideoResolution resolution,
            String primaryRefBase64,
            String secondaryRefBase64,
            boolean promotedCharToRef1
    ) {
        boolean isKling45 = AiPipelineProperties.KlingProperties.isKling45Model(effectiveModel);
        boolean isKling45Draft = AiPipelineProperties.KlingProperties.isKling45DraftModel(effectiveModel);
        int duration = clampDurationSec(command.durationSec(), true, isFlash, isKling45);
        String ratio = command.aspectRatio() == null ? "16:9" : command.aspectRatio().getCode();
        String resCode = isKling45Draft ? "480p" : (isFlash ? "720p" : (isKling45 || resolution == VideoResolution.P1080 ? "1080p" : "720p"));
        String effectiveTag = promotedCharToRef1 ? "CHARACTER" : command.refSceneTag();
        String promptText = buildKling4Prompt(
                singleShotDirection(command),
                primaryRefBase64 != null,
                secondaryRefBase64 != null,
                effectiveTag,
                command.refPhotoDescription(),
                command.allowNativeBgm(),
                command.partialRegenCut()
        );

        Map<String, Object> settings = new LinkedHashMap<>();
        // Kling 4.0 / 4.5 단일 컷도 0장 첨부(text-to-video) 포함 오디오 네이티브 설정 일관 적용
        if (command.talkingScene() || command.allowNativeBgm()) {
            settings.put("audio", "native");
        }
        settings.put("resolution", resCode);
        if (!isFlash && (effectiveModel.toLowerCase(Locale.ROOT).startsWith("kling-4.0") || isKling45)) {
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
        payload.put("prompt", singleShotDirection(command));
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

    // ==========================================================================
    // 6. 발화 지시 재작성 · 1컷 캠퍼스 전경 가드 · 단일 컷 프롬프트 조립
    // ==========================================================================

    /**
     * 말하는 컷의 대사 지시를 Kling 요청 직전에 다시 씁니다.
     * - 기존 대사 지시(끝에 붙어 있어 Kling이 B-roll을 먼저 보여 주고 중간부터 말하게 되던 문장)를 지우고,
     *   현재 자막 대사로 "첫 1초부터, 컷 전환 없이" 말하는 지시를 프롬프트 맨 앞에 둡니다.
     *   화면에서 대사를 고쳐도 영문 지시 속 옛 대사가 남아 목소리와 자막이 달라지는 문제도 함께 막습니다.
     * - 1컷(드론 오프닝 등 말하는 인물이 없는 장면)은 화면 밖 내레이션으로 말하게 합니다.
     */
    /** 개별 컷/부분 재촬영 시에도 동작·소품·조명·시선 연속성을 유지하기 위한 기본 디렉팅 문구. */
    private static final String NATURAL_MOTION_CONTINUITY =
            "Keep plausible timing for gaze, contact, physical response, then reaction in that order. "
            + "Hold the contact point and result in one view. Carry hand position, props, outfit, and light across cuts. ";

    /**
     * 개별 컷 생성·부분 재촬영(PARTIAL_REGEN) 시 명시 화자(A/B/NARRATOR)·오프닝 전경 가드·동작 연속성을 일관 조합합니다.
     * - 외부 성우 또는 무음 컷({@code !talkingScene})에서는 기존 대사 구절을 지우고 입을 움직이지 않도록 명시합니다.
     * - 1컷이라도 명시적 화자(A/B)가 지정된 오프닝 인물 훅·재촬영이면 인물 묘사를 지우지 않고 보존합니다.
     */
    static String singleShotDirection(CutGenerationCommand cmd) {
        String spk = cmd.speaker() == null ? "" : cmd.speaker().trim().toUpperCase(Locale.ROOT);
        boolean explicitOnCameraSpeaker = "A".equals(spk) || "B".equals(spk);
        String visual = explicitOnCameraSpeaker
                ? (cmd.visualPromptEn() == null ? "" : cmd.visualPromptEn())
                : enforceOpeningCampusOnly(cmd.visualPromptEn(), cmd.sceneNo());
        if (!cmd.talkingScene()) {
            String stripped = SPEECH_CLAUSE_PATTERN.matcher(visual == null ? "" : visual).replaceAll("$1")
                    .replaceAll("\\s*([,.;])(\\s*[,.;])+", "$1")
                    .replaceAll("^[\\s,.;]+", "")
                    .replaceAll("[\\s,.;]+$", "");
            return NATURAL_MOTION_CONTINUITY + "Nobody speaks or mouths words. " + stripped;
        }
        String prompt = syncSpeechDirective(visual, cmd.narrationKo(), cmd.talkingScene(),
                cmd.sceneNo(), cmd.lipsyncMode(), cmd.speaker());
        return NATURAL_MOTION_CONTINUITY + prompt;
    }

    static String syncSpeechDirective(
            String visualPrompt, String narrationKo, boolean talkingScene, int sceneNo, String lipsyncMode) {
        return syncSpeechDirective(visualPrompt, narrationKo, talkingScene, sceneNo, lipsyncMode, null);
    }

    private static String syncSpeechDirective(
            String visualPrompt, String narrationKo, boolean talkingScene, int sceneNo, String lipsyncMode, String speaker) {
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
        String lowerBase = base.toLowerCase(Locale.ROOT);
        boolean direct = "A".equalsIgnoreCase(speaker) || "B".equalsIgnoreCase(speaker);
        boolean offScreenVo = !direct && ("NARRATOR".equalsIgnoreCase(speaker)
                || sceneNo <= 1
                || lowerBase.contains("off-screen narrator")
                || lowerBase.contains("without speaking")
                || lowerBase.contains("nobody on screen talks"));
        boolean twoPerson = "B".equalsIgnoreCase(speaker)
                || lowerBase.contains("two korean university students")
                || lowerBase.contains("speaker a")
                || lowerBase.contains("speaker b")
                || lowerBase.contains("over-the-shoulder")
                || lowerBase.contains("listens silently");
        String directive;
        if (offScreenVo) {
            directive = "An off-screen narrator (" + voice + ") speaks in Korean from the very first second: \""
                    + line + "\", while nobody on screen talks.";
        } else if (twoPerson) {
            // BUG-5 수정: 2인 대화 부분 재생성 시 1인 정면 독백으로 덮어쓰지 않고 OTS·상대 침묵·시선 구도 보존
            directive = "One continuous over-the-shoulder dialogue shot preserving screen sides and eyeline: only "
                    + (direct ? "Speaker " + speaker.trim().toUpperCase(Locale.ROOT) : "the active speaker")
                    + " speaks naturally in Korean ("
                    + voice + "): \"" + line + "\", while the other student listens silently with closed lips and nods gently, leaving a brief silent pause after finishing.";
        } else {
            directive = "One continuous shot with no cutaways or scene changes: from the very first second the student speaks naturally in Korean ("
                    + voice + "): \"" + line + "\", with a clean silent smile after finishing.";
        }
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

    /**
     * 쉼표·마침표·세미콜론(+공백) 기준으로 프롬프트를 절(clause) 단위로 나누되,
     * 따옴표("…", “…”) 및 괄호(…) 내부 구두점은 분리하지 않는 상태 머신 파서.
     * 1컷 인물 묘사 제거 시 대사 문자열이나 목소리 프로필 괄호가 반쪽만 잘리는 사고를 막습니다.
     */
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

    /**
     * 단일 컷(및 S06 부분 재생성)용 Kling 4.0 최종 프롬프트를 조립합니다.
     *
     * <p>주요 보강 규칙:
     * <ul>
     *   <li><b>교명 정규화</b>: "충남대학교" 오표기를 정식 명칭 "충남도립대학교"로 강제 교정</li>
     *   <li><b>{@code @ref_1} 역할별 접두사</b>: 특히 {@code CLASSROOM_LAB}은 실제 강의실 사진 배경의
     *       현수막·모니터 글자와 행인 얼굴이 왜곡되지 않도록 <b>얕은 피사계 심도(shallow depth of field) + 느린 줌인</b>을 명시</li>
     *   <li><b>{@code @ref_2} 인물 일관성 분기</b>: 씬 프롬프트에 명시적 의상 변경(과잠/후드 등)이 있으면
     *       얼굴·헤어만 유지하고, 없으면 복장까지 함께 고정해 충돌을 방지</li>
     *   <li><b>금지 규칙 및 BGM 억제</b>: Kling 4.0에는 별도 negative_prompt/BGM 토글이 없으므로
     *       교복·텍스트·로고·배경음악 금지({@code no background music})를 꼬리에 자동 주입</li>
     *   <li><b>2,400자 예산 보호</b>: prefix/suffix를 우선 보존하고 가운데 본문만 단어 경계로 절단하며 미닫힘 따옴표를 닫아 줍니다.</li>
     * </ul>
     */
    static String buildKling4Prompt(
            String rawVisualPrompt,
            boolean hasRef1,
            boolean hasRef2,
            String refSceneTag,
            String refDescription
    ) {
        return buildKling4Prompt(rawVisualPrompt, hasRef1, hasRef2, refSceneTag, refDescription, true, false);
    }

    static String buildKling4Prompt(
            String rawVisualPrompt,
            boolean hasRef1,
            boolean hasRef2,
            String refSceneTag,
            String refDescription,
            boolean allowNativeBgm,
            boolean partialRegenCut
    ) {
        String p = rawVisualPrompt == null ? "" : rawVisualPrompt.trim();
        if (p.isBlank()) {
            p = "Cinematic shot of Chungnam State University campus in golden hour";
        }
        // 다른 대학인 "충남대(학교)"가 대사에 섞이지 않도록 정식 이름으로 바로잡고, 화면 오버레이 텍스트·비대화 한글 문구를 제거합니다.
        p = LiveScriptPlannerAdapter.normalizeSchoolName(p);
        p = LiveScriptPlannerAdapter.stripForbiddenOnScreenText(p);
        if (allowNativeBgm) {
            // Kling 네이티브 BGM 허용 모드에서는 기존 프롬프트/LLM에 남아있을 수 있는 'no background music' 충돌 문구를 제거
            p = p.replaceAll("(?i),?\\s*no background music", "")
                    .replaceAll("(?i),?\\s*no music\\b", "")
                    .replaceAll("\\s*,\\s*,+", ", ")
                    .replaceAll("\\s{2,}", " ")
                    .trim();
        }
        String lower = p.toLowerCase(Locale.ROOT);
        String tag = refSceneTag == null ? "" : refSceneTag.trim().toUpperCase(Locale.ROOT);
        StringBuilder prefix = new StringBuilder();
        String cleanRefDesc = sanitizeRefDescription(refDescription);
        String refDescClause = cleanRefDesc.isEmpty() ? "" : " (scene context: " + cleanRefDesc + ")";
        if (hasRef1 && !lower.contains("@ref_1")) {
            switch (tag) {
                case "CAMPUS_AERIAL" -> prefix.append(
                        "Using @ref_1 as architectural reference for Chungnam State University red-brick buildings, athletic field, and Cheongyang hillside scenery (clean scenery with no overlaid text or signs)").append(refDescClause).append(", ");
                case "CLASSROOM_LAB" -> prefix.append(
                        "Using ONLY the room layout and architectural structure of @ref_1 as a pristine clutter-free university lab (relight cinematically with natural directional light, strictly remove all drink bottles, soda cans, cups, bags, messy cables, banners, placards, posters, readable screen text, and bystander clothing; smooth slow camera push-in zoom toward the student with shallow 85mm depth of field softly blurring background)").append(refDescClause).append(", ");
                case "CHARACTER" -> prefix.append(
                        "Preserving the exact protagonist's facial features, hairstyle, and university outfit from @ref_1").append(refDescClause).append(", ");
                case "FACILITY" -> prefix.append(
                        "Using ONLY the architectural interior of @ref_1 with pristine clutter-free surfaces, blank unprinted walls, zero bottles/bags/banners/signs, and warm cinematic natural light").append(refDescClause).append(", ");
                case "EVENT" -> prefix.append(
                        "Using @ref_1 as campus atmosphere reference with clean background surfaces, zero hanging banners/placards/signs, and shallow cinematic depth of field").append(refDescClause).append(", ");
                default -> prefix.append(
                        "Using @ref_1 as clean clutter-free campus environment reference with cinematic lighting and text-free surfaces").append(refDescClause).append(", ");
            }
        }
        // @ref_2 인물 참조 시 씬 프롬프트에 의상 변경 키워드가 있으면 복장 고정 지시와 충돌하므로 얼굴·헤어만 고정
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
        // Kling 4.0은 별도 negative_prompt 필드가 없으므로 무텍스트 클린 배경·현수막/간판/오버레이 전면 차단과 BGM 억제를 꼬리에 집약
        if (!lower.contains("no high school uniforms") && !lower.contains("no school uniforms")) {
            suffix.append(", no high school uniforms");
        }
        if (!lower.contains("no text")) {
            suffix.append(", no text on screen");
        }
        if (!lower.contains("no banners") && !lower.contains("no placards")) {
            suffix.append(", pristine clutter-free desks with zero drink bottles, cans, cups, bags, or messy cables, clean blank unprinted walls, zero floating captions, zero banners, zero placards, zero signs");
        }
        if (!lower.contains("watermark")) {
            suffix.append(", no logos, no watermark");
        }
        // v1.0 BGM 정책:
        // - 기본값(bgmPreset=NONE, allowNativeBgm=true): Kling이 직접 자연스러운 배경음악 생성
        //   (단, 5초 부분 재생성 컷은 인접 기존 컷과 음악이 튀지 않도록 매우 부드럽고 최소한의 앰비언트 언더스코어로 블렌딩 유도)
        // - 서버 BGM 프리셋 지정 시(allowNativeBgm=false): FFmpeg에서 단일 트랙 BGM을 깔므로 Kling 음악 억제
        if (!allowNativeBgm) {
            if (!lower.contains("no background music") && !lower.contains("no music")) {
                suffix.append(", no background music");
            }
        } else if (partialRegenCut) {
            suffix.append(", very soft minimal ambient background music without sudden beats or loud intro so audio blends smoothly with adjacent cuts");
        } else {
            suffix.append(", subtle natural instrumental background music matching the scene mood kept soft under clear Korean speech");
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

    // ==========================================================================
    // 7. 참조 이미지(@ref) 전처리 · 헤더 전용 해상도 검사 · 길이 클램핑
    // ==========================================================================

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

    /** JPEG 파일 매직 바이트({@code FF D8 FF}) 여부 검사. */
    private static boolean isJpeg(byte[] b) {
        return b.length >= 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF;
    }

    /** PNG 파일 8바이트 시그니처({@code 89 50 4E 47 0D 0A 1A 0A}) 여부 검사. */
    private static boolean isPng(byte[] b) {
        return b.length >= 8
                && (b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G'
                && (b[4] & 0xFF) == 0x0D && (b[5] & 0xFF) == 0x0A
                && (b[6] & 0xFF) == 0x1A && (b[7] & 0xFF) == 0x0A;
    }

    /**
     * 모델별 API 허용 길이 범위로 요청 초(durationSec)를 보정합니다.
     * 레거시 v1은 최소 5초, Kling 4.0 Flash는 3~20초, Kling 4.0 표준은 3~30초, Kling 4.5 Preview는 3~45초를 지원합니다.
     */
    private static int clampDurationSec(int requestedSec, boolean pathBased, boolean isFlash, boolean isKling45) {
        if (!pathBased) {
            return Math.max(5, requestedSec);
        }
        int maxSec = isKling45 ? 45 : (isFlash ? 20 : 30);
        return Math.max(3, Math.min(maxSec, requestedSec));
    }

    // ==========================================================================
    // 8. Kling 비동기 작업 제출 · 상태 폴링 · 재개(Resume) · 실과금(billing) 파싱
    // ==========================================================================

    /**
     * Kling 영상 생성 작업을 비동기 제출하고 외부 작업 ID({@code task_id} / {@code id})를 반환합니다.
     * 동시 생성 한도(5건, HTTP 429 또는 Kling 코드 1302·1303)에 걸리면 최대 3회까지 선형 백오프 재시도합니다.
     */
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

    /** Kling 4.0({@code GET /tasks?task_ids={id}})과 레거시 v1({@code GET {submitPath}/{id}}) 상태 조회 URL을 조합합니다. */
    private static String buildPollUrl(String baseUrl, String submitPath, String taskId, boolean pathBased) {
        String encodedTaskId = URLEncoder.encode(taskId, StandardCharsets.UTF_8);
        return pathBased
                ? baseUrl + "/tasks?task_ids=" + encodedTaskId
                : baseUrl + submitPath + "/" + encodedTaskId;
    }

    /**
     * 제출된 Kling 비동기 작업이 완료·실패할 때까지 주기적으로 상태를 폴링합니다.
     *
     * <p>핵심 운영 설계:
     * <ul>
     *   <li><b>하트비트 갱신</b>: 장기 렌더링 중 워커 좀비 잡 오판을 막기 위해 60초마다 {@code tracker.onPollHeartbeat()} 호출</li>
     *   <li><b>매 폴링 인증 재발급</b>: 레거시 HS256 JWT(유효 30분) 만료를 막기 위해 회차마다 최신 인증 헤더 생성</li>
     *   <li><b>일시 오류 내성</b>: HTTP 429/5xx, 코드 1302/1303, 네트워크 IO/JSON 오류는 연속 3회까지 재시도하고 정상 응답 시 카운터 리셋</li>
     *   <li><b>이중 과금 차단</b>: {@code resuming=true}일 때도 작업 부재/만료(400·404·410, 코드 1200~1203, 응답 배열 누락)나
     *       명시적 실패({@code failed/error/canceled})일 때만 {@link KlingTaskNotReusableException}을 던져 재제출을 허용합니다.
     *       네트워크 장애·타임아웃·미확인 오류 코드는 일반 예외로 남겨 중복 제출을 원천 차단합니다.</li>
     * </ul>
     *
     * @param resuming 이전 시도에서 저장해 둔 작업을 이어받는 중이면 true.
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

    /** Kling 4.0 `GET /tasks` 배열 응답에 요청한 {@code taskId}가 실제로 포함되어 있는지 확인합니다. */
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

    /** {@code data[]} 배열에서 현재 폴링 중인 {@code taskId}와 일치하는 항목을 찾아 반환합니다 (미일치 시 첫 항목 폴백). */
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

    /** Kling 4.0({@code outputs[type=video].url}) 및 레거시 v1 응답의 여러 경로에서 생성 영상 다운로드 URL을 추출합니다. */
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

    /** Kling 오류 코드(인증·유닛 소진·미지원 모델·안전 정책 차단·동시 한도·IP Allowlist)를 운영자 친화적 한국어 메시지로 변환합니다. */
    private static String formatKlingError(String prefix, int httpStatus, int klingCode, String klingMsg) {
        String detail = switch (klingCode) {
            case 1000, 1001, 1002, 1003, 1004 ->
                    "Kling API 인증에 실패했습니다. 신규 API Key(KLING_API_KEY)를 확인해 주세요.";
            case 1102 ->
                    "Kling API 리소스 패키지(유닛)가 소진되었거나 만료되었습니다.";
            case 1103 ->
                    "현재 계정의 리소스 패키지에서 지원하지 않는 모델입니다. (Trial 패키지는 kling-4.5-preview / kling-4.0 / kling-4.0-flash 전용)";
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

    /** 외부 API 오류 메시지의 제어문자·널바이트를 제거하고 200자 이내로 정제해 로그 인젝션 및 DB 컬럼 초과를 방지합니다. */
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

    /** 비정상/HTML 오류 응답도 예외 없이 다루기 위해 실패 시 null을 반환하는 관대한 JSON 파서. */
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

    // ==========================================================================
    // 9. 외부 생성 영상 다운로드 · SSRF/DNS 사설 IP 차단 · 컨테이너 매직 바이트 검증
    // ==========================================================================

    /**
     * 외부 MP4를 힙에 전체 적재하지 않고 임시 파일로 직접 스트리밍 저장합니다 (QA13 P2-13 OOM 방어 + SSRF 방어).
     *
     * <p>검증 순서: 매 리다이렉트 홉마다 {@link #validateDownloadUri(URI)}로 HTTPS·DNS 사설 IP 차단 →
     * {@link BoundedHttpReader#sendToFile}로 100MB 상한 스트리밍 → 최소 크기(12B) 및 비정상 Content-Type 차단 →
     * MP4/WebM 컨테이너 매직 바이트 확인 → 최종 대상 경로로 원자적 이동({@code REPLACE_EXISTING}).
     * 도중 실패 시 {@code finally}에서 임시 파일을 반드시 삭제합니다.
     */
    void downloadVideoToStorage(String videoUrl, String clipKey) {
        URI initialUri = parseUriSafe(videoUrl, "영상 다운로드 URL");
        Path target = storageService.resolveManagedPath(clipKey);
        int maxAttempts = 3;
        Exception lastNetworkError = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            URI currentUri = initialUri;
            Path tmp = null;
            try {
                Files.createDirectories(target.getParent());
                tmp = Files.createTempFile(target.getParent(), "kling-dl-", ".tmp");
                for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
                    validateDownloadUri(currentUri);
                    HttpRequest req = HttpRequest.newBuilder(currentUri)
                            .timeout(Duration.ofSeconds(Math.max(30, aiProperties.getKling().getTimeoutSeconds())))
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
                lastNetworkError = e;
                log.warn("Video download error (attempt {}/{}): {}", attempt, maxAttempts, e.getMessage());
                if (attempt < maxAttempts) {
                    try {
                        Thread.sleep(1500L * attempt);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("영상 다운로드 재시도가 중단되었습니다.", ie);
                    }
                }
            } finally {
                if (tmp != null) {
                    try {
                        Files.deleteIfExists(tmp);
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        throw new IllegalStateException("영상 다운로드 중 오류가 발생했습니다.", lastNetworkError);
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

    /**
     * 영상 다운로드 URL에 대한 SSRF 사전 검증을 수행합니다.
     * 허용 스킴(운영 기본 HTTPS 전용), URL 자격증명({@code user:pass@}) 차단,
     * 호스트 DNS 해석 결과의 모든 IP가 사설·루프백·클라우드 메타데이터 대역이 아닌지 전수 검사합니다.
     * 로컬 모의 서버 테스트에서만 {@code allowPrivateDownloadUrls=true}로 우회할 수 있습니다.
     */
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

    /**
     * 주어진 {@link InetAddress}가 SSRF 공격에 악용될 수 있는 내부망·특수 대역인지 판별합니다.
     * IPv4 사설/루프백/CGNAT/링크로컬(클라우드 메타데이터)뿐 아니라 IPv6 ULA, Teredo, 6to4, NAT64,
     * IPv4-mapped({@code ::ffff:0:0/96}) 등 우회 인코딩까지 빠짐없이 차단합니다.
     */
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

    /** 다운로드된 파일 선두 12바이트를 읽어 실제 MP4/MOV({@code ftyp}) 또는 WebM/Matroska(EBML) 영상인지 검증합니다. */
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

    /** 원시 IPv4 4바이트가 사설·루프백·CGNAT·링크로컬/클라우드 메타데이터·예약 대역에 속하는지 검사합니다. */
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

    /** 빈 문자열이나 잘못된 문법의 URL을 명확한 한국어 예외 메시지로 감싸 파싱합니다. */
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

    // ==========================================================================
    // 10. 인증 헤더 발급 (Kling 4.0 Bearer / 레거시 v1 HS256 JWT) 및 보조 유틸리티
    // ==========================================================================

    /** 현재 설정된 기본 모델 기준으로 Authorization 헤더를 생성합니다 (단위 테스트·기본 호출용). */
    String resolveAuthHeader() {
        return resolveAuthHeader(AiPipelineProperties.KlingProperties.isPathBasedModel(
                aiProperties.getKling().getModel()));
    }

    /**
     * 대상 API 프로토콜에 맞는 {@code Authorization} 헤더 값을 발급합니다.
     * <ul>
     *   <li><b>Kling 4.0 / 4.0 Flash ({@code pathBased=true})</b>: 신규 {@code KLING_API_KEY}를 {@code Bearer} 토큰으로 직접 사용
     *       (구 AK/SK는 신규 경로에서 거부되므로 누락 시 즉시 명시적 안내 예외 발생)</li>
     *   <li><b>레거시 {@code /v1/} ({@code pathBased=false})</b>: {@code KLING_ACCESS_KEY}/{@code KLING_SECRET_KEY}가 있으면
     *       HS256 JWT를 실시간 서명하고, 없을 때만 API Key Bearer로 폴백</li>
     * </ul>
     */
    /**
     * 구조화 {@code proposal_scenes.speaker} 우선 판별(BUG-3 수정) + 레거시 영문 문자열 폴백.
     */
    private static String resolveStructuredSpeakerKey(ProposalSceneDto sc, String rawVisual, boolean anyTwoPerson) {
        // 명시적으로 지정된 화자(A/B)는 영문 지시문 내 일반 행동 표현보다 최우선으로 존중합니다.
        String spk = sc.speaker() == null ? "" : sc.speaker().trim().toUpperCase(Locale.ROOT);
        if ("A".equals(spk) || "B".equals(spk)) {
            return spk;
        }
        String lowerRaw = rawVisual == null ? "" : rawVisual.toLowerCase(Locale.ROOT);
        if (sc.sceneNo() <= 1
                || lowerRaw.contains("off-screen narrator")
                || lowerRaw.contains("without speaking")
                || lowerRaw.contains("without looking at the camera")
                || lowerRaw.contains("without staring at")
                || lowerRaw.contains("absorbed in")
                || lowerRaw.contains("nobody on screen talks")) {
            return "VO";
        }
        if ("NARRATOR".equals(spk) || "VO".equals(spk) || "ACTION_VO".equals(spk)) {
            return "VO";
        }
        if (!anyTwoPerson) {
            return "A";
        }
        // "Speaker A asks Speaker B" 이중 언급 오탐 방지를 위해 화자 선언 위치 우선 비교
        int idxA = lowerRaw.indexOf("speaker a");
        int idxB = lowerRaw.indexOf("speaker b");
        if (idxB >= 0 && (idxA < 0 || idxB < idxA)) {
            return "B";
        }
        if (idxA >= 0) {
            return "A";
        }
        return (sc.sceneNo() % 2 == 1) ? "B" : "A";
    }

    /** v6.0: IT/컴퓨터/게임/전기전자/건축 실습실 문맥일 때만 모니터 3D 그래픽 힌트를 활성화(조리·행정·뷰티 세미나실 오주입 차단). */
    public static boolean isTechMonitorLabContext(String refDesc, List<ProposalSceneDto> scenes) {
        StringBuilder sb = new StringBuilder();
        if (refDesc != null) sb.append(refDesc).append(' ');
        if (scenes != null) {
            for (ProposalSceneDto sc : scenes) {
                if (sc == null) continue;
                if (sc.label() != null) sb.append(sc.label()).append(' ');
                if (sc.narrationKo() != null) sb.append(sc.narrationKo()).append(' ');
                if (sc.visualPromptEn() != null) sb.append(sc.visualPromptEn()).append(' ');
            }
        }
        String ctx = sb.toString().toLowerCase(Locale.ROOT);
        return ctx.contains("컴퓨터") || ctx.contains("컴공") || ctx.contains("코딩") || ctx.contains("소프트웨어")
                || ctx.contains("3d") || ctx.contains("게임") || ctx.contains("iot") || ctx.contains("아두이노")
                || ctx.contains("예지관") || ctx.contains("전기") || ctx.contains("전자") || ctx.contains("건축")
                || ctx.contains("computer") || ctx.contains("workstation") || ctx.contains("coding")
                || ctx.contains("circuit") || ctx.contains("3d model");
    }

    private static final Pattern WEARING_OUTFIT_PATTERN = Pattern.compile(
            "(?i)wearing\\s+((?:a\\s+|an\\s+)?[a-z0-9\\s-]{6,75}?(?:cardigan|jacket|sweater|knitwear|shirt|blouse|hoodie|trench|coat|vest|apron|top|outfit|attire)(?:\\s+(?:over|with)\\s+[a-z0-9\\s-]{4,35})?)");

    /**
     * v6.0: 시안 전체에서 주인공의 잠금 무지 의상 1벌을 추출(또는 학과 DNA 기본 의상 폴백)해
     * Cut 3 등 배경 @ref 사진 속 타인의 티셔츠 색으로 의상이 바뀌는 드리프트를 원천 차단합니다.
     */
    public static String resolveLockedProtagonistWardrobe(List<ProposalSceneDto> scenes) {
        StringBuilder joined = new StringBuilder();
        if (scenes != null) {
            for (ProposalSceneDto sc : scenes) {
                if (sc == null) continue;
                if (sc.visualPromptEn() != null) {
                    Matcher m = WEARING_OUTFIT_PATTERN.matcher(sc.visualPromptEn());
                    if (m.find()) {
                        String found = m.group(1).replaceAll("\\s+", " ").trim();
                        if (found.length() >= 8) {
                            return found + ", zero chest logos or patches";
                        }
                    }
                    joined.append(sc.visualPromptEn()).append(' ');
                }
                if (sc.narrationKo() != null) joined.append(sc.narrationKo()).append(' ');
            }
        }
        return CnsuDepartmentDnaCatalog.resolve(joined.toString()).authenticWardrobeEn();
    }

    /** 참조 사진 설명을 영문 Kling 프롬프트에 안전하게 끼워 넣을 수 있도록 제어문자·따옴표 제거 및 90자 제한. */
    private static String sanitizeRefDescription(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String clean = raw.replaceAll("[\\r\\n\\u0000-\\u001F\"\\[\\]()]+", " ")
                .replaceAll("\\s+", " ").trim();
        return clean.length() > 90 ? clean.substring(0, 90).trim() : clean;
    }

    /** Kling 4.0 Bearer 인증 헤더를 발급합니다 (레거시 v1 AK/SK JWT 제거). */
    String resolveAuthHeader(boolean pathBased) {
        String apiKey = aiProperties.getKling().getApiKey();
        if (apiKey != null && !apiKey.isBlank()) {
            return "Bearer " + apiKey.trim();
        }
        throw new IllegalStateException("Kling 4.0 / 4.0 Flash API는 KLING_API_KEY(Bearer) 설정이 필요합니다.");
    }

    /** Kling 다운로드 URL 경로에서 원본 파일명을 안전 문자만 남겨 추출합니다 (운영 추적 로그 기록용). */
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

    /** 후보 문자열 중 첫 번째 non-blank 값을 트림해 반환하고 모두 비어 있으면 null을 반환합니다. */
    private static String firstNonBlank(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isBlank()) {
                return c.trim();
            }
        }
        return null;
    }

    /** 폴링 완료 결과 내부 전달 레코드 (생성 영상 URL, 실제 USD 과금액, 과금 요약 문자열). */
    private record PollResult(String videoUrl, BigDecimal actualCostUsd, String billingSummary) {}

    /**
     * 이어받으려던 작업이 없거나 만료·실패로 끝나 새로 제출해야 할 때만 쓰는 전용 예외.
     * 네트워크 오류 등 원인이 불확실한 일반 {@link IllegalStateException}과 분리해 이중 과금을 방지합니다.
     */
    static final class KlingTaskNotReusableException extends IllegalStateException {
        KlingTaskNotReusableException(String message) {
            super(message);
        }
    }

    /** {@code billing[]} 파싱 결과 내부 레코드 (USD 환산 총액, 운영 요약 라벨). */
    private record BillingInfo(BigDecimal costUsd, String summary) {}
}
