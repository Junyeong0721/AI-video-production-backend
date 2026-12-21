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
 * 보안 및 CORS 설정 (프론트엔드 Next.js ↔ Spring Boot 연동)
 * - 인증: Authorization: Bearer &lt;JWT&gt; (로그인 응답의 accessToken)
 * - 권한: JWT role 클레임 → ROLE_REQUESTER / ROLE_REVIEWER / ROLE_ADMIN
 * - 미인증·토큰 만료: 401 { code: "UNAUTHORIZED" }, 권한 없음: 403 { code: "FORBIDDEN" }
 */
@Configuration
@EnableWebSecurity
@EnableMethodSecurity
@EnableConfigurationProperties(CorsProperties.class)
public class SecurityConfig {

    /** 로그인 없이 부르는 주소. 만료된 토큰이 붙어 와도 무시합니다. */
    private static final Set<String> PUBLIC_PATHS = Set.of(
            "/api/v1/health",
            "/api/v1/auth/login",
            "/api/v1/auth/logout",
            "/api/v1/auth/password-reset-request",
            "/error"
    );

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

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
            @Value("${app.security.rate-limit.public-per-minute:120}") int publicPerMin
    ) throws Exception {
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
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(PUBLIC_PATHS.toArray(String[]::new)).permitAll()
                        // Presigned 단건 업로드(토큰 검증), 공개 배포 영상 조회(목록·단건), 미디어 파일 조회(GET/HEAD 모두 허용)
                        .requestMatchers(HttpMethod.PUT, "/api/v1/uploads/direct/**").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/files/**", "/api/v1/public/publications", "/api/v1/public/publications/**").permitAll()
                        .requestMatchers(HttpMethod.HEAD, "/api/v1/files/**", "/api/v1/public/publications", "/api/v1/public/publications/**").permitAll()
                        // 홈·스튜디오 화면이 모든 역할에게 보여주는 조회 API
                        .requestMatchers(HttpMethod.GET, "/api/v1/admin/schedules", "/api/v1/admin/policy", "/api/v1/admin/scenario-presets").authenticated()
                        // 배포 현황(GET)은 관리자 또는 동적 검수 권한(reviewVideo)을 보유한 활성 계정에 한해 서비스 계층에서 검증 (v2.23)
                        .requestMatchers(HttpMethod.GET, "/api/v1/publications").authenticated()
                        .requestMatchers("/api/v1/admin/**", "/api/v1/triggers/**", "/api/v1/publications/**").hasRole("ADMIN")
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
                .addFilterBefore(
                        new ApiRateLimitFilter(rateLimitEnabled, loginPerMin, resetPerMin, clarifyPerMin, proposalsPerMin,
                                uploadsPerMin, publicPerMin, objectMapper),
                        BearerTokenAuthenticationFilter.class)
                .addFilterAfter(new AccountEnforcementFilter(userRepository, tokenRevocationService, objectMapper),
                        BearerTokenAuthenticationFilter.class)
                .build();
    }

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
     * 프론트 apiFetch는 저장된 토큰을 모든 요청에 붙입니다.
     * 만료된 토큰이 남아 있어도 로그인·로그아웃·초기화 요청은 막히지 않도록 공개 주소에서는 토큰을 읽지 않습니다.
     */
    private static BearerTokenResolver publicPathAwareTokenResolver() {
        DefaultBearerTokenResolver delegate = new DefaultBearerTokenResolver();
        return (HttpServletRequest request) -> {
            String path = RequestPathNormalizer.resolveDecodedPath(request);
            if (PUBLIC_PATHS.contains(path)
                    || path.startsWith("/api/v1/uploads/direct/")
                    || path.startsWith("/api/v1/files/")
                    || path.startsWith("/api/v1/public/")) {
                return null;
            }
            return delegate.resolve(request);
        };
    }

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
