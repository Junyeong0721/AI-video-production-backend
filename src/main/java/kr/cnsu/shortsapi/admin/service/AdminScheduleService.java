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
 * S08 입시 일정 관리 서비스.
 *
 * <ul>
 *   <li>연결 화면/API: {@code AdminScheduleController} ({@code /api/v1/admin/schedules}), 홈 화면 D-day 카드, S07 자동 생성 트리거</li>
 *   <li>연결 DB: {@code admission_schedules} ({@link AdmissionScheduleRepository}) 및 참조 무결성 확인용 {@code auto_triggers}</li>
 *   <li>핵심 도메인·동시성 규칙:
 *     <ul>
 *       <li>조회: 로그인한 모든 사용자 허용</li>
 *       <li>등록·수정·삭제: 활성 관리자 전용 + 감사 로그 기록</li>
 *       <li>삭제 시 비관적 행 잠금({@code FOR UPDATE})으로 동시 {@code AutoTrigger} 연결 경합을 직렬화하고,
 *           연결된 자동 생성 규칙이 1건이라도 있으면(활성/비활성 무관) {@code 409 CONFLICT}로 삭제를 차단합니다.</li>
 *       <li>지난 날짜는 프론트엔드에서 사전 확인을 거친 뒤 전달되므로 서버에서는 과거 여부 대신 유효 연도(2000~2100)만 검증합니다.</li>
 *     </ul>
 *   </li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class AdminScheduleService {

    private final AdmissionScheduleRepository scheduleRepository;
    private final AdminGuard adminGuard;
    private final AuditLogService auditLogService;
    private final JdbcTemplate jdbcTemplate;

    // ==========================================================================
    // 1. 입시 일정 조회 · 등록 · 수정 · 삭제
    // ==========================================================================

    /**
     * 전체 입시 일정을 기준일자 오름차순(동일 날짜는 ID 오름차순)으로 조회합니다.
     */
    @Transactional(readOnly = true)
    public List<AdmissionScheduleResponseDto> list() {
        return scheduleRepository.findAllByOrderByBaseDateAscIdAsc().stream()
                .map(AdmissionScheduleResponseDto::from)
                .toList();
    }

    /**
     * 신규 입시 일정을 등록하고 감사 로그를 기록합니다. (관리자 전용)
     */
    @Transactional
    public AdmissionScheduleResponseDto create(Long actorId, AdmissionScheduleRequestDto request) {
        User actor = adminGuard.requireActiveAdmin(actorId);
        AdmissionSchedule schedule = scheduleRepository.save(
                AdmissionSchedule.create(request.name().trim(), parseDate(request.baseDate())));
        audit(actor, "입시 일정 등록", schedule);
        return AdmissionScheduleResponseDto.from(schedule);
    }

    /**
     * 기존 입시 일정의 일정명과 기준일자를 수정합니다. (관리자 전용, JPA 변경 감지로 반영)
     */
    @Transactional
    public AdmissionScheduleResponseDto update(Long actorId, Long scheduleId, AdmissionScheduleRequestDto request) {
        User actor = adminGuard.requireActiveAdmin(actorId);
        AdmissionSchedule schedule = loadSchedule(scheduleId);
        schedule.update(request.name().trim(), parseDate(request.baseDate()));
        audit(actor, "입시 일정 수정", schedule);
        return AdmissionScheduleResponseDto.from(schedule);
    }

    /**
     * 연결된 자동 생성 규칙이 없는 입시 일정을 안전하게 삭제합니다. (관리자 전용)
     *
     * <p><strong>동시성 보호 이유:</strong> {@code COUNT(*)} 확인과 {@code DELETE} 사이에 다른 관리자가
     * 해당 일정으로 {@code auto_triggers}를 추가할 수 있으므로, {@code findForUpdateById}로
     * 일정 행에 배타 잠금을 먼저 획득해 트리거 생성·수정 트랜잭션과 직렬화합니다.
     */
    @Transactional
    public void delete(Long actorId, Long scheduleId) {
        User actor = adminGuard.requireActiveAdmin(actorId);
        // 동시 AutoTrigger 생성·수정과 직렬화하기 위해 일정 행 배타적 잠금 확보 (v2.28)
        AdmissionSchedule schedule = scheduleRepository.findForUpdateById(scheduleId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "SCHEDULE_NOT_FOUND",
                        "입시 일정을 찾을 수 없습니다."));

        // 활성·비활성 구분 없이 참조 중인 트리거가 하나라도 있으면 외래키 오류 대신 명확한 안내(409)를 반환합니다.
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

    // ==========================================================================
    // 2. 내부 조회 · 날짜 검증 · 감사 로그 헬퍼
    // ==========================================================================

    /** PK로 입시 일정을 조회하며 존재하지 않으면 {@code 404 SCHEDULE_NOT_FOUND}를 발생시킵니다. */
    private AdmissionSchedule loadSchedule(Long scheduleId) {
        return scheduleRepository.findById(scheduleId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "SCHEDULE_NOT_FOUND",
                        "입시 일정을 찾을 수 없습니다."));
    }

    /**
     * {@code YYYY-MM-DD} 날짜 문자열을 파싱하고 오타 방지용 허용 연도(2000~2100년)를 검증합니다.
     */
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

    /** 입시 일정 변경 이력을 {@code 일정명 (기준일자)} 형식으로 감사 로그에 기록합니다. */
    private void audit(User actor, String action, AdmissionSchedule schedule) {
        auditLogService.record(actor.getId(), actor.getName(), action,
                schedule.getName() + " (" + schedule.getBaseDate() + ")");
    }
}
