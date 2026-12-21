package kr.cnsu.shortsapi.auth.config;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

/**
 * HS256 대칭키 기반 JWT 서명({@link JwtEncoder})과 검증({@link JwtDecoder}) 빈을 구성하는 설정 클래스입니다.
 *
 * <p>연결 구성요소:
 * <ul>
 *   <li>설정 소스: {@link JwtProperties} ({@code application.yml}의 {@code app.jwt.*} 및 환경변수 {@code JWT_SECRET})</li>
 *   <li>사용처: {@link kr.cnsu.shortsapi.auth.service.JwtTokenService}(발급), {@link kr.cnsu.shortsapi.auth.controller.AuthController}(로그아웃 토큰 파싱), Spring Security 리소스 서버 필터(매 API 요청 검증)</li>
 * </ul>
 *
 * <p>핵심 보안 규칙:
 * <ul>
 *   <li>설정 문자열 원문을 그대로 쓰지 않고 SHA-256으로 해시해 항상 정확한 256비트(32바이트) HMAC 키를 생성합니다.</li>
 *   <li>시크릿이 비어 있거나, 32자 미만이거나, 예시 플레이스홀더({@code change-this})가 남아 있으면 예측 가능한 키 사용을 막기 위해 기동 시 {@link SecureRandom} 임의 키로 안전하게 폴백합니다.</li>
 *   <li>검증기에는 {@code iss}(발급자) 검증과 기본 만료/시각 검증을 함께 등록합니다.</li>
 * </ul>
 */
@Slf4j
@Configuration
@EnableConfigurationProperties(JwtProperties.class)
public class JwtConfig {

    private static final String HMAC_ALGORITHM = "HmacSHA256";

    /**
     * JWT 서명·검증에 사용할 256비트 {@link SecretKey} 빈을 생성합니다.
     * 취약한 시크릿이 들어오면 즉시 랜덤 키로 대체해 토큰 위조 위험을 차단합니다.
     *
     * @param properties {@code app.jwt.*} 바인딩 설정
     * @return HS256용 32바이트 비밀키
     */
    @Bean
    public SecretKey jwtSecretKey(JwtProperties properties) {
        byte[] keyBytes;
        if (properties.secret() == null || properties.secret().isBlank()) {
            log.warn("JWT_SECRET이 설정되지 않아 임의 키를 사용합니다. 서버를 다시 켜면 모든 로그인이 풀립니다.");
            keyBytes = new byte[32];
            new SecureRandom().nextBytes(keyBytes);
        } else {
            String trimmed = properties.secret().trim();
            // 짧은 문자열이나 배포 템플릿의 예시 값이 그대로 올라온 경우 알려진 키로 토큰이 위조되는 것을 차단
            if (trimmed.length() < 32 || trimmed.toLowerCase().contains("change-this")) {
                log.warn("JWT_SECRET이 플레이스홀더이거나 32자 미만입니다. 보안을 위해 임의 256비트 키로 대체합니다. 운영 환경에서는 32자 이상의 안전한 키를 설정하세요.");
                keyBytes = new byte[32];
                new SecureRandom().nextBytes(keyBytes);
            } else {
                // 어떤 길이의 충분한 시크릿이 들어와도 HS256 규격(256비트)에 정확히 맞추기 위해 SHA-256 다이제스트 사용
                keyBytes = sha256(trimmed);
            }
        }
        return new SecretKeySpec(keyBytes, HMAC_ALGORITHM);
    }

    /**
     * 로그인 시 JWT 문자열을 서명·인코딩하는 {@link JwtEncoder} 빈을 등록합니다.
     *
     * @param jwtSecretKey {@link #jwtSecretKey(JwtProperties)}가 생성한 대칭키
     * @return Nimbus 기반 JWT 인코더
     */
    @Bean
    public JwtEncoder jwtEncoder(SecretKey jwtSecretKey) {
        return new NimbusJwtEncoder(new ImmutableSecret<>(jwtSecretKey));
    }

    /**
     * 들어오는 Bearer JWT의 서명(HS256)·만료 시각·발급자({@code iss})를 검증하는 {@link JwtDecoder} 빈을 등록합니다.
     *
     * @param jwtSecretKey 서명 검증용 대칭키
     * @param properties   기대 발급자({@code iss})가 담긴 설정
     * @return Nimbus 기반 JWT 디코더
     */
    @Bean
    public JwtDecoder jwtDecoder(SecretKey jwtSecretKey, JwtProperties properties) {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(jwtSecretKey)
                .macAlgorithm(MacAlgorithm.HS256)
                .build();
        // 서명 일치뿐만 아니라 iss 클레임과 exp/nbf 기본 검증기까지 강제 적용
        decoder.setJwtValidator(JwtValidators.createDefaultWithIssuer(properties.issuer()));
        return decoder;
    }

    /** 문자열을 UTF-8 바이트로 변환해 32바이트 SHA-256 해시를 계산합니다. */
    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256을 사용할 수 없습니다.", e);
        }
    }
}
