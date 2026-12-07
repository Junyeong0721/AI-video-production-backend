package kr.cnsu.shortsapi.admin.dto;

/**
 * S08 관리자 시스템 런타임 진단 응답 DTO.
 * - API 키 원문·접두사 등 민감 시크릿은 절대 포함하지 않고 boolean 설정 여부만 반환합니다.
 */
public record SystemStatusResponseDto(
        String appVersion,
        String serverTimeKst,
        String javaVersion,
        String aiMode,
        String lipsyncMode,
        ProviderStatus providers,
        FfmpegStatus ffmpeg,
        StorageStatus storage,
        SchedulerStatus scheduler
) {
    public record ProviderStatus(
            boolean geminiConfigured,
            String geminiModel,
            boolean klingConfigured,
            String klingAuthMode,
            String klingModel,
            boolean ttsConfigured
    ) {}

    public record FfmpegStatus(
            boolean available,
            String binary,
            String version,
            String fontPath,
            boolean fontExists
    ) {}

    public record StorageStatus(
            String backend,
            String location,
            long totalBytes,
            long usableBytes,
            long uploadsBytes,
            int bgmReadyCount
    ) {}

    public record SchedulerStatus(
            boolean enabled,
            long queuedJobs,
            long runningJobs,
            long failedJobs,
            long doneJobs
    ) {}
}
