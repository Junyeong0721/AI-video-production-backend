package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.constraints.NotNull;

/**
 * 입시 일정 연동 자동 생성 트리거의 활성/비활성 상태 전환 요청 DTO
 * ({@code PATCH /api/v1/triggers/{id}/toggle}).
 *
 * <p>관리자 화면(S08)의 자동 트리거 목록 스위치 토글 시 호출됩니다.
 *
 * @param active 변경할 활성화 여부 ({@code true}: 활성, {@code false}: 일시 중지, 필수)
 */
public record ToggleTriggerRequestDto(@NotNull Boolean active) {}
