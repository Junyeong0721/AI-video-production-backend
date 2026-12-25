package kr.cnsu.shortsapi.ai.adapter;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import kr.cnsu.shortsapi.common.enums.AspectRatioCode;
import kr.cnsu.shortsapi.common.enums.ProposalCode;
import kr.cnsu.shortsapi.common.enums.ScriptMode;
import kr.cnsu.shortsapi.request.dto.ClarifyResponseDto;
import kr.cnsu.shortsapi.request.dto.ProposalSceneDto;
import kr.cnsu.shortsapi.request.dto.ProposalVariantDto;

/**
 * 로컬 결정적(Deterministic) 프롬프트 코치 · 3안 기획 · 2차 수정 어댑터 ({@code APP_LLM_MODE=stub}).
 *
 * <h3>AI 파이프라인 내 이중 역할</h3>
 * <ol>
 *   <li><b>스텁 모드 기본 구현체</b>: {@code APP_LLM_MODE} 및 {@code APP_AI_MODE}가 {@code stub}일 때
 *       GPU·Ollama·외부 유료 키 없이도 S03 10슬롯 체크리스트 인터뷰, S04 3안(2~6컷) 시안 생성,
 *       S06 2차 수정까지 전체 워크플로우를 100% 결정적으로 실행합니다($0.00).</li>
 *   <li><b>7B Live LLM 안전 폴백(Fallback) 엔진</b>: {@link LiveScriptPlannerAdapter} 실행 중
 *       7B 모델이 3안 중 일부(B/C안 등)를 누락하거나 2차 수정 JSON 파싱에 실패했을 때,
 *       동일 시안을 단순 복사하지 않고 이 어댑터의 결정적 변형 시안으로 누락분을 보완합니다.</li>
 * </ol>
 *
 * <h3>핵심 설계 규칙</h3>
 * <ul>
 *   <li><b>Kling 네이티브 음성 규격</b>: 별도 Google TTS를 쓰지 않고 2컷 이후 영문 프롬프트에 한국어 대사·음성 프로필·
 *       립싱크 지시문과 2인 대화 화자 분리({@code Speaker A/B} 교대 발화 + 상대방 무음 경청)를 직접 삽입합니다.</li>
 *   <li><b>10~30초 2~6컷 분배</b>: 6개 표준 캠퍼스 블루프린트 중 1컷(드론 오프닝)과 6컷(지원 CTA 엔딩)을
 *       항상 양 끝에 고정하고 영상 길이에 맞춰 중간 컷을 선별합니다.</li>
 * </ul>
 *
 * <h3>연결 구성요소</h3>
 * {@link kr.cnsu.shortsapi.ai.config.ScriptPlannerConfiguration}이 스텁 모드일 때 빈으로 등록하며,
 * {@link PromptChecklistSupport}의 10슬롯 추론·사진 매칭 규칙과 {@link LiveScriptPlannerAdapter}의 폴백 호출과 연결됩니다.
 */
public class StubScriptPlannerAdapter implements ScriptPlannerAdapter {

    /** 모든 영상은 5초 단위 컷(10초=2컷 ~ 30초=6컷)으로 분할합니다. */
    private static final int CUT_SEC = 5;

    // ==========================================================================
    // 1. S03 10슬롯 프롬프트 보완 코치 인터뷰
    // ==========================================================================

    /**
     * LLM 호출 없이 규칙 기반으로 10슬롯 체크리스트를 채우고 다음 추천 질문을 생성합니다.
     * 실제 추론·질문 생성·통합 프롬프트 초안 조립은 {@link PromptChecklistSupport}에 위임합니다.
     */
    @Override
    public ClarifyResponseDto buildClarifyQuestions(ClarifyCommand cmd) {
        Map<String, String> slots = PromptChecklistSupport.inferBaseSlots(cmd);
        return PromptChecklistSupport.buildResponse(cmd, slots, null, null, 5);
    }

    // ==========================================================================
    // 2. S04 3안(A/B/C) · 2~6컷 결정적 시안 생성
    // ==========================================================================

