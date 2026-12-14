package kr.cnsu.shortsapi.ai.config;

import java.math.BigDecimal;
import java.util.Locale;
import kr.cnsu.shortsapi.common.enums.VideoResolution;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * AI 파이프라인 · 로컬 GPU LLM(Ollama / OpenAI 호환) · Kling 네이티브 음성/영상 · FFmpeg · BGM 외부화 설정 (app.ai.*).
 * - 모델명·엔드포인트·키는 프롬프트나 코드에 하드코딩하지 않고 환경변수·설정으로 주입합니다 (v2.13).
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "app.ai")
public class AiPipelineProperties {

    /** stub (GPU/외부 키 없이 로컬·CI E2E 동작) | live (로컬 GPU Ollama + Kling API 실연동) */
    private String mode = "stub";

    /** kling-native 단일 확정 (별도 유료 외부 TTS 미사용) */
    private String lipsyncMode = "kling-native";

    private LlmProperties llm = new LlmProperties();
    private KlingProperties kling = new KlingProperties();
    private FfmpegProperties ffmpeg = new FfmpegProperties();
    private BgmProperties bgm = new BgmProperties();

    /**
     * 프롬프트 코치·3안 기획 LLM의 실효 모드를 반환합니다.
     * - app.ai.llm.mode(APP_LLM_MODE)가 설정되어 있으면 이를 우선 적용하고, 비어 있으면 app.ai.mode(APP_AI_MODE)를 따릅니다.
     * - 덕분에 Kling 키 투입 전(APP_AI_MODE=stub)에도 APP_LLM_MODE=live로 로컬 GPU Ollama만 단독 실연동 테스트할 수 있습니다.
     */
    public String resolveLlmMode() {
        if (llm != null && llm.getMode() != null && !llm.getMode().isBlank()) {
            return llm.getMode().trim().toLowerCase(Locale.ROOT);
        }
        return (mode != null && !mode.isBlank()) ? mode.trim().toLowerCase(Locale.ROOT) : "stub";
    }

    @Getter
    @Setter
    public static class LlmProperties {
        /** 비어 있으면 app.ai.mode를 따름 | live 지정 시 Kling과 독립적으로 LLM만 실연동 */
        private String mode = "";
        /** ollama (로컬 GPU 무료 기본값) | openai-compatible (vLLM / LM Studio / OpenAI 호환) */
        private String provider = "ollama";
        /** 기본값 127.0.0.1:11434/v1 — 외부 노출 금지, 로컬호스트 전용 바인딩 권장 */
        private String baseUrl = "http://127.0.0.1:11434/v1";
        /** VRAM 8GB 기본 선정: LG 한국어 특화 exaone3.5:7.8b (대안: qwen2.5:7b / VRAM 16GB+: exaone3.5:32b·qwen2.5:14b) */
        private String model = "exaone3.5:7.8b";
        /** Ollama 로컬 실행 시 공란 가능, 외부 OpenAI 호환 서버 사용 시 Bearer 키 입력 */
        private String apiKey = "";
        /** Cloudflare 무료 플랜 응답 제한(약 100초)보다 먼저 끝나도록 90초 (넘기면 524 대신 안내 오류를 돌려줌) */
        private int timeoutSeconds = 90;
        /** 프롬프트 보완 인터뷰 최대 질문 턴 수 (무한 루프 방지) */
        private int maxInterviewTurns = 5;
    }

    @Getter
    @Setter
    public static class KlingProperties {
        /** 신규 Kling API Key (Authorization: Bearer <key> — Kling 4.0 / 4.0 Flash 및 전 모델 공식 인증) */
        private String apiKey = "";
        /** 레거시 Access Key / Secret Key (구 /v1/ 경로 전용 HS256 JWT 서명용) */
        private String accessKey = "";
        private String secretKey = "";
        /** 중국 외 글로벌 공식 엔드포인트 (api.klingai.com → api-singapore.klingai.com 이전 완료) */
        private String baseUrl = "https://api-singapore.klingai.com";
        /** 기본 kling-4.0 (720p/1080p 풀지원) | 저비용 테스트 kling-4.0-flash (720p 전용 · 0.6 Units/초) | 레거시 kling-v2-master */
        private String model = "kling-4.0";
        private long pollIntervalMs = 5000L;
        /** 5초 × 120회 = 최대 10분 대기 (1080p·혼잡 시간대 대비, 좀비 잡 판정 15분보다 짧게 유지) */
        private int maxPollAttempts = 120;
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

