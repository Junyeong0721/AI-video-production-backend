package kr.cnsu.shortsapi.ai.service;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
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
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import kr.cnsu.shortsapi.ai.adapter.BoundedHttpReader;
import kr.cnsu.shortsapi.ai.config.AiPipelineProperties;
import kr.cnsu.shortsapi.request.dto.SubtitleCueDto;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 후반 제작 파이프라인 무료($0) 음성 기반 자막 싱크 자동 정렬 엔진 (v2.18 — GitHub 이슈 #5 대응).
 *
 * <p><b>전체 시스템 내 역할 및 연결:</b></p>
 * <ul>
 *   <li>앞단: {@link SubtitleSrtService}가 기획안에서 만든 예정 자막 큐({@code plannedCues})와
 *       실제 생성된 영상 클립(또는 검수실 {@code -raw.mp4} 클린 마스터)을 입력받습니다.</li>
 *   <li>뒷단: 실제 발화 시점에 맞춰 보정된 {@link SubtitleCueDto} 목록을 {@link FfmpegVideoComposerService}로 넘겨
 *       자막이 대사보다 먼저 뜨거나 늦게 사라지는 싱크 밀림을 해결하고, S08 진단에 활성 엔진 모드를 보고합니다.</li>
 * </ul>
 *
 * <p><b>3단계 계층 폴백 아키텍처 (외부 유료 STT 비용 $0):</b></p>
 * <ol>
 *   <li><b>Tier 1 (로컬 GPU/CPU {@code whisper.cpp}):</b> FFmpeg 9.1 내장 {@code whisper} 필터 + 로컬 ggml 모델
 *       ({@code APP_FFMPEG_WHISPER_MODEL})로 한국어 발화 구간과 인식 텍스트를 추출한 뒤, 2음절(bigram) 의미 유사도로
 *       공식 대본 큐에 정밀 매칭합니다. 동시에 "충남도립" 교명 발음 정상 여부 QA 요약을 생성합니다.</li>
 *   <li><b>Tier 2 (무설치 FFmpeg {@code silencedetect} 발화 섬 감지):</b> Whisper 모델이 없거나 실행에 실패하면
 *       BGM 믹싱 전 원본 음성 트랙에 대역 통과(220~3400Hz) + 노이즈 저감({@code afftdn}) + 침묵 감지 필터를 적용해
 *       실제 발화 섬(speech island) 구간으로 자막을 스냅합니다.</li>
 *   <li><b>Tier 3 ({@code xfade-scaled} / {@code planned-fixed}):</b> 무음 영상·스텁(&le;256B)·FFmpeg 미설치 환경에서는
 *       실측 영상 길이에 비례 스케일링하거나 원본 타임코드를 안전하게 유지합니다.</li>
 * </ol>
 *
 * <p><b>불변 보장 원칙:</b> 어떤 정렬 경로를 타더라도 공식 대본 문구({@code text} — 학교명/장학금 등 고유명사 오타 차단)와
 * 2인 대화 화자 라벨({@code speaker})은 100% 보존되며, 최종 출력은 {@code 0.0 <= start < end <= next.start <= actualDuration}
 * 단조·비겹침 조건을 항상 만족합니다.</p>
 */
@Service
public class SubtitleTimingAlignerService {

    // ==========================================================================
    // 1. 정렬 파라미터 상수·의존성 및 결과 레코드
    // ==========================================================================

    private static final Logger log = LoggerFactory.getLogger(SubtitleTimingAlignerService.class);
    /** {@link FfmpegVideoComposerService}와 동일한 컷 간 xfade/acrossfade 중첩 길이(초) */
    private static final double XFADE_SEC = 0.3;
    /** 노이즈·숨소리를 제외하고 유효 발화 섬(speech island)으로 인정할 최소 지속 시간(초) */
    private static final double MIN_SPEECH_ISLAND_SEC = 0.22;
    /** 한 문장 내부의 짧은 호흡·어절 간 쉼을 하나의 발화 덩어리로 병합할 최대 무음 간격(초) */
    private static final double MERGE_PAUSE_GAP_SEC = 0.32;
    /** 방송 자막 가독성을 위한 자막 큐 1개당 최소 권장 노출 시간(초) */
    private static final double MIN_CUE_DURATION_SEC = 1.0;
    /** 서브프로세스 stderr 캡처 최대 허용 바이트 (512KB) — OOM 방어 */
    private static final int MAX_STDERR_BYTES = 512 * 1024;
    /** FFmpeg silencedetect 로그에서 침묵 시작 시각을 추출하는 정규식 (지수 표기 포함) */
    private static final Pattern SILENCE_START_RE = Pattern.compile("silence_start:\\s*(-?[0-9]+(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?)");
    /** FFmpeg silencedetect 로그에서 침묵 종료 시각을 추출하는 정규식 */
    private static final Pattern SILENCE_END_RE = Pattern.compile("silence_end:\\s*(-?[0-9]+(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?)");
    /** 대학 고유명사 오인식을 억제하기 위한 한국어 Whisper 초기 프롬프트 힌트 */
    private static final String WHISPER_INITIAL_PROMPT =
            "충남도립대학교, 수시 1차, 정시 모집, 전액장학금, 자치행정학과, 컴퓨터공학과";
    /** 로컬/Docker GPU Whisper HTTP 추론 요청 클라이언트 (리다이렉트 차단 · SSRF 방어) */
    private static final HttpClient WHISPER_HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    /** S08 진단용 경량 Whisper 서버 헬스 프로브 클라이언트 (900ms 타임아웃) */
    private static final HttpClient WHISPER_PROBE_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(900))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    /** Whisper HTTP 헬스 프로브 결과 캐시 유지 시간 (15초, 단조 시계 나노초 기준) */
    private static final long WHISPER_PROBE_CACHE_NANOS = TimeUnit.SECONDS.toNanos(15L);
    /** Whisper HTTP /inference 응답 JSON 최대 허용 크기 (5MB) — 힙 OOM 방어 */
    private static final long MAX_WHISPER_RESPONSE_BYTES = 5L * 1024 * 1024;
    /** Whisper HTTP 헬스 프로브 응답 최대 허용 크기 (64KB) */
    private static final long MAX_WHISPER_PROBE_BYTES = 64L * 1024;
    /** Whisper HTTP 업로드 WAV 최대 허용 크기 (25MB) */
    private static final long MAX_WHISPER_WAV_BYTES = 25L * 1024 * 1024;
    /** 엄격한 IPv4 리터럴 정규식 (4개 옥텟 0~255만 허용 — 10.attacker.example 및 10진/8진/16진 IP 우회 차단) */
    private static final Pattern STRICT_IPV4_RE = Pattern.compile(
            "^(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(?:\\.(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}$");

    private record ProbeCache(String url, long checkedAtNanos, boolean ok) {}

    private final Object probeLock = new Object();
    private volatile ProbeCache whisperProbeCache = null;

    private final AiPipelineProperties aiProperties;
    private final FfmpegVideoComposerService composerService;
    private final ObjectMapper objectMapper;
    private final SceneCutDetectorService sceneCutDetectorService;

    @org.springframework.beans.factory.annotation.Autowired
    public SubtitleTimingAlignerService(
            AiPipelineProperties aiProperties,
            FfmpegVideoComposerService composerService,
            ObjectMapper objectMapper,
            SceneCutDetectorService sceneCutDetectorService
    ) {
        this.aiProperties = aiProperties;
        this.composerService = composerService;
        this.objectMapper = objectMapper;
        this.sceneCutDetectorService = sceneCutDetectorService;
    }

    /** 단위 테스트 하위 호환용 3-인자 생성자. */
    public SubtitleTimingAlignerService(
            AiPipelineProperties aiProperties,
            FfmpegVideoComposerService composerService,
            ObjectMapper objectMapper
    ) {
        this(aiProperties, composerService, objectMapper, new SceneCutDetectorService(aiProperties));
    }

    /** Whisper 또는 silencedetect가 오디오에서 검출한 단일 발화 구간 (Tier 2에서는 {@code text}가 빈 문자열). */
    public record SpeechSegment(double startSec, double endSec, String text) {}

    /**
     * Post-Kling 자동 음성·발음·컷 싱크 품질 진단 리포트 (v2.1 · $0 RTX 4090 Whisper/scdet).
     *
     * <p>기존 단순 문자열({@code speechQaNote}) 대신 검수실 경고 배너와 DB {@code speech_qa_json}에
     * 그대로 영속화할 수 있는 구조화 진단 정보를 제공합니다.</p>
     */
    public record SpeechQaReport(
            String severity,
            String method,
            int matchedCuts,
            int totalCuts,
            int coveragePct,
            boolean schoolNameExpected,
            boolean schoolNameHeard,
            List<Integer> affectedCuts,
            List<Double> visualCutBoundaries,
            List<String> warnings,
            String transcript
    ) {
        public static SpeechQaReport empty(String method, int totalCuts) {
            return new SpeechQaReport(
                    "OK", method == null ? "planned-fixed" : method,
                    0, Math.max(0, totalCuts), 0,
                    false, true, List.of(), List.of(), List.of(), "");
        }
    }

    /**
     * 자막 싱크 자동 정렬 실행 결과.
     *
     * @param cues              보정 완료된 자막 큐 목록 (원본 {@code text}·{@code speaker} 보존)
     * @param method            실제 적용된 엔진 식별자 ({@code whisper-gpu}, {@code whisper-cpu}, {@code ffmpeg-silencedetect}, {@code xfade-scaled}, {@code planned-fixed})
     * @param actualDurationSec 실측·상한 보정된 전체 타임라인 길이(초)
     * @param detectedSegments  오디오에서 검출된 발화 세그먼트(또는 발화 섬) 개수
     * @param speechQaNote      Whisper 사용 시 자동 생성되는 발화 확인률 및 교명 발음 점검 요약
     * @param speechQa          검수실 자동 경고·DB 저장용 구조화 음성/발음/시각컷 진단 리포트 (v2.1)
     */
    public record AlignmentResult(
            List<SubtitleCueDto> cues,
            String method,
            double actualDurationSec,
            int detectedSegments,
            String speechQaNote,
            SpeechQaReport speechQa
    ) {
        public AlignmentResult(List<SubtitleCueDto> cues, String method, double actualDurationSec, int detectedSegments) {
            this(cues, method, actualDurationSec, detectedSegments, "", SpeechQaReport.empty(method, cues == null ? 0 : cues.size()));
        }

        public AlignmentResult(List<SubtitleCueDto> cues, String method, double actualDurationSec, int detectedSegments, String speechQaNote) {
            this(cues, method, actualDurationSec, detectedSegments, speechQaNote, SpeechQaReport.empty(method, cues == null ? 0 : cues.size()));
        }
    }

    // ==========================================================================
    // 2. 로컬 Whisper 모델 준비 확인 및 활성 정렬 모드 진단
    // ==========================================================================

    /** 로컬/Docker GPU Whisper HTTP 서버 또는 로컬 ggml 모델 파일 중 하나 이상이 준비되었는지 확인합니다. */
    public boolean isWhisperModelReady() {
        return isWhisperApiReady() || isLocalWhisperModelFileReady();
    }

    /** 설정된 {@code APP_FFMPEG_WHISPER_MODEL} 경로에 1KB 초과의 실제 ggml 모델 파일이 존재하는지 확인합니다. */
    private boolean isLocalWhisperModelFileReady() {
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

    /**
     * 설정된 {@code APP_WHISPER_API_URL}이 내부 신뢰 호스트(루프백·Docker 서비스명·사설망)이며
     * 실제 HTTP 헬스 체크({@code /health} 또는 {@code /})에 응답하는지 단조 시계 15초 원자 캐시로 확인합니다.
     */
    public boolean isWhisperApiReady() {
        URI apiUri = resolveSafeWhisperApiUri();
        if (apiUri == null) {
            return false;
        }
        String key = apiUri.toString();
        long nowNanos = System.nanoTime();
        ProbeCache cached = whisperProbeCache;
        if (cached != null && key.equals(cached.url()) && (nowNanos - cached.checkedAtNanos()) < WHISPER_PROBE_CACHE_NANOS) {
            return cached.ok();
        }
        synchronized (probeLock) {
            cached = whisperProbeCache;
            nowNanos = System.nanoTime();
            if (cached != null && key.equals(cached.url()) && (nowNanos - cached.checkedAtNanos()) < WHISPER_PROBE_CACHE_NANOS) {
                return cached.ok();
            }
            boolean ok = probeWhisperServer(apiUri);
            whisperProbeCache = new ProbeCache(key, System.nanoTime(), ok);
            return ok;
        }
    }

    /**
     * SSRF 방어: Whisper HTTP 엔드포인트는 userinfo/fragment 없는 루프백·단일 라벨 Docker 서비스명·
     * 엄격 RFC1918 사설 IPv4·{@code host.docker.internal}만 허용하고, 실제 DNS 해석 IP 전원이
     * 루프백 또는 사설망(RFC1918/IPv6 ULA)인지 검증해 링크로컬(169.254.169.254)·공인망 SSRF를 차단합니다.
     */
    private URI resolveSafeWhisperApiUri() {
        String raw = aiProperties.getFfmpeg() == null ? null : aiProperties.getFfmpeg().getWhisperApiUrl();
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            URI uri = URI.create(raw.trim());
            if (uri.getRawUserInfo() != null || uri.getRawFragment() != null) {
                log.warn("Rejected APP_WHISPER_API_URL containing userinfo or fragment");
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
            if (!isAllowedInternalWhisperHostSyntax(host)) {
                log.warn("Rejected non-internal APP_WHISPER_API_URL host syntax: {}", host);
                return null;
            }
            if (!allResolvedAddressesInternal(host)) {
                log.warn("Rejected APP_WHISPER_API_URL resolving to non-internal IP: {}", host);
                return null;
            }
            return uri;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static boolean isAllowedInternalWhisperHostSyntax(String host) {
        String bare = (host.startsWith("[") && host.endsWith("]")) ? host.substring(1, host.length() - 1) : host;
        if ("127.0.0.1".equals(bare) || "localhost".equals(bare) || "::1".equals(bare)
                || "host.docker.internal".equals(bare)) {
            return true;
        }
        // Docker Compose 내부 서비스명: 영문자로 시작하는 점 없는 단일 라벨만 허용 (10진/8진/16진 숫자 IP 리터럴 원천 차단)
        if (!bare.contains(".") && !bare.contains(":") && bare.matches("^[a-z][a-z0-9-]{0,62}$")) {
            return true;
        }
        // 엄격한 4-옥텟 RFC1918 IPv4 리터럴만 허용 (10.attacker.example, 172.16.999.999 등 차단)
        if (STRICT_IPV4_RE.matcher(bare).matches()) {
            String[] parts = bare.split("\\.");
            int a = Integer.parseInt(parts[0]);
            int b = Integer.parseInt(parts[1]);
            return a == 10 || (a == 192 && b == 168) || (a == 172 && b >= 16 && b <= 31);
        }
        return false;
    }

    private static boolean allResolvedAddressesInternal(String host) {
        String bare = (host.startsWith("[") && host.endsWith("]")) ? host.substring(1, host.length() - 1) : host;
        try {
            InetAddress[] addrs = InetAddress.getAllByName(bare);
            if (addrs == null || addrs.length == 0) {
                return false;
            }
            for (InetAddress addr : addrs) {
                if (!isStrictlyPrivateOrLoopback(addr)) {
                    return false;
                }
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** 루프백·RFC1918·IPv6 ULA만 허용하고 링크로컬(169.254.x.x/fe80::)·0.0.0.0·멀티캐스트·CGNAT·공인 IP를 모두 차단합니다. */
    private static boolean isStrictlyPrivateOrLoopback(InetAddress addr) {
        if (addr == null || addr.isAnyLocalAddress() || addr.isLinkLocalAddress() || addr.isMulticastAddress()) {
            return false;
        }
        if (addr.isLoopbackAddress()) {
            return true;
        }
        byte[] bytes = addr.getAddress();
        if (addr instanceof Inet6Address && bytes.length == 16) {
            // IPv4-mapped IPv6 (::ffff:a.b.c.d) 언래핑 검증
            boolean v4Mapped = true;
            for (int i = 0; i < 10; i++) {
                if (bytes[i] != 0) {
                    v4Mapped = false;
                    break;
                }
            }
            if (v4Mapped && bytes[10] == (byte) 0xFF && bytes[11] == (byte) 0xFF) {
                return isPrivateOrLoopbackV4(bytes[12] & 0xFF, bytes[13] & 0xFF);
            }
            // IPv6 ULA (fc00::/7)
            return (bytes[0] & 0xFE) == 0xFC;
        }
        if (addr instanceof Inet4Address && bytes.length == 4) {
            return isPrivateOrLoopbackV4(bytes[0] & 0xFF, bytes[1] & 0xFF);
        }
        return false;
    }

    private static boolean isPrivateOrLoopbackV4(int a, int b) {
        if (a == 127) {
            return true;
        }
        if (a == 10) {
            return true;
        }
        if (a == 192 && b == 168) {
            return true;
        }
        return a == 172 && b >= 16 && b <= 31;
    }

    private static boolean probeWhisperServer(URI apiUri) {
        try {
            URI origin = new URI(apiUri.getScheme(), null, apiUri.getHost(), apiUri.getPort(), null, null, null);
            for (String path : List.of("/health", "/")) {
                HttpRequest req = HttpRequest.newBuilder(origin.resolve(path))
                        .timeout(Duration.ofMillis(900))
                        .GET()
                        .build();
                BoundedHttpReader.BoundedResponse resp =
                        BoundedHttpReader.sendBytes(WHISPER_PROBE_CLIENT, req, MAX_WHISPER_PROBE_BYTES);
                int status = resp.statusCode();
                if (status >= 200 && status < 300) {
                    return true;
                }
            }
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception ignored) {
            return false;
        }
    }

    /** S08 시스템 진단 화면용: 현재 서버 설정과 모델 유무에 따라 작동할 최우선 정렬 모드를 문자열로 반환합니다. */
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

    // ==========================================================================
    // 3. 자막 정렬 공개 엔트리포인트 및 Tier 1 → Tier 2 → Tier 3 계층 분기
    // ==========================================================================

    /**
     * BGM 믹싱 전의 실제 영상 클립(들)에서 순수 음성 구간을 분석해 {@code plannedCues}의 타임코드를 정렬합니다.
     *
     * <p>멀티클립인 경우 {@link #extractMergedVoiceWav}로 0.3초 {@code acrossfade}가 반영된 임시 16kHz 모노 WAV를 먼저 추출해
     * 최종 합성본과 정확히 같은 타임라인에서 발화를 분석합니다. 원본 대본 {@code text}와 {@code speaker}는 변경하지 않습니다.</p>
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
            // v2.1: 단일 연속 멀티샷 클립은 FFmpeg 시각 컷 감지(scdet)로 실제 화면 전환 시각을 추출해 자막이 다음 컷으로 넘어가는 누수를 차단
            List<Double> visualCuts = List.of();
            if (realClipPaths.size() == 1 && plannedCues.size() > 1 && sceneCutDetectorService != null) {
                visualCuts = sceneCutDetectorService.detectAlignedCutBoundaries(
                        realClipPaths.get(0), totalActualSec, plannedCues.size());
            } else if (realClipPaths.size() == plannedCues.size() && realClipPaths.size() > 1) {
                List<Double> multiBounds = new ArrayList<>();
                double cursor = clipDurations[0];
                for (int i = 1; i < clipDurations.length; i++) {
                    multiBounds.add(round1(Math.max(0.5, cursor - XFADE_SEC * 0.5)));
                    cursor += Math.max(0.5, clipDurations[i] - XFADE_SEC);
                }
                visualCuts = multiBounds;
            }

            if (realClipPaths.size() == 1) {
                FfmpegVideoComposerService.ClipInput onlyClip = clips.get(0);
                if (onlyClip == null || !onlyClip.talkingScene() || !composerService.clipHasAudioStream(analysisInput)) {
                    List<SubtitleCueDto> scaledOnly = clampCuesToVisualBoundaries(
                            scaleCuesToDuration(plannedCues, totalActualSec), visualCuts, totalActualSec);
                    return new AlignmentResult(scaledOnly, "xfade-scaled", totalActualSec, 0,
                            "", SpeechQaReport.empty("xfade-scaled", scaledOnly.size()));
                }
            }
            if (realClipPaths.size() > 1) {
                tempMergedWav = extractMergedVoiceWav(clips, clipDurations);
                if (tempMergedWav == null) {
                    List<SubtitleCueDto> scaledOnly = clampCuesToVisualBoundaries(
                            scaleCuesToDuration(plannedCues, totalActualSec), visualCuts, totalActualSec);
                    return new AlignmentResult(scaledOnly, "xfade-scaled", totalActualSec, 0,
                            "", SpeechQaReport.empty("xfade-scaled", scaledOnly.size()));
                }
                analysisInput = tempMergedWav;
            }
            return alignAgainstAudioSource(analysisInput, plannedCues, totalActualSec, visualCuts);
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
        List<Double> visualCuts = (plannedCues.size() > 1 && sceneCutDetectorService != null)
                ? sceneCutDetectorService.detectAlignedCutBoundaries(mediaPath, totalActualSec, plannedCues.size())
                : List.of();
        return alignAgainstAudioSource(mediaPath, plannedCues, totalActualSec, visualCuts);
    }

    /**
     * 단일 오디오/비디오 파일에 대해 Tier 1(Whisper) → Tier 2(silencedetect) → Tier 3(비례 스케일링) 순서로
     * 자막 타임코드 정렬을 시도하고, 시각 컷 경계 클램핑과 구조화 음성 QA 리포트를 함께 반환합니다.
     */
    private AlignmentResult alignAgainstAudioSource(
            Path audioSource,
            List<SubtitleCueDto> plannedCues,
            double totalActualSec,
            List<Double> visualCuts
    ) {
        // Tier 1a: 로컬/Docker GPU whisper-server HTTP API (APP_WHISPER_API_URL 설정·응답 시, Linux Docker 4090 권장)
        if (isWhisperApiReady()) {
            List<SpeechSegment> apiSegments = runWhisperHttpApi(audioSource, totalActualSec, plannedCues.size());
            if (!apiSegments.isEmpty()) {
                String mode = aiProperties.getFfmpeg().isWhisperUseGpu() ? "whisper-gpu" : "whisper-cpu";
                WhisperAlignOutcome outcome = alignCuesWithWhisperText(plannedCues, apiSegments, totalActualSec, visualCuts, mode);
                log.info("Aligned {} subtitle cues via Whisper HTTP API {} ({} segments, actual={}s, visualCuts={}, qa={})",
                        outcome.cues().size(), mode, apiSegments.size(), round1(totalActualSec), visualCuts, outcome.qaNote());
                return new AlignmentResult(outcome.cues(), mode, totalActualSec, apiSegments.size(), outcome.qaNote(), outcome.qaReport());
            }
        }

        // Tier 1b: 로컬 GPU/CPU FFmpeg 9.1 내장 whisper.cpp 필터 (로컬 ggml 모델 파일 존재 시)
        if (isLocalWhisperModelFileReady()) {
            List<SpeechSegment> whisperSegments = runFfmpegWhisperFilter(audioSource);
            if (!whisperSegments.isEmpty()) {
                String mode = aiProperties.getFfmpeg().isWhisperUseGpu() ? "whisper-gpu" : "whisper-cpu";
                WhisperAlignOutcome outcome = alignCuesWithWhisperText(plannedCues, whisperSegments, totalActualSec, visualCuts, mode);
                log.info("Aligned {} subtitle cues via FFmpeg {} ({} segments, actual={}s, visualCuts={}, qa={})",
                        outcome.cues().size(), mode, whisperSegments.size(), round1(totalActualSec), visualCuts, outcome.qaNote());
                return new AlignmentResult(outcome.cues(), mode, totalActualSec, whisperSegments.size(), outcome.qaNote(), outcome.qaReport());
            }
        }

        // Tier 2: 무설치 FFmpeg 음성 대역 감지(silencedetect) + 시각 컷 경계 클램핑
        List<SpeechSegment> islands = detectVoiceSpeechIslands(audioSource, totalActualSec);
        if (!islands.isEmpty()) {
            List<SubtitleCueDto> aligned = clampCuesToVisualBoundaries(
                    snapCuesToSpeechSegments(plannedCues, islands, totalActualSec), visualCuts, totalActualSec);
            log.info("Aligned {} subtitle cues via FFmpeg voice silencedetect ({} speech islands, actual={}s)",
                    aligned.size(), islands.size(), round1(totalActualSec));
            return new AlignmentResult(aligned, "ffmpeg-silencedetect", totalActualSec, islands.size(),
                    "", new SpeechQaReport("OK", "ffmpeg-silencedetect", aligned.size(), aligned.size(), 100,
                            false, true, List.of(), visualCuts, List.of(), ""));
        }

        List<SubtitleCueDto> scaled = clampCuesToVisualBoundaries(
                scaleCuesToDuration(plannedCues, totalActualSec), visualCuts, totalActualSec);
        return new AlignmentResult(scaled, "xfade-scaled", totalActualSec, 0,
                "", new SpeechQaReport("WARN", "xfade-scaled", 0, scaled.size(), 0,
                        false, true, List.of(), visualCuts,
                        List.of("오디오 발화 구간을 감지하지 못했습니다. 영상 음성이 무음인지 확인해 주세요."), ""));
    }

    // ==========================================================================
    // 4. Tier 1(whisper.cpp) · Tier 2(silencedetect) FFmpeg 실행 및 음성 병합
    // ==========================================================================

    /**
     * Tier 1a: 로컬/Docker GPU {@code whisper-server}(또는 OpenAI 호환 {@code /v1/audio/transcriptions})에
     * 16kHz 모노 PCM WAV를 multipart 업로드하여 한국어 발화 세그먼트 JSON을 추출합니다.
     *
     * <p>FFmpeg 버전(4.4.2 포함)과 무관하게 동작하며, 학교 서버 RTX 4090 GPU 컨테이너에서 30초 오디오를
     * 약 1초 내외($0)로 정밀 분석합니다. 실패 시 빈 리스트를 반환해 Tier 1b/Tier 2로 자동 폴백합니다.</p>
     */
    private List<SpeechSegment> runWhisperHttpApi(Path audioSource, double expectedDurationSec, int expectedCueCount) {
        URI apiUri = resolveSafeWhisperApiUri();
        if (apiUri == null || audioSource == null || !Files.isRegularFile(audioSource)) {
            return List.of();
        }
        Path tempWav = null;
        try {
            Path wavToSend = audioSource;
            String fileName = audioSource.getFileName() == null ? "" : audioSource.getFileName().toString().toLowerCase(Locale.ROOT);
            if (!fileName.endsWith(".wav")) {
                tempWav = Files.createTempFile("cnsu-whisper-in-", ".wav");
                // Kling 원본 클립은 컷 간 음량 편차로 후반부 발화가 낮아 whisper.cpp가 조기 종료할 수 있으므로
                // 16kHz 모노 추출 시 EBU R128 loudnorm(-16 LUFS)으로 음성을 균일 정규화해 전 컷 인식률을 극대화합니다 (v2.2.3).
                List<String> wavCmd = List.of(
                        ffmpegBinary(), "-nostdin", "-hide_banner", "-y",
                        "-i", audioSource.toString(),
                        "-vn", "-af", "loudnorm=I=-16:TP=-1.5:LRA=11",
                        "-ar", "16000", "-ac", "1", "-c:a", "pcm_s16le",
                        tempWav.toString()
                );
                ProcessRunResult res = runProcessCapture(wavCmd, 25);
                if (res.exitCode() != 0 || !Files.isRegularFile(tempWav) || Files.size(tempWav) <= 44L) {
                    log.debug("Failed to extract 16kHz WAV for Whisper HTTP API (exit={})", res.exitCode());
                    return List.of();
                }
                wavToSend = tempWav;
            }

            long wavSize = Files.size(wavToSend);
            if (wavSize <= 44L || wavSize > MAX_WHISPER_WAV_BYTES) {
                log.warn("Whisper input WAV size out of bounds ({}B), falling back", wavSize);
                return List.of();
            }
            byte[] wavBytes = Files.readAllBytes(wavToSend);
            List<SpeechSegment> withPrompt = callWhisperInference(apiUri, wavBytes, true);
            double maxEnd = withPrompt.stream().mapToDouble(SpeechSegment::endSec).max().orElse(0.0);
            boolean tailTruncated = expectedDurationSec >= 6.0 && maxEnd < expectedDurationSec - 2.8;
            boolean underSegmented = expectedCueCount > 1 && withPrompt.size() < expectedCueCount;
            // whisper.cpp는 긴 initial prompt 지정 시 첫 컷 경계에서 조기 종료(<|endoftext|>)할 수 있으므로
            // 후반부 미탐지 의심 시 프롬프트 없는 무편향 재추론(RTX 4090 ~0.15초)으로 누락 세그먼트를 자동 병합합니다 (v2.2.2).
            if (withPrompt.isEmpty() || tailTruncated || underSegmented) {
                List<SpeechSegment> plain = callWhisperInference(apiUri, wavBytes, false);
                if (!plain.isEmpty()) {
                    if (withPrompt.isEmpty()) {
                        return plain;
                    }
                    double plainMaxEnd = plain.stream().mapToDouble(SpeechSegment::endSec).max().orElse(0.0);
                    if (plainMaxEnd > maxEnd + 1.2 || plain.size() > withPrompt.size()) {
                        List<SpeechSegment> merged = new ArrayList<>(withPrompt);
                        for (SpeechSegment seg : plain) {
                            if (seg.startSec() >= maxEnd - 0.15) {
                                merged.add(seg);
                            }
                        }
                        log.info("Whisper prompt-free tail recovery merged {} -> {} segments (maxEnd {}s -> {}s)",
                                withPrompt.size(), merged.size(), round1(maxEnd), round1(plainMaxEnd));
                        return merged;
                    }
                }
            }
            return withPrompt;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return List.of();
        } catch (Exception e) {
            log.warn("Whisper HTTP API failed, falling back to next tier: {}", e.getMessage());
            return List.of();
        } finally {
            if (tempWav != null) {
                try {
                    Files.deleteIfExists(tempWav);
                } catch (Exception ignored) {
                    // ignore temp cleanup failure
                }
            }
        }
    }

    private List<SpeechSegment> callWhisperInference(URI apiUri, byte[] wavBytes, boolean includePrompt)
            throws java.io.IOException, InterruptedException {
        String boundary = "----CnsuWhisper" + UUID.randomUUID().toString().replace("-", "");
        ByteArrayOutputStream body = new ByteArrayOutputStream(wavBytes.length + 1024);
        appendMultipartText(body, boundary, "response_format", "verbose_json");
        appendMultipartText(body, boundary, "timestamp_granularities[]", "word");
        appendMultipartText(body, boundary, "timestamp_granularities[]", "segment");
        appendMultipartText(body, boundary, "language", "ko");
        appendMultipartText(body, boundary, "temperature", "0.0");
        if (includePrompt) {
            appendMultipartText(body, boundary, "prompt", WHISPER_INITIAL_PROMPT);
        }
        body.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
        body.write("Content-Disposition: form-data; name=\"file\"; filename=\"audio.wav\"\r\n".getBytes(StandardCharsets.UTF_8));
        body.write("Content-Type: audio/wav\r\n\r\n".getBytes(StandardCharsets.UTF_8));
        body.write(wavBytes);
        body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

        HttpRequest req = HttpRequest.newBuilder(apiUri)
                .timeout(Duration.ofSeconds(45))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()))
                .build();
        BoundedHttpReader.BoundedResponse resp =
                BoundedHttpReader.sendBytes(WHISPER_HTTP_CLIENT, req, MAX_WHISPER_RESPONSE_BYTES);
        String respBody = resp.bodyAsString();
        if (resp.statusCode() < 200 || resp.statusCode() >= 300 || respBody.isBlank()) {
            log.warn("Whisper HTTP API returned status={}, falling back to next tier", resp.statusCode());
            return List.of();
        }
        return parseWhisperJsonSegments(respBody);
    }

    private static void appendMultipartText(ByteArrayOutputStream out, String boundary, String name, String value)
            throws java.io.IOException {
        out.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
        out.write(("Content-Disposition: form-data; name=\"" + name + "\"\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.write((value + "\r\n").getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Tier 1b: FFmpeg 9.1 내장 {@code whisper} 오디오 필터(whisper.cpp 백엔드)를 실행해 한국어 발화 세그먼트 JSON을 추출합니다.
     *
     * <p>{@code queue=10}(10초 버퍼링) 옵션을 지정해 기본 3초 청크에서 잦은 무음 구간 환각("[구독/좋아요]")을 억제하고
     * GPU/CPU 추론 효율을 높였습니다. 실패하거나 출력이 비면 빈 리스트를 반환해 자연스럽게 Tier 2로 폴백합니다.</p>
     */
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

    /**
     * Tier 2: 별도 AI 모델 없이 FFmpeg 내장 오디오 필터만으로 실제 사람 목소리 발화 구간(발화 섬)을 탐지합니다.
     *
     * <p>사람 음성 대역({@code highpass=220Hz, lowpass=3400Hz})만 통과시켜 저음 웅웅거림·고음 배경음을 제거하고,
     * FFT 노이즈 저감({@code afftdn=nf=-25}) 후 -25dB 미만 0.22초 이상 침묵을 검출해 반전합니다.</p>
     */
    private List<SpeechSegment> detectVoiceSpeechIslands(Path audioSource, double totalActualSec) {
        List<String> cmd = List.of(
                ffmpegBinary(), "-nostdin", "-hide_banner",
                "-i", audioSource.toString(),
                "-af", "highpass=f=220,lowpass=f=3400,afftdn=nf=-25,silencedetect=noise=-25dB:d=0.22",
                "-f", "null", "-"
        );
        ProcessRunResult run = runProcessCapture(cmd, 25);
        List<SpeechSegment> islands = (run.stderr() == null || run.stderr().isBlank())
                ? List.of()
                : parseSilenceOutputToSpeechIslands(run.stderr(), totalActualSec);
        // v1.0: Kling 네이티브 BGM이 연속 깔린 오디오에서 -25dB로는 침묵이 검출되지 않거나
        // 단일 거대 구간(전체 길이의 85% 이상)으로 뭉개질 때 -19dB 음성 대역 적응 2차 패스 수행
        boolean needsAdaptivePass = islands.isEmpty()
                || (totalActualSec >= 8.0 && islands.size() == 1
                        && (islands.get(0).endSec() - islands.get(0).startSec()) >= totalActualSec * 0.85);
        if (needsAdaptivePass) {
            List<String> adaptiveCmd = List.of(
                    ffmpegBinary(), "-nostdin", "-hide_banner",
                    "-i", audioSource.toString(),
                    "-af", "highpass=f=260,lowpass=f=3000,afftdn=nf=-20,silencedetect=noise=-19dB:d=0.22",
                    "-f", "null", "-"
            );
            ProcessRunResult adaptiveRun = runProcessCapture(adaptiveCmd, 25);
            if (adaptiveRun.stderr() != null && !adaptiveRun.stderr().isBlank()) {
                List<SpeechSegment> adaptiveIslands = parseSilenceOutputToSpeechIslands(adaptiveRun.stderr(), totalActualSec);
                if (adaptiveIslands.size() > islands.size()) {
                    return adaptiveIslands;
                }
            }
        }
        return islands;
    }

    /**
     * 멀티클립(2컷 이상)의 대사 오디오만 16kHz 모노 PCM WAV로 병합 추출합니다.
     *
     * <p>Whisper 권장 샘플레이트(16kHz mono)에 맞추면서도, {@link FfmpegVideoComposerService}와 똑같이
     * {@code apad/atrim/asetpts} 길이 보정과 0.3초 {@code acrossfade}를 적용해 분석용 WAV와 최종 합성 영상 사이의
     * 타임코드 드리프트를 0에 가깝게 맞춥니다. 비발화 씬({@code !talkingScene})은 무음({@code aevalsrc})으로 채웁니다.</p>
     */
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

    // ==========================================================================
    // 5. 침묵 구간 반전(발화 섬 추출) 및 Whisper JSON/NDJSON 파싱·환각 필터링
    // ==========================================================================

    /**
     * FFmpeg {@code silencedetect} stderr 로그에서 침묵 구간을 파싱한 뒤 여집합(반전)으로 실제 발화 섬 목록을 구합니다.
     * <p>0.22초 미만 극단적 잡음 피크는 버리고, 인접한 발화 섬 간 간격이 0.32초 이하이면 문장 내 숨 고르기로 보고 병합합니다.</p>
     */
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
                        } else if (root.has("words") && root.get("words").isArray() && !root.get("words").isEmpty()) {
                            // 단어 단위 타임스탬프(timestamp_granularities[]=word)가 있으면 0.45초 이상 쉼을 기준으로 자연 발화 구절로 재그룹화
                            collectWordLevelGroups(root.get("words"), rawList);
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
                    // whisper.cpp가 대화형 2개 발화를 "- 발화1 - 발화2" 단일 세그먼트로 묶는 경우 비례 분할해 전 컷 매칭 정확도 확보 (v2.3.2)
                    String cleanedSeg = r.text().trim().replaceFirst("^[-–—]\\s+", "");
                    String[] parts = cleanedSeg.split("\\s+[-–—]\\s+");
                    if (parts.length > 1 && (e - s) >= 1.2) {
                        int totalChars = 0;
                        for (String p : parts) {
                            totalChars += Math.max(1, p.trim().length());
                        }
                        double cursor = s;
                        for (int k = 0; k < parts.length; k++) {
                            String pt = parts[k].trim();
                            double slice = (k == parts.length - 1)
                                    ? Math.max(0.1, e - cursor)
                                    : Math.max(0.1, (e - s) * (Math.max(1, pt.length()) / (double) totalChars));
                            double segEnd = Math.min(e, cursor + slice);
                            if (!pt.isEmpty() && !isWhisperHallucination(pt) && segEnd > cursor + 0.08) {
                                out.add(new SpeechSegment(cursor, segEnd, pt));
                            }
                            cursor = segEnd;
                        }
                    } else {
                        out.add(new SpeechSegment(s, e, cleanedSeg));
                    }
                }
            }
            return out;
        } catch (Exception e) {
            log.debug("Failed to parse whisper JSON: {}", e.getMessage());
            return List.of();
        }
    }

    /** JSON 파싱 직후 단위(ms vs sec) 판별 전 원시 세그먼트 컨테이너 ({@code alreadySec=true}는 offsets.from/to에서 이미 초 변환됨). */
    private record RawWhisperSeg(double start, double end, String text, boolean alreadySec) {}

    /**
     * Whisper 단어 단위 배열({@code words[{word,start,end}]})을 0.40초 이상 호흡 간격 또는 구두점 기준으로
     * 초정밀 발화 세그먼트(오차 ±50ms 이내)로 묶어 반환합니다.
     */
    private static void collectWordLevelGroups(JsonNode wordsArr, List<RawWhisperSeg> out) {
        if (wordsArr == null || !wordsArr.isArray()) {
            return;
        }
        StringBuilder curText = new StringBuilder();
        double groupStart = -1.0;
        double groupEnd = -1.0;
        for (JsonNode w : wordsArr) {
            if (w == null || !w.isObject()) {
                continue;
            }
            String token = w.has("word") ? w.path("word").asText("").trim() : w.path("text").asText("").trim();
            double ws = w.path("start").asDouble(-1.0);
            double we = w.path("end").asDouble(-1.0);
            if (token.isEmpty() || ws < 0.0 || we <= ws) {
                continue;
            }
            boolean splitHere = groupStart >= 0.0
                    && ((ws - groupEnd) >= 0.40
                        || (curText.length() >= 18 && (curText.toString().endsWith(".")
                            || curText.toString().endsWith("!") || curText.toString().endsWith("?"))));
            if (splitHere) {
                out.add(new RawWhisperSeg(groupStart, groupEnd, curText.toString().trim(), true));
                curText.setLength(0);
                groupStart = -1.0;
            }
            if (groupStart < 0.0) {
                groupStart = ws;
            }
            if (!curText.isEmpty()) {
                curText.append(' ');
            }
            curText.append(token);
            groupEnd = Math.max(groupEnd, we);
        }
        if (groupStart >= 0.0 && groupEnd > groupStart && !curText.isEmpty()) {
            out.add(new RawWhisperSeg(groupStart, groupEnd, curText.toString().trim(), true));
        }
    }

    private static void collectRawArray(JsonNode arr, List<RawWhisperSeg> out) {
        if (arr == null || !arr.isArray()) {
            return;
        }
        for (JsonNode n : arr) {
            collectRawSingle(n, out);
        }
    }

    /** 단일 JSON 객체에서 FFmpeg whisper 포맷({@code start/end}) 또는 whisper.cpp CLI 포맷({@code offsets.from/to})을 추출합니다. */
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

    /**
     * Whisper가 무음·BGM 구간에서 자주 만들어 내는 대표적인 한국어 유튜브 학습 데이터 환각(hallucination) 문구를 필터링합니다.
     * <p>괄호 표기({@code [음악]}, {@code (웃음)}) 및 "구독 좋아요", "MBC 뉴스", 단독 "감사합니다" 등을 제외합니다.</p>
     */
    private static boolean isWhisperHallucination(String text) {
        if (text == null || text.isBlank()) {
            return true;
        }
        String t = text.trim();
        // 괄호/대괄호로만 둘러싸인 무음 환각("[구독 / 좋아요]", "[음악]", "[박수]", "(웃음)" 등) 차단
        if ((t.startsWith("[") && t.endsWith("]")) || (t.startsWith("(") && t.endsWith(")"))) {
            return true;
        }
        // 음표 기호만으로 이루어진 BGM 구간 환각("♪", "♫ ♬", "♪ 음악 ♪") 차단 (v1.0)
        String compact = t.replaceAll("[\\s\\[\\]()/!?.♪♫♬~]+", "");
        String lowerCompact = compact.toLowerCase(Locale.ROOT);
        return compact.isEmpty()
                || lowerCompact.equals("음악")
                || lowerCompact.equals("배경음악")
                || lowerCompact.equals("bgm")
                || lowerCompact.equals("music")
                || compact.contains("구독좋아요")
                || compact.contains("구독과좋아요")
                || compact.contains("MBC뉴스")
                || compact.equals("감사합니다")
                || compact.equals("시청해주셔서감사합니다");
    }

    // ==========================================================================
    // 6. Whisper 한국어 텍스트 의미 매칭(Bigram) 및 자동 발음 QA 요약
    // ==========================================================================

    private record WhisperAlignOutcome(List<SubtitleCueDto> cues, String qaNote, SpeechQaReport qaReport) {}

    /** 하위 호환 3-인자 오버로드(기존 단위 테스트 호환). */
    static WhisperAlignOutcome alignCuesWithWhisperText(
            List<SubtitleCueDto> plannedCues,
            List<SpeechSegment> whisperSegments,
            double totalActualSec
    ) {
        return alignCuesWithWhisperText(plannedCues, whisperSegments, totalActualSec, List.of(), "whisper-gpu");
    }

    /**
     * Whisper 한국어 인식 텍스트와 공식 대본({@code plannedCues})의 2음절(bigram) 의미 유사도 +
     * FFmpeg 시각 컷 전환 경계({@code visualCuts})를 결합해 자막이 다음 장면으로 넘어가거나
     * 17초씩 얼어붙는 현상을 차단하고 구조화 음성 QA 리포트를 생성합니다 (v2.1).
     */
    static WhisperAlignOutcome alignCuesWithWhisperText(
            List<SubtitleCueDto> plannedCues,
            List<SpeechSegment> whisperSegments,
            double totalActualSec,
            List<Double> visualCuts,
            String mode
    ) {
        if (plannedCues == null || plannedCues.isEmpty()) {
            return new WhisperAlignOutcome(List.of(), "", SpeechQaReport.empty(mode, 0));
        }
        List<SubtitleCueDto> baseSnapped = snapCuesToSpeechSegments(plannedCues, whisperSegments, totalActualSec);
        // 글로벌 단조 동적계획법(DP)으로 N개 대본 큐와 M개 Whisper 발화 세그먼트의 최적 1:다(최대 3세그먼트 병합) 정렬 계산
        // 기존 탐욕 커서 방식과 달리 앞 컷 하나가 누락/오인식되어도 뒤 컷 전체가 연쇄 밀림(cascade drift)되지 않습니다.
        int n = plannedCues.size();
        int m = whisperSegments.size();
        double[][] dp = new double[n + 1][m + 1];
        int[][] prevJ = new int[n + 1][m + 1];
        int[][] matchStart = new int[n + 1][m + 1];
        int[][] matchEnd = new int[n + 1][m + 1];
        for (int i = 0; i <= n; i++) {
            java.util.Arrays.fill(dp[i], -1e9);
            java.util.Arrays.fill(prevJ[i], -1);
            java.util.Arrays.fill(matchStart[i], -1);
            java.util.Arrays.fill(matchEnd[i], -1);
        }
        dp[0][0] = 0.0;

        double plannedMax = Math.max(1.0, plannedCues.get(n - 1).endSec());
        double scale = totalActualSec / plannedMax;
        String[] cueNorms = new String[n];
        for (int i = 0; i < n; i++) {
            cueNorms[i] = normalizeHangulForMatch(plannedCues.get(i).text());
        }

        for (int i = 0; i < n; i++) {
            double expectedMid = ((plannedCues.get(i).startSec() + plannedCues.get(i).endSec()) * 0.5) * scale;
            for (int j = 0; j <= m; j++) {
                if (dp[i][j] < -1e8) {
                    continue;
                }
                // 옵션 1: i번째 큐 미매칭(폴백 스냅 사용)
                if (dp[i][j] > dp[i + 1][j]) {
                    dp[i + 1][j] = dp[i][j];
                    prevJ[i + 1][j] = j;
                    matchStart[i + 1][j] = -1;
                    matchEnd[i + 1][j] = -1;
                }
                // 옵션 2: j 이후의 세그먼트 구간 [a..b](최대 3개 연속 병합, 최대 2.4초 간격)와 매칭
                int aLimit = Math.min(m, j + 6);
                for (int a = j; a < aLimit; a++) {
                    StringBuilder combined = new StringBuilder();
                    for (int b = a; b < Math.min(m, a + 3); b++) {
                        if (b > a && whisperSegments.get(b).startSec() - whisperSegments.get(b - 1).endSec() > 2.4) {
                            break;
                        }
                        combined.append(whisperSegments.get(b).text());
                        double sim = bigramOverlapScore(cueNorms[i], normalizeHangulForMatch(combined.toString()));
                        if (sim < 0.26) {
                            continue;
                        }
                        double segMid = (whisperSegments.get(a).startSec() + whisperSegments.get(b).endSec()) * 0.5;
                        double timePenalty = Math.min(0.20, Math.abs(segMid - expectedMid) / Math.max(8.0, totalActualSec) * 0.35);
                        double candidateScore = dp[i][j] + sim - timePenalty + 0.05;
                        if (candidateScore > dp[i + 1][b + 1]) {
                            dp[i + 1][b + 1] = candidateScore;
                            prevJ[i + 1][b + 1] = j;
                            matchStart[i + 1][b + 1] = a;
                            matchEnd[i + 1][b + 1] = b;
                        }
                    }
                }
            }
        }

        int bestFinalJ = 0;
        for (int j = 1; j <= m; j++) {
            if (dp[n][j] > dp[n][bestFinalJ]) {
                bestFinalJ = j;
            }
        }
        int[] assignedStart = new int[n];
        int[] assignedEnd = new int[n];
        java.util.Arrays.fill(assignedStart, -1);
        java.util.Arrays.fill(assignedEnd, -1);
        int curJ = bestFinalJ;
        for (int i = n; i >= 1; i--) {
            assignedStart[i - 1] = matchStart[i][curJ];
            assignedEnd[i - 1] = matchEnd[i][curJ];
            int pj = prevJ[i][curJ];
            curJ = pj >= 0 ? pj : curJ;
        }

        List<SubtitleCueDto> out = new ArrayList<>(n);
        List<Integer> unmatchedCuts = new ArrayList<>();
        int matchedCuts = 0;
        double prevEnd = 0.0;

        for (int i = 0; i < n; i++) {
            SubtitleCueDto cue = plannedCues.get(i);
            SubtitleCueDto fallback = baseSnapped.get(i);
            double minSlot = adaptiveMinSlot(n, totalActualSec);
            double reserveAfter = (n - 1 - i) * minSlot;
            double maxEndForCue = (i == n - 1)
                    ? totalActualSec
                    : Math.min(totalActualSec, Math.max(prevEnd + minSlot, totalActualSec - reserveAfter));
            double maxStartForCue = Math.max(prevEnd, maxEndForCue - minSlot);
            double plannedDur = Math.max(2.0, (cue.endSec() - cue.startSec()) * scale);

            if (assignedStart[i] >= 0 && assignedEnd[i] >= assignedStart[i]) {
                matchedCuts++;
                // 대사보다 0.08초 먼저 띄우고 0.20초 여운을 남기되 최대 6.5초 상한으로 비정상 늘어짐 방지
                double s = Math.max(prevEnd, whisperSegments.get(assignedStart[i]).startSec() - 0.08);
                double rawEnd = whisperSegments.get(assignedEnd[i]).endSec() + 0.20;
                double e = Math.min(maxEndForCue, Math.min(rawEnd, s + Math.max(6.5, plannedDur + 1.5)));
                if (e < s + 0.5) {
                    e = Math.min(maxEndForCue, s + Math.max(minSlot, 0.8));
                }
                s = round1(Math.max(prevEnd, Math.min(s, maxStartForCue)));
                e = round1(Math.min(maxEndForCue, Math.max(s + minSlot, e)));
                if (e <= s) {
                    e = round1(Math.min(totalActualSec, s + minSlot));
                }
                prevEnd = e;
                out.add(new SubtitleCueDto(cue.index(), s, e, cue.sceneLabel(), cue.text(), cue.speaker()));
            } else {
                unmatchedCuts.add(i + 1);
                double s = round1(Math.max(prevEnd, Math.min(fallback.startSec(), maxStartForCue)));
                // v2.1: 미매칭 폴백 큐(특히 마지막 컷)가 남은 17초 전체로 얼어붙지 않도록 최대 길이 상한 적용 (#26 수정)
                double maxFallbackDur = Math.max(2.5, Math.min(6.0, plannedDur + 0.8));
                double cappedFallbackEnd = Math.min(fallback.endSec(), s + maxFallbackDur);
                double e = round1(Math.min(maxEndForCue, Math.max(s + minSlot, cappedFallbackEnd)));
                if (e <= s) {
                    e = round1(Math.min(totalActualSec, s + minSlot));
                }
                prevEnd = e;
                out.add(new SubtitleCueDto(cue.index(), s, e, cue.sceneLabel(), cue.text(), cue.speaker()));
            }
        }
        // 1) 단조·비겹침 정규화 (마지막 컷 무음 늘어짐 금지) -> 2) FFmpeg 시각 컷 경계 클램핑 (1.2s 누수 방지)
        List<SubtitleCueDto> safeOut = clampCuesToVisualBoundaries(
                enforceMonotonicNonOverlapping(out, totalActualSec, false),
                visualCuts, totalActualSec);

        // 자동 발음·무음·폭주·교명 정밀 검수 리포트 생성 (v2.1)
        String fullTranscript = whisperSegments.stream()
                .map(SpeechSegment::text)
                .reduce("", (a, b) -> a + " " + b)
                .trim();
        String transcriptCompact = normalizeHangulForMatch(fullTranscript);
        boolean mentionsSchoolInScript = plannedCues.stream().anyMatch(c -> c.text() != null && c.text().contains("충남도립"));
        boolean heardSchool = transcriptCompact.contains("충남도립") || transcriptCompact.contains("도립대");
        int coveragePct = n == 0 ? 100 : (int) Math.round(matchedCuts * 100.0 / n);

        List<String> warnings = new ArrayList<>();
        String severity = "OK";
        if (coveragePct < 50) {
            severity = "CRITICAL";
            warnings.add("발화 감지율이 " + coveragePct + "%(" + matchedCuts + "/" + n
                    + "컷)로 매우 낮습니다. Kling 오디오 무음 또는 대사 누락 가능성이 높으니 해당 컷 재생성을 권장합니다.");
        } else if (matchedCuts < n) {
            severity = "WARN";
            warnings.add("일부 컷(" + unmatchedCuts + "번)의 음성이 대본과 정확히 일치하지 않았습니다. 재생 후 발음을 확인해 주세요.");
        }
        if (mentionsSchoolInScript && !heardSchool) {
            if (!"CRITICAL".equals(severity)) severity = "WARN";
            warnings.add("학교 정식 명칭('충남도립대') 발음이 불명확하게 인식되었습니다. 실제 음성을 꼭 들어 확인해 주세요.");
        }
        // 핵심 키워드 발음 뭉개짐 점검 ("전액장학금" -> "전액장압금" 등)
        boolean mentionsScholarship = plannedCues.stream().anyMatch(c -> c.text() != null && c.text().contains("전액장학금"));
        if (mentionsScholarship && !transcriptCompact.contains("전액장학금") && !transcriptCompact.contains("장학금")) {
            if (!"CRITICAL".equals(severity)) severity = "WARN";
            warnings.add("핵심 혜택('전액장학금') 발음이 일부 뭉개졌을 수 있습니다(인식 결과 확인 권장).");
        }
        // Kling 조기 발화 종료로 8초 이상 무음 꼬리가 남은 경우 경고 (#26 패턴)
        double lastSpeechEnd = whisperSegments.stream().mapToDouble(SpeechSegment::endSec).max().orElse(0.0);
        if (totalActualSec >= 15.0 && lastSpeechEnd > 0.0 && (totalActualSec - lastSpeechEnd) >= 8.0) {
            severity = "CRITICAL";
            warnings.add(String.format(Locale.US,
                    "영상 후반부(%.1f초~%.1f초, 약 %.1f초간)에 음성이 비어 있습니다. 후반 컷 부분 재생성을 권장합니다.",
                    lastSpeechEnd, totalActualSec, totalActualSec - lastSpeechEnd));
        }

        StringBuilder qa = new StringBuilder();
        qa.append("발화 확인 ").append(matchedCuts).append("/").append(n).append("컷");
        if (mentionsSchoolInScript) {
            qa.append(heardSchool ? " · 교명 발음 정상" : " · 교명 발음 점검 권장");
        }
        if (matchedCuts < Math.max(1, n / 2)) {
            qa.append(" · 미감지 구간 확인 필요");
        }
        String previewTranscript = fullTranscript.length() > 320
                ? fullTranscript.substring(0, 320).trim() + "…"
                : fullTranscript;
        SpeechQaReport report = new SpeechQaReport(
                severity,
                mode == null ? "whisper-gpu" : mode,
                matchedCuts,
                n,
                coveragePct,
                mentionsSchoolInScript,
                !mentionsSchoolInScript || heardSchool,
                List.copyOf(unmatchedCuts),
                visualCuts == null ? List.of() : List.copyOf(visualCuts),
                List.copyOf(warnings),
                previewTranscript
        );
        return new WhisperAlignOutcome(safeOut, qa.toString(), report);
    }

    /**
     * FFmpeg {@code scdet}로 검출한 실제 시각 컷 전환 경계({@code visualCuts})를 기준으로
     * 이전 컷 자막이 다음 컷 화면으로 0.12초 넘게 침범하는 현상(#29 1.2초 누수)을 정밀 차단합니다 (v2.1).
     */
    static List<SubtitleCueDto> clampCuesToVisualBoundaries(
            List<SubtitleCueDto> cues,
            List<Double> visualCuts,
            double totalActualSec
    ) {
        if (cues == null || cues.size() <= 1 || visualCuts == null || visualCuts.isEmpty()) {
            return cues == null ? List.of() : cues;
        }
        if (visualCuts.size() != cues.size() - 1) {
            return cues;
        }
        List<SubtitleCueDto> adjusted = new ArrayList<>(cues);
        for (int i = 0; i < visualCuts.size(); i++) {
            double cutSec = visualCuts.get(i);
            SubtitleCueDto cur = adjusted.get(i);
            SubtitleCueDto next = adjusted.get(i + 1);
            // 이전 컷 자막은 시각 전환 + 0.10초를 넘지 않도록 깔끔하게 종료 (단, 최소 0.8초 노출 보장)
            double maxCurEnd = round1(Math.max(cur.startSec() + 0.8, cutSec + 0.10));
            double newCurEnd = Math.min(cur.endSec(), Math.min(totalActualSec, maxCurEnd));
            // 다음 컷 자막이 이전 컷 종료보다 뒤로 너무 밀렸다면(예: 1컷 누수에 밀려 5.7초 시작) 시각 컷 전환 직후(cutSec)로 앞당겨 동기화
            double newNextStart = next.startSec();
            if (cur.endSec() > cutSec + 0.25 && next.startSec() > cutSec + 0.35 && next.startSec() <= cur.endSec() + 0.3) {
                newNextStart = round1(Math.max(newCurEnd, cutSec));
            } else if (newNextStart < newCurEnd) {
                newNextStart = newCurEnd;
            }
            double newNextEnd = Math.max(newNextStart + 0.5, next.endSec());
            adjusted.set(i, new SubtitleCueDto(cur.index(), cur.startSec(), round1(newCurEnd), cur.sceneLabel(), cur.text(), cur.speaker()));
            adjusted.set(i + 1, new SubtitleCueDto(next.index(), round1(newNextStart), round1(Math.min(totalActualSec, newNextEnd)), next.sceneLabel(), next.text(), next.speaker()));
        }
        return enforceMonotonicNonOverlapping(adjusted, totalActualSec, false);
    }

    /** 띄어쓰기·구두점 및 숫자-한글 발음 표기 차이("0원" <-> "영원", "1차" <-> "일차")에 흔들리지 않도록 정규화합니다. */
    private static String normalizeHangulForMatch(String s) {
        if (s == null) {
            return "";
        }
        String compact = s.toLowerCase(Locale.ROOT).replaceAll("[^가-힣a-z0-9]", "");
        return compact
                .replace("0원", "영원")
                .replace("1차", "일차")
                .replace("2차", "이차")
                .replace("이천이십칠", "2027")
                .replace("이천이십육", "2026");
    }

    /**
     * 공식 대본({@code target})의 연속 2음절(bigram) 중 Whisper 인식 문구({@code candidate})에 포함된 비율(0.0~1.0)을 계산합니다.
     * <p>한국어 STT 특성상 조사 1음절 오인식이 잦아도 핵심 어휘의 2음절 조각은 높은 확률로 일치하므로 강건한 매칭 지표가 됩니다.</p>
     */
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

    // ==========================================================================
    // 7. 재생 길이 클램핑·발화 구간 스냅 및 단조·비겹침 최종 보정
    // ==========================================================================

    /**
     * 부분 재생성({@code PARTIAL_REGEN}, v2) 등에서 클립 실측 합산 길이(xfade 반영, 예: 28.54s)보다
     * 자막 타임코드가 뒤로 넘어가 영상 끝에서 잘리지 않도록 전체 큐를 비례 클램핑합니다 (v2.19).
     */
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
     * 대본 기반 {@code plannedCues}의 시간 창을 실제 검출된 발화 구간({@link SpeechSegment})에 비겹침·단조 증가 방식으로 스냅합니다.
     * <p>각 컷의 예정 창 앞뒤(-0.55s ~ +0.45s) 안에서 겹치는 실제 발화 범위를 찾아 0.1초 선행 표시 + 0.2초 잔류 리듬을 부여하며,
     * 2인 대화 화자 라벨({@code cue.speaker()})은 모든 큐에서 그대로 유지합니다.</p>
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
            double plannedCueDur = Math.max(2.0, (cue.endSec() - cue.startSec()) * scale);
            double winStart = Math.max(prevEnd, cue.startSec() * scale);
            double winEnd = Math.min(totalActualSec, Math.max(winStart + MIN_CUE_DURATION_SEC, cue.endSec() * scale));
            if (i == plannedCues.size() - 1) {
                // 마지막 컷이라도 무음 17초 전체로 늘어지지 않도록 계획 길이 + 1.5초 이내로 상한 제한 (#26 방지)
                winEnd = Math.min(totalActualSec, Math.max(winEnd, winStart + Math.min(6.0, plannedCueDur + 1.5)));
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
        return enforceMonotonicNonOverlapping(aligned, totalActualSec, false);
    }

    /** 다중 클립 간 0.3초 {@code xfade} 중첩을 차감해 최종 합성 영상의 예상 실제 재생 길이(초)를 계산합니다. */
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

    /**
     * 음성 분석을 사용할 수 없거나 총 길이가 달라진 경우, 모든 자막 큐를 {@code actualDurationSec}에 맞춰 비율 스케일링합니다.
     * <p>원본 텍스트와 {@code speaker}를 보존한 채 마지막에 {@link #enforceMonotonicNonOverlapping}으로 정합성을 보장합니다.</p>
     */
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

    /** 큐 개수 대비 전체 길이가 짧을 때도 모든 큐가 최소 0.1~0.4초 슬롯을 나눠 갖도록 적응형 최소 슬롯을 산출합니다. */
    private static double adaptiveMinSlot(int cueCount, double totalActualSec) {
        if (cueCount <= 0 || totalActualSec <= 0.1) {
            return 0.1;
        }
        double perCue = Math.floor((totalActualSec / cueCount) * 10.0) / 10.0;
        return Math.min(0.4, Math.max(0.1, perCue));
    }

    /**
     * 모든 자막 큐가 {@code 0.0 <= startSec < endSec <= next.startSec <= totalActualSec} 불변식을 만족하도록 최종 보정합니다 (v2.23).
     *
     * <p>1차 정방향 클램핑 → 2차 역방향 압축(끝 구간 역전/중첩 해소)을 수행하고,
     * 극도로 밀집된 입력에서 여전히 {@code start == end} 충돌이 남으면 전체 구간 균등 분배 폴백으로 안전한 타임코드를 보장합니다.
     * 모든 경로에서 {@code c.speaker()}를 그대로 복사합니다.</p>
     */
    static List<SubtitleCueDto> enforceMonotonicNonOverlapping(List<SubtitleCueDto> cues, double totalActualSec) {
        return enforceMonotonicNonOverlapping(cues, totalActualSec, true);
    }

    /**
     * 모든 자막 큐가 {@code 0.0 <= startSec < endSec <= next.startSec <= totalActualSec} 불변식을 만족하도록 최종 보정합니다.
     *
     * @param stretchLastToLimit {@code false}이면 마지막 컷의 실제 발화 종료 시각을 보존해 영상 끝 무음 구간 자막 늘어짐(trailing hang)을 방지합니다.
     */
    static List<SubtitleCueDto> enforceMonotonicNonOverlapping(
            List<SubtitleCueDto> cues, double totalActualSec, boolean stretchLastToLimit) {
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
            double e = (i == n - 1 && stretchLastToLimit)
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

    /** 타임코드를 소수 첫째 자리(0.1초 단위)로 반올림해 검수실 UI 표시와 SRT 변환을 깔끔하게 유지합니다. */
    private static double round1(double value) {
        return Math.round(value * 10.0) / 10.0;
    }

    // ==========================================================================
    // 8. 미디어 파일 검증·필터 이스케이프 및 서브프로세스 안전 실행
    // ==========================================================================

    /** 24바이트 Stub 플레이스홀더를 걸러내고 256바이트 초과의 실제 미디어 파일인지 확인합니다. */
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

    /** FFmpeg {@code whisper} 필터 옵션 인자용 경로 이스케이프를 {@link FfmpegVideoComposerService} 규칙에 위임합니다. */
    static String escapeFilterValue(Path path) {
        return FfmpegVideoComposerService.escapeFilterPath(path);
    }

    private record ProcessRunResult(int exitCode, String stderr) {}

    /**
     * FFmpeg 분석 명령(Whisper/silencedetect/음성 병합)을 타임아웃·가상 스레드 드레인으로 안전하게 실행합니다.
     *
     * <p>stdout/stderr를 병합해 가상 스레드로 끝까지 소비함으로써 파이프 버퍼 포화 데드락을 방지하되,
     * 메모리 적재량은 {@value #MAX_STDERR_BYTES}(512KB)까지만 캡처해 대용량 로그에 의한 OOM을 차단합니다.</p>
     */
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
                destroyProcessTreeQuietly(proc, reader);
                return new ProcessRunResult(-1, "");
            }
            reader.join(1500);
            return new ProcessRunResult(proc.exitValue(), buf.toString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            try {
                destroyProcessTreeQuietly(proc, null);
            } finally {
                Thread.currentThread().interrupt();
            }
            return new ProcessRunResult(-1, "");
        } catch (Exception e) {
            destroyProcessTreeQuietly(proc, null);
            return new ProcessRunResult(-1, "");
        }
    }

    /** 타임아웃·인터럽트 시 하위 자식 프로세스까지 회수해 파일 잠금·임시 파일 누수를 차단합니다. */
    private static void destroyProcessTreeQuietly(Process p, Thread reader) {
        if (p != null) {
            try {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
            } catch (Exception ignored) {
            }
            p.destroyForcibly();
            try {
                p.waitFor(2, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } catch (Exception ignored) {
            }
        }
        if (reader != null) {
            try {
                reader.join(500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