    /**
     * 요청 길이(10~30초 → 2~6컷)와 S03 체크리스트 답변을 반영해 A·B·C 3개 시안을 결정적으로 조립합니다.
     *
     * <p>처리 흐름:
     * 1) 슬롯 답변에서 핵심 강점·CTA·조명·복장·화자(1인/2인, 성별) 지시문 추출
     * 2) 수동 대본({@link ScriptMode#MANUAL})일 경우 단어 수 기준으로 컷별 대사 균등 분할
     * 3) 6개 캠퍼스 표준 블루프린트 중 컷 수에 맞는 인덱스 조합({@code selectedIndices}) 선별
     * 4) A(공식·신뢰), B(스토리/반전 드라마), C(시네마틱·미래비전) 3개 시안 조립 후 $0.00 비용 반환</p>
     */
    @Override
    public ProposalPlanResult generateProposals(ProposalCommand cmd) {
        // 10~30초를 5초 단위 2~6컷 범위로 안전하게 클램핑
        int cutCount = Math.max(2, Math.min(6, cmd.durationSec() / 5));
        AspectRatioCode ratio = cmd.aspectRatio() == null ? AspectRatioCode.LANDSCAPE_16_9 : cmd.aspectRatio();
        Map<String, List<String>> qa = cmd.clarifyAnswers() == null ? Map.of() : cmd.clarifyAnswers();

        // 신규 슬롯 키 우선 조회 + 레거시 질문 키(q1~q5) 하위 호환 폴백
        String strengthAns = firstNonBlank(qa, PromptChecklistSupport.SLOT_KEY_STRENGTHS, "q1");
        String moodAns = firstNonBlank(qa, PromptChecklistSupport.SLOT_LIGHTING_MOOD, "q2");
        String ctaAns = firstNonBlank(qa, PromptChecklistSupport.SLOT_CALL_TO_ACTION, "q3");
        String voiceAns = firstNonBlank(qa, PromptChecklistSupport.SLOT_VOICE_DIALOGUE, "q4");
        String charAns = firstNonBlank(qa, PromptChecklistSupport.SLOT_CHARACTERS_OUTFIT, "q5");
        String cameraAns = firstNonBlank(qa, PromptChecklistSupport.SLOT_CAMERA_WORK);
        String firstFact = firstNonBlank(cmd.selectedFacts());

        String dept = cmd.dept() == null || cmd.dept().isBlank() ? "충남도립대학교" : cmd.dept().trim();
        String primaryStrength = strengthAns != null ? truncate(strengthAns, 18)
                : (firstFact != null ? truncate(firstFact, 14) : "전액장학금 혜택");
        String ctaLine = (ctaAns != null && ctaAns.contains("설명회"))
                ? "지금 입시설명회를 신청해 보세요."
                : (ctaAns != null && ctaAns.contains("원서접수"))
                        ? "2027 수시 원서접수, 지금 지원하세요."
                        : "2027 모집요강, 입학처에서 확인하세요.";
        String toneTag = moodAns == null ? "" : " (" + truncate(moodAns, 16) + ")";

        // 발화 여부 · 2인 교대 대화 여부 · 반전 시나리오 여부 · 주인공 성별/음성 프로필 결정
        boolean isTalking = PromptChecklistSupport.isTalkingVoicePreference(voiceAns, charAns, true);
        boolean isTwoPerson = isTalking && PromptChecklistSupport.isTwoPersonDialogue(voiceAns, charAns, cmd.purpose(), cmd.scriptText());
        boolean isTwist = PromptChecklistSupport.isTwistScenario(cmd.title(), cmd.purpose(), cmd.scriptText());
        String protagonist = charAns == null ? "대학생(여)" : charAns;
        boolean isMale = PromptChecklistSupport.isMaleFirstSpeaker(charAns, cmd.purpose(), cmd.scriptText());
        boolean isHighSchool = protagonist.contains("고3");
        String pronoun = isMale ? "He" : "She";
        String voiceProfile = isMale
                ? "young Korean male voice, warm and clear tenor, standard Seoul accent"
                : "young Korean female voice, bright and clear tone, standard Seoul accent";
        String secondVoiceProfile = isMale
                ? "young Korean female voice, bright and reassuring tone, standard Seoul accent"
                : "warm Korean male senior voice, friendly and reassuring tenor, standard Seoul accent";

        // Kling 화면 생성 안전 가드(교복 금지·화면 문자/로고/워터마크 금지·참조 인물 일관성) 접미사 조립
        String outfitDirective = (charAns != null && charAns.contains("실습복"))
                ? "college students wearing authentic department lab or uniform attire, no high school uniforms"
                : "college students in casual clothes or college varsity jackets, no high school uniforms";
        String lightingDirective = (moodAns != null && moodAns.contains("저녁"))
                ? "warm campus evening string lights"
                : (moodAns != null && moodAns.contains("모던"))
                        ? "clean modern bright studio indoor lighting"
                        : "warm golden-hour sunlight";
        String cameraNote = (cameraAns != null && cameraAns.contains("클로즈업"))
                ? "eye-level medium shot and crisp close-up framing, "
                : "";

        String aspectDesc = ratio == AspectRatioCode.PORTRAIT_9_16 ? "vertical 9:16" : "widescreen 16:9";
        String droneSuffix = "Korean university campus, " + aspectDesc + ", " + lightingDirective
                + ", cinematic, photorealistic, clean blank unprinted surfaces, no high school uniforms, "
                + "no text on screen, no letters, no banners, no placards, no signs, no logos, no watermark.";
        String characterSuffix = "Korean university campus, " + aspectDesc + ", " + cameraNote
                + outfitDirective + ", " + lightingDirective
                + ", cinematic, photorealistic, same character as the reference image, clean blank unprinted walls, "
                + "no text on screen, no letters, no banners, no placards, no signs, no logos, no watermark.";

        // 수동 대본(MANUAL) 모드이면 사용자가 작성한 텍스트를 컷 수에 맞춰 균등 분할
        List<String> manualParts = cmd.scriptMode() == ScriptMode.MANUAL
                && cmd.scriptText() != null && !cmd.scriptText().isBlank()
                ? splitManualScript(cmd.scriptText().trim(), cutCount)
                : List.of();

        // 30초(6컷) 기준 표준 캠퍼스 홍보 스토리보드 블루프린트 (인덱스 0=드론 오프닝, 5=지원 엔딩)
        List<CutBlueprint> blueprints = List.of(
                new CutBlueprint(dept + " 드론 오프닝", "핵심 혜택 시선 집중", "칠갑산 아침 캠퍼스", "#1B365D", false,
                        "충남 공립대, " + dept + " 안내입니다.",
                        primaryStrength + ", 지금 시작해요!",
                        "칠갑산 캠퍼스, " + dept + "의 아침.",
                        "Slow ascending aerial drone over a modern Korean university campus at sunrise. " + droneSuffix),
                new CutBlueprint("전액장학금 · 핵심 강점", "전공 강의 · 멘토링", "캠퍼스 산책로 등교", "#264653", true,
                        primaryStrength + ", 학비 걱정 없어요.",
                        "교수님 밀착 멘토링으로 성장해요.",
                        "전액장학금 속에 등교하는 아침.",
                        "Inside a bright Korean university lecture hall, a professor mentors smiling students. " + characterSuffix),
                new CutBlueprint("첨단 실습 환경", "현장 실무 프로젝트", "도서관 · 자기주도 성장", "#1E4337", true,
                        "최신 실습실에서 실무를 키워요.",
                        "현장 장비로 직접 배우는 전공 수업.",
                        "도서관과 실습실에서 쌓는 내일.",
                        "Medium close-up in a high-tech Korean university lab with students collaborating. " + characterSuffix),
                new CutBlueprint("신축 기숙사 · 복지", "취업 · 공직 합격 로드맵", "동기들과 팀 프로젝트", "#2B3A4A", true,
                        "신축 기숙사와 취업 지원도 든든해요.",
                        "높은 공직·취업 합격률에 도전해요!",
                        "동기들과 꿈을 현실로 만드는 시간.",
                        "Smooth tracking shot of Korean university students walking by a clean campus dormitory. " + characterSuffix),
                new CutBlueprint("전공 특화 학생 생활", "생생한 캠퍼스 에너지", "따뜻한 캠퍼스 오후", "#4A3F35", true,
                        "면접 중심 선발로 잠재력을 봅니다.",
                        "성적 너머 나만의 강점으로 도전해요.",
                        "매일 새 가능성을 만나는 캠퍼스.",
                        "Cinematic shot of Korean university students smiling together on a sunlit campus lawn. " + characterSuffix),
                new CutBlueprint("모집 일정 · 지원 엔딩", "원서접수 행동 유도", "캠퍼스 파노라마 엔딩", "#0F3D75", true,
                        ctaLine,
                        truncate(cmd.title(), 12) + ", 지금 지원하세요.",
                        ctaLine,
                        "Korean university student smiles warmly toward the camera as it pulls back over campus. " + characterSuffix)
        );

        // 10~30초(2~6컷) 길이에 맞춰 오프닝(0)·엔딩(5)을 양 끝에 고정하고 핵심 중간 컷을 단계적으로 포함
        int[] selectedIndices = switch (cutCount) {
            case 2 -> new int[] {0, 5};
            case 3 -> new int[] {0, 2, 5};
            case 4 -> new int[] {0, 1, 2, 5};
            case 5 -> new int[] {0, 1, 2, 3, 5};
            default -> new int[] {0, 1, 2, 3, 4, 5};
        };

        List<ProposalVariantDto> variants = List.of(
                buildVariant(cmd.requestId(), ProposalCode.A,
                        manualParts.isEmpty() ? "공식 · 신뢰형" : "입력 대본 반영 · 공식형",
                        "연속 멀티샷(" + cmd.durationSec() + "초 · 5초 구간 " + cutCount + "개) · Kling 네이티브 음성 · 공식 안내" + toneTag,
                        blueprints, selectedIndices, manualParts, isTalking, isTwoPerson, isMale, isHighSchool, pronoun, voiceProfile, secondVoiceProfile, cmd.photos()),
                buildVariant(cmd.requestId(), ProposalCode.B,
                        isTwist ? "반전 스토리 · 드라마형" : "스토리 시나리오 · 드라마형",
                        "연속 멀티샷(" + cmd.durationSec() + "초 · " + (isTwist ? "호기심→반전 전개" : "기승전결 전개")
                                + (isTwoPerson ? " · 2인 대화" : "") + ") · Kling 네이티브 음성 · 캠퍼스 단편 스토리" + toneTag,
                        blueprints, selectedIndices, manualParts, isTalking, isTwoPerson, isMale, isHighSchool, pronoun, voiceProfile, secondVoiceProfile, cmd.photos()),
                buildVariant(cmd.requestId(), ProposalCode.C,
                        "시네마틱 · 미래비전형",
                        "연속 멀티샷(" + cmd.durationSec() + "초 · 5초 구간 " + cutCount + "개) · Kling 네이티브 음성 · 따뜻한 일상" + toneTag,
                        blueprints, selectedIndices, manualParts, isTalking, isTwoPerson, isMale, isHighSchool, pronoun, voiceProfile, secondVoiceProfile, cmd.photos())
        );

        return new ProposalPlanResult(variants, BigDecimal.ZERO.setScale(2));
    }

