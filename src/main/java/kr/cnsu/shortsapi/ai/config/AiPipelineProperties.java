package kr.cnsu.shortsapi.ai.config;

import java.math.BigDecimal;
import java.util.Locale;
import kr.cnsu.shortsapi.common.enums.VideoResolution;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * AI 파이프라인 전역 외부화 설정 바인딩 클래스 (`app.ai.*`).
 *
 * <h3>시스템 내 역할 및 아키텍처</h3>
 * <ul>
 *   <li><b>LLM / 영상 모드 분리</b>: {@code APP_LLM_MODE}(app.ai.llm.mode)를 {@code APP_AI_MODE}(app.ai.mode)와
 *       독립적으로 지정할 수 있도록 설계했습니다. 덕분에 Kling 유료 영상 API 키를 투입하기 전({@code APP_AI_MODE=stub})에도
 *       로컬 GPU Ollama({@code APP_LLM_MODE=live}, $0)만으로 S03 10항목 프롬프트 코치와 3안 기획을 실연동 테스트할 수 있습니다.</li>
 *   <li><b>Kling 네이티브 오디오 단일화</b>: 기존 외부 유료 TTS(Google Cloud TTS 등) 대신
 *       {@code lipsyncMode = "kling-native"}를 고정 사용해 Kling 4.0이 영상·한국어 음성·립싱크를 한 번에 생성합니다.</li>
 *   <li><b>설정 외부화 원칙</b>: 모델명·엔드포인트·API 키·타임아웃·단가 기준을 코드나 프롬프트에 하드코딩하지 않고
 *       환경변수 및 {@code application.yml}로 주입합니다(v2.13).</li>
 * </ul>
 *
 * <h3>연결 구성요소</h3>
 * {@link ScriptPlannerConfiguration}, {@link kr.cnsu.shortsapi.ai.adapter.LiveScriptPlannerAdapter},
 * Kling 영상 생성 어댑터, FFmpeg 후처리/자막 정렬 어댑터, 비용 추정 서비스가 이 빈을 주입받아 참조합니다.
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "app.ai")
public class AiPipelineProperties {

    // ==========================================================================
    // 1. 전역 AI 파이프라인 실행 모드 및 하위 설정 그룹
    // ==========================================================================

    /** 전체 파이프라인 기본 모드 — stub(GPU·외부 키 없이 로컬/CI E2E 동작) | live(로컬 Ollama + Kling 실연동) */
    private String mode = "stub";

    /** 음성·립싱크 방식 — kling-native 단일 확정 (별도 유료 외부 TTS 미사용, $0.00) */
    private String lipsyncMode = "kling-native";

    /** S03 프롬프트 코치 · S04 3안 기획 · S06 2차 수정용 LLM(Ollama / OpenAI 호환) 설정 */
    private LlmProperties llm = new LlmProperties();
    /** Kling 영상 생성 API(연속 멀티샷 / 단컷 재생성 / 단가 계산) 설정 */
    private KlingProperties kling = new KlingProperties();
    /** FFmpeg 영상 조립 · 로컬 Whisper/silencedetect 자막 자동 정렬 설정 */
    private FfmpegProperties ffmpeg = new FfmpegProperties();
    /** 배경음악(BGM) 외부 프리셋 디렉터리 설정 */
    private BgmProperties bgm = new BgmProperties();
    /** v7.0 방송 성우 보이스오버(Supertonic 3 ONNX CPU · $0 무료 로컬) 설정 */
    private TtsProperties tts = new TtsProperties();
    /** TVCF 모션 그래픽 엔진(Remotion 키네틱 타이포 + 학교 RTX 4090 RVM 인물 분리 + SFX · $0 로컬) 설정 */
    private TvcfProperties tvcf = new TvcfProperties();

    /**
     * 프롬프트 코치·3안 기획 LLM의 실효 실행 모드({@code "live"} 또는 {@code "stub"})를 계산합니다.
     *
     * <p>우선순위: {@code app.ai.llm.mode}(환경변수 {@code APP_LLM_MODE})가 비어 있지 않으면 최우선 적용하고,
     * 미지정 시 전역 {@code app.ai.mode}({@code APP_AI_MODE})로 폴백합니다.
     * 이 분리 구조 덕분에 영상 생성은 스텁($0)으로 두면서 로컬 GPU Ollama만 단독 실연동할 수 있습니다.</p>
     *
     * @return 소문자로 정규화된 실효 LLM 모드 (기본값 {@code "stub"})
     */
    public String resolveLlmMode() {
        if (llm != null && llm.getMode() != null && !llm.getMode().isBlank()) {
            return llm.getMode().trim().toLowerCase(Locale.ROOT);
        }
        return (mode != null && !mode.isBlank()) ? mode.trim().toLowerCase(Locale.ROOT) : "stub";
    }

