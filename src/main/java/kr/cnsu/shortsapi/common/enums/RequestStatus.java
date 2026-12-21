package kr.cnsu.shortsapi.common.enums;

/**
 * 영상 제작 요청({@code VideoRequest})의 전체 생명주기 상태 머신 열거형.
 *
 * <p>시스템 내 역할 및 연결 구조:
 * <ul>
 *   <li>DB {@code video_requests.status} 컬럼에 저장되며, 프론트엔드 요청 목록·상세·검수·배포 화면의
 *       배지 색상과 허용 버튼(기획안 생성, 검수, 재생성, 배포 등록, 취소)을 결정하는 중심 상태입니다.</li>
 *   <li>기본 정상 흐름:
 *       {@code DRAFT → PROPOSAL_READY → QUEUED → GENERATING → REVIEW_PENDING → PUBLISH_PENDING → (PUBLISH_SCHEDULED →) PUBLISHED}.</li>
 *   <li>예외/분지 흐름: 검수 반려 시 {@code REJECTED}(재생성 가능), 파이프라인 오류 시 {@code FAILED}(재시도 가능),
 *       사용자/관리자 중단 시 {@code CANCELED}.</li>
 * </ul>
 */
public enum RequestStatus {
    /** 초안 작성 중 (요청 생성 직후, AI 코칭 진행 또는 기획안 생성 전) */
    DRAFT,
    /** AI 기획안 3안(A/B/C) 생성 완료 — 사용자의 시안 선택 대기 */
    PROPOSAL_READY,
    /** 영상 생성 작업 큐 등록 완료 — 워커 실행 대기 중 */
    QUEUED,
    /** AI 파이프라인(대본→TTS→클립→자막→합성) 실행 중 */
    GENERATING,
    /** 영상 생성 완료 — 검수자(REVIEWER/ADMIN)의 최종 검수 대기 */
    REVIEW_PENDING,
    /** 검수 반려 — 반려 사유 확인 후 부분/전체 재생성 또는 수정 필요 */
    REJECTED,
    /** 파이프라인 생성 실패 — 오류 확인 후 재시도 필요 */
    FAILED,
    /** 검수 승인 완료 — 관리자의 배포(즉시/예약) 등록 대기 */
    PUBLISH_PENDING,
    /** 예약 배포 등록 완료 — 지정된 예약 시각 도래 대기 중 */
    PUBLISH_SCHEDULED,
    /** 최종 배포 완료 — 공개 뷰어 또는 대상 채널에 게시된 상태 */
    PUBLISHED,
    /** 요청 취소 — 더 이상 진행되지 않는 종료 상태 */
    CANCELED
}