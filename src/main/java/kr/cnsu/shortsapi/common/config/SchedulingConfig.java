package kr.cnsu.shortsapi.common.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 백그라운드 스케줄러 활성화 설정.
 * - 운영/로컬 개발에서는 기본 활성화(app.scheduler.enabled=true).
 * - 테스트 환경(src/test/resources/application.yaml)에서는 false로 두어
 *   통합 테스트가 비동기 타이머와 경합하지 않고 결정적으로 각 스케줄러를 직접 호출하도록 보장합니다.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "app.scheduler.enabled", havingValue = "true", matchIfMissing = true)
public class SchedulingConfig {
}