    // ==========================================================================
    // 2. 로컬 GPU LLM (Ollama) 및 OpenAI 호환 엔드포인트 설정 (`app.ai.llm.*`)
    // ==========================================================================

    /**
     * S03 10슬롯 프롬프트 코치, S04 3안 시안 생성기, S06 2차 수정기에서 호출하는 LLM 접속 설정.
     */
    @Getter
    @Setter
    public static class LlmProperties {
        /** 비어 있으면 app.ai.mode를 따름 | live 지정 시 Kling과 독립적으로 LLM만 실연동 */
        private String mode = "";
        /** ollama (로컬 GPU 무료 기본값) | openai-compatible (vLLM / LM Studio / OpenAI 호환) */
        private String provider = "ollama";
        /** 기본값 127.0.0.1:11434/v1 — 외부 노출 금지, 로컬호스트 전용 바인딩 권장 */
        private String baseUrl = "http://127.0.0.1:11434/v1";
        /** VRAM 8GB 기본 선정: LG 한국어 특화 exaone3.5:7.8b (학교 RTX 4090 24GB 권장: qwen2.5:14b) */
        private String model = "exaone3.5:7.8b";
        /** $0 로컬 RTX 4090 멀티모달 Vision QA 모델 (완성 영상 키프레임 깨진 글자·구도·자막 가독성 자동 검수) */
        private String visionModel = "qwen2.5vl:7b";
        /** 완성 영상 자동 Vision QA 실행 여부 (로컬 Ollama live 모드일 때만 동작, $0 무료) */
        private boolean visionQaEnabled = true;
        /** Vision QA 단일 요청 타임아웃(초, 기본 60초) */
        private int visionTimeoutSeconds = 60;
        /** Ollama 로컬 실행 시 공란 가능, 외부 OpenAI 호환 서버 사용 시 Bearer 키 입력 */
        private String apiKey = "";
        /** Cloudflare 무료 플랜 응답 제한(약 100초)보다 먼저 끝나도록 90초 (넘기면 524 대신 안내 오류를 돌려줌) */
        private int timeoutSeconds = 90;
        /** 프롬프트 보완 인터뷰 최대 질문 턴 수 (무한 루프 방지) */
        private int maxInterviewTurns = 5;
    }

    // ==========================================================================
    // 3. Kling 4.0 영상 생성 API · 모델 라우팅 · 단가 설정 (`app.ai.kling.*`)
    // ==========================================================================

    /**
     * Kling 영상 생성 API 호출, 폴링 타임아웃, 연속 멀티샷 모드 및 해상도별 모델 승격·단가 정책을 관리합니다.
     */
    @Getter
    @Setter
    public static class KlingProperties {
        /** Kling 4.0 / 4.0 Flash 공식 Bearer API Key */
        private String apiKey = "";
        /** 중국 외 글로벌 공식 엔드포인트 */
        private String baseUrl = "https://api-singapore.klingai.com";
        /** 기본 kling-4.0 (720p/1080p 풀지원) | 저비용 테스트 kling-4.0-flash (720p 전용 · 0.6 Units/초) */
        private String model = "kling-4.0";
        /** 비동기 영상 생성 태스크 상태 폴링 간격(밀리초, 기본 5초) */
        private long pollIntervalMs = 5000L;
        /** 5초 × 120회 = 최대 10분 대기 (1080p·혼잡 시간대 대비, 좀비 잡 판정 15분보다 짧게 유지) */
        private int maxPollAttempts = 120;
        /** 단건 HTTP 요청(태스크 생성/조회/다운로드) 타임아웃(초) */
        private int timeoutSeconds = 60;
        /** 한 요청에서 동시에 생성할 컷 수 (Kling 계정 동시 생성 한도 5건보다 작게, 1이면 순서대로 생성) */
        private int maxParallelCuts = 3;
        /**
         * Kling 4.0 연속 멀티샷 생성 활성화 여부 (기본 true, v2.17).
         * - true: 5초 단위 쪼개기 끊김을 없애기 위해 Kling 4.0(최대 30초)/Flash(최대 20초, 30초 시 15초×2막)이
         *   전체 흐름을 한 번의 연속 멀티샷으로 생성하고, FFmpeg로 5초 슬라이스를 저장해 S06 구간별 부분 재생성을 유지합니다.
         * - false: 기존 5초 컷별 개별 생성(최대 3병렬) 모드로 동작합니다.
         */
        private boolean continuousMode = true;
        /** SSRF 방어: 운영에서는 반드시 false. 로컬 Mock HTTP 테스트에서만 true 허용 */
        private boolean allowPrivateDownloadUrls = false;

