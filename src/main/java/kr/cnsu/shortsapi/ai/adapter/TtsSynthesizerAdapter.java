package kr.cnsu.shortsapi.ai.adapter;

import java.math.BigDecimal;

/**
 * STEP 2: 음성·발화 구성 어댑터 인터페이스 (v2.13 — Kling 네이티브 한국어 음성 단일 확정).
 */
public interface TtsSynthesizerAdapter {

    TtsResult synthesize(TtsCommand command);

    record TtsCommand(
            Long requestId,
            int version,
            String ttsVoice,
            String fullNarrationKo,
            int targetDurationSec
    ) {}

    record TtsResult(
            String audioStorageKey,
            String audioPublicUrl,
            int durationSec,
            BigDecimal costUsd,
            String summaryLog
    ) {}
}
