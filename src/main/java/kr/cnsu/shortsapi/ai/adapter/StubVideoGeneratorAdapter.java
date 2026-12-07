package kr.cnsu.shortsapi.ai.adapter;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.UUID;
import kr.cnsu.shortsapi.common.enums.VideoResolution;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 기본 로컬 Kling 영상 컷 생성 어댑터 (app.ai.mode=stub).
 * - app.ai.mode=live 설정 시 {@link LiveVideoGeneratorAdapter}로 자동 전환됩니다.
 */
@Component("stubVideoGeneratorAdapter")
@ConditionalOnProperty(prefix = "app.ai", name = "mode", havingValue = "stub", matchIfMissing = true)
public class StubVideoGeneratorAdapter implements VideoGeneratorAdapter {

    @Override
    public CutGenerationResult generateCut(CutGenerationCommand command) {
        BigDecimal ratePerSec = command.resolution() == VideoResolution.P1080
                ? new BigDecimal("0.118")
                : new BigDecimal("0.084");
        BigDecimal cost = ratePerSec.multiply(BigDecimal.valueOf(command.durationSec()))
                .setScale(4, RoundingMode.HALF_UP);
        String token = UUID.randomUUID().toString().replace("-", "");
        String interactionId = "stub-kling-" + command.requestId() + "-v" + command.version()
                + "-c" + command.sceneNo() + "-" + token.substring(0, 8);
        String clipKey = "videos/" + token + ".mp4";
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
