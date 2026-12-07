package kr.cnsu.shortsapi.ai.service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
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
 * STEP 5: FFmpeg 최종 영상 합성 및 $0 자막 재합성 서비스 (WBS B6).
 * - 컷 클립 0.3초 xfade 연결
 * - 2번 노션 가이드 오디오 분리 규칙: 대사 씬 오디오 유지(volume=1.0), 말 없는 씬 주변 소음 음소거(volume=0.0) + BGM 덕킹
 * - 한글 자막 3스타일(clean_white / highlight_yellow / navy_bar) burn-in
 * - 2026 「AI 기본법」 제31조 우측 상단 워터마크 표기 + 웹 스트리밍(-movflags +faststart)
 */
@Service
@RequiredArgsConstructor
public class FfmpegVideoComposerService {

    private static final Logger log = LoggerFactory.getLogger(FfmpegVideoComposerService.class);
    private static final long FFMPEG_TIMEOUT_SECONDS = 180L;
    private static final String DEFAULT_LINUX_CJK_FONT =
            "/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc";

    /** Stub/CI 환경에서 실제 MP4 바이트가 없을 때 서빙 검증용 최소 유효 ISO-BMFF(ftypisom) 헤더 */
    private static final byte[] MINIMAL_MP4_PLACEHOLDER = new byte[] {
            0x00, 0x00, 0x00, 0x18, 'f', 't', 'y', 'p',
            'i', 's', 'o', 'm', 0x00, 0x00, 0x02, 0x00,
            'i', 's', 'o', 'm', 'i', 's', 'o', '2'
    };

    private final AiPipelineProperties aiProperties;
    private final SubtitleSrtService subtitleSrtService;
    private final MediaStorageService storageService;

    public ComposeResult compose(ComposeRequest req) throws IOException {
        String token = UUID.randomUUID().toString().replace("-", "");
        String srtKey = "videos/req-" + req.requestId() + "-v" + req.version() + ".srt";
        String wmKey = "videos/" + token + ".wm.txt";
        // 예측 불가능한 UUID 파일명 사용으로 미배포 영상 순차 열거 차단 (QA Round 7 P0-1)
        String outKey = "videos/" + token + ".mp4";
        Path srtPath = storageService.resolveManagedPath(srtKey);
        Path wmPath = storageService.resolveManagedPath(wmKey);
        Path outPath = storageService.resolveManagedPath(outKey);
        subtitleSrtService.writeSrtFile(srtPath, req.cues());
        Files.createDirectories(outPath.getParent());
        try {
            if (req.showAiWatermark() && req.aiWatermarkText() != null && !req.aiWatermarkText().isBlank()) {
                String safeWatermark = req.aiWatermarkText().replaceAll("[\\r\\n\\u0000-\\u001F\\u007F]+", " ").trim();
                Files.writeString(wmPath, safeWatermark, StandardCharsets.UTF_8);
            }

            List<String> command = buildComposeCommand(req, srtPath, wmPath, outPath);
            boolean allClipsExist = req.clips() != null && !req.clips().isEmpty()
                    && req.clips().stream().allMatch(c -> c.clipPath() != null && Files.isRegularFile(c.clipPath()));
            boolean ffmpegReady = isFfmpegAvailable();
            boolean liveMode = "live".equalsIgnoreCase(aiProperties.getMode());

            if (allClipsExist && ffmpegReady) {
                boolean ok = executeFfmpeg(command);
                if (ok && Files.isRegularFile(outPath) && Files.size(outPath) > 0) {
                    String thumbKey = extractThumbnailKey(outKey);
                    String thumbUrl = extractThumbnailIfPossible(outPath, thumbKey);
                    return new ComposeResult(outKey, "/api/v1/files/" + outKey, srtKey,
                            thumbUrl != null ? thumbKey : null, thumbUrl, false,
                            "FFmpeg 실합성 완료 (" + req.resolution().getCode() + ", " + req.aspectRatio().getCode() + ")");
                }
                storageService.deleteQuietly(outKey);
                throw new IOException("FFmpeg 영상 합성에 실패했습니다. (exit code 오류 또는 출력 파일 비어 있음)");
            }

            if (liveMode) {
                throw new IOException("live 모드에서는 실제 영상 클립과 FFmpeg가 모두 준비되어 있어야 합니다.");
            }

            // Stub 모드에서 로컬 개발 PC에 ffmpeg/실클립이 없는 경우 최소 유효 MP4 컨테이너를 생성해 다운로드·서빙 계약을 완결
            Files.write(outPath, MINIMAL_MP4_PLACEHOLDER);
            return new ComposeResult(
                    outKey,
                    "/api/v1/files/" + outKey,
                    srtKey,
                    null,
                    null,
                    true,
                    "FFmpeg 합성 파이프라인 준비 완료 (" + req.resolution().getCode()
                            + ", 자막 " + req.subtitleStyle().getCode()
                            + ", BGM " + req.bgmPreset().getCode() + ")"
            );
        } finally {
            storageService.deleteQuietly(wmKey);
        }
    }

