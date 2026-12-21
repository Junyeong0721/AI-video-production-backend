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
    private static final Pattern SILENCE_START_RE = Pattern.compile("silence_start:\\s*(-?[0-9]+(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?)");
    private static final Pattern SILENCE_END_RE = Pattern.compile("silence_end:\\s*(-?[0-9]+(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?)");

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
            int detectedSegments,
            String speechQaNote
    ) {
        public AlignmentResult(List<SubtitleCueDto> cues, String method, double actualDurationSec, int detectedSegments) {
            this(cues, method, actualDurationSec, detectedSegments, "");
        }
    }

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
        if (nominalDurationSec > 0) {
            totalActualSec = Math.min(totalActualSec, nominalDurationSec + 0.5);
        }
        if (totalActualSec <= 1.0) {
            return new AlignmentResult(plannedCues, "planned-fixed", nominalDurationSec, 0);
        }

        Path analysisInput = realClipPaths.get(0);
        Path tempMergedWav = null;
        try {
            if (realClipPaths.size() == 1) {
                FfmpegVideoComposerService.ClipInput onlyClip = clips.get(0);
                if (onlyClip == null || !onlyClip.talkingScene() || !composerService.clipHasAudioStream(analysisInput)) {
                    List<SubtitleCueDto> scaledOnly = scaleCuesToDuration(plannedCues, totalActualSec);
                    return new AlignmentResult(scaledOnly, "xfade-scaled", totalActualSec, 0);
                }
            }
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
        double maxAllowed = nominalDurationSec > 0 ? nominalDurationSec + 0.5 : Double.MAX_VALUE;
        return alignCuesToSingleMedia(mediaPath, plannedCues, nominalDurationSec, maxAllowed);
    }

    /** 단일 실영상 파일 기준으로 자막 싱크를 자동 정렬하되, 엔딩카드 침범·S06 저장 한도 초과를 막기 위해 maxAllowedEndSec 이하로 상한을 제한합니다 (v2.29). */
    public AlignmentResult alignCuesToSingleMedia(
            Path mediaPath,
            List<SubtitleCueDto> plannedCues,
            int nominalDurationSec,
            double maxAllowedEndSec
    ) {
        if (plannedCues == null || plannedCues.isEmpty() || !isRealMediaFile(mediaPath)
                || !composerService.isFfmpegAvailable()) {
            return new AlignmentResult(plannedCues == null ? List.of() : plannedCues, "planned-fixed", nominalDurationSec, 0);
        }
        double totalActualSec = composerService.probeClipDurationSec(mediaPath, nominalDurationSec);
        double effectiveCap = maxAllowedEndSec > 1.0
                ? maxAllowedEndSec
                : (nominalDurationSec > 0 ? nominalDurationSec + 0.5 : totalActualSec);
        if (nominalDurationSec > 0) {
            effectiveCap = Math.min(effectiveCap, nominalDurationSec + 0.5);
        }
        totalActualSec = Math.min(totalActualSec, effectiveCap);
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
                WhisperAlignOutcome outcome = alignCuesWithWhisperText(plannedCues, whisperSegments, totalActualSec);
                String mode = aiProperties.getFfmpeg().isWhisperUseGpu() ? "whisper-gpu" : "whisper-cpu";
                log.info("Aligned {} subtitle cues via FFmpeg {} ({} segments, actual={}s, qa={})",
                        outcome.cues().size(), mode, whisperSegments.size(), round1(totalActualSec), outcome.qaNote());
                return new AlignmentResult(outcome.cues(), mode, totalActualSec, whisperSegments.size(), outcome.qaNote());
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
            // queue=10: 3초 기본 청크 대비 무음 환각([구독/좋아요]) 대폭 감소 및 처리 속도 향상 (v2.19 실측 14.45s)
            String filter = "whisper=model='" + modelEscaped + "':language=ko:queue=10:use_gpu=" + useGpu
                    + ":destination='" + destEscaped + "':format=json";
            List<String> cmd = List.of(
                    ffmpegBinary(), "-nostdin", "-hide_banner", "-y",
                    "-i", audioSource.toString(),
                    "-vn",
                    "-af", filter,
                    "-f", "null", "-"
            );
            ProcessRunResult run = runProcessCapture(cmd, 90);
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
                ffmpegBinary(), "-nostdin", "-hide_banner",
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
            cmd.add("-nostdin");
            cmd.add("-hide_banner");
            cmd.add("-y");
            for (FfmpegVideoComposerService.ClipInput clip : clips) {
                cmd.add("-i");
                cmd.add(clip.clipPath().toString());
            }
            StringBuilder fc = new StringBuilder();
            for (int i = 0; i < clips.size(); i++) {
                FfmpegVideoComposerService.ClipInput clip = clips.get(i);
                double dur = Math.max(0.5, clipDurations[i]);
                boolean useClipAudio = clip.talkingScene() && composerService.clipHasAudioStream(clip.clipPath());
                String durStr = String.format(Locale.US, "%.2f", dur);
                if (useClipAudio) {
                    fc.append("[").append(i).append(":a]aresample=16000,aformat=channel_layouts=mono")
                            .append(",apad=whole_dur=").append(durStr)
                            .append(",atrim=0:").append(durStr)
                            .append(",asetpts=PTS-STARTPTS[a").append(i).append("];");
                } else {
                    fc.append("aevalsrc=0:c=mono:s=16000:d=").append(durStr)
                            .append(",asetpts=PTS-STARTPTS[a").append(i).append("];");
                }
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
                double parsedStart = Double.parseDouble(ms.group(1));
                if (Double.isFinite(parsedStart)) {
                    currentStart = Math.max(0.0, parsedStart);
                }
                continue;
            }
            Matcher me = SILENCE_END_RE.matcher(line);
            if (me.find()) {
                double end = Double.parseDouble(me.group(1));
                double start = currentStart == null ? 0.0 : currentStart;
                if (Double.isFinite(end) && end > start) {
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

    /**
     * whisper.cpp JSON 출력(FFmpeg whisper 필터 포맷)에서 타임스탬프 세그먼트를 파싱합니다 (v2.19).
     * - FFmpeg whisper JSON은 밀리초 정수(예: start=0, end=2000)로 출력되므로 배치 전체를 검사해 ms→sec 일괄 변환합니다.
     * - 무음 구간에서 발생하는 Whisper 환각("[구독 / 좋아요]", "[음악]" 등)을 자동 제외합니다.
     */
    public List<SpeechSegment> parseWhisperJsonSegments(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<RawWhisperSeg> rawList = new ArrayList<>();
            String trimmed = json.replaceFirst("^\uFEFF+", "").trim();
            boolean parsedDocument = false;
            if (trimmed.startsWith("[") || trimmed.startsWith("{")) {
                try {
                    JsonNode root = objectMapper.readTree(trimmed);
                    if (root != null) {
                        if (root.isArray()) {
                            collectRawArray(root, rawList);
                        } else if (root.has("segments") && root.get("segments").isArray()) {
                            collectRawArray(root.get("segments"), rawList);
                        } else if (root.has("transcription") && root.get("transcription").isArray()) {
                            collectRawArray(root.get("transcription"), rawList);
                        } else {
                            collectRawSingle(root, rawList);
                        }
                        parsedDocument = true;
                    }
                } catch (Exception ignoredWholeDoc) {
                    // NDJSON(줄바꿈 구분 객체 나열) 포맷 폴백
                }
            }
            if (!parsedDocument) {
                for (String line : trimmed.split("\\R")) {
                    String l = line.trim();
                    if (l.startsWith("{") && l.endsWith("}")) {
                        try {
                            collectRawSingle(objectMapper.readTree(l), rawList);
                        } catch (Exception ignoredLine) {
                            // 단일 손상 NDJSON 행은 건너뛰고 나머지 유효 세그먼트 유지 (v2.21)
                        }
                    }
                }
            }
            if (rawList.isEmpty()) {
                return List.of();
            }
            // 배치 내 하나라도 > 120(2분) 또는 정수 밀리초 패턴(>= 1000)이면 전체를 ms→sec 정규화 (0~2000ms 누락 버그 해소)
            boolean batchInMillis = rawList.stream().anyMatch(r -> !r.alreadySec() && (r.end() >= 200.0));
            List<SpeechSegment> out = new ArrayList<>(rawList.size());
            for (RawWhisperSeg r : rawList) {
                double s = (!r.alreadySec() && batchInMillis) ? r.start() / 1000.0 : r.start();
                double e = (!r.alreadySec() && batchInMillis) ? r.end() / 1000.0 : r.end();
                if (s >= 0.0 && e > s + 0.08 && !isWhisperHallucination(r.text())) {
                    out.add(new SpeechSegment(s, e, r.text()));
                }
            }
            return out;
        } catch (Exception e) {
            log.debug("Failed to parse whisper JSON: {}", e.getMessage());
            return List.of();
        }
    }

    private record RawWhisperSeg(double start, double end, String text, boolean alreadySec) {}

    private static void collectRawArray(JsonNode arr, List<RawWhisperSeg> out) {
        if (arr == null || !arr.isArray()) {
            return;
        }
        for (JsonNode n : arr) {
            collectRawSingle(n, out);
        }
    }

    private static void collectRawSingle(JsonNode n, List<RawWhisperSeg> out) {
        if (n == null || !n.isObject()) {
            return;
        }
        String text = n.path("text").asText("").trim();
        if (n.has("start") && n.has("end")) {
            double start = n.path("start").asDouble(-1);
            double end = n.path("end").asDouble(-1);
            if (start >= 0.0 && end > start) {
                out.add(new RawWhisperSeg(start, end, text, false));
            }
        } else if (n.has("offsets")) {
            double start = n.path("offsets").path("from").asDouble(-1) / 1000.0;
            double end = n.path("offsets").path("to").asDouble(-1) / 1000.0;
            if (start >= 0.0 && end > start) {
                out.add(new RawWhisperSeg(start, end, text, true));
            }
        }
    }

    private static boolean isWhisperHallucination(String text) {
        if (text == null || text.isBlank()) {
            return true;
        }
        String t = text.trim();
        // 괄호/대괄호로만 둘러싸인 무음 환각("[구독 / 좋아요]", "[음악]", "[박수]", "(웃음)" 등) 차단
        if ((t.startsWith("[") && t.endsWith("]")) || (t.startsWith("(") && t.endsWith(")"))) {
            return true;
        }
        String compact = t.replaceAll("[\\s\\[\\]()/!?.]+", "");
        return compact.isEmpty()
                || compact.contains("구독좋아요")
                || compact.contains("구독과좋아요")
                || compact.contains("MBC뉴스")
                || compact.equals("감사합니다")
                || compact.equals("시청해주셔서감사합니다");
    }

    private record WhisperAlignOutcome(List<SubtitleCueDto> cues, String qaNote) {}

    /**
     * Whisper 한국어 인식 텍스트와 공식 대본(plannedCues)의 2음절(bigram) 유사도를 기반으로
     * 발화 시점이 3~6초 밀린 경우까지 정확히 스냅하면서, 원본 공식 대본 텍스트는 100% 보존합니다 (v2.19).
     */
    static WhisperAlignOutcome alignCuesWithWhisperText(
            List<SubtitleCueDto> plannedCues,
            List<SpeechSegment> whisperSegments,
            double totalActualSec
    ) {
        if (plannedCues == null || plannedCues.isEmpty()) {
            return new WhisperAlignOutcome(List.of(), "");
        }
        List<SubtitleCueDto> baseSnapped = snapCuesToSpeechSegments(plannedCues, whisperSegments, totalActualSec);
        List<SubtitleCueDto> out = new ArrayList<>(plannedCues.size());
        int segCursor = 0;
        int matchedCuts = 0;
        double prevEnd = 0.0;

        for (int i = 0; i < plannedCues.size(); i++) {
            SubtitleCueDto cue = plannedCues.get(i);
            SubtitleCueDto fallback = baseSnapped.get(i);
            String cueNorm = normalizeHangulForMatch(cue.text());

            int bestStartIdx = -1;
            int bestEndIdx = -1;
            double bestScore = 0.0;
            int searchLimit = Math.min(whisperSegments.size(), segCursor + 5);

            for (int a = segCursor; a < searchLimit; a++) {
                StringBuilder combined = new StringBuilder();
                for (int b = a; b < Math.min(whisperSegments.size(), a + 2); b++) {
                    if (b > a && whisperSegments.get(b).startSec() - whisperSegments.get(b - 1).endSec() > 2.2) {
                        break;
                    }
                    combined.append(whisperSegments.get(b).text());
                    double sim = bigramOverlapScore(cueNorm, normalizeHangulForMatch(combined.toString()));
                    if (sim > bestScore) {
                        bestScore = sim;
                        bestStartIdx = a;
                        bestEndIdx = b;
                    }
                }
            }

            double minSlot = adaptiveMinSlot(plannedCues.size(), totalActualSec);
            double reserveAfter = (plannedCues.size() - 1 - i) * minSlot;
            double maxEndForCue = (i == plannedCues.size() - 1)
                    ? totalActualSec
                    : Math.min(totalActualSec, Math.max(prevEnd + minSlot, totalActualSec - reserveAfter));
            double maxStartForCue = Math.max(prevEnd, maxEndForCue - minSlot);

            if (bestStartIdx >= 0 && bestScore >= 0.28) {
                matchedCuts++;
                double s = Math.max(prevEnd, whisperSegments.get(bestStartIdx).startSec() - 0.08);
                double e = Math.min(maxEndForCue, whisperSegments.get(bestEndIdx).endSec() + 0.18);
                if (e < s + 0.5) {
                    e = Math.min(maxEndForCue, s + Math.max(minSlot, 0.8));
                }
                s = round1(Math.max(prevEnd, Math.min(s, maxStartForCue)));
                e = round1(Math.min(maxEndForCue, Math.max(s + minSlot, e)));
                if (e <= s) {
                    e = round1(Math.min(totalActualSec, s + minSlot));
                }
                prevEnd = e;
                segCursor = bestEndIdx + 1;
                out.add(new SubtitleCueDto(cue.index(), s, e, cue.sceneLabel(), cue.text(), cue.speaker()));
            } else {
                double s = round1(Math.max(prevEnd, Math.min(fallback.startSec(), maxStartForCue)));
                double e = round1(Math.min(maxEndForCue, Math.max(s + minSlot, fallback.endSec())));
                if (e <= s) {
                    e = round1(Math.min(totalActualSec, s + minSlot));
                }
                prevEnd = e;
                out.add(new SubtitleCueDto(cue.index(), s, e, cue.sceneLabel(), cue.text(), cue.speaker()));
            }
        }
        List<SubtitleCueDto> safeOut = enforceMonotonicNonOverlapping(out, totalActualSec);

        // 자동 발음 검수 요약 (충남도립 교명 발음 여부 + 대사 감지 비율)
        String fullTranscript = whisperSegments.stream()
                .map(SpeechSegment::text)
                .reduce("", (a, b) -> a + " " + b);
        String transcriptCompact = normalizeHangulForMatch(fullTranscript);
        boolean mentionsSchoolInScript = plannedCues.stream().anyMatch(c -> c.text() != null && c.text().contains("충남도립"));
        boolean heardSchool = transcriptCompact.contains("충남도립") || transcriptCompact.contains("도립대");
        StringBuilder qa = new StringBuilder();
        qa.append("발화 확인 ").append(matchedCuts).append("/").append(plannedCues.size()).append("컷");
        if (mentionsSchoolInScript) {
            qa.append(heardSchool ? " · 교명 발음 정상" : " · 교명 발음 점검 권장");
        }
        if (matchedCuts < Math.max(1, plannedCues.size() / 2)) {
            qa.append(" · 미감지 구간 확인 필요");
        }
        return new WhisperAlignOutcome(safeOut, qa.toString());
    }

    private static String normalizeHangulForMatch(String s) {
        if (s == null) {
            return "";
        }
        return s.toLowerCase(Locale.ROOT).replaceAll("[^가-힣a-z0-9]", "");
    }

    private static double bigramOverlapScore(String target, String candidate) {
        if (target.length() < 2 || candidate.length() < 2) {
            return 0.0;
        }
        int hits = 0;
        int total = target.length() - 1;
        for (int i = 0; i < total; i++) {
            String bg = target.substring(i, i + 2);
            if (candidate.contains(bg)) {
                hits++;
            }
        }
        return (double) hits / total;
    }

    /** PARTIAL_REGEN(v2) 등에서 실제 합성된 영상 길이(예: 28.54s)를 넘지 않도록 자막 타임코드를 안전 보정합니다 (v2.19). */
    public List<SubtitleCueDto> clampCuesToClipsDuration(
            List<FfmpegVideoComposerService.ClipInput> clips,
            List<SubtitleCueDto> cues,
            int nominalDurationSec
    ) {
        if (cues == null || cues.isEmpty() || clips == null || clips.isEmpty()) {
            return cues == null ? List.of() : cues;
        }
        double[] clipDurations = new double[clips.size()];
        for (int i = 0; i < clips.size(); i++) {
            FfmpegVideoComposerService.ClipInput c = clips.get(i);
            clipDurations[i] = (c != null && isRealMediaFile(c.clipPath()) && composerService.isFfmpegAvailable())
                    ? composerService.probeClipDurationSec(c.clipPath(), c.durationSec())
                    : (c == null ? 5.0 : Math.max(1, c.durationSec()));
        }
        double actualSec = computeTimelineDuration(clipDurations);
        if (actualSec <= 0.5) {
            actualSec = nominalDurationSec;
        }
        double maxAllowed = nominalDurationSec > 0 ? Math.min(actualSec, nominalDurationSec + 0.5) : actualSec;
        double lastEnd = cues.get(cues.size() - 1).endSec();
        if (lastEnd <= maxAllowed + 0.15 && (nominalDurationSec <= 0 || lastEnd <= nominalDurationSec + 0.5)) {
            return cues;
        }
        return scaleCuesToDuration(cues, maxAllowed);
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

            double minSlot = adaptiveMinSlot(plannedCues.size(), totalActualSec);
            double reserveAfter = (plannedCues.size() - 1 - i) * minSlot;
            double maxEndForCue = (i == plannedCues.size() - 1)
                    ? totalActualSec
                    : Math.min(totalActualSec, Math.max(prevEnd + minSlot, totalActualSec - reserveAfter));
            double maxStartForCue = Math.max(prevEnd, maxEndForCue - minSlot);
            finalStart = round1(Math.max(prevEnd, Math.min(finalStart, maxStartForCue)));
            finalEnd = round1(Math.min(maxEndForCue, Math.max(finalStart + minSlot, finalEnd)));
            if (finalEnd <= finalStart) {
                finalEnd = round1(Math.min(totalActualSec, finalStart + minSlot));
            }
            prevEnd = finalEnd;

            aligned.add(new SubtitleCueDto(
                    cue.index(),
                    finalStart,
                    finalEnd,
                    cue.sceneLabel(),
                    cue.text(),
                    cue.speaker()
            ));
        }
        return enforceMonotonicNonOverlapping(aligned, totalActualSec);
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

    public static List<SubtitleCueDto> scaleCuesToDuration(List<SubtitleCueDto> cues, double actualDurationSec) {
        if (cues == null || cues.isEmpty() || actualDurationSec <= 0.5) {
            return cues == null ? List.of() : cues;
        }
        double plannedMax = cues.get(cues.size() - 1).endSec();
        if (plannedMax <= 0.1 || (plannedMax <= actualDurationSec && actualDurationSec - plannedMax < 0.25)) {
            return cues;
        }
        double scale = actualDurationSec / plannedMax;
        double minSlot = adaptiveMinSlot(cues.size(), actualDurationSec);
        List<SubtitleCueDto> out = new ArrayList<>(cues.size());
        double prevEnd = 0.0;
        for (int i = 0; i < cues.size(); i++) {
            SubtitleCueDto c = cues.get(i);
            double reserveAfter = (cues.size() - 1 - i) * minSlot;
            double maxEndForCue = (i == cues.size() - 1)
                    ? actualDurationSec
                    : Math.min(actualDurationSec, Math.max(prevEnd + minSlot, actualDurationSec - reserveAfter));
            double s = round1(Math.max(prevEnd, Math.min(c.startSec() * scale, Math.max(prevEnd, maxEndForCue - minSlot))));
            double e = (i == cues.size() - 1)
                    ? round1(actualDurationSec)
                    : round1(Math.min(maxEndForCue, Math.max(s + minSlot, c.endSec() * scale)));
            prevEnd = e;
            out.add(new SubtitleCueDto(c.index(), s, e, c.sceneLabel(), c.text(), c.speaker()));
        }
        return enforceMonotonicNonOverlapping(out, actualDurationSec);
    }

    private static double adaptiveMinSlot(int cueCount, double totalActualSec) {
        if (cueCount <= 0 || totalActualSec <= 0.1) {
            return 0.1;
        }
        double perCue = Math.floor((totalActualSec / cueCount) * 10.0) / 10.0;
        return Math.min(0.4, Math.max(0.1, perCue));
    }

    /**
     * 모든 자막 큐가 0.0 <= startSec < endSec <= next.startSec <= totalActualSec 를 만족하도록 최종 보정합니다 (v2.23).
     */
    static List<SubtitleCueDto> enforceMonotonicNonOverlapping(List<SubtitleCueDto> cues, double totalActualSec) {
        if (cues == null || cues.isEmpty()) {
            return List.of();
        }
        int n = cues.size();
        double limit = Math.max(round1(totalActualSec), round1(n * 0.1));
        double minSlot = adaptiveMinSlot(n, limit);
        double[] starts = new double[n];
        double[] ends = new double[n];
        double prevEnd = 0.0;
        for (int i = 0; i < n; i++) {
            SubtitleCueDto c = cues.get(i);
            double maxEnd = round1(Math.max(prevEnd + minSlot, limit - (n - 1 - i) * minSlot));
            if (maxEnd > limit) {
                maxEnd = limit;
            }
            double s = round1(Math.max(prevEnd, Math.min(c.startSec(), maxEnd - minSlot)));
            if (s < prevEnd) {
                s = prevEnd;
            }
            double e = (i == n - 1)
                    ? limit
                    : round1(Math.min(maxEnd, Math.max(s + minSlot, c.endSec())));
            if (e <= s) {
                e = round1(Math.min(limit, s + minSlot));
            }
            starts[i] = s;
            ends[i] = e;
            prevEnd = e;
        }
        // 뒤에서 앞으로 역방향 압축해 끝 구간 역전/중첩 원천 차단
        if (ends[n - 1] > limit) {
            ends[n - 1] = limit;
        }
        for (int i = n - 1; i >= 0; i--) {
            if (i < n - 1 && ends[i] > starts[i + 1]) {
                ends[i] = starts[i + 1];
            }
            if (starts[i] >= ends[i]) {
                starts[i] = round1(Math.max(0.0, ends[i] - minSlot));
            }
            if (i > 0 && starts[i] < ends[i - 1]) {
                ends[i - 1] = starts[i];
            }
        }
        // 최종 밀집 구간에서 start==end 잔여 시 균등 분배 폴백
        boolean valid = true;
        for (int i = 0; i < n; i++) {
            if (starts[i] < 0.0 || ends[i] <= starts[i] || (i > 0 && starts[i] < ends[i - 1])) {
                valid = false;
                break;
            }
        }
        List<SubtitleCueDto> result = new ArrayList<>(n);
        if (!valid) {
            double step = Math.max(0.1, limit / n);
            for (int i = 0; i < n; i++) {
                SubtitleCueDto c = cues.get(i);
                double s = round1(i * step);
                double e = (i == n - 1) ? limit : round1((i + 1) * step);
                if (e <= s) {
                    e = round1(s + 0.1);
                }
                result.add(new SubtitleCueDto(c.index(), s, e, c.sceneLabel(), c.text(), c.speaker()));
            }
            return result;
        }
        for (int i = 0; i < n; i++) {
            SubtitleCueDto c = cues.get(i);
            result.add(new SubtitleCueDto(c.index(), starts[i], ends[i], c.sceneLabel(), c.text(), c.speaker()));
        }
        return result;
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

    static String escapeFilterValue(Path path) {
        return FfmpegVideoComposerService.escapeFilterPath(path);
    }

    private record ProcessRunResult(int exitCode, String stderr) {}

    private ProcessRunResult runProcessCapture(List<String> cmd, int timeoutSec) {
        Process proc = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            proc = pb.start();
            try {
                proc.getOutputStream().close();
            } catch (Exception ignored) {
                // ignore stdin close failure
            }
            final Process startedProc = proc;
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            Thread reader = Thread.ofVirtual().start(() -> {
                try (InputStream in = startedProc.getInputStream()) {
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
                proc.waitFor(2, TimeUnit.SECONDS);
                reader.join(1000);
                return new ProcessRunResult(-1, "");
            }
            reader.join(1500);
            return new ProcessRunResult(proc.exitValue(), buf.toString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (proc != null) {
                proc.destroyForcibly();
                try {
                    proc.waitFor(2, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            return new ProcessRunResult(-1, "");
        } catch (Exception e) {
            if (proc != null) {
                proc.destroyForcibly();
                try {
                    proc.waitFor(2, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            return new ProcessRunResult(-1, "");
        }
    }
}
