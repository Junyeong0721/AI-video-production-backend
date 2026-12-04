package kr.cnsu.shortsapi.auth.controller;

import jakarta.validation.Valid;
import kr.cnsu.shortsapi.auth.dto.ChangePasswordRequestDto;
import kr.cnsu.shortsapi.auth.dto.LoginRequestDto;
import kr.cnsu.shortsapi.auth.dto.LoginResponseDto;
import kr.cnsu.shortsapi.auth.dto.PasswordResetRequestDto;
import kr.cnsu.shortsapi.auth.dto.UserSummaryResponseDto;
import kr.cnsu.shortsapi.auth.service.AuthService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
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

    @PostMapping("/login")
    public LoginResponseDto login(@Valid @RequestBody LoginRequestDto request) {
        return authService.login(request);
    }

    /** 토큰은 프론트가 지웁니다. 서버는 상태를 들고 있지 않으므로 항상 204입니다. */
    @PostMapping("/logout")
    public ResponseEntity<Void> logout() {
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
        authService.changePassword(userId(jwt), request);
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
}
