package kr.cnsu.shortsapi.admin.dto;

public record AdmissionScheduleResponse(
        Long id,
        String name,
        String baseDate
) {}