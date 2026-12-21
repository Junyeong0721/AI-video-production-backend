package kr.cnsu.shortsapi.common.enums;

/**
 * 영상 생성 파이프라인 개별 단계({@link PipelineStep})의 실행 상태 열거형.
 *
 * <p>시스템 내 역할 및 연결 구조:
 * <ul>
 *   <li>DB {@code job_steps.status} 컬럼에 저장되며, 프론트엔드 파이프라인 진행 바에서
 *       각 단계(대본·TTS·클립·자막·합성)의 아이콘(대기/진행 중/완료/실패)을 렌더링할 때 사용됩니다.</li>
 * </ul>
 */
public enum StepStatus {
    /** 실행 대기: 선행 단계가 끝나기를 기다리는 상태 */
    PENDING,
    /** 실행 중: 현재 워커가 해당 단계를 처리 중인 상태 */
    RUNNING,
    /** 완료: 해당 단계의 산출물이 정상 생성된 상태 */
    DONE,
    /** 실패: 외부 AI/FFmpeg 오류 등으로 중단된 상태 */
    FAILED
}