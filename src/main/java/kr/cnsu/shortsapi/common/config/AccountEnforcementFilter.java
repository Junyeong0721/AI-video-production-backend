package kr.cnsu.shortsapi.common.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import kr.cnsu.shortsapi.auth.service.TokenRevocationService;
import kr.cnsu.shortsapi.common.dto.ErrorResponseDto;
import kr.cnsu.shortsapi.common.enums.UserStatus;
import kr.cnsu.shortsapi.user.entity.User;
import kr.cnsu.shortsapi.user.repository.UserRepository;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

/**
 * JWT 검증 직후 DB의 최신 계정 상태·역할·비밀번호 변경 강제 여부를 검사하는 보안 필터.
 * - 비활성화·잠금된 계정의 기존 JWT를 즉시 무효화합니다.
 * - 역할이 변경(예: ADMIN → REQUESTER 강등)된 경우 DB 최신 역할로 SecurityContext 권한을 동기화합니다.
 * - mustChangePassword=true 계정은 본인 조회·비밀번호 변경·로그아웃 외의 일반 API 호출을 차단합니다.
 */
public class AccountEnforcementFilter extends OncePerRequestFilter {

    private static final Set<String> MUST_CHANGE_ALLOWED_PATHS = Set.of(
            "/api/v1/auth/me",
            "/api/v1/auth/change-password",
            "/api/v1/auth/logout"
    );

    private final UserRepository userRepository;
    private final TokenRevocationService tokenRevocationService;
    private final ObjectMapper objectMapper;

    public AccountEnforcementFilter(
            UserRepository userRepository,
            TokenRevocationService tokenRevocationService,
            ObjectMapper objectMapper
    ) {
        this.userRepository = userRepository;
        this.tokenRevocationService = tokenRevocationService;
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (!(authentication instanceof JwtAuthenticationToken jwtAuth)) {
            filterChain.doFilter(request, response);
            return;
        }

        Long userId;
        try {
            userId = Long.valueOf(jwtAuth.getToken().getSubject());
        } catch (NumberFormatException e) {
            SecurityContextHolder.clearContext();
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "UNAUTHORIZED", "로그인이 필요합니다.");
            return;
        }

        if (tokenRevocationService.isRevoked(jwtAuth.getToken(), userId)) {
            SecurityContextHolder.clearContext();
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "UNAUTHORIZED", "로그인이 필요합니다.");
            return;
        }

        String path = RequestPathNormalizer.resolveDecodedPath(request);
        User user = userRepository.findById(userId).orElse(null);
        boolean effectivelyActive = user != null && (user.isActive()
                || (user.getStatus() == UserStatus.LOCKED
                        && user.getLockedUntil() != null
                        && !Instant.now().isBefore(user.getLockedUntil())));
        if (!effectivelyActive) {
            SecurityContextHolder.clearContext();
            if (isAdminOnlyPath(request.getMethod(), path)) {
                writeError(response, HttpServletResponse.SC_FORBIDDEN, "FORBIDDEN", "접근 권한이 없습니다.");
            } else {
                writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "UNAUTHORIZED", "로그인이 필요합니다.");
            }
            return;
        }

        // JWT 발급 이후 역할이 바뀐 경우에도 DB 최신 역할로 인가 검사가 수행되도록 권한 동기화
        JwtAuthenticationToken syncedAuth = new JwtAuthenticationToken(
                jwtAuth.getToken(),
                List.of(new SimpleGrantedAuthority("ROLE_" + user.getRole().name())),
                jwtAuth.getName()
        );
        SecurityContextHolder.getContext().setAuthentication(syncedAuth);

        if (user.isMustChangePassword() && !MUST_CHANGE_ALLOWED_PATHS.contains(path)) {
            writeError(response, HttpServletResponse.SC_FORBIDDEN, "PASSWORD_CHANGE_REQUIRED",
                    "초기 또는 임시 비밀번호를 먼저 변경해 주세요.");
            return;
        }

        filterChain.doFilter(request, response);
    }

    private static boolean isAdminOnlyPath(String method, String path) {
        if (path.startsWith("/api/v1/triggers")) {
            return true;
        }
        if (path.startsWith("/api/v1/publications")) {
            // GET /api/v1/publications는 검수자(REVIEWER)도 읽기 전용 접근 가능하므로 비활성 계정에 401 반환 (v2.24)
            return !(HttpMethod.GET.matches(method) && "/api/v1/publications".equals(path));
        }
        if (!path.startsWith("/api/v1/admin/")) {
            return false;
        }
        boolean isSharedRead = HttpMethod.GET.matches(method)
                && ("/api/v1/admin/schedules".equals(path)
                        || "/api/v1/admin/policy".equals(path)
                        || "/api/v1/admin/scenario-presets".equals(path));
        return !isSharedRead;
    }

    private void writeError(HttpServletResponse response, int status, String code, String message) throws IOException {
        response.setStatus(status);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write(objectMapper.writeValueAsString(ErrorResponseDto.of(code, message)));
    }
}
