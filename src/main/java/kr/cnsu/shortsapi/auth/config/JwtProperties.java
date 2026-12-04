package kr.cnsu.shortsapi.auth.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * app.jwt.* 설정.
 *
 * @param secret      서명 키 원문 (JWT_SECRET). 비어 있으면 실행할 때마다 임의 키 사용
 * @param issuer      토큰 발급자(iss)
 * @param sessionTtl  '로그인 유지' 해제 시 토큰 유효 시간
 * @param rememberTtl '로그인 유지' 선택 시 토큰 유효 시간
 */
@ConfigurationProperties(prefix = "app.jwt")
public record JwtProperties(
        String secret,
        String issuer,
        Duration sessionTtl,
        Duration rememberTtl
) {
    public JwtProperties {
        if (issuer == null || issuer.isBlank()) {
            issuer = "shortsapi";
        }
        if (sessionTtl == null) {
            sessionTtl = Duration.ofHours(12);
        }
        if (rememberTtl == null) {
            rememberTtl = Duration.ofDays(7);
        }
    }
}
