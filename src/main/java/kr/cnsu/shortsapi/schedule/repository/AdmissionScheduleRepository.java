package kr.cnsu.shortsapi.schedule.repository;

import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import kr.cnsu.shortsapi.schedule.entity.AdmissionSchedule;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;

public interface AdmissionScheduleRepository extends JpaRepository<AdmissionSchedule, Long> {

    List<AdmissionSchedule> findAllByOrderByBaseDateAscIdAsc();

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<AdmissionSchedule> findForUpdateById(Long id);
}
