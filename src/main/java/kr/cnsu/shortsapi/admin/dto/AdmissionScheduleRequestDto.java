package kr.cnsu.shortsapi.admin.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * S08 입시 일정 등록·수정 요청 DTO.
 *
 * <ul>
 *   <li>연결 API: {@code POST /api/v1/admin/schedules}, {@code PUT /api/v1/admin/schedules/{id}}</li>
 *   <li>연결 서비스/DB: {@code AdminScheduleService} → {@code admission_schedules} 테이블</li>
 *   <li>유효성 규칙: {@code baseDate}는 ISO-8601 {@code YYYY-MM-DD} 형식 문자열(2000~2100년 범위는 서비스 계층에서 검증)</li>
 * </ul>
 *
 * @param name     입시 일정 명칭 (예: "수시 1차 원서접수 마감", 최대 120자)
 * @param baseDate 기준일자 문자열 ("YYYY-MM-DD" 형식, D-day 계산 및 자동 생성 규칙의 기준일)
 */
public record AdmissionScheduleRequestDto(
        @NotBlank @Size(max = 120) String name,
        @NotBlank @Size(max = 32) String baseDate
) {}