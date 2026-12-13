package kr.cnsu.shortsapi.ai.adapter;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import kr.cnsu.shortsapi.common.enums.AspectRatioCode;
import kr.cnsu.shortsapi.common.enums.VideoResolution;
import kr.cnsu.shortsapi.request.dto.ProposalSceneDto;

/**
 * STEP 3: 영상 AI(Kling 4.0 / 4.0 Flash 등) 컷 생성 및 15~30초 연속 멀티샷 생성·다중 참조(@ref_1..@ref_N)·립싱크 어댑터 인터페이스.
 * - 비동기 생성 시 반환된 외부 작업 ID(interactionId)는 job_cut_tasks.interaction_id 및 pipeline_jobs.source_task_id에 영속화됩니다.
 */
public interface VideoGeneratorAdapter {

    CutGenerationResult generateCut(CutGenerationCommand command);

    /**
     * 작업 ID 추적기와 함께 컷을 생성합니다.
     * - 외부 작업을 제출한 직후 {@link CutTaskTracker#onTaskSubmitted(String)}로 작업 ID를 알려 DB에 먼저 기록하게 합니다.
     * - {@link CutTaskTracker#resumableTaskId()}가 있으면 새로 제출하지 않고 그 작업의 결과를 이어받습니다.
     *   (대기 시간 초과·네트워크 오류 후 재시도할 때 같은 컷이 두 번 과금되는 것을 막습니다.)
     * 외부 작업 ID가 없는 어댑터(stub 등)는 추적기를 무시하고 기존 방식으로 동작합니다.
     */
    default CutGenerationResult generateCut(CutGenerationCommand command, CutTaskTracker tracker) {
        return generateCut(command);
    }

    /**
     * Kling 4.0 / 4.0 Flash 연속 멀티샷(10~30초 단일 패스) 생성 (v2.17 — 5초마다 끊기는 현상 해소).
     * - 여러 5초 비트를 시간대별([0-5s], [5-10s], ...) 인라인 타임라인과 다중 참조 이미지(@ref_1..@ref_N)로 묶어
     *   한 번의 연속 영상으로 생성합니다.
     */
    default CutGenerationResult generateContinuous(ContinuousGenerationCommand command, CutTaskTracker tracker) {
        ProposalSceneDto first = (command.scenes() != null && !command.scenes().isEmpty())
                ? command.scenes().get(0)
                : null;
        String combinedPrompt = command.scenes() == null ? "" : command.scenes().stream()
                .map(s -> s.visualPromptEn() == null ? "" : s.visualPromptEn().trim())
                .filter(s -> !s.isBlank())
                .reduce((a, b) -> a + " " + b)
                .orElse("");
        String combinedNarration = command.scenes() == null ? "" : command.scenes().stream()
                .map(s -> s.narrationKo() == null ? "" : s.narrationKo().trim())
                .filter(s -> !s.isBlank())
                .reduce((a, b) -> a + " " + b)
                .orElse("");
        String primaryKey = (command.refImages() != null && !command.refImages().isEmpty())
                ? command.refImages().get(0).storageKey()
                : null;
        return generateCut(new CutGenerationCommand(
                command.requestId(),
                command.version(),
                first == null ? 1 : first.sceneNo(),
                command.totalDurationSec(),
                command.resolution(),
                command.aspectRatio(),
                combinedPrompt,
                combinedNarration,
                primaryKey,
                command.lipsyncMode(),
                command.anyTalkingScene()
        ), tracker);
    }

    /** 연속 멀티샷 참조 이미지 항목 (@ref_1 .. @ref_10) */
    record MultiShotRefImage(
            String refId,
            String storageKey,
            String sceneTag,
            String description
    ) {}

    /** Kling 4.0 연속 멀티샷 생성 명령 (15~30초 단일/분할 연속 패스) */
    record ContinuousGenerationCommand(
            Long requestId,
            int version,
            int segmentIndex,
            int totalDurationSec,
            VideoResolution resolution,
            AspectRatioCode aspectRatio,
            List<ProposalSceneDto> scenes,
            List<MultiShotRefImage> refImages,
            Map<Integer, String> sceneRefIdMap,
            String characterRefId,
            String lipsyncMode,
            boolean anyTalkingScene,
            boolean storyScenarioMode
    ) {}

    /** 컷별 외부 작업 ID 기록·재개 추적기 */
    interface CutTaskTracker {
        CutTaskTracker NONE = new CutTaskTracker() { };

        /** 이전 시도에서 이미 제출해 둔, 이어받을 수 있는 외부 작업 ID (없으면 null) */
        default String resumableTaskId() {
            return null;
        }

        /** 외부 작업을 새로 제출한 직후 호출됩니다. */
        default void onTaskSubmitted(String taskId) {
        }

        /** 장기 외부 폴링 중 잡 하트비트(updated_at) 갱신을 위해 주기적으로 호출됩니다 (QA13 P2-14). */
        default void onPollHeartbeat() {
        }
    }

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