    // ==========================================================================
    // 3. S06 1차→2차 텍스트 수정 지시 반영 (스텁 및 Live LLM 실패 시 폴백)
    // ==========================================================================

    /**
     * LLM 호출 없이 사용자의 2차 수정 지시({@code revisionPrompt})를 2컷 이후 영문 연출에 결정적으로 반영합니다.
     *
     * <p>안전 처리 사항:
     * - 제어문자 제거 및 대괄호 치환으로 마커 구조 깨짐 방지
     * - 기존 {@code [Revision directive: ...]} 블록을 먼저 제거해 2차·3차 반복 수정 시 지시문이 누적되지 않도록 방지
     * - 1컷(캠퍼스 드론 오프닝)은 원형을 보존하고 2컷 이후 인물/전개 컷에만 수정 지시와 주인공 유지 플래그 부착</p>
     */
    @Override
    public List<ProposalSceneDto> reviseProposalScenes(RevisionCommand command) {
        List<ProposalSceneDto> base = command.existingScenes() == null ? List.of() : command.existingScenes();
        if (base.isEmpty() || command.revisionPrompt() == null || command.revisionPrompt().isBlank()) {
            return base;
        }
        String cleanedDir = command.revisionPrompt().replaceAll("[\\r\\n\\u0000-\\u001F\\u007F]+", " ")
                .replace('[', '(').replace(']', ')').trim();
        List<ProposalSceneDto> out = new ArrayList<>(base.size());
        for (ProposalSceneDto sc : base) {
            // 이전 수정 라운드에서 붙은 마커를 제거해 동일 마커가 중복 누적되지 않게 함
            String basePrompt = (sc.visualPromptEn() == null ? "" : sc.visualPromptEn())
                    .replaceAll("\\s*\\[Revision directive:[^\\]]*\\]", "").trim();
            String updatedPrompt = basePrompt;
            if (sc.sceneNo() > 1) {
                updatedPrompt = basePrompt + " [Revision directive: " + cleanedDir
                        + (command.keepProtagonist() ? "; preserve exact same protagonist face and outfit from v1" : "")
                        + "]";
            }
            out.add(new ProposalSceneDto(
                    sc.sceneNo(), sc.durationSec(), sc.timeRangeLabel(), sc.label(), sc.bg(),
                    sc.imageUrl(), sc.narrationKo(), updatedPrompt, sc.photoId()
            ));
        }
        return out;
    }

