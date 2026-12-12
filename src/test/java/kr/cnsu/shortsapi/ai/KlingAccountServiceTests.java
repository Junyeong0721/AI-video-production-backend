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

class KlingAccountServiceTests {

    private final ObjectMapper objectMapper = JsonMapper.builder().build();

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
