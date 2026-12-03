package kr.cnsu.shortsapi.request.dto;

public record AutoTriggerResponse(
        Long id,
        String name,
        Long scheduleId,
        int offsetDays,
        int durationSec,
        String ttsVoice,
        boolean active,
        String lastTriggeredAt
) {}