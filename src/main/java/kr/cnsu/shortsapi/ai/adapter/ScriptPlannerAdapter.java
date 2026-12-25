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
 * AI 기획 파이프라인(S03 프롬프트 코치 · S04 3안 시안 기획 · S06 반복 수정) 추상 어댑터 인터페이스 (v2.18).
 *
 * <h3>전체 시스템 내 역할 및 모드 전환</h3>
 * <ul>
 *   <li><b>모드 독립성</b>: {@link kr.cnsu.shortsapi.ai.config.ScriptPlannerConfiguration}이
 *       {@code APP_LLM_MODE}(미지정 시 {@code APP_AI_MODE})에 따라 구현체를 자동 전환합니다.</li>
 *   <li><b>{@code stub} ({@link StubScriptPlannerAdapter})</b>: GPU나 외부 API 키 없이 로컬에서 결정적으로
 *       10슬롯 프롬프트 체크리스트 인터뷰와 2~6컷 3안 시안을 생성하며, Live LLM 장애 시 폴백 엔진으로도 사용됩니다.</li>
 *   <li><b>{@code live} ({@link LiveScriptPlannerAdapter})</b>: 로컬 GPU Ollama(기본 $0, {@code exaone3.5:7.8b}) 또는
 *       OpenAI 호환 LLM API를 호출해 자연어 코칭·3안 기획·2차 텍스트 수정을 수행합니다.</li>
 *   <li><b>Kling 네이티브 음성 연동</b>: 별도 Google TTS 없이 각 컷의 영문 연출({@code visualPromptEn}) 안에
 *       한국어 대사 발화 지시를 직접 포함시켜 Kling 4.0 네이티브 음성·립싱크로 이어지게 합니다.</li>
 * </ul>
 *
 * <h3>연결 구성요소</h3>
 * 요청 생성·보완(S03), 3안 시안 선택(S04), 1차 완성본 기반 2차 전체/단컷 수정(S06) 서비스가 이 인터페이스를 호출합니다.
 */
public interface ScriptPlannerAdapter {

    // ==========================================================================
    // 1. 핵심 AI 기획 · 프롬프트 코치 · 반복 수정 메서드
    // ==========================================================================

    /**
     * S03 10슬롯 프롬프트 코치 인터뷰 1턴을 수행합니다.
     *
     * <p>사용자 임시 프롬프트·이전 대화·첨부 문서/사진 정보를 분석해 10개 체크리스트 슬롯(필수 6 + 선택 2 + 자동 규격/안전 2)을
     * 채우고, 아직 비어 있는 항목 중 우선순위가 높은 1~2개 질문과 학과 맞춤형 선택지를 반환합니다.</p>
     */
    ClarifyResponseDto buildClarifyQuestions(ClarifyCommand command);

    /**
     * S04 3안(A·B·C) 시안과 5초 단위 2~6컷(10~30초) 장면별 대사·영문 연출 프롬프트를 생성합니다.
     *
     * <p>A안(핵심 혜택 직구형), B안(스토리 시나리오·드라마형), C안(시네마틱 미래비전형)을 서로 다른 톤으로 구성하며,
     * 각 컷에 참조 사진 매칭과 Kling 네이티브 음성·안전 가드를 적용해 반환합니다.</p>
     */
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

    /**
     * v6.0 Step 3 결제 전 $0 1클릭 스토리 자동 강화:
     * Pre-Flight 수험생·공모전 심사위원 진단 피드백({@code auditImprovements}, {@code teenReaction})과
     * 학과 스토리텔링 DNA를 반영해 브로슈어형 컷 대본·정면 낭독 연출을 공감 훅 + L-Cut 몰입 액션 + 잠금 의상 시안으로 리라이트합니다.
     */
    default List<ProposalSceneDto> boostProposalStory(StoryBoostCommand command) {
        return command.existingScenes() == null ? List.of() : command.existingScenes();
    }

    // ==========================================================================
    // 2. 어댑터 입력 Command · 출력 Result 레코드 DTO
    // ==========================================================================

