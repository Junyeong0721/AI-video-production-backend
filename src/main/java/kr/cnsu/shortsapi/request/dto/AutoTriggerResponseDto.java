package kr.cnsu.shortsapi.request.dto;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import kr.cnsu.shortsapi.trigger.entity.AutoTrigger;

/**
 * 입시 일정 연동 자동 생성 트리거 조회 응답 DTO.
 *
 * <p>관리자 화면(S08)의 {@code GET/POST/PUT/PATCH /api/v1/triggers} 응답으로 반환되며,
 * {@link AutoTrigger} 엔티티를 한국 표준시(KST) 기반 표시 모델로 변환합니다.
 *
 * @param id              자동 트리거 PK
 * @param name            트리거 규칙 표시명
 * @param scheduleId      연동된 입시 일정 PK
 * @param offsetDays      기준 일정 대비 사전 실행 일수 (D-N)
 * @param durationSec     목표 영상 길이(초)
 * @param ttsVoice        적용 TTS 성우 코드
 * @param active          현재 활성화 여부
 * @param lastTriggeredAt 마지막 자동 실행 시각 ({@code "yyyy-MM-dd HH:mm"} KST, 미실행 시 {@code null})
 */
public record AutoTriggerResponseDto(
        Long id,
        String name,
        Long scheduleId,
        int offsetDays,
        int durationSec,
        String ttsVoice,
        boolean active,
        String lastTriggeredAt
) {

    /** UTC {@code Instant}를 한국 표준시(Asia/Seoul) 분 단위 문자열로 포맷하는 스레드 안전 포매터 */
    private static final DateTimeFormatter KST_MINUTE =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.of("Asia/Seoul"));

    /** {@link AutoTrigger} 엔티티를 응답 DTO로 변환합니다 ({@code lastTriggeredAt}은 KST "yyyy-MM-dd HH:mm", 미실행 시 null). */
    public static AutoTriggerResponseDto from(AutoTrigger trigger) {
        return new AutoTriggerResponseDto(
                trigger.getId(),
                trigger.getName(),
                trigger.getScheduleId(),
                trigger.getOffsetDays(),
                trigger.getDurationSec(),
                trigger.getTtsVoice(),
                trigger.isActive(),
                trigger.getLastTriggeredAt() == null ? null : KST_MINUTE.format(trigger.getLastTriggeredAt())
        );
    }
}
