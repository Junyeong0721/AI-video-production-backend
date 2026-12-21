package kr.cnsu.shortsapi.common.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Spring {@code @Scheduled} 백그라운드 스케줄러 활성화 설정.
 *
 * <p>시스템 내 역할 및 연결 구조:
 * <ul>
 *   <li>{@link kr.cnsu.shortsapi.publication.scheduler.PublicationScheduler}(예약 배포 자동 공개)를 비롯한
 *       백엔드 내 모든 {@code @Scheduled} 작업의 실행 여부를 프로퍼티 하나로 제어합니다.</li>
 *   <li>운영 및 로컬 개발 환경에서는 기본 활성화({@code app.scheduler.enabled=true}, 미지정 시에도 활성화)됩니다.</li>
 *   <li>테스트 환경({@code src/test/resources/application.yaml})에서는 {@code false}로 설정하여
 *       통합 테스트가 백그라운드 타이머와 경합하지 않고 결정적으로 스케줄러 메서드를 직접 호출할 수 있게 보장합니다.</li>
 * </ul>
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "app.scheduler.enabled", havingValue = "true", matchIfMissing = true)
public class SchedulingConfig {
}
