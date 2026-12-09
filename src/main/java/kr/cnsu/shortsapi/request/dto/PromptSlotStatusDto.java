package kr.cnsu.shortsapi.request.dto;

/**
 * S03 다중 턴 프롬프트 보완 인터뷰의 10개 세부 체크리스트 항목 상태 (v2.13).
 * category: PLAN | CAST_AUDIO | VISUAL | SPEC_SAFETY
 */
public record PromptSlotStatusDto(
        String key,
        String category,
        String label,
        boolean required,
        boolean filled,
        String value,
        String hint
) {}
