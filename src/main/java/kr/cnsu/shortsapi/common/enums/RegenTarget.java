package kr.cnsu.shortsapi.common.enums;

/**
 * 생성 완료 또는 반려된 영상에 대해 부분 재생성을 요청할 시작 지점 열거형.
 *
 * <p>시스템 내 역할 및 연결 구조:
 * <ul>
 *   <li>{@code POST /api/v1/requests/{id}/regenerate} 요청 시 어떤 단계부터 다시 생성할지 지정합니다.</li>
 *   <li>전체 파이프라인을 처음부터 돌리지 않고 지정된 단계와 그 하위 의존 단계({@code COMPOSE} 포함)만 재실행하여
 *       GPU/LLM 비용과 대기 시간을 절감합니다.</li>
 * </ul>
 */
public enum RegenTarget {
    /** 대본부터 재생성 (SCRIPT → TTS → CLIPS → SUBTITLE → COMPOSE 전체 재실행) */
    SCRIPT,
    /** 음성(TTS)부터 재생성 (기존 대본 유지, TTS → SUBTITLE → COMPOSE 재실행) */
    TTS,
    /** 영상 클립부터 재생성 (기존 대본·음성 유지, CLIPS → COMPOSE 재실행) */
    CLIPS,
    /** 자막만 재생성/재합성 (기존 클립·음성 유지, SUBTITLE → COMPOSE 재실행) */
    SUBTITLE
}