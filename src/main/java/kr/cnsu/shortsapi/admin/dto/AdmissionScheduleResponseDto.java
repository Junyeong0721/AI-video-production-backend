package kr.cnsu.shortsapi.admin.dto;

import kr.cnsu.shortsapi.schedule.entity.AdmissionSchedule;

/**
 * S08 입시 일정 및 홈 대시보드 D-day 카드 응답 DTO.
 *
 * <ul>
 *   <li>연결 화면/API: 홈 화면 D-n 카드, S08 입시 일정 관리 탭 → {@code /api/v1/admin/schedules}</li>
 *   <li>연결 엔티티/DB: {@link AdmissionSchedule} ({@code admission_schedules} 테이블)</li>
 * </ul>
 *
 * @param id       입시 일정 PK
 * @param name     입시 일정 명칭
 * @param baseDate 기준일자 ("YYYY-MM-DD" 문자열)
 */
public record AdmissionScheduleResponseDto(
        Long id,
        String name,
        String baseDate
) {

    /**
     * {@link AdmissionSchedule} 엔티티를 프론트엔드 계약("YYYY-MM-DD" 문자열 날짜)에 맞춰 변환합니다.
     */
    public static AdmissionScheduleResponseDto from(AdmissionSchedule schedule) {
        return new AdmissionScheduleResponseDto(
                schedule.getId(),
                schedule.getName(),
                schedule.getBaseDate().toString()
        );
    }
}
