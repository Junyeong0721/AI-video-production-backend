package kr.cnsu.shortsapi.ai.service;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import kr.cnsu.shortsapi.ai.config.AiPipelineProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 무료($0) FFmpeg 시각 컷 전환(Scene Cut) 감지기 (v2.1).
 *
 * <p>Kling 4.0 연속 멀티샷은 계획된 5.0초 눈금이 아니라 자연스러운 연출 타이밍(예: 4.52초, 9.84초)에
 * 장면을 전환합니다. 기존 파이프라인이 음성(Whisper)에만 의존해 자막이 다음 컷으로 1.2초 넘어가거나
 * TVCF 키네틱 타이포·Whoosh 효과음이 화면 전환보다 1초 늦게 뜨는 현상을 해소하기 위해,
 * FFmpeg {@code select='gt(scene,T)',showinfo}로 실제 시각 컷 전환 시점을 ~0.3초 만에 정밀 추출합니다.</p>
 */
@Service
public class SceneCutDetectorService {

    private static final Logger log = LoggerFactory.getLogger(SceneCutDetectorService.class);
    private static final int MAX_STDERR_BYTES = 512 * 1024;
    private static final Pattern PTS_TIME_PATTERN =
            Pattern.compile("pts_time:\\s*([0-9]+(?:\\.[0-9]+)?)");
    /** 인접한 플래시/연속 프레임 중복 감지를 하나의 컷으로 병합할 최소 간격(초) */
    private static final double MIN_CUT_SPACING_SEC = 1.2;
    /** 계획된 컷 경계(가변 3.0초 훅 포함) 주변에서 실제 시각 컷으로 스냅할 허용 반경(초) */
    private static final double SNAP_WINDOW_SEC = 2.55;

    private final AiPipelineProperties aiProperties;

    public SceneCutDetectorService(AiPipelineProperties aiProperties) {
        this.aiProperties = aiProperties;
    }

    /**
     * 실영상 파일에서 계획된 컷 수({@code expectedCutCount})에 대응하는 {@code expectedCutCount - 1}개의
     * 실제 시각 컷 전환 경계(초)를 추출합니다.
     *
     * <p>1차 엄격 임계값({@code 0.28})으로 탐색하고 부족하면 2차 완화 임계값({@code 0.18})으로 보완한 뒤,
     * 각 계획 경계({@code k * duration / expectedCutCount})에서 {@value #SNAP_WINDOW_SEC}초 이내의
     * 가장 가까운 실제 컷으로 스냅합니다. 감지 실패·스텁 파일 시 빈 리스트를 반환해 안전 폴백합니다.</p>
     */
    public List<Double> detectAlignedCutBoundaries(
            Path videoPath,
            double actualDurationSec,
            int expectedCutCount
    ) {
        if (videoPath == null || expectedCutCount <= 1 || actualDurationSec <= 2.0) {
            return List.of();
        }
        try {
            if (!Files.isRegularFile(videoPath) || Files.size(videoPath) <= 256L) {
                return List.of();
            }
        } catch (Exception ignored) {
            return List.of();
        }
        int needed = expectedCutCount - 1;
        List<Double> rawCuts = runSceneDetectPass(videoPath, 0.28, actualDurationSec);
        if (rawCuts.size() < needed) {
            List<Double> sensitiveCuts = runSceneDetectPass(videoPath, 0.18, actualDurationSec);
            if (sensitiveCuts.size() > rawCuts.size()) {
                rawCuts = sensitiveCuts;
            }
        }
        if (rawCuts.isEmpty()) {
            return List.of();
        }
        List<Double> aligned = alignRawCutsToExpectedBoundaries(rawCuts, actualDurationSec, expectedCutCount);
        log.info("Detected {} raw visual cuts -> aligned boundaries {} (dur={}s, cuts={})",
                rawCuts.size(), aligned, round2(actualDurationSec), expectedCutCount);
        return aligned;
    }

    /**
     * FFmpeg {@code showinfo} stderr 로그에서 {@code pts_time} 목록을 파싱·중복 병합합니다(단위 테스트 검증 가능).
     */
    static List<Double> parseShowinfoCutTimes(String stderr, double actualDurationSec) {
        if (stderr == null || stderr.isBlank() || actualDurationSec <= 1.5) {
            return List.of();
        }
        List<Double> found = new ArrayList<>();
        Matcher m = PTS_TIME_PATTERN.matcher(stderr);
        while (m.find()) {
            try {
                double t = Double.parseDouble(m.group(1));
                if (Double.isFinite(t) && t >= 1.0 && t <= actualDurationSec - 0.8) {
                    found.add(round2(t));
                }
            } catch (NumberFormatException ignored) {
            }
        }
        if (found.isEmpty()) {
            return List.of();
        }
        Collections.sort(found);
        List<Double> dedup = new ArrayList<>();
        for (double t : found) {
            if (dedup.isEmpty() || (t - dedup.get(dedup.size() - 1)) >= MIN_CUT_SPACING_SEC) {
                dedup.add(t);
            }
        }
        return dedup;
    }

