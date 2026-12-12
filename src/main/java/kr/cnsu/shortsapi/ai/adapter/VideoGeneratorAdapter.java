package kr.cnsu.shortsapi.ai.adapter;

import java.math.BigDecimal;
import kr.cnsu.shortsapi.common.enums.AspectRatioCode;
import kr.cnsu.shortsapi.common.enums.VideoResolution;

/**
 * STEP 3: 영상 AI(Kling 4.0 / 4.0 Flash 등) 5초 단위 컷 생성·다중 참조(@ref_1 장소 + @ref_2 인물)·립싱크 어댑터 인터페이스.
 * - 비동기 생성 시 반환된 외부 작업 ID(interactionId)는 job_cut_tasks.interaction_id에 영속화됩니다.
 */
public interface VideoGeneratorAdapter {

    CutGenerationResult generateCut(CutGenerationCommand command);

    record CutGenerationCommand(
            Long requestId,
            int version,
            int sceneNo,
            int durationSec,
            VideoResolution resolution,
            AspectRatioCode aspectRatio,
            String visualPromptEn,
            String narrationKo,
            String refPhotoStorageKey,
            String lipsyncMode,
            boolean talkingScene,
            String secondaryRefPhotoStorageKey,
            String refSceneTag,
            String refPhotoDescription
    ) {
        /** 기존 11-인자 호환 생성자 */
        public CutGenerationCommand(
                Long requestId,
                int version,
                int sceneNo,
                int durationSec,
                VideoResolution resolution,
                AspectRatioCode aspectRatio,
                String visualPromptEn,
                String narrationKo,
                String refPhotoStorageKey,
                String lipsyncMode,
                boolean talkingScene
        ) {
            this(requestId, version, sceneNo, durationSec, resolution, aspectRatio,
                    visualPromptEn, narrationKo, refPhotoStorageKey, lipsyncMode, talkingScene,
                    null, null, null);
        }
    }

    record CutGenerationResult(
            String interactionId,
            String clipStorageKey,
            String clipPublicUrl,
            BigDecimal costUsd,
            String providerSummary
    ) {}
}
