package kr.cnsu.shortsapi.admin.dto;

import kr.cnsu.shortsapi.schedule.entity.AdmissionSchedule;

public record AdmissionScheduleResponseDto(
        Long id,
        String name,
        String baseDate
) {

    /** baseDate는 프론트와 같은 "YYYY-MM-DD" 형식 */
    public static AdmissionScheduleResponseDto from(AdmissionSchedule schedule) {
        return new AdmissionScheduleResponseDto(
                schedule.getId(),
                schedule.getName(),
                schedule.getBaseDate().toString()
        );
    }
}
