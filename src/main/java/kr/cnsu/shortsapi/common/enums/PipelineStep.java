package kr.cnsu.shortsapi.common.enums;

/**
 * AI 영상 자동 생성 파이프라인의 5단계 작업 순서 열거형.
 *
 * <p>시스템 내 역할 및 연결 구조:
 * <ul>
 *   <li>{@code generation_jobs} / {@code job_steps} 테이블에 각 단계별 진행 상태({@link StepStatus})와
 *       소요 시간·실패 로그를 기록할 때 사용합니다.</li>
 *   <li>프론트엔드 제작 진행률 UI(실시간 폴링)에서 현재 어느 단계가 실행 중인지 순서대로 표시합니다.</li>
 *   <li>실행 순서: {@code SCRIPT → TTS → CLIPS → SUBTITLE → COMPOSE}.</li>
 * </ul>
 */
public enum PipelineStep {
    /** 1단계: LLM을 통한 나레이션 대본 및 씬별 영상 프롬프트 생성 */
    SCRIPT,
    /** 2단계: TTS 엔진을 통한 한국어 나레이션 음성 파일 합성 */
    TTS,
    /** 3단계: AI 영상/이미지 모델(T2V/I2V)을 통한 씬별 비디오 클립 생성 */
    CLIPS,
    /** 4단계: 음성 타임스탬프 기반 자막(SRT/ASS) 생성 및 스타일 적용 */
    SUBTITLE,
    /** 5단계: FFmpeg로 클립·나레이션·BGM·자막·엔딩카드를 최종 MP4 영상으로 합성 */
    COMPOSE
}