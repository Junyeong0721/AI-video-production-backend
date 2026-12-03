package kr.cnsu.shortsapi.common.config;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app.cors")
public record CorsProperties(List<String> allowedOrigins) {

    public List<String> resolvedOriginPatterns() {
        if (allowedOrigins == null || allowedOrigins.isEmpty()) {
            return List.of(
                    "http://localhost:3000",
                    "https://admission-shorts-studio.vercel.app",
                    "https://*.vercel.app"
            );
        }
        return allowedOrigins;
    }
}
