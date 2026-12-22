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
 * S08 관리자 전용 시스템 런타임 진단 및 Kling 잔여 쿼터 조회 API 컨트롤러 (v2.18).
 *
 * <ul>
 *   <li>연결 화면/API: 프론트엔드 S08 시스템 상태·연동 진단 카드 →
 *       {@code GET /api/v1/admin/system-status}, {@code GET /api/v1/admin/system-status/kling-quota}</li>
 *   <li>점검 대상 구성요소:
 *     <ul>
 *       <li>로컬 GPU LLM(Ollama) 또는 OpenAI 호환 LLM 설정 및 로컬 응답 상태</li>
 *       <li>Kling 영상 생성 모델·인증 모드·연속 멀티샷 설정 및 리소스 패키지 잔여 유닛</li>
 *       <li>FFmpeg 바이너리/버전/한글 폰트/Whisper 자막 정렬 모드</li>
 *       <li>미디어 스토리지 용량·업로드 사용량·BGM 프리셋 준비 개수</li>
 *       <li>백그라운드 스케줄러 활성화 여부 및 {@code pipeline_jobs} 상태별 작업 건수</li>
 *     </ul>
 *   </li>
 *   <li>보안 주의사항: API 키 원문이나 접두사 등 시크릿 값은 절대 응답에 싣지 않고 설정 여부(boolean)와 인증 방식명만 노출합니다.</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/admin/system-status")
@RequiredArgsConstructor
public class AdminSystemStatusController {

    // ==========================================================================
    // 1. 상수 및 의존성
    // ==========================================================================

