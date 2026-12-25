package kr.cnsu.shortsapi.common.config;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import kr.cnsu.shortsapi.auth.service.JwtTokenService;
import kr.cnsu.shortsapi.auth.service.TokenRevocationService;
import kr.cnsu.shortsapi.common.dto.ErrorResponseDto;
import kr.cnsu.shortsapi.user.repository.UserRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;
import org.springframework.security.oauth2.server.resource.web.BearerTokenResolver;
import org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import tools.jackson.databind.ObjectMapper;

/**
 * 전역 Spring Security 인증·인가·CORS 및 커스텀 보안 필터 체인 설정.
 *
 * <p>시스템 내 역할 및 연결 구조:
 * <ul>
 *   <li>프론트엔드(Next.js {@code apiFetch}) ↔ Spring Boot REST API 간의 CORS 정책과 JWT 기반 무상태(STATELESS) 보안을 총괄합니다.</li>
 *   <li>필터 실행 순서: {@link ApiRateLimitFilter} → {@code BearerTokenAuthenticationFilter}(JWT 서명 검증)
 *       → {@link AccountEnforcementFilter}(토큰 폐기·계정 상태·최신 역할 동기화·비밀번호 변경 강제) → URL/메서드 인가.</li>
 *   <li>권한 체계: JWT {@code role} 클레임 → {@code ROLE_REQUESTER} / {@code ROLE_REVIEWER} / {@code ROLE_ADMIN}.</li>
 *   <li>오류 응답 규약: 미인증·토큰 만료 시 {@code 401 UNAUTHORIZED}, 권한 부족 시 {@code 403 FORBIDDEN}을
 *       {@link ErrorResponseDto} JSON 형식으로 통일 반환합니다.</li>
 * </ul>
 */
@Configuration
@EnableWebSecurity
@EnableMethodSecurity
@EnableConfigurationProperties(CorsProperties.class)
public class SecurityConfig {

    // ==========================================================================
    // 1. 공개 경로 상수 및 기본 보안 빈(PasswordEncoder, CORS)
    // ==========================================================================

    /** 로그인 없이 호출 가능한 고정 공개 주소. 만료된 토큰이 헤더에 남아 있더라도 파싱하지 않고 통과시킵니다. */
    private static final Set<String> PUBLIC_PATHS = Set.of(
            "/api/v1/health",
            "/api/v1/auth/login",
            "/api/v1/auth/logout",
            "/api/v1/auth/password-reset-request",
            "/error"
    );

