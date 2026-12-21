package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import kr.cnsu.shortsapi.common.enums.RegenTarget;
import kr.cnsu.shortsapi.common.enums.VideoResolution;

/**
 * S06 검수실 5초 구간별 부분 재생성 및 1차→2차 텍스트 지시 기반 연속 수정 요청 DTO ({@code POST /api/v1/requests/{id}/regenerate}, v2.18).
 *
 * <p><b>동작 모드:</b>
 * <ul>
 *   <li><b>특정 컷 부분 재생성:</b> {@code sceneNos}에 재생성할 컷 번호를 지정(선택적으로 {@code cutPrompts}에
 *       컷별 수정 프롬프트 포함)하면 해당 구간 클립만 새로 렌더링해 나머지 구간과 재합성합니다.</li>
 *   <li><b>1차→2차 텍스트 지시 연속 수정:</b> {@code revisionPrompt}를 지정하고 {@code sceneNos}를 비워 두면,
 *       직전 1차 영상의 주인공 외형({@code @ref_char})을 고정({@code keepProtagonist})한 채
 *       로컬 LLM이 시나리오·연출을 수정 지시에 맞게 고쳐 차기 버전(v2 등) 연속 멀티샷을 생성합니다.</li>
 * </ul>
 *
 * @param target          재생성 대상 범위 ({@link RegenTarget}: 특정 컷, 대본/음성, 전체 등, 필수)
 * @param sceneNos        부분 재생성할 컷 번호 목록 (최대 12개, 전체 연속 수정 시 비움)
 * @param resolution      차기 버전 렌더링 해상도 ({@link VideoResolution}, null이면 기존 해상도 유지)
 * @param comment         검수자/요청자가 남기는 버전 수정 사유 메모 (최대 2,000자)
 * @param cutPrompts      컷 번호별 개별 영상 수정 프롬프트 맵 ({@code sceneNo -> prompt}, 최대 12건)
 * @param revisionPrompt  1차→2차 연속 수정을 위한 자연어 전체 수정 지시문 (최대 2,000자)
 * @param keepProtagonist 직전 버전 주인공 외형({@code @ref_char}) 일관성 유지 여부
 */
public record PartialRegenRequestDto(
        @NotNull RegenTarget target,
        @Size(max = 12) List<@NotNull Integer> sceneNos,
        VideoResolution resolution,
        @Size(max = 2000) String comment,
        @Size(max = 12) Map<Integer, @Size(max = 1000) String> cutPrompts,
        @Size(max = 2000) String revisionPrompt,
        Boolean keepProtagonist
) {
    /** 하위 호환용 4-인자 생성자 (개별 컷 프롬프트·연속 수정 프롬프트 미사용) */
    public PartialRegenRequestDto(
            RegenTarget target,
            List<Integer> sceneNos,
            VideoResolution resolution,
            String comment
    ) {
        this(target, sceneNos, resolution, comment, null, null, null);
    }

    /** 하위 호환용 5-인자 생성자 (컷별 프롬프트 지정, 연속 수정 미사용) */
    public PartialRegenRequestDto(
            RegenTarget target,
            List<Integer> sceneNos,
            VideoResolution resolution,
            String comment,
            Map<Integer, String> cutPrompts
    ) {
        this(target, sceneNos, resolution, comment, cutPrompts, null, null);
    }
}