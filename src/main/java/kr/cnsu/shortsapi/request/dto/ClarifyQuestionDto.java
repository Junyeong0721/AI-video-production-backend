package kr.cnsu.shortsapi.request.dto;

import java.util.List;
import kr.cnsu.shortsapi.common.enums.ClarifyMode;

public record ClarifyQuestionDto(
        String id,
        String question,
        ClarifyMode mode,
        int maxSelect,
        String hint,
        List<String> chips
) {}