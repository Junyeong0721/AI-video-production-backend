package kr.cnsu.shortsapi.auth.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code application.yml}의 {@code app.jwt.*} 설정을 타입 안전하게 바인딩하는 불변 설정 레코드입니다.
 *
 * <p>연결 구성요소:
 * <ul>
 *   <li>활성화: {@link JwtConfig}의 {@code @EnableConfigurationProperties(JwtProperties.class)}</li>
 *   <li>참조처: {@link JwtConfig}(키 생성·발급자 검증), {@link kr.cnsu.shortsapi.auth.service.JwtTokenService}(만료 시간·iss 부여)</li>
 * </ul>
 *
 * <p>기본값 정책:
 * <ul>
 *   <li>{@code issuer} 누락 시 {@code "shortsapi"}</li>
 *   <li>{@code sessionTtl} 누락 시 12시간 ('로그인 유지' 미체크 또는 미지정 시 안전한 짧은 세션)</li>
 *   <li>{@code rememberTtl} 누락 시 7일 ('로그인 유지' 체크 시)</li>
 * </ul>
 *
 * @param secret      서명 키 원문 ({@code JWT_SECRET}). 비어 있거나 약하면 {@link JwtConfig}에서 임의 256비트 키로 대체
 * @param issuer      토큰 발급자({@code iss} 클레임)
 * @param sessionTtl  '로그인 유지' 해제 시 액세스 토큰 유효 시간
 * @param rememberTtl '로그인 유지' 선택 시 액세스 토큰 유효 시간
 */
@ConfigurationProperties(prefix = "app.jwt")
public record JwtProperties(
        String secret,
        String issuer,
        Duration sessionTtl,
        Duration rememberTtl
) {
    /** 누락된 설정값이 있어도 서버가 안전하게 기동되도록 기본값을 보정하는 콤팩트 생성자입니다. */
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