        /** 요청 해상도·실효 모델 기준 1회 Kling API 호출로 생성 가능한 최대 연속 초수 (Kling 4.0=30초, Flash=20초, 레거시=5초) */
        public int resolveMaxSingleClipSec(VideoResolution resolution) {
            String effective = resolveEffectiveModel(resolution);
            if (!isPathBasedModel(effective)) {
                return 5;
            }
            return isFlashModel(effective) ? 20 : 30;
        }

        /** 신규 경로 기반 모델(/text-to-video/{model}, /omni-video/{model}, GET /tasks) 여부 판별 */
        public static boolean isPathBasedModel(String modelName) {
            if (modelName == null || modelName.isBlank()) {
                return true;
            }
            String m = modelName.trim().toLowerCase(Locale.ROOT);
            return m.startsWith("kling-4.")
                    || m.startsWith("kling-3.")
                    || m.startsWith("kling-2.");
        }

        public static boolean isFlashModel(String modelName) {
            return modelName != null && modelName.trim().toLowerCase(Locale.ROOT).contains("flash");
        }

        /**
         * 요청 해상도를 반영한 실제 호출 모델명을 결정합니다.
         * - kling-4.0-flash는 720p 전용이므로 1080p 요청 시 자동으로 kling-4.0으로 승격해 400 오류를 방지합니다.
         */
        public String resolveEffectiveModel(VideoResolution resolution) {
            String raw = (model == null || model.isBlank()) ? "kling-4.0" : model.trim();
            if (isFlashModel(raw) && resolution == VideoResolution.P1080) {
                return "kling-4.0";
            }
            return raw;
        }

        /**
         * Kling 공식 API 단가표(2026-12 실측) 기준 초당 USD 단가를 반환합니다.
         * - kling-4.0-flash (720p): 0.6 Units/s ($0.094/s)
         * - kling-4.0 (720p): 1.0 Unit/s ($0.157/s) | (1080p): 1.5 Units/s ($0.235/s)
         * - 레거시 kling-v*: 720p $0.084/s | 1080p $0.118/s
         */
        public BigDecimal ratePerSecUsd(VideoResolution resolution) {
            String effective = resolveEffectiveModel(resolution);
            if (!isPathBasedModel(effective)) {
                return resolution == VideoResolution.P1080
                        ? new BigDecimal("0.118")
                        : new BigDecimal("0.084");
            }
            if (isFlashModel(effective)) {
                return new BigDecimal("0.094");
            }
            return resolution == VideoResolution.P1080
                    ? new BigDecimal("0.235")
                    : new BigDecimal("0.157");
        }
    }

    @Getter
    @Setter
    public static class FfmpegProperties {
        private String binary = "ffmpeg";
        private String fontPath = "";
        /** 선택: FFmpeg 9.1 내장 whisper.cpp 필터용 로컬 ggml 모델 경로 (예: models/whisper/ggml-small.bin, $0 무료) */
        private String whisperModelPath = "";
        /** whisper.cpp GPU 가속 사용 여부 (학교 RTX GPU PC에서 기본 true) */
        private boolean whisperUseGpu = true;
        /** 실영상 생성 시 음성 대역 감지(silencedetect) 또는 로컬 Whisper로 자막 타임코드 자동 정렬 ($0) */
        private boolean autoAlignSubtitles = true;
    }

    @Getter
    @Setter
    public static class BgmProperties {
        /** 선택: 외부 MP3/WAV BGM 디렉터리(campus_bright.mp3 등). 미지정 시 uploads/bgm 자동 생성 루프 사용 */
        private String dir = "";
    }
}
