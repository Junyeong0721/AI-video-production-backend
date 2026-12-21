package kr.cnsu.shortsapi.ai.service;

import java.io.ByteArrayOutputStream;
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
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import kr.cnsu.shortsapi.ai.config.AiPipelineProperties;
import kr.cnsu.shortsapi.common.enums.AspectRatioCode;
import kr.cnsu.shortsapi.common.enums.BgmPresetCode;
import kr.cnsu.shortsapi.common.enums.SubtitleStyleCode;
import kr.cnsu.shortsapi.common.enums.VideoResolution;
import kr.cnsu.shortsapi.request.dto.SubtitleCueDto;
import kr.cnsu.shortsapi.storage.service.MediaStorageService;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * STEP 5: FFmpeg 최종 영상 합성 및 $0 자막 재합성 서비스 (WBS B6 · QA10 v2.12 하드닝).
 * - 컷 클립 0.3초 xfade 연결 + 전 오디오 브랜치 44.1kHz/stereo/fltp 정규화 + amix normalize=0
 * - 실 FFmpeg 합성 시 자막/워터마크 전 클린 마스터({token}-raw.mp4)를 보존해 $0 자막 교정 시 이중 소각(double burn-in) 원천 차단
 * - inspectRuntime/clipHasAudioStream 비동기 바운드 stdout 드레인으로 서브프로세스 파이프 데드락 차단
 */
@Service
@RequiredArgsConstructor
public class FfmpegVideoComposerService {

    private static final Logger log = LoggerFactory.getLogger(FfmpegVideoComposerService.class);
    private static final long FFMPEG_TIMEOUT_SECONDS = 180L;
    private static final String AUDIO_NORM_FILTER = "aresample=44100,aformat=sample_fmts=fltp:channel_layouts=stereo";
    private static final String DEFAULT_LINUX_CJK_FONT =
            "/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc";
    private static final DateTimeFormatter PHYSICAL_TS_FMT =
            DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(ZoneId.of("Asia/Seoul"));
    private static final Pattern DIMENSIONS_LINE_PATTERN = Pattern.compile("^(\\d+)x(\\d+)$");
    private static final Pattern DURATION_LINE_PATTERN = Pattern.compile("^[0-9]+(?:\\.[0-9]+)?$");

    /** Stub/CI 환경에서 실제 MP4 바이트가 없을 때 서빙 검증용 최소 유효 ISO-BMFF(ftypisom) 헤더 */
    private static final byte[] MINIMAL_MP4_PLACEHOLDER = new byte[] {
            0x00, 0x00, 0x00, 0x18, 'f', 't', 'y', 'p',
            'i', 's', 'o', 'm', 0x00, 0x00, 0x02, 0x00,
            'i', 's', 'o', 'm', 'i', 's', 'o', '2'
    };

    private final AiPipelineProperties aiProperties;
    private final SubtitleSrtService subtitleSrtService;
    private final MediaStorageService storageService;

    /** 서버 물리 파일명 토큰: KST 타임스탬프 + 16자리 난수 UUID (충돌·한글 깨짐·순차 열거 동시 차단 — v2.14) */
    public static String newPhysicalMediaToken() {
        String ts = PHYSICAL_TS_FMT.format(Instant.now());
        String rand = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        return ts + "_" + rand;
    }

