package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import java.util.List;

public record UpdateSubtitlesRequestDto(
        @NotEmpty @Size(max = 30) List<@Valid SubtitleCueDto> cues
) {}