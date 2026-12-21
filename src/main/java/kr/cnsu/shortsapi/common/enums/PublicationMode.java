package kr.cnsu.shortsapi.common.enums;

/**
 * 영상 배포 방식(즉시 공개 vs 예약 공개) 열거형.
 *
 * <p>시스템 내 역할 및 연결 구조:
 * <ul>
 *   <li>관리자가 배포 등록 모달({@code POST /api/v1/publications})에서 선택하며
 *       {@link kr.cnsu.shortsapi.publication.service.PublicationService#create}의 상태 분기에 사용됩니다.</li>
 *   <li>{@link #SCHEDULED} 선택 시 예약 시각({@code scheduledAt})이 필수이며,
 *       도래 시 {@link kr.cnsu.shortsapi.publication.scheduler.PublicationScheduler}가 자동으로 공개 처리합니다.</li>
 * </ul>
 */
public enum PublicationMode {
    /** 즉시 배포: 등록과 동시에 상태를 {@code PUBLISHED}로 전환하고 공개 시각을 기록 */
    IMMEDIATE,
    /** 예약 배포: 미래 시각({@code scheduledAt})까지 {@code SCHEDULED} 상태로 대기 후 스케줄러가 자동 공개 */
    SCHEDULED
}