    // ==========================================================================
    // 4. 시안 컷 조립 · Kling 네이티브 1인/2인 화자 분리 · 참조 사진 매칭
    // ==========================================================================

    /**
     * 단일 시안(A/B/C)에 대해 선별된 컷 목록을 조립합니다.
     *
     * <p>핵심 처리:
     * - 인물이 등장하는 2컷 이후 발화 컷에는 Kling 네이티브 한국어 대사 지시문 주입
     * - 2인 대화형({@code isTwoPerson})이면 컷 번호 홀/짝으로 화자 A(수험생)·화자 B(선배)를 교대 지정하고
     *   {@code the other remains silent}를 명시해 Kling 동시 발화·립싱크 꼬임을 차단
     * - 첨부 사진 중 컷 맥락에 가장 잘 맞는 사진을 연속 중복 없이 매칭하며,
     *   강의실/실습실 사진({@code CLASSROOM_LAB})이면 부드러운 push-in zoom과 얕은 심도를 자동 보강</p>
     */
    private ProposalVariantDto buildVariant(
            Long requestId,
            ProposalCode code,
            String name,
            String tone,
            List<CutBlueprint> blueprints,
            int[] selectedIndices,
            List<String> manualParts,
            boolean isTalking,
            boolean isTwoPerson,
            boolean isMale,
            boolean isHighSchool,
            String pronoun,
            String voiceProfile,
            String secondVoiceProfile,
            List<PhotoContext> photos
    ) {
        List<ProposalSceneDto> scenes = new ArrayList<>();
        String prevPhotoId = null;
        for (int i = 0; i < selectedIndices.length; i++) {
            CutBlueprint bp = blueprints.get(selectedIndices[i]);
            String label = switch (code) {
                case A -> bp.labelA();
                case B -> bp.labelB();
                case C -> bp.labelC();
            };
            String defaultKo = switch (code) {
                case A -> bp.koA();
                case B -> bp.koB();
                case C -> bp.koC();
            };
            String narration = i < manualParts.size() ? manualParts.get(i) : defaultKo;
            String promptEn = bp.en();
            if (isTalking && bp.hasCharacter() && !narration.isBlank()) {
                String safeNarration = narration.replace("\"", "'").trim();
                if (isTwoPerson) {
                    // 2인 대화 화자 분리: 짝수 컷(2,4,6)은 수험생(Speaker A), 홀수 컷(3,5)은 선배(Speaker B)가 단독 발화
                    boolean seniorTurn = ((i + 1) % 2 == 1);
                    String activeSpeaker = seniorTurn ? "Speaker B (friendly university senior)" : "Speaker A (curious prospective student)";
                    String activeVoice = seniorTurn ? secondVoiceProfile : voiceProfile;
                    promptEn = promptEn + " Two Korean university students in natural conversation; " + activeSpeaker
                            + " says in Korean: \"" + safeNarration + "\" / " + activeVoice
                            + " / when one person is speaking, the other remains silent and listens attentively, precise lip sync, no subtitles.";
                } else {
                    String persona = isHighSchool
                            ? "Korean high school senior (" + (isMale ? "male" : "female") + ")"
                            : "Korean university student (" + (isMale ? "male" : "female") + ")";
                    promptEn = promptEn + " " + pronoun + " (" + persona + ") says in Korean, friendly tone: \""
                            + safeNarration + "\" / " + voiceProfile
                            + " / clear Korean speech, precise lip sync, one speaker only, no subtitles.";
                }
            }
            String range = String.format("00:%02d~00:%02d", i * CUT_SEC, (i + 1) * CUT_SEC);
            // 직전 컷과 동일한 사진이 연달아 배정되지 않도록 prevPhotoId를 함께 전달해 최적 사진 선택
            String matchedPhotoId = PromptChecklistSupport.resolveBestPhotoIdForCut(
                    i + 1, selectedIndices.length, label, narration, promptEn, null, prevPhotoId, photos);
            prevPhotoId = matchedPhotoId;
            String matchedImgUrl = null;
            String matchedTag = null;
            if (matchedPhotoId != null && photos != null) {
                for (PhotoContext p : photos) {
                    if (matchedPhotoId.equals(p.id())) {
                        matchedImgUrl = p.imageUrl();
                        matchedTag = p.sceneTag();
                        break;
                    }
                }
            }
            // 실제 강의실·실습실 참조 사진이 매칭된 컷은 인물 집중도를 높이기 위해 줌인·심도 연출 자동 추가
            if ("CLASSROOM_LAB".equalsIgnoreCase(matchedTag)) {
                promptEn = promptEn.replaceAll("[.\\s]+$", "")
                        + ", smooth slow camera push-in zoom toward the active student in medium close-up, shallow depth of field.";
            }
            scenes.add(new ProposalSceneDto(
                    i + 1, CUT_SEC, range, label, bp.bg(), matchedImgUrl, narration, promptEn, matchedPhotoId
            ));
        }
        String scopedId = "req-" + requestId + "-prop-" + code.name().toLowerCase();
        return new ProposalVariantDto(scopedId, code, name, tone, scenes);
    }

