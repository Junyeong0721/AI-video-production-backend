package kr.cnsu.shortsapi.ai.adapter;

import java.math.BigDecimal;
import kr.cnsu.shortsapi.common.enums.AspectRatioCode;
import kr.cnsu.shortsapi.common.enums.VideoResolution;

/**
 * STEP 3: 영상 AI(Kling 4.0 / 3.0 등) 5초 단위 컷 생성·립싱크 어댑터 인터페이스.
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
            boolean talkingScene
    ) {}

    record CutGenerationResult(
            String interactionId,
            String clipStorageKey,
            String clipPublicUrl,
            BigDecimal costUsd,
            String providerSummary
    ) {}
}
