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
 * 기본 로컬 Kling 영상 생성 어댑터 ({@code app.ai.mode=stub} 또는 설정 누락 시 활성화).
 *
 * <p>외부 Kling API 호출과 실과금 없이 로컬 개발·QA·통합 테스트에서 STEP 3 영상 생성 흐름을
 * 결정적으로 검증하기 위한 스텁 구현체입니다.
 * <ul>
 *   <li>프로덕션 전환: {@code app.ai.mode=live} 설정 시 {@link LiveVideoGeneratorAdapter}로 자동 교체됩니다.</li>
 *   <li>비용·모델 정합성: {@link AiPipelineProperties}의 Kling 단가표와 해상도별 모델 승격 규칙을
 *       live 어댑터와 동일하게 사용해 예상 비용(USD) 정산 로직을 그대로 검증할 수 있습니다.</li>
 *   <li>이중 과금 방지 계약 검증: {@link #generateContinuous}에서도 {@link CutTaskTracker}의
 *       {@code resumableTaskId()}·{@code onTaskSubmitted()} 계약을 live와 동일하게 준수합니다.</li>
 * </ul>
 */
@Component("stubVideoGeneratorAdapter")
@ConditionalOnProperty(prefix = "app.ai", name = "mode", havingValue = "stub", matchIfMissing = true)
public class StubVideoGeneratorAdapter implements VideoGeneratorAdapter {

    private final AiPipelineProperties aiProperties;

    /** 스프링 컨텍스트 주입용 생성자 (설정된 Kling 단가·모델 정책 사용). */
    @Autowired
    public StubVideoGeneratorAdapter(AiPipelineProperties aiProperties) {
        this.aiProperties = aiProperties;
    }

    /** 스프링 컨텍스트 없이 단위 테스트에서 직접 인스턴스화할 때 사용하는 기본 생성자. */
    public StubVideoGeneratorAdapter() {
        this(new AiPipelineProperties());
    }

    /**
     * 단일 컷 생성을 로컬에서 시뮬레이션합니다.
     * 실제 외부 요청이나 MP4 다운로드 없이 해상도·초당 단가 기준 예상 비용과 가상 작업 ID·파일 키를 반환합니다.
     */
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

    /**
     * Kling 4.0 연속 멀티샷(10~30초 단일 패스) 생성을 로컬에서 시뮬레이션합니다.
     * 이전 시도의 {@code resumableTaskId}가 있으면 새 ID를 만들지 않고 그대로 재사용하며,
     * 최초 제출일 때만 {@code tracker.onTaskSubmitted()}를 호출해 live 어댑터의 재개 흐름과 동일한 계약을 유지합니다.
     */
    @Override
    public CutGenerationResult generateContinuous(ContinuousGenerationCommand command, CutTaskTracker tracker) {
        CutTaskTracker safeTracker = tracker == null ? CutTaskTracker.NONE : tracker;
        BigDecimal ratePerSec = aiProperties.getKling().ratePerSecUsd(command.resolution());
        BigDecimal cost = ratePerSec.multiply(BigDecimal.valueOf(command.totalDurationSec()))
                .setScale(4, RoundingMode.HALF_UP);
        String model = aiProperties.getKling().resolveEffectiveModel(command.resolution());
        String token = UUID.randomUUID().toString().replace("-", "");
        // 재시도 시 기존 작업 ID를 이어받는 흐름을 스텁 모드에서도 동일하게 검증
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
