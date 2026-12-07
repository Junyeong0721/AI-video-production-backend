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
 * 로그인 성공 시 accessToken(JWT)을 발급합니다.
 * - sub: 사용자 id
 * - role: REQUESTER / REVIEWER / ADMIN (Spring Security 권한 ROLE_xxx로 변환)
 */
@Service
@RequiredArgsConstructor
public class JwtTokenService {

    public static final String ROLE_CLAIM = "role";
    public static final String ISSUED_AT_MS_CLAIM = "iat_ms";

    private final JwtEncoder jwtEncoder;
    private final JwtProperties properties;
    private final TokenRevocationService tokenRevocationService;

    public String issue(User user, boolean remember) {
        Instant now = Instant.now();
        Instant expiresAt = now.plus(remember ? properties.rememberTtl() : properties.sessionTtl());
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
