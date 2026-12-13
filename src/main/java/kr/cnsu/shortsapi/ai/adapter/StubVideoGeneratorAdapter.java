package kr.cnsu.shortsapi.ai.adapter;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.UUID;
import kr.cnsu.shortsapi.ai.config.AiPipelineProperties;
import kr.cnsu.shortsapi.common.enums.VideoResolution;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 기본 로컬 Kling 영상 컷 생성 어댑터 (app.ai.mode=stub).
 * - app.ai.mode=live 설정 시 {@link LiveVideoGeneratorAdapter}로 자동 전환됩니다.
 */
@Component("stubVideoGeneratorAdapter")
@ConditionalOnProperty(prefix = "app.ai", name = "mode", havingValue = "stub", matchIfMissing = true)
public class StubVideoGeneratorAdapter implements VideoGeneratorAdapter {

    private final AiPipelineProperties aiProperties;

    @Autowired
    public StubVideoGeneratorAdapter(AiPipelineProperties aiProperties) {
        this.aiProperties = aiProperties;
    }

    public StubVideoGeneratorAdapter() {
        this(new AiPipelineProperties());
    }

    @Override
    public CutGenerationResult generateCut(CutGenerationCommand command) {
        BigDecimal ratePerSec = aiProperties.getKling().ratePerSecUsd(command.resolution());
        BigDecimal cost = ratePerSec.multiply(BigDecimal.valueOf(command.durationSec()))
                .setScale(4, RoundingMode.HALF_UP);
        String model = aiProperties.getKling().resolveEffectiveModel(command.resolution());
        String token = UUID.randomUUID().toString().replace("-", "");
        String interactionId = "stub-kling-" + command.requestId() + "-v" + command.version()
                + "-c" + command.sceneNo() + "-" + token.substring(0, 8);
        String clipKey = "videos/" + token + ".mp4";
        return new CutGenerationResult(
                interactionId,
                clipKey,
                "/api/v1/files/" + clipKey,
                cost,
                "stub-kling (" + model + ", " + command.resolution().getCode() + ", " + command.aspectRatio().getCode()
                        + ", lipsync=" + command.lipsyncMode() + ")"
        );
    }

    @Override
    public CutGenerationResult generateContinuous(ContinuousGenerationCommand command, CutTaskTracker tracker) {
        CutTaskTracker safeTracker = tracker == null ? CutTaskTracker.NONE : tracker;
        BigDecimal ratePerSec = aiProperties.getKling().ratePerSecUsd(command.resolution());
        BigDecimal cost = ratePerSec.multiply(BigDecimal.valueOf(command.totalDurationSec()))
                .setScale(4, RoundingMode.HALF_UP);
        String model = aiProperties.getKling().resolveEffectiveModel(command.resolution());
        String token = UUID.randomUUID().toString().replace("-", "");
        String resumable = safeTracker.resumableTaskId();
        String interactionId = (resumable != null && !resumable.isBlank())
                ? resumable.trim()
                : "stub-kling-cont-" + command.requestId() + "-v" + command.version()
                        + "-s" + command.segmentIndex() + "-" + token.substring(0, 8);
        if (resumable == null || resumable.isBlank()) {
            safeTracker.onTaskSubmitted(interactionId);
        }
        String clipKey = "videos/" + token + ".mp4";
        return new CutGenerationResult(
                interactionId,
                clipKey,
                "/api/v1/files/" + clipKey,
                cost,
                "stub-kling-continuous (" + model + ", " + command.totalDurationSec() + "s, "
                        + (command.scenes() == null ? 0 : command.scenes().size()) + "beats, "
                        + command.resolution().getCode() + ", " + command.aspectRatio().getCode()
                        + ", lipsync=" + command.lipsyncMode() + ")"
        );
    }
}