    /** 하위 호환 오버로드: 워터마크 텍스트 파일 경로를 출력 파일 옆 .wm.txt로 자동 지정합니다. */
    public List<String> buildComposeCommand(ComposeRequest req, Path srtPath, Path outputPath) {
        Path wmPath = outputPath.resolveSibling(outputPath.getFileName().toString() + ".wm.txt");
        return buildComposeCommand(req, srtPath, wmPath, outputPath);
    }

    /**
     * 클립 concat(0.3s xfade) + 대사/무음 씬 오디오 분리 + BGM 덕킹 + 자막 3종 + AI 워터마크(textfile+expansion=none) FFmpeg CLI 명령을 생성합니다.
     */
    public List<String> buildComposeCommand(ComposeRequest req, Path srtPath, Path watermarkFilePath, Path outputPath) {
        List<String> cmd = new ArrayList<>();
        cmd.add(ffmpegBinary());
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
                double offset = Math.max(0.5, clips.get(0).durationSec() - 0.3);
                String prev = "[v0]";
                for (int i = 1; i < clips.size(); i++) {
                    String outLabel = (i == clips.size() - 1) ? "[vbase]" : "[vx" + i + "]";
                    filter.append(prev).append("[v").append(i).append("]xfade=transition=fade:duration=0.3:offset=")
                            .append(String.format(java.util.Locale.US, "%.2f", offset)).append(outLabel).append(";");
                    prev = outLabel;
                    offset += Math.max(0.5, clips.get(i).durationSec() - 0.3);
                }
            }

            // 자막 burn-in (3가지 스타일) + AI 기본법 워터마크(textfile + expansion=none으로 필터 인젝션 원천 차단)
            String escapedSrt = escapeFilterPath(srtPath);
            String subtitleFilter = "subtitles=filename='" + escapedSrt + "':force_style='"
                    + forceStyleFor(req.subtitleStyle()) + "'";
            String videoChain = "[vbase]" + subtitleFilter;
            if (req.showAiWatermark() && req.aiWatermarkText() != null && !req.aiWatermarkText().isBlank() && watermarkFilePath != null) {
                String fontArg = resolveFontArg();
                videoChain += ",drawtext=" + fontArg + "textfile='" + escapeFilterPath(watermarkFilePath)
                        + "':expansion=none:x=w-tw-24:y=24:fontsize=20:fontcolor=white@0.88:box=1:boxcolor=black@0.45:boxborderw=8";
            }
            filter.append(videoChain).append("[vout];");

