package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * S03 Step 2 다중 턴 프롬프트 보완 인터뷰의 개별 대화 턴 DTO.
 *
 * <p>{@link ClarifyRequestDto#conversation()} 목록에 누적 전달되어 LLM이 이전 질문과
 * 사용자의 답변 맥락을 유지하면서 후속 질문과 슬롯 추출을 이어갈 수 있게 합니다.
 *
 * @param role    발화 주체 ({@code "assistant"}: AI 코치, {@code "user"}: 사용자, 필수, 최대 16자)
 * @param content 발화 본문 텍스트 (필수, 최대 1,000자)
 */
public record PromptInterviewTurnDto(
        @NotBlank @Size(max = 16) String role,
        @NotBlank @Size(max = 1000) String content
) {}
