package kr.cnsu.shortsapi.admin.service;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import kr.cnsu.shortsapi.admin.dto.AdmissionScheduleRequestDto;
import kr.cnsu.shortsapi.admin.dto.AdmissionScheduleResponseDto;
import kr.cnsu.shortsapi.audit.service.AuditLogService;
import kr.cnsu.shortsapi.common.exception.ApiException;
import kr.cnsu.shortsapi.schedule.entity.AdmissionSchedule;
import kr.cnsu.shortsapi.schedule.repository.AdmissionScheduleRepository;
import kr.cnsu.shortsapi.user.entity.User;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * S08 입시 일정 관리.
 * - 조회: 로그인한 모든 사용자 (홈 화면 D-n 카드)
 * - 등록·수정·삭제: 관리자, 감사 로그 기록
 * - 자동 생성 규칙이 연결된 일정은 삭제 불가
 * 지난 날짜는 프론트에서 한 번 더 확인받고 보내므로 서버에서는 막지 않습니다.
 */
@Service
@RequiredArgsConstructor
public class AdminScheduleService {

    private final AdmissionScheduleRepository scheduleRepository;
    private final AdminGuard adminGuard;
    private final AuditLogService auditLogService;
    private final JdbcTemplate jdbcTemplate;

    @Transactional(readOnly = true)
    public List<AdmissionScheduleResponseDto> list() {
        return scheduleRepository.findAllByOrderByBaseDateAscIdAsc().stream()
                .map(AdmissionScheduleResponseDto::from)
                .toList();
    }

    @Transactional
    public AdmissionScheduleResponseDto create(Long actorId, AdmissionScheduleRequestDto request) {
        User actor = adminGuard.requireActiveAdmin(actorId);
        AdmissionSchedule schedule = scheduleRepository.save(
                AdmissionSchedule.create(request.name().trim(), parseDate(request.baseDate())));
        audit(actor, "입시 일정 등록", schedule);
        return AdmissionScheduleResponseDto.from(schedule);
    }

    @Transactional
    public AdmissionScheduleResponseDto update(Long actorId, Long scheduleId, AdmissionScheduleRequestDto request) {
        User actor = adminGuard.requireActiveAdmin(actorId);
        AdmissionSchedule schedule = loadSchedule(scheduleId);
        schedule.update(request.name().trim(), parseDate(request.baseDate()));
        audit(actor, "입시 일정 수정", schedule);
        return AdmissionScheduleResponseDto.from(schedule);
    }

    @Transactional
    public void delete(Long actorId, Long scheduleId) {
        User actor = adminGuard.requireActiveAdmin(actorId);
        // 동시 AutoTrigger 생성·수정과 직렬화하기 위해 일정 행 배타적 잠금 확보 (v2.28)
        AdmissionSchedule schedule = scheduleRepository.findForUpdateById(scheduleId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "SCHEDULE_NOT_FOUND",
                        "입시 일정을 찾을 수 없습니다."));

        Integer linkedTriggers = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM auto_triggers WHERE schedule_id = ?", Integer.class, scheduleId);
        if (linkedTriggers != null && linkedTriggers > 0) {
            throw new ApiException(HttpStatus.CONFLICT, "SCHEDULE_HAS_TRIGGERS",
                    "이 일정에 연결된 자동 생성 규칙이 " + linkedTriggers
                            + "건(활성/비활성 포함) 있어 삭제할 수 없습니다. 먼저 규칙을 수정하거나 삭제해 주세요.");
        }

        scheduleRepository.delete(schedule);
        audit(actor, "입시 일정 삭제", schedule);
    }

    private AdmissionSchedule loadSchedule(Long scheduleId) {
        return scheduleRepository.findById(scheduleId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "SCHEDULE_NOT_FOUND",
                        "입시 일정을 찾을 수 없습니다."));
    }

    private static LocalDate parseDate(String value) {
        try {
            LocalDate parsed = LocalDate.parse(value.trim());
            int year = parsed.getYear();
            if (year < 2000 || year > 2100) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_DATE",
                        "기준일자는 2000~2100년 사이의 날짜로 입력해 주세요.");
            }
            return parsed;
        } catch (DateTimeParseException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_DATE",
                    "날짜는 YYYY-MM-DD 형식으로 입력해 주세요.");
        }
    }

    private void audit(User actor, String action, AdmissionSchedule schedule) {
        auditLogService.record(actor.getId(), actor.getName(), action,
                schedule.getName() + " (" + schedule.getBaseDate() + ")");
    }
}
