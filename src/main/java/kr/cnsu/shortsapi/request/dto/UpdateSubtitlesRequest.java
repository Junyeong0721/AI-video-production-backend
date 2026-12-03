package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import java.util.List;

public record UpdateSubtitlesRequest(
        @NotEmpty List<@Valid SubtitleCueDto> cues
) {}