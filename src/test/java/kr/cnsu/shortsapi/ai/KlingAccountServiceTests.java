package kr.cnsu.shortsapi.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import kr.cnsu.shortsapi.admin.dto.KlingQuotaResponseDto;
import kr.cnsu.shortsapi.ai.config.AiPipelineProperties;
import kr.cnsu.shortsapi.ai.service.KlingAccountService;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Kling 계정 리소스 팩 잔여량(크레딧/유닛) 조회 서비스 {@link KlingAccountService}의 계약을 검증하는 단위 테스트.
 *
 * <p><b>검증 대상 계약</b>:
 * <ul>
 *   <li>{@code status="online"} 리소스 팩만 합산하고 만료({@code expired}) 팩은 잔여량에서 제외</li>
 *   <li>Bearer 인증 헤더·조회 기간 쿼리 파라미터 전달 및 응답 DTO에 API 키가 절대 노출되지 않는 보안 규칙</li>
 *   <li>5분 인메모리 캐싱 동작({@code refresh=false} 재사용 vs {@code refresh=true} 강제 재조회)</li>
 *   <li>API 키 미설정({@code NOT_CONFIGURED}) 및 원격 5xx 오류({@code ERROR}) 시 예외 전파 없이 안전한 상태 DTO 반환</li>
 * </ul>
 * <p><b>유료 API 격리 ($0)</b>: 로컬 임시 {@link HttpServer}(127.0.0.1)로 {@code /account/costs} 엔드포인트를
 * 모킹하므로 실제 Kling API나 네트워크를 전혀 호출하지 않습니다.
 */
class KlingAccountServiceTests {

    private final ObjectMapper objectMapper = JsonMapper.builder().build();

    /**
     * 정상 응답에서 {@code online} 팩만 합산(622/637)하고 만료 팩을 제외하며,
     * 응답 문자열에 비밀 API 키가 포함되지 않고, 5분 캐시 및 강제 새로고침({@code refresh=true})이 정확히 동작하는지 검증한다.
     */
    @Test
    void sumsOnlineResourcePacksCachesResultAndHidesKey() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<String> auth = new AtomicReference<>();
        AtomicReference<String> query = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/account/costs", ex -> {
            calls.incrementAndGet();
            auth.set(ex.getRequestHeaders().getFirst("Authorization"));
            query.set(ex.getRequestURI().getQuery());
            byte[] body = """
                    {"code":0,"message":"ok","data":{"code":0,"msg":"ok","resource_pack_subscribe_infos":[
                      {"resource_pack_name":"Trial-Video-Flagship-637Units","resource_pack_tier":"flagship",
                       "resource_pack_applicable_models":"Kling 4.0","total_quantity":637.0,"remaining_quantity":622.0,
                       "invalid_time":1799539200000,"status":"online"},
                      {"resource_pack_name":"Old pack","resource_pack_tier":"general","total_quantity":200.0,
                       "remaining_quantity":118.0,"invalid_time":1727366400000,"status":"expired"}
                    ]}}
                    """.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(body);
            }
        });
        server.start();
        try {
            AiPipelineProperties props = new AiPipelineProperties();
            props.getKling().setApiKey("secret-kling-key");
            props.getKling().setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
            KlingAccountService service = new KlingAccountService(props, objectMapper);

            KlingQuotaResponseDto quota = service.getQuota(false);
            assertThat(quota.state()).isEqualTo("OK");
            assertThat(quota.remainingUnits()).isEqualTo(622.0);
            assertThat(quota.totalUnits()).isEqualTo(637.0);
            assertThat(quota.packs()).hasSize(2);
            assertThat(auth.get()).isEqualTo("Bearer secret-kling-key");
            assertThat(query.get()).contains("start_time=").contains("end_time=");
            assertThat(quota.toString()).doesNotContain("secret-kling-key");

            // 5분 캐시: 다시 불러도 Kling을 또 호출하지 않음, refresh=true면 다시 조회
            service.getQuota(false);
            assertThat(calls.get()).isEqualTo(1);
            service.getQuota(true);
            assertThat(calls.get()).isEqualTo(2);
        } finally {
            server.stop(0);
        }
    }

    /**
     * API 키가 비어 있을 때 {@code NOT_CONFIGURED}를, Kling 서버가 HTTP 500을 반환할 때 {@code ERROR} 상태 DTO를 반환하며
     * 대시보드 UI가 깨지지 않도록 예외를 던지지 않는지 검증한다.
     */
    @Test
    void reportsNotConfiguredAndErrorsWithoutThrowing() throws Exception {
        AiPipelineProperties noKey = new AiPipelineProperties();
        noKey.getKling().setApiKey("");
        assertThat(new KlingAccountService(noKey, objectMapper).getQuota(false).state()).isEqualTo("NOT_CONFIGURED");

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/account/costs", ex -> {
            ex.sendResponseHeaders(500, -1);
            ex.close();
        });
        server.start();
        try {
            AiPipelineProperties props = new AiPipelineProperties();
            props.getKling().setApiKey("k");
            props.getKling().setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
            KlingQuotaResponseDto quota = new KlingAccountService(props, objectMapper).getQuota(false);
            assertThat(quota.state()).isEqualTo("ERROR");
            assertThat(quota.message()).contains("HTTP 500");
        } finally {
            server.stop(0);
        }
    }
}