    /** 사용자 비밀번호 단방향 해싱/검증용 BCrypt 인코더 (AuthService, UserService에서 사용) */
    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    /**
     * 프론트엔드 브라우저의 크로스-오리진 요청 및 영상 스트리밍 헤더를 허용하는 CORS 정책 빈.
     *
     * <p>{@code Range}, {@code Accept-Ranges}, {@code Content-Range} 헤더는 브라우저 {@code <video>}의
     * 구간 탐색(seek)과 미디어 스트리밍을 위해 반드시 허용·노출되어야 하며,
     * {@code Idempotency-Key}는 중복 요청 생성/배포 방지를 위해 허용합니다.
     */
    @Bean
    public CorsConfigurationSource corsConfigurationSource(CorsProperties corsProperties) {
        CorsConfiguration config = new CorsConfiguration();
        config.setAllowedOriginPatterns(corsProperties.resolvedOriginPatterns());
        config.setAllowedMethods(List.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        config.setAllowedHeaders(List.of("Authorization", "Content-Type", "Accept", "X-Requested-With", "Idempotency-Key", "Range"));
        config.setExposedHeaders(List.of("Accept-Ranges", "Content-Range", "Content-Length", "Content-Disposition"));
        config.setAllowCredentials(true);
        config.setMaxAge(3600L);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", config);
        return source;
    }

    // ==========================================================================
    // 2. 메인 HTTP 보안 필터 체인 (인가 규칙 · JWT 리소스 서버 · 커스텀 필터)
    // ==========================================================================

    /**
     * 모든 HTTP 요청에 적용되는 메인 {@link SecurityFilterChain}을 구성합니다.
     *
     * <p>핵심 규칙:
     * <ul>
     *   <li>REST JWT 인증을 사용하므로 세션·폼 로그인·HTTP Basic·CSRF를 비활성화하고 완전 무상태(STATELESS)로 동작합니다.</li>
     *   <li>미디어 파일({@code /api/v1/files/**})과 공식 사진함 이미지({@code /api/v1/campus-photos/{id}/image|thumb})는
     *       브라우저 플레이어·이미지 태그(HEAD/Range 포함)를 위해 비로그인 읽기 접근을 허용합니다.</li>
     *   <li>관리자 하위 경로라도 스케줄·정책·시나리오 프리셋 조회(GET)는 홈/스튜디오 화면에서 공용으로 사용하므로 인증 사용자 전체에게 개방합니다.</li>
     * </ul>
     */
    @Bean
    public SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            ObjectMapper objectMapper,
            JwtDecoder jwtDecoder,
            UserRepository userRepository,
            TokenRevocationService tokenRevocationService,
            @Value("${app.security.rate-limit.enabled:true}") boolean rateLimitEnabled,
            @Value("${app.security.rate-limit.login-per-minute:30}") int loginPerMin,
            @Value("${app.security.rate-limit.reset-per-minute:10}") int resetPerMin,
            @Value("${app.security.rate-limit.clarify-per-minute:20}") int clarifyPerMin,
            @Value("${app.security.rate-limit.proposals-per-minute:10}") int proposalsPerMin,
            @Value("${app.security.rate-limit.uploads-per-minute:20}") int uploadsPerMin,
            @Value("${app.security.rate-limit.files-per-minute:360}") int filesPerMin
    ) throws Exception {
        // 401/403 응답을 Spring 기본 HTML/빈 바디 대신 프론트엔드가 파싱하는 공통 JSON 규격으로 통일
        AuthenticationEntryPoint unauthorized = (request, response, authException) ->
                writeError(response, objectMapper, HttpServletResponse.SC_UNAUTHORIZED,
                        "UNAUTHORIZED", "로그인이 필요합니다.");
        AccessDeniedHandler forbidden = (request, response, accessDeniedException) ->
                writeError(response, objectMapper, HttpServletResponse.SC_FORBIDDEN,
                        "FORBIDDEN", "접근 권한이 없습니다.");

        return http
                .csrf(AbstractHttpConfigurer::disable)
                .cors(Customizer.withDefaults())
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .headers(headers -> headers
                        .contentTypeOptions(Customizer.withDefaults())
                        .frameOptions(frame -> frame.deny())
                        .referrerPolicy(ref -> ref.policy(
                                org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy.NO_REFERRER))
                        .contentSecurityPolicy(csp -> csp.policyDirectives(
                                "default-src 'none'; frame-ancestors 'none'"))
                        .permissionsPolicyHeader(pp -> pp.policy(
                                "camera=(), microphone=(), geolocation=(), payment=()")))
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(PUBLIC_PATHS.toArray(String[]::new)).permitAll()
                        // Presigned 단건 업로드(토큰 검증), 미디어 파일 조회, 공식 사진함 이미지(GET/HEAD 모두 허용)
                        .requestMatchers(HttpMethod.PUT, "/api/v1/uploads/direct/**").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/files/**", "/api/v1/campus-photos/*/image", "/api/v1/campus-photos/*/thumb").permitAll()
                        .requestMatchers(HttpMethod.HEAD, "/api/v1/files/**", "/api/v1/campus-photos/*/image", "/api/v1/campus-photos/*/thumb").permitAll()
                        // 홈·스튜디오 화면이 모든 역할에게 보여주는 조회 API
                        .requestMatchers(HttpMethod.GET, "/api/v1/admin/schedules", "/api/v1/admin/policy", "/api/v1/admin/scenario-presets").authenticated()
                        // 나머지 관리자·트리거 API는 ADMIN 역할 전용
                        .requestMatchers("/api/v1/admin/**", "/api/v1/triggers/**").hasRole("ADMIN")
                        .anyRequest().authenticated()
                )
                .oauth2ResourceServer(oauth -> oauth
                        .bearerTokenResolver(publicPathAwareTokenResolver())
                        .jwt(jwt -> jwt
                                .decoder(jwtDecoder)
                                .jwtAuthenticationConverter(jwtAuthenticationConverter()))
                        .authenticationEntryPoint(unauthorized)
                        .accessDeniedHandler(forbidden)
                )
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint(unauthorized)
                        .accessDeniedHandler(forbidden)
                )
                // Rate Limit은 JWT 검증보다 앞서 실행해 무효 토큰 폭주로부터 CPU/DB 보호
                .addFilterBefore(
                        new ApiRateLimitFilter(rateLimitEnabled, loginPerMin, resetPerMin, clarifyPerMin, proposalsPerMin,
                                uploadsPerMin, filesPerMin, objectMapper),
                        BearerTokenAuthenticationFilter.class)
                // 계정 강제 필터는 JWT 검증 직후 실행해 DB 최신 상태·토큰 폐기·역할 변경을 즉시 반영
                .addFilterAfter(new AccountEnforcementFilter(userRepository, tokenRevocationService, objectMapper),
                        BearerTokenAuthenticationFilter.class)
                .build();
    }

    // ==========================================================================
    // 3. JWT 권한 변환기 · 공개 경로 토큰 리졸버 · 에러 응답 헬퍼
    // ==========================================================================

    /** JWT의 role 클레임(ADMIN 등)을 ROLE_ADMIN 권한으로 바꿉니다. */
    private static JwtAuthenticationConverter jwtAuthenticationConverter() {
        JwtGrantedAuthoritiesConverter authorities = new JwtGrantedAuthoritiesConverter();
        authorities.setAuthoritiesClaimName(JwtTokenService.ROLE_CLAIM);
        authorities.setAuthorityPrefix("ROLE_");

        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(authorities);
        return converter;
    }

    /**
     * 프론트 {@code apiFetch}는 localStorage에 저장된 토큰을 모든 요청에 자동으로 붙입니다.
     *
     * <p>만료되거나 폐기된 토큰이 브라우저에 남아 있어도 로그인·로그아웃·비밀번호 초기화·공개 뷰어·파일 조회·직접 업로드가
     * 401로 막히지 않도록, 공개 주소에서는 Authorization 헤더의 Bearer 토큰을 아예 읽지 않고 {@code null}을 반환합니다.
     */
    private static BearerTokenResolver publicPathAwareTokenResolver() {
        DefaultBearerTokenResolver delegate = new DefaultBearerTokenResolver();
        return (HttpServletRequest request) -> {
            String path = RequestPathNormalizer.resolveDecodedPath(request);
            if (PUBLIC_PATHS.contains(path)
                    || path.startsWith("/api/v1/uploads/direct/")
                    || path.startsWith("/api/v1/files/")
                    || (path.startsWith("/api/v1/campus-photos/") && (path.endsWith("/image") || path.endsWith("/thumb")))) {
                return null;
            }
            return delegate.resolve(request);
        };
    }

    /** 인증/인가 실패 시 표준 {@link ErrorResponseDto} JSON을 UTF-8로 직접 응답 본문에 기록합니다. */
    private static void writeError(
            HttpServletResponse response,
            ObjectMapper objectMapper,
            int status,
            String code,
            String message
    ) throws IOException {
        response.setStatus(status);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write(objectMapper.writeValueAsString(ErrorResponseDto.of(code, message)));
    }
}
