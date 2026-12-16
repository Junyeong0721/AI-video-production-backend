package kr.cnsu.shortsapi.admin.controller;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import kr.cnsu.shortsapi.admin.dto.KlingQuotaResponseDto;
import kr.cnsu.shortsapi.admin.dto.SystemStatusResponseDto;
import kr.cnsu.shortsapi.admin.service.AdminGuard;
import kr.cnsu.shortsapi.ai.config.AiPipelineProperties;
import kr.cnsu.shortsapi.ai.service.BgmAssetResolver;
import kr.cnsu.shortsapi.ai.service.FfmpegVideoComposerService;
import kr.cnsu.shortsapi.ai.service.KlingAccountService;
import kr.cnsu.shortsapi.ai.service.SubtitleTimingAlignerService;
import kr.cnsu.shortsapi.storage.service.MediaStorageService;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * S08 관리자 전용 AI · 로컬 GPU LLM(Ollama) · Kling · FFmpeg · 스토리지 · 스케줄러 런타임 진단 API (v2.18).
 * - GET /api/v1/admin/system-status (ADMIN 전용)
 * - 시크릿 키 값은 절대 노출하지 않고 연결/설정 여부(boolean)만 제공합니다.
 */
@RestController
@RequestMapping("/api/v1/admin/system-status")
@RequiredArgsConstructor
public class AdminSystemStatusController {

