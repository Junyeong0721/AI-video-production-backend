package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import java.util.List;

public record BulkDeleteRequestDto(
        @NotEmpty @Size(max = 50) List<Long> ids
) {}