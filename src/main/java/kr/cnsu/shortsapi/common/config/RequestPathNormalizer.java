package kr.cnsu.shortsapi.common.config;

import jakarta.servlet.http.HttpServletRequest;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * 보안 필터들이 공통으로 사용하는 요청 경로 정규화 유틸리티 (v2.16.1).
 *
 * <p>시스템 내 역할 및 연결 구조:
 * <ul>
 *   <li>{@link ApiRateLimitFilter}(속도 제한 규칙 매칭), {@link AccountEnforcementFilter}(허용 경로·관리자 경로 판별),
 *       {@link SecurityConfig#publicPathAwareTokenResolver}(공개 경로 토큰 무시)에서 공유 호출합니다.</li>
 * </ul>
 *
 * <p>설계 이유 (보안 우회 방어):
 * <ul>
 *   <li>{@code HttpServletRequest.getRequestURI()}는 퍼센트 인코딩({@code %69} 등)이나
 *       세미콜론 경로 파라미터({@code ;jsessionid=1}), 중복 슬래시({@code //})가 그대로 남아 있습니다.</li>
 *   <li>Tomcat/Spring MVC가 컨트롤러로 라우팅할 때는 이를 디코딩·정규화하므로, 필터에서 원시 URI로 비교하면
 *       {@code /api/v1/auth/log%69n} 같은 변형 요청이 Rate Limit이나 보안 필터를 우회할 수 있습니다.</li>
 *   <li>RFC 3986 UTF-8 {@code %XX} 디코딩 + 경로 파라미터 제거 + 슬래시 정규화를 모든 필터에 일관 적용합니다.</li>
 * </ul>
 */
public final class RequestPathNormalizer {

    private RequestPathNormalizer() {}

    /**
     * 서블릿 요청에서 컨텍스트 경로를 제외한 URI를 추출하고 디코딩·정규화된 경로를 반환합니다.
     */
    public static String resolveDecodedPath(HttpServletRequest request) {
        if (request == null) {
            return "/";
        }
        String rawUri = request.getRequestURI();
        if (rawUri == null || rawUri.isEmpty()) {
            return "/";
        }
        String contextPath = request.getContextPath();
        String withoutCtx = (contextPath != null && !contextPath.isEmpty() && rawUri.startsWith(contextPath))
                ? rawUri.substring(contextPath.length())
                : rawUri;
        return normalize(withoutCtx);
    }

    /**
     * 원시 경로 문자열을 퍼센트 디코딩하고, 세그먼트별 matrix 파라미터({@code ;...})·중복 슬래시·후행 슬래시를 정리합니다.
     */
    public static String normalize(String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) {
            return "/";
        }
        String decoded = percentDecodeUtf8(rawPath);
        // 각 세그먼트의 matrix/path 파라미터(;jsessionid=...) 제거 + 연속 슬래시 축약
        StringBuilder sb = new StringBuilder(decoded.length());
        int len = decoded.length();
        boolean inParam = false;
        boolean prevSlash = false;
        for (int i = 0; i < len; i++) {
            char c = decoded.charAt(i);
            if (c == '/') {
                inParam = false;
                if (!prevSlash) {
                    sb.append('/');
                    prevSlash = true;
                }
            } else if (c == ';') {
                // 다음 '/'가 나올 때까지의 세미콜론 파라미터 구간을 무시
                inParam = true;
            } else if (!inParam) {
                sb.append(c);
                prevSlash = false;
            }
        }
        if (sb.isEmpty()) {
            return "/";
        }
        // 항상 선행 '/'로 시작하도록 보장
        if (sb.charAt(0) != '/') {
            sb.insert(0, '/');
        }
        // 루트("/")를 제외한 모든 경로에서 후행 '/' 제거 (예: /api/v1/auth/login/ → /api/v1/auth/login)
        while (sb.length() > 1 && sb.charAt(sb.length() - 1) == '/') {
            sb.setLength(sb.length() - 1);
        }
        return sb.toString();
    }

    /**
     * URL 경로의 {@code %XX} 시퀀스를 UTF-8 바이트 스트림으로 디코딩합니다.
     * ({@code URLDecoder}와 달리 {@code +} 문자를 공백으로 바꾸지 않고 경로 규칙(RFC 3986)을 그대로 따릅니다.)
     */
    private static String percentDecodeUtf8(String input) {
        if (input.indexOf('%') < 0) {
            return input;
        }
        int len = input.length();
        ByteArrayOutputStream out = new ByteArrayOutputStream(len);
        for (int i = 0; i < len; i++) {
            char c = input.charAt(i);
            if (c == '%' && i + 2 < len) {
                int hi = hexVal(input.charAt(i + 1));
                int lo = hexVal(input.charAt(i + 2));
                if (hi >= 0 && lo >= 0) {
                    out.write((hi << 4) | lo);
                    i += 2;
                    continue;
                }
            }
            if (c < 0x80) {
                out.write(c);
            } else {
                byte[] utf8 = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
                out.write(utf8, 0, utf8.length);
            }
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    /** 16진수 문자('0'~'9', 'a'~'f', 'A'~'F')를 0~15 정수로 변환하며, 16진수가 아니면 -1을 반환합니다. */
    private static int hexVal(char c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        if (c >= 'a' && c <= 'f') {
            return c - 'a' + 10;
        }
        if (c >= 'A' && c <= 'F') {
            return c - 'A' + 10;
        }
        return -1;
    }
}
