package kr.cnsu.shortsapi.ai.adapter;

import java.math.BigDecimal;
import java.util.List;

/**
 * STEP 2: 음성·발화 구성 어댑터 인터페이스 (v7.0 — 방송 성우 보이스오버 Supertonic 3 + Kling 네이티브 립싱크 이원화).
 *
 * <p>영상 제작 파이프라인에서 1단계(대본·시안 기획)와 3단계(Kling 영상 생성) 사이의
 * 음성·발화 메타데이터 및 선택적 방송 성우 보이스오버 WAV 합성 계약을 정의합니다.
 * <ul>
 *   <li><b>방송 성우 보이스오버 모드(v7.0 기본 추천, $0)</b>: {@code supertonic_f1..m2} 선택 시
 *       로컬 CPU ONNX {@code Supertonic 3} 워커로 컷별 정밀 타임코드 WAV를 합성하고,
 *       Kling은 무음 순수 시네마 영상 생성에만 집중합니다.</li>
 *   <li><b>직접 말하기·립싱크 모드(기존 호환, $0)</b>: {@code kling_native} 또는 레거시 보이스 선택 시
 *       (또는 TTS 워커 미연결 시 자동 폴백) Kling 4.0 네이티브 음성을 그대로 사용합니다.</li>
 * </ul>
 */
public interface TtsSynthesizerAdapter {

    /**
     * 전체 내레이션 대본과 목표 길이를 바탕으로 음성·발화 구성을 수행하고 결과 메타데이터를 반환합니다.
     */
    TtsResult synthesize(TtsCommand command);

    /**
     * v7.0 컷별 대본을 방송 성우 보이스오버 WAV로 합성하고 샘플 정밀도 자막 타임코드를 함께 반환합니다.
     * (기본 구현은 기존 {@link #synthesize(TtsCommand)}로 위임해 하위 호환성을 유지합니다.)
     */
    default TimedTtsResult synthesizeCuts(
            Long requestId,
            int version,
            String ttsVoice,
            List<CutNarration> cuts,
            int targetDurationSec
    ) {
        String combined = cuts == null ? "" : cuts.stream()
                .map(c -> c == null || c.text() == null ? "" : c.text().trim())
                .filter(s -> !s.isBlank())
                .reduce((a, b) -> a + " " + b)
                .orElse("");
        TtsResult base = synthesize(new TtsCommand(requestId, version, ttsVoice, combined, targetDurationSec));
        return new TimedTtsResult(
                base.audioStorageKey(),
                base.audioPublicUrl(),
                base.durationSec(),
                base.costUsd(),
                base.summaryLog(),
                List.of(),
                base.audioStorageKey() != null && !base.audioStorageKey().isBlank()
        );
    }

    /** v7.0 컷별 보이스오버 합성 입력 항목 (v7.1 시각 컷 경계 windowStartSec/windowEndSec 지원). */
    record CutNarration(int index, String text, double targetSec, Double windowStartSec, Double windowEndSec) {
        public CutNarration(int index, String text, double targetSec) {
            this(index, text, targetSec, null, null);
        }
    }

    /** v7.0 샘플 정밀도로 계산된 컷별 음성·자막 동기화 타임코드. */
    record TimedCutCue(int index, double startSec, double endSec, String text) {}

    /**
     * v7.0 컷별 보이스오버 합성 결과.
     *
     * @param audioStorageKey   스토리지 내부 WAV 키 (Kling 네이티브 모드/폴백 시 null)
     * @param audioPublicUrl    프론트엔드 미리듣기 URL (없으면 null)
     * @param durationSec       실측 생성 오디오 길이(초)
     * @param costUsd           발생 비용 ($0.0000)
     * @param summaryLog        파이프라인 이력에 기록할 요약 문구
     * @param exactCues         워커가 반환한 샘플 정밀도 컷별 타임코드 (외부 보이스오버 시 100% 싱크)
     * @param externalVoiceover 실제 외부 방송 성우 WAV 트랙이 합성되었는지 여부
     */
    record TimedTtsResult(
            String audioStorageKey,
            String audioPublicUrl,
            double durationSec,
            BigDecimal costUsd,
            String summaryLog,
            List<TimedCutCue> exactCues,
            boolean externalVoiceover
    ) {}

    /**
     * STEP 2 음성·발화 구성 입력 명령.
     */
    record TtsCommand(
            Long requestId,
            int version,
            String ttsVoice,
            String fullNarrationKo,
            int targetDurationSec
    ) {}

    /**
     * STEP 2 음성·발화 구성 결과.
     */
    record TtsResult(
            String audioStorageKey,
            String audioPublicUrl,
            int durationSec,
            BigDecimal costUsd,
            String summaryLog
    ) {}
}
