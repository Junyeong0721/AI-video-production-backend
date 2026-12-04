package kr.cnsu.shortsapi.request.dto;

import java.util.List;

public record ClarifyResponseDto(
        String extractedSummary,
        List<String> extractedFacts,
        List<ClarifyQuestionDto> questions
) {}