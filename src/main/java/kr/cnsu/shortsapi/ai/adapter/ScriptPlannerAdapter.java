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
import kr.cnsu.shortsapi.request.dto.ProposalSceneDto;
import kr.cnsu.shortsapi.request.dto.ProposalVariantDto;

/**
 * S03 프롬프트 보완 코치, 3안 기획, 및 S06 1차→2차 텍스트 지시 기반 반복 수정 어댑터 인터페이스 (v2.18).
 * - app.ai.llm.mode=stub: GPU/외부 키 없이 로컬 결정적 10항목 다중 턴 인터뷰 + 3안 생성·수정기 동작
 * - app.ai.llm.mode=live: 로컬 GPU Ollama(기본 $0 무료) 또는 OpenAI 호환 LLM API로 실호출
 */
public interface ScriptPlannerAdapter {

    ClarifyResponseDto buildClarifyQuestions(ClarifyCommand command);

    ProposalPlanResult generateProposals(ProposalCommand command);

    /**
     * S06 1차 완성 영상 기반 2차 텍스트 수정 지시 반영 (v2.18 — 주인공 외형 유지 + 30초 연속 재구성용).
     * - 기존 scenes의 구조와 변경되지 않은 컷을 보존하면서 사용자의 수정 지시(revisionPrompt)를 반영한 새 컷 목록을 반환합니다.
     */
    default List<ProposalSceneDto> reviseProposalScenes(RevisionCommand command) {
        return command.existingScenes() == null ? List.of() : command.existingScenes();
    }

    /**
     * S06 5초 단컷 수정 프롬프트(한국어 입력 포함)를 Kling 영문 연출 지시문으로 보정합니다 (v2.18).
     */
    default String refineCutRevisionDirective(CutDirectiveCommand command) {
        return command.userDirective() == null ? "" : command.userDirective().trim();
    }

    record RevisionCommand(
            Long requestId,
            String title,
            String dept,
            int durationSec,
            AspectRatioCode aspectRatio,
            String revisionPrompt,
            boolean keepProtagonist,
            List<ProposalSceneDto> existingScenes,
            Map<String, List<String>> clarifyAnswers,
            List<PhotoContext> photos
    ) {}

    record CutDirectiveCommand(
            Long requestId,
            String dept,
            int sceneNo,
            String currentNarrationKo,
            String currentVisualPromptEn,
            String userDirective
    ) {}

    /** LLM 코치·3안 생성기에 전달되는 첨부 참조 사진 요약 메타데이터 */
    record PhotoContext(
            String id,
            String name,
            String sceneTag,
            String description,
            String imageUrl
    ) {}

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
            List<PromptInterviewTurnDto> conversation,
            List<PhotoContext> photos
    ) {
        /** 기존 16-인자 호환 생성자 */
        public ClarifyCommand(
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
            this(requestId, title, dept, purpose, durationSec, documentFacts, combinedExtractedText,
                    draftPrompt, aspectRatio, resolution, bgmPreset, subtitleStyle, photoCount,
                    autoFillRemaining, currentSlots, conversation, List.of());
        }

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
                    "", "16:9", "720p", "campus_bright", "clean_white", 0, false, Map.of(), List.of(), List.of());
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
            String lipsyncMode,
            List<PhotoContext> photos
    ) {
        /** 기존 13-인자 호환 생성자 */
        public ProposalCommand(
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
        ) {
            this(requestId, title, dept, purpose, durationSec, resolution, aspectRatio, bgmPreset,
                    scriptMode, scriptText, selectedFacts, clarifyAnswers, lipsyncMode, List.of());
        }
    }

    record ProposalPlanResult(
            List<ProposalVariantDto> proposals,
            BigDecimal generationCostUsd
    ) {}
}
