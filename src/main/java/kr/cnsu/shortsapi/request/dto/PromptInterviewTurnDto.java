package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * S03 다중 턴 프롬프트 보완 인터뷰 대화 턴 (role: "assistant" | "user").
 */
public record PromptInterviewTurnDto(
        @NotBlank @Size(max = 16) String role,
        @NotBlank @Size(max = 1000) String content
) {}
