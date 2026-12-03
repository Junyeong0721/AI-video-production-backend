package kr.cnsu.shortsapi.request.dto;

import java.util.List;
import kr.cnsu.shortsapi.common.enums.VideoResolution;

public record VideoVersionDto(
        int version,
        String createdAt,
        String videoUrl,
        VideoResolution resolution,
        List<SubtitleCueDto> cues,
        String note
) {}