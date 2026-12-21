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
 * JWT 서명 검증 직후 DB의 최신 계정 상태·역할·토큰 폐기·비밀번호 변경 강제 여부를 검사하는 보안 필터.
 *
 * <p>시스템 내 역할 및 연결 구조:
 * <ul>
 *   <li>{@link SecurityConfig}에서 {@code BearerTokenAuthenticationFilter} 바로 뒤에 등록되어 매 인증 요청마다 실행됩니다.</li>
 *   <li>{@link TokenRevocationService}(로그아웃·강제 만료 블랙리스트)와 {@link UserRepository}({@code users} 테이블)를 조회합니다.</li>
 *   <li>프론트엔드({@code apiFetch})는 {@code 401 UNAUTHORIZED}를 받으면 로그인 화면으로 이동하고,
 *       {@code 403 PASSWORD_CHANGE_REQUIRED}를 받으면 비밀번호 변경 화면으로 강제 유도합니다.</li>
 * </ul>
 *
 * <p>핵심 보안 규칙:
 * <ul>
 *   <li>로그아웃·비밀번호 변경·관리자 강제 만료로 폐기된 JWT는 만료 시각 전이라도 즉시 거부합니다.</li>
 *   <li>비활성화(INACTIVE)되거나 잠금(LOCKED)된 계정의 기존 JWT를 즉시 무효화합니다. (단, 잠금 만료 시각이 지난 계정은 통과 허용)</li>
 *   <li>JWT 발급 이후 역할이 변경(예: ADMIN → REQUESTER 강등)된 경우 DB 최신 역할로 {@code SecurityContext} 권한을 동기화합니다.</li>
 *   <li>{@code mustChangePassword=true} 계정은 본인 조회·비밀번호 변경·로그아웃 외의 일반 API 호출을 차단합니다.</li>
 * </ul>
 */
public class AccountEnforcementFilter extends OncePerRequestFilter {

    // ==========================================================================
    // 1. 상수 및 의존성
    // ==========================================================================

    /** 초기/임시 비밀번호 변경이 필요한 계정({@code mustChangePassword=true})에게 예외적으로 허용되는 최소 경로 목록 */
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

    // ==========================================================================
    // 2. 요청별 계정 상태·권한 강제 검사 메인 파이프라인
    // ==========================================================================

    /**
     * JWT 인증이 성립된 요청에 대해 토큰 폐기 여부 → DB 계정 활성 상태 → 최신 역할 동기화 → 비밀번호 변경 강제를 순차 검증합니다.
     *
     * <p>공개 경로처럼 JWT 인증 객체가 없는 요청은 그대로 다음 필터로 통과시켜 공개 API 동작을 방해하지 않습니다.
     */
    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        // JWT 인증이 없는 요청(공개 엔드포인트, 익명 요청 등)은 이 필터의 검사 대상이 아니므로 그대로 통과
        if (!(authentication instanceof JwtAuthenticationToken jwtAuth)) {
            filterChain.doFilter(request, response);
            return;
        }

        // 1단계: JWT subject(userId) 파싱 검증 — 숫자 ID가 아니면 변조·손상된 토큰으로 간주해 즉시 401 차단
        Long userId;
        try {
            userId = Long.valueOf(jwtAuth.getToken().getSubject());
        } catch (NumberFormatException e) {
            SecurityContextHolder.clearContext();
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "UNAUTHORIZED", "로그인이 필요합니다.");
            return;
        }

        // 2단계: 로그아웃/비밀번호 변경/관리자 강제 로그아웃 등으로 폐기된 토큰인지 확인
        if (tokenRevocationService.isRevoked(jwtAuth.getToken(), userId)) {
            SecurityContextHolder.clearContext();
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "UNAUTHORIZED", "로그인이 필요합니다.");
            return;
        }

        // 3단계: DB 최신 계정 상태 조회 (퍼센트 인코딩 우회를 막기 위해 정규화된 경로 사용)
        String path = RequestPathNormalizer.resolveDecodedPath(request);
        User user = userRepository.findById(userId).orElse(null);
        // 잠금(LOCKED) 상태라도 잠금 만료 시각(lockedUntil)이 이미 지났다면 사실상 활성 계정으로 인정
        boolean effectivelyActive = user != null && (user.isActive()
                || (user.getStatus() == UserStatus.LOCKED
                        && user.getLockedUntil() != null
                        && !Instant.now().isBefore(user.getLockedUntil())));
        if (!effectivelyActive) {
            SecurityContextHolder.clearContext();
            // 관리자 전용 경로에 비활성 계정이 접근한 경우 403, 일반 경로는 401로 구분해 일관된 보안 응답 유지
            if (isAdminOnlyPath(request.getMethod(), path)) {
                writeError(response, HttpServletResponse.SC_FORBIDDEN, "FORBIDDEN", "접근 권한이 없습니다.");
            } else {
                writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "UNAUTHORIZED", "로그인이 필요합니다.");
            }
            return;
        }

        // 4단계: JWT 발급 이후 역할이 바뀐 경우에도 DB 최신 역할로 인가 검사가 수행되도록 권한 동기화
        JwtAuthenticationToken syncedAuth = new JwtAuthenticationToken(
                jwtAuth.getToken(),
                List.of(new SimpleGrantedAuthority("ROLE_" + user.getRole().name())),
                jwtAuth.getName()
        );
        SecurityContextHolder.getContext().setAuthentication(syncedAuth);

        // 5단계: 초기/임시 비밀번호 변경 의무가 남아 있는 계정은 허용된 3개 인증 경로 외 모든 API 차단
        if (user.isMustChangePassword() && !MUST_CHANGE_ALLOWED_PATHS.contains(path)) {
            writeError(response, HttpServletResponse.SC_FORBIDDEN, "PASSWORD_CHANGE_REQUIRED",
                    "초기 또는 임시 비밀번호를 먼저 변경해 주세요.");
            return;
        }

        filterChain.doFilter(request, response);
    }

    // ==========================================================================
    // 3. 경로 판별 및 JSON 에러 응답 헬퍼
    // ==========================================================================

    /**
     * 비활성 계정의 요청에 대해 403(관리자 전용 경로)과 401(일반 인증 경로)을 구분하기 위한 경로 판별기.
     * {@link SecurityConfig}의 URL 인가 정책과 동일한 기준을 유지합니다.
     */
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
        // 스케줄·정책·시나리오 프리셋 조회(GET)는 스튜디오/홈 화면에서 모든 역할이 공용으로 읽는 경로
        boolean isSharedRead = HttpMethod.GET.matches(method)
                && ("/api/v1/admin/schedules".equals(path)
                        || "/api/v1/admin/policy".equals(path)
                        || "/api/v1/admin/scenario-presets".equals(path));
        return !isSharedRead;
    }

    /** 필터 단계는 컨트롤러(@RestControllerAdvice) 진입 전이므로 표준 {@link ErrorResponseDto} JSON을 직접 직렬화해 응답합니다. */
    private void writeError(HttpServletResponse response, int status, String code, String message) throws IOException {
        response.setStatus(status);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write(objectMapper.writeValueAsString(ErrorResponseDto.of(code, message)));
    }
}
