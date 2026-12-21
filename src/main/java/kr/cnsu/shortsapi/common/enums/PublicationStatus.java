package kr.cnsu.shortsapi.common.enums;

/**
 * 영상 배포({@code Publication}) 레코드의 생명주기 상태 열거형.
 *
 * <p>시스템 내 역할 및 연결 구조:
 * <ul>
 *   <li>DB {@code publications.status} 컬럼에 저장되며, 배포 관리 화면과 공개 뷰어 필터링 기준이 됩니다.</li>
 *   <li>전이 흐름: {@code SCHEDULED → PUBLISHED} (예약 시각 도래 또는 즉시 전환),
 *       {@code SCHEDULED/PUBLISHED → CANCELED} (관리자 취소/공개 내리기),
 *       외부 연동 실패 시 {@code FAILED}.</li>
 * </ul>
 */
public enum PublicationStatus {
    /** 예약 대기: 지정된 {@code scheduledAt} 시각까지 공개 대기 중인 상태 */
    SCHEDULED,
    /** 배포 완료(공개 중): 홈페이지 공개 뷰어 또는 대상 채널에 게시된 상태 */
    PUBLISHED,
    /** 배포 실패: 외부 채널 업로드 또는 처리 중 오류로 게시되지 못한 상태 */
    FAILED,
    /** 배포 취소/내림: 관리자가 예약을 취소하거나 이미 공개된 영상을 비공개로 전환한 상태 */
    CANCELED
}