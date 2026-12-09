package kr.cnsu.shortsapi.ai.adapter;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import kr.cnsu.shortsapi.common.enums.AspectRatioCode;
import kr.cnsu.shortsapi.common.enums.BgmPresetCode;
import kr.cnsu.shortsapi.common.enums.ScriptMode;
import kr.cnsu.shortsapi.common.enums.VideoResolution;
import kr.cnsu.shortsapi.request.dto.ClarifyResponseDto;
import kr.cnsu.shortsapi.request.dto.PromptInterviewTurnDto;
import kr.cnsu.shortsapi.request.dto.ProposalVariantDto;

/**
 * S03 프롬프트 보완 코치 및 3안 기획 어댑터 인터페이스 (v2.13).
 * - app.ai.mode=stub: GPU/외부 키 없이 로컬 결정적 10항목 다중 턴 인터뷰 + 3안 생성기 동작
 * - app.ai.mode=live: 로컬 GPU Ollama(기본 $0 무료) 또는 OpenAI 호환 LLM API로 실호출
 */
public interface ScriptPlannerAdapter {

    ClarifyResponseDto buildClarifyQuestions(ClarifyCommand command);

    ProposalPlanResult generateProposals(ProposalCommand command);

    record ClarifyCommand(
            Long requestId,
            String title,
            String dept,
            String purpose,
            int durationSec,
            List<String> documentFacts,
            String combinedExtractedText,
            String draftPrompt,
            String aspectRatio,
            String resolution,
            String bgmPreset,
            String subtitleStyle,
            int photoCount,
            boolean autoFillRemaining,
            Map<String, String> currentSlots,
            List<PromptInterviewTurnDto> conversation
    ) {
        /** 기존 7-인자 호환 생성자 */
        public ClarifyCommand(
                Long requestId,
                String title,
                String dept,
                String purpose,
                int durationSec,
                List<String> documentFacts,
                String combinedExtractedText
        ) {
            this(requestId, title, dept, purpose, durationSec, documentFacts, combinedExtractedText,
                    "", "16:9", "720p", "campus_bright", "clean_white", 0, false, Map.of(), List.of());
        }
    }

    record ProposalCommand(
            Long requestId,
            String title,
            String dept,
            String purpose,
            int durationSec,
            VideoResolution resolution,
            AspectRatioCode aspectRatio,
            BgmPresetCode bgmPreset,
            ScriptMode scriptMode,
            String scriptText,
            List<String> selectedFacts,
            Map<String, List<String>> clarifyAnswers,
            String lipsyncMode
    ) {}

    record ProposalPlanResult(
            List<ProposalVariantDto> proposals,
            BigDecimal generationCostUsd
    ) {}
}
