package kr.cnsu.shortsapi.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * 실제 Tomcat(RemoteIpValve)에서 X-Forwarded-For 맨 왼쪽(클라이언트가 직접 넣을 수 있는 값)을 바꿔도
 * 로그인 횟수 제한을 피할 수 없는지 검증합니다.
 * Cloudflare 같은 프록시는 실제 접속 IP를 맨 오른쪽에 덧붙이므로, 오른쪽 값이 같으면 같은 사람으로 셉니다.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "app.scheduler.enabled=false",
                "app.security.rate-limit.login-per-minute=3"
        })
class ForwardedClientIpRateLimitTests {

    @Value("${local.server.port}")
    private int port;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private int login(String forwardedFor) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/auth/login"))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .header("X-Forwarded-For", forwardedFor)
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"email\":\"nobody@cnsu.ac.kr\",\"password\":\"wrong-pass-1\",\"remember\":false}"))
                .build();
        return http.send(req, HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    @Test
    void spoofedLeftmostForwardedForCannotBypassLoginRateLimit() throws Exception {
        // 실제 접속 IP(오른쪽, 프록시가 덧붙인 값)는 같고, 공격자가 넣은 왼쪽 값만 매번 바꿈
        assertThat(login("10.9.9.1, 198.51.100.7")).isEqualTo(401);
        assertThat(login("10.9.9.2, 198.51.100.7")).isEqualTo(401);
        assertThat(login("10.9.9.3, 198.51.100.7")).isEqualTo(401);
        assertThat(login("10.9.9.4, 198.51.100.7")).isEqualTo(429);

        // 다른 실제 IP는 별도로 셈
        assertThat(login("10.9.9.5, 198.51.100.8")).isEqualTo(401);
    }
}
