package kr.cnsu.shortsapi.ai.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * AI 파이프라인 · Gemini · Kling · Google Cloud TTS · FFmpeg · BGM 외부화 설정 (app.ai.*).
 * - 모델명·키·립싱크 방식은 프롬프트나 코드에 하드코딩하지 않고 이 설정에서 주입합니다.
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "app.ai")
public class AiPipelineProperties {

    /** stub (키 없이 전체 E2E 동작) | live (실외부 API 호출) */
    private String mode = "stub";

    /** kling-native | tts-lipsync */
    private String lipsyncMode = "kling-native";

    private GeminiProperties gemini = new GeminiProperties();
    private KlingProperties kling = new KlingProperties();
    private TtsProperties tts = new TtsProperties();
    private FfmpegProperties ffmpeg = new FfmpegProperties();
    private BgmProperties bgm = new BgmProperties();

    @Getter
    @Setter
    public static class GeminiProperties {
        private String apiKey = "";
        private String baseUrl = "https://generativelanguage.googleapis.com";
        private String model = "gemini-2.5-flash";
        private int timeoutSeconds = 45;
    }

    @Getter
    @Setter
    public static class KlingProperties {
        /** Bearer 토큰 또는 프록시/fal.ai 키 */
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
    public static class TtsProperties {
        /** Google Cloud TTS API 키 (비워두면 gemini.apiKey 공용 폴백) */
        private String apiKey = "";
        private String baseUrl = "https://texttospeech.googleapis.com";
        private int timeoutSeconds = 30;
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
