package kr.cnsu.shortsapi.ai.adapter;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.UUID;
import kr.cnsu.shortsapi.common.enums.VideoResolution;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.stereotype.Component;

/**
 * 기본 로컬 Kling 영상 컷 생성 어댑터 (app.ai.mode=stub).
 * - Kling 공식 API / fal.ai 실연동 구현체가 등록되면 자동 대체됩니다.
 */
@Component
@ConditionalOnMissingBean(name = "liveVideoGeneratorAdapter")
public class StubVideoGeneratorAdapter implements VideoGeneratorAdapter {

    @Override
    public CutGenerationResult generateCut(CutGenerationCommand command) {
        BigDecimal ratePerSec = command.resolution() == VideoResolution.P1080
                ? new BigDecimal("0.118")
                : new BigDecimal("0.084");
        BigDecimal cost = ratePerSec.multiply(BigDecimal.valueOf(command.durationSec()))
                .setScale(4, RoundingMode.HALF_UP);
        String interactionId = "stub-kling-" + command.requestId() + "-v" + command.version()
                + "-c" + command.sceneNo() + "-" + UUID.randomUUID().toString().substring(0, 8);
        String clipKey = "videos/req-" + command.requestId() + "-v" + command.version()
                + "-cut" + command.sceneNo() + ".mp4";
        return new CutGenerationResult(
                interactionId,
                clipKey,
                "/api/v1/files/" + clipKey,
                cost,
                "stub-kling (" + command.resolution().getCode() + ", " + command.aspectRatio().getCode()
                        + ", lipsync=" + command.lipsyncMode() + ")"
        );
    }
}
