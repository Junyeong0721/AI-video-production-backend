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
    /** 계획된 컷 경계(예: 5.0초, 10.0초) 주변에서 실제 시각 컷으로 스냅할 허용 반경(초) */
    private static final double SNAP_WINDOW_SEC = 1.75;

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
     * 검출된 원시 시각 컷 후보들을 계획된 균등 경계({@code k * step})에 단조 증가 형태로 매핑합니다.
     * 해당 경계 반경 {@value #SNAP_WINDOW_SEC}초 내에 실제 컷이 없으면 계획 경계를 그대로 유지합니다.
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
        double step = actualDurationSec / expectedCutCount;
        List<Double> result = new ArrayList<>(needed);
        double minAllowed = 1.0;
        for (int k = 1; k <= needed; k++) {
            double planned = round2(k * step);
            double maxAllowed = Math.min(actualDurationSec - 0.8, (k + 0.7) * step);
            Double best = null;
            double bestDist = SNAP_WINDOW_SEC + 0.001;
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
            double chosen = best != null ? best : planned;
            if (chosen < minAllowed) {
                chosen = round2(minAllowed);
            }
            result.add(round2(chosen));
            minAllowed = chosen + MIN_CUT_SPACING_SEC;
        }
        return result;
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
