package kr.cnsu.shortsapi.common.controller;

import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class HealthController {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    @GetMapping("/health")
    public Map<String, Object> health() {
        return Map.of(
                "status", "UP",
                "service", "shortsapi",
                "timestamp", OffsetDateTime.now(KST).toString()
        );
    }
}
