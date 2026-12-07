package kr.cnsu.shortsapi.common.config;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app.cors")
public record CorsProperties(List<String> allowedOrigins, String extraOrigins) {

    public List<String> resolvedOriginPatterns() {
        List<String> origins = new ArrayList<>();
        if (allowedOrigins == null || allowedOrigins.isEmpty()) {
            origins.add("http://localhost:3000");
            origins.add("http://127.0.0.1:3000");
            origins.add("https://admission-shorts-studio.vercel.app");
        } else {
            allowedOrigins.stream()
                    .filter(o -> o != null && !o.isBlank())
                    .map(String::trim)
                    .forEach(origins::add);
        }
        if (extraOrigins != null && !extraOrigins.isBlank()) {
            Arrays.stream(extraOrigins.split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty()
                            && !"*".equals(s)
                            && !s.contains("*")
                            && (s.startsWith("https://") || s.startsWith("http://"))
                            && !origins.contains(s))
                    .forEach(origins::add);
        }
        return origins;
    }
}
