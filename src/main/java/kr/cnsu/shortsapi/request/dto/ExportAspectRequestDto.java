package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.constraints.NotNull;
import kr.cnsu.shortsapi.common.enums.AspectRatioCode;

/**
 * S06 검수실 $0 1클릭 멀티포맷 마스터 변환({@code 16:9 ↔ 9:16}) 요청 DTO (v5.0).
 *
 * <p>Kling API를 재결제하지 않고 저장된 클린 마스터({@code *-raw.mp4}) 및
 * RVM 인물 매트({@code *-matte.mp4})를 인물 중심 스마트 크롭(16:9→9:16) 또는
 * 시네마 블러 배경 합성(9:16→16:9)한 뒤 대상 화면비의 Remotion 안전영역 타이포·엔딩카드·ASS 자막을
 * 약 15~25초 만에 무료($0) 새 버전({@code currentVersion + 1})으로 생성합니다.</p>
 */
public record ExportAspectRequestDto(
        @NotNull(message = "변환할 대상 화면비(16:9 또는 9:16)를 선택해 주세요.")
        AspectRatioCode targetAspectRatio,
        Boolean upscaleTo1080p
) {
    public ExportAspectRequestDto(AspectRatioCode targetAspectRatio) {
        this(targetAspectRatio, true);
    }
}