    /**
     * v6.0 Step 3 결제 전 $0 1클릭 스토리 자동 강화 (스텁/테스트용 결정적 구현):
     * 학과 스토리텔링 DNA 훅·중반 L-Cut 몰입 액션·무지 의상 앵커를 모든 컷에 일관 적용합니다.
     */
    @Override
    public List<ProposalSceneDto> boostProposalStory(StoryBoostCommand command) {
        List<ProposalSceneDto> existing = command.existingScenes() == null ? List.of() : command.existingScenes();
        if (existing.isEmpty()) {
            return existing;
        }
        CnsuDepartmentDnaCatalog.DepartmentDna dna = CnsuDepartmentDnaCatalog.resolve(command.dept());
        int cutCount = existing.size();
        List<ProposalSceneDto> out = new ArrayList<>(cutCount);
        String prevPhotoId = null;
        for (int i = 0; i < cutCount; i++) {
            ProposalSceneDto base = existing.get(i);
            int sceneNo = i + 1;
            String spk = (sceneNo == 1 || sceneNo == cutCount) ? "A" : "NARRATOR";
            String narr;
            if (sceneNo == 1) {
                narr = LiveScriptPlannerAdapter.clampKoreanNarration(dna.teenHookKo(), 24);
            } else if (sceneNo == cutCount) {
                narr = LiveScriptPlannerAdapter.clampKoreanNarration(
                        "2027 수시, 충남도립대 " + dna.deptName() + "에서 시작해요!", 24);
            } else {
                narr = (base.narrationKo() == null || base.narrationKo().contains("실무 중심 교육") || base.narrationKo().contains("꿈을 키워"))
                        ? LiveScriptPlannerAdapter.clampKoreanNarration(
                                "등록금 0원 공립대에서 " + dna.careerPayoffKo() + "에 도전해요!", 24)
                        : base.narrationKo();
            }
            String vis = "NARRATOR".equals(spk)
                    ? dna.signatureActionShotEn() + ", wearing " + dna.authenticWardrobeEn()
                            + ", without looking at the camera, off-screen voiceover"
                    : "Cinematic 85mm close-up of a young Korean university student wearing " + dna.authenticWardrobeEn()
                            + ", warm natural smile, generous clean upper headroom";
            String safeVis = LiveScriptPlannerAdapter.enforceVisualPromptSafety(
                    vis, command.aspectRatio(), true, "A".equals(spk), "She",
                    "young Korean female voice, bright and clear tone, standard Seoul accent", narr);
            String photoId = PromptChecklistSupport.resolveBestPhotoIdForCut(
                    sceneNo, cutCount, base.label(), narr, safeVis, base.photoId(), prevPhotoId, command.photos(), spk);
            prevPhotoId = photoId;
            out.add(new ProposalSceneDto(
                    sceneNo, base.durationSec(), base.timeRangeLabel(), base.label(), base.bg(),
                    base.imageUrl(), narr, safeVis, photoId, spk, null));
        }
        return out;
    }

