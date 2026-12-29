package kr.cnsu.shortsapi.admin.dto;

/**
 * S08 관리자 시스템 런타임 진단 응답 DTO (v2.13).
 *
 * <ul>
 *   <li>연결 화면/API: S08 시스템 상태·AI 연동 진단 패널 → {@code GET /api/v1/admin/system-status}</li>
 *   <li>생성 주체: {@code AdminSystemStatusController#getSystemStatus}</li>
 *   <li>보안 규칙: API 키 원문·접두사·비밀번호 등 민감 시크릿은 절대 포함하지 않고 연결/설정 여부(boolean)와 모드명만 반환합니다.</li>
 * </ul>
 *
 * @param appVersion    백엔드 배포 버전 문자열 (SemVer, 예: "v1.0.4")
 * @param serverTimeKst 응답 생성 시점의 서버 KST 시각 ("yyyy-MM-dd HH:mm:ss")
 * @param javaVersion   실행 중인 JVM 버전
 * @param aiMode        전체 AI 파이프라인 실행 모드 ({@code stub} | {@code live})
 * @param lipsyncMode   음성·립싱크 처리 방식 (단일 확정: {@code kling-native})
 * @param providers     LLM 및 Kling 영상 생성 프로바이더 연결·설정 요약
 * @param ffmpeg        FFmpeg 바이너리·한글 폰트·Whisper 자막 정렬 준비 상태
 * @param storage       미디어 스토리지 백엔드·디스크 여유 용량·BGM 프리셋 수
 * @param scheduler     백그라운드 스케줄러 활성화 여부 및 파이프라인 작업 큐 상태별 건수
 * @param studio        v4.1 RTX 4090 시네마 TVCF 스튜디오 엔진(Remotion·RVM·MMAudio·Vision QA·1080p CAS) 실시간 상태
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
        SchedulerStatus scheduler,
        StudioStatus studio
) {
    /** 기존 9-인자 호환 생성자. */
    public SystemStatusResponseDto(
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
        this(appVersion, serverTimeKst, javaVersion, aiMode, lipsyncMode, providers, ffmpeg, storage, scheduler, null);
    }
    /**
     * AI 모델 프로바이더(로컬 GPU LLM / Kling 영상 생성) 구성 및 연결 상태.
     *
     * @param llmProvider           LLM 제공자 유형 ({@code ollama} | {@code openai-compatible})
     * @param llmModel              설정된 LLM 모델 식별자 (예: {@code exaone3.5:7.8b})
     * @param llmConfigured         로컬 Ollama 응답 성공 또는 원격 API 키 설정 여부
     * @param llmMode               실제 적용되는 LLM 실행 모드 ({@code stub} | {@code live})
     * @param klingConfigured       선택된 Kling 모델에 맞는 유효 인증 키 설정 여부
     * @param klingAuthMode         인증 방식 판정 ({@code bearer} | {@code jwt} | {@code legacy-jwt-unsupported} | {@code none})
     * @param klingModel            설정된 Kling 모델명 (예: {@code kling-4.0}, {@code kling-4.0-flash})
     * @param nativeAudioMode       네이티브 오디오·립싱크 모드
     * @param klingContinuousMode   연속 멀티샷 생성 모드 활성화 여부
     * @param klingMaxSingleClipSec 720p 기준 단일 클립 최대 생성 길이(초)
     */
    public record ProviderStatus(
            String llmProvider,
            String llmModel,
            boolean llmConfigured,
            String llmMode,
            boolean klingConfigured,
            String klingAuthMode,
            String klingModel,
            String nativeAudioMode,
            boolean klingContinuousMode,
            int klingMaxSingleClipSec
    ) {}

    /**
     * 영상 합성(FFmpeg) 및 자막 타이밍 정렬(Whisper/VAD) 런타임 상태.
     *
     * @param available         FFmpeg 바이너리 실행 가능 여부
     * @param binary            설정된 FFmpeg 실행 명령어/경로
     * @param version           감지된 FFmpeg 버전 문자열
     * @param fontPath          자막/워터마크 렌더링에 사용할 한글 폰트 파일 경로
     * @param fontExists        해당 폰트 파일의 실제 존재 여부
     * @param subtitleAlignMode 현재 활성화된 자막 자동 정렬 방식 설명
     * @param whisperModelReady 로컬 whisper.cpp ggml 모델 파일 준비 완료 여부
     */
    public record FfmpegStatus(
            boolean available,
            String binary,
            String version,
            String fontPath,
            boolean fontExists,
            String subtitleAlignMode,
            boolean whisperModelReady
    ) {}

    /**
     * 업로드 이미지·합성 영상·BGM 파일이 저장되는 스토리지 현황.
     *
     * @param backend       스토리지 구현체 유형 (예: {@code local})
     * @param location      저장 디렉터리 경로 또는 버킷 위치
     * @param totalBytes    파티션 전체 용량(바이트)
     * @param usableBytes   현재 사용 가능한 여유 용량(바이트)
     * @param uploadsBytes  업로드·생성 미디어가 점유 중인 용량(바이트)
     * @param bgmReadyCount 즉시 합성 가능한 BGM 프리셋 파일 개수
     */
    public record StorageStatus(
            String backend,
            String location,
            long totalBytes,
            long usableBytes,
            long uploadsBytes,
            int bgmReadyCount,
            String bgmGenerationMode,
            boolean bgmAiReady
    ) {
        /** 기존 6-인자 호환 생성자. */
        public StorageStatus(
                String backend, String location, long totalBytes,
                long usableBytes, long uploadsBytes, int bgmReadyCount
        ) {
            this(backend, location, totalBytes, usableBytes, uploadsBytes, bgmReadyCount, "procedural", false);
        }
    }

    /**
     * 비동기 파이프라인 워커 스케줄러 및 {@code pipeline_jobs} 큐 현황.
     *
     * @param enabled     스케줄러 활성화 여부 ({@code app.scheduler.enabled})
     * @param queuedJobs  대기 중({@code QUEUED}) 파이프라인 작업 건수
     * @param runningJobs 실행 중({@code RUNNING}) 파이프라인 작업 건수
     * @param failedJobs  실패({@code FAILED}) 상태 작업 건수
     * @param doneJobs    완료({@code DONE}) 상태 작업 건수
     */
    public record SchedulerStatus(
            boolean enabled,
            long queuedJobs,
            long runningJobs,
            long failedJobs,
            long doneJobs
    ) {}

    /**
     * v4.1 RTX 4090 무료($0) 시네마 TVCF 후반·검수 엔진 9종 실시간 상태.
     *
     * @param remotionConfigured  Remotion 모션그래픽 워커 URL 설정 여부
     * @param remotionReady       Remotion `/health` 실시간 응답 성공 여부
     * @param rvmConfigured       RVM 인물 전경 분리 워커 URL 설정 여부
     * @param rvmReady            RVM `/health` 실시간 응답 성공 여부
     * @param foleyConfigured     MMAudio 44.1kHz Foley 워커 URL 설정 여부
     * @param foleyReady          MMAudio `/health` 실시간 응답 성공 여부
     * @param foleyEnabled        MMAudio 자동 Foley 믹싱 활성화 여부
     * @param visionQaEnabled     Vision + 수험생/심사위원 매력도 자동 QA 활성화 여부
     * @param visionQaReady       로컬 Ollama 연결 기반 Vision QA 실행 준비 여부
     * @param visionModel         설정된 멀티모달 Vision 모델명 (예: {@code qwen2.5vl:7b})
     * @param upscale1080pEnabled 720p→1080p Lanczos + CAS 고선명 마스터링 활성화 여부
     * @param defaultColorLook    기본 시네마 컬러 그레이딩 룩 ({@code auto} 등)
     * @param sfxEnabled          방송 SFX 자동 믹싱 활성화 여부
     * @param contestPresetCount  활성 공모전 대상급 시나리오 프리셋 개수
     */
    public record StudioStatus(
            boolean remotionConfigured,
            boolean remotionReady,
            boolean rvmConfigured,
            boolean rvmReady,
            boolean foleyConfigured,
            boolean foleyReady,
            boolean foleyEnabled,
            boolean visionQaEnabled,
            boolean visionQaReady,
            String visionModel,
            boolean upscale1080pEnabled,
            String defaultColorLook,
            boolean sfxEnabled,
            long contestPresetCount,
            boolean ttsVoiceoverConfigured,
            boolean ttsVoiceoverReady
    ) {
        /** 기존 14-인자 호환 생성자. */
        public StudioStatus(
                boolean remotionConfigured, boolean remotionReady,
                boolean rvmConfigured, boolean rvmReady,
                boolean foleyConfigured, boolean foleyReady, boolean foleyEnabled,
                boolean visionQaEnabled, boolean visionQaReady, String visionModel,
                boolean upscale1080pEnabled, String defaultColorLook,
                boolean sfxEnabled, long contestPresetCount
        ) {
            this(remotionConfigured, remotionReady, rvmConfigured, rvmReady,
                    foleyConfigured, foleyReady, foleyEnabled,
                    visionQaEnabled, visionQaReady, visionModel,
                    upscale1080pEnabled, defaultColorLook, sfxEnabled, contestPresetCount,
                    false, false);
        }
    }
}
