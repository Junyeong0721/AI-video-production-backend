package kr.cnsu.shortsapi.request.dto;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import kr.cnsu.shortsapi.trigger.entity.AutoTrigger;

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

    private static final DateTimeFormatter KST_MINUTE =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.of("Asia/Seoul"));

    /** lastTriggeredAt은 "YYYY-MM-DD HH:mm"(KST), 아직 실행된 적 없으면 null */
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
