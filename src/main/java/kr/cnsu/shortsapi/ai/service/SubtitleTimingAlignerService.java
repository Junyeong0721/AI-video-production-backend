package kr.cnsu.shortsapi.ai.service;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import kr.cnsu.shortsapi.ai.config.AiPipelineProperties;
import kr.cnsu.shortsapi.request.dto.SubtitleCueDto;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 무료($0) 음성 기반 자막 싱크 자동 정렬 엔진 (v2.18 — GitHub 이슈 #5 대응).
 *
 * 3단계 계층 구조로 외부 유료 STT API 없이 모든 PC 환경에서 안전하게 동작합니다:
 *  - Tier 1 (로컬 GPU whisper.cpp): FFmpeg 9.1 내장 `whisper` 필터 + 로컬 ggml 모델(`APP_FFMPEG_WHISPER_MODEL`)로
 *    한국어 발화 타임스탬프를 직접 추출하고, 공식 대본 문구(충남도립대학교 등 고유명사 오타 방지)에 정렬합니다.
 *  - Tier 2 (무설치 FFmpeg 음성 대역 감지 + xfade 보정): 모델 파일이 없어도 BGM 믹싱 전 원본 음성 트랙에서
 *    음성 대역 필터(`highpass=220,lowpass=3400,afftdn,silencedetect`)로 실제 발화 시작·종료 구간을 찾아
 *    자막 타임코드를 소수 첫째 자리(0.1초) 단위로 자동 정렬합니다.
 *  - Tier 3 (Stub/폴백): 스텁 영상(<=256B) 또는 FFmpeg 미설치 환경에서는 기존 대본 타임코드를 그대로 보존합니다.
 */
@Service
public class SubtitleTimingAlignerService {

    private static final Logger log = LoggerFactory.getLogger(SubtitleTimingAlignerService.class);
    private static final double XFADE_SEC = 0.3;
    private static final double MIN_SPEECH_ISLAND_SEC = 0.22;
    private static final double MERGE_PAUSE_GAP_SEC = 0.32;
    private static final double MIN_CUE_DURATION_SEC = 1.0;
    private static final int MAX_STDERR_BYTES = 512 * 1024;
    private static final Pattern SILENCE_START_RE = Pattern.compile("silence_start:\\s*([0-9]+(?:\\.[0-9]+)?)");
    private static final Pattern SILENCE_END_RE = Pattern.compile("silence_end:\\s*([0-9]+(?:\\.[0-9]+)?)");

    private final AiPipelineProperties aiProperties;
    private final FfmpegVideoComposerService composerService;
    private final ObjectMapper objectMapper;

    public SubtitleTimingAlignerService(
            AiPipelineProperties aiProperties,
            FfmpegVideoComposerService composerService,
            ObjectMapper objectMapper
    ) {
        this.aiProperties = aiProperties;
        this.composerService = composerService;
        this.objectMapper = objectMapper;
    }

    public record SpeechSegment(double startSec, double endSec, String text) {}

    public record AlignmentResult(
            List<SubtitleCueDto> cues,
            String method,
            double actualDurationSec,
            int detectedSegments
    ) {}

    public boolean isWhisperModelReady() {
        String p = aiProperties.getFfmpeg() == null ? null : aiProperties.getFfmpeg().getWhisperModelPath();
        if (p == null || p.isBlank()) {
            return false;
        }
        try {
            Path path = Path.of(p.trim());
            return Files.isRegularFile(path) && Files.size(path) > 1024L;
        } catch (Exception ignored) {
            return false;
        }
    }

    public String describeActiveMode() {
        if (!aiProperties.getFfmpeg().isAutoAlignSubtitles()) {
            return "fixed-cut";
        }
        if (!composerService.isFfmpegAvailable()) {
            return "fixed-cut";
        }
        if (isWhisperModelReady()) {
            return aiProperties.getFfmpeg().isWhisperUseGpu() ? "whisper-gpu" : "whisper-cpu";
        }
        return "ffmpeg-silencedetect";
    }

    /**
     * BGM 믹싱 전의 실제 영상 클립(들)에서 음성 구간을 분석해 plannedCues의 startSec/endSec을 정렬합니다.
     * - 원본 대본 text(충남도립대학교·전액장학금 등 고유명사)는 훼손하지 않고 타임코드만 정밀 보정합니다.
     */
    public AlignmentResult alignCuesToClips(
            List<FfmpegVideoComposerService.ClipInput> clips,
            List<SubtitleCueDto> plannedCues,
            int nominalDurationSec
    ) {
        if (plannedCues == null || plannedCues.isEmpty()) {
            return new AlignmentResult(List.of(), "planned-fixed", nominalDurationSec, 0);
        }
        if (!aiProperties.getFfmpeg().isAutoAlignSubtitles()
                || clips == null || clips.isEmpty()
                || !composerService.isFfmpegAvailable()) {
            return new AlignmentResult(plannedCues, "planned-fixed", nominalDurationSec, 0);
        }

        List<Path> realClipPaths = new ArrayList<>();
        double[] clipDurations = new double[clips.size()];
        for (int i = 0; i < clips.size(); i++) {
            FfmpegVideoComposerService.ClipInput clip = clips.get(i);
            Path p = clip == null ? null : clip.clipPath();
            if (!isRealMediaFile(p)) {
                return new AlignmentResult(plannedCues, "planned-fixed", nominalDurationSec, 0);
            }
            realClipPaths.add(p);
            clipDurations[i] = composerService.probeClipDurationSec(p, clip.durationSec());
        }

        double totalActualSec = computeTimelineDuration(clipDurations);
        if (totalActualSec <= 1.0) {
            return new AlignmentResult(plannedCues, "planned-fixed", nominalDurationSec, 0);
        }

        Path analysisInput = realClipPaths.get(0);
        Path tempMergedWav = null;
        try {
            if (realClipPaths.size() > 1) {
                tempMergedWav = extractMergedVoiceWav(clips, clipDurations);
                if (tempMergedWav == null) {
                    List<SubtitleCueDto> scaledOnly = scaleCuesToDuration(plannedCues, totalActualSec);
                    return new AlignmentResult(scaledOnly, "xfade-scaled", totalActualSec, 0);
                }
                analysisInput = tempMergedWav;
            }
            return alignAgainstAudioSource(analysisInput, plannedCues, totalActualSec);
        } finally {
            if (tempMergedWav != null) {
                try {
                    Files.deleteIfExists(tempMergedWav);
                } catch (Exception ignored) {
                    // ignore temp cleanup failure
                }
            }
        }
    }

    /** 단일 실영상 파일(예: source_video_key 또는 검수실 raw 마스터) 기준으로 자막 싱크를 자동 정렬합니다. */
    public AlignmentResult alignCuesToSingleMedia(
            Path mediaPath,
            List<SubtitleCueDto> plannedCues,
            int nominalDurationSec
    ) {
        if (plannedCues == null || plannedCues.isEmpty() || !isRealMediaFile(mediaPath)
                || !composerService.isFfmpegAvailable()) {
            return new AlignmentResult(plannedCues == null ? List.of() : plannedCues, "planned-fixed", nominalDurationSec, 0);
        }
        double totalActualSec = composerService.probeClipDurationSec(mediaPath, nominalDurationSec);
        if (totalActualSec <= 1.0) {
            return new AlignmentResult(plannedCues, "planned-fixed", nominalDurationSec, 0);
        }
        return alignAgainstAudioSource(mediaPath, plannedCues, totalActualSec);
    }

    private AlignmentResult alignAgainstAudioSource(
            Path audioSource,
            List<SubtitleCueDto> plannedCues,
            double totalActualSec
    ) {
        // Tier 1: 로컬 GPU/CPU FFmpeg 9.1 내장 whisper.cpp 필터 (모델 파일 존재 시)
        if (isWhisperModelReady()) {
            List<SpeechSegment> whisperSegments = runFfmpegWhisperFilter(audioSource);
            if (!whisperSegments.isEmpty()) {
                List<SubtitleCueDto> aligned = snapCuesToSpeechSegments(plannedCues, whisperSegments, totalActualSec);
                String mode = aiProperties.getFfmpeg().isWhisperUseGpu() ? "whisper-gpu" : "whisper-cpu";
                log.info("Aligned {} subtitle cues via FFmpeg {} ({} segments, actual={}s)",
                        aligned.size(), mode, whisperSegments.size(), round1(totalActualSec));
                return new AlignmentResult(aligned, mode, totalActualSec, whisperSegments.size());
            }
        }

        // Tier 2: 무설치 FFmpeg 음성 대역 감지(silencedetect) + xfade 실측 보정
        List<SpeechSegment> islands = detectVoiceSpeechIslands(audioSource, totalActualSec);
        if (!islands.isEmpty()) {
            List<SubtitleCueDto> aligned = snapCuesToSpeechSegments(plannedCues, islands, totalActualSec);
            log.info("Aligned {} subtitle cues via FFmpeg voice silencedetect ({} speech islands, actual={}s)",
                    aligned.size(), islands.size(), round1(totalActualSec));
            return new AlignmentResult(aligned, "ffmpeg-silencedetect", totalActualSec, islands.size());
        }

        List<SubtitleCueDto> scaled = scaleCuesToDuration(plannedCues, totalActualSec);
        return new AlignmentResult(scaled, "xfade-scaled", totalActualSec, 0);
    }

    private List<SpeechSegment> runFfmpegWhisperFilter(Path audioSource) {
        Path tempJson = null;
        try {
            tempJson = Files.createTempFile("cnsu-whisper-", ".json");
            String modelEscaped = escapeFilterValue(Path.of(aiProperties.getFfmpeg().getWhisperModelPath().trim()));
            String destEscaped = escapeFilterValue(tempJson);
            String useGpu = aiProperties.getFfmpeg().isWhisperUseGpu() ? "true" : "false";
            String filter = "whisper=model='" + modelEscaped + "':language=ko:use_gpu=" + useGpu
                    + ":destination='" + destEscaped + "':format=json";
            List<String> cmd = List.of(
                    ffmpegBinary(), "-hide_banner", "-y",
                    "-i", audioSource.toString(),
                    "-af", filter,
                    "-f", "null", "-"
            );
            ProcessRunResult run = runProcessCapture(cmd, 60);
            if (run.exitCode() != 0 || !Files.isRegularFile(tempJson) || Files.size(tempJson) == 0) {
                log.debug("FFmpeg whisper filter did not produce output (exit={})", run.exitCode());
                return List.of();
            }
            String json = Files.readString(tempJson, StandardCharsets.UTF_8);
            return parseWhisperJsonSegments(json);
        } catch (Exception e) {
            log.warn("FFmpeg whisper filter failed, falling back to silencedetect: {}", e.getMessage());
            return List.of();
        } finally {
            if (tempJson != null) {
                try {
                    Files.deleteIfExists(tempJson);
                } catch (Exception ignored) {
                    // ignore
                }
            }
        }
    }

    private List<SpeechSegment> detectVoiceSpeechIslands(Path audioSource, double totalActualSec) {
        List<String> cmd = List.of(
                ffmpegBinary(), "-hide_banner",
                "-i", audioSource.toString(),
                "-af", "highpass=f=220,lowpass=f=3400,afftdn=nf=-25,silencedetect=noise=-25dB:d=0.22",
                "-f", "null", "-"
        );
        ProcessRunResult run = runProcessCapture(cmd, 25);
        if (run.stderr() == null || run.stderr().isBlank()) {
            return List.of();
        }
        return parseSilenceOutputToSpeechIslands(run.stderr(), totalActualSec);
    }

    private Path extractMergedVoiceWav(List<FfmpegVideoComposerService.ClipInput> clips, double[] clipDurations) {
        Path wavPath = null;
        try {
            wavPath = Files.createTempFile("cnsu-voice-", ".wav");
            List<String> cmd = new ArrayList<>();
            cmd.add(ffmpegBinary());
            cmd.add("-hide_banner");
            cmd.add("-y");
            for (FfmpegVideoComposerService.ClipInput clip : clips) {
                cmd.add("-i");
                cmd.add(clip.clipPath().toString());
            }
            StringBuilder fc = new StringBuilder();
            for (int i = 0; i < clips.size(); i++) {
                double dur = clipDurations[i];
                fc.append("[").append(i).append(":a]aresample=16000,aformat=channel_layouts=mono")
                        .append(",atrim=0:").append(String.format(Locale.US, "%.2f", dur))
                        .append(",asetpts=PTS-STARTPTS[a").append(i).append("];");
            }
            String prev = "[a0]";
            for (int i = 1; i < clips.size(); i++) {
                String out = (i == clips.size() - 1) ? "[avoice]" : "[ax" + i + "]";
                fc.append(prev).append("[a").append(i)
                        .append("]acrossfade=d=0.3:c1=tri:c2=tri").append(out);
                if (i < clips.size() - 1) {
                    fc.append(";");
                }
                prev = out;
            }
            cmd.add("-filter_complex");
            cmd.add(fc.toString());
            cmd.add("-map");
            cmd.add("[avoice]");
            cmd.add("-c:a");
            cmd.add("pcm_s16le");
            cmd.add(wavPath.toString());

            ProcessRunResult res = runProcessCapture(cmd, 30);
            if (res.exitCode() == 0 && Files.isRegularFile(wavPath) && Files.size(wavPath) > 256L) {
                return wavPath;
            }
            Files.deleteIfExists(wavPath);
            return null;
        } catch (Exception e) {
            if (wavPath != null) {
                try {
                    Files.deleteIfExists(wavPath);
                } catch (Exception ignored) {
                    // ignore
                }
            }
            return null;
        }
    }

    /** FFmpeg silencedetect stderr 출력에서 침묵 구간을 반전시켜 실제 발화 구간 목록으로 변환합니다. */
    static List<SpeechSegment> parseSilenceOutputToSpeechIslands(String stderr, double totalDurationSec) {
        if (stderr == null || stderr.isBlank() || totalDurationSec <= 0.1) {
            return List.of();
        }
        List<double[]> silences = new ArrayList<>();
        Double currentStart = null;
        for (String line : stderr.split("\\R")) {
            Matcher ms = SILENCE_START_RE.matcher(line);
            if (ms.find()) {
                currentStart = Double.parseDouble(ms.group(1));
                continue;
            }
            Matcher me = SILENCE_END_RE.matcher(line);
            if (me.find()) {
                double end = Double.parseDouble(me.group(1));
                double start = currentStart == null ? 0.0 : currentStart;
                if (end > start) {
                    silences.add(new double[] { Math.max(0.0, start), Math.min(totalDurationSec, end) });
                }
                currentStart = null;
            }
        }
        if (currentStart != null && currentStart < totalDurationSec) {
            silences.add(new double[] { Math.max(0.0, currentStart), totalDurationSec });
        }
        if (silences.isEmpty()) {
            return List.of();
        }

        List<double[]> rawSpeech = new ArrayList<>();
        double cursor = 0.0;
        for (double[] sil : silences) {
            if (sil[0] > cursor + MIN_SPEECH_ISLAND_SEC) {
                rawSpeech.add(new double[] { cursor, sil[0] });
            }
            cursor = Math.max(cursor, sil[1]);
        }
        if (totalDurationSec > cursor + MIN_SPEECH_ISLAND_SEC) {
            rawSpeech.add(new double[] { cursor, totalDurationSec });
        }

        // 문장 내부의 짧은 숨 고르기(<0.32s)는 하나의 발화 덩어리로 병합
        List<SpeechSegment> merged = new ArrayList<>();
        for (double[] seg : rawSpeech) {
            if (merged.isEmpty()) {
                merged.add(new SpeechSegment(seg[0], seg[1], ""));
            } else {
                SpeechSegment prev = merged.get(merged.size() - 1);
                if (seg[0] - prev.endSec() <= MERGE_PAUSE_GAP_SEC) {
                    merged.set(merged.size() - 1, new SpeechSegment(prev.startSec(), seg[1], ""));
                } else {
                    merged.add(new SpeechSegment(seg[0], seg[1], ""));
                }
            }
        }
        return merged;
    }

    /** whisper.cpp JSON 출력(FFmpeg whisper 필터 포맷)에서 타임스탬프 세그먼트를 파싱합니다. */
    public List<SpeechSegment> parseWhisperJsonSegments(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<SpeechSegment> out = new ArrayList<>();
            // NDJSON(줄 단위 JSON 객체) 또는 단일 JSON 객체/배열 모두 처리
            String trimmed = json.trim();
            if (trimmed.startsWith("[")) {
                extractSegmentsFromArray(objectMapper.readTree(trimmed), out);
            } else if (trimmed.startsWith("{") && !trimmed.contains("\n{")) {
                JsonNode root = objectMapper.readTree(trimmed);
                if (root.has("segments") && root.get("segments").isArray()) {
                    extractSegmentsFromArray(root.get("segments"), out);
                } else if (root.has("transcription") && root.get("transcription").isArray()) {
                    extractSegmentsFromArray(root.get("transcription"), out);
                } else {
                    extractSingleSegment(root, out);
                }
            } else {
                for (String line : trimmed.split("\\R")) {
                    String l = line.trim();
                    if (l.startsWith("{") && l.endsWith("}")) {
                        extractSingleSegment(objectMapper.readTree(l), out);
                    }
                }
            }
            return out;
        } catch (Exception e) {
            log.debug("Failed to parse whisper JSON: {}", e.getMessage());
            return List.of();
        }
    }

    private static void extractSegmentsFromArray(JsonNode arr, List<SpeechSegment> out) {
        if (arr == null || !arr.isArray()) {
            return;
        }
        for (JsonNode n : arr) {
            extractSingleSegment(n, out);
        }
    }

    private static void extractSingleSegment(JsonNode n, List<SpeechSegment> out) {
        if (n == null || !n.isObject()) {
            return;
        }
        double start = -1;
        double end = -1;
        if (n.has("start") && n.has("end")) {
            start = n.path("start").asDouble(-1);
            end = n.path("end").asDouble(-1);
            // FFmpeg whisper 필터 JSON은 밀리초(ms) 정수일 수 있으므로 > 1000이면 초로 정규화
            if (end > 3600.0) {
                start = start / 1000.0;
                end = end / 1000.0;
            }
        } else if (n.has("offsets")) {
            start = n.path("offsets").path("from").asDouble(-1) / 1000.0;
            end = n.path("offsets").path("to").asDouble(-1) / 1000.0;
        }
        String text = n.path("text").asText("").trim();
        if (start >= 0.0 && end > start + 0.08) {
            out.add(new SpeechSegment(start, end, text));
        }
    }

    /**
     * 대본 기반 plannedCues의 시간 창을 실제 검출된 발화 구간(SpeechSegment)에 비겹침·단조 증가 방식으로 스냅합니다.
     */
    static List<SubtitleCueDto> snapCuesToSpeechSegments(
            List<SubtitleCueDto> plannedCues,
            List<SpeechSegment> segments,
            double totalActualSec
    ) {
        if (plannedCues == null || plannedCues.isEmpty()) {
            return List.of();
        }
        double plannedMax = plannedCues.get(plannedCues.size() - 1).endSec();
        if (plannedMax <= 0.1) {
            plannedMax = totalActualSec;
        }
        double scale = totalActualSec / plannedMax;
        List<SubtitleCueDto> aligned = new ArrayList<>(plannedCues.size());
        double prevEnd = 0.0;

        for (int i = 0; i < plannedCues.size(); i++) {
            SubtitleCueDto cue = plannedCues.get(i);
            double winStart = Math.max(prevEnd, cue.startSec() * scale);
            double winEnd = Math.min(totalActualSec, Math.max(winStart + MIN_CUE_DURATION_SEC, cue.endSec() * scale));
            if (i == plannedCues.size() - 1) {
                winEnd = totalActualSec;
            }

            // 현재 컷 시간 창([winStart - 0.55, winEnd + 0.45])과 겹치는 실제 발화 구간 탐색
            double searchLo = Math.max(prevEnd, winStart - 0.55);
            double searchHi = Math.min(totalActualSec, winEnd + 0.45);
            double firstSpeech = Double.MAX_VALUE;
            double lastSpeech = -1.0;
            for (SpeechSegment seg : segments) {
                if (seg.endSec() <= searchLo + 0.15 || seg.startSec() >= searchHi - 0.15) {
                    continue;
                }
                double clippedStart = Math.max(searchLo, seg.startSec());
                double clippedEnd = Math.min(searchHi, seg.endSec());
                if (clippedEnd - clippedStart < 0.18) {
                    continue;
                }
                if (clippedStart < firstSpeech) {
                    firstSpeech = clippedStart;
                }
                if (clippedEnd > lastSpeech) {
                    lastSpeech = clippedEnd;
                }
            }

            double finalStart = winStart;
            double finalEnd = winEnd;
            if (firstSpeech < Double.MAX_VALUE && lastSpeech > firstSpeech) {
                // 0.1초 선행 표시 + 0.2초 잔류로 읽기 편한 방송 자막 리듬 유지
                finalStart = Math.max(prevEnd, firstSpeech - 0.10);
                // 다음 컷 시작을 침범하지 않도록 최대 상한 제한
                double nextPlannedBound = (i < plannedCues.size() - 1)
                        ? Math.min(totalActualSec, plannedCues.get(i + 1).startSec() * scale + 0.35)
                        : totalActualSec;
                finalEnd = Math.min(nextPlannedBound, Math.max(finalStart + MIN_CUE_DURATION_SEC, lastSpeech + 0.20));
                if (finalStart > winEnd - MIN_CUE_DURATION_SEC) {
                    finalStart = Math.max(prevEnd, winEnd - MIN_CUE_DURATION_SEC);
                }
            }

            finalStart = round1(Math.max(prevEnd, Math.min(finalStart, totalActualSec - 0.4)));
            finalEnd = round1(Math.min(totalActualSec, Math.max(finalStart + 0.4, finalEnd)));
            prevEnd = finalEnd;

            aligned.add(new SubtitleCueDto(
                    cue.index(),
                    finalStart,
                    finalEnd,
                    cue.sceneLabel(),
                    cue.text()
            ));
        }
        return aligned;
    }

    static double computeTimelineDuration(double[] clipDurations) {
        if (clipDurations == null || clipDurations.length == 0) {
            return 0.0;
        }
        if (clipDurations.length == 1) {
            return Math.max(0.0, clipDurations[0]);
        }
        double total = clipDurations[0];
        for (int i = 1; i < clipDurations.length; i++) {
            total += Math.max(0.5, clipDurations[i] - XFADE_SEC);
        }
        return total;
    }

    static List<SubtitleCueDto> scaleCuesToDuration(List<SubtitleCueDto> cues, double actualDurationSec) {
        if (cues == null || cues.isEmpty() || actualDurationSec <= 0.5) {
            return cues == null ? List.of() : cues;
        }
        double plannedMax = cues.get(cues.size() - 1).endSec();
        if (plannedMax <= 0.1 || Math.abs(plannedMax - actualDurationSec) < 0.25) {
            return cues;
        }
        double scale = actualDurationSec / plannedMax;
        List<SubtitleCueDto> out = new ArrayList<>(cues.size());
        double prevEnd = 0.0;
        for (int i = 0; i < cues.size(); i++) {
            SubtitleCueDto c = cues.get(i);
            double s = round1(Math.max(prevEnd, c.startSec() * scale));
            double e = (i == cues.size() - 1)
                    ? round1(actualDurationSec)
                    : round1(Math.min(actualDurationSec, Math.max(s + 0.4, c.endSec() * scale)));
            prevEnd = e;
            out.add(new SubtitleCueDto(c.index(), s, e, c.sceneLabel(), c.text()));
        }
        return out;
    }

    private static double round1(double value) {
        return Math.round(value * 10.0) / 10.0;
    }

    private static boolean isRealMediaFile(Path path) {
        if (path == null) {
            return false;
        }
        try {
            return Files.isRegularFile(path) && Files.size(path) > 256L;
        } catch (Exception ignored) {
            return false;
        }
    }

    private String ffmpegBinary() {
        String b = aiProperties.getFfmpeg() == null ? null : aiProperties.getFfmpeg().getBinary();
        return (b == null || b.isBlank()) ? "ffmpeg" : b.trim();
    }

    private static String escapeFilterValue(Path path) {
        return path.toAbsolutePath().toString()
                .replace("\\", "/")
                .replace(":", "\\:")
                .replace("'", "\\'");
    }

    private record ProcessRunResult(int exitCode, String stderr) {}

    private ProcessRunResult runProcessCapture(List<String> cmd, int timeoutSec) {
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            Process proc = pb.start();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            Thread reader = Thread.ofVirtual().start(() -> {
                try (InputStream in = proc.getInputStream()) {
                    byte[] chunk = new byte[4096];
                    int read;
                    while ((read = in.read(chunk)) != -1) {
                        if (buf.size() < MAX_STDERR_BYTES) {
                            int allowed = Math.min(read, MAX_STDERR_BYTES - buf.size());
                            buf.write(chunk, 0, allowed);
                        }
                    }
                } catch (Exception ignored) {
                    // ignore stream close
                }
            });
            boolean finished = proc.waitFor(timeoutSec, TimeUnit.SECONDS);
            if (!finished) {
                proc.destroyForcibly();
                reader.join(1000);
                return new ProcessRunResult(-1, "");
            }
            reader.join(1500);
            return new ProcessRunResult(proc.exitValue(), buf.toString(StandardCharsets.UTF_8));
        } catch (Exception e) {
            return new ProcessRunResult(-1, "");
        }
    }
}
