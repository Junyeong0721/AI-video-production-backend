package kr.cnsu.shortsapi.common.config;

import jakarta.servlet.http.HttpServletRequest;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * 보안 필터(Rate Limit · 계정 상태 강제 · 공개 경로 토큰 스킵)가 공유하는 요청 경로 정규화 유틸리티 (v2.16.1).
 * - HttpServletRequest.getRequestURI()는 퍼센트 인코딩(%69 등)이 그대로 남아 있어,
 *   Tomcat이 컨트롤러로 라우팅할 때 디코딩되는 경로와 불일치가 생겨 필터 매칭을 우회할 수 있습니다.
 * - RFC 3986 %XX 디코딩 + 경로 파라미터(;jsessionid 등) 제거 + 연속 슬래시·후행 슬래시 정규화를 일관 적용합니다.
 */
public final class RequestPathNormalizer {

    private RequestPathNormalizer() {}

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
                inParam = true;
            } else if (!inParam) {
                sb.append(c);
                prevSlash = false;
            }
        }
        if (sb.isEmpty()) {
            return "/";
        }
        if (sb.charAt(0) != '/') {
            sb.insert(0, '/');
        }
        while (sb.length() > 1 && sb.charAt(sb.length() - 1) == '/') {
            sb.setLength(sb.length() - 1);
        }
        return sb.toString();
    }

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
