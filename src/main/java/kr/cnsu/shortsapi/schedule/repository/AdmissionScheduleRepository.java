package kr.cnsu.shortsapi.schedule.repository;

import java.util.List;
import kr.cnsu.shortsapi.schedule.entity.AdmissionSchedule;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AdmissionScheduleRepository extends JpaRepository<AdmissionSchedule, Long> {

    List<AdmissionSchedule> findAllByOrderByBaseDateAscIdAsc();
}
