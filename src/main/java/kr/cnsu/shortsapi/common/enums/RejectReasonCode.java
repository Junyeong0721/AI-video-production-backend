package kr.cnsu.shortsapi.common.enums;

/**
 * 검수자가 영상을 반려({@code REJECTED})할 때 선택하는 표준 반려 사유 코드 열거형.
 *
 * <p>시스템 내 역할 및 연결 구조:
 * <ul>
 *   <li>프론트엔드 검수 모달에서 반려 시 사유 코드와 상세 코멘트를 함께 전송하며,
 *       DB {@code reviews.reject_reason_code} 컬럼에 저장됩니다.</li>
 *   <li>관리자 대시보드/통계 및 요청자의 재생성 타깃({@link RegenTarget}) 선택 가이드에 활용됩니다.</li>
 * </ul>
 */
public enum RejectReasonCode {
    /** 대본 내용 오류·입학 정보 오기·부적절한 표현 */
    SCRIPT_ERROR,
    /** TTS 발음·억양·속도가 부자연스러움 */
    VOICE_UNNATURAL,
    /** 자막 오탈자·줄바꿈·음성 싱크 불일치 */
    SUBTITLE_SYNC,
    /** AI 생성 영상 화질 저하·화면 깨짐·주제 불일치 */
    VIDEO_QUALITY,
    /** 위 항목 외 기타 사유 (상세 코멘트에 기재) */
    OTHER
}