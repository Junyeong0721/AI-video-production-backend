package kr.cnsu.shortsapi.request.dto;

import java.util.List;

/**
 * S03 Step 2 다중 턴 프롬프트 보완 인터뷰 응답 DTO (v2.13).
 * - 기존 필드(extractedSummary, extractedFacts, questions)를 그대로 유지하며
 *   10개 세부 항목 상태(slots), 완성도(completionScore), 준비 완료 여부(readyForGeneration),
 *   코치 메시지(assistantMessage), 실시간 완성 프롬프트(refinedPromptPreview)를 추가합니다.
 */
public record ClarifyResponseDto(
        String extractedSummary,
        List<String> extractedFacts,
        List<ClarifyQuestionDto> questions,
        int turn,
        int maxTurns,
        int completionScore,
        boolean readyForGeneration,
        String assistantMessage,
        List<PromptSlotStatusDto> slots,
        String refinedPromptPreview
) {
    /** 기존 3-인자 호환 생성자 */
    public ClarifyResponseDto(
            String extractedSummary,
            List<String> extractedFacts,
            List<ClarifyQuestionDto> questions
    ) {
        this(extractedSummary, extractedFacts, questions, 1, 5, 40, false, extractedSummary, List.of(), "");
    }
}
