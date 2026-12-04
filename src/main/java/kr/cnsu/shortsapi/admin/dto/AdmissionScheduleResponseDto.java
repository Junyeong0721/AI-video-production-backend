package kr.cnsu.shortsapi.admin.dto;

public record AdmissionScheduleResponseDto(
        Long id,
        String name,
        String baseDate
) {}