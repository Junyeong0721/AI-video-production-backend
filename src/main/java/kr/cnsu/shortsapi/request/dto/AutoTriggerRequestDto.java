package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * 입시 일정 연동 자동 영상 생성 트리거 등록·수정 요청 DTO.
 *
 * <p>관리자 화면(S08)의 {@code POST /api/v1/triggers}, {@code PUT /api/v1/triggers/{id}}에서 사용되며,
 * 지정한 입시 일정({@code scheduleId})의 D-{@code offsetDays} 시점에 AI 숏폼 초안을 자동 기안하는 규칙을 정의합니다.
 *
 * @param name        트리거 규칙 표시명 (필수, 최대 120자, 예: "수시 1차 원서접수 D-7 홍보")
 * @param scheduleId  연동할 입시 일정({@code admission_schedules}) PK (필수)
 * @param offsetDays  기준 일정 며칠 전에 실행할지 나타내는 오프셋 일수 (0~90일)
 * @param durationSec 자동 생성할 쇼츠 목표 길이(초 단위, 필수)
 * @param ttsVoice    자동 생성 시 기본 적용할 TTS 성우 코드 (필수, 최대 50자)
 * @param active      규칙 즉시 활성화 여부
 */
public record AutoTriggerRequestDto(
        @NotBlank @Size(max = 120) String name,
        @NotNull Long scheduleId,
        @Min(0) @Max(90) int offsetDays,
        @NotNull Integer durationSec,
        @NotBlank @Size(max = 50) String ttsVoice,
        boolean active
) {}