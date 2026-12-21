package kr.cnsu.shortsapi.request.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import kr.cnsu.shortsapi.common.enums.VideoResolution;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record VideoVersionDto(
        int version,
        String createdAt,
        String videoUrl,
        String thumbnailUrl,
        VideoResolution resolution,
        List<SubtitleCueDto> cues,
        String note,
        VideoVersionPlanSnapshotDto planSnapshot
) {
    public VideoVersionDto(
            int version,
            String createdAt,
            String videoUrl,
            VideoResolution resolution,
            List<SubtitleCueDto> cues,
            String note
    ) {
        this(version, createdAt, videoUrl, null, resolution, cues, note, null);
    }

    public VideoVersionDto(
            int version,
            String createdAt,
            String videoUrl,
            String thumbnailUrl,
            VideoResolution resolution,
            List<SubtitleCueDto> cues,
            String note
    ) {
        this(version, createdAt, videoUrl, thumbnailUrl, resolution, cues, note, null);
    }
}