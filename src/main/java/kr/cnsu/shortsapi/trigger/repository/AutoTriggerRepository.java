package kr.cnsu.shortsapi.trigger.repository;

import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import kr.cnsu.shortsapi.trigger.entity.AutoTrigger;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * 자동 영상 생성 규칙({@code auto_triggers}) 테이블 접근을 담당하는 Spring Data JPA 리포지토리입니다.
 *
 * <p>연결 구성요소:
 * <ul>
 *   <li>사용처: {@link kr.cnsu.shortsapi.trigger.service.AutoTriggerService} (관리자 규칙 목록 조회·수정·토글·삭제)</li>
 *   <li>병행 접근: {@link kr.cnsu.shortsapi.trigger.scheduler.AutoTriggerScheduler}는 {@code FOR UPDATE OF t SKIP LOCKED} 네이티브 SQL로 동일 테이블을 잠급니다.</li>
 * </ul>
 *
 * <p>동시성 규칙:
 * <ul>
 *   <li>관리자 수정/토글/삭제가 스케줄러의 당일 실행 및 {@code last_triggered_at} 갱신과 충돌하지 않도록
 *       {@link #findForUpdateById(Long)}로 비관적 쓰기 락을 확보합니다.</li>
 * </ul>
 */
public interface AutoTriggerRepository extends JpaRepository<AutoTrigger, Long> {

    /**
     * 모든 자동 생성 규칙을 최신 등록순(ID 내림차순)으로 조회합니다.
     *
     * @return ID 내림차순 자동 생성 규칙 목록
     */
    List<AutoTrigger> findAllByOrderByIdDesc();

    /**
     * 자동 생성 규칙 1건에 {@code SELECT ... FOR UPDATE} 비관적 쓰기 락을 걸고 조회합니다.
     * 스케줄러 실행과의 경합 및 동시 관리자 수정 유실을 방지합니다.
     *
     * @param id 조회할 자동 생성 규칙 ID
     * @return 행 잠금이 확보된 규칙 (없으면 {@link Optional#empty()})
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT t FROM AutoTrigger t WHERE t.id = :id")
    Optional<AutoTrigger> findForUpdateById(@Param("id") Long id);
}
