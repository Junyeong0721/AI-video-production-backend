package kr.cnsu.shortsapi.auth.controller;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import kr.cnsu.shortsapi.auth.dto.ChangePasswordRequestDto;
import kr.cnsu.shortsapi.auth.dto.LoginRequestDto;
import kr.cnsu.shortsapi.auth.dto.LoginResponseDto;
import kr.cnsu.shortsapi.auth.dto.PasswordResetRequestDto;
import kr.cnsu.shortsapi.auth.dto.UserSummaryResponseDto;
import kr.cnsu.shortsapi.auth.service.AuthService;
import kr.cnsu.shortsapi.auth.service.TokenRevocationService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * S01 인증 API — 프론트엔드 src/lib/api/auth.ts와 1:1 대응
 */
@RestController
@RequestMapping("/api/v1/auth")
@RequiredArgsConstructor
public class AuthController {

    private final AuthService authService;
    private final TokenRevocationService tokenRevocationService;
    private final JwtDecoder jwtDecoder;

    @PostMapping("/login")
    public LoginResponseDto login(@Valid @RequestBody LoginRequestDto request) {
        return authService.login(request);
    }

    /** 유효한 Bearer 토큰이 동봉된 경우 즉시 폐기 목록에 등록하고 항상 204를 반환합니다. */
    @PostMapping("/logout")
    public ResponseEntity<Void> logout(HttpServletRequest request) {
        String authHeader = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (authHeader != null && authHeader.regionMatches(true, 0, "Bearer ", 0, 7)) {
            String rawToken = authHeader.substring(7).trim();
            if (!rawToken.isEmpty()) {
                try {
                    Jwt decoded = jwtDecoder.decode(rawToken);
                    Long uid = parseLongOrNull(decoded.getSubject());
                    tokenRevocationService.revoke(rawToken, decoded.getExpiresAt(), uid);
                } catch (Exception ignored) {
                    // 만료·무효 토큰도 로그아웃 자체는 항상 204
                }
            }
        }
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/me")
    public UserSummaryResponseDto me(@AuthenticationPrincipal Jwt jwt) {
        return authService.me(userId(jwt));
    }

    @PostMapping("/change-password")
    public ResponseEntity<Void> changePassword(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody ChangePasswordRequestDto request
    ) {
        authService.changePassword(userId(jwt), request, jwt.getTokenValue());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/password-reset-request")
    public ResponseEntity<Void> requestPasswordReset(@Valid @RequestBody PasswordResetRequestDto request) {
        authService.requestPasswordReset(request.email());
        return ResponseEntity.noContent().build();
    }

    private static Long userId(Jwt jwt) {
        return Long.valueOf(jwt.getSubject());
    }

    private static Long parseLongOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Long.valueOf(raw.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
