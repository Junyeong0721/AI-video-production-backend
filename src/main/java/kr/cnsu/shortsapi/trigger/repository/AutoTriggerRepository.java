package kr.cnsu.shortsapi.trigger.repository;

import java.util.List;
import kr.cnsu.shortsapi.trigger.entity.AutoTrigger;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AutoTriggerRepository extends JpaRepository<AutoTrigger, Long> {

    List<AutoTrigger> findAllByOrderByIdDesc();
}
