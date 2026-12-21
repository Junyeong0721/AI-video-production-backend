package kr.cnsu.shortsapi.request.dto;

/**
 * S03 Step 2 다중 턴 프롬프트 보완 인터뷰의 10개 세부 체크리스트 항목 상태 DTO (v2.13).
 *
 * <p>{@link ClarifyResponseDto#slots()}에 포함되어, 우측 사이드바의 기획 완성도 체크리스트 UI가
 * 항목별 충족 여부와 현재 추출된 값을 실시간으로 표시하는 데 사용됩니다.
 *
 * @param key      슬롯 고유 키 (예: {@code "target_audience"}, {@code "cta"})
 * @param category 항목 분류 ({@code PLAN} | {@code CAST_AUDIO} | {@code VISUAL} | {@code SPEC_SAFETY})
 * @param label    사용자에게 표시할 한국어 항목명
 * @param required 시안 생성 전 반드시 채워져야 하는 필수 항목 여부
 * @param filled   현재 대화·문서로부터 값이 채워졌는지 여부
 * @param value    현재 추출 또는 입력된 슬롯 값 (미입력 시 빈 문자열/null)
 * @param hint     미입력 항목을 어떻게 채우면 좋을지 안내하는 보조 힌트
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
