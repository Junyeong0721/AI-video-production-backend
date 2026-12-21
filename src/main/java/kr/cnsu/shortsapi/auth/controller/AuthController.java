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
 * S01 인증·세션 관리 REST 컨트롤러({@code /api/v1/auth})입니다.
 *
 * <p>연결 구성요소:
 * <ul>
 *   <li>프론트엔드: {@code src/lib/api/auth.ts} (S01 로그인 화면, 비밀번호 변경 모달, 초기 세션 복구)와 1:1 대응</li>
 *   <li>서비스: {@link AuthService}(로그인·계정 조회·비밀번호 변경·초기화 요청), {@link TokenRevocationService}(로그아웃 토큰 즉시 폐기)</li>
 * </ul>
 *
 * <p>핵심 보안 정책:
 * <ul>
 *   <li>{@code /login}, {@code /logout}, {@code /password-reset-request}는 비인증 호출을 허용하고,
 *       {@code /me}, {@code /change-password}는 유효한 Bearer JWT 인증이 필수입니다.</li>
 *   <li>로그아웃은 만료·손상된 토큰이 들어오더라도 클라이언트 상태 정리를 방해하지 않도록 항상 {@code 204 No Content}를 반환합니다.</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/auth")
@RequiredArgsConstructor
public class AuthController {

    private final AuthService authService;
    private final TokenRevocationService tokenRevocationService;
    private final JwtDecoder jwtDecoder;

    /**
     * 교내 이메일·비밀번호로 로그인하여 사용자 요약 정보와 JWT 액세스 토큰을 발급합니다.
     *
     * @param request 이메일·비밀번호·로그인 유지 여부 DTO
     * @return 로그인 사용자 요약과 Bearer 액세스 토큰
     */
    @PostMapping("/login")
    public LoginResponseDto login(@Valid @RequestBody LoginRequestDto request) {
        return authService.login(request);
    }

    /**
     * 현재 세션에서 로그아웃합니다.
     * 유효한 Bearer 토큰이 동봉된 경우 즉시 폐기 목록에 등록하고(비밀번호 변경 예외 토큰이었다면 DB 예외도 해제),
     * 결과와 무관하게 항상 {@code 204 No Content}를 반환합니다.
     *
     * @param request {@code Authorization} 헤더를 읽기 위한 HTTP 요청
     * @return 204 No Content 응답
     */
    @PostMapping("/logout")
    public ResponseEntity<Void> logout(HttpServletRequest request) {
        String authHeader = request.getHeader(HttpHeaders.AUTHORIZATION);
        // RFC 6750 스킴 이름은 대소문자를 구분하지 않으므로 regionMatches(ignoreCase=true)로 "Bearer " 추출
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

    /**
     * 현재 로그인된 사용자의 최신 프로필·권한·비밀번호 변경 필수 여부를 반환합니다.
     * 프론트엔드 초기 진입 시 세션 유효성 검증과 헤더 사용자 정보 표시에 사용됩니다.
     *
     * @param jwt 인증 필터가 검증한 현재 사용자의 JWT
     * @return 최신 DB 기준 사용자 요약 DTO
     */
    @GetMapping("/me")
    public UserSummaryResponseDto me(@AuthenticationPrincipal Jwt jwt) {
        return authService.me(userId(jwt));
    }

    /**
     * 로그인된 본인의 비밀번호를 변경합니다.
     * 현재 요청에 사용된 토큰({@code jwt.getTokenValue()})만 예외로 유지하고,
     * 이전에 발급된 다른 모든 세션의 토큰을 즉시 무효화합니다.
     *
     * @param jwt     현재 인증된 사용자의 JWT
     * @param request 현재 비밀번호와 새 비밀번호 DTO
     * @return 204 No Content 응답
     */
    @PostMapping("/change-password")
    public ResponseEntity<Void> changePassword(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody ChangePasswordRequestDto request
    ) {
        authService.changePassword(userId(jwt), request, jwt.getTokenValue());
        return ResponseEntity.noContent().build();
    }

    /**
     * 비밀번호를 분실한 사용자가 관리자에게 비밀번호 초기화를 요청합니다.
     * 계정 존재 여부를 외부에 노출하지 않기 위해 존재 여부·쿨다운 여부와 무관하게 항상 {@code 204 No Content}를 반환합니다.
     *
     * @param request 초기화를 요청할 교내 이메일 DTO
     * @return 204 No Content 응답
     */
    @PostMapping("/password-reset-request")
    public ResponseEntity<Void> requestPasswordReset(@Valid @RequestBody PasswordResetRequestDto request) {
        authService.requestPasswordReset(request.email());
        return ResponseEntity.noContent().build();
    }

    /** JWT의 {@code sub} 클레임에서 사용자 PK(Long)를 추출합니다. */
    private static Long userId(Jwt jwt) {
        return Long.valueOf(jwt.getSubject());
    }

    /** 로그아웃처럼 예외를 삼켜야 하는 경로에서 {@code sub} 클레임을 안전하게 Long으로 파싱합니다. */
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
