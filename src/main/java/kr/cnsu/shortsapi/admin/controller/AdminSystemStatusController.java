package kr.cnsu.shortsapi.admin.controller;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.Map;
import kr.cnsu.shortsapi.admin.dto.SystemStatusResponseDto;
import kr.cnsu.shortsapi.admin.service.AdminGuard;
import kr.cnsu.shortsapi.ai.config.AiPipelineProperties;
import kr.cnsu.shortsapi.ai.service.BgmAssetResolver;
import kr.cnsu.shortsapi.ai.service.FfmpegVideoComposerService;
import kr.cnsu.shortsapi.storage.service.MediaStorageService;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * S08 관리자 전용 AI · FFmpeg · 스토리지 · 스케줄러 런타임 진단 API.
 * - GET /api/v1/admin/system-status (ADMIN 전용)
 * - 시크릿 키 값은 절대 노출하지 않고 설정 여부(boolean)만 제공합니다.
 */
@RestController
@RequestMapping("/api/v1/admin/system-status")
@RequiredArgsConstructor
public class AdminSystemStatusController {

    private static final String APP_VERSION = "v2.12";
    private static final DateTimeFormatter KST_DATETIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.of("Asia/Seoul"));

    private final AdminGuard adminGuard;
    private final AiPipelineProperties aiProperties;
    private final FfmpegVideoComposerService composerService;
    private final BgmAssetResolver bgmAssetResolver;
    private final MediaStorageService storageService;
    private final JdbcTemplate jdbcTemplate;

    @Value("${app.scheduler.enabled:true}")
    private boolean schedulerEnabled;

    /**
     * FFmpeg 서브프로세스·파일시스템 점검 중 DB 커넥션을 점유하지 않도록 @Transactional을 제거 (QA10 P2-3).
     */
    @GetMapping
    public SystemStatusResponseDto getSystemStatus(@AuthenticationPrincipal Jwt jwt) {
        Long actorId = Long.valueOf(jwt.getSubject());
        adminGuard.requireActiveAdmin(actorId);

        boolean geminiConfigured = isPresent(aiProperties.getGemini().getApiKey());
        boolean klingJwt = isPresent(aiProperties.getKling().getAccessKey())
                && isPresent(aiProperties.getKling().getSecretKey());
        boolean klingBearer = isPresent(aiProperties.getKling().getApiKey());
        boolean klingConfigured = klingJwt || klingBearer;
        String klingAuthMode = klingJwt ? "jwt" : (klingBearer ? "bearer" : "none");
        boolean ttsConfigured = isPresent(aiProperties.getTts().getApiKey()) || geminiConfigured;

        var providers = new SystemStatusResponseDto.ProviderStatus(
                geminiConfigured,
                blankToDefault(aiProperties.getGemini().getModel(), "gemini-2.5-flash"),
                klingConfigured,
                klingAuthMode,
                blankToDefault(aiProperties.getKling().getModel(), "kling-v2-master"),
                ttsConfigured
        );

        var ff = composerService.inspectRuntime();
        var ffmpegStatus = new SystemStatusResponseDto.FfmpegStatus(
                ff.available(),
                ff.binary(),
                ff.version(),
                ff.fontPath(),
                ff.fontExists()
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

    private static boolean isPresent(String s) {
        return s != null && !s.isBlank();
    }

    private static String blankToDefault(String s, String fallback) {
        return isPresent(s) ? s.trim() : fallback;
    }
}
