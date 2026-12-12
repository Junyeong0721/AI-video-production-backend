package kr.cnsu.shortsapi.admin.dto;

import java.util.List;

/**
 * S08 Kling 리소스 패키지 잔여 유닛 응답.
 * - state: OK(조회 성공) | NOT_CONFIGURED(KLING_API_KEY 없음) | ERROR(조회 실패)
 * - remainingUnits/totalUnits: 사용 중(online) 패키지 합계
 * - Kling 공식 안내상 remaining_quantity는 최대 12시간 늦게 반영될 수 있습니다.
 */
public record KlingQuotaResponseDto(
        String state,
        double remainingUnits,
        double totalUnits,
        List<Pack> packs,
        String checkedAtKst,
        String message
) {
    public record Pack(
            String name,
            String tier,
            String applicableModels,
            double totalQuantity,
            double remainingQuantity,
            String status,
            String expiresAtKst
    ) {}
}
