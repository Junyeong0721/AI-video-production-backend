package kr.cnsu.shortsapi.ai.service;

import java.io.ByteArrayOutputStream;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import kr.cnsu.shortsapi.ai.config.AiPipelineProperties;
import kr.cnsu.shortsapi.common.enums.BgmPresetCode;
import kr.cnsu.shortsapi.ai.adapter.BoundedHttpReader;
import kr.cnsu.shortsapi.storage.service.MediaStorageService;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 후반 제작(FFmpeg 최종 합성) 단계에서 사용하는 3-Tier 프롬프트 맞춤 AI 배경음악(BGM) 생성·해석기 (v2.36).
 *
 * <p><b>3-Tier 배경음악 해소 우선순위 (모두 $0 · Kling 유료 크레딧 미사용):</b></p>
 * <ol>
 *   <li><b>Tier 1 — 로컬 GPU AI 작곡({@code APP_BGM_API_URL}, MusicGen):</b>
 *       사용자가 선택한 분위기({@code 밝은 캠퍼스} 등)는 유지하면서, 영상의 제목·학과·시나리오·대본에 어울리는
 *       영문 연주곡 프롬프트(로컬 Ollama 디렉팅 + 결정적 폴백)를 조립해 사내 RTX GPU {@code musicgen-small}
 *       사이드카에서 매 요청마다 새로운 10~30초 맞춤 연주곡 WAV를 생성합니다.</li>
 *   <li><b>Tier 2 — 외부 커스텀 음원 디렉터리({@code APP_BGM_DIR}):</b>
 *       학교 전용 MP3/WAV/M4A 음원이 배치된 경우 해당 파일을 사용합니다.</li>
 *   <li><b>Tier 3 — 프롬프트 시드 변주 앰비언트 합성(무의존 폴백):</b>
 *       GPU 사이드카가 꺼져 있거나 로컬 개발/CI 환경에서도 모든 영상에 똑같은 4화음이 나오지 않도록
 *       분위기별 6가지 코드 진행·조성·아르페지오 변주(총 18패턴)를 프롬프트 해시로 선택해 합성합니다.</li>
 * </ol>
 *
 * <p><b>보안·안정성 가드:</b></p>
 * <ul>
 *   <li>SSRF 방어: {@code APP_BGM_API_URL} 및 Ollama URL은 루프백/RFC1918/Docker 내부 서비스명만 허용하며,
 *       DNS 전수 IP(IPv4-mapped IPv6 포함) 검증으로 메타데이터(169.254.x.x)·공인 IP 접근을 차단합니다.</li>
 *   <li>메모리·행 방어: {@link BoundedHttpReader#sendBytes}로 WAV 응답 상한(25MB)·헬스 상한(64KB)을 강제하고,
 *       15초 불변 {@link HealthCache}로 S08 진단 호출 시 지연을 최소화합니다.</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class BgmAssetResolver {

    // ==========================================================================
    // 1. 상수 · 의존성 · 보안/헬스 캐시
    // ==========================================================================

    private static final Logger log = LoggerFactory.getLogger(BgmAssetResolver.class);
    /** 진단 및 기본 합성 대상이 되는 활성 BGM 프리셋 목록 (NONE 제외 3종) */
    private static final List<BgmPresetCode> ACTIVE_PRESETS = List.of(
            BgmPresetCode.CAMPUS_BRIGHT,
            BgmPresetCode.ACOUSTIC_CALM,
            BgmPresetCode.TRENDY_BEAT
    );
    private static final int MAX_BGM_WAV_BYTES = 25 * 1024 * 1024;
    private static final int MAX_HEALTH_BYTES = 64 * 1024;
    private static final int MAX_OLLAMA_BYTES = 128 * 1024;
    private static final long HEALTH_CACHE_TTL_NANOS = 15_000_000_000L;
    private static final Pattern DOCKER_SINGLE_LABEL_HOST = Pattern.compile("^[a-z][a-z0-9-]{0,62}$");
    private static final Pattern STRICT_IPV4 = Pattern.compile(
            "^((25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)$");

    private static final HttpClient BGM_HTTP_CLIENT = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    private static final HttpClient HEALTH_HTTP_CLIENT = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofMillis(900))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private final AiPipelineProperties aiProperties;
    private final MediaStorageService storageService;
    private final ObjectMapper objectMapper;

    /** 동일 키 WAV를 여러 요청이 동시에 생성·덮어쓰기하지 못하도록 고정 64-스트라이프 락 풀 사용 (v6.1 메모리 누수 차단) */
    private static final int LOCK_STRIPES = 64;
    private final Object[] presetLockStripes = createLockStripes();
    private final Object healthLock = new Object();
    private volatile HealthCache healthCache;

    private static Object[] createLockStripes() {
        Object[] stripes = new Object[LOCK_STRIPES];
        for (int i = 0; i < LOCK_STRIPES; i++) {
            stripes[i] = new Object();
        }
        return stripes;
    }

    private Object lockForKey(String key) {
        return presetLockStripes[Math.floorMod(key.hashCode(), LOCK_STRIPES)];
    }

    private record HealthCache(String url, boolean ready, long expiresAtNano) {}

    /**
     * 프롬프트·시나리오 맞춤 BGM 생성에 필요한 요청 맥락 레코드.
     */
    public record BgmCompositionRequest(
            Long requestId,
            int version,
            BgmPresetCode preset,
            String title,
            String dept,
            String purpose,
            int durationSec,
            List<String> sceneNarrations
    ) {}

    // ==========================================================================
    // 2. 프롬프트 맞춤 BGM 해소 (Tier 1 MusicGen GPU → Tier 2 외부 파일 → Tier 3 변주 합성)
    // ==========================================================================

    /**
     * 요청별 프롬프트·시나리오와 선택한 분위기 프리셋에 맞는 BGM 로컬 파일 경로를 반환합니다.
     *
     * <p>어떤 단계에서 오류가 발생하더라도 전체 영상 제작을 실패시키지 않고 하위 티어로 안전하게 폴백합니다.</p>
     */
    public Path resolveForRequest(BgmCompositionRequest req) {
        if (req == null || req.preset() == null || req.preset() == BgmPresetCode.NONE) {
            return null;
        }
        String deterministicPrompt = composeMusicPrompt(req);
        int seed = computeDeterministicSeed(req, deterministicPrompt);
        int safeDur = Math.max(10, Math.min(30, req.durationSec() > 0 ? req.durationSec() : 15));
        // v6.0: version 대신 (requestId + preset + duration + prompt 해시) 키로 캐싱해
        // $0 리마스터(자막·헤드라인·색감 수정) 및 16:9↔9:16 멀티포맷 변환 시 Ollama+MusicGen 중복 호출(15~30초)을 0ms 캐시 HIT로 제거!
        String perVideoKey = (req.requestId() != null && req.requestId() > 0)
                ? "bgm/req-" + req.requestId() + "-" + req.preset().getCode() + "-" + safeDur + "s-"
                        + Integer.toHexString(seed) + ".wav"
                : null;

        // Tier 1: 사내 GPU MusicGen 사이드카로 프롬프트 맞춤 연주곡 WAV 생성 ($0 · 동일 요청 캐시 HIT)
        if (perVideoKey != null && isMusicGenConfigured()) {
            if (storageService.exists(perVideoKey) && storageService.sizeBytes(perVideoKey) > 1024L) {
                Path cachedPath = storageService.resolveManagedPath(perVideoKey);
                if (Files.isRegularFile(cachedPath)) {
                    log.info("Reused cached MusicGen BGM WAV (0ms HIT) -> {}", perVideoKey);
                    return cachedPath;
                }
            }
            String musicPrompt = enhanceMusicPromptWithOllama(req, deterministicPrompt);
            Path generated = tryGenerateWithMusicGen(perVideoKey, req, musicPrompt, seed);
            if (generated != null) {
                return generated;
            }
        }

        // Tier 2: 외부 커스텀 디렉터리(APP_BGM_DIR)에 사전 배치된 학교 전용 음원 확인
        Path customFile = resolveFromCustomDir(req.preset());
        if (customFile != null) {
            return customFile;
        }

        // Tier 3: 오프라인/CPU 환경에서도 방송 TVCF급 44.1kHz 스테레오 로즈 피아노 + 웜 베이스 + 그루브 WAV 합성 (v7.1)
        if (perVideoKey != null) {
            String procKey = perVideoKey.replaceFirst("\\.wav$", "-p2.wav");
            if (storageService.exists(procKey) && storageService.sizeBytes(procKey) > 4096L) {
                Path cachedProc = storageService.resolveManagedPath(procKey);
                if (Files.isRegularFile(cachedProc)) {
                    return cachedProc;
                }
            }
            int variantIdx = Math.floorMod(seed, 6);
            Object lock = lockForKey(procKey);
            synchronized (lock) {
                try {
                    byte[] wav = synthesizeAmbientLoopWav(req.preset(), variantIdx);
                    storageService.storeBytes(procKey, wav);
                    return storageService.resolveManagedPath(procKey);
                } catch (Exception e) {
                    log.warn("Prompt-varied procedural BGM failed for {}: {}", procKey, e.getMessage());
                }
            }
        }
        return resolve(req.preset());
    }

    /**
     * 기본 프리셋 코드만으로 BGM 오디오 파일 경로를 반환합니다 (기존 호출부·진단 호환용).
     */
    public Path resolve(BgmPresetCode preset) {
        if (preset == null || preset == BgmPresetCode.NONE) {
            return null;
        }
        Path customFile = resolveFromCustomDir(preset);
        if (customFile != null) {
            return customFile;
        }
        String code = preset.getCode();
        String storageKey = "bgm/" + code + "-p2.wav";
        Object lock = lockForKey(code);
        synchronized (lock) {
            try {
                if (!storageService.exists(storageKey) || storageService.sizeBytes(storageKey) < 1024) {
                    byte[] wav = synthesizeAmbientLoopWav(preset, 0);
                    storageService.storeBytes(storageKey, wav);
                }
                return storageService.resolveManagedPath(storageKey);
            } catch (Exception e) {
                log.warn("BGM preset resolve failed for {}: {}", code, e.getMessage());
                return null;
            }
        }
    }

    /** S08 시스템 진단용: 즉시 FFmpeg에 투입 가능한 BGM 프리셋 개수(최대 3)를 집계합니다. */
    public int countReadyPresets() {
        int ready = 0;
        for (BgmPresetCode preset : ACTIVE_PRESETS) {
            Path p = resolve(preset);
            if (p != null && Files.isRegularFile(p)) {
                ready++;
            }
        }
        return ready;
    }

    /** S08 시스템 진단용: 현재 활성화된 배경음악 생성 모드 코드를 반환합니다. */
    public String describeActiveMode() {
        if (isMusicGenReady()) {
            return "musicgen-gpu";
        }
        if (hasAnyCustomDirPreset()) {
            return "custom-dir";
        }
        return "procedural";
    }

    /** S08 시스템 진단용: 로컬 GPU MusicGen 사이드카가 설정되어 있고 `/health` 응답이 준비 완료인지 확인합니다(15초 캐시). */
    public boolean isMusicGenReady() {
        String apiUrl = aiProperties.getBgm().getApiUrl();
        if (apiUrl == null || apiUrl.isBlank()) {
            return false;
        }
        String trimmed = apiUrl.trim();
        long now = System.nanoTime();
        HealthCache cached = this.healthCache;
        if (cached != null && trimmed.equals(cached.url()) && now < cached.expiresAtNano()) {
            return cached.ready();
        }
        synchronized (healthLock) {
            now = System.nanoTime();
            cached = this.healthCache;
            if (cached != null && trimmed.equals(cached.url()) && now < cached.expiresAtNano()) {
                return cached.ready();
            }
            boolean ready = probeMusicGenHealth(trimmed);
            this.healthCache = new HealthCache(trimmed, ready, now + HEALTH_CACHE_TTL_NANOS);
            return ready;
        }
    }

    private boolean isMusicGenConfigured() {
        String apiUrl = aiProperties.getBgm().getApiUrl();
        return apiUrl != null && !apiUrl.isBlank();
    }

    // ==========================================================================
    // 3. 시나리오·프롬프트 → 영문 음악 디렉팅 프롬프트 조립 (+ 선택적 Ollama 보강)
    // ==========================================================================

    /**
     * 선택한 분위기 프리셋과 영상의 제목·학과·기획 의도·대본을 조합해
     * MusicGen용 영문 연주곡 프롬프트를 결정적으로 생성합니다.
     */
    public static String composeMusicPrompt(BgmCompositionRequest req) {
        BgmPresetCode preset = req == null || req.preset() == null ? BgmPresetCode.CAMPUS_BRIGHT : req.preset();
        String baseMood = switch (preset) {
            case ACOUSTIC_CALM ->
                    "warm calm acoustic guitar and soft felt piano university background music, gentle emotional tone, 92 bpm";
            case TRENDY_BEAT ->
                    "modern upbeat trendy short-form pop groove, crisp light synth percussion and clean bassline, youthful energy, 124 bpm";
            default ->
                    "bright uplifting Korean university campus pop, warm acoustic guitar and crisp piano, cheerful positive vibe, 116 bpm";
        };

        StringBuilder rawCtx = new StringBuilder();
        if (req != null) {
            if (req.title() != null) rawCtx.append(req.title()).append(' ');
            if (req.dept() != null) rawCtx.append(req.dept()).append(' ');
            if (req.purpose() != null) rawCtx.append(req.purpose()).append(' ');
            if (req.sceneNarrations() != null) {
                for (String line : req.sceneNarrations()) {
                    if (line != null) rawCtx.append(line).append(' ');
                }
            }
        }
        String ctx = rawCtx.toString().toLowerCase(Locale.ROOT);
        List<String> nuances = new ArrayList<>();

        if (containsAny(ctx, "반전", "고민", "막막", "걱정", "비밀", "놀라", "살목지", "twist", "suspense")) {
            nuances.add("subtle intriguing piano opening that blossoms smoothly into an uplifting hopeful reveal");
        }
        if (containsAny(ctx, "컴퓨터", "코딩", "소프트웨어", "ai", "iot", "게임", "3d", "스마트", "전기", "전자", "로봇")) {
            nuances.add("sparkling modern tech synth plucks and crisp innovative rhythmic pulse");
        }
        if (containsAny(ctx, "행정", "공무원", "경찰", "소방", "안전", "건설", "토지", "공직")) {
            nuances.add("confident inspiring piano chords with light warm strings and proud steady beat");
        }
        if (containsAny(ctx, "조리", "제빵", "호텔", "뷰티", "작업치료", "힐링", "복지", "카페", "베이커리")) {
            nuances.add("cozy sunlit acoustic guitar, gentle marimba and friendly welcoming melody");
        }
        if (containsAny(ctx, "선배", "대화", "인터뷰", "브이로그", "투어", "신입생", "하루", "체험")) {
            nuances.add("playful bouncy campus vlog groove with light finger snaps and friendly rhythm");
        }
        if (containsAny(ctx, "장학금", "등록금", "수시", "정시", "모집", "0원", "합격", "기숙사")) {
            nuances.add("optimistic celebratory sparkle with airy bright chords");
        }

        StringBuilder out = new StringBuilder(baseMood);
        if (!nuances.isEmpty()) {
            // 최대 2개의 시나리오 색채만 조합해 프롬프트 초점이 흐려지지 않게 유지
            int limit = Math.min(2, nuances.size());
            for (int i = 0; i < limit; i++) {
                out.append(", ").append(nuances.get(i));
            }
        } else {
            out.append(", fresh inspiring daytime campus atmosphere with smooth melody");
        }
        out.append(", clean instrumental background music for voiceover, no vocals, no singing, no speech");

        String result = out.toString();
        return result.length() > 380 ? result.substring(0, 380).trim() : result;
    }

    /**
     * 로컬 Ollama LLM이 실연동 상태일 때 영상 프롬프트에 맞춘 고유 영문 연주곡 지시문으로 한 단계 더 정교화합니다($0, 8초 타임아웃).
     * 장애·타임아웃·비영문 출력 시 즉시 결정적 {@code fallbackPrompt}로 폴백합니다.
     */
    private String enhanceMusicPromptWithOllama(BgmCompositionRequest req, String fallbackPrompt) {
        if (!"live".equalsIgnoreCase(aiProperties.resolveLlmMode())) {
            return fallbackPrompt;
        }
        String provider = aiProperties.getLlm().getProvider();
        if (provider != null && !"ollama".equalsIgnoreCase(provider.trim())) {
            return fallbackPrompt;
        }
        String llmBase = aiProperties.getLlm().getBaseUrl();
        if (llmBase == null || llmBase.isBlank()) {
            return fallbackPrompt;
        }
        try {
            URI chatUri = URI.create(llmBase.trim().replaceAll("/+$", "") + "/chat/completions");
            if (!isAllowedInternalBgmApiUri(chatUri)) {
                return fallbackPrompt;
            }
            String moodLabel = switch (req.preset()) {
                case ACOUSTIC_CALM -> "calm warm acoustic";
                case TRENDY_BEAT -> "modern trendy upbeat short-form pop";
                default -> "bright uplifting university campus pop";
            };
            String userText = "Mood preset (must keep this overall vibe): " + moodLabel + "\n"
                    + "Video title: " + safeSnippet(req.title(), 120) + "\n"
                    + "Department: " + safeSnippet(req.dept(), 60) + "\n"
                    + "Scenario: " + safeSnippet(req.purpose(), 260) + "\n"
                    + "Duration: " + req.durationSec() + " seconds\n"
                    + "Write ONE concise English MusicGen prompt (18-38 words) specifying instruments, tempo (BPM), "
                    + "and musical mood arc tailored uniquely to this scenario while staying in the requested mood preset. "
                    + "Instrumental only (no vocals). Output ONLY the prompt text, no quotes or explanation.";

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("model", aiProperties.getLlm().getModel());
            payload.put("temperature", 0.75);
            payload.put("max_tokens", 90);
            payload.put("messages", List.of(
                    Map.of("role", "system", "content",
                            "You are a film music director writing concise English instrumental prompts for Meta MusicGen."),
                    Map.of("role", "user", "content", userText)
            ));

            HttpRequest httpReq = HttpRequest.newBuilder(chatUri)
                    .timeout(Duration.ofSeconds(18))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(payload), StandardCharsets.UTF_8))
                    .build();
            BoundedHttpReader.BoundedResponse resp = BoundedHttpReader.sendBytes(
                    BGM_HTTP_CLIENT, httpReq, MAX_OLLAMA_BYTES);
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                return fallbackPrompt;
            }
            JsonNode root = objectMapper.readTree(resp.body());
            String content = root.path("choices").path(0).path("message").path("content").asText("");
            String cleaned = content
                    .replaceAll("[\r\n]+", " ")
                    .replaceAll("^[\"'`\\s]+|[\"'`\\s]+$", "")
                    .replaceAll("\\s+", " ")
                    .trim();
            // 최소 20자 이상, 라틴 문자 비중이 충분한 정상 영문 프롬프트만 채택
            long asciiLetters = cleaned.chars().filter(c -> (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')).count();
            if (cleaned.length() < 20 || asciiLetters < cleaned.length() * 0.6) {
                return fallbackPrompt;
            }
            if (!cleaned.toLowerCase(Locale.ROOT).contains("no vocals")) {
                cleaned = cleaned + ", clean instrumental, no vocals, no speech";
            }
            if (cleaned.length() > 380) {
                cleaned = cleaned.substring(0, 380).trim();
            }
            return cleaned;
        } catch (Exception e) {
            log.debug("Ollama music prompt director skipped ({}); using deterministic music prompt", e.getMessage());
            return fallbackPrompt;
        }
    }

    // ==========================================================================
    // 4. Tier 1 MusicGen HTTP 사이드카 호출 & SSRF 방어
    // ==========================================================================

    private Path tryGenerateWithMusicGen(
            String storageKey,
            BgmCompositionRequest req,
            String musicPrompt,
            int seed
    ) {
        String apiUrl = aiProperties.getBgm().getApiUrl();
        if (apiUrl == null || apiUrl.isBlank()) {
            return null;
        }
        try {
            URI uri = URI.create(apiUrl.trim());
            if (!isAllowedInternalBgmApiUri(uri)) {
                log.warn("Blocked unsafe MusicGen API URL (SSRF guard): {}", apiUrl);
                return null;
            }
            int genDuration = Math.max(10, Math.min(30, req.durationSec() > 0 ? req.durationSec() : 15));
            int timeoutSec = Math.max(15, Math.min(180, aiProperties.getBgm().getTimeoutSeconds()));
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("prompt", musicPrompt);
            body.put("durationSec", genDuration);
            body.put("seed", seed);
            body.put("guidanceScale", 3.2);

            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(timeoutSec))
                    .header("Content-Type", "application/json");
            String workerToken = (aiProperties.getTvcf() != null) ? aiProperties.getTvcf().getInternalWorkerToken() : null;
            if (workerToken != null && !workerToken.isBlank()) {
                reqBuilder.header("X-Internal-Worker-Token", workerToken.trim());
            }
            HttpRequest httpReq = reqBuilder
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body), StandardCharsets.UTF_8))
                    .build();

            long t0 = System.nanoTime();
            BoundedHttpReader.BoundedResponse resp = BoundedHttpReader.sendBytes(
                    BGM_HTTP_CLIENT, httpReq, MAX_BGM_WAV_BYTES);
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                log.warn("MusicGen API returned HTTP {} for req=#{} v{}: {}",
                        resp.statusCode(), req.requestId(), req.version(), safeSnippet(resp.bodyAsString(), 200));
                return null;
            }
            byte[] wav = resp.body();
            if (!isValidWaveBytes(wav)) {
                log.warn("MusicGen API returned non-WAV payload ({} bytes) for req=#{}",
                        wav == null ? 0 : wav.length, req.requestId());
                return null;
            }
            Object lock = lockForKey(storageKey);
            synchronized (lock) {
                storageService.storeBytes(storageKey, wav);
                long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
                log.info("Generated MusicGen GPU BGM (req=#{} v{}, preset={}, {}s, {}KB, {}ms, seed={}): {}",
                        req.requestId(), req.version(), req.preset().getCode(), genDuration,
                        wav.length / 1024, elapsedMs, seed, musicPrompt);
                return storageService.resolveManagedPath(storageKey);
            }
        } catch (Exception e) {
            log.warn("MusicGen GPU BGM generation failed for req=#{} ({}); falling back to local BGM",
                    req.requestId(), e.getMessage());
            return null;
        }
    }

    private boolean probeMusicGenHealth(String apiUrl) {
        try {
            URI apiUri = URI.create(apiUrl);
            if (!isAllowedInternalBgmApiUri(apiUri)) {
                return false;
            }
            URI healthUri = apiUri.resolve("/health");
            if (!isAllowedInternalBgmApiUri(healthUri)) {
                return false;
            }
            HttpRequest req = HttpRequest.newBuilder(healthUri)
                    .timeout(Duration.ofMillis(1200))
                    .GET()
                    .build();
            BoundedHttpReader.BoundedResponse resp = BoundedHttpReader.sendBytes(
                    HEALTH_HTTP_CLIENT, req, MAX_HEALTH_BYTES);
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                return false;
            }
            String text = new String(resp.body(), StandardCharsets.UTF_8);
            return text.contains("\"ready\":true") || text.contains("\"status\":\"ok\"");
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 로컬/사내 Docker GPU 서비스 주소만 허용하는 엄격한 SSRF 검증기.
     * userinfo/fragment·클라우드 메타데이터(169.254.0.0/16)·링크로컬·공인 IP 접근을 차단합니다.
     */
    public static boolean isAllowedInternalBgmApiUri(URI uri) {
        if (uri == null || uri.getScheme() == null || uri.getHost() == null) {
            return false;
        }
        if (uri.getRawUserInfo() != null || uri.getRawFragment() != null) {
            return false;
        }
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            return false;
        }
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        boolean syntaxAllowed = "localhost".equals(host)
                || "host.docker.internal".equals(host)
                || "::1".equals(host)
                || isStrictPrivateIpv4Literal(host)
                || DOCKER_SINGLE_LABEL_HOST.matcher(host).matches();
        if (!syntaxAllowed) {
            return false;
        }
        try {
            InetAddress[] resolved = InetAddress.getAllByName(host);
            if (resolved == null || resolved.length == 0) {
                return false;
            }
            for (InetAddress addr : resolved) {
                if (!isPrivateOrLoopbackAddress(addr)) {
                    return false;
                }
            }
            return true;
        } catch (Exception e) {
            // 단위 테스트·오프라인 환경에서 Docker 서비스명 미해석 시 문법적으로 검증된 단일 라벨/루프백만 보수적 허용
            return "localhost".equals(host) || "127.0.0.1".equals(host) || "::1".equals(host);
        }
    }

    private static boolean isStrictPrivateIpv4Literal(String host) {
        if (!STRICT_IPV4.matcher(host).matches()) {
            return false;
        }
        String[] parts = host.split("\\.");
        int a = Integer.parseInt(parts[0]);
        int b = Integer.parseInt(parts[1]);
        return a == 127 || a == 10 || (a == 172 && b >= 16 && b <= 31) || (a == 192 && b == 168);
    }

    private static boolean isPrivateOrLoopbackAddress(InetAddress addr) {
        if (addr == null || addr.isAnyLocalAddress() || addr.isLinkLocalAddress() || addr.isMulticastAddress()) {
            return false;
        }
        if (addr.isLoopbackAddress() || addr.isSiteLocalAddress()) {
            return true;
        }
        if (addr instanceof Inet6Address) {
            byte[] b = addr.getAddress();
            // IPv4-mapped IPv6 (::ffff:a.b.c.d)는 내부 IPv4 옥텟을 직접 검증
            if (b.length == 16 && isIpv4Mapped(b)) {
                try {
                    InetAddress v4 = Inet4Address.getByAddress(new byte[]{b[12], b[13], b[14], b[15]});
                    return isPrivateOrLoopbackAddress(v4);
                } catch (Exception ignored) {
                    return false;
                }
            }
            // IPv6 Unique Local Address (fc00::/7)
            return (b[0] & 0xFE) == 0xFC;
        }
        return false;
    }

    private static boolean isIpv4Mapped(byte[] b) {
        for (int i = 0; i < 10; i++) {
            if (b[i] != 0) return false;
        }
        return (b[10] & 0xFF) == 0xFF && (b[11] & 0xFF) == 0xFF;
    }

    private static boolean isValidWaveBytes(byte[] data) {
        return data != null && data.length >= 1024
                && data[0] == 'R' && data[1] == 'I' && data[2] == 'F' && data[3] == 'F'
                && data[8] == 'W' && data[9] == 'A' && data[10] == 'V' && data[11] == 'E';
    }

    // ==========================================================================
    // 5. Tier 2 외부 커스텀 디렉터리 & Tier 3 프롬프트 시드 변주 WAV 합성
    // ==========================================================================

    private Path resolveFromCustomDir(BgmPresetCode preset) {
        String customDir = aiProperties.getBgm().getDir();
        if (customDir == null || customDir.isBlank()) {
            return null;
        }
        String code = preset.getCode();
        try {
            Path dir = Path.of(customDir.trim()).toAbsolutePath().normalize();
            for (String ext : List.of(".mp3", ".wav", ".m4a")) {
                Path candidate = dir.resolve(code + ext).normalize();
                if (candidate.startsWith(dir) && Files.isRegularFile(candidate)) {
                    return candidate;
                }
            }
        } catch (java.nio.file.InvalidPathException | SecurityException e) {
            log.warn("Invalid custom BGM dir '{}'; falling back to built-in ambient loop: {}", customDir, e.getMessage());
        }
        return null;
    }

    private boolean hasAnyCustomDirPreset() {
        for (BgmPresetCode preset : ACTIVE_PRESETS) {
            if (resolveFromCustomDir(preset) != null) {
                return true;
            }
        }
        return false;
    }

    /** 기존 1-인자 호환 메서드 (변주 인덱스 0). */
    static byte[] synthesizeAmbientLoopWav(BgmPresetCode preset) {
        return synthesizeAmbientLoopWav(preset, 0);
    }

    /**
     * 외부/GPU 음원이 없을 때 사용할 16초 44.1kHz 리얼 스테레오 방송 TVCF급 프로시저럴 BGM 루프 WAV를 합성합니다 (v7.1).
     *
     * <p>기존 단조로운 22kHz 모노 사인파에서 탈피해 <b>(1) 웜 로즈 일렉트릭 피아노 7th 코드 보이싱</b>,
     * <b>(2) 좌/우 미세 디튠 스테레오 펠트 패드</b>(중앙 대사 대역 비움), <b>(3) 옥타브 아래 탄탄한 웜 베이스라인</b>,
     * <b>(4) 소프트 킥/브러시 리듬 그루브 및 벨 아르페지오</b>, <b>(5) 소프트 테이프 새추레이션(tanh)</b>을
     * 100% 순수 자바 무의존($0)으로 렌더링합니다.</p>
     */
    static byte[] synthesizeAmbientLoopWav(BgmPresetCode preset, int variantIdx) {
        final int sampleRate = 44100;
        final int channels = 2;
        final int bitsPerSample = 16;
        final double bpm = switch (preset) {
            case ACOUSTIC_CALM -> 92.0;
            case TRENDY_BEAT -> 118.0;
            default -> 112.0;
        };
        final double beatSec = 60.0 / bpm;
        final double barSec = beatSec * 4.0;
        final int bars = 8;
        final double durationSec = barSec * bars;
        final int numSamples = (int) Math.round(sampleRate * durationSec);
        final int dataBytes = numSamples * channels * (bitsPerSample / 8);

        int v = Math.floorMod(variantIdx, 6);
        double transpose = switch (v) {
            case 1 -> Math.pow(2.0, 2.0 / 12.0);  // D major
            case 2 -> Math.pow(2.0, 5.0 / 12.0);  // F major
            case 3 -> Math.pow(2.0, -3.0 / 12.0); // A major
            case 4 -> Math.pow(2.0, -5.0 / 12.0); // G major
            case 5 -> Math.pow(2.0, 4.0 / 12.0);  // E major
            default -> 1.0;                       // C major
        };

        // 4성부 상업 광고 감성 7th/9th 코드 보이싱 (4마디 1주기 × 2회전 = 8마디, 후반부 하이 멜로디 리프트)
        double[][] prog = switch (preset) {
            case ACOUSTIC_CALM -> (v % 2 == 0)
                    ? new double[][]{
                            {220.00, 261.63, 329.63, 392.00}, // Am7
                            {174.61, 220.00, 261.63, 329.63}, // Fmaj7
                            {261.63, 329.63, 392.00, 493.88}, // Cmaj7
                            {196.00, 246.94, 293.66, 392.00}} // G6
                    : new double[][]{
                            {261.63, 329.63, 392.00, 493.88}, // Cmaj7
                            {220.00, 261.63, 329.63, 392.00}, // Am7
                            {174.61, 220.00, 261.63, 329.63}, // Fmaj7
                            {196.00, 246.94, 293.66, 329.63}}; // G6
            case TRENDY_BEAT -> (v % 2 == 0)
                    ? new double[][]{
                            {220.00, 261.63, 329.63, 392.00}, // Am7
                            {174.61, 220.00, 261.63, 329.63}, // Fmaj7
                            {261.63, 329.63, 392.00, 440.00}, // C6
                            {196.00, 246.94, 293.66, 349.23}} // G7
                    : new double[][]{
                            {174.61, 220.00, 261.63, 329.63}, // Fmaj7
                            {196.00, 246.94, 293.66, 392.00}, // G6
                            {220.00, 261.63, 329.63, 392.00}, // Am7
                            {261.63, 329.63, 392.00, 493.88}}; // Cmaj7
            default -> (v % 2 == 0) // CAMPUS_BRIGHT: 밝고 세련된 K-TVCF 상업 팝 진행 (Cmaj7 - G6 - Am7 - Fmaj7)
                    ? new double[][]{
                            {261.63, 329.63, 392.00, 493.88}, // Cmaj7
                            {196.00, 246.94, 293.66, 392.00}, // G6
                            {220.00, 261.63, 329.63, 392.00}, // Am7
                            {174.61, 220.00, 261.63, 329.63}} // Fmaj7
                    : new double[][]{
                            {174.61, 220.00, 261.63, 329.63}, // Fmaj7
                            {196.00, 246.94, 293.66, 392.00}, // G6
                            {261.63, 329.63, 392.00, 493.88}, // Cmaj7
                            {220.00, 261.63, 329.63, 392.00}}; // Am7
        };

        ByteArrayOutputStream out = new ByteArrayOutputStream(44 + dataBytes);
        ByteBuffer header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        header.put(new byte[]{'R', 'I', 'F', 'F'});
        header.putInt(36 + dataBytes);
        header.put(new byte[]{'W', 'A', 'V', 'E'});
        header.put(new byte[]{'f', 'm', 't', ' '});
        header.putInt(16);
        header.putShort((short) 1);
        header.putShort((short) channels);
        header.putInt(sampleRate);
        header.putInt(sampleRate * channels * (bitsPerSample / 8));
        header.putShort((short) (channels * (bitsPerSample / 8)));
        header.putShort((short) bitsPerSample);
        header.put(new byte[]{'d', 'a', 't', 'a'});
        header.putInt(dataBytes);
        out.writeBytes(header.array());

        int fadeSamples = sampleRate / 5; // 200ms 루프 경계 스무딩
        ByteBuffer pcm = ByteBuffer.allocate(dataBytes).order(ByteOrder.LITTLE_ENDIAN);
        boolean hasBeat = preset != BgmPresetCode.ACOUSTIC_CALM;
        double lpL = 0.0;
        double lpR = 0.0;
        double lpAlpha = preset == BgmPresetCode.ACOUSTIC_CALM ? 0.24 : 0.34;
        long noiseState = 0x5DEECE66DL ^ (v * 9973L);

        for (int i = 0; i < numSamples; i++) {
            double t = (double) i / sampleRate;
            int barNum = Math.min(bars - 1, (int) (t / barSec));
            int chordIdx = barNum % prog.length;
            double barElapsed = t - barNum * barSec;
            double beatPos = barElapsed / beatSec; // 0.0 .. 4.0
            int beatIdx = Math.min(3, (int) beatPos);
            double beatFrac = beatPos - beatIdx;   // 0.0 .. 1.0
            double eighthPos = beatPos * 2.0;
            int eighthIdx = (int) eighthPos;
            double eighthFrac = eighthPos - eighthIdx;

            double[] chord = prog[chordIdx];
            // 마디 전환 시 부드러운 45ms 어택/릴리즈(기존 0으로 푹 꺼지던 사인파 스웰 완전 제거)
            double barSmooth = Math.min(1.0, barElapsed / 0.045)
                    * Math.min(1.0, Math.max(0.0, (barSec - barElapsed) / 0.055));
            double loopEnv = 1.0;
            if (i < fadeSamples) {
                loopEnv = (double) i / fadeSamples;
            } else if (i > numSamples - fadeSamples) {
                loopEnv = (double) (numSamples - i) / fadeSamples;
            }

            // (1) 웜 로즈 일렉트릭 피아노 코드 스트럼 (박자 1 & 2.5 싱코페이션) + 좌/우 와이드 스테레오 패드
            double chordHitT = (beatPos < 1.5) ? barElapsed : (barElapsed - 1.5 * beatSec);
            double epEnv = Math.min(1.0, chordHitT / 0.012) * Math.exp(-chordHitT * 1.45);
            double epL = 0.0;
            double epR = 0.0;
            double padL = 0.0;
            double padR = 0.0;
            for (int n = 0; n < chord.length; n++) {
                double f = chord[n] * transpose;
                // Rhodes tone: 기본파 + 따뜻한 2배음 + 타인(tine) 어택 벨(초반 120ms만 반짝임)
                double tine = Math.exp(-chordHitT * 14.0) * 0.14 * Math.sin(2.0 * Math.PI * (f * 3.0) * t);
                double voice = (Math.sin(2.0 * Math.PI * f * t) * 0.68
                        + Math.sin(2.0 * Math.PI * (f * 2.0) * t) * 0.18 + tine) * epEnv;
                double pan = 0.25 + 0.50 * ((double) n / Math.max(1, chord.length - 1));
                epL += voice * (1.0 - pan) * 0.22;
                epR += voice * pan * 0.22;

                // 좌/우 ±0.45Hz 코러스 디튠 펠트 패드 (목소리 대역을 방해하지 않는 부드러운 배경감)
                padL += Math.sin(2.0 * Math.PI * (f * 0.5 - 0.35) * t) * 0.055 * barSmooth;
                padR += Math.sin(2.0 * Math.PI * (f * 0.5 + 0.35) * t) * 0.055 * barSmooth;
            }

            // (2) 탄탄한 웜 서브/어쿠스틱 베이스 (루트 음 1옥타브 아래 · 1박/3박 플럭 + 4박 경과음)
            double bassRoot = chord[0] * transpose * 0.5;
            while (bassRoot > 135.0) {
                bassRoot *= 0.5;
            }
            while (bassRoot < 58.0) {
                bassRoot *= 2.0;
            }
            double bassFreq = (beatIdx == 3 && beatFrac >= 0.5) ? bassRoot * 1.12246 : bassRoot;
            double bassGateT = (beatIdx == 0 || beatIdx == 2) ? beatFrac * beatSec
                    : (beatIdx == 3 && beatFrac >= 0.5 ? (beatFrac - 0.5) * beatSec : 9.0);
            double bassEnv = bassGateT < 2.0 ? Math.min(1.0, bassGateT / 0.015) * Math.exp(-bassGateT * 3.2) : 0.0;
            double bassSig = (Math.sin(2.0 * Math.PI * bassFreq * t) * 0.80
                    + Math.sin(2.0 * Math.PI * (bassFreq * 2.0) * t) * 0.20) * bassEnv * 0.28;

            // (3) 경쾌한 상업용 플럭/벨 아르페지오 (후반 4마디는 옥타브 하모닉으로 은은한 에너지 상승!)
            int arpIdx = (eighthIdx + v) % chord.length;
            double arpMult = (barNum >= 4 && (eighthIdx % 2 == 1)) ? 2.0 : 1.0;
            double arpFreq = chord[arpIdx] * transpose * arpMult;
            double arpTime = eighthFrac * (beatSec * 0.5);
            double arpEnv = Math.min(1.0, arpTime / 0.008) * Math.exp(-arpTime * 8.5);
            double arpSig = (Math.sin(2.0 * Math.PI * arpFreq * t) * 0.78
                    + Math.sin(2.0 * Math.PI * (arpFreq * 2.0) * t) * 0.22) * arpEnv * 0.11;
            double arpPan = 0.5 + 0.30 * Math.sin(2.0 * Math.PI * 0.25 * t);

            // (4) 절제된 소프트 퍼커션 (CAMPUS_BRIGHT / TRENDY_BEAT: 1·3박 부드러운 킥 + 2·4박 핑거스냅/브러시)
            double percL = 0.0;
            double percR = 0.0;
            if (hasBeat) {
                if (beatIdx == 0 || beatIdx == 2 || (preset == BgmPresetCode.TRENDY_BEAT && beatIdx == 3 && beatFrac >= 0.5)) {
                    double kT = (beatIdx == 3 && beatFrac >= 0.5) ? (beatFrac - 0.5) * beatSec : beatFrac * beatSec;
                    if (kT < 0.18) {
                        double kickPitch = 44.0 + 68.0 * Math.exp(-kT * 36.0);
                        double kickEnv = Math.exp(-kT * 22.0);
                        double kick = Math.sin(2.0 * Math.PI * kickPitch * kT) * kickEnv * (preset == BgmPresetCode.TRENDY_BEAT ? 0.24 : 0.17);
                        percL += kick;
                        percR += kick;
                    }
                }
                // 경량 결정적 PRNG 화이트 노이즈 기반 하이햇/브러시 (8분음표 약박)
                noiseState = (noiseState * 0x5DEECE66DL + 0xBL) & ((1L << 48) - 1);
                double white = ((double) (noiseState >>> 24) / (double) (1L << 23)) - 1.0;
                double hatT = eighthFrac * (beatSec * 0.5);
                if (hatT < 0.055) {
                    double hatAmp = (eighthIdx % 2 == 1) ? 0.042 : 0.018;
                    double hat = white * Math.exp(-hatT * 65.0) * hatAmp;
                    percL += hat * 0.85;
                    percR += hat * 1.15;
                }
            }

            double rawL = (epL + padL + bassSig + arpSig * (1.0 - arpPan) + percL) * loopEnv;
            double rawR = (epR + padR + bassSig + arpSig * arpPan + percR) * loopEnv;

            // 부드러운 원폴 로우패스 + 아날로그 테이프 소프트 클리핑(tanh)으로 귀가 편안한 방송 톤 완성
            lpL += lpAlpha * (rawL - lpL);
            lpR += lpAlpha * (rawR - lpR);
            double outL = Math.tanh(lpL * 1.45) * 0.86;
            double outR = Math.tanh(lpR * 1.45) * 0.86;

            pcm.putShort((short) Math.round(Math.max(-1.0, Math.min(1.0, outL)) * 27000.0));
            pcm.putShort((short) Math.round(Math.max(-1.0, Math.min(1.0, outR)) * 27000.0));
        }
        out.writeBytes(pcm.array());
        return out.toByteArray();
    }

    // ==========================================================================
    // 6. 내부 문자열·시드 헬퍼
    // ==========================================================================

    public static int computeDeterministicSeed(BgmCompositionRequest req, String prompt) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            // v6.0: version을 시드에서 제외해 16:9(v1)과 9:16(v2) 멀티포맷 마스터가 동일한 맞춤 BGM 트랙을 0ms에 공유하도록 통일
            String material = (req.requestId() == null ? "0" : req.requestId())
                    + ":" + (req.preset() == null ? "campus_bright" : req.preset().getCode())
                    + ":" + prompt;
            byte[] digest = md.digest(material.getBytes(StandardCharsets.UTF_8));
            int raw = ((digest[0] & 0x7F) << 24)
                    | ((digest[1] & 0xFF) << 16)
                    | ((digest[2] & 0xFF) << 8)
                    | (digest[3] & 0xFF);
            return Math.max(1, raw);
        } catch (Exception e) {
            return Math.max(1, Math.abs(prompt.hashCode()));
        }
    }

    private static boolean containsAny(String haystack, String... needles) {
        for (String n : needles) {
            if (haystack.contains(n)) {
                return true;
            }
        }
        return false;
    }

    private static String safeSnippet(String text, int maxLen) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String clean = text.replaceAll("\\s+", " ").trim();
        return clean.length() > maxLen ? clean.substring(0, maxLen) : clean;
    }
}
