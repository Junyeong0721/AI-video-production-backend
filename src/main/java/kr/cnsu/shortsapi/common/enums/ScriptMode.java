package kr.cnsu.shortsapi.common.enums;

/**
 * 영상 나레이션 대본 작성 주체(AI 자동 생성 vs 사용자 직접 입력) 열거형.
 *
 * <p>시스템 내 역할 및 연결 구조:
 * <ul>
 *   <li>프론트엔드 제작 요청 폼에서 사용자가 선택하며 {@code video_requests.script_mode} 컬럼에 저장됩니다.</li>
 *   <li>{@link #MANUAL} 모드에서는 사용자가 직접 작성한 대본을 유지한 채 TTS·클립 생성 파이프라인으로 진행합니다.</li>
 * </ul>
 */
public enum ScriptMode {
    /** AI 자동 대본 생성: 요청 주제·참고문서·코칭 결과를 바탕으로 LLM이 대본을 작성 */
    AI,
    /** 사용자 직접 작성: 요청자가 직접 입력한 대본을 그대로 사용해 영상 제작 */
    MANUAL
}