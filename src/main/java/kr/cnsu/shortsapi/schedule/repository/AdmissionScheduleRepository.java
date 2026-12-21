package kr.cnsu.shortsapi.schedule.repository;

import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import kr.cnsu.shortsapi.schedule.entity.AdmissionSchedule;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;

/**
 * 입시 일정 마스터({@code admission_schedules}) 테이블 접근을 담당하는 Spring Data JPA 리포지토리입니다.
 *
 * <p>연결 구성요소:
 * <ul>
 *   <li>사용처: 관리자 입시 일정 관리 서비스, 홈 대시보드 일정 조회, {@link kr.cnsu.shortsapi.trigger.service.AutoTriggerService}(규칙 생성/수정 시 기준 일정 존재·잠금 검증)</li>
 * </ul>
 *
 * <p>동시성 규칙:
 * <ul>
 *   <li>자동 생성 규칙이 기준 입시 일정을 참조할 때 일정이 동시에 삭제되어 외래키 오류(500)가 나지 않도록
 *       {@link #findForUpdateById(Long)}로 비관적 쓰기 락을 먼저 잡습니다({@code admission_schedules -> auto_triggers} 잠금 순서 통일).</li>
 * </ul>
 */
public interface AdmissionScheduleRepository extends JpaRepository<AdmissionSchedule, Long> {

    /**
     * 모든 입시 일정을 기준 날짜 오름차순(동일 날짜면 ID 오름차순)으로 조회합니다.
     *
     * @return 다가오는 순서대로 정렬된 입시 일정 목록
     */
    List<AdmissionSchedule> findAllByOrderByBaseDateAscIdAsc();

    /**
     * 입시 일정 1건을 {@code SELECT ... FOR UPDATE} 비관적 쓰기 락으로 조회합니다.
     * 규칙 등록/수정과 입시 일정 삭제 간의 동시성 충돌 및 데드락을 방지하는 데 사용합니다.
     *
     * @param id 조회할 입시 일정 ID
     * @return 잠금이 확보된 입시 일정(없으면 {@link Optional#empty()})
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<AdmissionSchedule> findForUpdateById(Long id);
}
