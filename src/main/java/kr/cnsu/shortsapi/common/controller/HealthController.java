package kr.cnsu.shortsapi.common.controller;

import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 백엔드 API 서버 생존 상태(Liveness/Health Check)를 확인하는 공개 컨트롤러.
 *
 * <p>시스템 내 역할 및 연결 구조:
 * <ul>
 *   <li>{@link kr.cnsu.shortsapi.common.config.SecurityConfig}의 {@code PUBLIC_PATHS}에 포함되어 인증 없이 호출됩니다.</li>
 *   <li>배포 파이프라인, 로드밸런서/리버스 프록시, 프론트엔드 초기 연결 점검에서 {@code GET /api/v1/health}로 사용합니다.</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1")
public class HealthController {

    /** 응답 타임스탬프를 한국 표준시(KST, +09:00)로 표시하기 위한 타임존 */
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    /**
     * 서버 정상 기동 여부({@code status=UP}), 서비스 식별자({@code shortsapi}), 현재 KST 시각을 반환합니다.
     */
    @GetMapping("/health")
    public Map<String, Object> health() {
        return Map.of(
                "status", "UP",
                "service", "shortsapi",
                "timestamp", OffsetDateTime.now(KST).toString()
        );
    }
}
