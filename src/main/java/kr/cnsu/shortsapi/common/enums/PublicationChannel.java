package kr.cnsu.shortsapi.common.enums;

/**
 * 검수 승인된 영상을 게시할 배포 채널 열거형.
 *
 * <p>시스템 내 역할 및 연결 구조:
 * <ul>
 *   <li>{@code publications.channel} 컬럼 및 {@link kr.cnsu.shortsapi.publication.dto.CreatePublicationRequestDto}에서 사용됩니다.</li>
 *   <li>{@link #HOMEPAGE} 채널로 배포된 영상은 비로그인 공개 뷰어({@code /api/v1/public/publications})에 노출되며,
 *       외부 SNS 채널({@link #YOUTUBE}, {@link #INSTAGRAM})은 채널별 배포 이력·예약 관리에 사용됩니다.</li>
 * </ul>
 */
public enum PublicationChannel {
    /** 대학 입학처 공식 홈페이지 / 공개 쇼츠 갤러리 뷰어 */
    HOMEPAGE,
    /** 유튜브(YouTube Shorts) 공식 채널 */
    YOUTUBE,
    /** 인스타그램(Instagram Reels) 공식 계정 */
    INSTAGRAM
}