        /** 요청 해상도·실효 모델 기준 1회 Kling API 호출로 생성 가능한 최대 연속 초수 (Kling 4.5=45초, Kling 4.0=30초, Flash=20초, 레거시=5초) */
        public int resolveMaxSingleClipSec(VideoResolution resolution) {
            return resolveMaxSingleClipSec(resolution, null);
        }

        /** 요청별 선택 모델({@code requestedModel})을 반영한 1회 Kling API 호출 최대 연속 초수를 반환합니다. */
        public int resolveMaxSingleClipSec(VideoResolution resolution, String requestedModel) {
            String effective = resolveEffectiveModel(resolution, requestedModel);
            if (!isPathBasedModel(effective)) {
                return 5;
            }
            if (isKling45Model(effective)) {
                return 45;
            }
            return isFlashModel(effective) ? 20 : 30;
        }

        /** 신규 경로 기반 모델(/text-to-video/{model}, /omni-video/{model}, /image-to-video/{model}, GET /tasks) 여부 판별 */
        public static boolean isPathBasedModel(String modelName) {
            if (modelName == null || modelName.isBlank()) {
                return true;
            }
            String m = modelName.trim().toLowerCase(Locale.ROOT);
            return m.startsWith("kling-4.")
                    || m.startsWith("kling-3.")
                    || m.startsWith("kling-2.");
        }

        /**
         * Kling 4.5 계열({@code kling-4.5-preview}, {@code kling-4.5-preview-draft}) 여부 판별.
         * Kling 4.5 Preview는 참조 이미지 요청 시 {@code /image-to-video/kling-4.5-preview} 경로를 사용하고,
         * 480p(Draft 0.42 Units/s) · 1080p(1.57 Units/s) 해상도와 최대 45초 단일 패스를 지원합니다.
         */
        public static boolean isKling45Model(String modelName) {
            return modelName != null && modelName.trim().toLowerCase(Locale.ROOT).startsWith("kling-4.5");
        }

        /** Kling 4.5 480p 저비용 초안 모드({@code kling-4.5-preview-draft}) 여부 판별. */
        public static boolean isKling45DraftModel(String modelName) {
            return modelName != null && "kling-4.5-preview-draft".equalsIgnoreCase(modelName.trim());
        }

        /** 내부 선택 코드({@code kling-4.5-preview-draft})를 실제 Kling API 경로 모델명({@code kling-4.5-preview})으로 변환합니다. */
        public static String toApiModelName(String modelName) {
            if (modelName == null || modelName.isBlank()) {
                return "kling-4.0";
            }
            if (isKling45DraftModel(modelName)) {
                return "kling-4.5-preview";
            }
            return modelName.trim();
        }

        /** 사용자 요청으로 허용되는 화이트리스트 모델 코드만 통과시켜 정규화합니다 (미지원·공란이면 null 반환). */
        public static String normalizeRequestedModel(String requestedModel) {
            if (requestedModel == null || requestedModel.isBlank()) {
                return null;
            }
            String m = requestedModel.trim().toLowerCase(Locale.ROOT);
            return switch (m) {
                case "kling-4.0", "kling-4.0-flash", "kling-4.5-preview", "kling-4.5-preview-draft" -> m;
                default -> null;
            };
        }

        /**
         * 모델명이 경량 저비용 Flash 계열(예: {@code kling-4.0-flash})인지 판별합니다.
         * Flash 모델은 720p 전용이며 1회 연속 생성 상한이 20초로 제한됩니다.
         */
        public static boolean isFlashModel(String modelName) {
            return modelName != null && modelName.trim().toLowerCase(Locale.ROOT).contains("flash");
        }

