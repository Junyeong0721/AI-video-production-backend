package kr.cnsu.shortsapi.request.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

/**
 * V8 video_versions.plan_snapshot_json과 1:1 대응하는 버전별 시나리오 스냅샷 DTO (v2.31).
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record VideoVersionPlanSnapshotDto(
        String title,
        String dept,
        String purpose,
        Integer durationSec,
        String scriptMode,
        String scriptText,
        String proposalId,
        String proposalCode,
        String proposalName,
        String tone,
        List<SceneSnapshot> scenes
) {
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SceneSnapshot(
            int sceneNo,
            Integer durationSec,
            String timeRangeLabel,
            String label,
            String narrationKo,
            String visualPromptEn,
            String photoId,
            String bg
    ) {}
}
