package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;

public record RequestDocumentDto(
        @Size(max = 64) String id,
        @Size(max = 255) String name,
        @Size(max = 32) String sizeLabel,
        @Size(max = 30) List<@NotBlank @Size(max = 300) String> facts
) {}