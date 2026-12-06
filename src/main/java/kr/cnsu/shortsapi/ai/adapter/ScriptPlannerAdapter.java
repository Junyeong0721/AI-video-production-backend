package kr.cnsu.shortsapi.ai.adapter;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import kr.cnsu.shortsapi.common.enums.AspectRatioCode;
import kr.cnsu.shortsapi.common.enums.BgmPresetCode;
import kr.cnsu.shortsapi.common.enums.ScriptMode;
import kr.cnsu.shortsapi.common.enums.VideoResolution;
import kr.cnsu.shortsapi.request.dto.ClarifyResponseDto;
import kr.cnsu.shortsapi.request.dto.ProposalVariantDto;

/**
 * S03 기획 LLM(Claude / ChatGPT / Gemini) 어댑터 인터페이스.
 * - 기본값(app.ai.mode=stub)은 로컬 결정적 생성기를 사용합니다.
 * - 실외부 LLM 연동 시 app.ai.mode=live 구현체만 추가하면 컨트롤러·서비스 변경 없이 전환됩니다.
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
            String combinedExtractedText
    ) {}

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