    public ComposeResult compose(ComposeRequest req) throws IOException {
        String token = newPhysicalMediaToken();
        String srtKey = "videos/req-" + req.requestId() + "-v" + req.version() + ".srt";
        String tempSrtKey = "videos/" + token + ".srt";
        String wmKey = "videos/" + token + ".wm.txt";
        // 예측 불가능한 UUID 파일명 사용으로 미배포 영상 순차 열거 차단 (QA Round 7 P0-1)
        String outKey = "videos/" + token + ".mp4";
        String rawMasterKey = extractRawMasterKey(outKey);
        Path srtPath = storageService.resolveManagedPath(srtKey);
        Path tempSrtPath = storageService.resolveManagedPath(tempSrtKey);
        Path wmPath = storageService.resolveManagedPath(wmKey);
        Path outPath = storageService.resolveManagedPath(outKey);
        Path rawMasterPath = storageService.resolveManagedPath(rawMasterKey);
        boolean composed = false;
        String thumbKey = null;
        try {
            subtitleSrtService.writeSrtFile(srtPath, req.cues());
            Files.createDirectories(outPath.getParent());
            if (req.showAiWatermark() && req.aiWatermarkText() != null && !req.aiWatermarkText().isBlank()) {
                String safeWatermark = req.aiWatermarkText().replaceAll("[\\r\\n\\u0000-\\u001F\\u007F]+", " ").trim();
                Files.writeString(wmPath, safeWatermark, StandardCharsets.UTF_8);
            }

            boolean allClipsExist = req.clips() != null && !req.clips().isEmpty()
                    && req.clips().stream().allMatch(c -> c.clipPath() != null && Files.isRegularFile(c.clipPath()));
            boolean ffmpegReady = isFfmpegAvailable();
            boolean liveMode = "live".equalsIgnoreCase(aiProperties.getMode());

            if (allClipsExist && ffmpegReady) {
                Path activeSrtPath = null;
                if (req.subtitleStyle() != SubtitleStyleCode.NONE && req.cues() != null && !req.cues().isEmpty()) {
                    subtitleSrtService.writeSrtFile(tempSrtPath, req.cues());
                    if (Files.isRegularFile(tempSrtPath) && Files.size(tempSrtPath) > 0) {
                        activeSrtPath = tempSrtPath;
                    }
                }
                // 1단계: 자막·워터마크 없는 클린 마스터 생성 (추후 $0 자막 교정 시 이중 소각 방지 — QA10 P1-3)
                List<String> cleanCmd = buildCleanMasterCommand(req, rawMasterPath);
                boolean cleanOk = executeFfmpeg(cleanCmd)
                        && Files.isRegularFile(rawMasterPath) && Files.size(rawMasterPath) > 0;
                if (!cleanOk) {
                    storageService.deleteQuietly(rawMasterKey);
                    throw new IOException("FFmpeg 클린 마스터 영상 합성에 실패했습니다.");
                }
                // 2단계: 클린 마스터에 자막 + AI 기본법 워터마크 burn-in (+ 선택 시 2.5초 공식 그래픽 엔딩카드 합성)
                boolean attachEndingCard = req.endingCard() != null && req.endingCard().enabled();
                String burnedTempKey = attachEndingCard ? "videos/" + token + ".burned.mp4" : null;
                Path burnTargetPath = attachEndingCard ? storageService.resolveManagedPath(burnedTempKey) : outPath;
                try {
                    List<String> burnCmd = buildSubtitleOnlyRecomposeCommand(
                            rawMasterPath, activeSrtPath, req.subtitleStyle(),
                            req.showAiWatermark(), req.aiWatermarkText(), wmPath, burnTargetPath);
                    boolean ok = executeFfmpeg(burnCmd)
                            && Files.isRegularFile(burnTargetPath) && Files.size(burnTargetPath) > 0;
                    if (ok && attachEndingCard) {
                        int[] fallbackDims = dimensionsFor(req.aspectRatio(), req.resolution());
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
                                "FFmpeg 실합성 완료 (" + req.resolution().getCode() + ", " + req.aspectRatio().getCode()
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
            storageService.deleteQuietly(tempSrtKey);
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

    /** 하위 호환 오버로드: 워터마크 텍스트 파일 경로를 출력 파일 옆 .wm.txt로 자동 지정합니다. */
    public List<String> buildComposeCommand(ComposeRequest req, Path srtPath, Path outputPath) {
        Path wmPath = outputPath.resolveSibling(outputPath.getFileName().toString() + ".wm.txt");
        return buildComposeCommand(req, srtPath, wmPath, outputPath);
    }

    /** 자막·워터마크 burn-in 전 클린 마스터 MP4(클립 xfade + 정규화 오디오 믹싱) 생성 명령 (QA10 P1-3) */
    public List<String> buildCleanMasterCommand(ComposeRequest req, Path outputPath) {
        return buildPipelineCommand(req, null, null, outputPath, false);
    }

    /**
     * 클립 concat(0.3s xfade) + 대사/무음 씬 오디오 분리 + 정규화 BGM/TTS 덕킹 + 자막 3종 + AI 워터마크 FFmpeg CLI 명령 생성.
     */
    public List<String> buildComposeCommand(ComposeRequest req, Path srtPath, Path watermarkFilePath, Path outputPath) {
        return buildPipelineCommand(req, srtPath, watermarkFilePath, outputPath, true);
    }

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
            double[] clipDurations = new double[clips.size()];
            for (int i = 0; i < clips.size(); i++) {
                clipDurations[i] = probeClipDurationSec(clips.get(i).clipPath(), clips.get(i).durationSec());
            }
            if (clips.size() == 1) {
                filter.append("[0:v]scale=").append(width).append(":").append(height)
                        .append(":force_original_aspect_ratio=decrease,pad=")
                        .append(width).append(":").append(height).append(":(ow-iw)/2:(oh-ih)/2,setsar=1,format=yuv420p[vbase];");
            } else {
                for (int i = 0; i < clips.size(); i++) {
                    filter.append("[").append(i).append(":v]scale=").append(width).append(":").append(height)
                            .append(":force_original_aspect_ratio=decrease,pad=")
                            .append(width).append(":").append(height).append(":(ow-iw)/2:(oh-ih)/2,setsar=1,fps=30,format=yuv420p[v")
                            .append(i).append("];");
                }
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
                // 자막 burn-in (3가지 스타일 / NONE 시 미삽입) + AI 기본법 워터마크(textfile + expansion=none으로 필터 인젝션 차단)
                List<String> vfParts = new ArrayList<>();
                if (burnSubtitles) {
                    String escapedSrt = escapeFilterPath(srtPath);
                    vfParts.add("subtitles=filename='" + escapedSrt + "':force_style='"
                            + forceStyleFor(req.subtitleStyle(), resolveEffectiveFontPathString()) + "'");
                }
                if (burnWatermark) {
                    String fontArg = resolveFontArg();
                    vfParts.add("drawtext=" + fontArg + "textfile='" + escapeFilterPath(watermarkFilePath)
                            + "':expansion=none:x=w-tw-24:y=24:fontsize=20:fontcolor=white@0.88:box=1:boxcolor=black@0.45:boxborderw=8");
                }
                filter.append("[vbase]").append(String.join(",", vfParts)).append("[vout];");
            } else {
                filter.append("[vbase]null[vout];");
            }

            // 모든 오디오 입력을 44.1kHz / stereo / fltp로 정규화한 뒤 acrossfade 및 normalize=0 amix 적용 (QA10 P1-5, v2.23 길이 패딩/트림 보정)
            for (int i = 0; i < clips.size(); i++) {
                ClipInput clip = clips.get(i);
                String durStr = clipDurations[i] == Math.rint(clipDurations[i])
                        ? String.valueOf((int) clipDurations[i])
                        : String.format(java.util.Locale.US, "%.2f", clipDurations[i]);
                if (clipHasAudioStream(clip.clipPath())) {
                    double vol = clip.talkingScene() ? 1.0 : 0.0;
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
            if (clips.size() == 1) {
                filter.append("[a0]anull[avoice]");
            } else {
                String prevAudio = "[a0]";
                for (int i = 1; i < clips.size(); i++) {
                    String outAudio = (i == clips.size() - 1) ? "[avoice]" : "[ax" + i + "]";
                    filter.append(prevAudio).append("[a").append(i)
                            .append("]acrossfade=d=0.3:c1=tri:c2=tri").append(outAudio);
                    if (i < clips.size() - 1) {
                        filter.append(";");
                    }
                    prevAudio = outAudio;
                }
            }
            if (ttsInputIndex >= 0 && bgmInputIndex >= 0) {
                filter.append(";[").append(ttsInputIndex).append(":a]").append(AUDIO_NORM_FILTER).append(",volume=1.0[atts];")
                        .append("[").append(bgmInputIndex).append(":a]").append(AUDIO_NORM_FILTER).append(",volume=0.22[abgm];")
                        .append("[avoice][atts][abgm]amix=inputs=3:duration=first:dropout_transition=2:normalize=0[aout]");
            } else if (ttsInputIndex >= 0) {
                filter.append(";[").append(ttsInputIndex).append(":a]").append(AUDIO_NORM_FILTER).append(",volume=1.0[atts];")
                        .append("[avoice][atts]amix=inputs=2:duration=first:dropout_transition=2:normalize=0[aout]");
            } else if (bgmInputIndex >= 0) {
                filter.append(";[").append(bgmInputIndex).append(":a]").append(AUDIO_NORM_FILTER).append(",volume=0.22[abgm];")
                        .append("[avoice][abgm]amix=inputs=2:duration=first:dropout_transition=2:normalize=0[aout]");
            } else {
                filter.append(";[avoice]anull[aout]");
            }
        }

        cmd.add("-filter_complex");
        cmd.add(filter.toString());
        cmd.add("-map");
        cmd.add("[vout]");
        if (!clips.isEmpty()) {
            cmd.add("-map");
            cmd.add("[aout]");
        }
        cmd.add("-c:v");
        cmd.add("libx264");
        cmd.add("-pix_fmt");
        cmd.add("yuv420p");
        cmd.add("-c:a");
        cmd.add("aac");
        cmd.add("-b:a");
        cmd.add("128k");
        cmd.add("-movflags");
        cmd.add("+faststart");
        cmd.add(outputPath.toString());
        return cmd;
    }

    /** 검수실 $0 자막 오타 교정 시 영상 클립 재생성 없이 자막·워터마크만 재합성하는 경량 FFmpeg 명령 */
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

    public List<String> buildSubtitleOnlyRecomposeCommand(
            Path sourceVideo,
            Path srtPath,
            SubtitleStyleCode style,
            boolean showWatermark,
            String watermarkText,
            Path watermarkFilePath,
            Path outputPath
    ) {
        boolean burnSubtitles = style != SubtitleStyleCode.NONE && srtPath != null;
        boolean burnWatermark = showWatermark && watermarkText != null && !watermarkText.isBlank() && watermarkFilePath != null;
        if (!burnSubtitles && !burnWatermark) {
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
        if (burnSubtitles) {
            vfParts.add("subtitles=filename='" + escapeFilterPath(srtPath) + "':force_style='"
                    + forceStyleFor(style, resolveEffectiveFontPathString()) + "'");
        }
        if (burnWatermark) {
            vfParts.add("drawtext=" + resolveFontArg() + "textfile='" + escapeFilterPath(watermarkFilePath)
                    + "':expansion=none:x=w-tw-24:y=24:fontsize=20:fontcolor=white@0.88:box=1:boxcolor=black@0.45:boxborderw=8");
        }
        return List.of(
                ffmpegBinary(), "-nostdin", "-y",
                "-i", sourceVideo.toString(),
                "-vf", String.join(",", vfParts),
                "-c:v", "libx264", "-pix_fmt", "yuv420p",
                "-c:a", "copy",
                "-movflags", "+faststart",
                outputPath.toString()
        );
    }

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

    /**
     * 검수실 $0 자막 교정·공식 엔딩카드 토글 시 UUID 격리 SRT 및 클린 마스터({token}-raw.mp4) 우선 사용으로
     * 동시 덮어쓰기와 자막·워터마크·엔딩카드 이중 소각을 원천 차단하는 실재합성 (QA10 P1-3, P1-4, v2.19).
     */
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
        String tempSrtKey = "videos/" + token + ".srt";
        String wmKey = "videos/" + token + ".wm.txt";
        boolean attachEndingCard = endingCard != null && endingCard.enabled();
        String burnedTempKey = attachEndingCard ? "videos/" + token + ".burned.mp4" : null;
        Path outPath = storageService.resolveManagedPath(outKey);
        Path burnTargetPath = attachEndingCard ? storageService.resolveManagedPath(burnedTempKey) : outPath;
        Path tempSrtPath = storageService.resolveManagedPath(tempSrtKey);
        Path wmPath = storageService.resolveManagedPath(wmKey);
        String thumbKey = null;
        boolean recomposed = false;
        try {
            Files.createDirectories(outPath.getParent());
            Path activeSrtPath = null;
            if (style != SubtitleStyleCode.NONE && cues != null && !cues.isEmpty()) {
                subtitleSrtService.writeSrtFile(tempSrtPath, cues);
                if (Files.isRegularFile(tempSrtPath) && Files.size(tempSrtPath) > 0) {
                    activeSrtPath = tempSrtPath;
                }
            }
            if (showWatermark && watermarkText != null && !watermarkText.isBlank()) {
                String safeWatermark = watermarkText.replaceAll("[\\r\\n\\u0000-\\u001F\\u007F]+", " ").trim();
                Files.writeString(wmPath, safeWatermark, StandardCharsets.UTF_8);
            }
            List<String> cmd = buildSubtitleOnlyRecomposeCommand(
                    sourcePath, activeSrtPath, style, showWatermark, watermarkText, wmPath, burnTargetPath);
            boolean ok = executeFfmpeg(cmd) && Files.isRegularFile(burnTargetPath) && Files.size(burnTargetPath) > 0;
            if (ok && attachEndingCard) {
                int[] fallbackDims = dimensionsFor(aspectRatio, resolution);
                int safeDur = Math.max(5, fallbackDurationSec);
                ok = appendOfficialEndingCard(
                        burnTargetPath, outPath, endingCard, showWatermark, wmPath,
                        fallbackDims[0], fallbackDims[1], safeDur);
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
            storageService.deleteQuietly(tempSrtKey);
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

    /**
     * AI 영상 뒤에 2.5초 충남도립대학교 공식 그래픽 엔딩카드를 무료($0) FFmpeg로 부드럽게 합성합니다 (v2.19).
     * - 모든 텍스트는 textfile + expansion=none으로 전달해 필터 인젝션을 원천 차단합니다.
     * - 본 영상의 해상도(720p/1080p, 16:9/9:16)를 자동 감지해 비율 왜곡 없이 네이비·골드 브랜드 카드를 생성합니다.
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
        double xfadeDur = 0.35;
        double xfadeOffset = Math.max(0.5, mainDur - xfadeDur);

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
            if (portrait) {
                headline = wrapCardLineForWidth(headline, 12);
                subline = wrapCardLineForWidth(subline, 18);
                badge = wrapCardLineForWidth(badge, 20);
            }
            Files.writeString(badgeFile, badge, StandardCharsets.UTF_8);
            Files.writeString(headFile, headline, StandardCharsets.UTF_8);
            Files.writeString(subFile, subline, StandardCharsets.UTF_8);
            Files.writeString(ctaFile, cta, StandardCharsets.UTF_8);

            int badgeSize = fitCardFontSize(badge, innerW, 13, Math.max(16, (int) Math.round(height * (portrait ? 0.021 : 0.030))));
            int headSize = fitCardFontSize(headline, innerW, 20, Math.max(26, (int) Math.round(height * (portrait ? 0.042 : 0.062))));
            int subSize = fitCardFontSize(subline, innerW, 14, Math.max(16, (int) Math.round(height * (portrait ? 0.022 : 0.033))));
            int ctaSize = fitCardFontSize(cta, innerW - 24, 14, Math.max(15, (int) Math.round(height * (portrait ? 0.020 : 0.027))));
            String fontArg = resolveFontArg();

            StringBuilder cardVf = new StringBuilder();
            cardVf.append("color=c=#0F2744:s=").append(width).append("x").append(height)
                    .append(":r=30:d=").append(String.format(java.util.Locale.US, "%.2f", cardDur))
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
                        .append("':expansion=none:x=w-tw-24:y=24:fontsize=20:fontcolor=white@0.85:box=1:boxcolor=black@0.45:boxborderw=8");
            }
            cardVf.append(",fade=t=out:st=").append(String.format(java.util.Locale.US, "%.2f", cardDur - 0.35))
                    .append(":d=0.35[vcard];");

            String mainDurStr = String.format(java.util.Locale.US, "%.2f", mainDur);
            StringBuilder fc = new StringBuilder();
            fc.append("[0:v]scale=").append(width).append(":").append(height)
                    .append(":force_original_aspect_ratio=decrease,pad=")
                    .append(width).append(":").append(height)
                    .append(":(ow-iw)/2:(oh-ih)/2,setsar=1,fps=30,format=yuv420p[vmain];");
            fc.append(cardVf);
            fc.append("[vmain][vcard]xfade=transition=fade:duration=")
                    .append(String.format(java.util.Locale.US, "%.2f", xfadeDur))
                    .append(":offset=").append(String.format(java.util.Locale.US, "%.2f", xfadeOffset))
                    .append("[vout];");
            if (hasAudio) {
                fc.append("[0:a]").append(AUDIO_NORM_FILTER)
                        .append(",apad=whole_dur=").append(mainDurStr)
                        .append(",atrim=0:").append(mainDurStr)
                        .append(",asetpts=PTS-STARTPTS")
                        .append(",afade=t=out:st=").append(String.format(java.util.Locale.US, "%.2f", Math.max(0.2, mainDur - 0.8)))
                        .append(":d=0.8[amain];")
                        .append("aevalsrc=0:c=stereo:s=44100:d=").append(String.format(java.util.Locale.US, "%.2f", cardDur))
                        .append(",").append(AUDIO_NORM_FILTER).append("[acard];")
                        .append("[amain][acard]acrossfade=d=").append(String.format(java.util.Locale.US, "%.2f", xfadeDur))
                        .append(":c1=tri:c2=tri[aout]");
            } else {
                fc.append("aevalsrc=0:c=stereo:s=44100:d=")
                        .append(String.format(java.util.Locale.US, "%.2f", mainDur + cardDur - xfadeDur))
                        .append(",").append(AUDIO_NORM_FILTER).append("[aout]");
            }

            List<String> cmd = List.of(
                    ffmpegBinary(), "-nostdin", "-y",
                    "-i", mainVideoPath.toString(),
                    "-filter_complex", fc.toString(),
                    "-map", "[vout]",
                    "-map", "[aout]",
                    "-c:v", "libx264", "-pix_fmt", "yuv420p", "-preset", "veryfast",
                    "-c:a", "aac", "-b:a", "128k",
                    "-movflags", "+faststart",
                    outputPath.toString()
            );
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

    private static int[] dimensionsFor(AspectRatioCode aspectRatio, VideoResolution resolution) {
        boolean portrait = aspectRatio == AspectRatioCode.PORTRAIT_9_16;
        boolean fhd = resolution == VideoResolution.P1080;
        int w = portrait ? (fhd ? 1080 : 720) : (fhd ? 1920 : 1280);
        int h = portrait ? (fhd ? 1920 : 1280) : (fhd ? 1080 : 720);
        return new int[] { w, h };
    }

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

    static boolean parseHasAudioOutput(String rawOutput) {
        if (rawOutput == null || rawOutput.isBlank()) {
            return false;
        }
        return rawOutput.lines().map(String::trim).anyMatch("audio"::equalsIgnoreCase);
    }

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

    /**
     * 30초 6컷 다중 참조(@ref_2 인물 일관성)용 주인공 참조 프레임 추출 (v2.16).
     * - 실영상 클립(>256B)과 FFmpeg가 준비된 환경에서만 동작하며, 스텁 클립에서는 안전하게 null을 반환합니다.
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
                    "-c:a", "aac", "-b:a", "128k",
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

    public static String extractThumbnailKey(String videoStorageKey) {
        if (videoStorageKey == null || videoStorageKey.isBlank()) {
            return null;
        }
        String replaced = videoStorageKey.replaceFirst("(?i)\\.(mp4|webm)$", ".jpg");
        return replaced.equals(videoStorageKey) ? null : replaced;
    }

    /** 자막·워터마크 burn-in 전 클린 마스터 경로({token}-raw.mp4) 도출 */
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
            boolean ok = executeFfmpeg(buildThumbnailCommand(videoPath, thumbPath, "00:00:01"));
            if (!ok || !Files.isRegularFile(thumbPath) || Files.size(thumbPath) == 0) {
                ok = executeFfmpeg(buildThumbnailCommand(videoPath, thumbPath, "00:00:00"));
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

    /** S08 시스템 런타임 진단용: 비동기 바운드 stdout 드레인으로 데드락 없는 FFmpeg 점검 (QA10 P1-7) */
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

    static String deriveFfprobeBinary(String ffmpegBin) {
        String safe = (ffmpegBin == null || ffmpegBin.isBlank()) ? "ffmpeg" : ffmpegBin.trim();
        return safe.replaceAll("(?i)ffmpeg([^/\\\\]*)$", "ffprobe$1");
    }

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

    private ProcessResult runProbeCapture(List<String> command, long timeoutSeconds, int maxOutputBytes) {
        return runProcessInternal(command, timeoutSeconds, maxOutputBytes, false);
    }

    private ProcessResult runProcessCapture(List<String> command, long timeoutSeconds, int maxOutputBytes) {
        return runProcessInternal(command, timeoutSeconds, maxOutputBytes, true);
    }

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
            Thread.currentThread().interrupt();
            destroyProcessTreeQuietly(p, drainer);
            return new ProcessResult(false, -1, "");
        } catch (Exception e) {
            destroyProcessTreeQuietly(p, drainer);
            return new ProcessResult(false, -1, "");
        }
    }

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

    public boolean isFfmpegAvailable() {
        ProcessResult res = runProcessCapture(List.of(ffmpegBinary(), "-version"), 5L, 4096);
        return res.completed() && res.exitCode() == 0;
    }

    private boolean executeFfmpeg(List<String> command) {
        // 비동기 바운드 드레인(64KB)으로 파이프 데드락을 방지하면서도 실패 시 FFmpeg 오류 원인을 로그로 보존
        ProcessResult res = runProcessCapture(command, FFMPEG_TIMEOUT_SECONDS, 65_536);
        if (!res.completed()) {
            log.warn("FFmpeg compose timed out after {}s", FFMPEG_TIMEOUT_SECONDS);
            return false;
        }
        if (res.exitCode() != 0) {
            String out = res.output() == null ? "" : res.output().trim();
            String tail = out.length() > 1200 ? out.substring(out.length() - 1200) : out;
            log.warn("FFmpeg compose failed (exit={}): {}", res.exitCode(), tail);
            return false;
        }
        return true;
    }

    public static String forceStyleFor(SubtitleStyleCode style) {
        return forceStyleFor(style, null);
    }

    public static String forceStyleFor(SubtitleStyleCode style, String fontPath) {
        SubtitleStyleCode safe = style == null ? SubtitleStyleCode.CLEAN_WHITE : style;
        String fontName = (fontPath != null && fontPath.toLowerCase(java.util.Locale.ROOT).contains("malgun"))
                ? "Malgun Gothic"
                : "Noto Sans CJK KR";
        return switch (safe) {
            case HIGHLIGHT_YELLOW ->
                    "FontName=" + fontName + ",FontSize=20,PrimaryColour=&H00271811,BackColour=&H0015CCFA,BorderStyle=4,Outline=0,Bold=1,Alignment=2,MarginV=36";
            case NAVY_BAR ->
                    "FontName=" + fontName + ",FontSize=20,PrimaryColour=&H00FFFFFF,BackColour=&HBF753D0F,BorderStyle=4,Outline=0,Alignment=2,MarginV=36";
            case CLEAN_WHITE, NONE ->
                    "FontName=" + fontName + ",FontSize=20,PrimaryColour=&H00FFFFFF,OutlineColour=&H00000000,BorderStyle=1,Outline=2,Alignment=2,MarginV=36";
        };
    }

    private static final List<String> FALLBACK_CJK_FONT_CANDIDATES = List.of(
            "C:\\Windows\\Fonts\\malgun.ttf",
            "C:\\Windows\\Fonts\\malgunbd.ttf",
            DEFAULT_LINUX_CJK_FONT,
            "/usr/share/fonts/truetype/nanum/NanumGothic.ttf",
            "/System/Library/Fonts/AppleSDGothicNeo.ttc"
    );

    private Path resolveEffectiveFontPath() {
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

    static String escapeFilterPath(Path path) {
        return path.toAbsolutePath().toString()
                .replace("\\", "/")
                .replace(":", "\\:")
                .replace("'", "'\\\\\\''")
                .replace(",", "\\,")
                .replace(";", "\\;");
    }

    private record ProcessResult(boolean completed, int exitCode, String output) {}

    public record ClipInput(Path clipPath, int durationSec, boolean talkingScene) {}

    /** 2.5초 충남도립대학교 공식 그래픽 엔딩카드 설정 (v2.19 · $0 FFmpeg 합성) */
    public record EndingCardSpec(
            boolean enabled,
            String badgeLine,
            String headline,
            String subline,
            String ctaLine
    ) {
        public static EndingCardSpec forDepartment(String dept, List<String> keyStrengths, String publishDate) {
            String safeDept = (dept == null || dept.isBlank()) ? "2027학년도 신입생 모집" : dept.trim() + "  ·  2027 수시모집";
            String sub = (keyStrengths != null && !keyStrengths.isEmpty())
                    ? String.join("  ·  ", keyStrengths.stream().filter(s -> s != null && !s.isBlank()).limit(3).toList())
                    : "전액장학금(등록금 0원)  ·  신축 기숙사  ·  실무 중심 교육";
            String cta = (publishDate != null && !publishDate.isBlank())
                    ? "입학 안내  ipsi.cnsu.ac.kr  |  충남도립대학교"
                    : "입학 안내  ipsi.cnsu.ac.kr";
            return new EndingCardSpec(true, "충남도립대학교  ·  CHUNGNAM STATE UNIVERSITY", safeDept, sub, cta);
        }
    }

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

    public record SubtitleRecomposeResult(
            String videoStorageKey,
            String videoPublicUrl,
            String thumbnailStorageKey,
            String rawMasterStorageKey
    ) {}

    public record FfmpegDiagnostics(
            boolean available,
            String binary,
            String version,
            String fontPath,
            boolean fontExists
    ) {}
}
