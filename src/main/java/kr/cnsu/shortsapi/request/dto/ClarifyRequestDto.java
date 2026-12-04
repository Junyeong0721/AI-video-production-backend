package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.util.List;

public record ClarifyRequestDto(
        @NotBlank String title,
        @NotBlank String dept,
        String purpose,
        @NotNull Integer durationSec,
        List<String> documentIds
) {}