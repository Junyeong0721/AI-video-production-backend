package kr.cnsu.shortsapi.trigger.repository;

import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import kr.cnsu.shortsapi.trigger.entity.AutoTrigger;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface AutoTriggerRepository extends JpaRepository<AutoTrigger, Long> {

    List<AutoTrigger> findAllByOrderByIdDesc();

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT t FROM AutoTrigger t WHERE t.id = :id")
    Optional<AutoTrigger> findForUpdateById(@Param("id") Long id);
}
