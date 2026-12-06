package kr.cnsu.shortsapi.ai.adapter;

import java.math.BigDecimal;

/**
 * STEP 2: 한국어 TTS 음성 합성 어댑터 인터페이스 (Google Cloud TTS Chirp 3 HD 등).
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