            // 2번 노션 오디오 분리 규칙: 대사 씬 오디오 유지(1.0), 말 없는 씬 주변 소음 차단(0.0) + 비디오 xfade(0.3s)와 동일한 acrossfade 동기화
            // 오디오 스트림이 없는 실제 클립은 무음 소스(aevalsrc)로 대체해 FFmpeg 스트림 누락 오류 차단
            for (int i = 0; i < clips.size(); i++) {
                ClipInput clip = clips.get(i);
                if (clipHasAudioStream(clip.clipPath())) {
                    double vol = clip.talkingScene() ? 1.0 : 0.0;
                    filter.append("[").append(i).append(":a]volume=")
                            .append(String.format(java.util.Locale.US, "%.1f", vol))
                            .append("[a").append(i).append("];");
                } else {
                    int dur = Math.max(1, clip.durationSec());
                    filter.append("aevalsrc=0:c=stereo:s=44100:d=").append(dur)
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
                filter.append(";[").append(ttsInputIndex).append(":a]volume=1.0[atts];")
                        .append("[").append(bgmInputIndex).append(":a]volume=0.22[abgm];")
                        .append("[avoice][atts][abgm]amix=inputs=3:duration=first:dropout_transition=2:normalize=0[aout]");
            } else if (ttsInputIndex >= 0) {
                filter.append(";[").append(ttsInputIndex).append(":a]volume=1.0[atts];")
                        .append("[avoice][atts]amix=inputs=2:duration=first:dropout_transition=2:normalize=0[aout]");
            } else if (bgmInputIndex >= 0) {
                filter.append(";[").append(bgmInputIndex).append(":a]volume=0.22[abgm];")
                        .append("[avoice][abgm]amix=inputs=2:duration=first:dropout_transition=2[aout]");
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
        String vf = "subtitles=filename='" + escapeFilterPath(srtPath) + "':force_style='" + forceStyleFor(style) + "'";
        if (showWatermark && watermarkText != null && !watermarkText.isBlank() && watermarkFilePath != null) {
            vf += ",drawtext=" + resolveFontArg() + "textfile='" + escapeFilterPath(watermarkFilePath)
                    + "':expansion=none:x=w-tw-24:y=24:fontsize=20:fontcolor=white@0.88:box=1:boxcolor=black@0.45:boxborderw=8";
        }
        return List.of(
                ffmpegBinary(), "-y",
                "-i", sourceVideo.toString(),
                "-vf", vf,
                "-c:v", "libx264", "-pix_fmt", "yuv420p",
                "-c:a", "copy",
                "-movflags", "+faststart",
                outputPath.toString()
        );
    }

    /**
     * 검수실 $0 자막 교정 시 SRT 갱신 및 실제 MP4(스텁 플레이스홀더 제외) + FFmpeg 가용 환경에서
     * 자막 burn-in 실재합성을 수행합니다.
     */
    public Optional<SubtitleRecomposeResult> recomposeSubtitlesOnly(
            Long requestId,
            int version,
            String existingVideoKey,
            SubtitleStyleCode style,
            boolean showWatermark,
            String watermarkText,
            List<SubtitleCueDto> cues
    ) {
        String srtKey = "videos/req-" + requestId + "-v" + version + ".srt";
        Path srtPath = storageService.resolveManagedPath(srtKey);
        try {
            subtitleSrtService.writeSrtFile(srtPath, cues);
        } catch (IOException e) {
            log.warn("Failed to write SRT during subtitle recompose request #{} v{}: {}", requestId, version, e.getMessage());
            return Optional.empty();
        }

        if (existingVideoKey == null || existingVideoKey.isBlank()) {
            return Optional.empty();
        }
        // 24바이트 Stub 플레이스홀더는 FFmpeg로 디코딩할 수 없으므로 실제 영상(>256B)일 때만 실재합성 실행
        if (storageService.sizeBytes(existingVideoKey) <= 256L || !isFfmpegAvailable()) {
            return Optional.empty();
        }

        Path sourcePath = storageService.resolveManagedPath(existingVideoKey);
        String token = UUID.randomUUID().toString().replace("-", "");
        String outKey = "videos/" + token + ".mp4";
        String wmKey = "videos/" + token + ".wm.txt";
        Path outPath = storageService.resolveManagedPath(outKey);
        Path wmPath = storageService.resolveManagedPath(wmKey);
        try {
            Files.createDirectories(outPath.getParent());
            if (showWatermark && watermarkText != null && !watermarkText.isBlank()) {
                String safeWatermark = watermarkText.replaceAll("[\\r\\n\\u0000-\\u001F\\u007F]+", " ").trim();
                Files.writeString(wmPath, safeWatermark, StandardCharsets.UTF_8);
            }
            List<String> cmd = buildSubtitleOnlyRecomposeCommand(
                    sourcePath, srtPath, style, showWatermark, watermarkText, wmPath, outPath);
            if (executeFfmpeg(cmd) && Files.isRegularFile(outPath) && Files.size(outPath) > 0) {
                String thumbKey = extractThumbnailKey(outKey);
                String thumbUrl = extractThumbnailIfPossible(outPath, thumbKey);
                return Optional.of(new SubtitleRecomposeResult(
                        outKey, "/api/v1/files/" + outKey, thumbUrl != null ? thumbKey : null));
            }
            storageService.deleteQuietly(outKey);
            return Optional.empty();
        } catch (Exception e) {
            storageService.deleteQuietly(outKey);
            log.warn("Subtitle-only FFmpeg recompose failed for request #{} v{}: {}", requestId, version, e.getMessage());
            return Optional.empty();
        } finally {
            storageService.deleteQuietly(wmKey);
        }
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

    /** S08 시스템 런타임 진단용: FFmpeg 가용 여부·버전·한글 폰트 존재 여부 */
    public FfmpegDiagnostics inspectRuntime() {
        String bin = ffmpegBinary();
        boolean available = false;
        String versionLine = null;
        try {
            Process p = new ProcessBuilder(bin, "-version")
                    .redirectErrorStream(true)
                    .start();
            byte[] outBytes = p.getInputStream().readAllBytes();
            if (p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0) {
                available = true;
                String full = new String(outBytes, StandardCharsets.UTF_8);
                int nl = full.indexOf('\n');
                versionLine = (nl > 0 ? full.substring(0, nl) : full).trim();
            }
        } catch (Exception ignored) {
            available = false;
        }
        String configuredFont = aiProperties.getFfmpeg().getFontPath();
        String effectiveFont = (configuredFont != null && !configuredFont.isBlank())
                ? configuredFont.trim()
                : DEFAULT_LINUX_CJK_FONT;
        boolean fontExists = Files.isRegularFile(Path.of(effectiveFont));
        return new FfmpegDiagnostics(available, bin, versionLine, effectiveFont, fontExists);
    }

    private String ffmpegBinary() {
        String bin = aiProperties.getFfmpeg().getBinary();
        return bin == null || bin.isBlank() ? "ffmpeg" : bin.trim();
    }

    private boolean clipHasAudioStream(Path clipPath) {
        if (clipPath == null || !Files.isRegularFile(clipPath)) {
            return true;
        }
        String ffprobe = ffmpegBinary().replaceAll("(?i)ffmpeg(\\.exe)?$", "ffprobe$1");
        try {
            Process p = new ProcessBuilder(
                    ffprobe, "-v", "error", "-select_streams", "a:0",
                    "-show_entries", "stream=codec_type", "-of", "csv=p=0",
                    clipPath.toAbsolutePath().toString()
            ).redirectErrorStream(true).start();
            String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            if (!p.waitFor(5, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return true;
            }
            if (p.exitValue() != 0) {
                return true;
            }
            return !output.isEmpty();
        } catch (Exception e) {
            return true;
        }
    }

    private boolean isFfmpegAvailable() {
        try {
            Process p = new ProcessBuilder(ffmpegBinary(), "-version")
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start();
            return p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean executeFfmpeg(List<String> command) {
        try {
            // 64KB 파이프 버퍼 데드락 방지: stderr 통합 스트림을 반드시 DISCARD(또는 비동기 드레인) 처리
            Process p = new ProcessBuilder(command)
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start();
            boolean finished = p.waitFor(FFMPEG_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                log.warn("FFmpeg compose timed out after {}s", FFMPEG_TIMEOUT_SECONDS);
                return false;
            }
            return p.exitValue() == 0;
        } catch (Exception e) {
            log.warn("FFmpeg compose execution failed: {}", e.getMessage());
            return false;
        }
    }

    static String forceStyleFor(SubtitleStyleCode style) {
        SubtitleStyleCode safe = style == null ? SubtitleStyleCode.CLEAN_WHITE : style;
        return switch (safe) {
            case HIGHLIGHT_YELLOW ->
                    "FontName=Noto Sans CJK KR,FontSize=20,PrimaryColour=&H0000E5FF,OutlineColour=&H00000000,BorderStyle=1,Outline=2,Alignment=2,MarginV=36";
            case NAVY_BAR ->
                    "FontName=Noto Sans CJK KR,FontSize=20,PrimaryColour=&H00FFFFFF,BackColour=&HBF753D0F,BorderStyle=4,Outline=0,Alignment=2,MarginV=36";
            case CLEAN_WHITE ->
                    "FontName=Noto Sans CJK KR,FontSize=20,PrimaryColour=&H00FFFFFF,OutlineColour=&H00000000,BorderStyle=1,Outline=2,Alignment=2,MarginV=36";
        };
    }

    private String resolveFontArg() {
        String configured = aiProperties.getFfmpeg().getFontPath();
        if (configured != null && !configured.isBlank()) {
            return "fontfile='" + escapeFilterPath(Path.of(configured.trim())) + "':";
        }
        Path defaultFont = Path.of(DEFAULT_LINUX_CJK_FONT);
        if (Files.isRegularFile(defaultFont)) {
            return "fontfile='" + escapeFilterPath(defaultFont) + "':";
        }
        return "";
    }

    private static String escapeFilterPath(Path path) {
        return path.toAbsolutePath().toString()
                .replace("\\", "/")
                .replace(":", "\\:")
                .replace("'", "'\\\\\\''")
                .replace(",", "\\,")
                .replace(";", "\\;");
    }

    public record ClipInput(Path clipPath, int durationSec, boolean talkingScene) {}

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
            List<SubtitleCueDto> cues
    ) {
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
                    subtitleStyle, showAiWatermark, aiWatermarkText, clips, cues);
        }
    }

    public record ComposeResult(
            String videoStorageKey,
            String videoPublicUrl,
            String srtStorageKey,
            String thumbnailStorageKey,
            String thumbnailPublicUrl,
            boolean placeholder,
            String summaryLog
    ) {}

    public record SubtitleRecomposeResult(
            String videoStorageKey,
            String videoPublicUrl,
            String thumbnailStorageKey
    ) {}

    public record FfmpegDiagnostics(
            boolean available,
            String binary,
            String version,
            String fontPath,
            boolean fontExists
    ) {}
}
