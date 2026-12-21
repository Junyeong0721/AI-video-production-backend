package kr.cnsu.shortsapi.admin.dto;

import java.util.List;

/**
 * S08 시스템 상태 화면의 Kling 리소스 패키지 잔여 유닛 조회 응답 DTO.
 *
 * <ul>
 *   <li>연결 화면/API: S08 시스템 진단 Kling 쿼터 위젯 → {@code GET /api/v1/admin/system-status/kling-quota}</li>
 *   <li>연결 서비스: {@code AdminSystemStatusController} → {@code KlingAccountService}(5분 메모리 캐시 적용)</li>
 *   <li>운영 주의사항: Kling 공식 API 정책상 {@code remaining_quantity}는 실제 사용 시점보다 최대 12시간 지연 반영될 수 있으므로
 *       {@code checkedAtKst}와 안내 문구({@code message})를 함께 화면에 표시합니다.</li>
 * </ul>
 *
 * @param state          조회 상태 코드 — {@code OK}(성공) | {@code NOT_CONFIGURED}(API 키 미설정) | {@code ERROR}(외부 API 오류)
 * @param remainingUnits 현재 사용 중({@code online}) 패키지의 잔여 유닛 합계
 * @param totalUnits     현재 사용 중({@code online}) 패키지의 총 할당 유닛 합계
 * @param packs          보유 중인 개별 리소스 패키지 상세 목록
 * @param checkedAtKst   Kling API를 실제로 조회한 시각(KST 문자열, 캐시 적중 시 마지막 갱신 시각)
 * @param message        오류 사유 또는 지연 반영 안내 메시지
 */
public record KlingQuotaResponseDto(
        String state,
        double remainingUnits,
        double totalUnits,
        List<Pack> packs,
        String checkedAtKst,
        String message
) {
    /**
     * Kling 계정에 등록된 개별 리소스 패키지 정보.
     *
     * @param name              패키지 이름 (예: Trial-Video-Flagship-637Units)
     * @param tier              패키지 등급/유형
     * @param applicableModels  사용 가능한 모델 범위 안내 문자열
     * @param totalQuantity     패키지 총 유닛 수량
     * @param remainingQuantity 패키지 잔여 유닛 수량
     * @param status            패키지 상태 (예: {@code online}, {@code expired})
     * @param expiresAtKst      패키지 만료 일시(KST 문자열)
     */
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
