package kr.cnsu.shortsapi.ai.service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import kr.cnsu.shortsapi.ai.config.AiPipelineProperties;
import kr.cnsu.shortsapi.common.enums.AspectRatioCode;
import kr.cnsu.shortsapi.common.enums.BgmPresetCode;
import kr.cnsu.shortsapi.common.enums.CinemaColorLook;
import kr.cnsu.shortsapi.common.enums.SubtitleStyleCode;
import kr.cnsu.shortsapi.common.enums.VideoResolution;
import kr.cnsu.shortsapi.request.dto.SubtitleCueDto;
import kr.cnsu.shortsapi.storage.service.MediaStorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 후반 제작 파이프라인 STEP 5: FFmpeg 최종 영상 합성 및 검수실(S06) $0 자막·엔딩카드 재합성 서비스 (WBS B6 · QA10 v2.12 하드닝).
 *
 * <p><b>전체 시스템 내 역할 및 연결:</b></p>
 * <ul>
 *   <li>앞단: {@code AiGenerationOrchestrator}가 Kling/Veo 클립, {@link BgmAssetResolver}의 BGM,
 *       {@link SubtitleTimingAlignerService}로 정렬된 자막 큐를 모아 {@link #compose(ComposeRequest)}를 호출합니다.</li>
 *   <li>검수실(S06): 자막 오타 수정·스타일 변경·AI 워터마크/공식 엔딩카드 토글 시 AI 클립을 재생성하지 않고
 *       {@link #recomposeSubtitlesOnly}로 $0 경량 재합성합니다.</li>
 *   <li>운영 진단(S08) &amp; 스토리지: {@link #inspectRuntime()}으로 FFmpeg/한글 폰트 상태를 점검하고,
 *       최종 산출물은 {@link MediaStorageService}의 예측 불가능한 물리 토큰 경로에 저장합니다.</li>
 * </ul>
 *
 * <p><b>핵심 아키텍처 — 클린 마스터({@code -raw.mp4}) vs 최종 burn-in MP4 2단계 분리:</b></p>
 * <ol>
 *   <li><b>1단계(클린 마스터):</b> 모든 컷을 목표 해상도로 패딩·0.3초 {@code xfade} 연결하고,
 *       오디오를 44.1kHz/stereo/fltp로 정규화한 뒤 {@code apad/atrim} + {@code acrossfade} + BGM/TTS 덕킹({@code amix normalize=0})으로
 *       자막·워터마크·엔딩카드가 없는 깨끗한 {@code {token}-raw.mp4}를 보존합니다.</li>
 *   <li><b>2단계(최종 출력):</b> 클린 마스터 위에 ASS/SRT 자막과 AI 기본법 워터마크({@code textfile + expansion=none})를 소각(burn-in)하고,
 *       옵션 활성화 시 2.5초 충남도립대학교 공식 그래픽 엔딩카드를 이어 붙입니다.</li>
 *   <li>이후 S06에서 자막이나 엔딩카드를 여러 번 수정해도 항상 {@code -raw.mp4}를 원본으로 삼으므로
 *       자막·워터마크·엔딩카드가 겹쳐 찍히는 이중 소각(double burn-in)을 원천 차단합니다.</li>
 * </ol>
 *
 * <p><b>프로세스 안전성:</b> 모든 FFmpeg/ffprobe 서브프로세스는 고정 크기 링 버퍼 비동기 드레인과
 * 타임아웃 시 자식 프로세스 트리 강제 정리({@link #destroyProcessTreeQuietly})로 파이프 데드락 및 좀비 프로세스를 방지합니다.</p>
 */
@Service
public class FfmpegVideoComposerService {

    // ==========================================================================
    // 1. 상수·의존성 및 예측 불가능한 물리 파일명 토큰 생성
    // ==========================================================================

    private static final Logger log = LoggerFactory.getLogger(FfmpegVideoComposerService.class);
    /** 단일 FFmpeg 합성/인코딩 최대 허용 실행 시간(초) — 초과 시 프로세스 트리 강제 종료 */
    private static final long FFMPEG_TIMEOUT_SECONDS = 180L;
    /** 모든 오디오 브랜치(클립·TTS·BGM·무음 소스)를 동일 규격으로 통일해 acrossfade/amix 불일치 오류를 막는 필터 체인 */
    private static final String AUDIO_NORM_FILTER = "aresample=44100,aformat=sample_fmts=fltp:channel_layouts=stereo";
    /**
     * v1.0.5 방송 성우 보이스 마스터링 EQ·디에서·컴프레서 체인 ($0 FFmpeg):
     * Qwen3-TTS GPU 성우의 자연스러운 호흡과 중저역 온기를 해치지 않으면서 85Hz 이하 럼블 정리,
     * 280Hz 탁함 살짝 완화(-1.0dB), 2.8kHz 자음 명료도 보강(+1.2dB), 6.8kHz 치찰음 완화(-1.5dB),
     * 부드러운 2.0:1 컴프레서로 컷 간 음량만 균일하게 정리합니다.
     */
    static final String BROADCAST_VOICE_EQ_FILTER =
            "highpass=f=85,equalizer=f=280:t=q:w=1.2:g=-1.0,equalizer=f=2800:t=q:w=1.4:g=1.2,"
                    + "equalizer=f=6800:t=q:w=2.0:g=-1.5,"
                    + "acompressor=threshold=-18dB:ratio=2.0:attack=12:release=180:makeup=1.2";
    /**
     * 최종 오디오 마스터링 체인 (v1.0.1):
     * Kling 원본이 -12 LUFS / -0.1 dBFS로 과도하게 크게 마스터링되어 AAC 재인코딩 시 치찰음·클리핑이 발생하는 문제를 해소하기 위해
     * 유튜브·홍보영상 표준(-16 LUFS, True Peak -2.0 dBTP)으로 정규화하고 피크 리미터(0.82 ≈ -1.7 dB, 자동 게인업 비활성)로 천장을 보호합니다.
     */
    private static final String AUDIO_MASTER_FILTER =
            "loudnorm=I=-16:TP=-2.0:LRA=11,alimiter=limit=0.82:level=disabled:attack=5:release=50";
    /** 엔딩카드 결합 등 2차 패스에서는 이미 마스터링된 라우드니스를 중복 변형하지 않고 피크 천장(0.84 ≈ -1.5 dB)만 안전하게 보호합니다. */
    private static final String AUDIO_SAFETY_LIMITER =
            "alimiter=limit=0.84:level=disabled:attack=5:release=50";
    /** AAC 손실 재인코딩 열화 및 고음 치찰음 왜곡을 방지하기 위한 오디오 인코딩 비트레이트 */
    private static final String AUDIO_BITRATE = "192k";
    private static final String DEFAULT_LINUX_CJK_FONT =
            "/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc";
    private static final DateTimeFormatter PHYSICAL_TS_FMT =
            DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(ZoneId.of("Asia/Seoul"));
    /** ffprobe 해상도 출력("1280x720") 검증용 정규식 */
    private static final Pattern DIMENSIONS_LINE_PATTERN = Pattern.compile("^(\\d+)x(\\d+)$");
    /** ffprobe 길이 출력("28.540000") 검증용 정규식 */
    private static final Pattern DURATION_LINE_PATTERN = Pattern.compile("^[0-9]+(?:\\.[0-9]+)?$");

    /** Stub/CI 환경에서 실제 MP4 바이트가 없을 때 서빙 검증용 최소 유효 ISO-BMFF(ftypisom) 헤더 (24바이트) */
    private static final byte[] MINIMAL_MP4_PLACEHOLDER = new byte[] {
            0x00, 0x00, 0x00, 0x18, 'f', 't', 'y', 'p',
            'i', 's', 'o', 'm', 0x00, 0x00, 0x02, 0x00,
            'i', 's', 'o', 'm', 'i', 's', 'o', '2'
    };

    private final AiPipelineProperties aiProperties;
    private final SubtitleSrtService subtitleSrtService;
    private final SubtitleAssGeneratorService subtitleAssGeneratorService;
    private final MediaStorageService storageService;
    private final SfxLibraryService sfxLibraryService;

    @Autowired
    public FfmpegVideoComposerService(
            AiPipelineProperties aiProperties,
            SubtitleSrtService subtitleSrtService,
            SubtitleAssGeneratorService subtitleAssGeneratorService,
            MediaStorageService storageService,
            SfxLibraryService sfxLibraryService
    ) {
        this.aiProperties = aiProperties;
        this.subtitleSrtService = subtitleSrtService;
        this.subtitleAssGeneratorService = subtitleAssGeneratorService;
        this.storageService = storageService;
        this.sfxLibraryService = sfxLibraryService;
    }

    /** 단위 테스트 하위 호환용 4-인자 생성자. */
    public FfmpegVideoComposerService(
            AiPipelineProperties aiProperties,
            SubtitleSrtService subtitleSrtService,
            SubtitleAssGeneratorService subtitleAssGeneratorService,
            MediaStorageService storageService
    ) {
        this(aiProperties, subtitleSrtService, subtitleAssGeneratorService, storageService, null);
    }

    /** 단위 테스트 하위 호환용 3-인자 생성자. */
    public FfmpegVideoComposerService(
            AiPipelineProperties aiProperties,
            SubtitleSrtService subtitleSrtService,
            MediaStorageService storageService
    ) {
        this(aiProperties, subtitleSrtService, new SubtitleAssGeneratorService(aiProperties, storageService), storageService, null);
    }

    /**
     * 서버 물리 파일명 토큰을 생성합니다 ({@code yyyyMMddHHmmss_{16자리HEX}}).
     * <p>KST 타임스탬프로 정렬·추적성을 확보하면서 64비트 난수 UUID를 붙여
     * 파일명 충돌, 한글 경로 인코딩 깨짐, 미공개 영상 URL 순차 열거(IDOR)를 동시에 차단합니다 (v2.14).</p>
     */
    public static String newPhysicalMediaToken() {
        String ts = PHYSICAL_TS_FMT.format(Instant.now());
        String rand = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        return ts + "_" + rand;
    }

    // ==========================================================================
    // 2. 최종 영상 2단계 합성 엔트리포인트 (클린 마스터 → 자막/워터마크/엔딩카드 burn-in)
    // ==========================================================================

    /**
     * 클립·오디오·자막·AI 워터마크·공식 엔딩카드를 조합해 최종 배포 MP4와 클린 마스터({@code -raw.mp4})를 생성합니다.
     *
     * <p><b>실행 흐름:</b></p>
     * <ol>
     *   <li>실제 클립 파일과 FFmpeg가 준비되어 있으면 1단계 클린 마스터({@code -raw.mp4})를 먼저 합성합니다.</li>
     *   <li>2단계로 클린 마스터에 자막·워터마크를 burn-in하고, 엔딩카드 옵션이 켜져 있으면 2.5초 공식 엔딩카드를 이어 붙입니다.
     *       (엔딩카드 합성만 실패한 경우에는 제작 전체를 실패시키지 않고 본 영상으로 자동 폴백합니다.)</li>
     *   <li>{@code live} 모드가 아닌 Stub/로컬 개발 환경에서 FFmpeg/실클립이 없으면 24바이트 최소 MP4 플레이스홀더로 계약을 완결합니다.</li>
     *   <li>{@code finally}에서 임시 SRT/워터마크 파일을 정리하고, 합성 실패 시 잔여 산출물까지 모두 회수해 디스크 누수를 막습니다.</li>
     * </ol>
     */
    public ComposeResult compose(ComposeRequest req) throws IOException {
        String token = newPhysicalMediaToken();
        String srtKey = "videos/req-" + req.requestId() + "-v" + req.version() + ".srt";
        String tempAssKey = "videos/" + token + ".ass";
        String wmKey = "videos/" + token + ".wm.txt";
        // 예측 불가능한 UUID 파일명 사용으로 미배포 영상 순차 열거 차단 (QA Round 7 P0-1)
        String outKey = "videos/" + token + ".mp4";
        String rawMasterKey = extractRawMasterKey(outKey);
        Path srtPath = storageService.resolveManagedPath(srtKey);
        Path tempAssPath = storageService.resolveManagedPath(tempAssKey);
        Path wmPath = storageService.resolveManagedPath(wmKey);
        Path outPath = storageService.resolveManagedPath(outKey);
        Path rawMasterPath = storageService.resolveManagedPath(rawMasterKey);
        boolean composed = false;
        String thumbKey = null;
        try {
            subtitleSrtService.writeSrtFile(srtPath, req.cues());
            Files.createDirectories(outPath.getParent());
            // 워터마크 문자열은 개행·제어문자를 공백으로 정제한 뒤 별도 UTF-8 파일(.wm.txt)로 기록해 drawtext textfile로 안전 전달
            if (req.showAiWatermark() && req.aiWatermarkText() != null && !req.aiWatermarkText().isBlank()) {
                String safeWatermark = req.aiWatermarkText().replaceAll("[\\r\\n\\u0000-\\u001F\\u007F]+", " ").trim();
                Files.writeString(wmPath, safeWatermark, StandardCharsets.UTF_8);
            }

            boolean allClipsExist = req.clips() != null && !req.clips().isEmpty()
                    && req.clips().stream().allMatch(c -> c.clipPath() != null && Files.isRegularFile(c.clipPath()));
            boolean ffmpegReady = isFfmpegAvailable();
            boolean liveMode = "live".equalsIgnoreCase(aiProperties.getMode());

            if (allClipsExist && ffmpegReady) {
                Path activeAssPath = null;
                if (req.subtitleStyle() != SubtitleStyleCode.NONE && req.cues() != null && !req.cues().isEmpty()) {
                    subtitleAssGeneratorService.writeAssFile(tempAssPath, req.cues(), req.subtitleStyle(), req.aspectRatio());
                    if (Files.isRegularFile(tempAssPath) && Files.size(tempAssPath) > 0) {
                        activeAssPath = tempAssPath;
                    }
                }
                // 1단계: 자막·워터마크 없는 클린 마스터 생성 (단일 클립 동일 해상도 시 비디오 무손실 -c:v copy로 2중 압축 차단!)
                List<String> cleanCmd = buildCleanMasterCommand(req, rawMasterPath);
                boolean cleanOk = executeFfmpeg(cleanCmd)
                        && Files.isRegularFile(rawMasterPath) && Files.size(rawMasterPath) > 0;
                if (!cleanOk) {
                    storageService.deleteQuietly(rawMasterKey);
                    throw new IOException("FFmpeg 클린 마스터 영상 합성에 실패했습니다.");
                }
                // 2단계: 클린 마스터에 ASS v4+ 시네마 자막 + 해상도 비례 AI 워터마크를 CRF 17 slow BT.709로 단일 인코딩 (+ 2.5초 엔딩카드)
                boolean attachEndingCard = req.endingCard() != null && req.endingCard().enabled();
                String burnedTempKey = attachEndingCard ? "videos/" + token + ".burned.mp4" : null;
                Path burnTargetPath = attachEndingCard ? storageService.resolveManagedPath(burnedTempKey) : outPath;
                int[] fallbackDims = dimensionsFor(req.aspectRatio(), req.resolution());
                try {
                    List<String> burnCmd = buildSubtitleOnlyRecomposeCommand(
                            rawMasterPath, activeAssPath, req.subtitleStyle(),
                            req.showAiWatermark(), req.aiWatermarkText(), wmPath, burnTargetPath,
                            fallbackDims[1], resolveDefaultPlainColorLook());
                    boolean ok = executeFfmpeg(burnCmd)
                            && Files.isRegularFile(burnTargetPath) && Files.size(burnTargetPath) > 0;
                    if (ok && attachEndingCard) {
                        int fallbackDur = Math.max(5, req.clips().stream().mapToInt(ClipInput::durationSec).sum());
                        ok = appendOfficialEndingCard(
                                burnTargetPath, outPath, req.endingCard(),
                                req.showAiWatermark(), wmPath,
                                fallbackDims[0], fallbackDims[1], fallbackDur);
                        if (!ok) {
                            log.warn("Official ending card append failed for req #{} v{}, falling back to main burned video",
                                    req.requestId(), req.version());
                            Files.move(burnTargetPath, outPath, StandardCopyOption.REPLACE_EXISTING);
                            ok = Files.isRegularFile(outPath) && Files.size(outPath) > 0;
                        }
                    }
                    if (ok && Files.isRegularFile(outPath) && Files.size(outPath) > 0) {
                        thumbKey = extractThumbnailKey(outKey);
                        String thumbUrl = extractThumbnailIfPossible(outPath, thumbKey);
                        composed = true;
                        return new ComposeResult(outKey, "/api/v1/files/" + outKey, srtKey,
                                thumbUrl != null ? thumbKey : null, thumbUrl, rawMasterKey, false,
                                "FFmpeg 시네마 마스터 합성 완료 (CRF17·원본FPS·" + req.resolution().getCode() + ", "
                                        + req.aspectRatio().getCode()
                                        + (attachEndingCard ? ", 공식 엔딩카드 2.5초 포함" : "") + ")");
                    }
                } finally {
                    if (burnedTempKey != null) {
                        storageService.deleteQuietly(burnedTempKey);
                    }
                }
                throw new IOException("FFmpeg 자막·워터마크 합성에 실패했습니다. (exit code 오류 또는 출력 파일 비어 있음)");
            }

            if (liveMode) {
                throw new IOException("live 모드에서는 실제 영상 클립과 FFmpeg가 모두 준비되어 있어야 합니다.");
            }

            // Stub 모드에서 로컬 개발 PC에 ffmpeg/실클립이 없는 경우 최소 유효 MP4 컨테이너를 생성해 다운로드·서빙 계약을 완결
            Files.write(outPath, MINIMAL_MP4_PLACEHOLDER);
            composed = true;
            return new ComposeResult(
                    outKey,
                    "/api/v1/files/" + outKey,
                    srtKey,
                    null,
                    null,
                    null,
                    true,
                    "FFmpeg 합성 파이프라인 준비 완료 (" + req.resolution().getCode()
                            + ", 자막 " + req.subtitleStyle().getCode()
                            + ", BGM " + req.bgmPreset().getCode() + ")"
            );
        } finally {
            storageService.deleteQuietly(wmKey);
            storageService.deleteQuietly(tempAssKey);
            if (!composed) {
                storageService.deleteQuietly(outKey);
                storageService.deleteQuietly(rawMasterKey);
                if (thumbKey != null) {
                    storageService.deleteQuietly(thumbKey);
                }
                storageService.deleteQuietly(srtKey);
            }
        }
    }

    // ==========================================================================
    // 3. FFmpeg 메인 합성 파이프라인 커맨드 조립 (xfade + 오디오 정규화/덕킹 + 오버레이)
    // ==========================================================================

    /** 하위 호환 오버로드: 워터마크 텍스트 파일 경로를 출력 파일 옆 {@code .wm.txt}로 자동 지정합니다. */
    public List<String> buildComposeCommand(ComposeRequest req, Path srtPath, Path outputPath) {
        Path wmPath = outputPath.resolveSibling(outputPath.getFileName().toString() + ".wm.txt");
        return buildComposeCommand(req, srtPath, wmPath, outputPath);
    }

    /** 자막·워터마크 burn-in 전 클린 마스터 MP4 생성 명령을 조립합니다. 단일 연속 클립 동일 해상도 시 비디오 스트림을 무손실(-c:v copy)로 보존합니다. */
    public List<String> buildCleanMasterCommand(ComposeRequest req, Path outputPath) {
        List<ClipInput> clips = req.clips() == null ? List.of() : req.clips();
        if (clips.size() == 1 && clips.get(0).clipPath() != null
                && Files.isRegularFile(clips.get(0).clipPath())
                && isRealMediaSize(clips.get(0).clipPath())) {
            int[] targetDims = dimensionsFor(req.aspectRatio(), req.resolution());
            int[] srcDims = probeVideoDimensions(clips.get(0).clipPath(), 0, 0);
            if (srcDims[0] == targetDims[0] && srcDims[1] == targetDims[1]
                    && req.bgmPreset() == BgmPresetCode.NONE && req.ttsAudioPath() == null) {
                // 단일 연속 멀티샷 Kling 원본이 목표 해상도와 일치하면 비디오 재인코딩 없이(-c:v copy) 오디오만 성우 EQ + -16 LUFS 마스터링해 세대 손실 0% 달성!
                Path src = clips.get(0).clipPath();
                if (clipHasAudioStream(src)) {
                    return List.of(
                            ffmpegBinary(), "-nostdin", "-y",
                            "-i", src.toString(),
                            "-c:v", "copy",
                            "-af", AUDIO_NORM_FILTER + "," + resolveVoiceMasteringPrefix() + AUDIO_MASTER_FILTER,
                            "-c:a", "aac", "-b:a", AUDIO_BITRATE,
                            "-movflags", "+faststart",
                            outputPath.toString()
                    );
                }
            }
        }
        return buildPipelineCommand(req, null, null, outputPath, false);
    }

    /**
     * 클립 concat(0.3초 xfade) + 대사/무음 씬 오디오 분리 + 정규화 BGM/TTS 덕킹 + 자막 3종 + AI 워터마크를
     * 단일 패스로 합성하는 FFmpeg CLI 명령을 조립합니다.
     */
    public List<String> buildComposeCommand(ComposeRequest req, Path srtPath, Path watermarkFilePath, Path outputPath) {
        return buildPipelineCommand(req, srtPath, watermarkFilePath, outputPath, true);
    }

    /**
     * FFmpeg {@code -filter_complex} 그래프를 구성하는 핵심 파이프라인 빌더.
     *
     * <p><b>비디오 파이프라인:</b> 각 클립을 목표 비율·해상도에 맞춰 비율 유지 축소 + 중앙 레터박스 패딩({@code scale+pad+setsar=1})한 뒤,
     * 다중 클립일 때는 {@code ffprobe} 실측 길이 기반 오프셋으로 0.3초 {@code xfade} 전환을 체이닝합니다.</p>
     * <p><b>오디오 파이프라인:</b> 모든 입력을 44.1kHz/stereo/fltp로 맞춘 뒤 {@code apad/atrim/asetpts}로 비디오 실측 길이와 정확히 일치시켜
     * 0.3초 {@code acrossfade} 시 A/V 싱크 드리프트를 방지합니다. 대사가 없는 컷은 볼륨 0.0(또는 오디오 스트림 부재 시 {@code aevalsrc} 무음)으로 처리하고,
     * BGM은 {@code volume=0.22} 덕킹 및 {@code amix ... normalize=0}으로 믹싱해 TTS/음성이 1/N로 작아지는 현상을 차단합니다.</p>
     *
     * @param includeOverlays {@code false}이면 자막·워터마크를 제외한 클린 마스터({@code -raw.mp4}) 전용 명령을 생성
     */
    private List<String> buildPipelineCommand(
            ComposeRequest req,
            Path srtPath,
            Path watermarkFilePath,
            Path outputPath,
            boolean includeOverlays
    ) {
        List<String> cmd = new ArrayList<>();
        cmd.add(ffmpegBinary());
        cmd.add("-nostdin");
        cmd.add("-y");

        List<ClipInput> clips = req.clips() == null ? List.of() : req.clips();
        for (ClipInput clip : clips) {
            cmd.add("-i");
            cmd.add(clip.clipPath() == null ? "missing.mp4" : clip.clipPath().toString());
        }
        int nextInputIdx = clips.size();
        int bgmInputIndex = -1;
        if (req.bgmPreset() != BgmPresetCode.NONE && req.bgmPath() != null) {
            bgmInputIndex = nextInputIdx++;
            cmd.add("-stream_loop");
            cmd.add("-1");
            cmd.add("-i");
            cmd.add(req.bgmPath().toString());
        }
        int ttsInputIndex = -1;
        if (req.ttsAudioPath() != null) {
            ttsInputIndex = nextInputIdx++;
            cmd.add("-i");
            cmd.add(req.ttsAudioPath().toString());
        }

        StringBuilder filter = new StringBuilder();
        int width = req.aspectRatio() == AspectRatioCode.PORTRAIT_9_16
                ? (req.resolution() == VideoResolution.P1080 ? 1080 : 720)
                : (req.resolution() == VideoResolution.P1080 ? 1920 : 1280);
        int height = req.aspectRatio() == AspectRatioCode.PORTRAIT_9_16
                ? (req.resolution() == VideoResolution.P1080 ? 1920 : 1280)
                : (req.resolution() == VideoResolution.P1080 ? 1080 : 720);

        if (!clips.isEmpty()) {
            // xfade 오프셋과 오디오 apad/atrim 길이를 일치시키기 위해 각 클립의 실제 재생 길이(초)를 먼저 ffprobe로 실측
            double[] clipDurations = new double[clips.size()];
            for (int i = 0; i < clips.size(); i++) {
                clipDurations[i] = probeClipDurationSec(clips.get(i).clipPath(), clips.get(i).durationSec());
            }
            if (clips.size() == 1) {
                filter.append("[0:v]scale=").append(width).append(":").append(height)
                        .append(":force_original_aspect_ratio=decrease:flags=lanczos,pad=")
                        .append(width).append(":").append(height).append(":(ow-iw)/2:(oh-ih)/2,setsar=1,format=yuv420p[vbase];");
            } else {
                // 다중 클립 xfade: Kling 4.0 네이티브 24fps를 30fps로 뻥튀기하지 않고 원본 FPS(기본 24fps) 그대로 통일해 3:2 풀다운 저더 제거!
                String nativeFps = formatFpsArg(probeVideoFps(clips.get(0).clipPath(), 24.0));
                for (int i = 0; i < clips.size(); i++) {
                    filter.append("[").append(i).append(":v]scale=").append(width).append(":").append(height)
                            .append(":force_original_aspect_ratio=decrease:flags=lanczos,pad=")
                            .append(width).append(":").append(height).append(":(ow-iw)/2:(oh-ih)/2,setsar=1,fps=")
                            .append(nativeFps).append(",format=yuv420p[v")
                            .append(i).append("];");
                }
                // 이전 컷 끝에서 0.3초 겹치도록 오프셋을 누적하며 페이드 전환(최소 0.5초 간격 보장)
                double offset = Math.max(0.5, clipDurations[0] - 0.3);
                String prev = "[v0]";
                for (int i = 1; i < clips.size(); i++) {
                    String outLabel = (i == clips.size() - 1) ? "[vbase]" : "[vx" + i + "]";
                    filter.append(prev).append("[v").append(i).append("]xfade=transition=fade:duration=0.3:offset=")
                            .append(String.format(java.util.Locale.US, "%.2f", offset)).append(outLabel).append(";");
                    prev = outLabel;
                    offset += Math.max(0.5, clipDurations[i] - 0.3);
                }
            }

            boolean burnSubtitles = includeOverlays && srtPath != null && req.subtitleStyle() != SubtitleStyleCode.NONE;
            boolean burnWatermark = includeOverlays && req.showAiWatermark()
                    && req.aiWatermarkText() != null && !req.aiWatermarkText().isBlank() && watermarkFilePath != null;
            if (burnSubtitles || burnWatermark) {
                List<String> vfParts = new ArrayList<>();
                if (burnSubtitles) {
                    vfParts.add(buildSubtitleFilterExpr(srtPath, req.subtitleStyle()));
                }
                if (burnWatermark) {
                    vfParts.add(buildWatermarkFilterExpr(watermarkFilePath, height));
                }
                filter.append("[vbase]").append(String.join(",", vfParts)).append("[vout];");
            } else {
                filter.append("[vbase]null[vout];");
            }

            // 모든 오디오 입력을 44.1kHz / stereo / fltp로 정규화한 뒤 acrossfade 및 normalize=0 amix 적용 (QA10 P1-5, v2.23 길이 패딩/트림 보정)
            // - AI 생성 클립은 오디오 트랙이 비디오보다 짧거나 길 수 있으므로 apad=whole_dur + atrim + asetpts로 정확히 클립 길이에 맞춥니다.
            // - 오디오 트랙 자체가 없는 클립은 aevalsrc 무음 스트림으로 대체해 acrossfade 파이프라인 단절을 막습니다.
            for (int i = 0; i < clips.size(); i++) {
                ClipInput clip = clips.get(i);
                String durStr = clipDurations[i] == Math.rint(clipDurations[i])
                        ? String.valueOf((int) clipDurations[i])
                        : String.format(java.util.Locale.US, "%.2f", clipDurations[i]);
                if (clipHasAudioStream(clip.clipPath())) {
                    // v1.0: bgmPreset=NONE(Kling 네이티브 BGM 사용)일 때는 비발화 오프닝/전경 컷도
                    // Kling이 만든 자연스러운 배경음악·환경음을 음소거하지 않고 유지해 컷 경계 급격한 무음 단절을 막습니다.
                    boolean keepClipAudio = clip.talkingScene()
                            || (req.bgmPreset() == BgmPresetCode.NONE && ttsInputIndex < 0);
                    double vol = keepClipAudio ? 1.0 : 0.0;
                    filter.append("[").append(i).append(":a]").append(AUDIO_NORM_FILTER)
                            .append(",volume=").append(String.format(java.util.Locale.US, "%.1f", vol))
                            .append(",apad=whole_dur=").append(durStr)
                            .append(",atrim=0:").append(durStr)
                            .append(",asetpts=PTS-STARTPTS")
                            .append("[a").append(i).append("];");
                } else {
                    filter.append("aevalsrc=0:c=stereo:s=44100:d=").append(durStr)
                            .append(",").append(AUDIO_NORM_FILTER)
                            .append("[a").append(i).append("];");
                }
            }
            String voiceMasterChain = isVoiceMasteringEnabled() ? BROADCAST_VOICE_EQ_FILTER : "anull";
            if (clips.size() == 1) {
                filter.append("[a0]").append(voiceMasterChain).append("[avoice]");
            } else {
                String prevAudio = "[a0]";
                for (int i = 1; i < clips.size(); i++) {
                    String outAudio = (i == clips.size() - 1) ? "[avoice_raw]" : "[ax" + i + "]";
                    filter.append(prevAudio).append("[a").append(i)
                            .append("]acrossfade=d=0.3:c1=tri:c2=tri").append(outAudio).append(";");
                    prevAudio = outAudio;
                }
                filter.append("[avoice_raw]").append(voiceMasterChain).append("[avoice]");
            }
            // TTS/BGM 믹싱 (v2.3 방송용 sidechaincompress 자동 덕킹 + 0.85초 자연 페이드아웃):
            // - 대사/음성이 없는 오프닝·컷 전환에서는 BGM이 자연스럽게(volume=0.30) 살아나고,
            // - 인물이 말하면 25ms 어택 / 320ms 릴리스로 부드럽게 숙여지며, 엔딩카드 직전 0.85초에 부드럽게 페이드아웃되어 뚝 끊김을 방지합니다.
            double bgmTotalDur = 0.0;
            for (int i = 0; i < clipDurations.length; i++) {
                bgmTotalDur += (i == 0) ? clipDurations[i] : Math.max(0.5, clipDurations[i] - 0.3);
            }
            double bgmFadeOutStart = Math.max(1.0, bgmTotalDur - 0.85);
            String bgmFadeOutExpr = String.format(Locale.US, ",afade=t=out:st=%.2f:d=0.85:curve=qsin", bgmFadeOutStart);
            if (ttsInputIndex >= 0 && bgmInputIndex >= 0) {
                filter.append(";[").append(ttsInputIndex).append(":a]").append(AUDIO_NORM_FILTER).append(",volume=1.0[atts];")
                        .append("[avoice][atts]amix=inputs=2:duration=first:dropout_transition=2:normalize=0,asplit=2[aspeech][aspeech_sc];")
                        .append("[").append(bgmInputIndex).append(":a]").append(AUDIO_NORM_FILTER)
                        .append(",volume=0.30,afade=t=in:st=0:d=0.35").append(bgmFadeOutExpr).append("[abgm_pre];")
                        .append("[abgm_pre][aspeech_sc]sidechaincompress=threshold=0.035:ratio=2.6:attack=40:release=550:makeup=1[abgm];")
                        .append("[aspeech][abgm]amix=inputs=2:duration=first:dropout_transition=2:normalize=0[amixed]");
            } else if (ttsInputIndex >= 0) {
                filter.append(";[").append(ttsInputIndex).append(":a]").append(AUDIO_NORM_FILTER).append(",volume=1.0[atts];")
                        .append("[avoice][atts]amix=inputs=2:duration=first:dropout_transition=2:normalize=0[amixed]");
            } else if (bgmInputIndex >= 0) {
                filter.append(";[avoice]asplit=2[avoice_main][avoice_sc];")
                        .append("[").append(bgmInputIndex).append(":a]").append(AUDIO_NORM_FILTER)
                        .append(",volume=0.30,afade=t=in:st=0:d=0.35").append(bgmFadeOutExpr).append("[abgm_pre];")
                        .append("[abgm_pre][avoice_sc]sidechaincompress=threshold=0.035:ratio=2.6:attack=40:release=550:makeup=1[abgm];")
                        .append("[avoice_main][abgm]amix=inputs=2:duration=first:dropout_transition=2:normalize=0[amixed]");
            } else if (clips.size() > 1 && req.bgmPreset() == BgmPresetCode.NONE) {
                // 5초 부분 재생성 등 다중 클립 연결 시 Kling 네이티브 오디오 음량 편차를 부드럽게 평탄화 (v1.0)
                filter.append(";[avoice]dynaudnorm=f=150:g=15:m=4:p=0.9[amixed]");
            } else {
                filter.append(";[avoice]anull[amixed]");
            }
            filter.append(";[amixed]").append(AUDIO_MASTER_FILTER).append("[aout]");
        }

        cmd.add("-filter_complex");
        cmd.add(filter.toString());
        cmd.add("-map");
        cmd.add("[vout]");
        if (!clips.isEmpty()) {
            cmd.add("-map");
            cmd.add("[aout]");
        }
        // 방송·시네마급 H.264 마스터링(CRF 17 · preset slow · High · BT.709) + AAC 192k + 웹 스트리밍 즉시 재생(+faststart)
        appendCinemaVideoCodecArgs(cmd);
        cmd.add("-c:a");
        cmd.add("aac");
        cmd.add("-b:a");
        cmd.add(AUDIO_BITRATE);
        cmd.add("-movflags");
        cmd.add("+faststart");
        cmd.add(outputPath.toString());
        return cmd;
    }

    // ==========================================================================
    // 4. 검수실(S06) $0 자막·워터마크·엔딩카드 경량 재합성
    // ==========================================================================

    /** 검수실 $0 자막 오타 교정 시 영상 클립 재생성 없이 자막·워터마크만 재합성하는 경량 FFmpeg 명령 (하위 호환 오버로드). */
    public List<String> buildSubtitleOnlyRecomposeCommand(
            Path sourceVideo,
            Path srtPath,
            SubtitleStyleCode style,
            boolean showWatermark,
            String watermarkText,
            Path outputPath
    ) {
        Path wmPath = outputPath.resolveSibling(outputPath.getFileName().toString() + ".wm.txt");
        return buildSubtitleOnlyRecomposeCommand(sourceVideo, srtPath, style, showWatermark, watermarkText, wmPath, outputPath);
    }

    /**
     * 기존 영상(권장: 클린 마스터 {@code -raw.mp4}) 위에 자막과 AI 워터마크만 선택적으로 burn-in하는 FFmpeg 명령을 조립합니다.
     *
     * <p>자막({@code NONE})과 워터마크가 모두 꺼진 경우에는 비디오/오디오를 재인코딩하지 않고
     * {@code -c:v copy -c:a copy}로 무손실 고속 복사합니다. 소각이 필요한 경우에도 오디오는 {@code -c:a copy}로 원본 음질을 유지합니다.</p>
     */
    public List<String> buildSubtitleOnlyRecomposeCommand(
            Path sourceVideo,
            Path subtitlePath,
            SubtitleStyleCode style,
            boolean showWatermark,
            String watermarkText,
            Path watermarkFilePath,
            Path outputPath
    ) {
        return buildSubtitleOnlyRecomposeCommand(sourceVideo, subtitlePath, style, showWatermark, watermarkText, watermarkFilePath, outputPath, 720);
    }

    public List<String> buildSubtitleOnlyRecomposeCommand(
            Path sourceVideo,
            Path subtitlePath,
            SubtitleStyleCode style,
            boolean showWatermark,
            String watermarkText,
            Path watermarkFilePath,
            Path outputPath,
            int videoHeightHint
    ) {
        return buildSubtitleOnlyRecomposeCommand(
                sourceVideo, subtitlePath, style, showWatermark, watermarkText, watermarkFilePath,
                outputPath, videoHeightHint, null);
    }

    /** v3.0: 일반(비-TVCF) 영상 재합성 시에도 원본 영상에만 시네마 컬러 룩을 적용한 뒤 자막·워터마크를 선명하게 소각합니다. */
    public List<String> buildSubtitleOnlyRecomposeCommand(
            Path sourceVideo,
            Path subtitlePath,
            SubtitleStyleCode style,
            boolean showWatermark,
            String watermarkText,
            Path watermarkFilePath,
            Path outputPath,
            int videoHeightHint,
            CinemaColorLook colorLook
    ) {
        boolean burnSubtitles = style != SubtitleStyleCode.NONE && subtitlePath != null;
        boolean burnWatermark = showWatermark && watermarkText != null && !watermarkText.isBlank() && watermarkFilePath != null;
        boolean applyGrade = colorLook != null && colorLook.isActive();
        if (!burnSubtitles && !burnWatermark && !applyGrade) {
            return List.of(
                    ffmpegBinary(), "-nostdin", "-y",
                    "-i", sourceVideo.toString(),
                    "-c:v", "copy",
                    "-c:a", "copy",
                    "-movflags", "+faststart",
                    outputPath.toString()
            );
        }
        List<String> vfParts = new ArrayList<>();
        if (applyGrade) {
            vfParts.add(colorLook.getFfmpegFilter());
        }
        if (burnSubtitles) {
            vfParts.add(buildSubtitleFilterExpr(subtitlePath, style));
        }
        if (burnWatermark) {
            vfParts.add(buildWatermarkFilterExpr(watermarkFilePath, videoHeightHint));
        }
        List<String> cmd = new ArrayList<>();
        cmd.add(ffmpegBinary());
        cmd.add("-nostdin");
        cmd.add("-y");
        cmd.add("-i");
        cmd.add(sourceVideo.toString());
        cmd.add("-vf");
        cmd.add(String.join(",", vfParts));
        appendCinemaVideoCodecArgs(cmd);
        cmd.add("-c:a");
        cmd.add("copy");
        cmd.add("-movflags");
        cmd.add("+faststart");
        cmd.add(outputPath.toString());
        return cmd;
    }

    private boolean isVoiceMasteringEnabled() {
        return aiProperties != null && aiProperties.getTvcf() != null
                && aiProperties.getTvcf().isVoiceMasteringEnabled();
    }

    private String resolveVoiceMasteringPrefix() {
        return isVoiceMasteringEnabled() ? BROADCAST_VOICE_EQ_FILTER + "," : "";
    }

    private CinemaColorLook resolveDefaultPlainColorLook() {
        if (aiProperties == null || aiProperties.getTvcf() == null) {
            return CinemaColorLook.CLEAN_CAMPUS;
        }
        String raw = aiProperties.getTvcf().getDefaultColorLook();
        if (raw == null || raw.isBlank() || "auto".equalsIgnoreCase(raw.trim())) {
            return CinemaColorLook.CLEAN_CAMPUS;
        }
        CinemaColorLook parsed = CinemaColorLook.from(raw);
        return parsed != null ? parsed : CinemaColorLook.CLEAN_CAMPUS;
    }

    /** 엔딩카드 없이 자막·워터마크만 재합성하는 하위 호환 오버로드. */
    public Optional<SubtitleRecomposeResult> recomposeSubtitlesOnly(
            Long requestId,
            int version,
            String existingVideoKey,
            SubtitleStyleCode style,
            boolean showWatermark,
            String watermarkText,
            List<SubtitleCueDto> cues
    ) {
        return recomposeSubtitlesOnly(requestId, version, existingVideoKey, style, showWatermark, watermarkText, cues, null);
    }

    /** 기본 16:9 720p 폴백 해상도로 자막·워터마크·엔딩카드를 재합성하는 오버로드. */
    public Optional<SubtitleRecomposeResult> recomposeSubtitlesOnly(
            Long requestId,
            int version,
            String existingVideoKey,
            SubtitleStyleCode style,
            boolean showWatermark,
            String watermarkText,
            List<SubtitleCueDto> cues,
            EndingCardSpec endingCard
    ) {
        return recomposeSubtitlesOnly(
                requestId, version, existingVideoKey, style, showWatermark, watermarkText, cues,
                endingCard, AspectRatioCode.LANDSCAPE_16_9, VideoResolution.P720, 30);
    }

    /**
     * 검수실(S06) $0 자막 교정·스타일 변경·AI 워터마크/공식 엔딩카드 토글 시 실행되는 실재합성 엔트리포인트 (QA10 P1-3, P1-4, v2.19).
     *
     * <p><b>핵심 안전장치:</b></p>
     * <ul>
     *   <li>{@code {token}-raw.mp4} 클린 마스터가 존재하면 최우선 원본으로 사용하여 자막·워터마크·엔딩카드 이중 소각을 원천 차단합니다.</li>
     *   <li>새 물리 토큰으로 임시 SRT·출력 MP4를 격리 생성해 동시 편집 요청 간 파일 덮어쓰기를 방지합니다.</li>
     *   <li>재합성 성공 시 새 출력 토큰에 대응하는 {@code {newToken}-raw.mp4}도 복제 보존하여 다음 번 재편집에서도 클린 마스터 계보가 유지되게 합니다.</li>
     *   <li>24바이트 Stub 플레이스홀더이거나 FFmpeg 미설치 환경이면 {@link Optional#empty()}를 반환해 호출자가 기존 키를 유지하게 합니다.</li>
     * </ul>
     */
    public Optional<SubtitleRecomposeResult> recomposeSubtitlesOnly(
            Long requestId,
            int version,
            String existingVideoKey,
            SubtitleStyleCode style,
            boolean showWatermark,
            String watermarkText,
            List<SubtitleCueDto> cues,
            EndingCardSpec endingCard,
            AspectRatioCode aspectRatio,
            VideoResolution resolution,
            int fallbackDurationSec
    ) {
        if (existingVideoKey == null || existingVideoKey.isBlank()) {
            return Optional.empty();
        }
        // 클린 마스터({token}-raw.mp4)가 있으면 우선 사용해 이중 소각 차단 (QA10 P1-3)
        String existingRawKey = extractRawMasterKey(existingVideoKey);
        boolean hasCleanMaster = existingRawKey != null && storageService.sizeBytes(existingRawKey) > 256L;
        String sourceKey = hasCleanMaster ? existingRawKey : existingVideoKey;

        // 24바이트 Stub 플레이스홀더는 FFmpeg로 디코딩할 수 없으므로 실제 영상(>256B)일 때만 실재합성 실행
        if (storageService.sizeBytes(sourceKey) <= 256L || !isFfmpegAvailable()) {
            return Optional.empty();
        }

        Path sourcePath = storageService.resolveManagedPath(sourceKey);
        String token = newPhysicalMediaToken();
        String outKey = "videos/" + token + ".mp4";
        String newRawKey = hasCleanMaster ? extractRawMasterKey(outKey) : null;
        String tempAssKey = "videos/" + token + ".ass";
        String wmKey = "videos/" + token + ".wm.txt";
        boolean attachEndingCard = endingCard != null && endingCard.enabled();
        String burnedTempKey = attachEndingCard ? "videos/" + token + ".burned.mp4" : null;
        Path outPath = storageService.resolveManagedPath(outKey);
        Path burnTargetPath = attachEndingCard ? storageService.resolveManagedPath(burnedTempKey) : outPath;
        Path tempAssPath = storageService.resolveManagedPath(tempAssKey);
        Path wmPath = storageService.resolveManagedPath(wmKey);
        int[] fallbackDims = dimensionsFor(aspectRatio, resolution);
        int[] probedDims = probeVideoDimensions(sourcePath, fallbackDims[0], fallbackDims[1]);
        String thumbKey = null;
        boolean recomposed = false;
        try {
            Files.createDirectories(outPath.getParent());
            Path activeAssPath = null;
            if (style != SubtitleStyleCode.NONE && cues != null && !cues.isEmpty()) {
                subtitleAssGeneratorService.writeAssFile(tempAssPath, cues, style, aspectRatio);
                if (Files.isRegularFile(tempAssPath) && Files.size(tempAssPath) > 0) {
                    activeAssPath = tempAssPath;
                }
            }
            if (showWatermark && watermarkText != null && !watermarkText.isBlank()) {
                String safeWatermark = watermarkText.replaceAll("[\\r\\n\\u0000-\\u001F\\u007F]+", " ").trim();
                Files.writeString(wmPath, safeWatermark, StandardCharsets.UTF_8);
            }
            List<String> cmd = buildSubtitleOnlyRecomposeCommand(
                    sourcePath, activeAssPath, style, showWatermark, watermarkText, wmPath,
                    burnTargetPath, probedDims[1], resolveDefaultPlainColorLook());
            boolean ok = executeFfmpeg(cmd) && Files.isRegularFile(burnTargetPath) && Files.size(burnTargetPath) > 0;
            if (ok && attachEndingCard) {
                int safeDur = Math.max(5, fallbackDurationSec);
                ok = appendOfficialEndingCard(
                        burnTargetPath, outPath, endingCard, showWatermark, wmPath,
                        probedDims[0], probedDims[1], safeDur);
                if (!ok) {
                    log.warn("Official ending card append failed during subtitle recompose for req #{} v{}, falling back to burned video",
                            requestId, version);
                    Files.move(burnTargetPath, outPath, StandardCopyOption.REPLACE_EXISTING);
                    ok = Files.isRegularFile(outPath) && Files.size(outPath) > 0;
                }
            }
            if (ok && Files.isRegularFile(outPath) && Files.size(outPath) > 0) {
                if (newRawKey != null) {
                    Path newRawPath = storageService.resolveManagedPath(newRawKey);
                    Files.copy(sourcePath, newRawPath, StandardCopyOption.REPLACE_EXISTING);
                }
                thumbKey = extractThumbnailKey(outKey);
                String thumbUrl = extractThumbnailIfPossible(outPath, thumbKey);
                recomposed = true;
                return Optional.of(new SubtitleRecomposeResult(
                        outKey, "/api/v1/files/" + outKey, thumbUrl != null ? thumbKey : null, newRawKey));
            }
            throw new kr.cnsu.shortsapi.common.exception.ApiException(
                    org.springframework.http.HttpStatus.BAD_GATEWAY,
                    "FFMPEG_RECOMPOSE_FAILED",
                    "FFmpeg 자막 재합성에 실패했습니다. 잠시 후 다시 시도해 주세요.");
        } catch (kr.cnsu.shortsapi.common.exception.ApiException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Subtitle-only FFmpeg recompose failed for request #{} v{}: {}", requestId, version, e.getMessage());
            throw new kr.cnsu.shortsapi.common.exception.ApiException(
                    org.springframework.http.HttpStatus.BAD_GATEWAY,
                    "FFMPEG_RECOMPOSE_FAILED",
                    "FFmpeg 자막 재합성 처리 중 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.");
        } finally {
            storageService.deleteQuietly(wmKey);
            storageService.deleteQuietly(tempAssKey);
            if (burnedTempKey != null) {
                storageService.deleteQuietly(burnedTempKey);
            }
            if (!recomposed) {
                storageService.deleteQuietly(outKey);
                storageService.deleteQuietly(newRawKey);
                if (thumbKey != null) {
                    storageService.deleteQuietly(thumbKey);
                }
            }
        }
    }

    // ==========================================================================
    // 5. 2.5초 충남도립대학교 공식 그래픽 엔딩카드 무료($0) 합성
    // ==========================================================================

    /**
     * 본 영상 뒤에 2.5초 충남도립대학교 공식 그래픽 엔딩카드를 무료($0) FFmpeg로 합성합니다 (1280x720 30초 폴백 오버로드).
     */
    public boolean appendOfficialEndingCard(
            Path mainVideoPath,
            Path outputPath,
            EndingCardSpec spec,
            boolean showWatermark,
            Path watermarkFilePath
    ) {
        return appendOfficialEndingCard(mainVideoPath, outputPath, spec, showWatermark, watermarkFilePath, 1280, 720, 30);
    }

    /**
     * AI 생성 영상 뒤에 2.5초 네이비·골드 브랜드 공식 엔딩카드를 부드러운 페이드 전환과 {@code concat}으로 이어 붙입니다 (v1.0.1).
     *
     * <p><b>설계 포인트:</b></p>
     * <ul>
     *   <li>본 영상의 실제 해상도와 길이를 {@code ffprobe}로 감지해 9:16 세로 쇼츠와 16:9 가로 영상 모두 왜곡 없는 반응형 여백·폰트 크기를 계산합니다.</li>
     *   <li>배지/헤드라인/서브문구/CTA 4개 문구는 모두 임시 UTF-8 텍스트 파일({@code textfile}) + {@code expansion=none}으로 전달해 FFmpeg 필터 인젝션을 원천 차단합니다.</li>
     *   <li>FFmpeg 4.4에서 합성 {@code color+drawtext} 소스를 {@code xfade}로 이으면 75프레임 전체가 {@code AV_NOPTS_VALUE}로 드롭되는 버그가 있으므로,
     *       본 영상 말미 0.35초 페이드아웃 → 엔딩카드 0.35초 페이드인/아웃 → {@code concat=n=2:v=1:a=0} 및 {@code anullsrc + concat=n=2:v=0:a=1}로
     *       모든 FFmpeg 버전에서 영상·오디오 길이가 100% 일치하도록 보장합니다.</li>
     * </ul>
     */
    public boolean appendOfficialEndingCard(
            Path mainVideoPath,
            Path outputPath,
            EndingCardSpec spec,
            boolean showWatermark,
            Path watermarkFilePath,
            int fallbackWidth,
            int fallbackHeight,
            int fallbackDurationSec
    ) {
        return appendOfficialEndingCard(
                mainVideoPath, outputPath, spec, showWatermark, watermarkFilePath,
                fallbackWidth, fallbackHeight, fallbackDurationSec, null);
    }

    /**
     * AI 생성 영상 뒤에 2.5초 공식 엔딩카드(Remotion 애니메이션 MP4 우선, 미가용 시 FFmpeg 브랜드 카드 폴백)와
     * 따뜻한 브랜드 차임(CHIME) 오디오 꼬리를 결합해 엔딩 무음(2.5~3.2초 공백)을 원천 해소합니다 (v2.1).
     */
    public boolean appendOfficialEndingCard(
            Path mainVideoPath,
            Path outputPath,
            EndingCardSpec spec,
            boolean showWatermark,
            Path watermarkFilePath,
            int fallbackWidth,
            int fallbackHeight,
            int fallbackDurationSec,
            Path animatedCardVideoPath
    ) {
        if (mainVideoPath == null || outputPath == null || spec == null || !spec.enabled()
                || !Files.isRegularFile(mainVideoPath) || !isFfmpegAvailable()) {
            return false;
        }
        int[] dims = probeVideoDimensions(mainVideoPath, fallbackWidth, fallbackHeight);
        int width = dims[0];
        int height = dims[1];
        double mainDur = probeClipDurationSec(mainVideoPath, fallbackDurationSec);
        boolean hasAudio = clipHasAudioStream(mainVideoPath);
        double cardDur = 2.5;
        double fadeDur = 0.35;
        double mainFadeStart = Math.max(0.5, mainDur - fadeDur);

        boolean useAnimatedCard = animatedCardVideoPath != null && isRealMediaSize(animatedCardVideoPath);
        Path chimeWav = (sfxLibraryService != null)
                ? sfxLibraryService.resolveSfxWav(SfxLibraryService.SfxType.CHIME) : null;
        boolean useChimeAudio = chimeWav != null && isRealMediaSize(chimeWav);

        String baseName = outputPath.getFileName().toString();
        Path badgeFile = outputPath.resolveSibling(baseName + ".ec.badge.txt");
        Path headFile = outputPath.resolveSibling(baseName + ".ec.head.txt");
        Path subFile = outputPath.resolveSibling(baseName + ".ec.sub.txt");
        Path ctaFile = outputPath.resolveSibling(baseName + ".ec.cta.txt");
        try {
            boolean portrait = height > width;
            int padX = Math.max(24, (int) Math.round(width * 0.055));
            int padY = Math.max(24, (int) Math.round(height * 0.065));
            int innerW = Math.max(240, width - padX * 2 - 32);
            int barW = Math.max(96, (int) Math.round(width * (portrait ? 0.28 : 0.16)));
            int barX = (width - barW) / 2;
            int barH = Math.max(4, (int) Math.round(height * 0.006));

            String badge = sanitizeCardLine(spec.badgeLine(), "충남도립대학교  ·  CHUNGNAM STATE UNIVERSITY");
            String headline = sanitizeCardLine(spec.headline(), "2027학년도 신입생 수시모집");
            String subline = sanitizeCardLine(spec.subline(), "전액장학금(등록금 0원)  ·  신축 기숙사  ·  실무 중심 교육");
            String cta = sanitizeCardLine(spec.ctaLine(), "입학 안내  ipsi.cnsu.ac.kr");
            // 9:16 세로 화면에서는 가로 폭이 좁으므로 긴 텍스트가 프레임 밖으로 넘치지 않게 최대 2줄로 선제 줄바꿈
            if (portrait) {
                headline = wrapCardLineForWidth(headline, 12);
                subline = wrapCardLineForWidth(subline, 18);
                badge = wrapCardLineForWidth(badge, 20);
            }
            if (!useAnimatedCard) {
                Files.writeString(badgeFile, badge, StandardCharsets.UTF_8);
                Files.writeString(headFile, headline, StandardCharsets.UTF_8);
                Files.writeString(subFile, subline, StandardCharsets.UTF_8);
                Files.writeString(ctaFile, cta, StandardCharsets.UTF_8);
            }

            // 각 줄의 추정 em 폭을 프레임 내부 가용 폭(innerW)과 비교해 폰트 크기를 자동 축소
            int badgeSize = fitCardFontSize(badge, innerW, 13, Math.max(16, (int) Math.round(height * (portrait ? 0.021 : 0.030))));
            int headSize = fitCardFontSize(headline, innerW, 20, Math.max(26, (int) Math.round(height * (portrait ? 0.042 : 0.062))));
            int subSize = fitCardFontSize(subline, innerW, 14, Math.max(16, (int) Math.round(height * (portrait ? 0.022 : 0.033))));
            int ctaSize = fitCardFontSize(cta, innerW - 24, 14, Math.max(15, (int) Math.round(height * (portrait ? 0.020 : 0.027))));
            String fontArg = resolveFontArg();

            String nativeFps = formatFpsArg(probeVideoFps(mainVideoPath, 24.0));
            List<String> cmd = new ArrayList<>();
            cmd.add(ffmpegBinary());
            cmd.add("-nostdin");
            cmd.add("-y");
            cmd.add("-i");
            cmd.add(mainVideoPath.toString());
            int nextIdx = 1;
            int animatedCardIdx = -1;
            if (useAnimatedCard) {
                animatedCardIdx = nextIdx++;
                cmd.add("-i");
                cmd.add(animatedCardVideoPath.toString());
            }
            int chimeAudioIdx = -1;
            if (useChimeAudio) {
                chimeAudioIdx = nextIdx++;
                cmd.add("-i");
                cmd.add(chimeWav.toString());
            }

            String fc = buildEndingCardFilterComplex(
                    width, height, mainDur, cardDur, fadeDur, mainFadeStart, hasAudio,
                    padX, padY, barX, barW, barH, fontArg,
                    badgeFile, headFile, subFile, ctaFile,
                    badgeSize, headSize, subSize, ctaSize,
                    showWatermark, watermarkFilePath, nativeFps,
                    animatedCardIdx, chimeAudioIdx);

            cmd.add("-filter_complex");
            cmd.add(fc);
            cmd.add("-map");
            cmd.add("[vout]");
            cmd.add("-map");
            cmd.add("[aout]");
            appendCinemaVideoCodecArgs(cmd);
            cmd.add("-c:a");
            cmd.add("aac");
            cmd.add("-b:a");
            cmd.add(AUDIO_BITRATE);
            cmd.add("-movflags");
            cmd.add("+faststart");
            cmd.add(outputPath.toString());
            return executeFfmpeg(cmd) && Files.isRegularFile(outputPath) && Files.size(outputPath) > 0;
        } catch (Exception e) {
            log.warn("Failed to append official ending card: {}", e.getMessage());
            return false;
        } finally {
            try { Files.deleteIfExists(badgeFile); } catch (Exception ignored) {}
            try { Files.deleteIfExists(headFile); } catch (Exception ignored) {}
            try { Files.deleteIfExists(subFile); } catch (Exception ignored) {}
            try { Files.deleteIfExists(ctaFile); } catch (Exception ignored) {}
        }
    }

    /**
     * 공식 엔딩카드 합성을 위한 FFmpeg {@code -filter_complex} 문자열을 조립합니다 (단위 테스트 검증 가능).
     * <p>본 영상 말미 페이드아웃 + 엔딩카드 페이드인/아웃을 {@code concat}으로 결합해 FFmpeg 4.4의 {@code xfade} 프레임 드롭을 방지하고,
     * 오디오는 {@code anullsrc} 무음 구간 결합 후 {@link #AUDIO_SAFETY_LIMITER}로 피크 클리핑을 차단합니다.</p>
     */
    /** 하위 호환 오버로드 (기본 24fps 네이티브 시네마 프레임레이트). */
    String buildEndingCardFilterComplex(
            int width, int height, double mainDur, double cardDur, double fadeDur, double mainFadeStart,
            boolean hasAudio, int padX, int padY, int barX, int barW, int barH, String fontArg,
            Path badgeFile, Path headFile, Path subFile, Path ctaFile,
            int badgeSize, int headSize, int subSize, int ctaSize,
            boolean showWatermark, Path watermarkFilePath
    ) {
        return buildEndingCardFilterComplex(
                width, height, mainDur, cardDur, fadeDur, mainFadeStart, hasAudio,
                padX, padY, barX, barW, barH, fontArg,
                badgeFile, headFile, subFile, ctaFile,
                badgeSize, headSize, subSize, ctaSize,
                showWatermark, watermarkFilePath, "24");
    }

    String buildEndingCardFilterComplex(
            int width, int height, double mainDur, double cardDur, double fadeDur, double mainFadeStart,
            boolean hasAudio, int padX, int padY, int barX, int barW, int barH, String fontArg,
            Path badgeFile, Path headFile, Path subFile, Path ctaFile,
            int badgeSize, int headSize, int subSize, int ctaSize,
            boolean showWatermark, Path watermarkFilePath, String nativeFps
    ) {
        return buildEndingCardFilterComplex(
                width, height, mainDur, cardDur, fadeDur, mainFadeStart, hasAudio,
                padX, padY, barX, barW, barH, fontArg,
                badgeFile, headFile, subFile, ctaFile,
                badgeSize, headSize, subSize, ctaSize,
                showWatermark, watermarkFilePath, nativeFps, -1, -1);
    }

    String buildEndingCardFilterComplex(
            int width, int height, double mainDur, double cardDur, double fadeDur, double mainFadeStart,
            boolean hasAudio, int padX, int padY, int barX, int barW, int barH, String fontArg,
            Path badgeFile, Path headFile, Path subFile, Path ctaFile,
            int badgeSize, int headSize, int subSize, int ctaSize,
            boolean showWatermark, Path watermarkFilePath, String nativeFps,
            int animatedCardIdx, int chimeAudioIdx
    ) {
        String cardDurStr = String.format(java.util.Locale.US, "%.2f", cardDur);
        String fadeDurStr = String.format(java.util.Locale.US, "%.2f", fadeDur);
        String mainDurStr = String.format(java.util.Locale.US, "%.2f", mainDur);
        String safeFps = (nativeFps == null || nativeFps.isBlank()) ? "24" : nativeFps.trim();
        int wmSize = Math.max(18, (int) Math.round(Math.min(width, height) * 0.022));

        StringBuilder cardVf = new StringBuilder();
        if (animatedCardIdx >= 0) {
            cardVf.append("[").append(animatedCardIdx).append(":v]scale=").append(width).append(":").append(height)
                    .append(":force_original_aspect_ratio=decrease:flags=lanczos,pad=").append(width).append(":").append(height)
                    .append(":(ow-iw)/2:(oh-ih)/2,setsar=1,fps=").append(safeFps)
                    .append(",trim=0:").append(cardDurStr).append(",format=yuv420p");
            if (showWatermark && watermarkFilePath != null && Files.isRegularFile(watermarkFilePath)) {
                cardVf.append(",drawtext=").append(fontArg).append("textfile='").append(escapeFilterPath(watermarkFilePath))
                        .append("':expansion=none:x=w-tw-24:y=24:fontsize=").append(wmSize)
                        .append(":fontcolor=white@0.85:box=1:boxcolor=black@0.45:boxborderw=8");
            }
            cardVf.append(",setpts=PTS-STARTPTS[vcard];");
        } else {
            cardVf.append("color=c=#0F2744:s=").append(width).append("x").append(height)
                    .append(":r=").append(safeFps).append(":d=").append(cardDurStr)
                    .append(",format=yuv420p")
                    // 은은한 브랜드 프레임 + 중앙 상단 골드 포인트 바
                    .append(",drawbox=x=").append(padX).append(":y=").append(padY)
                    .append(":w=").append(width - padX * 2).append(":h=").append(height - padY * 2)
                    .append(":color=#D4AF37@0.35:t=2")
                    .append(",drawbox=x=").append(barX).append(":y=").append((int) Math.round(height * 0.31))
                    .append(":w=").append(barW).append(":h=").append(barH).append(":color=#D4AF37@0.95:t=fill")
                    .append(",drawtext=").append(fontArg).append("textfile='").append(escapeFilterPath(badgeFile))
                    .append("':expansion=none:x=(w-tw)/2:y=").append((int) Math.round(height * 0.24))
                    .append(":fontsize=").append(badgeSize).append(":fontcolor=#E8D28A")
                    .append(",drawtext=").append(fontArg).append("textfile='").append(escapeFilterPath(headFile))
                    .append("':expansion=none:x=(w-tw)/2:y=").append((int) Math.round(height * 0.40))
                    .append(":fontsize=").append(headSize).append(":fontcolor=white")
                    .append(",drawtext=").append(fontArg).append("textfile='").append(escapeFilterPath(subFile))
                    .append("':expansion=none:x=(w-tw)/2:y=").append((int) Math.round(height * 0.56))
                    .append(":fontsize=").append(subSize).append(":fontcolor=#D6E4F5")
                    .append(",drawtext=").append(fontArg).append("textfile='").append(escapeFilterPath(ctaFile))
                    .append("':expansion=none:x=(w-tw)/2:y=").append((int) Math.round(height * 0.72))
                    .append(":fontsize=").append(ctaSize).append(":fontcolor=white@0.95:box=1:boxcolor=#1D4ED8@0.75:boxborderw=12");
            if (showWatermark && watermarkFilePath != null && Files.isRegularFile(watermarkFilePath)) {
                cardVf.append(",drawtext=").append(fontArg).append("textfile='").append(escapeFilterPath(watermarkFilePath))
                        .append("':expansion=none:x=w-tw-24:y=24:fontsize=").append(wmSize)
                        .append(":fontcolor=white@0.85:box=1:boxcolor=black@0.45:boxborderw=8");
            }
            cardVf.append(",fade=t=in:st=0:d=").append(fadeDurStr)
                    .append(",fade=t=out:st=").append(String.format(java.util.Locale.US, "%.2f", Math.max(0.2, cardDur - fadeDur)))
                    .append(":d=").append(fadeDurStr)
                    .append(",setpts=PTS-STARTPTS[vcard];");
        }

        StringBuilder fc = new StringBuilder();
        fc.append("[0:v]scale=").append(width).append(":").append(height)
                .append(":force_original_aspect_ratio=decrease:flags=lanczos,pad=")
                .append(width).append(":").append(height)
                .append(":(ow-iw)/2:(oh-ih)/2,setsar=1,fps=").append(safeFps).append(",format=yuv420p,setpts=PTS-STARTPTS")
                .append(",fade=t=out:st=").append(String.format(java.util.Locale.US, "%.2f", mainFadeStart))
                .append(":d=").append(fadeDurStr)
                .append("[vmain];");
        fc.append(cardVf);
        fc.append("[vmain][vcard]concat=n=2:v=1:a=0[vout];");
        String cardAudioExpr = (chimeAudioIdx >= 0)
                ? "[" + chimeAudioIdx + ":a]" + AUDIO_NORM_FILTER
                        + ",volume=0.78,apad=whole_dur=" + cardDurStr
                        + ",atrim=0:" + cardDurStr
                        + ",afade=t=out:st=" + String.format(java.util.Locale.US, "%.2f", Math.max(0.2, cardDur - 0.55))
                        + ":d=0.55,asetpts=PTS-STARTPTS[acard];"
                : "anullsrc=r=44100:cl=stereo,atrim=0:" + cardDurStr
                        + ",asetpts=PTS-STARTPTS," + AUDIO_NORM_FILTER + "[acard];";
        if (hasAudio) {
            fc.append("[0:a]").append(AUDIO_NORM_FILTER)
                    .append(",apad=whole_dur=").append(mainDurStr)
                    .append(",atrim=0:").append(mainDurStr)
                    .append(",asetpts=PTS-STARTPTS")
                    .append(",afade=t=out:st=").append(String.format(java.util.Locale.US, "%.2f", Math.max(0.2, mainDur - 0.65)))
                    .append(":d=0.65[amain];")
                    .append(cardAudioExpr)
                    .append("[amain][acard]concat=n=2:v=0:a=1,")
                    .append(AUDIO_SAFETY_LIMITER).append("[aout]");
        } else if (chimeAudioIdx >= 0) {
            fc.append("anullsrc=r=44100:cl=stereo,atrim=0:").append(mainDurStr)
                    .append(",asetpts=PTS-STARTPTS,").append(AUDIO_NORM_FILTER).append("[amain];")
                    .append(cardAudioExpr)
                    .append("[amain][acard]concat=n=2:v=0:a=1,")
                    .append(AUDIO_SAFETY_LIMITER).append("[aout]");
        } else {
            fc.append("anullsrc=r=44100:cl=stereo,atrim=0:")
                    .append(String.format(java.util.Locale.US, "%.2f", mainDur + cardDur))
                    .append(",asetpts=PTS-STARTPTS,").append(AUDIO_NORM_FILTER).append("[aout]");
        }
        return fc.toString();
    }

    // ==========================================================================
    // 6. 해상도·ffprobe 메타데이터 파싱 및 엔딩카드 텍스트 레이아웃 유틸
    // ==========================================================================

    /** 화면 비율(9:16 / 16:9)과 해상도 등급(720p / 1080p)을 픽셀 {@code [width, height]} 배열로 변환합니다. */
    private static int[] dimensionsFor(AspectRatioCode aspectRatio, VideoResolution resolution) {
        boolean portrait = aspectRatio == AspectRatioCode.PORTRAIT_9_16;
        boolean fhd = resolution == VideoResolution.P1080;
        int w = portrait ? (fhd ? 1080 : 720) : (fhd ? 1920 : 1280);
        int h = portrait ? (fhd ? 1920 : 1280) : (fhd ? 1080 : 720);
        return new int[] { w, h };
    }

    /** ffprobe로 실제 영상의 첫 번째 비디오 스트림 해상도({@code width x height})를 조회하고, 실패 시 안전한 폴백 해상도를 반환합니다. */
    private int[] probeVideoDimensions(Path videoPath, int fallbackWidth, int fallbackHeight) {
        ProcessResult res = runProbeCapture(List.of(
                ffprobeBinary(), "-v", "quiet", "-select_streams", "v:0",
                "-show_entries", "stream=width,height", "-of", "csv=s=x:p=0",
                videoPath.toAbsolutePath().toString()
        ), 5L, 4096);
        int[] parsed = parseDimensionsOutput(res.completed() && res.exitCode() == 0 ? res.output() : null);
        if (parsed != null) {
            return parsed;
        }
        return new int[] {
                fallbackWidth >= 320 ? fallbackWidth : 1280,
                fallbackHeight >= 320 ? fallbackHeight : 720
        };
    }

    /** ffprobe 해상도 출력에서 유효한 {@code WxH}(각 320px 이상) 행을 파싱합니다. */
    static int[] parseDimensionsOutput(String rawOutput) {
        if (rawOutput == null || rawOutput.isBlank()) {
            return null;
        }
        for (String line : rawOutput.split("\\R")) {
            Matcher m = DIMENSIONS_LINE_PATTERN.matcher(line.trim());
            if (m.matches()) {
                try {
                    int w = Integer.parseInt(m.group(1));
                    int h = Integer.parseInt(m.group(2));
                    if (w >= 320 && h >= 320) {
                        return new int[] { w, h };
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return null;
    }

    /** ffprobe 스트림 코덱 타입 출력에 {@code audio} 행이 포함되어 있는지 판별합니다. */
    static boolean parseHasAudioOutput(String rawOutput) {
        if (rawOutput == null || rawOutput.isBlank()) {
            return false;
        }
        return rawOutput.lines().map(String::trim).anyMatch("audio"::equalsIgnoreCase);
    }

    /**
     * ffprobe {@code format=duration} 출력에서 유효한 재생 시간(1.0~60.0초 범위)을 파싱합니다.
     * <p>손상된 헤더가 반환하는 0초·NaN·비정상 초대형 값으로 인해 {@code xfade/apad} 필터가 깨지는 것을 막기 위해 범위를 제한합니다.</p>
     */
    static Double parseDurationOutput(String rawOutput) {
        if (rawOutput == null || rawOutput.isBlank()) {
            return null;
        }
        for (String line : rawOutput.split("\\R")) {
            String trimmed = line.trim();
            if (DURATION_LINE_PATTERN.matcher(trimmed).matches()) {
                try {
                    double probed = Double.parseDouble(trimmed);
                    if (Double.isFinite(probed) && probed >= 1.0 && probed <= 60.0) {
                        return probed;
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return null;
    }

    /** 엔딩카드 문구에서 개행·제어문자를 제거하고 최대 64자로 절단해 레이아웃 붕괴를 방지합니다. */
    private static String sanitizeCardLine(String raw, String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String cleaned = raw.replaceAll("[\\r\\n\\u0000-\\u001F\\u007F]+", " ").trim();
        if (cleaned.length() > 64) {
            cleaned = cleaned.substring(0, 64).trim();
        }
        return cleaned.isBlank() ? fallback : cleaned;
    }

    /** 9:16 세로 엔딩카드에서 긴 한 줄이 좌우 잘리지 않도록 구분자(·, |, 공백) 기준으로 최대 2줄 줄바꿈합니다 (v2.23). */
    public static String wrapCardLineForWidth(String line, int targetEm) {
        if (line == null || line.isBlank() || estimateEmWidth(line) <= targetEm) {
            return line == null ? "" : line;
        }
        String[] sepParts = line.split("\\s*[·|]\\s*");
        if (sepParts.length >= 2) {
            int mid = (sepParts.length + 1) / 2;
            String first = String.join(" · ", java.util.Arrays.copyOfRange(sepParts, 0, mid)).trim();
            String second = String.join(" · ", java.util.Arrays.copyOfRange(sepParts, mid, sepParts.length)).trim();
            if (!first.isEmpty() && !second.isEmpty()) {
                return first + "\n" + second;
            }
        }
        int splitIdx = line.length() / 2;
        int spaceLeft = line.lastIndexOf(' ', splitIdx);
        int spaceRight = line.indexOf(' ', splitIdx);
        int cut = -1;
        if (spaceLeft > 2 && spaceRight > 0) {
            cut = (splitIdx - spaceLeft <= spaceRight - splitIdx) ? spaceLeft : spaceRight;
        } else if (spaceLeft > 2) {
            cut = spaceLeft;
        } else if (spaceRight > 0 && spaceRight < line.length() - 2) {
            cut = spaceRight;
        }
        if (cut > 0) {
            return line.substring(0, cut).trim() + "\n" + line.substring(cut + 1).trim();
        }
        return line;
    }

    /** 가장 긴 줄의 추정 em 폭이 프레임 내부 폭(innerWidthPx) 안에 들도록 fontsize를 동적 축소합니다 (v2.23). */
    public static int fitCardFontSize(String text, int innerWidthPx, int minPx, int desiredPx) {
        if (text == null || text.isBlank() || innerWidthPx <= 0) {
            return Math.max(minPx, desiredPx);
        }
        double maxEm = 1.0;
        for (String seg : text.split("\\R")) {
            maxEm = Math.max(maxEm, estimateEmWidth(seg));
        }
        int fitted = (int) Math.floor(innerWidthPx / (maxEm * 1.04));
        return Math.max(minPx, Math.min(desiredPx, fitted));
    }

    /** 한글(1.0em)·영문/숫자(0.58em)·공백(0.35em) 가중치로 텍스트의 대략적 가로 em 폭을 추정합니다. */
    private static double estimateEmWidth(String s) {
        if (s == null || s.isEmpty()) {
            return 0.0;
        }
        double em = 0.0;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == ' ') {
                em += 0.35;
            } else if (ch < 128) {
                em += 0.58;
            } else {
                em += 1.0;
            }
        }
        return em;
    }

    // ==========================================================================
    // 7. 참조 프레임 추출·연속 영상 컷 슬라이싱·썸네일 및 스토리지 키 파생
    // ==========================================================================

    /**
     * 30초 6컷 다중 참조({@code @ref_2} 인물 일관성)용 주인공 대표 정지 프레임을 JPG로 추출합니다 (v2.16).
     * <p>지정 시점 추출 실패 또는 2KB 미만(검은 프레임 등)이면 1초 지점으로 한 번 더 폴백하며,
     * 스텁 클립(&le;256B)이나 FFmpeg 미설치 환경에서는 안전하게 {@code null}을 반환합니다.</p>
     */
    public String extractReferenceFrameKey(Path clipPath, String outPhotoKey, String seekTimestamp) {
        if (clipPath == null || outPhotoKey == null || outPhotoKey.isBlank() || !Files.isRegularFile(clipPath)) {
            return null;
        }
        try {
            if (Files.size(clipPath) <= 256L || !isFfmpegAvailable()) {
                return null;
            }
            Path outPath = storageService.resolveManagedPath(outPhotoKey);
            Files.createDirectories(outPath.getParent());
            String ts = (seekTimestamp == null || seekTimestamp.isBlank()) ? "00:00:02" : seekTimestamp;
            boolean ok = executeFfmpeg(List.of(
                    ffmpegBinary(), "-y",
                    "-ss", ts,
                    "-i", clipPath.toString(),
                    "-vframes", "1",
                    "-q:v", "2",
                    outPath.toString()
            ));
            if (!ok || !Files.isRegularFile(outPath) || Files.size(outPath) < 2048L) {
                ok = executeFfmpeg(List.of(
                        ffmpegBinary(), "-y",
                        "-ss", "00:00:01",
                        "-i", clipPath.toString(),
                        "-vframes", "1",
                        "-q:v", "2",
                        outPath.toString()
                ));
            }
            if (ok && Files.isRegularFile(outPath) && Files.size(outPath) >= 2048L) {
                return outPhotoKey;
            }
            storageService.deleteQuietly(outPhotoKey);
        } catch (Exception e) {
            storageService.deleteQuietly(outPhotoKey);
            log.debug("Reference frame extraction skipped: {}", e.getMessage());
        }
        return null;
    }

    /**
     * 연속 생성된 15~30초 마스터 영상에서 5초 단위 컷 슬라이스를 프레임 정밀 추출합니다 (v2.17).
     * - S06 검수실에서 특정 5초 구간만 부분 재생성(PARTIAL_REGEN)할 때 나머지 정상 구간을 $0으로 재사용하기 위함입니다.
     * - 실영상(>256B)과 FFmpeg가 준비된 경우에만 실행되며, 스텁 환경에서는 안전하게 null을 반환합니다.
     */
    public String sliceClipSegment(Path sourceVideo, double startSec, double durationSec, String outClipKey) {
        if (sourceVideo == null || outClipKey == null || outClipKey.isBlank()
                || !Files.isRegularFile(sourceVideo) || durationSec <= 0.1) {
            return null;
        }
        try {
            if (Files.size(sourceVideo) <= 256L || !isFfmpegAvailable()) {
                return null;
            }
            Path outPath = storageService.resolveManagedPath(outClipKey);
            Files.createDirectories(outPath.getParent());
            String ssArg = String.format(java.util.Locale.US, "%.3f", Math.max(0.0, startSec));
            String durArg = String.format(java.util.Locale.US, "%.3f", durationSec);
            boolean ok = executeFfmpeg(List.of(
                    ffmpegBinary(), "-y",
                    "-ss", ssArg,
                    "-i", sourceVideo.toString(),
                    "-t", durArg,
                    "-c:v", "libx264", "-pix_fmt", "yuv420p", "-preset", "veryfast",
                    "-c:a", "aac", "-b:a", AUDIO_BITRATE,
                    "-movflags", "+faststart",
                    outPath.toString()
            ));
            if (ok && Files.isRegularFile(outPath) && Files.size(outPath) > 256L) {
                return outClipKey;
            }
            storageService.deleteQuietly(outClipKey);
        } catch (Exception e) {
            storageService.deleteQuietly(outClipKey);
            log.debug("Continuous segment slicing skipped ({}s+{}s): {}", startSec, durationSec, e.getMessage());
        }
        return null;
    }

    /** 2막(15초×2막) 연속 생성 시 1막의 후반부 대표 프레임을 추출해 2막 @ref 일관성 참조로 사용합니다. */
    public String extractLateReferenceFrameKey(Path clipPath, String outPhotoKey, double fallbackDurationSec) {
        double probed = probeClipDurationSec(clipPath, Math.max(3, (int) Math.round(fallbackDurationSec)));
        double seekSec = Math.max(1.0, probed - 1.2);
        return extractReferenceFrameKey(clipPath, outPhotoKey,
                String.format(java.util.Locale.US, "%.2f", seekSec));
    }

    /** 대표 프레임 스마트 썸네일 추출 명령 (10fps·720p 축소 후 25프레임[2.5초] 중 대표 밝기 프레임 선택 — ~29MB 저메모리) */
    public List<String> buildSmartThumbnailCommand(Path videoPath, Path outputThumbPath) {
        return List.of(
                ffmpegBinary(), "-y",
                "-ss", "00:00:00.5",
                "-i", videoPath.toString(),
                "-vf", "fps=10,scale='min(720,iw)':-2,thumbnail=n=25",
                "-frames:v", "1",
                "-q:v", "4",
                outputThumbPath.toString()
        );
    }

    /** 대표 프레임 썸네일 추출 명령 (1초 지점 우선, 1초 미만 영상은 0초 폴백) */
    public List<String> buildThumbnailCommand(Path videoPath, Path outputThumbPath, String seekTimestamp) {
        return List.of(
                ffmpegBinary(), "-y",
                "-ss", seekTimestamp,
                "-i", videoPath.toString(),
                "-vframes", "1",
                "-q:v", "4",
                outputThumbPath.toString()
        );
    }

    /** 영상 스토리지 키({@code .mp4/.webm})로부터 동일 토큰의 썸네일 JPG 스토리지 키를 도출합니다. */
    public static String extractThumbnailKey(String videoStorageKey) {
        if (videoStorageKey == null || videoStorageKey.isBlank()) {
            return null;
        }
        String replaced = videoStorageKey.replaceFirst("(?i)\\.(mp4|webm)$", ".jpg");
        return replaced.equals(videoStorageKey) ? null : replaced;
    }

    /** 영상 스토리지 키로부터 자막·워터마크 burn-in 전 클린 마스터 경로({@code {token}-raw.mp4})를 도출합니다. */
    public static String extractRawMasterKey(String videoStorageKey) {
        if (videoStorageKey == null || videoStorageKey.isBlank()) {
            return null;
        }
        if (videoStorageKey.toLowerCase(java.util.Locale.ROOT).endsWith("-raw.mp4")) {
            return videoStorageKey;
        }
        String replaced = videoStorageKey.replaceFirst("(?i)\\.(mp4|webm)$", "-raw.mp4");
        return replaced.equals(videoStorageKey) ? null : replaced;
    }

    /** 실영상에서 스마트 대표 프레임(thumbnail=n=75 → 실패 시 1초 → 0초 폴백) 썸네일 JPG를 추출하고 공개 URL을 반환합니다. 실패 시 조용히 {@code null} 반환. */
    private String extractThumbnailIfPossible(Path videoPath, String thumbKey) {
        if (thumbKey == null || videoPath == null || !Files.isRegularFile(videoPath)) {
            return null;
        }
        try {
            if (Files.size(videoPath) <= 256L || !isFfmpegAvailable()) {
                return null;
            }
            Path thumbPath = storageService.resolveManagedPath(thumbKey);
            Files.createDirectories(thumbPath.getParent());
            boolean ok = executeFfmpeg(buildSmartThumbnailCommand(videoPath, thumbPath), 15L);
            if (!ok || !Files.isRegularFile(thumbPath) || Files.size(thumbPath) == 0) {
                ok = executeFfmpeg(buildThumbnailCommand(videoPath, thumbPath, "00:00:01"), 15L);
            }
            if (!ok || !Files.isRegularFile(thumbPath) || Files.size(thumbPath) == 0) {
                ok = executeFfmpeg(buildThumbnailCommand(videoPath, thumbPath, "00:00:00"), 15L);
            }
            if (ok && Files.isRegularFile(thumbPath) && Files.size(thumbPath) > 0) {
                return "/api/v1/files/" + thumbKey;
            }
            storageService.deleteQuietly(thumbKey);
        } catch (Exception e) {
            storageService.deleteQuietly(thumbKey);
            log.debug("Thumbnail extraction skipped: {}", e.getMessage());
        }
        return null;
    }

    // ==========================================================================
    // 8. FFmpeg/ffprobe 런타임 진단·메타데이터 프로브 및 프로세스 트리 안전 관리
    // ==========================================================================

    /** S08 시스템 런타임 진단용: 비동기 바운드 stdout 드레인으로 데드락 없이 FFmpeg 버전과 한글 폰트 존재 여부를 점검합니다 (QA10 P1-7). */
    public FfmpegDiagnostics inspectRuntime() {
        String bin = ffmpegBinary();
        boolean available = false;
        String versionLine = null;
        ProcessResult res = runProcessCapture(List.of(bin, "-version"), 5L, 65_536);
        if (res.completed() && res.exitCode() == 0) {
            available = true;
            int nl = res.output().indexOf('\n');
            versionLine = (nl > 0 ? res.output().substring(0, nl) : res.output()).trim();
        }
        Path resolvedFont = resolveEffectiveFontPath();
        String configuredFont = aiProperties.getFfmpeg().getFontPath();
        String effectiveFont = resolvedFont != null
                ? resolvedFont.toString()
                : ((configuredFont != null && !configuredFont.isBlank()) ? configuredFont.trim() : DEFAULT_LINUX_CJK_FONT);
        boolean fontExists = resolvedFont != null;
        return new FfmpegDiagnostics(available, bin, versionLine, effectiveFont, fontExists);
    }

    private String ffmpegBinary() {
        String bin = aiProperties.getFfmpeg().getBinary();
        return bin == null || bin.isBlank() ? "ffmpeg" : bin.trim();
    }

    String ffprobeBinary() {
        return deriveFfprobeBinary(ffmpegBinary());
    }

    /** 설정된 {@code ffmpeg(.exe)} 경로에서 같은 디렉터리의 {@code ffprobe(.exe)} 바이너리 경로를 파생합니다. */
    static String deriveFfprobeBinary(String ffmpegBin) {
        String safe = (ffmpegBin == null || ffmpegBin.isBlank()) ? "ffmpeg" : ffmpegBin.trim();
        return safe.replaceAll("(?i)ffmpeg([^/\\\\]*)$", "ffprobe$1");
    }

    /**
     * 클립에 실제 오디오 스트림이 포함되어 있는지 {@code ffprobe}로 검사합니다.
     * <p>단위 테스트/Stub 플레이스홀더(&le;256B)에서는 기본 파이프라인 명령 검증을 위해 {@code true}를 반환하고,
     * 실파일(&gt;256B)에서 {@code ffprobe} 실패·타임아웃이 나면 합성 중단을 막기 위해 {@code false}(무음 소스 대체)로 fail-safe 처리합니다.</p>
     */
    boolean clipHasAudioStream(Path clipPath) {
        if (clipPath == null || !Files.isRegularFile(clipPath)) {
            return true;
        }
        boolean realMediaFile;
        try {
            realMediaFile = Files.size(clipPath) > 256L;
        } catch (IOException e) {
            return false;
        }
        if (!realMediaFile) {
            return true;
        }
        ProcessResult res = runProbeCapture(List.of(
                ffprobeBinary(), "-v", "quiet", "-select_streams", "a:0",
                "-show_entries", "stream=codec_type", "-of", "csv=p=0",
                clipPath.toAbsolutePath().toString()
        ), 5L, 4096);
        // 실파일(>256B)에서 ffprobe 실패/타임아웃 시 fail-safe로 무음 소스(aevalsrc) 대체 (QA10 P1-7, v2.30)
        if (!res.completed() || res.exitCode() != 0) {
            return false;
        }
        return parseHasAudioOutput(res.output());
    }

    /** 실클립(>256B)의 정확한 재생 길이(초)를 ffprobe로 측정해 xfade ↔ acrossfade 프레임 드리프트를 방지합니다. */
    public double probeClipDurationSec(Path clipPath, int fallbackSec) {
        double fallback = Math.max(1.0, fallbackSec);
        if (clipPath == null || !Files.isRegularFile(clipPath)) {
            return fallback;
        }
        try {
            if (Files.size(clipPath) <= 256L) {
                return fallback;
            }
        } catch (IOException e) {
            return fallback;
        }
        ProcessResult res = runProbeCapture(List.of(
                ffprobeBinary(), "-v", "quiet", "-show_entries", "format=duration",
                "-of", "csv=p=0", clipPath.toAbsolutePath().toString()
        ), 5L, 4096);
        if (!res.completed() || res.exitCode() != 0) {
            return fallback;
        }
        Double probed = parseDurationOutput(res.output());
        return probed != null ? probed : fallback;
    }

    /** ffprobe 전용 실행 헬퍼: stderr를 폐기(DISCARD)해 경고 문구가 CSV/수치 파싱 출력에 섞이지 않도록 격리합니다. */
    private ProcessResult runProbeCapture(List<String> command, long timeoutSeconds, int maxOutputBytes) {
        return runProcessInternal(command, timeoutSeconds, maxOutputBytes, false);
    }

    /** FFmpeg 실행/진단용 헬퍼: stderr를 stdout으로 병합해 오류 원인(마지막 64KB)을 함께 수집합니다. */
    private ProcessResult runProcessCapture(List<String> command, long timeoutSeconds, int maxOutputBytes) {
        return runProcessInternal(command, timeoutSeconds, maxOutputBytes, true);
    }

    /**
     * 외부 FFmpeg/ffprobe 프로세스를 타임아웃과 고정 크기 링 버퍼(Ring Buffer)로 안전하게 실행합니다.
     *
     * <p><b>왜 링 버퍼 비동기 드레인이 필요한가?</b><br>
     * FFmpeg는 인코딩 진행률 로그를 대량 출력하므로, 별도 스레드로 즉시 소비하지 않으면 OS 파이프 버퍼가 가득 차
     * 프로세스가 영구 정지(데드락)합니다. 동시에 전체 출력을 무제한 누적하면 OOM 위험이 있으므로,
     * 마지막 {@code maxOutputBytes} 바이트만 원형 버퍼에 보존하여 오류 진단 시 가장 중요한 꼬리(tail) 로그를 확보합니다.</p>
     */
    private ProcessResult runProcessInternal(
            List<String> command,
            long timeoutSeconds,
            int maxOutputBytes,
            boolean mergeStderr
    ) {
        Process p = null;
        Thread drainer = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(command);
            if (mergeStderr) {
                pb.redirectErrorStream(true);
            } else {
                pb.redirectError(ProcessBuilder.Redirect.DISCARD);
            }
            p = pb.start();
            // stdin을 즉시 닫아 FFmpeg가 대화형 덮어쓰기 프롬프트 입력을 기다리며 멈추는 현상을 원천 차단
            try {
                p.getOutputStream().close();
            } catch (IOException ignored) {
            }
            final Process started = p;
            final int cap = Math.max(1024, maxOutputBytes);
            final byte[] ring = new byte[cap];
            final int[] ringPos = { 0 };
            final long[] totalWritten = { 0L };
            drainer = new Thread(() -> {
                byte[] buf = new byte[4096];
                try (InputStream in = started.getInputStream()) {
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        int off = 0;
                        int len = n;
                        if (len >= cap) {
                            System.arraycopy(buf, off + len - cap, ring, 0, cap);
                            ringPos[0] = 0;
                            totalWritten[0] += len;
                        } else {
                            int first = Math.min(len, cap - ringPos[0]);
                            System.arraycopy(buf, off, ring, ringPos[0], first);
                            if (len > first) {
                                System.arraycopy(buf, off + first, ring, 0, len - first);
                            }
                            ringPos[0] = (ringPos[0] + len) % cap;
                            totalWritten[0] += len;
                        }
                    }
                } catch (IOException ignored) {
                }
            }, "ffmpeg-stdout-drainer");
            drainer.setDaemon(true);
            drainer.start();

            boolean finished = p.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!finished) {
                destroyProcessTreeQuietly(p, drainer);
                return new ProcessResult(false, -1, "");
            }
            drainer.join(1000);
            // 링 버퍼가 한 바퀴 이상 회전했으면 ringPos부터 끝까지 + 0부터 ringPos 직전까지를 이어 시간순 꼬리 바이트 복원
            int filled = (int) Math.min(totalWritten[0], cap);
            byte[] tailBytes = new byte[filled];
            if (totalWritten[0] <= cap) {
                System.arraycopy(ring, 0, tailBytes, 0, filled);
            } else {
                int start = ringPos[0];
                int first = cap - start;
                System.arraycopy(ring, start, tailBytes, 0, first);
                System.arraycopy(ring, 0, tailBytes, first, start);
            }
            return new ProcessResult(true, p.exitValue(), new String(tailBytes, StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            try {
                destroyProcessTreeQuietly(p, drainer);
            } finally {
                Thread.currentThread().interrupt();
            }
            return new ProcessResult(false, -1, "");
        } catch (Exception e) {
            destroyProcessTreeQuietly(p, drainer);
            return new ProcessResult(false, -1, "");
        }
    }

    /**
     * 타임아웃·인터럽트·예외 발생 시 FFmpeg 본체뿐만 아니라 모든 하위 자식 프로세스({@code descendants})까지
     * 강제 종료하고, stdout 드레인 스레드 회수까지 마쳐 고아/좀비 프로세스와 파일 잠금 잔류를 차단합니다.
     */
    private static void destroyProcessTreeQuietly(Process p, Thread drainer) {
        if (p != null) {
            try {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
            } catch (Exception ignored) {
            }
            p.destroyForcibly();
            try {
                p.waitFor(2, TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            } catch (Exception ignored) {
            }
        }
        if (drainer != null) {
            try {
                drainer.join(500);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** 현재 서버 환경에서 설정된 FFmpeg 바이너리가 정상 실행 가능한지 확인합니다. */
    public boolean isFfmpegAvailable() {
        ProcessResult res = runProcessCapture(List.of(ffmpegBinary(), "-version"), 5L, 4096);
        return res.completed() && res.exitCode() == 0;
    }

    /** FFmpeg 합성 명령을 최대 180초 제한으로 실행하고, 비정상 종료 시 로그 끝 1,200자를 경고 출력합니다. */
    private boolean executeFfmpeg(List<String> command) {
        return executeFfmpeg(command, FFMPEG_TIMEOUT_SECONDS);
    }

    /** FFmpeg 명령을 지정된 타임아웃(초) 제한으로 실행합니다 (썸네일 15초, 본합성 180초). */
    private boolean executeFfmpeg(List<String> command, long timeoutSeconds) {
        // 비동기 바운드 드레인(64KB)으로 파이프 데드락을 방지하면서도 실패 시 FFmpeg 오류 원인을 로그로 보존
        ProcessResult res = runProcessCapture(command, timeoutSeconds, 65_536);
        if (!res.completed()) {
            log.warn("FFmpeg command timed out after {}s", timeoutSeconds);
            return false;
        }
        if (res.exitCode() != 0) {
            String out = res.output() == null ? "" : res.output().trim();
            String tail = out.length() > 1200 ? out.substring(out.length() - 1200) : out;
            log.warn("FFmpeg command failed (exit={}): {}", res.exitCode(), tail);
            return false;
        }
        return true;
    }

    // ==========================================================================
    // 9. ASS/SRT 자막 색상 스타일·한글 폰트 탐색 및 FFmpeg 필터 경로 이스케이프
    // ==========================================================================

    /** 기본 폰트(Noto Sans CJK KR) 기준으로 libass {@code force_style} 문자열을 반환하는 오버로드. */
    public static String forceStyleFor(SubtitleStyleCode style) {
        return forceStyleFor(style, null);
    }

    /**
     * {@link SubtitleStyleCode}를 FFmpeg {@code subtitles} 필터(libass)의 {@code force_style} 문자열로 변환합니다.
     *
     * <p><b>ASS 색상 표기 주의 ({@code &HAABBGGRR}):</b> 일반 웹 RGB가 아니라 <b>알파-파랑-초록-빨강(ABGR)</b> 역순입니다
     * (알파 {@code 00}=불투명, {@code FF}=완전 투명). {@code Alignment=2}는 하단 중앙, {@code MarginV=36}은 하단 안전 여백입니다.</p>
     * <ul>
     *   <li>{@code HIGHLIGHT_YELLOW}: 불투명 노란 하이라이트 바({@code BackColour=&H0015CCFA} = RGB {@code #FACC15}, {@code BorderStyle=4}) + 굵은 진한 네이비 글씨({@code #111827}).</li>
     *   <li>{@code NAVY_BAR}: 반투명 브랜드 네이비 바({@code BackColour=&HBF753D0F}, {@code BorderStyle=4}) + 흰색 글씨.</li>
     *   <li>{@code CLEAN_WHITE}: 배경 박스 없이 흰색 글씨 + 2px 검정 외곽선({@code BorderStyle=1, Outline=2}).</li>
     * </ul>
     */
    public static String forceStyleFor(SubtitleStyleCode style, String fontPath) {
        SubtitleStyleCode canonical = (style == null ? SubtitleStyleCode.CINEMA_WHITE : style).canonical();
        String fontName = (fontPath != null && fontPath.toLowerCase(Locale.ROOT).contains("malgun"))
                ? "Malgun Gothic"
                : "Pretendard";
        return switch (canonical) {
            case HIGHLIGHT_YELLOW ->
                    "FontName=" + fontName + ",FontSize=20,PrimaryColour=&H00271811,BackColour=&H0015CCFA,BorderStyle=4,Outline=0,Shadow=2,Bold=1,Alignment=2,MarginV=36";
            case CNSU_BADGE ->
                    "FontName=" + fontName + ",FontSize=20,PrimaryColour=&H00FFFFFF,BackColour=&H40753D0F,BorderStyle=4,Outline=0,Shadow=2,Bold=1,Alignment=2,MarginV=36";
            case CINEMA_SERIF ->
                    "FontName=Gowun Batang,FontSize=20,PrimaryColour=&H00F8FAFC,OutlineColour=&H40000000,BorderStyle=1,Outline=2,Shadow=2,Bold=1,Alignment=2,MarginV=36";
            case SHORTS_POP ->
                    "FontName=Black Han Sans,FontSize=22,PrimaryColour=&H00FFFFFF,OutlineColour=&H00000000,BorderStyle=1,Outline=3,Shadow=2,Alignment=2,MarginV=36";
            default ->
                    "FontName=" + fontName + ",FontSize=20,PrimaryColour=&H00FFFFFF,OutlineColour=&H00000000,BorderStyle=1,Outline=2,Alignment=2,MarginV=36";
        };
    }

    /** 방송·시네마급 H.264 마스터링 인코딩 파라미터(CRF 17 · fast · High · BT.709 · v6.0 2.8x 고속화)를 추가합니다. */
    static void appendCinemaVideoCodecArgs(List<String> cmd) {
        cmd.add("-c:v");
        cmd.add("libx264");
        cmd.add("-crf");
        cmd.add("17");
        cmd.add("-preset");
        cmd.add("fast");
        cmd.add("-profile:v");
        cmd.add("high");
        cmd.add("-pix_fmt");
        cmd.add("yuv420p");
        cmd.add("-colorspace");
        cmd.add("bt709");
        cmd.add("-color_primaries");
        cmd.add("bt709");
        cmd.add("-color_trc");
        cmd.add("bt709");
    }

    /** ASS v4+ 파일이면 {@code ass=...:fontsdir=...}, 레거시 SRT이면 {@code subtitles=...:force_style=...} 필터식을 반환합니다. */
    private String buildSubtitleFilterExpr(Path subtitlePath, SubtitleStyleCode style) {
        String name = subtitlePath.getFileName() == null ? "" : subtitlePath.getFileName().toString().toLowerCase(Locale.ROOT);
        String escaped = escapeFilterPath(subtitlePath);
        if (name.endsWith(".ass")) {
            Path fontsDir = subtitleAssGeneratorService != null ? subtitleAssGeneratorService.resolveFontsDir() : null;
            if (fontsDir != null && Files.isDirectory(fontsDir)) {
                return "ass=filename='" + escaped + "':fontsdir='" + escapeFilterPath(fontsDir) + "'";
            }
            return "ass=filename='" + escaped + "'";
        }
        return "subtitles=filename='" + escaped + "':force_style='"
                + forceStyleFor(style, resolveEffectiveFontPathString()) + "'";
    }

    /** 해상도 비례 AI 기본법 워터마크 {@code drawtext} 필터식을 생성합니다 (9:16 세로 1920p는 단변 1080p 기준 24px로 과대 확대 방지). */
    private String buildWatermarkFilterExpr(Path watermarkFilePath, int videoHeight) {
        int refShortSide = videoHeight > 1200 ? (int) Math.round(videoHeight * 9.0 / 16.0) : Math.max(720, videoHeight);
        int wmFontSize = Math.max(18, (int) Math.round(refShortSide * 0.022));
        return "drawtext=" + resolveFontArg() + "textfile='" + escapeFilterPath(watermarkFilePath)
                + "':expansion=none:x=w-tw-24:y=24:fontsize=" + wmFontSize
                + ":fontcolor=white@0.88:box=1:boxcolor=black@0.45:boxborderw=8";
    }

    /** ffprobe로 영상의 실제 FPS(예: 24/1 → 24.0)를 조회해 30fps 강제 변환에 의한 3:2 풀다운 저더를 제거합니다. */
    public double probeVideoFps(Path videoPath, double fallbackFps) {
        if (videoPath == null || !isRealMediaSize(videoPath)) {
            return fallbackFps;
        }
        ProcessResult res = runProbeCapture(List.of(
                ffprobeBinary(), "-v", "quiet", "-select_streams", "v:0",
                "-show_entries", "stream=r_frame_rate", "-of", "csv=p=0",
                videoPath.toAbsolutePath().toString()
        ), 5L, 4096);
        if (res.completed() && res.exitCode() == 0 && res.output() != null) {
            for (String line : res.output().split("\\R")) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) continue;
                try {
                    double parsed;
                    if (trimmed.contains("/")) {
                        String[] p = trimmed.split("/");
                        double num = Double.parseDouble(p[0].trim());
                        double den = Double.parseDouble(p[1].trim());
                        if (den <= 0) continue;
                        parsed = num / den;
                    } else {
                        parsed = Double.parseDouble(trimmed);
                    }
                    if (Double.isFinite(parsed) && parsed >= 15.0 && parsed <= 60.0) {
                        return parsed;
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return fallbackFps;
    }

    private static String formatFpsArg(double fps) {
        if (Math.abs(fps - Math.rint(fps)) < 0.05) {
            return String.valueOf((int) Math.rint(fps));
        }
        return String.format(Locale.US, "%.3f", fps);
    }

    private static boolean isRealMediaSize(Path p) {
        try {
            return p != null && Files.isRegularFile(p) && Files.size(p) > 256L;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Step 2 TVCF 3-Layer + SFX 단일 패스 마스터 합성기 (v2.0).
     *
     * <p>단 1회 CRF 17 인코딩으로 아래 5개 레이어를 완벽히 통합합니다:</p>
     * <ol>
     *   <li>Layer 0: 원본 클린 마스터({@code -raw.mp4})</li>
     *   <li>Layer 1: Remotion 인물 뒤 대형 타이포그래피({@code behindOverlay}, VP9/ProRes 투명 알파)</li>
     *   <li>Layer 2: 학교 RTX 4090 RVM 알파 매트({@code matteVideo})로 분리한 인물 전경({@code alphamerge}) — <b>인물이 글자 앞을 지나가는 TVCF 연출!</b></li>
     *   <li>Layer 3: Remotion 전면 모션 타이틀·배지({@code frontOverlay})</li>
     *   <li>Layer 4: ASS v4+ 시네마 자막 + 해상도 비례 AI 워터마크 + 타임스탬프 SFX 믹싱</li>
     * </ol>
     */
    public Optional<SubtitleRecomposeResult> composeTvcfLayers(TvcfCompositeRequest req) {
        if (req == null || req.rawMasterKey() == null || req.rawMasterKey().isBlank()
                || storageService.sizeBytes(req.rawMasterKey()) <= 256L || !isFfmpegAvailable()) {
            return Optional.empty();
        }
        Path rawPath = storageService.resolveManagedPath(req.rawMasterKey());
        String token = newPhysicalMediaToken();
        String outKey = "videos/" + token + ".mp4";
        String newRawKey = extractRawMasterKey(outKey);
        String tempAssKey = "videos/" + token + ".ass";
        String wmKey = "videos/" + token + ".wm.txt";
        boolean attachEndingCard = req.endingCard() != null && req.endingCard().enabled();
        String burnedTempKey = attachEndingCard ? "videos/" + token + ".tvcf.mp4" : null;
        Path outPath = storageService.resolveManagedPath(outKey);
        Path targetPath = attachEndingCard ? storageService.resolveManagedPath(burnedTempKey) : outPath;
        Path tempAssPath = storageService.resolveManagedPath(tempAssKey);
        Path wmPath = storageService.resolveManagedPath(wmKey);
        String thumbKey = null;
        boolean ok = false;
        try {
            Files.createDirectories(outPath.getParent());
            int[] fallbackDims = dimensionsFor(req.aspectRatio(), req.resolution());
            int[] dims = probeVideoDimensions(rawPath, fallbackDims[0], fallbackDims[1]);
            boolean applyUpscale = req.upscaleTo1080p() && Math.max(dims[0], dims[1]) < 1920;
            int width;
            int height;
            if (applyUpscale) {
                boolean portrait = dims[1] > dims[0];
                width = portrait ? 1080 : 1920;
                height = portrait ? 1920 : 1080;
            } else {
                width = dims[0];
                height = dims[1];
            }

            Path activeAss = null;
            if (req.subtitleStyle() != SubtitleStyleCode.NONE && req.cues() != null && !req.cues().isEmpty()) {
                subtitleAssGeneratorService.writeAssFile(tempAssPath, req.cues(), req.subtitleStyle(), req.aspectRatio());
                if (Files.isRegularFile(tempAssPath) && Files.size(tempAssPath) > 0) {
                    activeAss = tempAssPath;
                }
            }
            Path activeWm = null;
            if (req.showWatermark() && req.watermarkText() != null && !req.watermarkText().isBlank()) {
                String safeWm = req.watermarkText().replaceAll("[\\r\\n\\u0000-\\u001F\\u007F]+", " ").trim();
                Files.writeString(wmPath, safeWm, StandardCharsets.UTF_8);
                activeWm = wmPath;
            }

            // v6.0 단일 패스 엔딩카드 통합: Remotion 애니메이션 엔딩카드가 있으면 본편 + 엔딩카드를
            // 단 1회 H.264 인코딩으로 결합(기존 2-Pass 재인코딩 25~40초 완전 제거!). 실패 시 2-Pass 폴백 안전망 유지.
            boolean canSinglePassEnding = attachEndingCard && isRealMediaSize(req.animatedEndingCardPath());
            Path chimeWav = (canSinglePassEnding && sfxLibraryService != null)
                    ? sfxLibraryService.resolveSfxWav(SfxLibraryService.SfxType.CHIME) : null;
            boolean rendered = false;
            if (canSinglePassEnding) {
                List<String> singleCmd = buildTvcfLayerCompositeCommand(
                        rawPath, req.behindOverlayPath(), req.matteVideoPath(), req.frontOverlayPath(),
                        activeAss, req.subtitleStyle(), activeWm, req.sfxTriggers(),
                        req.tvcfBgmPath(), req.colorLook(), applyUpscale, req.foleyAudioPath(),
                        req.animatedEndingCardPath(), chimeWav, req.showWatermark(),
                        width, height, outPath);
                rendered = executeFfmpeg(singleCmd) && Files.isRegularFile(outPath) && Files.size(outPath) > 0;
                if (!rendered) {
                    log.warn("v6.0 single-pass TVCF+EndingCard failed — falling back to 2-pass composite");
                }
            }
            if (!rendered) {
                List<String> cmd = buildTvcfLayerCompositeCommand(
                        rawPath, req.behindOverlayPath(), req.matteVideoPath(), req.frontOverlayPath(),
                        activeAss, req.subtitleStyle(), activeWm, req.sfxTriggers(),
                        req.tvcfBgmPath(), req.colorLook(), applyUpscale, req.foleyAudioPath(),
                        width, height, targetPath);
                rendered = executeFfmpeg(cmd) && Files.isRegularFile(targetPath) && Files.size(targetPath) > 0;
                if (rendered && attachEndingCard) {
                    rendered = appendOfficialEndingCard(
                            targetPath, outPath, req.endingCard(), req.showWatermark(), activeWm,
                            width, height, Math.max(5, req.fallbackDurationSec()), req.animatedEndingCardPath());
                    if (!rendered) {
                        Files.move(targetPath, outPath, StandardCopyOption.REPLACE_EXISTING);
                        rendered = Files.isRegularFile(outPath) && Files.size(outPath) > 0;
                    }
                }
            }
            if (rendered && Files.isRegularFile(outPath) && Files.size(outPath) > 0) {
                Path newRawPath = storageService.resolveManagedPath(newRawKey);
                Files.copy(rawPath, newRawPath, StandardCopyOption.REPLACE_EXISTING);
                thumbKey = extractThumbnailKey(outKey);
                String thumbUrl = extractThumbnailIfPossible(outPath, thumbKey);
                ok = true;
                return Optional.of(new SubtitleRecomposeResult(
                        outKey, "/api/v1/files/" + outKey, thumbUrl != null ? thumbKey : null, newRawKey));
            }
            return Optional.empty();
        } catch (Exception e) {
            log.warn("TVCF 3-layer FFmpeg composite failed: {}", e.getMessage());
            return Optional.empty();
        } finally {
            storageService.deleteQuietly(tempAssKey);
            storageService.deleteQuietly(wmKey);
            if (burnedTempKey != null) {
                storageService.deleteQuietly(burnedTempKey);
            }
            if (!ok) {
                storageService.deleteQuietly(outKey);
                storageService.deleteQuietly(newRawKey);
                if (thumbKey != null) {
                    storageService.deleteQuietly(thumbKey);
                }
            }
        }
    }

    /** TVCF 3-Layer(Behind + RVM Subject Alphamerge + Front) + ASS 자막 + SFX 단일 패스 FFmpeg 명령 (하위 호환 오버로드). */
    public List<String> buildTvcfLayerCompositeCommand(
            Path rawVideoPath,
            Path behindOverlayPath,
            Path matteVideoPath,
            Path frontOverlayPath,
            Path assSubtitlePath,
            SubtitleStyleCode subtitleStyle,
            Path watermarkFilePath,
            List<SfxTrigger> sfxTriggers,
            int width,
            int height,
            Path outputPath
    ) {
        return buildTvcfLayerCompositeCommand(
                rawVideoPath, behindOverlayPath, matteVideoPath, frontOverlayPath,
                assSubtitlePath, subtitleStyle, watermarkFilePath, sfxTriggers,
                null, width, height, outputPath);
    }

    /** TVCF 3-Layer + ASS 자막 + SFX + RTX 4090 MusicGen 사이드체인 덕킹 BGM 단일 패스 FFmpeg 명령을 조립합니다 (v2.1 하위 호환 오버로드). */
    public List<String> buildTvcfLayerCompositeCommand(
            Path rawVideoPath,
            Path behindOverlayPath,
            Path matteVideoPath,
            Path frontOverlayPath,
            Path assSubtitlePath,
            SubtitleStyleCode subtitleStyle,
            Path watermarkFilePath,
            List<SfxTrigger> sfxTriggers,
            Path tvcfBgmPath,
            int width,
            int height,
            Path outputPath
    ) {
        return buildTvcfLayerCompositeCommand(
                rawVideoPath, behindOverlayPath, matteVideoPath, frontOverlayPath,
                assSubtitlePath, subtitleStyle, watermarkFilePath, sfxTriggers,
                tvcfBgmPath, null, false, null, width, height, outputPath);
    }

    /**
     * v3.0 TVCF 시네마 마스터 단일 패스 FFmpeg 명령 조립기:
     * - [0:v] 원본 영상에만 Lanczos 1080p + CAS 샤프닝 + 원패스 시네마 컬러 룩(LUT/색보정/35mm 그레인)을 선적용해
     *   배경과 RVM 전경 인물의 톤을 완벽 통일하고, Remotion 타이포·ASS 자막은 색 틀어짐 없이 선명하게 합성합니다.
     * - 오디오는 대사/네이티브 + MusicGen 덕킹 BGM + 방송 SFX + 선택적 MMAudio 44.1kHz 현장 Foley 4계층을 한 번에 마스터링합니다.
     */
    public List<String> buildTvcfLayerCompositeCommand(
            Path rawVideoPath,
            Path behindOverlayPath,
            Path matteVideoPath,
            Path frontOverlayPath,
            Path assSubtitlePath,
            SubtitleStyleCode subtitleStyle,
            Path watermarkFilePath,
            List<SfxTrigger> sfxTriggers,
            Path tvcfBgmPath,
            CinemaColorLook colorLook,
            boolean applyCasUpscale,
            Path foleyAudioPath,
            int width,
            int height,
            Path outputPath
    ) {
        return buildTvcfLayerCompositeCommand(
                rawVideoPath, behindOverlayPath, matteVideoPath, frontOverlayPath,
                assSubtitlePath, subtitleStyle, watermarkFilePath, sfxTriggers,
                tvcfBgmPath, colorLook, applyCasUpscale, foleyAudioPath,
                null, null, false, width, height, outputPath);
    }

    /**
     * v6.0 TVCF 시네마 마스터 + 애니메이션 공식 엔딩카드 단일 패스 FFmpeg 명령 조립기:
     * {@code animatedEndingCardPath}가 제공되면 본편 3-Layer/색보정/자막/BGM/SFX와 2.5초 공식 엔딩카드+차임을
     * 단 1회 H.264 인코딩으로 결합해 기존 2-Pass 재인코딩 병목을 제거합니다.
     */
    public List<String> buildTvcfLayerCompositeCommand(
            Path rawVideoPath,
            Path behindOverlayPath,
            Path matteVideoPath,
            Path frontOverlayPath,
            Path assSubtitlePath,
            SubtitleStyleCode subtitleStyle,
            Path watermarkFilePath,
            List<SfxTrigger> sfxTriggers,
            Path tvcfBgmPath,
            CinemaColorLook colorLook,
            boolean applyCasUpscale,
            Path foleyAudioPath,
            Path animatedEndingCardPath,
            Path endingChimeWavPath,
            boolean watermarkOnEndingCard,
            int width,
            int height,
            Path outputPath
    ) {
        List<String> cmd = new ArrayList<>();
        cmd.add(ffmpegBinary());
        cmd.add("-nostdin");
        cmd.add("-y");
        cmd.add("-i");
        cmd.add(rawVideoPath.toString());

        int nextIdx = 1;
        int behindIdx = -1;
        if (behindOverlayPath != null && Files.isRegularFile(behindOverlayPath)) {
            behindIdx = nextIdx++;
            String behindLower = behindOverlayPath.toString().toLowerCase(Locale.ROOT);
            if (behindLower.endsWith(".vp8.webm")) {
                cmd.add("-c:v");
                cmd.add("libvpx");
            } else if (behindLower.endsWith(".webm")) {
                cmd.add("-c:v");
                cmd.add("libvpx-vp9");
            }
            cmd.add("-i");
            cmd.add(behindOverlayPath.toString());
        }
        int matteIdx = -1;
        if (behindIdx >= 0 && matteVideoPath != null && Files.isRegularFile(matteVideoPath)) {
            matteIdx = nextIdx++;
            cmd.add("-i");
            cmd.add(matteVideoPath.toString());
        }
        int frontIdx = -1;
        if (frontOverlayPath != null && Files.isRegularFile(frontOverlayPath)) {
            frontIdx = nextIdx++;
            String frontLower = frontOverlayPath.toString().toLowerCase(Locale.ROOT);
            if (frontLower.endsWith(".vp8.webm")) {
                cmd.add("-c:v");
                cmd.add("libvpx");
            } else if (frontLower.endsWith(".webm")) {
                cmd.add("-c:v");
                cmd.add("libvpx-vp9");
            }
            cmd.add("-i");
            cmd.add(frontOverlayPath.toString());
        }

        List<SfxTrigger> validSfx = new ArrayList<>();
        List<Integer> sfxInputIndices = new ArrayList<>();
        if (sfxTriggers != null) {
            for (SfxTrigger tr : sfxTriggers) {
                if (tr != null && tr.wavPath() != null && Files.isRegularFile(tr.wavPath())) {
                    validSfx.add(tr);
                    sfxInputIndices.add(nextIdx++);
                    cmd.add("-i");
                    cmd.add(tr.wavPath().toString());
                }
            }
        }
        int bgmIdx = -1;
        if (tvcfBgmPath != null && isRealMediaSize(tvcfBgmPath)) {
            bgmIdx = nextIdx++;
            cmd.add("-stream_loop");
            cmd.add("-1");
            cmd.add("-i");
            cmd.add(tvcfBgmPath.toString());
        }
        int foleyIdx = -1;
        if (foleyAudioPath != null && isRealMediaSize(foleyAudioPath)) {
            foleyIdx = nextIdx++;
            cmd.add("-i");
            cmd.add(foleyAudioPath.toString());
        }
        int endingCardIdx = -1;
        if (animatedEndingCardPath != null && isRealMediaSize(animatedEndingCardPath)) {
            endingCardIdx = nextIdx++;
            cmd.add("-i");
            cmd.add(animatedEndingCardPath.toString());
        }
        int chimeIdx = -1;
        if (endingCardIdx >= 0 && endingChimeWavPath != null && isRealMediaSize(endingChimeWavPath)) {
            chimeIdx = nextIdx++;
            cmd.add("-i");
            cmd.add(endingChimeWavPath.toString());
        }

        StringBuilder fc = new StringBuilder();
        fc.append("[0:v]scale=").append(width).append(':').append(height)
                .append(":flags=lanczos,setsar=1");
        if (applyCasUpscale) {
            fc.append(",cas=strength=0.30");
        }
        if (colorLook != null && colorLook.isActive()) {
            fc.append(',').append(colorLook.getFfmpegFilter());
        }
        fc.append(",format=rgba");
        if (matteIdx >= 0) {
            fc.append(",split=2[vbg][vfgsrc];");
        } else {
            fc.append("[vbg];");
        }

        String curLabel = "[vbg]";
        if (behindIdx >= 0) {
            fc.append('[').append(behindIdx).append(":v]scale=").append(width).append(':').append(height)
                    .append(":flags=lanczos,format=rgba[vbehind];")
                    .append(curLabel).append("[vbehind]overlay=0:0:eof_action=pass[vcomp1];");
            curLabel = "[vcomp1]";
        }
        if (matteIdx >= 0) {
            // 학교 RTX 4090 RVM 알파 매트(흑백)를 시네마 색보정이 끝난 전경 인물에 합성해 인물이 대형 타이포 앞을 걸어가도록 레이어 샌드위치!
            fc.append('[').append(matteIdx).append(":v]scale=").append(width).append(':').append(height)
                    .append(":flags=lanczos,format=gray[vmask];")
                    .append("[vfgsrc][vmask]alphamerge[vsubject];")
                    .append(curLabel).append("[vsubject]overlay=0:0:eof_action=pass[vcomp2];");
            curLabel = "[vcomp2]";
        }
        if (frontIdx >= 0) {
            fc.append('[').append(frontIdx).append(":v]scale=").append(width).append(':').append(height)
                    .append(":flags=lanczos,format=rgba[vfront];")
                    .append(curLabel).append("[vfront]overlay=0:0:eof_action=pass[vcomp3];");
            curLabel = "[vcomp3]";
        }

        List<String> postVf = new ArrayList<>();
        postVf.add("format=yuv420p");
        if (assSubtitlePath != null && subtitleStyle != SubtitleStyleCode.NONE) {
            postVf.add(buildSubtitleFilterExpr(assSubtitlePath, subtitleStyle));
        }
        if (watermarkFilePath != null) {
            postVf.add(buildWatermarkFilterExpr(watermarkFilePath, height));
        }
        boolean appendCardInline = endingCardIdx >= 0;
        double rawDur = (appendCardInline || !validSfx.isEmpty() || bgmIdx >= 0 || foleyIdx >= 0)
                ? probeClipDurationSec(rawVideoPath, 10) : 10.0;
        if (appendCardInline) {
            String nativeFps = formatFpsArg(probeVideoFps(rawVideoPath, 24.0));
            double mainFadeStart = Math.max(0.5, rawDur - 0.35);
            postVf.add("fps=" + nativeFps);
            postVf.add("setsar=1");
            postVf.add(String.format(Locale.US, "fade=t=out:st=%.2f:d=0.35", mainFadeStart));
            fc.append(curLabel).append(String.join(",", postVf)).append("[vmain];");

            StringBuilder cardChain = new StringBuilder();
            cardChain.append('[').append(endingCardIdx).append(":v]scale=").append(width).append(':').append(height)
                    .append(":flags=lanczos,setsar=1,fps=").append(nativeFps)
                    .append(",trim=duration=2.5,setpts=PTS-STARTPTS,format=yuv420p");
            if (watermarkOnEndingCard && watermarkFilePath != null) {
                cardChain.append(',').append(buildWatermarkFilterExpr(watermarkFilePath, height));
            }
            cardChain.append("[vcard];[vmain][vcard]concat=n=2:v=1:a=0[vout]");
            fc.append(cardChain);
        } else {
            fc.append(curLabel).append(String.join(",", postVf)).append("[vout]");
        }

        boolean hasAudio = clipHasAudioStream(rawVideoPath);
        boolean mixSfx = hasAudio && !validSfx.isEmpty();
        boolean mixBgm = bgmIdx >= 0;
        boolean mixFoley = foleyIdx >= 0;
        boolean reencodeAudio = mixSfx || mixBgm || mixFoley || appendCardInline;
        String mainAudioOutLabel = appendCardInline ? "[amain_pre]" : "[aout]";
        if (mixSfx || mixBgm || mixFoley) {
            String rawDurStr = String.format(Locale.US, "%.2f", rawDur);
            StringBuilder mixInputs = new StringBuilder();
            int mixCount = 0;

            double bgmFadeOutStart = Math.max(1.0, rawDur - 0.85);
            String bgmFadeOutExpr = String.format(Locale.US, ",afade=t=out:st=%.2f:d=0.85:curve=qsin", bgmFadeOutStart);
            if (hasAudio && mixBgm) {
                fc.append(";[0:a]").append(AUDIO_NORM_FILTER)
                        .append(",apad=whole_dur=").append(rawDurStr)
                        .append(",atrim=0:").append(rawDurStr)
                        .append(",asetpts=PTS-STARTPTS,asplit=2[abase][abase_sc];");
                fc.append('[').append(bgmIdx).append(":a]").append(AUDIO_NORM_FILTER)
                        .append(",atrim=0:").append(rawDurStr)
                        .append(",asetpts=PTS-STARTPTS,volume=0.30,afade=t=in:st=0:d=0.35").append(bgmFadeOutExpr).append("[abgm_pre];")
                        .append("[abgm_pre][abase_sc]sidechaincompress=threshold=0.035:ratio=2.6:attack=40:release=550:makeup=1[abgm];");
                mixInputs.append("[abase][abgm]");
                mixCount += 2;
            } else if (hasAudio) {
                // v2.3.1: Kling 네이티브 BGM(bgmPreset=NONE)일 때도 본편 마지막 0.45초를 부드럽게 페이드아웃해 엔딩카드 차임으로 자연 연결
                String nativeTailFade = rawDur >= 4.0
                        ? String.format(Locale.US, ",afade=t=out:st=%.2f:d=0.45:curve=qsin", Math.max(1.0, rawDur - 0.45))
                        : "";
                fc.append(";[0:a]").append(AUDIO_NORM_FILTER).append(nativeTailFade).append("[abase];");
                mixInputs.append("[abase]");
                mixCount += 1;
            } else if (mixBgm) {
                fc.append(";[").append(bgmIdx).append(":a]").append(AUDIO_NORM_FILTER)
                        .append(",atrim=0:").append(rawDurStr)
                        .append(",asetpts=PTS-STARTPTS,volume=0.36,afade=t=in:st=0:d=0.35").append(bgmFadeOutExpr).append("[abgm];");
                mixInputs.append("[abgm]");
                mixCount += 1;
            }

            if (mixFoley) {
                double foleyFadeStart = Math.max(0.8, rawDur - 0.50);
                String foleyVol = hasAudio ? "0.07" : "0.22";
                fc.append('[').append(foleyIdx).append(":a]").append(AUDIO_NORM_FILTER)
                        .append(",highpass=f=180,lowpass=f=5500,apad=whole_dur=").append(rawDurStr)
                        .append(",atrim=0:").append(rawDurStr)
                        .append(",asetpts=PTS-STARTPTS,volume=").append(foleyVol)
                        .append(",afade=t=in:st=0:d=0.35,afade=t=out:st=")
                        .append(String.format(Locale.US, "%.2f", foleyFadeStart))
                        .append(":d=0.50:curve=qsin[afoley];");
                mixInputs.append("[afoley]");
                mixCount += 1;
            }

            for (int i = 0; i < validSfx.size(); i++) {
                SfxTrigger tr = validSfx.get(i);
                int inIdx = sfxInputIndices.get(i);
                long delayMs = Math.max(0L, Math.round(tr.atSec() * 1000.0));
                double gain = Math.max(0.05, Math.min(1.0, tr.gain()));
                fc.append('[').append(inIdx).append(":a]").append(AUDIO_NORM_FILTER)
                        .append(",volume=").append(String.format(Locale.US, "%.2f", gain))
                        .append(",adelay=").append(delayMs).append('|').append(delayMs)
                        .append("[asfx").append(i).append("];");
                mixInputs.append("[asfx").append(i).append(']');
                mixCount += 1;
            }
            if (mixCount > 1) {
                fc.append(mixInputs)
                        .append("amix=inputs=").append(mixCount)
                        .append(":duration=first:dropout_transition=0:normalize=0,")
                        .append(mixBgm ? AUDIO_MASTER_FILTER : AUDIO_SAFETY_LIMITER)
                        .append(mainAudioOutLabel);
            } else {
                fc.append(mixInputs)
                        .append(mixBgm ? AUDIO_MASTER_FILTER : AUDIO_SAFETY_LIMITER)
                        .append(mainAudioOutLabel);
            }
        } else if (appendCardInline) {
            String rawDurStr = String.format(Locale.US, "%.2f", rawDur);
            if (hasAudio) {
                double fadeSt = Math.max(0.5, rawDur - 0.35);
                fc.append(";[0:a]").append(AUDIO_NORM_FILTER)
                        .append(",apad=whole_dur=").append(rawDurStr)
                        .append(",atrim=0:").append(rawDurStr)
                        .append(",asetpts=PTS-STARTPTS,afade=t=out:st=")
                        .append(String.format(Locale.US, "%.2f", fadeSt))
                        .append(":d=0.35:curve=qsin").append(mainAudioOutLabel);
            } else {
                fc.append(";anullsrc=r=48000:cl=stereo:d=").append(rawDurStr).append(mainAudioOutLabel);
            }
        }

        if (appendCardInline) {
            String rawDurStr = String.format(Locale.US, "%.2f", rawDur);
            fc.append(';').append(mainAudioOutLabel)
                    .append("aresample=48000,aformat=sample_fmts=fltp:channel_layouts=stereo,apad=whole_dur=")
                    .append(rawDurStr).append(",atrim=0:").append(rawDurStr).append(",asetpts=PTS-STARTPTS[amain];");
            if (chimeIdx >= 0) {
                fc.append('[').append(chimeIdx).append(":a]")
                        .append("aresample=48000,aformat=sample_fmts=fltp:channel_layouts=stereo,volume=0.22,adelay=120|120,apad=whole_dur=2.5,atrim=0:2.5,asetpts=PTS-STARTPTS,afade=t=out:st=1.9:d=0.6:curve=qsin[acard];");
            } else {
                fc.append("anullsrc=r=48000:cl=stereo:d=2.5[acard];");
            }
            fc.append("[amain][acard]concat=n=2:v=0:a=1[aout]");
        }

        cmd.add("-filter_complex");
        cmd.add(fc.toString());
        cmd.add("-map");
        cmd.add("[vout]");
        if (reencodeAudio) {
            cmd.add("-map");
            cmd.add("[aout]");
            appendCinemaVideoCodecArgs(cmd);
            cmd.add("-c:a");
            cmd.add("aac");
            cmd.add("-b:a");
            cmd.add(AUDIO_BITRATE);
        } else {
            if (hasAudio) {
                cmd.add("-map");
                cmd.add("0:a");
            }
            appendCinemaVideoCodecArgs(cmd);
            if (hasAudio) {
                cmd.add("-c:a");
                cmd.add("copy");
            }
        }
        cmd.add("-movflags");
        cmd.add("+faststart");
        cmd.add(outputPath.toString());
        return cmd;
    }

    /**
     * v3.0 오디오 에너지 엔벨로프 추출기 ($0 FFmpeg · ~0.1초):
     * 영상 오디오를 8kHz 모노 PCM으로 디코딩해 초당 {@code samplesPerSec}(기본 10Hz) 단위의
     * 정규화 RMS 에너지 곡선({@code 0.00..1.00})을 반환합니다. Remotion 모션이 음성·음악 비트에 실시간 반응합니다.
     */
    public List<Double> extractAudioEnergyEnvelope(Path mediaPath, int samplesPerSec) {
        int rate = Math.max(4, Math.min(20, samplesPerSec));
        if (mediaPath == null || !isRealMediaSize(mediaPath) || !isFfmpegAvailable() || !clipHasAudioStream(mediaPath)) {
            return List.of();
        }
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(
                    ffmpegBinary(), "-nostdin", "-v", "error",
                    "-i", mediaPath.toAbsolutePath().toString(),
                    "-vn", "-ac", "1", "-ar", "8000", "-f", "s16le", "pipe:1"
            );
            pb.redirectError(ProcessBuilder.Redirect.DISCARD);
            p = pb.start();
            try {
                p.getOutputStream().close();
            } catch (IOException ignored) {
            }
            // 최대 1.6MB (약 100초 분량 8kHz mono s16le) 제한 + 비동기 리더 스레드로 FFmpeg 행 시 waitFor 타임아웃 데드락 방지
            int maxBytes = 1_600_000;
            java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream(65536);
            final Process procRef = p;
            Thread reader = new Thread(() -> {
                byte[] buf = new byte[8192];
                try (InputStream in = procRef.getInputStream()) {
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        if (baos.size() < maxBytes) {
                            baos.write(buf, 0, Math.min(n, maxBytes - baos.size()));
                        }
                    }
                } catch (IOException ignored) {
                }
            }, "ffmpeg-pcm-reader");
            reader.setDaemon(true);
            reader.start();
            boolean finished = p.waitFor(10L, TimeUnit.SECONDS);
            if (!finished) {
                destroyProcessTreeQuietly(p, null);
                reader.join(1000L);
                return List.of();
            }
            reader.join(2000L);
            if (p.exitValue() != 0) {
                return List.of();
            }
            byte[] pcm = baos.toByteArray();
            int totalSamples = pcm.length / 2;
            int windowSamples = 8000 / rate;
            if (totalSamples < windowSamples || windowSamples <= 0) {
                return List.of();
            }
            int buckets = Math.min(600, totalSamples / windowSamples);
            double[] rawRms = new double[buckets];
            for (int b = 0; b < buckets; b++) {
                double sumSq = 0.0;
                int base = b * windowSamples;
                for (int s = 0; s < windowSamples; s++) {
                    int idx = (base + s) * 2;
                    short sample = (short) ((pcm[idx] & 0xFF) | (pcm[idx + 1] << 8));
                    double norm = sample / 32768.0;
                    sumSq += norm * norm;
                }
                rawRms[b] = Math.sqrt(sumSq / windowSamples);
            }
            // 95퍼센타일 피크로 정규화해 1회성 팝/임팩트에 전체 곡선이 눌리지 않게 보정
            double[] sorted = java.util.Arrays.copyOf(rawRms, rawRms.length);
            java.util.Arrays.sort(sorted);
            double peakRef = Math.max(0.02, sorted[(int) Math.min(sorted.length - 1, Math.floor(sorted.length * 0.95))]);
            List<Double> result = new ArrayList<>(buckets);
            for (double v : rawRms) {
                double norm = Math.max(0.0, Math.min(1.0, v / peakRef));
                result.add(Math.round(norm * 100.0) / 100.0);
            }
            return result;
        } catch (InterruptedException e) {
            destroyProcessTreeQuietly(p, null);
            Thread.currentThread().interrupt();
            return List.of();
        } catch (Exception e) {
            destroyProcessTreeQuietly(p, null);
            log.debug("Audio energy envelope extraction skipped: {}", e.getMessage());
            return List.of();
        }
    }

    private static final Pattern SHOWINFO_MEAN_PATTERN = Pattern.compile("mean:\\[\\s*([0-9]+(?:\\.[0-9]+)?)");

    /**
     * v3.1 RVM 아트디렉터 상단 헤드라인 영역 인물 가림률 측정 ($0 FFmpeg · ~0.04초):
     * RVM 알파 매트({@code -matte.mp4})의 상단 중앙 헤드라인 존({@code x=27..73%, y=7..25%}) 평균 밝기(0.0~1.0)를
     * 측정해 타이트한 클로즈업 샷에서 인물 머리가 뒤 타이포를 가리는 사고를 자동 감지·회피합니다.
     */
    public double probeMatteTopCenterCoverage(Path matteVideoPath, double sampleSec) {
        if (matteVideoPath == null || !isRealMediaSize(matteVideoPath) || !isFfmpegAvailable()) {
            return 0.0;
        }
        String ss = String.format(Locale.US, "%.2f", Math.max(0.0, sampleSec));
        ProcessResult res = runProcessCapture(List.of(
                ffmpegBinary(), "-nostdin", "-hide_banner",
                "-ss", ss,
                "-i", matteVideoPath.toAbsolutePath().toString(),
                "-vframes", "1",
                "-vf", "crop=iw*0.46:ih*0.18:iw*0.27:ih*0.07,showinfo",
                "-f", "null", "-"
        ), 8L, 16_384);
        if (!res.completed() || res.output() == null) {
            return 0.0;
        }
        return parseShowinfoMeanY(res.output());
    }

    /** FFmpeg {@code showinfo} 출력에서 첫 번째 평면(Y) 평균 밝기 비율({@code 0.0~1.0})을 파싱합니다. */
    static double parseShowinfoMeanY(String output) {
        if (output == null || output.isBlank()) {
            return 0.0;
        }
        Matcher m = SHOWINFO_MEAN_PATTERN.matcher(output);
        if (m.find()) {
            try {
                double y = Double.parseDouble(m.group(1));
                if (Double.isFinite(y)) {
                    return Math.max(0.0, Math.min(1.0, y / 255.0));
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return 0.0;
    }

    /**
     * v5.0 RVM 인물 매트 수평 중심 추정 ($0 FFmpeg · ~0.12초):
     * RVM 매트({@code -matte.mp4})의 좌/중/우 3등분 영역 평균 밝기를 최대 3개 시점에서 측정해
     * {@code 16:9 → 9:16} 스마트 크롭 시 인물이 프레임 정중앙에 오도록 수평 중심 비율({@code 0.25~0.75})을 산출합니다.
     */
    public double probeMatteHorizontalCenter(Path matteVideoPath, double durationSec) {
        if (matteVideoPath == null || !isRealMediaSize(matteVideoPath) || !isFfmpegAvailable()) {
            return 0.50;
        }
        double dur = Math.max(2.0, durationSec);
        double[] samples = { dur * 0.20, dur * 0.50, dur * 0.80 };
        double weightedSum = 0.0;
        double totalWeight = 0.0;
        for (double ts : samples) {
            double left = probeMatteRegionMean(matteVideoPath, ts, "crop=iw*0.33:ih*0.80:0:ih*0.10");
            double mid = probeMatteRegionMean(matteVideoPath, ts, "crop=iw*0.34:ih*0.80:iw*0.33:ih*0.10");
            double right = probeMatteRegionMean(matteVideoPath, ts, "crop=iw*0.33:ih*0.80:iw*0.67:ih*0.10");
            double sum = left + mid + right;
            if (sum > 0.02) {
                double cx = (left * 0.17 + mid * 0.50 + right * 0.83) / sum;
                weightedSum += cx * sum;
                totalWeight += sum;
            }
        }
        if (totalWeight <= 0.0) {
            return 0.50;
        }
        return Math.max(0.28, Math.min(0.72, weightedSum / totalWeight));
    }

    private double probeMatteRegionMean(Path matteVideoPath, double sampleSec, String cropExpr) {
        String ss = String.format(Locale.US, "%.2f", Math.max(0.0, sampleSec));
        ProcessResult res = runProcessCapture(List.of(
                ffmpegBinary(), "-nostdin", "-hide_banner",
                "-ss", ss,
                "-i", matteVideoPath.toAbsolutePath().toString(),
                "-vframes", "1",
                "-vf", cropExpr + ",showinfo",
                "-f", "null", "-"
        ), 8L, 16_384);
        return (res.completed() && res.output() != null) ? parseShowinfoMeanY(res.output()) : 0.0;
    }

    /** v5.0 $0 멀티포맷 마스터 변환 결과: 대상 비율로 리프레임된 클린 마스터 및 동일 윈도우로 크롭된 RVM 매트 키. */
    public record ReframeAspectResult(String reframedRawKey, String reframedMatteKey, double subjectCenterX) {}

    /**
     * v5.0 $0 1클릭 멀티포맷 리프레이밍 ({@code 16:9 ↔ 9:16}):
     * <ul>
     *   <li>{@code 16:9 → 9:16}: RVM 매트 수평 중심({@code subjectCenterX})을 기준으로 인물 중심 스마트 9:16 크롭을 수행하고,
     *       기존 RVM 매트에도 완전히 동일한 크롭 윈도우를 적용해 3D 인물-뒤-타이포 레이어링까지 100% 보존합니다.</li>
     *   <li>{@code 9:16 → 16:9}: 방송 표준 시네마 블러 앰비언트 배경 위에 선명한 중앙 9:16 영상을 합성해
     *       유튜브·홈페이지 가로 마스터를 무료($0)로 생성합니다.</li>
     * </ul>
     */
    public Optional<ReframeAspectResult> reframeMasterToAspect(
            String sourceRawKey,
            String existingMatteKey,
            AspectRatioCode targetRatio,
            boolean upscaleTo1080p
    ) {
        if (sourceRawKey == null || sourceRawKey.isBlank() || targetRatio == null
                || storageService.sizeBytes(sourceRawKey) <= 256L || !isFfmpegAvailable()) {
            return Optional.empty();
        }
        Path rawPath = storageService.resolveManagedPath(sourceRawKey);
        int[] srcDims = probeVideoDimensions(rawPath, 1280, 720);
        boolean srcPortrait = srcDims[1] > srcDims[0];
        boolean wantPortrait = targetRatio == AspectRatioCode.PORTRAIT_9_16;
        if (srcPortrait == wantPortrait) {
            return Optional.of(new ReframeAspectResult(sourceRawKey, existingMatteKey, 0.50));
        }

        int outW = wantPortrait ? (upscaleTo1080p ? 1080 : 720) : (upscaleTo1080p ? 1920 : 1280);
        int outH = wantPortrait ? (upscaleTo1080p ? 1920 : 1280) : (upscaleTo1080p ? 1080 : 720);
        double dur = probeClipDurationSec(rawPath, 15);
        Path mattePath = (existingMatteKey != null && !existingMatteKey.isBlank()
                && storageService.sizeBytes(existingMatteKey) > 256L)
                ? storageService.resolveManagedPath(existingMatteKey) : null;
        double cx = (wantPortrait && mattePath != null) ? probeMatteHorizontalCenter(mattePath, dur) : 0.50;

        String token = newPhysicalMediaToken();
        String newRawKey = "videos/" + token + "-reframed-raw.mp4";
        Path newRawPath = storageService.resolveManagedPath(newRawKey);
        String newMatteKey = null;
        try {
            Files.createDirectories(newRawPath.getParent());
            String cropFilter = null;
            List<String> cmd = new ArrayList<>();
            cmd.add(ffmpegBinary());
            cmd.add("-nostdin");
            cmd.add("-y");
            cmd.add("-i");
            cmd.add(rawPath.toAbsolutePath().toString());
            if (wantPortrait) {
                int cropW = Math.min(srcDims[0], ((int) Math.round(srcDims[1] * 9.0 / 16.0)) & ~1);
                int cropH = srcDims[1] & ~1;
                int maxX = Math.max(0, srcDims[0] - cropW);
                int cropX = Math.max(0, Math.min(maxX, (int) Math.round(srcDims[0] * cx - cropW / 2.0)));
                cropFilter = String.format(Locale.US, "crop=%d:%d:%d:0,scale=%d:%d:flags=lanczos,setsar=1",
                        cropW, cropH, cropX, outW, outH);
                cmd.add("-vf");
                cmd.add(cropFilter);
            } else {
                // 9:16 -> 16:9: 방송용 블러 앰비언트 배경 + 선명한 중앙 전경
                String fc = String.format(Locale.US,
                        "[0:v]split=2[bg][fg];"
                                + "[bg]scale=%d:%d:force_original_aspect_ratio=increase,crop=%d:%d,boxblur=26:4,eq=brightness=-0.10:saturation=0.92,setsar=1[bgblur];"
                                + "[fg]scale=-2:%d:flags=lanczos,setsar=1[fgsharp];"
                                + "[bgblur][fgsharp]overlay=(W-w)/2:(H-h)/2,format=yuv420p[vout]",
                        outW, outH, outW, outH, outH);
                cmd.add("-filter_complex");
                cmd.add(fc);
                cmd.add("-map");
                cmd.add("[vout]");
                cmd.add("-map");
                cmd.add("0:a?");
            }
            cmd.add("-c:v");
            cmd.add("libx264");
            cmd.add("-preset");
            cmd.add("veryfast");
            cmd.add("-crf");
            cmd.add("15");
            cmd.add("-pix_fmt");
            cmd.add("yuv420p");
            cmd.add("-c:a");
            cmd.add("copy");
            cmd.add("-movflags");
            cmd.add("+faststart");
            cmd.add(newRawPath.toAbsolutePath().toString());

            boolean rawOk = executeFfmpeg(cmd) && Files.isRegularFile(newRawPath) && Files.size(newRawPath) > 512L;
            if (!rawOk) {
                storageService.deleteQuietly(newRawKey);
                return Optional.empty();
            }

            // v6.0: 16:9→9:16 크롭뿐 아니라 9:16→16:9 필러박스 변환에서도 기존 RVM 매트를 0.5초 만에 맞춰
            // 불필요한 RTX 4090 RVM 재추론을 100% 생략!
            if (mattePath != null) {
                String matteVf = (wantPortrait && cropFilter != null)
                        ? cropFilter + ",format=yuv420p"
                        : String.format(Locale.US,
                                "scale=-2:%d:flags=lanczos,pad=%d:%d:(ow-iw)/2:(oh-ih)/2:black,setsar=1,format=yuv420p",
                                outH, outW, outH);
                String candidateMatteKey = "videos/" + token + "-reframed-matte.mp4";
                Path newMattePath = storageService.resolveManagedPath(candidateMatteKey);
                List<String> matteCmd = List.of(
                        ffmpegBinary(), "-nostdin", "-y",
                        "-i", mattePath.toAbsolutePath().toString(),
                        "-vf", matteVf,
                        "-an",
                        "-c:v", "libx264", "-preset", "veryfast", "-crf", "20",
                        "-movflags", "+faststart",
                        newMattePath.toAbsolutePath().toString()
                );
                if (executeFfmpeg(matteCmd) && Files.isRegularFile(newMattePath) && Files.size(newMattePath) > 512L) {
                    newMatteKey = candidateMatteKey;
                } else {
                    storageService.deleteQuietly(candidateMatteKey);
                }
            }
            return Optional.of(new ReframeAspectResult(newRawKey, newMatteKey, cx));
        } catch (Exception e) {
            log.warn("Failed to reframe master aspect to {}: {}", targetRatio, e.getMessage());
            storageService.deleteQuietly(newRawKey);
            if (newMatteKey != null) storageService.deleteQuietly(newMatteKey);
            return Optional.empty();
        }
    }

    /**
     * v7.0 검수실 $0 방송 성우 음성 교체: 클린 마스터({@code -raw.mp4})의 비디오 스트림을 {@code -c:v copy} 무손실 유지한 채
     * 새로 녹음한 Supertonic 3 보이스오버 WAV로 오디오 트랙만 1초 이내로 교체합니다.
     */
    public Optional<String> replaceVideoAudioTrack(String sourceRawKey, Path newVoiceoverWav, double fallbackDurationSec) {
        if (sourceRawKey == null || sourceRawKey.isBlank()
                || newVoiceoverWav == null || !Files.isRegularFile(newVoiceoverWav)
                || storageService.sizeBytes(sourceRawKey) <= 256L || !isFfmpegAvailable()) {
            return Optional.empty();
        }
        Path rawPath = storageService.resolveManagedPath(sourceRawKey);
        double videoDur = Math.max(2.0, probeClipDurationSec(rawPath, Math.max(5, (int) Math.round(fallbackDurationSec))));
        String durStr = String.format(Locale.US, "%.2f", videoDur);
        String outRawKey = "videos/" + newPhysicalMediaToken() + "-redub-raw.mp4";
        Path outRawPath = storageService.resolveManagedPath(outRawKey);
        try {
            Files.createDirectories(outRawPath.getParent());
            String voiceChain = isVoiceMasteringEnabled() ? ("," + BROADCAST_VOICE_EQ_FILTER) : "";
            String audioFilter = AUDIO_NORM_FILTER + voiceChain
                    + ",apad=whole_dur=" + durStr
                    + ",atrim=0:" + durStr
                    + ",asetpts=PTS-STARTPTS," + AUDIO_MASTER_FILTER;
            List<String> cmd = List.of(
                    ffmpegBinary(), "-nostdin", "-y",
                    "-i", rawPath.toAbsolutePath().toString(),
                    "-i", newVoiceoverWav.toAbsolutePath().toString(),
                    "-map", "0:v:0",
                    "-map", "1:a:0",
                    "-c:v", "copy",
                    "-af", audioFilter,
                    "-c:a", "aac",
                    "-b:a", AUDIO_BITRATE,
                    "-movflags", "+faststart",
                    outRawPath.toAbsolutePath().toString()
            );
            if (executeFfmpeg(cmd) && Files.isRegularFile(outRawPath) && Files.size(outRawPath) > 512L) {
                return Optional.of(outRawKey);
            }
            storageService.deleteQuietly(outRawKey);
            return Optional.empty();
        } catch (Exception e) {
            log.warn("Failed to replace audio track for {}: {}", sourceRawKey, e.getMessage());
            storageService.deleteQuietly(outRawKey);
            return Optional.empty();
        }
    }

    /** 타임스탬프 기반 효과음(SFX) 믹싱 트리거 레코드. */
    public record SfxTrigger(Path wavPath, double atSec, double gain) {}

    /** TVCF 3-Layer + 시네마 색보정(v3.0) + 1080p CAS 업스케일 + ASS 자막 + SFX + MusicGen 덕킹 BGM + MMAudio Foley 단일 패스 합성 요청 레코드. */
    public record TvcfCompositeRequest(
            Long requestId,
            int version,
            String rawMasterKey,
            Path behindOverlayPath,
            Path matteVideoPath,
            Path frontOverlayPath,
            SubtitleStyleCode subtitleStyle,
            boolean showWatermark,
            String watermarkText,
            List<SubtitleCueDto> cues,
            List<SfxTrigger> sfxTriggers,
            EndingCardSpec endingCard,
            AspectRatioCode aspectRatio,
            VideoResolution resolution,
            int fallbackDurationSec,
            Path animatedEndingCardPath,
            Path tvcfBgmPath,
            CinemaColorLook colorLook,
            boolean upscaleTo1080p,
            Path foleyAudioPath
    ) {
        public TvcfCompositeRequest(
                Long requestId, int version, String rawMasterKey,
                Path behindOverlayPath, Path matteVideoPath, Path frontOverlayPath,
                SubtitleStyleCode subtitleStyle, boolean showWatermark, String watermarkText,
                List<SubtitleCueDto> cues, List<SfxTrigger> sfxTriggers, EndingCardSpec endingCard,
                AspectRatioCode aspectRatio, VideoResolution resolution, int fallbackDurationSec
        ) {
            this(requestId, version, rawMasterKey, behindOverlayPath, matteVideoPath, frontOverlayPath,
                    subtitleStyle, showWatermark, watermarkText, cues, sfxTriggers, endingCard,
                    aspectRatio, resolution, fallbackDurationSec, null, null, null, false, null);
        }

        public TvcfCompositeRequest(
                Long requestId, int version, String rawMasterKey,
                Path behindOverlayPath, Path matteVideoPath, Path frontOverlayPath,
                SubtitleStyleCode subtitleStyle, boolean showWatermark, String watermarkText,
                List<SubtitleCueDto> cues, List<SfxTrigger> sfxTriggers, EndingCardSpec endingCard,
                AspectRatioCode aspectRatio, VideoResolution resolution, int fallbackDurationSec,
                Path animatedEndingCardPath
        ) {
            this(requestId, version, rawMasterKey, behindOverlayPath, matteVideoPath, frontOverlayPath,
                    subtitleStyle, showWatermark, watermarkText, cues, sfxTriggers, endingCard,
                    aspectRatio, resolution, fallbackDurationSec, animatedEndingCardPath, null, null, false, null);
        }

        public TvcfCompositeRequest(
                Long requestId, int version, String rawMasterKey,
                Path behindOverlayPath, Path matteVideoPath, Path frontOverlayPath,
                SubtitleStyleCode subtitleStyle, boolean showWatermark, String watermarkText,
                List<SubtitleCueDto> cues, List<SfxTrigger> sfxTriggers, EndingCardSpec endingCard,
                AspectRatioCode aspectRatio, VideoResolution resolution, int fallbackDurationSec,
                Path animatedEndingCardPath, Path tvcfBgmPath
        ) {
            this(requestId, version, rawMasterKey, behindOverlayPath, matteVideoPath, frontOverlayPath,
                    subtitleStyle, showWatermark, watermarkText, cues, sfxTriggers, endingCard,
                    aspectRatio, resolution, fallbackDurationSec, animatedEndingCardPath, tvcfBgmPath, null, false, null);
        }
    }

    /** OS별 기본 한글 폰트 자동 탐색 후보 목록 (Windows 맑은 고딕 → Linux Noto/나눔 → macOS AppleSDGothicNeo) */
    private static final List<String> FALLBACK_CJK_FONT_CANDIDATES = List.of(
            "C:\\Windows\\Fonts\\malgun.ttf",
            "C:\\Windows\\Fonts\\malgunbd.ttf",
            DEFAULT_LINUX_CJK_FONT,
            "/usr/share/fonts/truetype/nanum/NanumGothic.ttf",
            "/System/Library/Fonts/AppleSDGothicNeo.ttc"
    );

    /** 내장 Pretendard-SemiBold → 설정 폰트 → OS 기본 한글 폰트 순으로 drawtext용 한글 폰트 경로를 반환합니다. */
    private Path resolveEffectiveFontPath() {
        if (subtitleAssGeneratorService != null) {
            Path bundled = subtitleAssGeneratorService.resolvePrimaryDrawtextFont();
            if (bundled != null && Files.isRegularFile(bundled)) {
                return bundled;
            }
        }
        String configured = aiProperties.getFfmpeg().getFontPath();
        if (configured != null && !configured.isBlank()) {
            try {
                Path p = Path.of(configured.trim());
                if (Files.isRegularFile(p)) {
                    return p;
                }
            } catch (Exception ignored) {
                // InvalidPathException 등은 아래 OS 기본 한글 폰트 폴백으로 안전 전환
            }
        }
        for (String candidate : FALLBACK_CJK_FONT_CANDIDATES) {
            try {
                Path p = Path.of(candidate);
                if (Files.isRegularFile(p)) {
                    return p;
                }
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private String resolveEffectiveFontPathString() {
        Path resolved = resolveEffectiveFontPath();
        if (resolved != null) {
            return resolved.toString();
        }
        String configured = aiProperties.getFfmpeg().getFontPath();
        return (configured != null && !configured.isBlank()) ? configured.trim() : null;
    }

    /** {@code drawtext} 필터에 주입할 {@code fontfile='...':} 접두 인자를 생성합니다. */
    private String resolveFontArg() {
        Path resolved = resolveEffectiveFontPath();
        if (resolved != null) {
            return "fontfile='" + escapeFilterPath(resolved) + "':";
        }
        String configured = aiProperties.getFfmpeg().getFontPath();
        if (configured != null && !configured.isBlank()) {
            try {
                return "fontfile='" + escapeFilterPath(Path.of(configured.trim())) + "':";
            } catch (Exception ignored) {
                return "";
            }
        }
        return "";
    }

    /**
     * Windows 드라이브 콜론({@code C:\...})과 FFmpeg 필터 구분자({@code : , ; '})를 안전하게 이스케이프합니다.
     * <p>FFmpeg {@code subtitles/drawtext} 필터는 콜론·쉼표·세미콜론을 옵션 구분자로 해석하므로 이 변환이 필수입니다.</p>
     */
    static String escapeFilterPath(Path path) {
        return path.toAbsolutePath().toString()
                .replace("\\", "/")
                .replace(":", "\\:")
                .replace("'", "'\\\\\\''")
                .replace(",", "\\,")
                .replace(";", "\\;");
    }

    // ==========================================================================
    // 10. 합성 요청·결과·진단 레코드 모델
    // ==========================================================================

    private record ProcessResult(boolean completed, int exitCode, String output) {}

    /**
     * FFmpeg에 투입할 개별 영상 클립 입력 메타데이터.
     *
     * @param clipPath     로컬 클립 파일 경로
     * @param durationSec  기획안 기준 예정 길이(초) — {@code ffprobe} 실측 불가 시 폴백값
     * @param talkingScene {@code true}이면 클립 원음(볼륨 1.0)을 살리고, {@code false}이면 무음 처리(0.0)해 BGM/TTS와 충돌 방지
     */
    public record ClipInput(Path clipPath, int durationSec, boolean talkingScene) {}

    /** 2.5초 충남도립대학교 공식 그래픽 엔딩카드 설정 (v2.19 · $0 FFmpeg 합성). */
    public record EndingCardSpec(
            boolean enabled,
            String badgeLine,
            String headline,
            String subline,
            String ctaLine
    ) {
        /** 학과명·핵심 강점(최대 3개)·게시일 정보를 바탕으로 2.5초 내 1줄 완독 가능한 방송급 엔딩카드 문구를 자동 조합합니다 (v7.1). */
        public static EndingCardSpec forDepartment(String dept, List<String> keyStrengths, String publishDate) {
            String safeDept = (dept == null || dept.isBlank()) ? "2027학년도 신입생 모집" : dept.trim() + "  ·  2027 수시모집";
            String sub = condenseEndingCardTagline(keyStrengths);
            String cta = (publishDate != null && !publishDate.isBlank())
                    ? "입학 안내  ipsi.cnsu.ac.kr  |  충남도립대학교"
                    : "입학 안내  ipsi.cnsu.ac.kr";
            return new EndingCardSpec(true, "충남도립대학교  ·  CHUNGNAM STATE UNIVERSITY", safeDept, sub, cta);
        }

        /** 긴 설명 문장형 팩트를 2.5초 엔딩카드에 한눈에 들어오는 3개 이내 핵심 키워드 필(총 <=38자)로 정제합니다. */
        static String condenseEndingCardTagline(List<String> keyStrengths) {
            if (keyStrengths == null || keyStrengths.isEmpty()) {
                return "등록금 0원 전액장학금  ·  신축 기숙사  ·  실무 중심 교육";
            }
            java.util.LinkedHashSet<String> pills = new java.util.LinkedHashSet<>();
            for (String raw : keyStrengths) {
                if (raw == null || raw.isBlank()) {
                    continue;
                }
                String s = raw.replaceAll("[\\r\\n]+", " ").replaceAll("\\s+", " ").trim();
                String pill = summarizeFactPill(s);
                if (!pill.isBlank()) {
                    pills.add(pill);
                }
                if (pills.size() >= 3) {
                    break;
                }
            }
            if (pills.isEmpty()) {
                return "등록금 0원 전액장학금  ·  신축 기숙사  ·  실무 중심 교육";
            }
            StringBuilder out = new StringBuilder();
            for (String pill : pills) {
                if (!out.isEmpty()) {
                    if (out.length() + 5 + pill.length() > 40) {
                        break;
                    }
                    out.append("  ·  ");
                }
                out.append(pill);
            }
            return out.toString();
        }

        private static String summarizeFactPill(String fact) {
            if (fact.length() <= 13) {
                return fact;
            }
            if (fact.contains("등록금 0원") || (fact.contains("전액") && fact.contains("장학"))) {
                return "전액장학금(등록금 0원)";
            }
            if (fact.contains("기숙사") || fact.contains("생활관")) {
                return "신축 기숙사 지원";
            }
            if (fact.contains("공무원") || fact.contains("공직")) {
                return "공직 진출 명문";
            }
            if (fact.contains("자격증") && fact.contains("취업")) {
                return "자격증·취업 연계";
            }
            if (fact.contains("자격증")) {
                return "국가자격증 특화";
            }
            if (fact.contains("실습") || fact.contains("실무") || fact.contains("키친") || fact.contains("장비")) {
                return "100% 실무 실습";
            }
            if (fact.contains("취업")) {
                return "맞춤 취업 연계";
            }
            if (fact.contains("면접")) {
                return "면접 중심 선발";
            }
            if (fact.contains("장학")) {
                return "든든한 장학 혜택";
            }
            String head = fact.split("[·(,:/—\\-]")[0].trim();
            if (head.length() >= 4 && head.length() <= 13) {
                return head;
            }
            return fact.substring(0, 12).trim();
        }

        /** 사용자 커스텀 문구(badge/badgeLine, headline, subline, cta/ctaLine)를 안전하게 덮어씌운 엔딩카드 스펙을 반환합니다 (v7.1). */
        public EndingCardSpec withOverrides(Map<String, String> overrides) {
            if (overrides == null || overrides.isEmpty()) {
                return this;
            }
            String badgeOv = overrides.containsKey("badgeLine") ? overrides.get("badgeLine") : overrides.get("badge");
            String ctaOv = overrides.containsKey("ctaLine") ? overrides.get("ctaLine") : overrides.get("cta");
            return new EndingCardSpec(
                    this.enabled,
                    pickClean(badgeOv, this.badgeLine, 64),
                    pickClean(overrides.get("headline"), this.headline, 64),
                    pickClean(overrides.get("subline"), this.subline, 96),
                    pickClean(ctaOv, this.ctaLine, 80)
            );
        }

        private static String pickClean(String raw, String fallback, int maxLen) {
            if (raw == null || raw.isBlank()) return fallback;
            String cleaned = raw.replaceAll("[\\r\\n\\u0000-\\u001F\\u007F]+", " ").trim();
            if (cleaned.isEmpty()) return fallback;
            return cleaned.length() > maxLen ? cleaned.substring(0, maxLen).trim() : cleaned;
        }
    }

    /** 최종 영상 합성 파이프라인({@link #compose(ComposeRequest)}) 전체 입력 파라미터 묶음. */
    public record ComposeRequest(
            Long requestId,
            int version,
            VideoResolution resolution,
            AspectRatioCode aspectRatio,
            BgmPresetCode bgmPreset,
            Path bgmPath,
            Path ttsAudioPath,
            SubtitleStyleCode subtitleStyle,
            boolean showAiWatermark,
            String aiWatermarkText,
            List<ClipInput> clips,
            List<SubtitleCueDto> cues,
            EndingCardSpec endingCard
    ) {
        public ComposeRequest(
                Long requestId,
                int version,
                VideoResolution resolution,
                AspectRatioCode aspectRatio,
                BgmPresetCode bgmPreset,
                Path bgmPath,
                Path ttsAudioPath,
                SubtitleStyleCode subtitleStyle,
                boolean showAiWatermark,
                String aiWatermarkText,
                List<ClipInput> clips,
                List<SubtitleCueDto> cues
        ) {
            this(requestId, version, resolution, aspectRatio, bgmPreset, bgmPath, ttsAudioPath,
                    subtitleStyle, showAiWatermark, aiWatermarkText, clips, cues, null);
        }

        public ComposeRequest(
                Long requestId,
                int version,
                VideoResolution resolution,
                AspectRatioCode aspectRatio,
                BgmPresetCode bgmPreset,
                Path bgmPath,
                SubtitleStyleCode subtitleStyle,
                boolean showAiWatermark,
                String aiWatermarkText,
                List<ClipInput> clips,
                List<SubtitleCueDto> cues
        ) {
            this(requestId, version, resolution, aspectRatio, bgmPreset, bgmPath, null,
                    subtitleStyle, showAiWatermark, aiWatermarkText, clips, cues, null);
        }
    }

    /** 최종 영상 합성 결과: 배포 MP4·SRT·썸네일·클린 마스터({@code rawMasterStorageKey}) 키와 플레이스홀더 여부. */
    public record ComposeResult(
            String videoStorageKey,
            String videoPublicUrl,
            String srtStorageKey,
            String thumbnailStorageKey,
            String thumbnailPublicUrl,
            String rawMasterStorageKey,
            boolean placeholder,
            String summaryLog
    ) {}

    /** 검수실(S06) $0 자막·엔딩카드 재합성 결과: 새 배포 MP4 키와 갱신된 썸네일·클린 마스터 키. */
    public record SubtitleRecomposeResult(
            String videoStorageKey,
            String videoPublicUrl,
            String thumbnailStorageKey,
            String rawMasterStorageKey
    ) {}

    /** S08 시스템 진단 화면에 노출되는 FFmpeg 실행 가능 여부·버전·유효 한글 폰트 상태 스냅샷. */
    public record FfmpegDiagnostics(
            boolean available,
            String binary,
            String version,
            String fontPath,
            boolean fontExists
    ) {}
}