        /**
         * 요청 해상도를 반영한 실제 호출 모델명을 결정합니다.
         * - kling-4.0-flash는 720p 전용이므로 1080p 요청 시 자동으로 kling-4.0으로 승격해 400 오류를 방지합니다.
         */
        public String resolveEffectiveModel(VideoResolution resolution) {
            return resolveEffectiveModel(resolution, null);
        }

        /** 요청별 선택 모델({@code requestedModel})과 해상도를 반영한 실효 모델 코드를 결정합니다. */
        public String resolveEffectiveModel(VideoResolution resolution, String requestedModel) {
            String normalizedReq = normalizeRequestedModel(requestedModel);
            String raw = normalizedReq != null
                    ? normalizedReq
                    : ((model == null || model.isBlank()) ? "kling-4.0" : model.trim());
            if (isFlashModel(raw) && resolution == VideoResolution.P1080 && normalizedReq == null) {
                return "kling-4.0";
            }
            return raw;
        }

        /**
         * Kling 공식 API 단가표(2026-12 실측) 기준 초당 USD 단가를 반환합니다.
         * - kling-4.5-preview-draft (480p): 0.42 Units/s ($0.066/s)
         * - kling-4.0-flash (720p): 0.60 Units/s ($0.094/s)
         * - kling-4.0 (720p): 1.00 Unit/s ($0.157/s) | (1080p): 1.50 Units/s ($0.235/s)
         * - kling-4.5-preview (1080p): 1.57 Units/s ($0.246/s)
         * - 레거시 kling-v*: 720p $0.084/s | 1080p $0.118/s
         */
        public BigDecimal ratePerSecUsd(VideoResolution resolution) {
            return ratePerSecUsd(resolution, null);
        }

        /** 요청별 선택 모델({@code requestedModel})과 해상도를 반영한 초당 USD 단가를 반환합니다. */
        public BigDecimal ratePerSecUsd(VideoResolution resolution, String requestedModel) {
            String effective = resolveEffectiveModel(resolution, requestedModel);
            if (!isPathBasedModel(effective)) {
                return resolution == VideoResolution.P1080
                        ? new BigDecimal("0.118")
                        : new BigDecimal("0.084");
            }
            if (isKling45DraftModel(effective)) {
                return new BigDecimal("0.066");
            }
            if (isKling45Model(effective)) {
                return new BigDecimal("0.246");
            }
            if (isFlashModel(effective)) {
                return new BigDecimal("0.094");
            }
            return resolution == VideoResolution.P1080
                    ? new BigDecimal("0.235")
                    : new BigDecimal("0.157");
        }
    }

    // ==========================================================================
    // 4. FFmpeg 영상 조립 · 자막 자동 정렬 · BGM 프리셋 설정
    // ==========================================================================

    /**
     * 로컬 FFmpeg 바이너리, 한글 자막 폰트, 그리고 $0 무료 자막 타임코드 정렬(Whisper / silencedetect) 설정.
     */
    @Getter
    @Setter
    public static class FfmpegProperties {
        /** 실행할 FFmpeg 바이너리 경로 또는 PATH 등록 명령어명 */
        private String binary = "ffmpeg";
        /** 번들 한글 시네마·TVCF 폰트 디렉터리 (Pretendard, GowunBatang, BlackHanSans) */
        private String fontDir = "";
        /** 워터마크·엔딩카드용 대표 한글 폰트 파일 경로(미지정 시 번들 폰트 자동 탐색) */
        private String fontPath = "";
        /** 선택: FFmpeg 9.1 내장 whisper.cpp 필터용 로컬 ggml 모델 경로 (예: models/whisper/ggml-small.bin, $0 무료) */
        private String whisperModelPath = "";
        /** 선택: 로컬/사내 GPU whisper.cpp HTTP 서버 엔드포인트 (예: http://whisper:8000/inference, $0 무료 · Docker 환경 권장) */
        private String whisperApiUrl = "";
        /** whisper.cpp GPU 가속 사용 여부 (학교 RTX GPU PC에서 기본 true) */
        private boolean whisperUseGpu = true;
        /** 실영상 생성 시 음성 대역 감지(silencedetect) 또는 로컬 Whisper로 자막 타임코드 자동 정렬 ($0) */
        private boolean autoAlignSubtitles = true;
    }

