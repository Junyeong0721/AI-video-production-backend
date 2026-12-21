package kr.cnsu.shortsapi.request.dto;

import java.util.List;

/**
 * S03 Step 2 다중 턴 프롬프트 보완 인터뷰 응답 DTO ({@code POST /api/v1/requests/{id}/clarify}, v2.13).
 *
 * <p>초기 3필드({@code extractedSummary}, {@code extractedFacts}, {@code questions})와의 하위 호환을 유지하면서,
 * 다중 턴 코칭 UI에 필요한 10개 기획 체크리스트 상태({@code slots}), 완성도 점수({@code completionScore}),
 * 시안 생성 준비 완료 플래그({@code readyForGeneration}), 코치 답변({@code assistantMessage}),
 * 실시간 완성 프롬프트 미리보기({@code refinedPromptPreview})를 함께 반환합니다.
 *
 * @param extractedSummary     첨부 문서·입력 내용의 핵심 요약 문장
 * @param extractedFacts       문서에서 추출해 체크칩으로 제시할 핵심 팩트 목록
 * @param questions            현재 턴에서 사용자에게 제시할 추가 질문 목록
 * @param turn                 현재 진행된 인터뷰 턴 번호 (1부터 시작)
 * @param maxTurns             허용되는 최대 인터뷰 턴 수 (기본 5턴)
 * @param completionScore      기획 완성도 점수 (0~100)
 * @param readyForGeneration   필수 슬롯 충족 여부 ({@code true}면 바로 Step 3 시안 생성 가능)
 * @param assistantMessage     채팅 UI에 표시할 AI 코치의 안내/피드백 메시지
 * @param slots                10개 세부 기획 항목의 충족 상태 목록
 * @param refinedPromptPreview 누적 답변을 반영해 실시간 조립된 완성 프롬프트 미리보기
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
