package kr.cnsu.shortsapi.trigger.service;

import java.util.List;
import java.util.Set;
import kr.cnsu.shortsapi.admin.service.AdminGuard;
import kr.cnsu.shortsapi.audit.service.AuditLogService;
import kr.cnsu.shortsapi.common.exception.ApiException;
import kr.cnsu.shortsapi.request.dto.AutoTriggerRequestDto;
import kr.cnsu.shortsapi.request.dto.AutoTriggerResponseDto;
import kr.cnsu.shortsapi.schedule.repository.AdmissionScheduleRepository;
import kr.cnsu.shortsapi.trigger.entity.AutoTrigger;
import kr.cnsu.shortsapi.trigger.repository.AutoTriggerRepository;
import kr.cnsu.shortsapi.user.entity.User;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * S04 입시 일정 기반 D-n 자동 생성 규칙 CRUD·토글을 처리하는 관리자 전용 서비스입니다.
 *
 * <p>연결 구성요소:
 * <ul>
 *   <li>호출 측: {@link kr.cnsu.shortsapi.trigger.controller.AutoTriggerController} (S04 자동 생성 규칙 화면)</li>
 *   <li>DB 테이블: {@code auto_triggers} ({@link AutoTriggerRepository}), {@code admission_schedules} ({@link AdmissionScheduleRepository})</li>
 *   <li>연계 서비스: {@code AdminGuard}(최신 DB 기반 관리자 권한 검증), {@link AuditLogService}(등록·수정·토글·삭제 전 행위 감사 로그 기록)</li>
 * </ul>
 *
 * <p>핵심 규칙 및 동시성 불변식:
 * <ul>
 *   <li>기준 입시 일정이 실제 DB에 존재해야 하며, 영상 길이는 {@code 10 / 15 / 20 / 25 / 30}초 중 하나여야 합니다.</li>
 *   <li>잠금 순서 통일: 규칙 수정 시 항상 {@code admission_schedules}(부모) → {@code auto_triggers}(자식) 순서로
 *       비관적 쓰기 락을 획득하여 입시 일정 삭제·스케줄러 실행과의 데드락을 방지합니다.</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class AutoTriggerService {

    /** 포털 쇼츠 정책상 허용되는 영상 길이(초) 집합 */
    private static final Set<Integer> ALLOWED_DURATIONS = Set.of(10, 15, 20, 25, 30);

    private final AutoTriggerRepository triggerRepository;
    private final AdmissionScheduleRepository scheduleRepository;
    private final AdminGuard adminGuard;
    private final AuditLogService auditLogService;

    /**
     * 전체 자동 생성 규칙 목록을 최신 등록순(ID 내림차순)으로 조회합니다.
     *
     * @param actorId 요청한 관리자 사용자 ID
     * @return 자동 생성 규칙 응답 DTO 목록
     */
    @Transactional(readOnly = true)
    public List<AutoTriggerResponseDto> list(Long actorId) {
        adminGuard.requireActiveAdmin(actorId);
        return triggerRepository.findAllByOrderByIdDesc().stream()
                .map(AutoTriggerResponseDto::from)
                .toList();
    }

    /**
     * 새 자동 생성 규칙을 등록하고 감사 로그를 남깁니다.
     *
     * @param actorId 작업 수행 관리자 ID
     * @param request 신규 규칙 설정 DTO
     * @return 생성된 자동 생성 규칙 DTO
     */
    @Transactional
    public AutoTriggerResponseDto create(Long actorId, AutoTriggerRequestDto request) {
        User actor = adminGuard.requireActiveAdmin(actorId);
        validate(request);
        String safeVoice = (request.ttsVoice() == null || request.ttsVoice().isBlank())
                ? "kling-native" : request.ttsVoice().trim();
        AutoTrigger trigger = triggerRepository.save(AutoTrigger.create(
                request.name().trim(), request.scheduleId(), request.offsetDays(),
                request.durationSec(), safeVoice, request.active()));
        audit(actor, "자동 생성 규칙 등록", trigger);
        return AutoTriggerResponseDto.from(trigger);
    }

    /**
     * 기존 자동 생성 규칙을 수정하고 감사 로그를 남깁니다.
     *
     * @param actorId   작업 수행 관리자 ID
     * @param triggerId 수정 대상 규칙 ID
     * @param request   수정할 규칙 설정 DTO
     * @return 수정된 자동 생성 규칙 DTO
     */
    @Transactional
    public AutoTriggerResponseDto update(Long actorId, Long triggerId, AutoTriggerRequestDto request) {
        User actor = adminGuard.requireActiveAdmin(actorId);
        // 잠금 순서 통일(admission_schedules -> auto_triggers)로 데드락·last_triggered_at 유실 경합 동시 차단 (v2.30)
        validate(request);
        AutoTrigger trigger = loadTriggerForUpdate(triggerId);
        String safeVoice = (request.ttsVoice() == null || request.ttsVoice().isBlank())
                ? "kling-native" : request.ttsVoice().trim();
        trigger.update(request.name().trim(), request.scheduleId(), request.offsetDays(),
                request.durationSec(), safeVoice, request.active());
        audit(actor, "자동 생성 규칙 수정", trigger);
        return AutoTriggerResponseDto.from(trigger);
    }

    /**
     * 자동 생성 규칙의 활성({@code active}) 상태를 켜거나 끄고 감사 로그를 남깁니다.
     *
     * @param actorId   작업 수행 관리자 ID
     * @param triggerId 대상 규칙 ID
     * @param active    변경할 활성화 상태
     * @return 변경된 자동 생성 규칙 DTO
     */
    @Transactional
    public AutoTriggerResponseDto toggle(Long actorId, Long triggerId, boolean active) {
        User actor = adminGuard.requireActiveAdmin(actorId);
        AutoTrigger trigger = loadTriggerForUpdate(triggerId);
        trigger.changeActive(active);
        audit(actor, active ? "자동 생성 규칙 활성화" : "자동 생성 규칙 비활성화", trigger);
        return AutoTriggerResponseDto.from(trigger);
    }

    /**
     * 자동 생성 규칙을 삭제하고 감사 로그를 남깁니다.
     *
     * @param actorId   작업 수행 관리자 ID
     * @param triggerId 삭제 대상 규칙 ID
     */
    @Transactional
    public void delete(Long actorId, Long triggerId) {
        User actor = adminGuard.requireActiveAdmin(actorId);
        AutoTrigger trigger = loadTriggerForUpdate(triggerId);
        triggerRepository.delete(trigger);
        audit(actor, "자동 생성 규칙 삭제", trigger);
    }

    /**
     * 허용 영상 길이와 기준 입시 일정 존재 여부를 검증합니다.
     * 기준 일정 조회 시 {@code FOR UPDATE} 락을 잡아 트랜잭션 커밋 전 일정이 동시 삭제되어 FK 위반(500)이 나는 것을 막습니다.
     */
    private void validate(AutoTriggerRequestDto request) {
        if (!ALLOWED_DURATIONS.contains(request.durationSec())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_DURATION",
                    "영상 길이는 10초, 15초, 20초, 25초, 30초 중 하나여야 합니다.");
        }
        if (scheduleRepository.findForUpdateById(request.scheduleId()).isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "SCHEDULE_NOT_FOUND",
                    "기준 입시 일정을 찾을 수 없습니다.");
        }
    }

    /** 수정·토글·삭제 전 규칙 행에 비관적 쓰기 락을 확보하며, 없으면 404 예외를 던집니다. */
    private AutoTrigger loadTriggerForUpdate(Long triggerId) {
        return triggerRepository.findForUpdateById(triggerId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "TRIGGER_NOT_FOUND",
                        "자동 생성 규칙을 찾을 수 없습니다."));
    }

    /** 규칙 변경 이력을 감사 로그 테이블에 기록합니다. */
    private void audit(User actor, String action, AutoTrigger trigger) {
        auditLogService.record(actor.getId(), actor.getName(), action, trigger.getName());
    }
}
