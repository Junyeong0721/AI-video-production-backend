package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.constraints.NotEmpty;
import java.util.List;

public record BulkDeleteRequestDto(
        @NotEmpty List<Long> ids
) {}