    /**
     * S06 1차→2차 전체 컷 반복 수정 요청 파라미터.
     *
     * @param requestId       영상 제작 요청 ID (로그·폴백 식별용)
     * @param title           영상 제목
     * @param dept            대상 학과명
     * @param durationSec     총 영상 길이(초, 10~30초)
     * @param aspectRatio     화면 비율(16:9 또는 9:16)
     * @param revisionPrompt  사용자가 입력한 한국어 2차 수정 지시문
     * @param keepProtagonist 1차 영상의 주인공 얼굴·헤어·복장 일관성 유지 여부
     * @param existingScenes  1차 시안의 기존 컷 목록(수정 대상이 아닌 컷의 기준점)
     * @param clarifyAnswers  S03 인터뷰에서 확정된 슬롯 답변(화자/인물/음성 톤 재판별용)
     * @param photos          첨부된 실제 캠퍼스·실습실 참조 사진 목록
     */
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

    /**
     * v6.0 Step 3 결제 전 $0 1클릭 스토리 자동 강화 입력 파라미터.
     */
    record StoryBoostCommand(
            Long requestId,
            String title,
            String dept,
            String purpose,
            int durationSec,
            AspectRatioCode aspectRatio,
            String proposalCode,
            List<ProposalSceneDto> existingScenes,
            List<String> selectedFacts,
            Map<String, List<String>> clarifyAnswers,
            List<PhotoContext> photos,
            int currentAppealScore,
            String teenReaction,
            List<String> auditImprovements
    ) {}

    /**
     * S06 5초 단컷 부분 재생성 시 한국어 수정 지시를 Kling 영문 디렉팅으로 번역하기 위한 입력 파라미터.
     */
    record CutDirectiveCommand(
            Long requestId,
            String dept,
            int sceneNo,
            String currentNarrationKo,
            String currentVisualPromptEn,
            String userDirective
    ) {}

    /**
     * LLM 코치·3안 생성기에 전달되는 첨부 참조 사진 요약 메타데이터.
     *
     * @param id          사진 식별자 (LLM이 {@code scenes[].photoId}로 선택)
     * @param name        파일명 또는 사용자 지정 이름
     * @param sceneTag    장소 분류 태그(예: {@code CLASSROOM_LAB}, {@code CAMPUS_EXTERIOR} — 실습실 줌인 보정 기준)
     * @param description 사진 설명 메모
     * @param imageUrl    미리보기 및 Kling 이미지 참조에 사용할 URL
     */
    record PhotoContext(
            String id,
            String name,
            String sceneTag,
            String description,
            String imageUrl
    ) {}

    /**
     * S03 10슬롯 프롬프트 코치 인터뷰 호출에 필요한 요청 문맥 전체.
     *
     * <p>첨부 문서 추출 팩트, 사용자 임시 프롬프트, 현재까지 채워진 슬롯 상태({@code currentSlots}),
     * 이전 멀티턴 대화 이력({@code conversation}), 그리고 첨부 사진({@code photos})을 함께 전달합니다.</p>
     */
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
        /** 사진 컨텍스트 도입 이전의 16-인자 호출부/테스트와 하위 호환을 유지하기 위한 보조 생성자 */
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

        /** 최소 입력(기본 16:9 / 720p / 빈 대화)만 넘기는 초기 7-인자 호출부/테스트 호환 생성자 */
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
                    "", "16:9", "720p", "none", "clean_white", 0, false, Map.of(), List.of(), List.of());
        }
    }

    /**
     * S04 3안(A/B/C) 시안 생성 요청 파라미터.
     *
     * <p>영상 규격(10~30초, 해상도, 화면비율, BGM), 대본 모드(AI 자동 vs MANUAL 사용자 직접 입력),
     * S03 체크리스트 확정 답변({@code clarifyAnswers}), Kling 네이티브 음성 모드, 첨부 사진을 담습니다.</p>
     */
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
        /** 사진 컨텍스트 추가 전 13-인자 호출부/테스트와 하위 호환을 유지하기 위한 보조 생성자 */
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

    /**
     * 3안 시안 생성 결과 래퍼.
     *
     * @param proposals         A·B·C 3개 시안 목록(각 시안은 2~6개의 5초 컷 포함)
     * @param generationCostUsd LLM 호출 추정 비용(USD — 스텁 및 로컬 GPU Ollama는 {@code $0.00})
     */
    record ProposalPlanResult(
            List<ProposalVariantDto> proposals,
            BigDecimal generationCostUsd
    ) {}
}
