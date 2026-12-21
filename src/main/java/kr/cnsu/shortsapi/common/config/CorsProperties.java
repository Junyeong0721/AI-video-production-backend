package kr.cnsu.shortsapi.common.config;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * CORS 허용 출처(Origin) 설정 프로퍼티 바인딩 레코드 ({@code app.cors.*}).
 *
 * <p>시스템 내 역할 및 연결 구조:
 * <ul>
 *   <li>{@code application.yaml}의 {@code app.cors.allowed-origins}(리스트)와
 *       환경변수 {@code app.cors.extra-origins}(쉼표 구분 문자열)를 읽어 {@link SecurityConfig#corsConfigurationSource}에 전달합니다.</li>
 *   <li>프론트엔드(로컬 Next.js, Vercel 배포 도메인 등)의 브라우저 요청만 안전하게 허용하도록 출처를 정규화·검증합니다.</li>
 * </ul>
 *
 * <p>보안 규칙:
 * <ul>
 *   <li>{@code allowCredentials=true} 환경에서 와일드카드({@code *})가 허용되면 보안 취약점이 되므로
 *       {@link #isSafeOrigin}에서 {@code *} 포함 값과 비-HTTP(S) 스킴을 원천 차단합니다.</li>
 * </ul>
 *
 * @param allowedOrigins 기본 허용 출처 목록 (비어 있으면 로컬 3000 포트와 기본 Vercel 도메인 사용)
 * @param extraOrigins   운영/스테이징 환경에서 환경변수로 추가 주입하는 쉼표 구분 출처 목록
 */
@ConfigurationProperties(prefix = "app.cors")
public record CorsProperties(List<String> allowedOrigins, String extraOrigins) {

    /**
     * 기본 목록과 추가 출처를 병합하고, 후행 슬래시 제거·중복 제거·안전성 검증을 거친 최종 허용 출처 목록을 반환합니다.
     */
    public List<String> resolvedOriginPatterns() {
        List<String> origins = new ArrayList<>();
        // 설정이 비어 있는 개발/기본 환경에서는 로컬 Next.js와 대표 배포 프론트엔드 출처를 기본 허용
        if (allowedOrigins == null || allowedOrigins.isEmpty()) {
            origins.add("http://localhost:3000");
            origins.add("http://127.0.0.1:3000");
            origins.add("https://admission-shorts-studio.vercel.app");
        } else {
            allowedOrigins.stream()
                    .filter(o -> o != null && !o.isBlank())
                    // 브라우저 Origin 헤더에는 후행 슬래시가 없으므로 설정값의 끝 슬래시를 정리해 매칭 불일치 방지
                    .map(s -> s.trim().replaceAll("/+$", ""))
                    .filter(CorsProperties::isSafeOrigin)
                    .forEach(s -> {
                        if (!origins.contains(s)) {
                            origins.add(s);
                        }
                    });
        }
        // 환경변수(EXTRA_ORIGINS 등)로 전달된 쉼표 구분 추가 도메인 병합
        if (extraOrigins != null && !extraOrigins.isBlank()) {
            Arrays.stream(extraOrigins.split(","))
                    .map(s -> s.trim().replaceAll("/+$", ""))
                    .filter(s -> isSafeOrigin(s) && !origins.contains(s))
                    .forEach(origins::add);
        }
        return origins;
    }

    /** 와일드카드({@code *}) 없는 명시적 {@code http://} 또는 {@code https://} 출처만 허용합니다. */
    private static boolean isSafeOrigin(String s) {
        return !s.isEmpty()
                && !"*".equals(s)
                && !s.contains("*")
                && (s.startsWith("https://") || s.startsWith("http://"));
    }
}
