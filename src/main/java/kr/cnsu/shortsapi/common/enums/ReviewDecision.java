package kr.cnsu.shortsapi.common.enums;

/**
 * 검수자가 생성된 영상에 대해 내리는 검수 판정 결과 열거형.
 *
 * <p>시스템 내 역할 및 연결 구조:
 * <ul>
 *   <li>{@code POST /api/v1/requests/{id}/reviews} API 요청 및 DB {@code reviews.decision} 컬럼에 사용됩니다.</li>
 *   <li>판정 결과에 따라 {@link RequestStatus}가 {@code PUBLISH_PENDING}(승인), {@code REJECTED}(반려),
 *       또는 부분 재생성 큐({@code QUEUED})로 전이됩니다.</li>
 * </ul>
 */
public enum ReviewDecision {
    /** 검수 승인: 영상 품질 통과 → 배포 대기({@code PUBLISH_PENDING}) 상태로 전환 */
    APPROVED,
    /** 검수 반려: 반려 사유 코드·코멘트와 함께 반려({@code REJECTED}) 상태로 전환 */
    REJECTED,
    /** 부분 재생성 요청: 특정 단계({@link RegenTarget})만 다시 생성하도록 재작업 지시 */
    PARTIAL_REGEN
}