    private static final String APP_VERSION = "v2.29";
    private static final DateTimeFormatter KST_DATETIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.of("Asia/Seoul"));
    private static final HttpClient PROBE_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(900))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private final AdminGuard adminGuard;
    private final AiPipelineProperties aiProperties;
    private final FfmpegVideoComposerService composerService;
    private final SubtitleTimingAlignerService subtitleTimingAlignerService;
    private final BgmAssetResolver bgmAssetResolver;
    private final MediaStorageService storageService;
    private final JdbcTemplate jdbcTemplate;
    private final KlingAccountService klingAccountService;

    @Value("${app.scheduler.enabled:true}")
    private boolean schedulerEnabled;

    /**
     * FFmpeg 서브프로세스·로컬 Ollama 점검·파일시스템 점검 중 DB 커넥션을 점유하지 않도록 @Transactional을 사용하지 않습니다.
     */
    /**
     * Kling 리소스 패키지 남은 유닛 (5분 캐시, refresh=true면 즉시 다시 조회). ADMIN 전용.
     */
    @GetMapping("/kling-quota")
    public KlingQuotaResponseDto getKlingQuota(
            @AuthenticationPrincipal Jwt jwt,
            @RequestParam(defaultValue = "false") boolean refresh
    ) {
        adminGuard.requireActiveAdmin(Long.valueOf(jwt.getSubject()));
        return klingAccountService.getQuota(refresh);
    }

    @GetMapping
    public SystemStatusResponseDto getSystemStatus(@AuthenticationPrincipal Jwt jwt) {
        Long actorId = Long.valueOf(jwt.getSubject());
        adminGuard.requireActiveAdmin(actorId);

        String llmProvider = blankToDefault(aiProperties.getLlm().getProvider(), "ollama").toLowerCase(Locale.ROOT);
        String llmModel = blankToDefault(aiProperties.getLlm().getModel(), "exaone3.5:7.8b");
        boolean llmConfigured = "ollama".equals(llmProvider)
                ? probeLocalOllama(aiProperties.getLlm().getBaseUrl())
                : isPresent(aiProperties.getLlm().getApiKey());

        String klingModel = blankToDefault(aiProperties.getKling().getModel(), "kling-4.0");
        boolean klingPathBased = AiPipelineProperties.KlingProperties.isPathBasedModel(klingModel);
        boolean klingJwt = isPresent(aiProperties.getKling().getAccessKey())
                && isPresent(aiProperties.getKling().getSecretKey());
        boolean klingBearer = isPresent(aiProperties.getKling().getApiKey());
        boolean klingConfigured = klingPathBased ? klingBearer : (klingJwt || klingBearer);
        String klingAuthMode;
        if (klingPathBased) {
            klingAuthMode = klingBearer ? "bearer" : (klingJwt ? "legacy-jwt-unsupported" : "none");
        } else {
            klingAuthMode = klingJwt ? "jwt" : (klingBearer ? "bearer" : "none");
        }

        var providers = new SystemStatusResponseDto.ProviderStatus(
                llmProvider,
                llmModel,
                llmConfigured,
                aiProperties.resolveLlmMode(),
                klingConfigured,
                klingAuthMode,
                klingModel,
                blankToDefault(aiProperties.getLipsyncMode(), "kling-native"),
                aiProperties.getKling().isContinuousMode(),
                aiProperties.getKling().resolveMaxSingleClipSec(kr.cnsu.shortsapi.common.enums.VideoResolution.P720)
        );

        var ff = composerService.inspectRuntime();
        var ffmpegStatus = new SystemStatusResponseDto.FfmpegStatus(
                ff.available(),
                ff.binary(),
                ff.version(),
                ff.fontPath(),
                ff.fontExists(),
                subtitleTimingAlignerService.describeActiveMode(),
                subtitleTimingAlignerService.isWhisperModelReady()
        );

        var usage = storageService.inspectUsage();
        var storageStatus = new SystemStatusResponseDto.StorageStatus(
                usage.backend(),
                usage.location(),
                usage.totalBytes(),
                usage.usableBytes(),
                usage.uploadsBytes(),
                bgmAssetResolver.countReadyPresets()
        );

        Map<String, Long> jobCounts = new HashMap<>();
        jdbcTemplate.query(
                "SELECT status, COUNT(*) AS cnt FROM pipeline_jobs GROUP BY status",
                rs -> {
                    jobCounts.put(rs.getString("status"), rs.getLong("cnt"));
                });
        var schedulerStatus = new SystemStatusResponseDto.SchedulerStatus(
                schedulerEnabled,
                jobCounts.getOrDefault("QUEUED", 0L),
                jobCounts.getOrDefault("RUNNING", 0L),
                jobCounts.getOrDefault("FAILED", 0L),
                jobCounts.getOrDefault("DONE", 0L)
        );

        return new SystemStatusResponseDto(
                APP_VERSION,
                KST_DATETIME.format(Instant.now()),
                System.getProperty("java.version", "21"),
                blankToDefault(aiProperties.getMode(), "stub"),
                blankToDefault(aiProperties.getLipsyncMode(), "kling-native"),
                providers,
                ffmpegStatus,
                storageStatus,
                schedulerStatus
        );
    }

    /** 로컬 Ollama(127.0.0.1/localhost) /models 경량 응답 확인 — 외부 호스트로는 임의 프로브를 보내지 않음 */
    private static boolean probeLocalOllama(String baseUrl) {
        if (!isPresent(baseUrl)) {
            return false;
        }
        try {
            String normalized = baseUrl.trim().replaceAll("/+$", "");
            URI parsed = URI.create(normalized);
            String host = parsed.getHost() == null ? "" : parsed.getHost().toLowerCase(Locale.ROOT);
            if (!"127.0.0.1".equals(host) && !"localhost".equals(host)
                    && !"::1".equals(host) && !"[::1]".equals(host)) {
                return true; // 원격 사내 GPU 서버는 설정 존재로 간주(불필요한 지연/SSRF 회피)
            }
            URI modelsUri = URI.create(normalized + "/models");
            HttpRequest req = HttpRequest.newBuilder(modelsUri)
                    .timeout(Duration.ofMillis(900))
                    .GET()
                    .build();
            HttpResponse<Void> resp = PROBE_CLIENT.send(req, HttpResponse.BodyHandlers.discarding());
            return resp.statusCode() >= 200 && resp.statusCode() < 300;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isPresent(String s) {
        return s != null && !s.isBlank();
    }

    private static String blankToDefault(String s, String fallback) {
        return isPresent(s) ? s.trim() : fallback;
    }
}
