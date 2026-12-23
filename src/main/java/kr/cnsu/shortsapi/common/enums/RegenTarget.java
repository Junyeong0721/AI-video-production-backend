package kr.cnsu.shortsapi.common.enums;

/**
 * 생성 완료 또는 반려된 영상에 대해 부분 재생성을 요청할 시작 지점 열거형.
 *
 * <p>외부 유료 TTS 미사용(Kling 4.0 네이티브 오디오 단일화) 전환에 따라 무동작이었던 {@code TTS} 대상을 제거했습니다.
 */
public enum RegenTarget {
    /** 대본부터 전체 재생성 (SCRIPT → CLIPS → SUBTITLE → COMPOSE) */
    SCRIPT,
    /** 지정 컷 또는 전체 영상 클립 재생성 (CLIPS → SUBTITLE → COMPOSE) */
    CLIPS,
    /** 자막만 재생성/재합성 ($0 FFmpeg 로컬 작업, SUBTITLE → COMPOSE) */
    SUBTITLE
}
