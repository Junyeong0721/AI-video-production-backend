package kr.cnsu.shortsapi.request.dto;

import java.math.BigDecimal;
import kr.cnsu.shortsapi.common.enums.PipelineStep;
import kr.cnsu.shortsapi.common.enums.StepStatus;

public record StepStateDto(
        PipelineStep step,
        StepStatus status,
        int attempts,
        BigDecimal costUsd,
        Integer durationSec,
        String log,
        String previewText,
        String audioPreviewUrl,
        String error
) {}