    /**
     * 검출된 원시 시각 컷 후보들을 실제 가변 TVCF 컷 경계에 단조 증가 형태로 매핑합니다 (v3.1).
     *
     * <p><b>핵심 개선(v3.1):</b> FFmpeg가 정확히 기대 개수({@code expectedCutCount - 1})만큼 뚜렷한 시각 컷을 감지했고
     * 모든 컷이 영상 안전 구간({@code [1.2s, dur - 1.0s]}) 안에 있으면, 균등 5초 격자로 강제 덮어쓰지 않고
     * <b>실측된 가변 컷 경계(예: 3.0s, 9.08s)를 100% 신뢰</b>합니다.
     * 후보가 많거나 적을 때도 v3.0 가변 상업 리듬 기준점(3.0초 훅 등)과 확장된 2.55초 스냅 반경으로 정밀 정렬합니다.</p>
     */
    static List<Double> alignRawCutsToExpectedBoundaries(
            List<Double> rawCuts,
            double actualDurationSec,
            int expectedCutCount
    ) {
        int needed = expectedCutCount - 1;
        if (needed <= 0) {
            return List.of();
        }
        // v3.1: FFmpeg가 정확히 needed개의 뚜렷한 시각 컷을 찾았고 안전 간격을 만족하면 실측값을 그대로 채택!
        if (rawCuts != null && rawCuts.size() == needed) {
            boolean allClean = true;
            double prev = 0.0;
            for (double c : rawCuts) {
                if (!Double.isFinite(c) || c < 1.2 || c > actualDurationSec - 1.0
                        || (prev > 0.0 && (c - prev) < MIN_CUT_SPACING_SEC)) {
                    allClean = false;
                    break;
                }
                prev = c;
            }
            if (allClean) {
                return rawCuts.stream().map(SceneCutDetectorService::round2).toList();
            }
        }

        double[] anchors = resolveDynamicAnchors(actualDurationSec, expectedCutCount);
        List<Double> result = new ArrayList<>(needed);
        double minAllowed = 1.0;
        for (int k = 0; k < needed; k++) {
            double planned = anchors[k];
            double nextBound = (k + 1 < needed) ? anchors[k + 1] : actualDurationSec;
            double maxAllowed = Math.min(actualDurationSec - 0.8, nextBound - 0.4);
            Double best = null;
            double bestDist = SNAP_WINDOW_SEC + 0.001;
            if (rawCuts != null) {
                for (double cand : rawCuts) {
                    if (cand < minAllowed || cand > maxAllowed) {
                        continue;
                    }
                    double dist = Math.abs(cand - planned);
                    if (dist < bestDist) {
                        bestDist = dist;
                        best = cand;
                    }
                }
            }
            double chosen = best != null ? best : planned;
            if (chosen < minAllowed) {
                chosen = round2(minAllowed);
            }
            result.add(round2(chosen));
            minAllowed = chosen + MIN_CUT_SPACING_SEC;
        }
        return result;
    }

    /** v3.0 가변 상업 리듬 기준 컷 경계(예: 15s→[3.0, 9.0], 10s→[3.2])를 실측 길이에 비례 스케일해 반환합니다. */
    private static double[] resolveDynamicAnchors(double actualDurationSec, int expectedCutCount) {
        int needed = expectedCutCount - 1;
        double[] baseRatios = switch (expectedCutCount) {
            case 2 -> new double[] { 0.32 };
            case 3 -> new double[] { 0.20, 0.60 };
            case 4 -> new double[] { 0.15, 0.40, 0.70 };
            case 5 -> new double[] { 0.12, 0.32, 0.54, 0.78 };
            case 6 -> new double[] { 0.10, 0.267, 0.45, 0.65, 0.833 };
            default -> null;
        };
        double[] anchors = new double[needed];
        if (baseRatios != null) {
            for (int i = 0; i < needed; i++) {
                anchors[i] = round2(actualDurationSec * baseRatios[i]);
            }
        } else {
            double step = actualDurationSec / expectedCutCount;
            for (int i = 0; i < needed; i++) {
                anchors[i] = round2((i + 1) * step);
            }
        }
        return anchors;
    }

    private List<Double> runSceneDetectPass(Path videoPath, double threshold, double actualDurationSec) {
        String filter = String.format(Locale.US, "select='gt(scene,%.2f)',showinfo", threshold);
        List<String> cmd = List.of(
                ffmpegBinary(), "-nostdin", "-hide_banner",
                "-i", videoPath.toAbsolutePath().toString(),
                "-vf", filter,
                "-an", "-f", "null", "-"
        );
        String stderr = runCapture(cmd, 25);
        return parseShowinfoCutTimes(stderr, actualDurationSec);
    }

    private String ffmpegBinary() {
        String bin = (aiProperties != null && aiProperties.getFfmpeg() != null)
                ? aiProperties.getFfmpeg().getBinary() : null;
        return (bin == null || bin.isBlank()) ? "ffmpeg" : bin.trim();
    }

    private String runCapture(List<String> cmd, int timeoutSec) {
        Process proc = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            proc = pb.start();
            try {
                proc.getOutputStream().close();
            } catch (Exception ignored) {
            }
            final Process started = proc;
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            Thread reader = Thread.ofVirtual().start(() -> {
                try (InputStream in = started.getInputStream()) {
                    byte[] chunk = new byte[4096];
                    int n;
                    while ((n = in.read(chunk)) != -1) {
                        if (buf.size() < MAX_STDERR_BYTES) {
                            buf.write(chunk, 0, Math.min(n, MAX_STDERR_BYTES - buf.size()));
                        }
                    }
                } catch (Exception ignored) {
                }
            });
            boolean finished = proc.waitFor(timeoutSec, TimeUnit.SECONDS);
            if (!finished) {
                proc.descendants().forEach(ProcessHandle::destroyForcibly);
                proc.destroyForcibly();
                return "";
            }
            reader.join(1500);
            return buf.toString(StandardCharsets.UTF_8);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (proc != null) {
                proc.destroyForcibly();
            }
            return "";
        } catch (Exception e) {
            if (proc != null) {
                proc.destroyForcibly();
            }
            return "";
        }
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
