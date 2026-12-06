package kr.cnsu.shortsapi.ai.adapter;

import java.math.BigDecimal;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.stereotype.Component;

/**
 * 기본 로컬 TTS 어댑터 (app.ai.mode=stub).
 * - Google Cloud TTS (Chirp 3 HD) 실연동 구현체가 등록되면 자동 대체됩니다.
 */
@Component
@ConditionalOnMissingBean(name = "liveTtsSynthesizerAdapter")
public class StubTtsSynthesizerAdapter implements TtsSynthesizerAdapter {

    @Override
    public TtsResult synthesize(TtsCommand command) {
        String key = "videos/req-" + command.requestId() + "-v" + command.version() + "-tts.mp3";
        return new TtsResult(
                key,
                null,
                command.targetDurationSec(),
                BigDecimal.ZERO.setScale(4),
                "한국어 음성 합성 준비 완료 (" + command.ttsVoice() + ", 약 " + command.targetDurationSec() + "초 · 무료 티어)"
        );
    }
}
