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
 * S04 자동 생성 규칙 (관리자 전용).
 * - 기준 입시 일정이 있어야 함, D-0 ~ D-90, 길이 15/20/30초
 * - 등록·수정·삭제·켜기/끄기 모두 감사 로그 기록
 */
@Service
@RequiredArgsConstructor
public class AutoTriggerService {

    private static final Set<Integer> ALLOWED_DURATIONS = Set.of(15, 20, 30);

    private final AutoTriggerRepository triggerRepository;
    private final AdmissionScheduleRepository scheduleRepository;
    private final AdminGuard adminGuard;
    private final AuditLogService auditLogService;

    @Transactional(readOnly = true)
    public List<AutoTriggerResponseDto> list(Long actorId) {
        adminGuard.requireActiveAdmin(actorId);
        return triggerRepository.findAllByOrderByIdDesc().stream()
                .map(AutoTriggerResponseDto::from)
                .toList();
    }

    @Transactional
    public AutoTriggerResponseDto create(Long actorId, AutoTriggerRequestDto request) {
        User actor = adminGuard.requireActiveAdmin(actorId);
        validate(request);
        AutoTrigger trigger = triggerRepository.save(AutoTrigger.create(
                request.name().trim(), request.scheduleId(), request.offsetDays(),
                request.durationSec(), request.ttsVoice().trim(), request.active()));
        audit(actor, "자동 생성 규칙 등록", trigger);
        return AutoTriggerResponseDto.from(trigger);
    }

    @Transactional
    public AutoTriggerResponseDto update(Long actorId, Long triggerId, AutoTriggerRequestDto request) {
        User actor = adminGuard.requireActiveAdmin(actorId);
        AutoTrigger trigger = loadTrigger(triggerId);
        validate(request);
        trigger.update(request.name().trim(), request.scheduleId(), request.offsetDays(),
                request.durationSec(), request.ttsVoice().trim(), request.active());
        audit(actor, "자동 생성 규칙 수정", trigger);
        return AutoTriggerResponseDto.from(trigger);
    }

    @Transactional
    public AutoTriggerResponseDto toggle(Long actorId, Long triggerId, boolean active) {
        User actor = adminGuard.requireActiveAdmin(actorId);
        AutoTrigger trigger = loadTrigger(triggerId);
        trigger.changeActive(active);
        audit(actor, active ? "자동 생성 규칙 활성화" : "자동 생성 규칙 비활성화", trigger);
        return AutoTriggerResponseDto.from(trigger);
    }

    @Transactional
    public void delete(Long actorId, Long triggerId) {
        User actor = adminGuard.requireActiveAdmin(actorId);
        AutoTrigger trigger = loadTrigger(triggerId);
        triggerRepository.delete(trigger);
        audit(actor, "자동 생성 규칙 삭제", trigger);
    }

    private void validate(AutoTriggerRequestDto request) {
        if (!ALLOWED_DURATIONS.contains(request.durationSec())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_DURATION",
                    "영상 길이는 15초, 20초, 30초 중 하나여야 합니다.");
        }
        if (scheduleRepository.findForUpdateById(request.scheduleId()).isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "SCHEDULE_NOT_FOUND",
                    "기준 입시 일정을 찾을 수 없습니다.");
        }
    }

    private AutoTrigger loadTrigger(Long triggerId) {
        return triggerRepository.findById(triggerId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "TRIGGER_NOT_FOUND",
                        "자동 생성 규칙을 찾을 수 없습니다."));
    }

    private void audit(User actor, String action, AutoTrigger trigger) {
        auditLogService.record(actor.getId(), actor.getName(), action, trigger.getName());
    }
}
