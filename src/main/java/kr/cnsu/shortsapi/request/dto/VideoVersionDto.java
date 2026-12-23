package kr.cnsu.shortsapi.request.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import java.util.Map;
import kr.cnsu.shortsapi.common.enums.VideoResolution;

/**
 * 생성 완료된 개별 영상 버전(v1, v2, ...) 응답 DTO.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record VideoVersionDto(
        int version,
        String createdAt,
        String videoUrl,
        String thumbnailUrl,
        VideoResolution resolution,
        List<SubtitleCueDto> cues,
        String note,
        VideoVersionPlanSnapshotDto planSnapshot,
        Map<String, Object> motionSpec,
        Map<String, Object> speechQa
) {
    public VideoVersionDto(
            int version, String createdAt, String videoUrl,
            VideoResolution resolution, List<SubtitleCueDto> cues, String note
    ) {
        this(version, createdAt, videoUrl, null, resolution, cues, note, null, null, null);
    }

    public VideoVersionDto(
            int version, String createdAt, String videoUrl, String thumbnailUrl,
            VideoResolution resolution, List<SubtitleCueDto> cues, String note
    ) {
        this(version, createdAt, videoUrl, thumbnailUrl, resolution, cues, note, null, null, null);
    }

    public VideoVersionDto(
            int version, String createdAt, String videoUrl, String thumbnailUrl,
            VideoResolution resolution, List<SubtitleCueDto> cues, String note,
            VideoVersionPlanSnapshotDto planSnapshot
    ) {
        this(version, createdAt, videoUrl, thumbnailUrl, resolution, cues, note, planSnapshot, null, null);
    }

    public VideoVersionDto(
            int version, String createdAt, String videoUrl, String thumbnailUrl,
            VideoResolution resolution, List<SubtitleCueDto> cues, String note,
            VideoVersionPlanSnapshotDto planSnapshot, Map<String, Object> motionSpec
    ) {
        this(version, createdAt, videoUrl, thumbnailUrl, resolution, cues, note, planSnapshot, motionSpec, null);
    }
}