    // ==========================================================================
    // 5. 수동 대본 분할 · 문자열 보조 유틸 · 표준 컷 블루프린트 레코드
    // ==========================================================================

    /**
     * 사용자가 {@link ScriptMode#MANUAL}로 직접 입력한 전체 대본을 어절(공백) 단위로 {@code count}개 컷에 고르게 나눕니다.
     * 남은 어절 수를 남은 컷 수로 올림 나눗셈({@code ceil})해 앞쪽 컷부터 균형 있게 배분합니다.
     */
    private static List<String> splitManualScript(String text, int count) {
        String[] words = text.split("\\s+");
        if (words.length <= count) {
            return List.of(words);
        }
        List<String> parts = new ArrayList<>();
        int cursor = 0;
        for (int i = 0; i < count && cursor < words.length; i++) {
            int remWords = words.length - cursor;
            int remSlots = count - i;
            int take = (int) Math.ceil((double) remWords / remSlots);
            StringBuilder sb = new StringBuilder();
            for (int j = 0; j < take && cursor < words.length; j++, cursor++) {
                if (!sb.isEmpty()) {
                    sb.append(' ');
                }
                sb.append(words[cursor]);
            }
            parts.add(sb.toString());
        }
        return parts;
    }

    private static String firstNonBlank(Map<String, List<String>> qa, String... keys) {
        if (qa == null) {
            return null;
        }
        for (String key : keys) {
            String v = firstNonBlank(qa.get(key));
            if (v != null) {
                return v;
            }
        }
        return null;
    }

    private static String firstNonBlank(List<String> values) {
        if (values == null) {
            return null;
        }
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return null;
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }

    /** A/B/C 각 시안의 컷 제목·배경색·인물 등장 여부·시안별 기본 한국어 대사·영문 베이스 프롬프트를 묶는 내부 블루프린트 */
    private record CutBlueprint(
            String labelA, String labelB, String labelC,
            String bg, boolean hasCharacter,
            String koA, String koB, String koC,
            String en
    ) {}
}