    /**
     * 배경음악(BGM) 오디오 파일 저장 위치 및 로컬 GPU AI 작곡(MusicGen) 설정 (`app.ai.bgm.*`).
     */
    @Getter
    @Setter
    public static class BgmProperties {
        /** 선택: 외부 MP3/WAV BGM 디렉터리(campus_bright.mp3 등). 미지정 시 uploads/bgm 자동 생성 루프 사용 */
        private String dir = "";
        /** 선택(Linux Docker GPU 서버 권장): 로컬/사내 GPU MusicGen HTTP 엔드포인트 (예: http://musicgen:8001/generate, $0 무료) */
        private String apiUrl = "";
        /** MusicGen HTTP 작곡 요청 타임아웃(초, 기본 90초) */
        private int timeoutSeconds = 90;
    }

    /**
     * v1.0.5 방송 성우 보이스오버(RTX 4090 Qwen3-TTS 1.7B GPU + Supertonic 3 CPU 폴백 · $0 무료 로컬) 설정 (`app.ai.tts.*`).
     */
    @Getter
    @Setter
    public static class TtsProperties {
        /** 로컬/Docker 방송 성우 TTS HTTP 엔드포인트 (예: http://tts-worker:8105 · 미지정 시 Kling 네이티브 음성 자동 폴백) */
        private String apiUrl = "";
        /** TTS HTTP 합성 타임아웃(초, 기본 120초 — GPU 콜드 로드 및 6컷 연속 합성 여유) */
        private int timeoutSeconds = 120;
        /** 방송 성우 기본 보이스 ID (supertonic_f1: 밝은 여성 · supertonic_f2: 차분한 여성 · supertonic_m1: 신뢰감 남성 · supertonic_m2: 에너제틱 남성) */
        private String defaultVoice = "supertonic_f1";
    }

    /**
     * TVCF 모션 그래픽 엔진(Remotion + 학교 RTX 4090 RobustVideoMatting + 방송 효과음 · $0 무료) 설정 (`app.ai.tvcf.*`).
     */
    @Getter
    @Setter
    public static class TvcfProperties {
        /** 로컬/Docker Remotion 모션 타이포 렌더러 HTTP 엔드포인트 (예: http://remotion-worker:8103) */
        private String remotionApiUrl = "";
        /** 로컬/Docker 학교 RTX 4090 RobustVideoMatting 인물 분리 사이드카 HTTP 엔드포인트 (예: http://rvm-worker:8102) */
        private String rvmApiUrl = "";
        /** 모션 오버레이/매팅 요청 타임아웃(초, 기본 180초) */
        private int timeoutSeconds = 180;
        /** TVCF 타이포·컷 전환 시 내장 CC0 방송 효과음(Whoosh/Pop/Impact) 자동 믹싱 여부 */
        private boolean sfxEnabled = true;
        /** v3.0 원패스 시네마 컬러 그레이딩 기본 룩 (auto | clean_campus | warm_golden | cinema_2383 | vibrant_pop | none) */
        private String defaultColorLook = "auto";
        /** v3.0 방송 성우 보이스 EQ·디에서·컴프레서 자동 마스터링 여부 ($0 FFmpeg) */
        private boolean voiceMasteringEnabled = true;
        /** v3.0 720p Kling 생성본을 최종 마스터링 시 Lanczos + CAS로 1080p 고선명 업스케일링 여부 ($0 · 크레딧 절감 + 1080p 타이포) */
        private boolean upscaleTo1080p = true;
        /** v3.0 Phase 3C: 학교 RTX 4090 로컬 MMAudio 44.1kHz Video-to-Audio 현장 Foley 사이드카 HTTP 엔드포인트 ($0) */
        private String foleyApiUrl = "";
        /** v3.0 Phase 3C: MMAudio 현장 Foley 자동 믹싱 활성화 여부 */
        private boolean foleyEnabled = true;
        /** v6.2: 내부 AI/렌더 사이드카(Remotion·RVM·MMAudio·MusicGen) 공용 인증 토큰 (X-Internal-Worker-Token) */
        private String internalWorkerToken = "";
    }
}
