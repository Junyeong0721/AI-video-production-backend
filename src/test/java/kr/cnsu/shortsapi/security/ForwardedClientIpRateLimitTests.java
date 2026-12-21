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
 * 실제 내장 Tomcat({@code RemoteIpValve}) 환경에서 {@code X-Forwarded-For} 헤더 위조를 통한
 * 로그인 속도 제한(Rate Limit) 우회 공격을 차단하는지 검증하는 통합 테스트.
 *
 * <p>연결 구성요소:
 * <ul>
 *   <li>인증 API({@code POST /api/v1/auth/login}) 및 {@code ApiRateLimitFilter}</li>
 *   <li>Tomcat {@code RemoteIpValve}(신뢰 프록시 기반 실제 클라이언트 IP 추출)</li>
 * </ul>
 *
 * <p>보안 원리: Cloudflare 같은 리버스 프록시는 실제 접속 IP를 {@code X-Forwarded-For} 맨 오른쪽에 덧붙인다.
 * 공격자가 요청 시 맨 왼쪽에 가짜 IP를 매번 바꿔 넣더라도, 오른쪽 실제 접속 IP가 같으면
 * 동일 사용자의 버킷으로 합산하여 분당 로그인 횟수 제한을 강제한다.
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

    /**
     * 지정한 {@code X-Forwarded-For} 헤더를 실어 실패하는 로그인 HTTP 요청을 전송하고 응답 상태 코드를 반환한다.
     *
     * @param forwardedFor 테스트할 {@code X-Forwarded-For} 헤더 값(예: {@code "가짜왼쪽IP, 실제오른쪽IP"})
     * @return HTTP 응답 상태 코드(401 인증 실패 또는 429 속도 제한 차단)
     */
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

    /**
     * 방어 대상 공격: 공격자가 {@code X-Forwarded-For} 맨 왼쪽 IP를 매 요청마다 교체해 로그인 브루트포스 제한을 우회하려는 시도.
     * 분당 한도(3회) 초과 시 4회째 요청이 429로 차단되며, 오른쪽 실제 접속 IP가 다른 정상 사용자는 별도 버킷으로 격리됨을 확인한다.
     */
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