    private static final String APP_VERSION = "v2.36";
    private static final DateTimeFormatter KST_DATETIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.of("Asia/Seoul"));
    /**
     * 로컬 Ollama 상태 확인 전용 경량 HTTP 클라이언트.
     * - 짧은 연결 타임아웃(900ms)으로 Ollama가 꺼져 있어도 관리자 화면이 오래 멈추지 않게 합니다.
     * - 리다이렉트를 차단(NEVER)해 예기치 않은 외부 호스트 이동(SSRF)을 방지합니다.
     */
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

    // ==========================================================================
    // 2. Kling 잔여 쿼터 조회 API
    // ==========================================================================

    /**
     * Kling 리소스 패키지의 잔여 유닛과 패키지별 만료 정보를 조회합니다. (ADMIN 전용)
     *
     * <p>외부 Kling 계정 API 호출 부담과 응답 지연을 줄이기 위해 {@link KlingAccountService} 내부에서
     * 5분 캐시를 유지하며, 관리자가 '새로고침' 버튼을 눌러 {@code refresh=true}를 보낼 때만 즉시 재조회합니다.
     *
     * @param jwt     현재 로그인 관리자 JWT
     * @param refresh {@code true}이면 5분 캐시를 무시하고 Kling API를 즉시 호출
     */
    @GetMapping("/kling-quota")
    public KlingQuotaResponseDto getKlingQuota(
            @AuthenticationPrincipal Jwt jwt,
            @RequestParam(defaultValue = "false") boolean refresh
    ) {
        adminGuard.requireActiveAdmin(Long.valueOf(jwt.getSubject()));
        return klingAccountService.getQuota(refresh);
    }

    // ==========================================================================
    // 3. 전체 런타임 상태 진단 API
    // ==========================================================================

    /**
     * AI 연동, FFmpeg, 스토리지, 파이프라인 큐 상태를 한 번에 점검해 반환합니다. (ADMIN 전용)
     *
     * <p><strong>설계 의도(트랜잭션 미사용):</strong> FFmpeg 서브프로세스 실행, 로컬 Ollama HTTP 프로브,
     * 디스크 용량 스캔처럼 시간이 걸릴 수 있는 외부/OS 작업이 포함되어 있으므로
     * {@code @Transactional}을 붙이지 않아 HikariCP DB 커넥션을 불필요하게 점유하지 않습니다.
     */
    @GetMapping
    public SystemStatusResponseDto getSystemStatus(@AuthenticationPrincipal Jwt jwt) {
        Long actorId = Long.valueOf(jwt.getSubject());
        adminGuard.requireActiveAdmin(actorId);

        // [1] LLM 프로바이더 점검: 로컬 Ollama는 실제 /models 응답을 확인하고, 원격 호환 API는 키 존재 여부만 확인
        String llmProvider = blankToDefault(aiProperties.getLlm().getProvider(), "ollama").toLowerCase(Locale.ROOT);
        String llmModel = blankToDefault(aiProperties.getLlm().getModel(), "exaone3.5:7.8b");
        boolean llmConfigured = "ollama".equals(llmProvider)
                ? probeLocalOllama(aiProperties.getLlm().getBaseUrl())
                : isPresent(aiProperties.getLlm().getApiKey());

        // [2] Kling 모델 및 인증 모드 판정
        // Kling 4.0 계열(경로 기반 엔드포인트)은 Bearer API 키만 허용하며, 레거시 v1 계열은 JWT(Access/Secret) 또는 Bearer를 지원합니다.
        String klingModel = blankToDefault(aiProperties.getKling().getModel(), "kling-4.0");
        boolean klingPathBased = AiPipelineProperties.KlingProperties.isPathBasedModel(klingModel);
        boolean klingJwt = isPresent(aiProperties.getKling().getAccessKey())
                && isPresent(aiProperties.getKling().getSecretKey());
        boolean klingBearer = isPresent(aiProperties.getKling().getApiKey());
        boolean klingConfigured = klingPathBased ? klingBearer : (klingJwt || klingBearer);
        String klingAuthMode;
        if (klingPathBased) {
            // Kling 4.0에 레거시 Access/Secret 키만 넣은 운영 실수를 화면에서 바로 식별할 수 있도록 전용 코드 반환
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

        // [3] FFmpeg 바이너리·자막 폰트·Whisper 정렬 모델 준비 상태 점검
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

        // [4] 미디어 스토리지 디스크 사용량 및 BGM 프리셋·AI 맞춤 작곡 상태 점검
        var usage = storageService.inspectUsage();
        var storageStatus = new SystemStatusResponseDto.StorageStatus(
                usage.backend(),
                usage.location(),
                usage.totalBytes(),
                usage.usableBytes(),
                usage.uploadsBytes(),
                bgmAssetResolver.countReadyPresets(),
                bgmAssetResolver.describeActiveMode(),
                bgmAssetResolver.isMusicGenReady()
        );

        // [5] 파이프라인 작업 큐 현황 집계 (pipeline_jobs 상태별 카운트)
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

    // ==========================================================================
    // 4. 내부 헬퍼 — Ollama 로컬 프로브 및 문자열 보정
    // ==========================================================================

    /**
     * 로컬 호스트(루프백)에서 실행 중인 Ollama 서버의 {@code /models} 엔드포인트 응답을 경량 확인합니다.
     *
     * <p><strong>보안/성능 의도:</strong> 호스트가 루프백(127.0.0.1/localhost/::1)이 아닌 원격 사내 GPU 서버라면
     * 임의 HTTP 프로브를 보내지 않고 설정 존재({@code true})로 간주하여 불필요한 응답 지연과 SSRF 위험을 피합니다.
     */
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
            // 스레드 인터럽트 신호는 삼키지 않고 복원해 정상 종료/취소 흐름을 유지합니다.
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    /** null 또는 공백만 있는 문자열이 아닌지 확인합니다. */
    private static boolean isPresent(String s) {
        return s != null && !s.isBlank();
    }

    /** 값이 비어 있으면 지정된 기본값(fallback)을, 있으면 양끝 공백을 제거해 반환합니다. */
    private static String blankToDefault(String s, String fallback) {
        return isPresent(s) ? s.trim() : fallback;
    }
}
