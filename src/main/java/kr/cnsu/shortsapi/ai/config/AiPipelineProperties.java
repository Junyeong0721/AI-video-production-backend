package kr.cnsu.shortsapi.ai.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * AI 파이프라인 · Kling · FFmpeg 외부화 설정 (app.ai.*).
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

    private KlingProperties kling = new KlingProperties();
    private FfmpegProperties ffmpeg = new FfmpegProperties();

    @Getter
    @Setter
    public static class KlingProperties {
        private String apiKey = "";
        private String baseUrl = "https://api.klingai.com";
        private String model = "";
    }

    @Getter
    @Setter
    public static class FfmpegProperties {
        private String binary = "ffmpeg";
        private String fontPath = "";
    }
}
