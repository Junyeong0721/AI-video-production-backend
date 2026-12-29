package kr.cnsu.shortsapi.ai.service;

import java.io.ByteArrayOutputStream;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;
import kr.cnsu.shortsapi.ai.adapter.BoundedHttpReader;
import kr.cnsu.shortsapi.ai.config.AiPipelineProperties;
import kr.cnsu.shortsapi.common.enums.AspectRatioCode;
import kr.cnsu.shortsapi.common.enums.BgmPresetCode;
import kr.cnsu.shortsapi.common.enums.CinemaColorLook;
import kr.cnsu.shortsapi.common.enums.SubtitleStyleCode;
import kr.cnsu.shortsapi.common.enums.TvcfTemplateCode;
import kr.cnsu.shortsapi.common.enums.VideoResolution;
import kr.cnsu.shortsapi.request.dto.ProposalSceneDto;
import kr.cnsu.shortsapi.request.dto.SubtitleCueDto;
import kr.cnsu.shortsapi.storage.service.MediaStorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * Step 2 TVCF 3-Layer 모션그래픽·인물 분리(RVM)·효과음(SFX) 통합 오케스트레이터 (v2.0).
 *
 * <p>Kling 단독 사용 대비 충남도립대학교 스튜디오만의 결정적 차별점인
 * <b>UNICON·살목지급 TVCF 후반 제작 파이프라인</b>을 $0 오픈소스 로컬 스택으로 자동 실행합니다:</p>
 * <ol>
 *   <li><b>모션 스펙 자동 기획({@link #buildEffectiveMotionSpec})</b>: 요청 제목·학과·선택 팩트·컷별 대본에서
 *       템플릿별 최적 키네틱 타이포 비트({@code beats[]})와 브랜드 악센트 컬러를 자동 구성합니다.</li>
 *   <li><b>인물 전경 알파 매트 추출(학교 RTX 4090 {@code rvm-worker})</b>: {@code neon_pop}/{@code studio_frame} 등
 *       Subject-Behind-Text 템플릿일 때 {@code -raw.mp4}에서 {@code -matte.mp4}를 추출·캐싱합니다.</li>
 *   <li><b>투명 알파 한글 키네틱 모션 렌더링({@code remotion-worker})</b>: {@code behind.webm} + {@code front.webm}
 *       2개 알파 레이어를 내장 한글 시네마 폰트로 렌더링합니다.</li>
 *   <li><b>FFmpeg 단일 패스 CRF 17 합성</b>: 원본 + Behind + RVM Alphamerge 인물 전경 + Front + 9종 ASS 자막 +
 *       6종 SFX 믹싱 + 2.5초 공식 엔딩카드를 단 1회 인코딩으로 마스터링합니다.</li>
 * </ol>
 *
 * <p><b>우아한 폴백(Graceful Degradation):</b> Remotion/RVM 사이드카 컨테이너가 일시 오프라인이어도
 * 제작 전체가 실패하지 않고 가용 레이어(SFX + 9종 ASS 자막 + 공식 엔딩카드)만으로 고화질 완결합니다.</p>
 */
@Service
public class TvcfMotionOrchestratorService {

    private static final Logger log = LoggerFactory.getLogger(TvcfMotionOrchestratorService.class);
    // v6.0: 1080p 30초 ProRes 4444 투명 알파 오버레이 수용 여유 상향
    private static final long MAX_OVERLAY_BYTES = 320L * 1024 * 1024;
    private static final long MAX_MATTE_BYTES = 80L * 1024 * 1024;
    /** Remotion·MusicGen·MMAudio 병렬 Fan-out 전용 바운디드 데몬 풀 (v6.1: 무제한 스레드 폭증 방어) */
    private static final ExecutorService IO_FANOUT_POOL = new java.util.concurrent.ThreadPoolExecutor(
            4, 8, 60L, java.util.concurrent.TimeUnit.SECONDS,
            new java.util.concurrent.LinkedBlockingQueue<>(32),
            r -> {
                Thread t = new Thread(r, "tvcf-fanout-" + UUID.randomUUID().toString().substring(0, 6));
                t.setDaemon(true);
                return t;
            },
            new java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy());
    private static final Pattern STRICT_HEX_COLOR_RE = Pattern.compile("^#[0-9a-fA-F]{6}$");
    private static final Pattern STRICT_IPV4_RE = Pattern.compile(
            "^(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(?:\\.(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}$");

    private final AiPipelineProperties aiProperties;
    private final FfmpegVideoComposerService composerService;
    private final SfxLibraryService sfxLibraryService;
    private final MediaStorageService storageService;
    private final ObjectMapper objectMapper;
    private final SceneCutDetectorService sceneCutDetectorService;
    private final BgmAssetResolver bgmAssetResolver;
    private final HttpClient httpClient;

    @org.springframework.beans.factory.annotation.Autowired
    public TvcfMotionOrchestratorService(
            AiPipelineProperties aiProperties,
            FfmpegVideoComposerService composerService,
            SfxLibraryService sfxLibraryService,
            MediaStorageService storageService,
            ObjectMapper objectMapper,
            SceneCutDetectorService sceneCutDetectorService,
            BgmAssetResolver bgmAssetResolver
    ) {
        this.aiProperties = aiProperties;
        this.composerService = composerService;
        this.sfxLibraryService = sfxLibraryService;
        this.storageService = storageService;
        this.objectMapper = objectMapper;
        this.sceneCutDetectorService = sceneCutDetectorService;
        this.bgmAssetResolver = bgmAssetResolver;
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    /** 단위 테스트 하위 호환용 5-인자 생성자. */
    public TvcfMotionOrchestratorService(
            AiPipelineProperties aiProperties,
            FfmpegVideoComposerService composerService,
            SfxLibraryService sfxLibraryService,
            MediaStorageService storageService,
            ObjectMapper objectMapper
    ) {
        this(aiProperties, composerService, sfxLibraryService, storageService, objectMapper,
                new SceneCutDetectorService(aiProperties), null);
    }

    /** TVCF 합성 입력 번들. */
    public record TvcfRenderRequest(
            Long requestId,
            int version,
            String rawMasterKey,
            String existingMatteKey,
            TvcfTemplateCode template,
            Map<String, Object> motionSpecOverride,
            String title,
            String dept,
            List<String> selectedFacts,
            List<ProposalSceneDto> scenes,
            List<SubtitleCueDto> cues,
            SubtitleStyleCode subtitleStyle,
            boolean showWatermark,
            String watermarkText,
            boolean sfxEnabled,
            FfmpegVideoComposerService.EndingCardSpec endingCard,
            AspectRatioCode aspectRatio,
            VideoResolution resolution,
            int durationSec,
            BgmPresetCode bgmPresetOverride
    ) {
        public TvcfRenderRequest(
                Long requestId, int version, String rawMasterKey, String existingMatteKey,
                TvcfTemplateCode template, Map<String, Object> motionSpecOverride,
                String title, String dept, List<String> selectedFacts,
                List<ProposalSceneDto> scenes, List<SubtitleCueDto> cues,
                SubtitleStyleCode subtitleStyle, boolean showWatermark, String watermarkText,
                boolean sfxEnabled, FfmpegVideoComposerService.EndingCardSpec endingCard,
                AspectRatioCode aspectRatio, VideoResolution resolution, int durationSec
        ) {
            this(requestId, version, rawMasterKey, existingMatteKey, template, motionSpecOverride,
                    title, dept, selectedFacts, scenes, cues, subtitleStyle, showWatermark, watermarkText,
                    sfxEnabled, endingCard, aspectRatio, resolution, durationSec, null);
        }
    }

    /** TVCF 합성 결과: 최종 MP4 + 썸네일 + 클린 마스터 + 재사용 가능한 RVM 매트 키 + 확정된 모션 스펙 JSON + 시각컷 정밀 클램핑 자막. */
    public record TvcfRenderResult(
            String videoStorageKey,
            String videoPublicUrl,
            String thumbnailStorageKey,
            String rawMasterStorageKey,
            String matteVideoKey,
            Map<String, Object> resolvedMotionSpec,
            boolean usedRemotion,
            boolean usedRvmMatte,
            int sfxCount,
            List<SubtitleCueDto> resolvedCues
    ) {
        public TvcfRenderResult(
                String videoStorageKey, String videoPublicUrl, String thumbnailStorageKey,
                String rawMasterStorageKey, String matteVideoKey, Map<String, Object> resolvedMotionSpec,
                boolean usedRemotion, boolean usedRvmMatte, int sfxCount
        ) {
            this(videoStorageKey, videoPublicUrl, thumbnailStorageKey, rawMasterStorageKey,
                    matteVideoKey, resolvedMotionSpec, usedRemotion, usedRvmMatte, sfxCount, List.of());
        }
    }

    /**
     * 클린 마스터({@code -raw.mp4})를 기반으로 TVCF 모션그래픽 + RVM 인물 분리 + SFX + ASS 자막을 단일 패스 합성합니다.
     */
    public Optional<TvcfRenderResult> renderTvcfMaster(TvcfRenderRequest req) {
        if (req == null || req.rawMasterKey() == null || req.rawMasterKey().isBlank()
                || storageService.sizeBytes(req.rawMasterKey()) <= 256L
                || !composerService.isFfmpegAvailable()) {
            return Optional.empty();
        }
        long tStart = System.nanoTime();
        Path rawPath = storageService.resolveManagedPath(req.rawMasterKey());
        int[] fallbackDims = req.aspectRatio() == AspectRatioCode.PORTRAIT_9_16
                ? (req.resolution() == VideoResolution.P1080 ? new int[] { 1080, 1920 } : new int[] { 720, 1280 })
                : (req.resolution() == VideoResolution.P1080 ? new int[] { 1920, 1080 } : new int[] { 1280, 720 });
        double actualDur = composerService.probeClipDurationSec(rawPath, Math.max(5, req.durationSec()));
        double nativeFps = composerService.probeVideoFps(rawPath, 24.0);

        // v6.0: 동일 -raw.mp4에 대한 scdet 시각 컷 경계가 이미 캐시되어 있으면 전체 디코딩 1패스 생략!
        int expectedCuts = (req.cues() != null && !req.cues().isEmpty())
                ? req.cues().size()
                : (req.scenes() != null && !req.scenes().isEmpty() ? req.scenes().size() : Math.max(2, req.durationSec() / 5));
        List<Double> cachedVisualCuts = extractCachedVisualCuts(req.motionSpecOverride(), req.rawMasterKey());
        List<Double> visualCuts = cachedVisualCuts != null
                ? cachedVisualCuts
                : (sceneCutDetectorService != null
                        ? sceneCutDetectorService.detectAlignedCutBoundaries(rawPath, actualDur, expectedCuts)
                        : List.of());
        List<SubtitleCueDto> visualClampedCues = SubtitleTimingAlignerService.clampCuesToVisualBoundaries(
                req.cues(), visualCuts, actualDur);

        TvcfTemplateCode template = req.template() == null ? TvcfTemplateCode.NONE : req.template();
        Map<String, Object> spec = buildEffectiveMotionSpec(
                template, req.motionSpecOverride(), req.title(), req.dept(),
                req.selectedFacts(), req.scenes(), visualClampedCues, req.durationSec(), visualCuts, actualDur);
        spec.put("visualCutsRawKey", req.rawMasterKey());
        spec.put("visualCuts", visualCuts);
        CinemaColorLook resolvedColorLook = resolveEffectiveColorLook(template, spec);
        boolean upscaleTo1080p = resolveEffectiveUpscale1080p(req.resolution(), spec);
        spec.put("colorLook", resolvedColorLook.getCode());
        spec.put("upscaleTo1080p", upscaleTo1080p);

        // v3.0: 720p Kling 생성본을 1080p Lanczos+CAS로 마스터링할 때는 Remotion 타이포·엔딩카드도 네이티브 1080p로 렌더링!
        int[] targetDims = upscaleTo1080p
                ? (req.aspectRatio() == AspectRatioCode.PORTRAIT_9_16 ? new int[] { 1080, 1920 } : new int[] { 1920, 1080 })
                : fallbackDims;

        // v5.0: 템플릿이 NONE(자막·클린 마스터 전용)이어도 사용자가 선택한 시네마 색보정·1080p CAS·MusicGen 덕킹 BGM·
        // MMAudio Foley·Remotion 애니메이션 엔딩카드를 100% 동일 품질로 적용합니다! (Remotion 모션 타이포와 RVM 매팅만 생략)
        String matteKey = req.existingMatteKey();
        Path mattePath = (matteKey != null && !matteKey.isBlank() && storageService.sizeBytes(matteKey) > 256L)
                ? storageService.resolveManagedPath(matteKey) : null;

        // 1) Subject-Behind-Text 템플릿 + 기존 매트 미존재 시 RTX 4090 RVM 워커 호출
        if (template != TvcfTemplateCode.NONE && template.usesBehindSubjectLayer() && mattePath == null) {
            String generatedMatteKey = requestRvmMatte(rawPath);
            if (generatedMatteKey != null) {
                matteKey = generatedMatteKey;
                mattePath = storageService.resolveManagedPath(generatedMatteKey);
            }
        }
        // v3.1.3 / v7.1 RVM 아트디렉터 자동 배치:
        // - 매트가 있으면 상단 중앙(y=7..25%)에 인물 머리가 >=13% 걸치는 컷만 우상단 에디토리얼 플로팅 카드(front_side)로 전환
        // - 매트가 없는 환경(RVM 워커 오프라인 등)에서는 인물 분리 없이 중앙 상단 거대 타이포가 인물 얼굴/이마를 덮지 않도록
        //   StudioFrame/NeonPop의 기본 비트를 깔끔한 우상단 플로팅 카드(front_side)로 자동 안전 배치하고 빈 behind 패스 생략!
        if (template != TvcfTemplateCode.NONE && template.usesBehindSubjectLayer() && spec.get("beats") instanceof List<?> rawBeatList) {
            for (int bi = 0; bi < rawBeatList.size(); bi++) {
                if (rawBeatList.get(bi) instanceof Map<?, ?> bm) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> beatMap = (Map<String, Object>) bm;
                    if (mattePath != null) {
                        double bStart = toDouble(beatMap.get("startSec"), bi * 3.0);
                        double bEnd = toDouble(beatMap.get("endSec"), Math.min(actualDur, bStart + 4.0));
                        double probeAt = Math.min(Math.max(0.2, actualDur - 0.3), bStart + Math.min(1.1, Math.max(0.3, (bEnd - bStart) * 0.35)));
                        double cover = composerService.probeMatteTopCenterCoverage(mattePath, probeAt);
                        String placement = cover >= 0.13 ? "front_side" : "behind_top";
                        beatMap.put("placement", placement);
                        if ("front_side".equals(placement)) {
                            log.info("RVM art-director: beat #{} top-center subject occlusion={}% at {}s -> adaptive front_side card",
                                    bi + 1, Math.round(cover * 100), String.format(Locale.US, "%.2f", probeAt));
                        }
                    } else if ((template == TvcfTemplateCode.STUDIO_FRAME || template == TvcfTemplateCode.NEON_POP)
                            && (beatMap.get("placement") == null || String.valueOf(beatMap.get("placement")).isBlank())) {
                        beatMap.put("placement", "front_side");
                    }
                }
            }
        }

        // v6.0: StudioFrame/NeonPop에서 모든 비트가 front_side이면 behind 레이어는 100% 빈 투명 화면이므로
        // Remotion behind 렌더 및 FFmpeg RVM alphamerge 패스를 통째로 생략해 25~60초 절감!
        boolean needsBehindLayer = template != TvcfTemplateCode.NONE
                && template.usesBehindSubjectLayer()
                && hasAnyBehindLayerContent(template, spec);
        spec.put("behindLayerSkipped", template.usesBehindSubjectLayer() && !needsBehindLayer);
        if (template.usesBehindSubjectLayer() && !needsBehindLayer) {
            log.info("v6.0 fast-path: skipped empty behind layer (all beats front_side) for req #{} v{}",
                    req.requestId(), req.version());
        }

        // 2) v6.0 병렬 Fan-out: Remotion(behind/front/endingCard) + MusicGen BGM + MMAudio Foley를 동시 실행!
        List<Double> audioEnvelope = template != TvcfTemplateCode.NONE
                ? composerService.extractAudioEnergyEnvelope(rawPath, 10)
                : List.of();
        Path behindTmp = null;
        Path frontTmp = null;
        Path endingCardTmp = null;
        Path foleyTmp = null;
        boolean usedRemotion = false;
        try {
            final Map<String, Object> baseProps;
            if (template != TvcfTemplateCode.NONE) {
                baseProps = new LinkedHashMap<>(spec);
                baseProps.put("template", template.getCode());
                baseProps.put("width", targetDims[0]);
                baseProps.put("height", targetDims[1]);
                baseProps.put("fps", (int) Math.round(nativeFps));
                baseProps.put("durationSec", actualDur);
                if (!audioEnvelope.isEmpty()) {
                    baseProps.put("audioEnvelope", audioEnvelope);
                }
                if (visualCuts != null && !visualCuts.isEmpty()) {
                    baseProps.put("cutPointsSec", visualCuts);
                }
            } else {
                baseProps = null;
            }

            CompletableFuture<Path> behindFuture = needsBehindLayer
                    ? CompletableFuture.supplyAsync(() -> {
                        Map<String, Object> behindProps = new LinkedHashMap<>(baseProps);
                        behindProps.put("layer", "behind");
                        return requestRemotionLayer(behindProps, "behind");
                    }, IO_FANOUT_POOL)
                    : CompletableFuture.completedFuture(null);

            CompletableFuture<Path> frontFuture = (template != TvcfTemplateCode.NONE)
                    ? CompletableFuture.supplyAsync(() -> {
                        Map<String, Object> frontProps = new LinkedHashMap<>(baseProps);
                        frontProps.put("layer", "front");
                        return requestRemotionLayer(frontProps, "front");
                    }, IO_FANOUT_POOL)
                    : CompletableFuture.completedFuture(null);

            final String resolvedAccent = String.valueOf(spec.getOrDefault("accentColor", "#E8D28A"));
            final int fpsInt = (int) Math.round(nativeFps);
            CompletableFuture<Path> endingFuture = (req.endingCard() != null && req.endingCard().enabled())
                    ? CompletableFuture.supplyAsync(() -> requestRemotionEndingCard(
                            req.endingCard(), targetDims[0], targetDims[1], fpsInt, resolvedAccent), IO_FANOUT_POOL)
                    : CompletableFuture.completedFuture(null);

            CompletableFuture<Path> bgmFuture = (bgmAssetResolver != null
                    && req.bgmPresetOverride() != null && req.bgmPresetOverride() != BgmPresetCode.NONE)
                    ? CompletableFuture.supplyAsync(() -> {
                        List<String> narrations = visualClampedCues == null ? List.of() : visualClampedCues.stream()
                                .map(SubtitleCueDto::text)
                                .filter(t -> t != null && !t.isBlank())
                                .toList();
                        Path resolved = bgmAssetResolver.resolveForRequest(new BgmAssetResolver.BgmCompositionRequest(
                                req.requestId(), req.version(), req.bgmPresetOverride(),
                                req.title(), req.dept(),
                                req.selectedFacts() == null ? "" : String.join(", ", req.selectedFacts()),
                                Math.max(10, req.durationSec()), narrations));
                        if (resolved != null) {
                            log.info("Resolved $0 TVCF MusicGen sidechain BGM ({}) -> {}",
                                    req.bgmPresetOverride().getCode(), resolved.getFileName());
                        }
                        return resolved;
                    }, IO_FANOUT_POOL)
                    : CompletableFuture.completedFuture(null);

            boolean hasSpokenCues = visualClampedCues != null && visualClampedCues.stream()
                    .anyMatch(c -> c != null && c.text() != null && !c.text().isBlank());
            boolean allowFoley = shouldApplyMmaudioFoley(spec, hasSpokenCues);
            boolean visualSyncMode = !hasSpokenCues;
            CompletableFuture<Path> foleyFuture = allowFoley
                    ? CompletableFuture.supplyAsync(() -> requestMmaudioFoley(
                            rawPath, req.dept(), req.title(), actualDur, visualSyncMode), IO_FANOUT_POOL)
                    : CompletableFuture.completedFuture(null);

            behindTmp = behindFuture.join();
            frontTmp = frontFuture.join();
            endingCardTmp = endingFuture.join();
            Path tvcfBgmPath = bgmFuture.join();
            foleyTmp = foleyFuture.join();
            usedRemotion = (behindTmp != null || frontTmp != null);

            if (allowFoley && foleyTmp != null) {
                spec.put("foleyApplied", true);
                spec.put("foleyMode", visualSyncMode ? "visual" : "ambient");
            } else if (!allowFoley && hasSpokenCues) {
                spec.put("foleyApplied", false);
                spec.put("foleyMode", "skipped_talking_clean");
            }

            List<FfmpegVideoComposerService.SfxTrigger> sfxTriggers = (template != TvcfTemplateCode.NONE && req.sfxEnabled())
                    ? buildSfxTriggersForSpec(template, spec, actualDur)
                    : List.of();

            // 4) 단일 패스 FFmpeg v6.0 시네마 마스터링 (1080p CAS + 시네마 LUT + 3-Layer + ASS + SFX + BGM + Foley + 엔딩카드 1-Pass)
            Optional<FfmpegVideoComposerService.SubtitleRecomposeResult> composed =
                    composerService.composeTvcfLayers(new FfmpegVideoComposerService.TvcfCompositeRequest(
                            req.requestId(),
                            req.version(),
                            req.rawMasterKey(),
                            behindTmp,
                            behindTmp != null ? mattePath : null,
                            frontTmp,
                            req.subtitleStyle(),
                            req.showWatermark(),
                            req.watermarkText(),
                            visualClampedCues,
                            sfxTriggers,
                            req.endingCard(),
                            req.aspectRatio(),
                            req.resolution(),
                            req.durationSec(),
                            endingCardTmp,
                            tvcfBgmPath,
                            resolvedColorLook,
                            upscaleTo1080p,
                            foleyTmp
                    ));
            long elapsedMs = (System.nanoTime() - tStart) / 1_000_000L;
            log.info("TVCF v6.0 renderTvcfMaster req #{} v{} finished in {}ms (template={}, behind={}, front={}, ending={}, bgm={})",
                    req.requestId(), req.version(), elapsedMs, template.getCode(),
                    behindTmp != null, frontTmp != null, endingCardTmp != null, tvcfBgmPath != null);
            final String finalMatteKey = matteKey;
            final boolean finalUsedRemotion = usedRemotion;
            final boolean finalUsedRvm = mattePath != null && behindTmp != null;
            final int sfxCount = sfxTriggers.size();
            return composed.map(r -> new TvcfRenderResult(
                    r.videoStorageKey(), r.videoPublicUrl(), r.thumbnailStorageKey(),
                    r.rawMasterStorageKey(), finalMatteKey, spec,
                    finalUsedRemotion, finalUsedRvm, sfxCount, visualClampedCues));
        } finally {
            deleteQuietly(behindTmp);
            deleteQuietly(frontTmp);
            deleteQuietly(endingCardTmp);
            deleteQuietly(foleyTmp);
        }
    }

    /**
     * 템플릿과 컷별 대본/제목/학과 정보를 바탕으로 Remotion·프론트엔드 공용 {@code motionSpec} JSON 맵을 구성합니다.
     */
    public Map<String, Object> buildEffectiveMotionSpec(
            TvcfTemplateCode template,
            Map<String, Object> overrideSpec,
            String title,
            String dept,
            List<String> selectedFacts,
            List<ProposalSceneDto> scenes,
            List<SubtitleCueDto> cues,
            int durationSec
    ) {
        return buildEffectiveMotionSpec(
                template, overrideSpec, title, dept, selectedFacts, scenes, cues,
                durationSec, List.of(), Math.max(5.0, durationSec));
    }

    public Map<String, Object> buildEffectiveMotionSpec(
            TvcfTemplateCode template,
            Map<String, Object> overrideSpec,
            String title,
            String dept,
            List<String> selectedFacts,
            List<ProposalSceneDto> scenes,
            List<SubtitleCueDto> cues,
            int durationSec,
            List<Double> visualCuts,
            double actualDurationSec
    ) {
        TvcfTemplateCode safeTpl = template == null ? TvcfTemplateCode.NONE : template;
        Map<String, Object> out = new LinkedHashMap<>();
        String defaultAccent = switch (safeTpl) {
            case NEON_POP -> "#B4FF00";
            case STUDIO_FRAME -> "#38BDF8";
            case RELAY_GAME -> "#F59E0B";
            case CINEMA_TRAILER -> "#E8D28A";
            case NONE -> "#38BDF8";
        };
        String deptClean = (dept == null || dept.isBlank() || "충남도립대학교".equals(dept.trim()))
                ? "충남도립대학교" : "충남도립대학교 · " + dept.trim();
        out.put("template", safeTpl.getCode());
        out.put("deptBadge", readStr(overrideSpec, "deptBadge", deptClean));
        out.put("brandTitle", readStr(overrideSpec, "brandTitle", title == null || title.isBlank() ? "충남도립대학교" : title.trim()));
        String rawAccent = readStr(overrideSpec, "accentColor", defaultAccent);
        out.put("accentColor", STRICT_HEX_COLOR_RE.matcher(rawAccent).matches() ? rawAccent : defaultAccent);
        out.put("sfxEnabled", overrideSpec != null && overrideSpec.get("sfxEnabled") instanceof Boolean b ? b : true);
        if (overrideSpec != null && overrideSpec.get("colorLook") instanceof String cl && !cl.isBlank()) {
            out.put("colorLook", cl.trim());
        } else {
            out.put("colorLook", resolveEffectiveColorLook(safeTpl, overrideSpec).getCode());
        }
        if (overrideSpec != null && overrideSpec.get("upscaleTo1080p") instanceof Boolean up) {
            out.put("upscaleTo1080p", up);
        }
        if (overrideSpec != null && overrideSpec.get("foleyEnabled") instanceof Boolean fe) {
            out.put("foleyEnabled", fe);
        }
        if (overrideSpec != null && overrideSpec.get("endingCard") instanceof Map<?, ?> ecMap && !ecMap.isEmpty()) {
            Map<String, String> cleanEc = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : ecMap.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    String k = entry.getKey().toString().trim();
                    String v = entry.getValue().toString().trim();
                    if (!k.isEmpty() && !v.isEmpty()) {
                        cleanEc.put(k, v.length() > 100 ? v.substring(0, 100) : v);
                    }
                }
            }
            if (!cleanEc.isEmpty()) {
                out.put("endingCard", cleanEc);
            }
        }
        if (overrideSpec != null && overrideSpec.get("aspectRatio") instanceof String ar && !ar.isBlank()) {
            out.put("aspectRatio", ar.trim());
        }

        List<Map<String, Object>> beats = extractCustomBeats(overrideSpec);
        if (beats.isEmpty()) {
            beats = autoGenerateBeats(title, dept, selectedFacts, scenes, cues, Math.max(5, durationSec), visualCuts, actualDurationSec);
        }
        out.put("beats", beats);
        return out;
    }

    private List<Map<String, Object>> autoGenerateBeats(
            String title,
            String dept,
            List<String> selectedFacts,
            List<ProposalSceneDto> scenes,
            List<SubtitleCueDto> cues,
            int durationSec,
            List<Double> visualCuts,
            double actualDurationSec
    ) {
        List<Map<String, Object>> beats = new ArrayList<>();
        String cleanDept = (dept == null || dept.isBlank() || "충남도립대학교".equals(dept.trim()))
                ? "충남도립대학교" : dept.trim();
        double safeDur = Math.max(5.0, actualDurationSec > 1.0 ? actualDurationSec : durationSec);
        if (cues != null && !cues.isEmpty()) {
            int count = Math.min(6, cues.size());
            boolean hasExactVisualCuts = visualCuts != null && visualCuts.size() == count - 1;
            java.util.Set<String> usedHeadlines = new java.util.HashSet<>();
            for (int i = 0; i < count; i++) {
                SubtitleCueDto c = cues.get(i);
                String headline = extractTvcfAdHeadline(c.text(), c.sceneLabel(), i == 0 ? title : cleanDept, i);
                if (usedHeadlines.contains(headline)) {
                    headline = deduplicateBeatHeadline(headline, cleanDept, i, usedHeadlines);
                }
                usedHeadlines.add(headline);
                String subline = buildComplementarySubline(headline, cleanDept, c.sceneLabel(), i);
                // v2.1: FFmpeg scdet 시각 컷 전환 경계가 감지되면 타이포·Whoosh가 화면 전환 프레임에 정확히 꽂히도록 동기화!
                double startSec = hasExactVisualCuts
                        ? (i == 0 ? 0.15 : visualCuts.get(i - 1))
                        : Math.max(0.0, c.startSec());
                double endSec = hasExactVisualCuts
                        ? (i == count - 1 ? safeDur : visualCuts.get(i))
                        : Math.max(startSec + 1.0, c.endSec());
                Map<String, Object> b = new LinkedHashMap<>();
                b.put("startSec", Math.round(startSec * 100.0) / 100.0);
                b.put("endSec", Math.round(Math.max(startSec + 1.0, endSec) * 100.0) / 100.0);
                b.put("headline", headline);
                b.put("subline", subline);
                b.put("accentWord", pickAccentWord(headline, i));
                beats.add(b);
            }
            return beats;
        }
        if (scenes != null && !scenes.isEmpty()) {
            int count = Math.min(6, scenes.size());
            boolean hasExactVisualCuts = visualCuts != null && visualCuts.size() == count - 1;
            double cursor = 0.0;
            java.util.Set<String> usedHeadlines = new java.util.HashSet<>();
            for (int i = 0; i < count; i++) {
                ProposalSceneDto sc = scenes.get(i);
                double dur = sc.durationSec() != null && sc.durationSec() > 0 ? sc.durationSec() : 5.0;
                String headline = extractTvcfAdHeadline(sc.narrationKo(), sc.label(), i == 0 ? title : cleanDept, i);
                if (usedHeadlines.contains(headline)) {
                    headline = deduplicateBeatHeadline(headline, cleanDept, i, usedHeadlines);
                }
                usedHeadlines.add(headline);
                String subline = buildComplementarySubline(headline, cleanDept, sc.label(), i);
                double startSec = hasExactVisualCuts ? (i == 0 ? 0.15 : visualCuts.get(i - 1)) : cursor;
                double endSec = hasExactVisualCuts ? (i == count - 1 ? safeDur : visualCuts.get(i)) : (cursor + dur);
                Map<String, Object> b = new LinkedHashMap<>();
                b.put("startSec", Math.round(startSec * 100.0) / 100.0);
                b.put("endSec", Math.round(Math.max(startSec + 1.0, endSec) * 100.0) / 100.0);
                b.put("headline", headline);
                b.put("subline", subline);
                b.put("accentWord", pickAccentWord(headline, i));
                beats.add(b);
                cursor += dur;
            }
            return beats;
        }
        // 폴백 3-비트 TVCF 구성
        double slice = Math.max(3.0, safeDur / 3.0);
        String fact0 = (selectedFacts != null && !selectedFacts.isEmpty()) ? selectedFacts.get(0) : "등록금 0원 전액장학금";
        beats.add(Map.of("startSec", 0.3, "endSec", slice, "headline", extractTvcfAdHeadline(fact0, null, title, 0), "subline", fact0, "accentWord", "CNSU"));
        beats.add(Map.of("startSec", slice, "endSec", slice * 2, "headline", dept == null || dept.isBlank() ? "실무 중심 교육" : dept, "subline", "현장 맞춤형 전공 실습", "accentWord", "PRACTICE"));
        beats.add(Map.of("startSec", slice * 2, "endSec", safeDur, "headline", "2027 수시모집", "subline", "지금 바로 도전하세요", "accentWord", "2027"));
        return beats;
    }

    private List<FfmpegVideoComposerService.SfxTrigger> buildSfxTriggersForSpec(
            TvcfTemplateCode template,
            Map<String, Object> spec,
            double actualDurationSec
    ) {
        List<FfmpegVideoComposerService.SfxTrigger> triggers = new ArrayList<>();
        Object rawBeats = spec.get("beats");
        if (!(rawBeats instanceof List<?> list) || list.isEmpty()) {
            return triggers;
        }
        Path impactWav = sfxLibraryService.resolveSfxWav(SfxLibraryService.SfxType.IMPACT_SUB);
        Path whooshWav = sfxLibraryService.resolveSfxWav(SfxLibraryService.SfxType.WHOOSH);
        Path popWav = sfxLibraryService.resolveSfxWav(SfxLibraryService.SfxType.POP);
        Path riserWav = sfxLibraryService.resolveSfxWav(SfxLibraryService.SfxType.RISER);

        // v3.0: 본편 중간 차임은 배제하고, 첫 컷 임팩트 + 컷 전환 직전 0.55초 부드러운 시네마 라이저(gain 0.11) + 절제된 Whoosh/Pop으로 방송 호흡 완성
        for (int i = 0; i < list.size() && i < 6; i++) {
            if (!(list.get(i) instanceof Map<?, ?> m)) continue;
            double start = toDouble(m.get("startSec"), i * 5.0);
            if (start < 0.0 || start >= actualDurationSec - 0.3) continue;
            if (i == 0 && impactWav != null) {
                triggers.add(new FfmpegVideoComposerService.SfxTrigger(
                        impactWav, Math.max(0.10, start), template == TvcfTemplateCode.CINEMA_TRAILER ? 0.24 : 0.18));
            } else {
                if (i == 1 && riserWav != null && start >= 0.70) {
                    triggers.add(new FfmpegVideoComposerService.SfxTrigger(riserWav, Math.max(0.10, start - 0.55), 0.11));
                }
                if (template == TvcfTemplateCode.RELAY_GAME && popWav != null) {
                    triggers.add(new FfmpegVideoComposerService.SfxTrigger(popWav, Math.max(0.0, start - 0.08), 0.18));
                } else if (whooshWav != null) {
                    triggers.add(new FfmpegVideoComposerService.SfxTrigger(whooshWav, Math.max(0.0, start - 0.14), 0.14));
                }
            }
        }
        return triggers;
    }

    CinemaColorLook resolveEffectiveColorLook(TvcfTemplateCode template, Map<String, Object> spec) {
        if (spec != null && spec.get("colorLook") instanceof String s && !s.isBlank()) {
            if ("auto".equalsIgnoreCase(s.trim())) {
                return CinemaColorLook.defaultFor(template);
            }
            CinemaColorLook parsed = CinemaColorLook.from(s);
            if (parsed != null) {
                return parsed;
            }
        }
        String propLook = aiProperties != null && aiProperties.getTvcf() != null
                ? aiProperties.getTvcf().getDefaultColorLook() : "auto";
        if (propLook != null && !propLook.isBlank() && !"auto".equalsIgnoreCase(propLook.trim())) {
            CinemaColorLook parsed = CinemaColorLook.from(propLook);
            if (parsed != null) {
                return parsed;
            }
        }
        return CinemaColorLook.defaultFor(template);
    }

    private boolean resolveEffectiveUpscale1080p(VideoResolution resolution, Map<String, Object> spec) {
        if (resolution == VideoResolution.P1080) {
            return false;
        }
        if (spec != null && spec.get("upscaleTo1080p") instanceof Boolean b) {
            return b;
        }
        return aiProperties != null && aiProperties.getTvcf() != null && aiProperties.getTvcf().isUpscaleTo1080p();
    }

    /**
     * v3.1.2 스마트 Foley 게이팅:
     * <ul>
     *   <li>사용자가 {@code motionSpec.foleyEnabled}를 명시({@code true/false})하면 그 설정을 최우선 따릅니다.</li>
     *   <li>자동 모드에서는 <b>대사가 없는 B-roll/캠퍼스 투어/시설 쇼케이스 영상({@code !hasSpokenCues})</b>에만
     *       RTX 4090 MMAudio {@code mode=visual} 프레임 동기화 폴리를 자동 입힙니다.</li>
     *   <li>대사가 있는 토킹 TVCF는 Kling 4.0 네이티브 통합 오디오 + 방송 성우 EQ + 실키 핑크 라이저 조합이
     *       배경 바람 히스(hiss) 없이 압도적으로 선명하므로 기본적으로 MMAudio를 생략합니다.</li>
     * </ul>
     */
    boolean shouldApplyMmaudioFoley(Map<String, Object> spec, boolean hasSpokenCues) {
        if (spec != null && spec.get("foleyEnabled") instanceof Boolean explicit) {
            return explicit;
        }
        boolean globallyEnabled = aiProperties != null && aiProperties.getTvcf() != null && aiProperties.getTvcf().isFoleyEnabled();
        return globallyEnabled && !hasSpokenCues;
    }

    /**
     * Phase 3C: 학교 RTX 4090 로컬 오픈소스 MMAudio(44.1kHz Video-to-Audio Foley) 워커 호출 ($0 · 오프라인 시 우아한 폴백).
     * <p>발화 영상(Talking Head)에서는 {@code mode=ambient}로 호출해 Synchformer 입모양 판독에 의한
     * 영어 환각 잡음을 100% 원천 차단하고, 비발화 B-roll 영상에서는 {@code mode=visual}로 프레임 동기화 폴리를 생성합니다.</p>
     */
    private Path requestMmaudioFoley(Path rawVideoPath, String dept, String title, double durationSec, boolean visualSyncMode) {
        if (aiProperties == null || aiProperties.getTvcf() == null) {
            return null;
        }
        URI uri = resolveSafeInternalUri(aiProperties.getTvcf().getFoleyApiUrl());
        if (uri == null || rawVideoPath == null || !Files.isRegularFile(rawVideoPath)) {
            return null;
        }
        try {
            byte[] videoBytes = Files.readAllBytes(rawVideoPath);
            String boundary = "----CnsuFoley" + UUID.randomUUID().toString().replace("-", "");
            String promptHint = buildFoleyScenePrompt(dept, title, visualSyncMode);
            ByteArrayOutputStream body = new ByteArrayOutputStream(videoBytes.length + 1024);
            body.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
            body.write("Content-Disposition: form-data; name=\"prompt\"\r\n\r\n".getBytes(StandardCharsets.UTF_8));
            body.write(promptHint.getBytes(StandardCharsets.UTF_8));
            body.write(("\r\n--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
            body.write("Content-Disposition: form-data; name=\"mode\"\r\n\r\n".getBytes(StandardCharsets.UTF_8));
            body.write((visualSyncMode ? "visual" : "ambient").getBytes(StandardCharsets.UTF_8));
            body.write(("\r\n--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
            body.write("Content-Disposition: form-data; name=\"duration\"\r\n\r\n".getBytes(StandardCharsets.UTF_8));
            body.write(String.format(Locale.US, "%.2f", Math.max(4.0, Math.min(32.0, durationSec))).getBytes(StandardCharsets.UTF_8));
            body.write(("\r\n--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
            body.write("Content-Disposition: form-data; name=\"video\"; filename=\"raw.mp4\"\r\n".getBytes(StandardCharsets.UTF_8));
            body.write("Content-Type: video/mp4\r\n\r\n".getBytes(StandardCharsets.UTF_8));
            body.write(videoBytes);
            body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

            URI endpoint = uri.resolve("/foley");
            int timeoutSec = Math.max(30, Math.min(180, aiProperties.getTvcf().getTimeoutSeconds()));
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(endpoint)
                    .timeout(Duration.ofSeconds(timeoutSec))
                    .header("Content-Type", "multipart/form-data; boundary=" + boundary);
            attachInternalWorkerToken(reqBuilder);
            HttpRequest httpReq = reqBuilder
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()))
                    .build();
            BoundedHttpReader.BoundedResponse resp =
                    BoundedHttpReader.sendBytes(httpClient, httpReq, MAX_MATTE_BYTES);
            if (resp.statusCode() >= 200 && resp.statusCode() < 300 && resp.body() != null && resp.body().length > 1024) {
                Path tmp = Files.createTempFile("cnsu-mmaudio-foley-", ".wav");
                Files.write(tmp, resp.body());
                log.info("MMAudio 44.1kHz {} foley generated ({} bytes) for dept={}",
                        visualSyncMode ? "visual" : "ambient", resp.body().length, dept);
                return tmp;
            }
            log.warn("MMAudio foley worker returned HTTP {} — continuing without foley layer", resp.statusCode());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.info("MMAudio foley worker unreachable ({}) — gracefully skipping foley layer", e.getMessage());
        }
        return null;
    }

    private static String buildFoleyScenePrompt(String dept, String title, boolean visualSyncMode) {
        if (!visualSyncMode) {
            return "very faint distant morning birdsong in a sunny quiet courtyard, crystal clear acoustic space, zero wind, zero hiss";
        }
        String d = (dept == null ? "" : dept) + " " + (title == null ? "" : title);
        if (d.contains("컴퓨터") || d.contains("AI") || d.contains("게임") || d.contains("소프트웨어")) {
            return "crisp mechanical keyboard typing, subtle mouse clicks, soft footsteps in a clean modern tech studio, zero wind noise";
        }
        if (d.contains("조리") || d.contains("제빵") || d.contains("호텔")) {
            return "crisp culinary kitchen pan sizzle, gentle baking tray clink, soft footsteps on tile floor, zero wind noise";
        }
        if (d.contains("소방") || d.contains("경찰") || d.contains("자치")) {
            return "clear crisp footsteps on stone walkway, subtle distant morning birdsong, clean outdoor acoustic realism, zero wind noise";
        }
        return "crisp light footsteps on sunny campus walkway, faint distant morning birdsong, clean realistic foley, zero wind noise";
    }

    private String requestRvmMatte(Path rawVideoPath) {
        URI uri = resolveSafeInternalUri(aiProperties.getTvcf().getRvmApiUrl());
        if (uri == null) {
            return null;
        }
        try {
            byte[] videoBytes = Files.readAllBytes(rawVideoPath);
            String boundary = "----CnsuRvm" + UUID.randomUUID().toString().replace("-", "");
            ByteArrayOutputStream body = new ByteArrayOutputStream(videoBytes.length + 512);
            body.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
            body.write("Content-Disposition: form-data; name=\"video\"; filename=\"raw.mp4\"\r\n".getBytes(StandardCharsets.UTF_8));
            body.write("Content-Type: video/mp4\r\n\r\n".getBytes(StandardCharsets.UTF_8));
            body.write(videoBytes);
            body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

            URI endpoint = uri.resolve("/matte");
            int timeoutSec = Math.max(30, aiProperties.getTvcf().getTimeoutSeconds());
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(endpoint)
                    .timeout(Duration.ofSeconds(timeoutSec))
                    .header("Content-Type", "multipart/form-data; boundary=" + boundary);
            attachInternalWorkerToken(reqBuilder);
            HttpRequest httpReq = reqBuilder
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()))
                    .build();
            BoundedHttpReader.BoundedResponse resp =
                    BoundedHttpReader.sendBytes(httpClient, httpReq, MAX_MATTE_BYTES);
            if (resp.statusCode() >= 200 && resp.statusCode() < 300 && resp.body() != null && resp.body().length > 512) {
                String matteKey = "videos/" + FfmpegVideoComposerService.newPhysicalMediaToken() + "-matte.mp4";
                storageService.storeBytes(matteKey, resp.body());
                log.info("RVM matte extracted ({} bytes) -> {}", resp.body().length, matteKey);
                return matteKey;
            }
            log.warn("RVM worker returned HTTP {} — continuing without foreground cutout", resp.statusCode());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.info("RVM worker unreachable ({}) — gracefully skipping subject cutout", e.getMessage());
        }
        return null;
    }

    private Path requestRemotionLayer(Map<String, Object> props, String layerTag) {
        URI uri = resolveSafeInternalUri(aiProperties.getTvcf().getRemotionApiUrl());
        if (uri == null) {
            return null;
        }
        try {
            String json = objectMapper.writeValueAsString(props);
            URI endpoint = uri.resolve("/render-layer");
            int timeoutSec = Math.max(30, aiProperties.getTvcf().getTimeoutSeconds());
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(endpoint)
                    .timeout(Duration.ofSeconds(timeoutSec))
                    .header("Content-Type", "application/json");
            attachInternalWorkerToken(reqBuilder);
            HttpRequest httpReq = reqBuilder
                    .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                    .build();
            BoundedHttpReader.BoundedResponse resp =
                    BoundedHttpReader.sendBytes(httpClient, httpReq, MAX_OVERLAY_BYTES);
            if (resp.statusCode() >= 200 && resp.statusCode() < 300 && resp.body() != null && resp.body().length > 512) {
                String ext = detectOverlayExtension(resp.body());
                Path tmp = Files.createTempFile("cnsu-remotion-" + layerTag + "-", ext);
                Files.write(tmp, resp.body());
                log.info("Remotion {} layer rendered ({} bytes, {})", layerTag, resp.body().length, ext);
                return tmp;
            }
            log.warn("Remotion worker returned HTTP {} for layer={}", resp.statusCode(), layerTag);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.info("Remotion worker unreachable ({}) — continuing with ASS + SFX layer", e.getMessage());
        }
        return null;
    }

    /** Remotion {@code EndingCard} 애니메이션 공식 엔딩카드(2.5초 H.264 MP4)를 렌더링합니다 (v2.1 · 실패 시 FFmpeg 카드 폴백). */
    private Path requestRemotionEndingCard(
            FfmpegVideoComposerService.EndingCardSpec spec,
            int width,
            int height,
            int fps,
            String accentColor
    ) {
        URI uri = resolveSafeInternalUri(aiProperties.getTvcf().getRemotionApiUrl());
        if (uri == null || spec == null || !spec.enabled()) {
            return null;
        }
        try {
            Map<String, Object> props = new LinkedHashMap<>();
            props.put("width", width);
            props.put("height", height);
            props.put("fps", Math.max(15, Math.min(60, fps)));
            props.put("durationSec", 2.5);
            props.put("badge", spec.badgeLine() == null ? "충남도립대학교" : spec.badgeLine());
            props.put("headline", spec.headline() == null ? "충남도립대학교" : spec.headline());
            props.put("subline", spec.subline() == null ? "" : spec.subline());
            props.put("cta", spec.ctaLine() == null ? "입학 안내 · cnsu.ac.kr" : spec.ctaLine());
            props.put("accentColor", "#E8D28A");

            String json = objectMapper.writeValueAsString(props);
            URI endpoint = uri.resolve("/render-ending-card");
            int timeoutSec = Math.max(20, Math.min(60, aiProperties.getTvcf().getTimeoutSeconds()));
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(endpoint)
                    .timeout(Duration.ofSeconds(timeoutSec))
                    .header("Content-Type", "application/json");
            attachInternalWorkerToken(reqBuilder);
            HttpRequest httpReq = reqBuilder
                    .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                    .build();
            BoundedHttpReader.BoundedResponse resp =
                    BoundedHttpReader.sendBytes(httpClient, httpReq, MAX_OVERLAY_BYTES);
            if (resp.statusCode() >= 200 && resp.statusCode() < 300 && resp.body() != null && resp.body().length > 512) {
                Path tmp = Files.createTempFile("cnsu-remotion-ending-", ".mp4");
                Files.write(tmp, resp.body());
                log.info("Remotion animated ending card rendered ({} bytes)", resp.body().length);
                return tmp;
            }
            log.warn("Remotion ending card returned HTTP {} — falling back to FFmpeg card", resp.statusCode());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.info("Remotion ending card skipped ({}) — falling back to FFmpeg card", e.getMessage());
        }
        return null;
    }

    /** v6.2: 내부 사이드카 공용 토큰이 설정된 경우 모든 내부 HTTP 호출에 X-Internal-Worker-Token 헤더 부착 */
    private void attachInternalWorkerToken(HttpRequest.Builder builder) {
        if (aiProperties == null || aiProperties.getTvcf() == null) {
            return;
        }
        String token = aiProperties.getTvcf().getInternalWorkerToken();
        if (token != null && !token.isBlank()) {
            builder.header("X-Internal-Worker-Token", token.trim());
        }
    }

    public Map<String, Object> parseMotionSpecJson(String json) {
        if (json == null || json.isBlank() || "{}".equals(json.trim())) {
            return Map.of();
        }
        try {
            Map<String, Object> map = objectMapper.readValue(json, new TypeReference<Map<String, Object>>() {});
            return map == null ? Map.of() : map;
        } catch (Exception ignored) {
            return Map.of();
        }
    }

    /** SSRF 방어: 내부망·루프백·Docker 서비스명만 Remotion/RVM 워커 URL로 허용합니다. */
    static URI resolveSafeInternalUri(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            URI uri = URI.create(raw.trim());
            if (uri.getRawUserInfo() != null || uri.getRawFragment() != null) {
                return null;
            }
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!"http".equals(scheme) && !"https".equals(scheme)) {
                return null;
            }
            String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
            if (host.isBlank()) {
                return null;
            }
            boolean syntaxOk = "127.0.0.1".equals(host) || "localhost".equals(host) || "host.docker.internal".equals(host)
                    || (!host.contains(".") && !host.contains(":") && host.matches("^[a-z][a-z0-9-]{0,62}$"))
                    || (STRICT_IPV4_RE.matcher(host).matches() && (host.startsWith("10.") || host.startsWith("192.168.") || host.startsWith("172.")));
            if (!syntaxOk) {
                return null;
            }
            InetAddress[] addrs = InetAddress.getAllByName(host);
            for (InetAddress addr : addrs) {
                if (addr.isLinkLocalAddress() || addr.isMulticastAddress() || addr.isAnyLocalAddress()) {
                    return null;
                }
                if (!addr.isLoopbackAddress() && !addr.isSiteLocalAddress()) {
                    if (addr instanceof Inet4Address && !addr.isSiteLocalAddress()) {
                        return null;
                    }
                    if (addr instanceof Inet6Address && (addr.getAddress()[0] & 0xFE) != 0xFC) {
                        return null;
                    }
                }
            }
            return uri;
        } catch (Exception ignored) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> extractCustomBeats(Map<String, Object> overrideSpec) {
        if (overrideSpec == null || !(overrideSpec.get("beats") instanceof List<?> raw) || raw.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object item : raw) {
            if (out.size() >= 8) break;
            if (item instanceof Map<?, ?> m) {
                String headline = m.get("headline") == null ? "" : String.valueOf(m.get("headline")).trim();
                if (headline.isEmpty()) continue;
                String subline = m.get("subline") == null ? "" : String.valueOf(m.get("subline")).trim();
                if (subline.length() > 80) subline = subline.substring(0, 80);
                String accentWord = m.get("accentWord") == null ? pickAccentWord(headline, out.size()) : String.valueOf(m.get("accentWord")).trim();
                if (accentWord.length() > 32) accentWord = accentWord.substring(0, 32);
                Map<String, Object> clean = new LinkedHashMap<>();
                clean.put("startSec", toDouble(m.get("startSec"), out.size() * 5.0));
                clean.put("endSec", toDouble(m.get("endSec"), (out.size() + 1) * 5.0));
                clean.put("headline", headline.length() > 20 ? headline.substring(0, 20) : headline);
                clean.put("subline", subline);
                clean.put("accentWord", accentWord);
                if (m.get("placement") instanceof String pl && ("front_side".equals(pl.trim()) || "behind_top".equals(pl.trim()))) {
                    clean.put("placement", pl.trim());
                }
                out.add(clean);
            }
        }
        return out;
    }

    /**
     * 연출용 내부 컷 라벨("캠퍼스 드론 오프닝" 등) 대신 시청자에게 꽂히는 4~8자 내외 TVCF 핵심 광고 카피를 추출합니다.
     *
     * <p>조사("에서/으로/을/를")나 어색한 부사("정말/진짜")가 헤드라인 끝에 매달리지 않도록
     * TVCF 키워드 우선 매칭 + 학과명 추출 + 한국어 조사 제거기를 적용합니다 (v2.2.2).</p>
     */
    static String extractTvcfAdHeadline(String narration, String sceneLabel, String fallback, int idx) {
        String text = narration == null ? "" : narration.trim();
        boolean isQuestion = text.contains("?") || text.contains("되나요") || text.contains("인가요") || text.contains("할까요");
        if (text.contains("등록금") && (text.contains("걱정 없") || text.contains("부담 없"))) {
            return "등록금 걱정 끝";
        }
        if (text.contains("알바") && (text.contains("줄 알았") || text.contains("걱정") || text.contains("접을"))) {
            return "등록금 걱정?";
        }
        if (text.contains("내신") && (text.contains("접을") || text.contains("숫자") || text.contains("보다"))) {
            return "면접 80% 선발";
        }
        if (text.contains("충남도청") || text.contains("첫 출근")) {
            return isQuestion ? "스물둘 공직?" : "공직 진출 명문";
        }
        if (text.contains("3D") && (text.contains("게임") || text.contains("올인"))) {
            return "3D 게임 올인";
        }
        if (text.contains("올인")) {
            return "내 꿈에 올인";
        }
        if (text.contains("셰프")) {
            return "셰프 실전 수업";
        }
        if (text.contains("바리스타") && (text.contains("베이커리") || text.contains("제빵") || text.contains("디저트"))) {
            return "바리스타·베이커리";
        }
        if (text.contains("바리스타") || text.contains("에스프레소") || text.contains("라떼")) {
            return "바리스타 실전";
        }
        if (text.contains("베이커리") || text.contains("디저트") || text.contains("파티시에")) {
            return "베이커리·디저트";
        }
        if (text.contains("키친")) {
            return "호텔급 키친";
        }
        String textWithoutDeptName = text.replaceAll("[가-힣]{2,8}(?:학과|학부)", "");
        if (textWithoutDeptName.contains("뷰티") && (textWithoutDeptName.contains("실습") || textWithoutDeptName.contains("메이크업") || textWithoutDeptName.contains("헤어") || textWithoutDeptName.contains("스타일"))) {
            return "프로 뷰티 실전";
        }
        if (textWithoutDeptName.contains("메이크업") || textWithoutDeptName.contains("헤어디자인") || textWithoutDeptName.contains("피부미용")) {
            return "뷰티 아티스트";
        }
        if (textWithoutDeptName.contains("작업치료") || textWithoutDeptName.contains("재활")) {
            return "재활·치료 전문가";
        }
        if (textWithoutDeptName.contains("스마트팜") || textWithoutDeptName.contains("스마트농")) {
            return "스마트팜 혁신";
        }
        if (textWithoutDeptName.contains("경찰") && (textWithoutDeptName.contains("훈련") || textWithoutDeptName.contains("실무") || textWithoutDeptName.contains("체포") || textWithoutDeptName.contains("합격"))) {
            return "경찰 공직 특화";
        }
        if (textWithoutDeptName.contains("소방") || textWithoutDeptName.contains("방재")) {
            return textWithoutDeptName.contains("지키") ? "내일을 지키다" : "소방 실전 훈련";
        }
        if (textWithoutDeptName.contains("지키") || textWithoutDeptName.contains("히어로") || textWithoutDeptName.contains("구조")) {
            return isQuestion ? "지키는 히어로?" : "내일을 지키다";
        }
        if (textWithoutDeptName.contains("훈련") && (textWithoutDeptName.contains("팀") || textWithoutDeptName.contains("함께") || textWithoutDeptName.contains("협업"))) {
            return "팀워크 실전 훈련";
        }
        if (textWithoutDeptName.contains("실전") || textWithoutDeptName.contains("훈련")) {
            return "실전 현장 교육";
        }
        if (text.contains("등록금") && (text.contains("0원") || text.contains("무료") || text.contains("제로"))) {
            return isQuestion ? "등록금 0원?" : "등록금 0원";
        }
        if (text.contains("등록금") && text.contains("전액")) {
            return isQuestion ? "등록금 전액?" : "등록금 0원";
        }
        if (text.contains("전액") && text.contains("장학")) {
            return "전액장학금";
        }
        if (text.contains("장학금")) {
            return "든든한 장학금";
        }
        if (text.contains("기숙사") || text.contains("생활관")) {
            return "신축 기숙사";
        }
        if (text.contains("최신") && (text.contains("장비") || text.contains("실습"))) {
            return "최신 실무실습";
        }
        if (text.contains("수시")) {
            return "2027 수시모집";
        }
        if (text.contains("정시")) {
            return "2027 정시모집";
        }
        if (text.contains("공무원") || text.contains("공직")) {
            return "공직 진출 명문";
        }
        if (text.contains("취업") || text.contains("현장")) {
            return "현장 밀착 취업";
        }
        if (textWithoutDeptName.contains("조리") || textWithoutDeptName.contains("제빵")) {
            return "호텔급 키친";
        }
        // 학과명 직접 언급 시 조사("에서/의/과")를 제거한 깔끔한 학과명 우선 추출 ("컴퓨터공학과에서" -> "컴퓨터공학과")
        java.util.regex.Matcher deptMatcher = Pattern.compile("([가-힣]{2,7}(?:학과|학부))").matcher(text);
        if (deptMatcher.find()) {
            String deptHit = deptMatcher.group(1);
            if (deptHit.length() <= 8) {
                return deptHit;
            }
        }
        if (text.contains("미래") && (text.contains("향해") || text.contains("나아가"))) {
            return "미래를 향해";
        }
        if (text.contains("미래") && (text.contains("준비") || text.contains("시작") || text.contains("열"))) {
            return "미래를 열다";
        }
        // 대사에서 조사·부사를 정제한 핵심 1~2어절 추출 (최대 8자)
        if (!text.isEmpty()) {
            String cleaned = text.replaceAll("[!?.~,\"'()\\[\\]]+", " ").replaceAll("\\s+", " ").trim();
            String[] words = cleaned.split(" ");
            List<String> kept = new ArrayList<>();
            int curLen = 0;
            for (String rawWord : words) {
                if (rawWord.isEmpty()) continue;
                String w = stripTrailingKoreanParticle(rawWord);
                if (w.length() < 2 || isFillerHeadlineToken(w)) {
                    continue;
                }
                int addLen = w.length() + (kept.isEmpty() ? 0 : 1);
                if (curLen + addLen <= 8) {
                    kept.add(w);
                    curLen += addLen;
                    if (kept.size() >= 2) break;
                } else if (kept.isEmpty()) {
                    kept.add(w.substring(0, Math.min(8, w.length())));
                    break;
                } else {
                    break;
                }
            }
            // 끝에 부사("정말/진짜/지금/바로")가 단독으로 매달리는 경우 제거
            while (kept.size() > 1 && isWeakTrailingWord(kept.get(kept.size() - 1))) {
                kept.remove(kept.size() - 1);
            }
            String joined = String.join(" ", kept).trim();
            if (joined.length() >= 2) {
                return joined;
            }
        }
        // 최후 폴백 (내부 제작 용어 "오프닝/드론/컷" 제외)
        String safeFallback = fallback == null ? "충남도립대학교" : fallback.replaceAll("^\\[[^\\]]+\\]\\s*", "").trim();
        if (sceneLabel != null && !sceneLabel.isBlank()
                && !sceneLabel.matches("^\\d+컷$")
                && !sceneLabel.contains("오프닝") && !sceneLabel.contains("드론") && !sceneLabel.contains("엔딩")) {
            return compactShort(sceneLabel, 8);
        }
        String[] defaults = { "전액장학금", "실무중심 교육", "2027 수시모집" };
        return safeFallback.length() <= 8 && !safeFallback.isBlank() ? safeFallback : defaults[idx % defaults.length];
    }

    /** 어절 말미의 한국어 격조사·보조사를 안전하게 제거합니다 (예: "컴퓨터공학과에서" -> "컴퓨터공학과", "실습실에서" -> "실습실"). */
    private static String stripTrailingKoreanParticle(String word) {
        if (word == null || word.length() < 3) {
            return word == null ? "" : word;
        }
        String[] twoCharParticles = { "에서", "으로", "에게", "부터", "까지", "처럼", "보다", "하고", "에는", "에도", "이나" };
        for (String p : twoCharParticles) {
            if (word.endsWith(p) && word.length() - p.length() >= 2) {
                return word.substring(0, word.length() - p.length());
            }
        }
        // 1음절 조사는 학과/미래/기숙사/장학금 등 핵심 명사 어미와 동사 관형형('지키는'→'지키')을 훼손하지 않도록 보수적으로 제거
        if (word.length() >= 3 && !word.endsWith("학과") && !word.endsWith("학부") && !word.endsWith("미래")
                && !word.endsWith("키는") && !word.endsWith("하는") && !word.endsWith("되는") && !word.endsWith("우는")) {
            String[] oneCharParticles = { "은", "는", "을", "를", "의", "로", "에", "도", "만" };
            for (String p : oneCharParticles) {
                if (word.endsWith(p) && word.length() - 1 >= 2) {
                    return word.substring(0, word.length() - 1);
                }
            }
        }
        return word;
    }

    private static boolean isFillerHeadlineToken(String w) {
        return w.equals("충남도립대") || w.equals("충남도립대학교") || w.equals("2027") || w.equals("2027년")
                || w.equals("2026") || w.equals("2026년") || w.equals("정말") || w.equals("진짜")
                || w.equals("바로") || w.equals("지금") || w.equals("우리") || w.equals("함께")
                || w.equals("여기") || w.equals("이제") || w.equals("모든") || w.equals("매우");
    }

    private static boolean isWeakTrailingWord(String w) {
        return w.equals("정말") || w.equals("진짜") || w.equals("지금") || w.equals("바로")
                || w.equals("함께") || w.equals("너무") || w.equals("가장") || w.equals("모두")
                || w.equals("가면") || w.equals("하면") || w.equals("되면") || w.equals("라면")
                || w.equals("실제") || w.equals("지키") || w.endsWith("배우고") || w.endsWith("하고")
                || w.endsWith("되며") || w.endsWith("과") || w.endsWith("와");
    }

    /** 동일 영상 내 여러 컷에 동일한 헤드라인이 중복 배정되는 현상을 방지합니다 (v7.1 전역 중복 차단). */
    private static String deduplicateBeatHeadline(String dup, String cleanDept, int idx, java.util.Set<String> used) {
        List<String> preferred = new ArrayList<>();
        if ("호텔급 키친".equals(dup)) preferred.addAll(List.of("셰프 실전 수업", "현장 밀착 실습", "전액장학금"));
        else if ("셰프 실전 수업".equals(dup)) preferred.addAll(List.of("현장 밀착 실습", "호텔급 키친", "전액장학금"));
        else if ("실전 현장 교육".equals(dup)) preferred.addAll(List.of("팀워크 실전 훈련", "최신 실무실습", "현장 밀착 성장"));
        else if ("내일을 지키다".equals(dup)) preferred.addAll(List.of("소방 실전 훈련", "팀워크 실전 훈련", "안전 전문가"));
        else if ("등록금 0원".equals(dup)) preferred.addAll(List.of("전액장학금", "2027 수시모집"));
        preferred.addAll(List.of("실무 중심 교육", "현장 밀착 성장", "2027 수시모집", "국공립 명문", cleanDept));
        for (String cand : preferred) {
            if (cand != null && !cand.isBlank() && !cand.equals(dup) && (used == null || !used.contains(cand))) {
                return compactShort(cand, 9);
            }
        }
        return compactShort(cleanDept, 9);
    }

    /** v7.1: Kling 연속 클립의 실제 시각 컷 전환 경계(초)를 캐시 우선으로 탐지해 보이스오버·자막 정밀 동기화에 제공합니다. */
    public List<Double> detectVisualCutBoundaries(
            Path videoPath,
            Map<String, Object> cachedSpec,
            String rawMasterKey,
            int expectedCutCount,
            double fallbackDurationSec
    ) {
        List<Double> cached = extractCachedVisualCuts(cachedSpec, rawMasterKey);
        if (cached != null && cached.size() == Math.max(0, expectedCutCount - 1)) {
            return cached;
        }
        if (sceneCutDetectorService == null || videoPath == null || !Files.isRegularFile(videoPath) || expectedCutCount <= 1) {
            return List.of();
        }
        double actualDur = composerService.probeClipDurationSec(videoPath, (int) Math.max(5, Math.round(fallbackDurationSec)));
        return sceneCutDetectorService.detectAlignedCutBoundaries(videoPath, actualDur, expectedCutCount);
    }

    /** 하단 자막과 문장이 겹치지 않는 간결한 브랜드 보조 태그(12~18자)를 생성합니다. */
    private static String buildComplementarySubline(String headline, String cleanDept, String sceneLabel, int idx) {
        if (headline.contains("장학") || headline.contains("0원")) {
            return "충남도립대학교 2027 입학 혜택";
        }
        if (headline.contains("기숙사")) {
            return "쾌적한 신축 학생생활관";
        }
        if (headline.contains("실습") || headline.contains("미래")) {
            return cleanDept + " · 현장형 실무 교육";
        }
        String[] tags = {
                "충남도립대학교 2027 수시모집",
                cleanDept + " · 실무 중심 캠퍼스",
                "국공립 충남도립대학교"
        };
        return tags[idx % tags.length];
    }

    private static String compactShort(String raw, int maxChars) {
        String s = raw == null ? "" : raw.trim();
        return s.length() <= maxChars ? s : s.substring(0, maxChars).trim();
    }

    private static String pickAccentWord(String headline, int idx) {
        if (headline != null && headline.contains("0원")) return "ZERO";
        if (headline != null && headline.contains("장학")) return "FREE";
        if (headline != null && headline.contains("2027")) return "2027";
        String[] defaults = { "CNSU", "FOCUS", "FUTURE", "READY", "DREAM", "NOW" };
        return defaults[idx % defaults.length];
    }

    private static String readStr(Map<String, Object> m, String key, String fallback) {
        if (m != null && m.get(key) != null) {
            String s = String.valueOf(m.get(key)).trim();
            if (!s.isEmpty()) return s;
        }
        return fallback;
    }

    private static double toDouble(Object v, double fallback) {
        if (v instanceof Number n) return n.doubleValue();
        if (v != null) {
            try {
                return Double.parseDouble(String.valueOf(v).trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return fallback;
    }

    /**
     * v6.0: StudioFrame/NeonPop에서 모든 비트가 {@code front_side}면 behind 레이어가 100% 투명 빈 화면이므로
     * Remotion behind 호출 및 FFmpeg RVM alphamerge를 생략할 수 있는지 정확히 판정합니다.
     */
    public static boolean hasAnyBehindLayerContent(TvcfTemplateCode template, Map<String, Object> spec) {
        if (template == null || !template.usesBehindSubjectLayer() || spec == null) {
            return false;
        }
        if (!(spec.get("beats") instanceof List<?> beats) || beats.isEmpty()) {
            return false;
        }
        if (template == TvcfTemplateCode.STUDIO_FRAME || template == TvcfTemplateCode.NEON_POP) {
            for (Object item : beats) {
                if (item instanceof Map<?, ?> bm) {
                    Object pl = bm.get("placement");
                    if (pl == null || !"front_side".equalsIgnoreCase(String.valueOf(pl).trim())) {
                        return true;
                    }
                }
            }
            return false;
        }
        return true;
    }

    /** v6.0: 동일 {@code -raw.mp4}에 대해 {@code motionSpec}에 캐시된 {@code visualCuts}를 재사용합니다. */
    public static List<Double> extractCachedVisualCuts(Map<String, Object> overrideSpec, String rawMasterKey) {
        if (overrideSpec == null || rawMasterKey == null || rawMasterKey.isBlank()) {
            return null;
        }
        Object cachedKey = overrideSpec.get("visualCutsRawKey");
        if (cachedKey == null || !rawMasterKey.equals(String.valueOf(cachedKey))) {
            return null;
        }
        if (!(overrideSpec.get("visualCuts") instanceof List<?> rawList)) {
            return null;
        }
        List<Double> out = new ArrayList<>();
        for (Object item : rawList) {
            if (item instanceof Number n && Double.isFinite(n.doubleValue()) && n.doubleValue() > 0.0) {
                out.add(n.doubleValue());
            }
        }
        return out;
    }

    /** v6.0.1: 매직 바이트 + EBML 코덱 ID로 Remotion 알파 컨테이너(VP8 `.vp8.webm`, VP9 `.webm`, ProRes `.mov`)를 정확히 판별합니다. */
    public static String detectOverlayExtension(byte[] bytes) {
        if (bytes != null && bytes.length >= 8) {
            if ((bytes[0] & 0xFF) == 0x1A && (bytes[1] & 0xFF) == 0x45
                    && (bytes[2] & 0xFF) == 0xDF && (bytes[3] & 0xFF) == 0xA3) {
                int probeLen = Math.min(bytes.length, 4096);
                String headerAscii = new String(bytes, 0, probeLen, StandardCharsets.ISO_8859_1);
                if (headerAscii.contains("V_VP8")) {
                    return ".vp8.webm";
                }
                return ".webm";
            }
            String box = new String(bytes, 4, 4, StandardCharsets.US_ASCII);
            if ("ftyp".equals(box) || "moov".equals(box) || "wide".equals(box) || "mdat".equals(box) || "free".equals(box)) {
                return ".mov";
            }
        }
        return ".webm";
    }

    private static void deleteQuietly(Path p) {
        if (p != null) {
            try {
                Files.deleteIfExists(p);
            } catch (Exception ignored) {
            }
        }
    }
}
