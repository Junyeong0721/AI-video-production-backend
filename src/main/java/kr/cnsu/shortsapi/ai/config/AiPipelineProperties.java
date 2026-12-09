package kr.cnsu.shortsapi.ai.config;

import java.util.Locale;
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
        private int timeoutSeconds = 120;
        /** 프롬프트 보완 인터뷰 최대 질문 턴 수 (무한 루프 방지) */
        private int maxInterviewTurns = 5;
    }

    @Getter
    @Setter
    public static class KlingProperties {
        /** Bearer 토큰 또는 프록시 키 */
        private String apiKey = "";
        /** Kling 공식 API Access Key / Secret Key (HS256 JWT 서명용, 설정 시 우선 사용) */
        private String accessKey = "";
        private String secretKey = "";
        private String baseUrl = "https://api.klingai.com";
        private String model = "kling-v2-master";
        private long pollIntervalMs = 5000L;
        private int maxPollAttempts = 72;
        private int timeoutSeconds = 60;
        /** SSRF 방어: 운영에서는 반드시 false. 로컬 Mock HTTP 테스트에서만 true 허용 */
        private boolean allowPrivateDownloadUrls = false;
    }

    @Getter
    @Setter
    public static class FfmpegProperties {
        private String binary = "ffmpeg";
        private String fontPath = "";
    }

    @Getter
    @Setter
    public static class BgmProperties {
        /** 선택: 외부 MP3/WAV BGM 디렉터리(campus_bright.mp3 등). 미지정 시 uploads/bgm 자동 생성 루프 사용 */
        private String dir = "";
    }
}
