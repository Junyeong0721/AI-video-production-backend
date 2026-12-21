package kr.cnsu.shortsapi.auth.service;

import java.time.Instant;
import kr.cnsu.shortsapi.auth.config.JwtProperties;
import kr.cnsu.shortsapi.user.entity.User;
import lombok.RequiredArgsConstructor;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Service;

/**
 * 로그인 성공 시 HS256 서명된 JWT 액세스 토큰({@code accessToken})을 발급하는 서비스입니다.
 *
 * <p>연결 구성요소:
 * <ul>
 *   <li>호출 측: {@link AuthService#login}</li>
 *   <li>인프라: {@link kr.cnsu.shortsapi.auth.config.JwtConfig}({@link JwtEncoder}), {@link JwtProperties}(발급자·세션/유지 TTL)</li>
 *   <li>연동 보안 서비스: {@link TokenRevocationService}(단조 증가 발급 시각 {@code iat_ms} 채번)</li>
 * </ul>
 *
 * <p>토큰 클레임 규약:
 * <ul>
 *   <li>{@code sub}: 사용자 PK({@code users.id}) 문자열</li>
 *   <li>{@code role}: {@code REQUESTER} / {@code REVIEWER} / {@code ADMIN} (인증 필터에서 Spring Security 권한 및 최신 DB 역할 대조에 참조)</li>
 *   <li>{@code email}: 교내 포털 이메일</li>
 *   <li>{@code iat_ms}: 밀리초 단위 단조 증가 발급 시각 — 표준 {@code iat}(초 단위)보다 정밀하여 동일 초 내 비밀번호 변경/초기화 시 토큰 폐기 판정을 정확히 가릅니다.</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class JwtTokenService {

    /** 사용자 권한 역할({@code UserRole})을 담는 커스텀 JWT 클레임 키 */
    public static final String ROLE_CLAIM = "role";
    /** 단조 증가 밀리초 발급 시각을 담는 커스텀 JWT 클레임 키 (폐기 기준 시각과 비교용) */
    public static final String ISSUED_AT_MS_CLAIM = "iat_ms";

    private final JwtEncoder jwtEncoder;
    private final JwtProperties properties;
    private final TokenRevocationService tokenRevocationService;

    /**
     * 지정된 사용자에 대한 HS256 JWT 액세스 토큰을 생성·서명하여 반환합니다.
     *
     * @param user     로그인에 성공한 사용자 엔티티
     * @param remember {@code true}이면 {@code rememberTtl}(기본 7일), {@code false}이면 {@code sessionTtl}(기본 12시간) 적용
     * @return Compact JWS 형식의 Bearer 액세스 토큰 문자열
     */
    public String issue(User user, boolean remember) {
        Instant now = Instant.now();
        Instant expiresAt = now.plus(remember ? properties.rememberTtl() : properties.sessionTtl());
        // 표준 iat(초 단위)나 NTP 시계 역행으로 인해 직전 폐기 컷오프와 겹치지 않도록 단조 증가 밀리초 시계 사용
        long issuedAtMs = tokenRevocationService.nextMonotonicEpochMs();

        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(properties.issuer())
                .issuedAt(now)
                .expiresAt(expiresAt)
                .subject(String.valueOf(user.getId()))
                .claim(ROLE_CLAIM, user.getRole().name())
                .claim("email", user.getEmail())
                .claim(ISSUED_AT_MS_CLAIM, issuedAtMs)
                .build();

        JwsHeader header = JwsHeader.with(MacAlgorithm.HS256).build();
        return jwtEncoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
    }
}
