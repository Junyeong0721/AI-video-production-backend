package kr.cnsu.shortsapi.ai.adapter;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import kr.cnsu.shortsapi.common.enums.ClarifyMode;
import kr.cnsu.shortsapi.request.dto.ClarifyQuestionDto;
import kr.cnsu.shortsapi.request.dto.ClarifyResponseDto;
import kr.cnsu.shortsapi.request.dto.PromptInterviewTurnDto;
import kr.cnsu.shortsapi.request.dto.PromptSlotStatusDto;

/**
 * 10개 세부 항목(4개 영역) 기반 다중 턴 프롬프트 완성도 평가 · 보완 질문 생성 · Kling 통합 프롬프트 조립 엔진 (v2.13).
 * - 로컬 결정적 모드(stub)와 로컬 GPU Ollama 모드(live) 모두 이 규격을 공유해 일관된 품질과 안전 가드를 보장합니다.
 */
public final class PromptChecklistSupport {

    public static final String SLOT_TARGET_AUDIENCE = "targetAudience";
    public static final String SLOT_KEY_STRENGTHS = "keyStrengths";
    public static final String SLOT_CALL_TO_ACTION = "callToAction";
    public static final String SLOT_CHARACTERS_OUTFIT = "charactersAndOutfit";
    public static final String SLOT_VOICE_DIALOGUE = "voiceAndDialogueStyle";
    public static final String SLOT_SCENE_LOCATIONS = "sceneFlowAndLocations";
    public static final String SLOT_LIGHTING_MOOD = "lightingAndMood";
    public static final String SLOT_CAMERA_WORK = "cameraWork";
    public static final String SLOT_FORMAT_BGM = "formatAndBgm";
    public static final String SLOT_SAFETY_COMPLIANCE = "safetyAndCompliance";

    private static final List<SlotSpec> SPECS = List.of(
            new SlotSpec(SLOT_TARGET_AUDIENCE, "PLAN", "타깃 시청자", true,
                    "예: 고3 수험생, 학부모, 특성화고·성인학습자",
                    "누구에게 말할 영상인지 정하면 말투와 정보 밀도가 정확해집니다.",
                    ClarifyMode.SINGLE, 1,
                    List.of("고3 수험생 (수시·정시)", "수험생 및 학부모", "특성화고 졸업예정자", "성인학습자·재직자")),
            new SlotSpec(SLOT_KEY_STRENGTHS, "PLAN", "핵심 소구점 · 팩트", true,
                    "예: 등록금 0원(전액장학금), 취업률, 국가자격증, 신축 기숙사",
                    "가장 강조할 학과·학교 강점을 1~3개 고르거나 직접 적어 주세요.",
                    ClarifyMode.MULTI, 3,
                    List.of("등록금 0원 (전액장학금)", "공직·취업 높은 합격률", "최신 실습실·장비", "신축 기숙사·면접 중심 선발")),
            new SlotSpec(SLOT_CALL_TO_ACTION, "PLAN", "영상 목적 · 마무리 행동 유도(CTA)", true,
                    "예: 2027 수시 원서접수 안내, 입학설명회 신청, 학과 홈페이지 확인",
                    "영상 마지막 5초에 시청자가 어떤 행동을 하길 원하시나요?",
                    ClarifyMode.SINGLE, 1,
                    List.of("2027 수시 원서접수 일정 강조", "입학처 홈페이지 확인 유도", "입시설명회·학과 체험 신청", "학과 브랜드 인지도 홍보")),
            new SlotSpec(SLOT_CHARACTERS_OUTFIT, "CAST_AUDIO", "등장인물 & 복장", true,
                    "예: 대학생(여) 과잠, 대학생(남) 실습복, 교수+학생, 인물 없이 캠퍼스 중심",
                    "주인공 구성과 복장을 정해 주세요. (고교 교복은 자동 금지됩니다)",
                    ClarifyMode.SINGLE, 1,
                    List.of("대학생(여) · 캐주얼 사복/과잠", "대학생(남) · 캐주얼 사복/과잠", "학과 특화 실습복 (조리·경찰·소방·실습가운)", "교수님+대학생 멘토링", "인물 없이 캠퍼스·실습 장비 중심")),
            new SlotSpec(SLOT_VOICE_DIALOGUE, "CAST_AUDIO", "말하는 방식 & 대사 톤 (Kling 네이티브)", true,
                    "예: 주인공 직접 말하기(밝고 활기찬 톤), 1컷 전경 무음 + 본론 대사",
                    "Kling 네이티브 한국어 음성 연출 방식과 말투를 골라 주세요.",
                    ClarifyMode.SINGLE, 1,
                    List.of("1컷 전경 무음 + 본론 주인공 직접 말하기 (밝고 경쾌한 톤)", "주인공 직접 말하기 · 신뢰감 있는 공식 안내 톤", "친근한 선배 브이로그 · 따뜻한 대화 톤", "대사 최소화 · 캠퍼스 분위기 및 자막 중심")),
            new SlotSpec(SLOT_SCENE_LOCATIONS, "VISUAL", "장면 흐름 · 공간 & 사진 활용", true,
                    "예: 캠퍼스 드론 오프닝 → 실습실 → 강의실/기숙사 → 잔디밭 엔딩",
                    "영상이 어떤 공간 순서로 전개되면 좋을까요?",
                    ClarifyMode.SINGLE, 1,
                    List.of("캠퍼스 드론 오프닝 → 첨단 실습실 → 학생 생활·엔딩", "실습실 현장 클로즈업 → 교수 멘토링 → 원서접수 엔딩", "캠퍼스 등교길 → 도서관·기숙사 → 잔디밭 인터뷰", "업로드한 캠퍼스·실습실 사진 순서 중심 구성")),
            new SlotSpec(SLOT_LIGHTING_MOOD, "VISUAL", "조명 · 시간대 · 색감 분위기", false,
                    "예: 따뜻한 골든아워 아침 햇살, 맑은 낮 자연광, 세련된 실습실 조명",
                    "전체 컷에 통일할 시간대와 색감 톤을 선택해 주세요.",
                    ClarifyMode.SINGLE, 1,
                    List.of("따뜻한 골든아워 아침 햇살 (시네마틱)", "청량하고 맑은 낮 자연광", "모던하고 세련된 실내 실습실 조명", "캠퍼스 저녁 감성·축제 조명")),
            new SlotSpec(SLOT_CAMERA_WORK, "VISUAL", "카메라 구도 · 움직임", false,
                    "예: 드론 상승 → 트래킹 샷 → 실습 손동작 클로즈업 → 줌아웃 엔딩",
                    "선호하는 카메라 움직임 스타일을 골라 주세요.",
                    ClarifyMode.SINGLE, 1,
                    List.of("드론 오프닝 + 부드러운 짐벌 트래킹 + 줌아웃 엔딩", "인물 아이레벨 미디엄샷 + 실습 클로즈업 중심", "빠른 컷 전환의 트렌디 숏폼 무빙", "안정적인 고정/슬로우 팬 공식 홍보 스타일")),
            new SlotSpec(SLOT_FORMAT_BGM, "SPEC_SAFETY", "포맷 · 길이 · BGM 규격", true,
                    "1단계 제작 설정에서 자동 반영", "", ClarifyMode.SINGLE, 1, List.of()),
            new SlotSpec(SLOT_SAFETY_COMPLIANCE, "SPEC_SAFETY", "금지 규칙 & AI 기본법 표기", true,
                    "교복·깨진문자·로고 금지 및 2026 AI 기본법 표기 자동 반영", "", ClarifyMode.SINGLE, 1, List.of())
    );

    private PromptChecklistSupport() {}

    /**
     * 10슬롯 코칭(voiceAndDialogueStyle / charactersAndOutfit) 및 레거시 q4/q5 답변에서
     * Kling 네이티브 한국어 대사(말하는 영상) 활성화 여부를 단일 규칙으로 판별합니다 (QA11 P1-4).
     * - "1컷 전경 무음 + 본론 주인공 직접 말하기"처럼 1컷 무음 문구와 직접 말하기가 공존하는 기본 프리셋을 정확히 true로 판별합니다.
     */
    public static boolean isTalkingVoicePreference(String voiceAns, String charAns, boolean defaultWhenMissing) {
        if (charAns != null && (charAns.contains("인물 없") || charAns.contains("장비 중심"))) {
            return false;
        }
        if (voiceAns == null || voiceAns.isBlank()) {
            return defaultWhenMissing;
        }
        String v = voiceAns.trim();
        if (v.startsWith("아니오")
                || v.contains("대사 최소화")
                || v.contains("BGM만")
                || v.contains("무음만")
                || v.contains("무음 전용")
                || v.contains("자막 중심")) {
            return false;
        }
        if (v.contains("직접 말")
                || v.contains("직접 설명")
                || v.contains("주인공")
                || v.contains("대화")
                || v.contains("인터뷰")
                || v.contains("브이로그")
                || v.contains("안내 톤")
                || v.contains("음성")
                || v.startsWith("예")) {
            return true;
        }
        if (v.contains("무음")) {
            return false;
        }
        return true;
    }

    public static Map<String, String> inferBaseSlots(ScriptPlannerAdapter.ClarifyCommand cmd) {
        Map<String, String> slots = new LinkedHashMap<>();
        if (cmd.currentSlots() != null) {
            for (Map.Entry<String, String> entry : cmd.currentSlots().entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null && !entry.getValue().isBlank()) {
                    slots.put(entry.getKey().trim(), entry.getValue().trim());
                }
            }
        }

        StringBuilder corpus = new StringBuilder();
        appendText(corpus, cmd.title());
        appendText(corpus, cmd.purpose());
        appendText(corpus, cmd.draftPrompt());
        if (cmd.conversation() != null) {
            for (PromptInterviewTurnDto turn : cmd.conversation()) {
                if (turn != null && "user".equalsIgnoreCase(turn.role())) {
                    appendText(corpus, turn.content());
                }
            }
        }
        String text = corpus.toString();
        String lower = text.toLowerCase(Locale.ROOT);

        // 1. 타깃 시청자 추론
        if (!hasValue(slots, SLOT_TARGET_AUDIENCE)) {
            if (containsAny(lower, "성인학습자", "만학도", "재직자", "직장인")) {
                slots.put(SLOT_TARGET_AUDIENCE, "성인학습자·재직자");
            } else if (containsAny(lower, "특성화고", "직업계고")) {
                slots.put(SLOT_TARGET_AUDIENCE, "특성화고 졸업예정자");
            } else if (containsAny(lower, "학부모", "부모님")) {
                slots.put(SLOT_TARGET_AUDIENCE, "수험생 및 학부모");
            } else if (containsAny(lower, "고3", "수험생", "수시", "정시", "신입생", "고등학생")) {
                slots.put(SLOT_TARGET_AUDIENCE, "고3 수험생 (수시·정시)");
            }
        }

        // 2. 핵심 소구점 · 팩트 추론 (첨부문서 팩트 + 텍스트 키워드)
        if (!hasValue(slots, SLOT_KEY_STRENGTHS)) {
            List<String> found = new ArrayList<>();
            if (cmd.documentFacts() != null && !cmd.documentFacts().isEmpty()) {
                for (int i = 0; i < Math.min(3, cmd.documentFacts().size()); i++) {
                    String f = cmd.documentFacts().get(i);
                    if (f != null && !f.isBlank()) {
                        found.add(f.trim());
                    }
                }
            }
            if (found.isEmpty()) {
                if (containsAny(lower, "장학금", "등록금", "무상", "0원")) found.add("등록금 0원 (전액장학금)");
                if (containsAny(lower, "취업", "공무원", "공직", "합격")) found.add("공직·취업 높은 합격률");
                if (containsAny(lower, "실습", "장비", "최신", "실험실")) found.add("최신 실습실·장비");
                if (containsAny(lower, "기숙사", "생활관", "면접")) found.add("신축 기숙사·면접 중심 선발");
            }
            if (!found.isEmpty()) {
                slots.put(SLOT_KEY_STRENGTHS, String.join(", ", found));
            }
        }

        // 3. 영상 목적 · CTA 추론
        if (!hasValue(slots, SLOT_CALL_TO_ACTION)) {
            if (containsAny(lower, "설명회", "체험", "오픈캠퍼스", "박람회")) {
                slots.put(SLOT_CALL_TO_ACTION, "입시설명회·학과 체험 신청");
            } else if (containsAny(lower, "원서", "모집", "지원하세요", "수시", "정시")) {
                slots.put(SLOT_CALL_TO_ACTION, "2027 수시 원서접수 일정 강조");
            } else if (containsAny(lower, "홈페이지", "입학처")) {
                slots.put(SLOT_CALL_TO_ACTION, "입학처 홈페이지 확인 유도");
            }
        }

        // 4. 등장인물 & 복장 추론
        if (!hasValue(slots, SLOT_CHARACTERS_OUTFIT)) {
            if (containsAny(lower, "인물 없", "풍경만", "배경만", "장비 중심")) {
                slots.put(SLOT_CHARACTERS_OUTFIT, "인물 없이 캠퍼스·실습 장비 중심");
            } else if (containsAny(lower, "조리복", "제복", "실습복", "가운", "유니폼")) {
                slots.put(SLOT_CHARACTERS_OUTFIT, "학과 특화 실습복 (조리·경찰·소방·실습가운)");
            } else if (containsAny(lower, "교수", "멘토링")) {
                slots.put(SLOT_CHARACTERS_OUTFIT, "교수님+대학생 멘토링");
            } else if (containsAny(lower, "남학생", "대학생(남)", "남자 학생", "남성")) {
                slots.put(SLOT_CHARACTERS_OUTFIT, "대학생(남) · 캐주얼 사복/과잠");
            } else if (containsAny(lower, "여학생", "대학생(여)", "여자 학생", "여성", "과잠", "사복", "대학생")) {
                slots.put(SLOT_CHARACTERS_OUTFIT, "대학생(여) · 캐주얼 사복/과잠");
            }
        }

        // 5. 말하는 방식 & 대사 톤 (Kling 네이티브) 추론
        if (!hasValue(slots, SLOT_VOICE_DIALOGUE)) {
            if (containsAny(lower, "브이로그", "선배", "친근")) {
                slots.put(SLOT_VOICE_DIALOGUE, "친근한 선배 브이로그 · 따뜻한 대화 톤");
            } else if (containsAny(lower, "직접 말", "립싱크", "인터뷰", "대사", "경쾌", "활기")) {
                slots.put(SLOT_VOICE_DIALOGUE, "1컷 전경 무음 + 본론 주인공 직접 말하기 (밝고 경쾌한 톤)");
            } else if (containsAny(lower, "공식", "신뢰", "차분", "안내")) {
                slots.put(SLOT_VOICE_DIALOGUE, "주인공 직접 말하기 · 신뢰감 있는 공식 안내 톤");
            } else if (containsAny(lower, "자막 중심", "대사 없", "무음")) {
                slots.put(SLOT_VOICE_DIALOGUE, "대사 최소화 · 캠퍼스 분위기 및 자막 중심");
            }
        }

        // 6. 장면 흐름 · 공간 & 사진 활용 추론
        if (!hasValue(slots, SLOT_SCENE_LOCATIONS)) {
            if (cmd.photoCount() > 0 && containsAny(lower, "사진", "참고 이미지")) {
                slots.put(SLOT_SCENE_LOCATIONS, "업로드한 캠퍼스·실습실 사진(" + cmd.photoCount() + "장) 중심 구성");
            } else if (containsAny(lower, "드론", "실습실", "강의실", "잔디", "캠퍼스", "기숙사", "도서관")) {
                slots.put(SLOT_SCENE_LOCATIONS, "캠퍼스 드론 오프닝 → 첨단 실습실 → 학생 생활·엔딩"
                        + (cmd.photoCount() > 0 ? " (참조 사진 " + cmd.photoCount() + "장 매핑)" : ""));
            }
        }

        // 7. 조명 · 시간대 · 색감 분위기 추론
        if (!hasValue(slots, SLOT_LIGHTING_MOOD)) {
            if (containsAny(lower, "골든아워", "아침", "해 뜨", "따뜻한 햇살", "노을")) {
                slots.put(SLOT_LIGHTING_MOOD, "따뜻한 골든아워 아침 햇살 (시네마틱)");
            } else if (containsAny(lower, "저녁", "야간", "축제", "전구")) {
                slots.put(SLOT_LIGHTING_MOOD, "캠퍼스 저녁 감성·축제 조명");
            } else if (containsAny(lower, "블루", "파란 조명", "모던", "세련", "실내 조명")) {
                slots.put(SLOT_LIGHTING_MOOD, "모던하고 세련된 실내 실습실 조명");
            } else if (containsAny(lower, "맑은", "자연광", "밝고", "청량")) {
                slots.put(SLOT_LIGHTING_MOOD, "청량하고 맑은 낮 자연광");
            }
        }

        // 8. 카메라 구도 · 움직임 추론
        if (!hasValue(slots, SLOT_CAMERA_WORK)) {
            if (containsAny(lower, "드론", "항공", "트래킹", "짐벌", "줌아웃")) {
                slots.put(SLOT_CAMERA_WORK, "드론 오프닝 + 부드러운 짐벌 트래킹 + 줌아웃 엔딩");
            } else if (containsAny(lower, "클로즈업", "미디엄", "인터뷰 샷")) {
                slots.put(SLOT_CAMERA_WORK, "인물 아이레벨 미디엄샷 + 실습 클로즈업 중심");
            } else if (containsAny(lower, "빠른", "숏폼", "역동", "트렌디")) {
                slots.put(SLOT_CAMERA_WORK, "빠른 컷 전환의 트렌디 숏폼 무빙");
            }
        }

        // 9. 포맷 · 길이 · BGM (Step 1 설정 자동 충족)
        String aspect = nonBlankOr(cmd.aspectRatio(), "16:9");
        String res = nonBlankOr(cmd.resolution(), "720p");
        String bgm = nonBlankOr(cmd.bgmPreset(), "campus_bright");
        slots.put(SLOT_FORMAT_BGM, aspect + " · " + cmd.durationSec() + "초(5초×"
                + (cmd.durationSec() == 15 ? 3 : cmd.durationSec() == 20 ? 4 : 6) + "컷) · " + res + " · BGM(" + bgm + ")");

        // 10. 금지 규칙 & AI 기본법 표기 (자동 충족)
        String subStyle = nonBlankOr(cmd.subtitleStyle(), "clean_white");
        slots.put(SLOT_SAFETY_COMPLIANCE, "교복·깨진문자·로고 금지 자동 주입 · 자막(" + subStyle + ") · 2026 AI 기본법 제31조 표기");

        if (cmd.autoFillRemaining()) {
            fillDefaultsForRemaining(slots, cmd);
        }

        return slots;
    }

    public static void fillDefaultsForRemaining(Map<String, String> slots, ScriptPlannerAdapter.ClarifyCommand cmd) {
        String dept = nonBlankOr(cmd.dept(), "충남도립대학교");
        slots.putIfAbsent(SLOT_TARGET_AUDIENCE, "고3 수험생 (수시·정시)");
        if (!hasValue(slots, SLOT_KEY_STRENGTHS)) {
            slots.put(SLOT_KEY_STRENGTHS, "등록금 0원 (전액장학금), 최신 실습실·취업 지원");
        }
        slots.putIfAbsent(SLOT_CALL_TO_ACTION, "2027 수시 원서접수 일정 강조");
        slots.putIfAbsent(SLOT_CHARACTERS_OUTFIT, inferDefaultOutfitForDept(dept));
        slots.putIfAbsent(SLOT_VOICE_DIALOGUE, "1컷 전경 무음 + 본론 주인공 직접 말하기 (밝고 경쾌한 톤)");
        slots.putIfAbsent(SLOT_SCENE_LOCATIONS, "캠퍼스 드론 오프닝 → " + dept + " 첨단 실습실 → 학생 생활·엔딩"
                + (cmd.photoCount() > 0 ? " (참조 사진 " + cmd.photoCount() + "장 활용)" : ""));
        slots.putIfAbsent(SLOT_LIGHTING_MOOD, "따뜻한 골든아워 아침 햇살 (시네마틱)");
        slots.putIfAbsent(SLOT_CAMERA_WORK, "드론 오프닝 + 부드러운 짐벌 트래킹 + 줌아웃 엔딩");
    }

    public static ClarifyResponseDto buildResponse(
            ScriptPlannerAdapter.ClarifyCommand cmd,
            Map<String, String> resolvedSlots,
            String customAssistantMessage,
            List<ClarifyQuestionDto> customQuestions,
            int maxTurns
    ) {
        int safeMaxTurns = Math.max(2, Math.min(8, maxTurns));
        int userTurns = 0;
        if (cmd.conversation() != null) {
            for (PromptInterviewTurnDto t : cmd.conversation()) {
                if (t != null && "user".equalsIgnoreCase(t.role())) {
                    userTurns++;
                }
            }
        }
        int currentTurn = Math.min(safeMaxTurns, userTurns + 1);

        List<PromptSlotStatusDto> slotStatuses = new ArrayList<>();
        List<SlotSpec> missingRequired = new ArrayList<>();
        List<SlotSpec> missingOptional = new ArrayList<>();
        int filledCount = 0;

        for (SlotSpec spec : SPECS) {
            String val = resolvedSlots.get(spec.key());
            boolean filled = val != null && !val.isBlank();
            if (filled) {
                filledCount++;
            } else if (spec.required()) {
                missingRequired.add(spec);
            } else {
                missingOptional.add(spec);
            }
            slotStatuses.add(new PromptSlotStatusDto(
                    spec.key(),
                    spec.category(),
                    spec.label(),
                    spec.required(),
                    filled,
                    filled ? val.trim() : "",
                    spec.hint()
            ));
        }

        int completionScore = (int) Math.round((filledCount * 100.0) / SPECS.size());
        boolean ready = missingRequired.isEmpty() || cmd.autoFillRemaining() || currentTurn >= safeMaxTurns;

        // 이번 턴에 집중적으로 물어볼 부족 항목 1~2개 생성 (또는 커스텀 LLM 질문 우선 사용)
        List<ClarifyQuestionDto> nextQuestions = new ArrayList<>();
        if (customQuestions != null && !customQuestions.isEmpty()) {
            nextQuestions.addAll(customQuestions);
        } else {
            List<SlotSpec> prioritized = new ArrayList<>(missingRequired);
            prioritized.addAll(missingOptional);
            int limit = Math.min(2, prioritized.size());
            for (int i = 0; i < limit; i++) {
                SlotSpec s = prioritized.get(i);
                nextQuestions.add(new ClarifyQuestionDto(
                        s.key(),
                        s.label() + " — " + s.questionPrompt(),
                        s.mode(),
                        s.maxSelect(),
                        s.mode() == ClarifyMode.MULTI ? "최대 " + s.maxSelect() + "개 선택 또는 직접 입력" : "1개 선택 또는 직접 입력",
                        s.options()
                ));
            }
        }

        String assistantMessage = (customAssistantMessage != null && !customAssistantMessage.isBlank())
                ? customAssistantMessage.trim()
                : buildDefaultAssistantMessage(cmd, filledCount, SPECS.size(), missingRequired, missingOptional, ready);

        String refinedPreview = buildRefinedPromptPreview(cmd, resolvedSlots);
        List<String> facts = cmd.documentFacts() == null ? List.of() : cmd.documentFacts();
        String extractedSummary = facts.isEmpty()
                ? assistantMessage
                : "첨부 문서에서 핵심 정보 " + facts.size() + "건을 추출했습니다. " + assistantMessage;

        return new ClarifyResponseDto(
                extractedSummary,
                facts,
                nextQuestions,
                currentTurn,
                safeMaxTurns,
                completionScore,
                ready,
                assistantMessage,
                slotStatuses,
                refinedPreview
        );
    }

    public static String buildRefinedPromptPreview(
            ScriptPlannerAdapter.ClarifyCommand cmd,
            Map<String, String> slots
    ) {
        String dept = nonBlankOr(cmd.dept(), "충남도립대학교");
        String title = nonBlankOr(cmd.title(), "입시 홍보영상");
        StringBuilder sb = new StringBuilder();
        sb.append("[Kling 4.0 네이티브 한국어 음성 통합 프롬프트 초안]\n");
        sb.append("• 주제/학과: ").append(dept).append(" — ").append(title).append("\n");
        sb.append("• 규격: ").append(slots.getOrDefault(SLOT_FORMAT_BGM, cmd.durationSec() + "초")).append("\n");
        if (hasValue(slots, SLOT_TARGET_AUDIENCE)) {
            sb.append("• 타깃: ").append(slots.get(SLOT_TARGET_AUDIENCE)).append("\n");
        }
        if (hasValue(slots, SLOT_KEY_STRENGTHS)) {
            sb.append("• 핵심 강점: ").append(slots.get(SLOT_KEY_STRENGTHS)).append("\n");
        }
        if (hasValue(slots, SLOT_CHARACTERS_OUTFIT)) {
            sb.append("• 인물/복장: ").append(slots.get(SLOT_CHARACTERS_OUTFIT)).append("\n");
        }
        if (hasValue(slots, SLOT_VOICE_DIALOGUE)) {
            sb.append("• Kling 음성/톤: ").append(slots.get(SLOT_VOICE_DIALOGUE)).append(" (컷당 공백제외 ≤21자)\n");
        }
        if (hasValue(slots, SLOT_SCENE_LOCATIONS)) {
            sb.append("• 장면 흐름: ").append(slots.get(SLOT_SCENE_LOCATIONS)).append("\n");
        }
        if (hasValue(slots, SLOT_LIGHTING_MOOD)) {
            sb.append("• 조명/색감: ").append(slots.get(SLOT_LIGHTING_MOOD)).append("\n");
        }
        if (hasValue(slots, SLOT_CAMERA_WORK)) {
            sb.append("• 카메라 연출: ").append(slots.get(SLOT_CAMERA_WORK)).append("\n");
        }
        if (hasValue(slots, SLOT_CALL_TO_ACTION)) {
            sb.append("• 마무리 CTA: ").append(slots.get(SLOT_CALL_TO_ACTION)).append("\n");
        }
        if (cmd.photos() != null && !cmd.photos().isEmpty()) {
            sb.append("• 첨부 참조 사진(").append(cmd.photos().size()).append("장 · Kling @ref 연동):\n");
            int idx = 1;
            for (ScriptPlannerAdapter.PhotoContext p : cmd.photos()) {
                sb.append("   ").append(idx++).append(") ")
                        .append(nonBlankOr(p.name(), "참조 사진"))
                        .append(" [").append(sceneTagLabelKo(p.sceneTag())).append("]");
                if (p.description() != null && !p.description().isBlank()) {
                    sb.append(" — ").append(p.description().trim());
                }
                sb.append("\n");
            }
        }
        sb.append("• 안전 규칙: ").append(slots.getOrDefault(SLOT_SAFETY_COMPLIANCE, "교복·문자·로고 금지 + AI 기본법 표기"));
        return sb.toString();
    }

    public static String sceneTagLabelKo(String sceneTag) {
        if (sceneTag == null || sceneTag.isBlank()) {
            return "일반 참조";
        }
        return switch (sceneTag.trim().toUpperCase(Locale.ROOT)) {
            case "CAMPUS_AERIAL" -> "캠퍼스 전경(드론)";
            case "CLASSROOM_LAB" -> "강의실·실습실";
            case "FACILITY" -> "기숙사·시설";
            case "CHARACTER" -> "등장인물(선배)";
            case "EVENT" -> "행사·특강";
            default -> "일반 참조";
        };
    }

    /** LLM 프롬프트에 첨부된 실제 캠퍼스·강의실 사진 목록과 설명을 읽기 쉽게 직렬화합니다 (v2.16). */
    public static String formatPhotoContextBlock(List<ScriptPlannerAdapter.PhotoContext> photos) {
        if (photos == null || photos.isEmpty()) {
            return "(첨부된 참조 사진 없음)";
        }
        StringBuilder sb = new StringBuilder();
        int idx = 1;
        for (ScriptPlannerAdapter.PhotoContext p : photos) {
            if (p == null) {
                continue;
            }
            sb.append("[").append(idx++).append("] id=").append(nonBlankOr(p.id(), "photo-" + idx))
                    .append(" | 역할: ").append(sceneTagLabelKo(p.sceneTag()))
                    .append(" | 이름: ").append(nonBlankOr(p.name(), "사진"));
            if (p.description() != null && !p.description().isBlank()) {
                sb.append(" | 설명: ").append(p.description().trim());
            }
            sb.append("\n");
        }
        return sb.toString().trim();
    }

    /**
     * 15·20·30초(3/4/6컷) 시안 생성 시 컷 위치와 장면 문맥에 가장 잘 맞는 첨부 사진 ID를 자동 매핑합니다 (v2.16).
     * - 1컷(오프닝): 캠퍼스 전경 1번 우선
     * - 마지막 컷(엔딩): 캠퍼스 전경 2번(있을 때) → 인물 사진 → 캠퍼스 전경 1번
     * - 본론 컷(2~5컷): 강의실·실습실 / 기숙사·시설 / 행사·특강 태그 및 장면 키워드 기반 순환 배정
     */
    public static String inferAutoPhotoIdForCut(
            int sceneNo,
            int cutCount,
            String label,
            String narrationKo,
            String visualPromptEn,
            List<ScriptPlannerAdapter.PhotoContext> photos
    ) {
        if (photos == null || photos.isEmpty()) {
            return null;
        }
        List<ScriptPlannerAdapter.PhotoContext> aerials = new ArrayList<>();
        List<ScriptPlannerAdapter.PhotoContext> labs = new ArrayList<>();
        List<ScriptPlannerAdapter.PhotoContext> facilities = new ArrayList<>();
        List<ScriptPlannerAdapter.PhotoContext> characters = new ArrayList<>();
        List<ScriptPlannerAdapter.PhotoContext> events = new ArrayList<>();
        List<ScriptPlannerAdapter.PhotoContext> others = new ArrayList<>();

        for (ScriptPlannerAdapter.PhotoContext p : photos) {
            if (p == null || p.id() == null || p.id().isBlank()) {
                continue;
            }
            String tag = inferEffectiveTag(p);
            switch (tag) {
                case "CAMPUS_AERIAL" -> aerials.add(p);
                case "CLASSROOM_LAB" -> labs.add(p);
                case "FACILITY" -> facilities.add(p);
                case "CHARACTER" -> characters.add(p);
                case "EVENT" -> events.add(p);
                default -> others.add(p);
            }
        }

        // 1컷 오프닝: 캠퍼스 항공 전경 최우선
        if (sceneNo == 1) {
            if (!aerials.isEmpty()) return aerials.get(0).id();
            if (!facilities.isEmpty()) return facilities.get(0).id();
            return photos.get(0).id();
        }
        // 마지막 컷 엔딩: 두 번째 캠퍼스 전경(예: 여름 본관) → 등장인물 → 첫 번째 캠퍼스 전경
        if (sceneNo >= cutCount) {
            if (aerials.size() >= 2) return aerials.get(1).id();
            if (!characters.isEmpty()) return characters.get(0).id();
            if (!aerials.isEmpty()) return aerials.get(0).id();
            if (!labs.isEmpty()) return labs.get(labs.size() - 1).id();
            return photos.get(photos.size() - 1).id();
        }

        // 본론 컷 (2 .. cutCount-1): 장면 문맥 + 역할 태그 매칭
        String ctx = ((label == null ? "" : label) + " "
                + (narrationKo == null ? "" : narrationKo) + " "
                + (visualPromptEn == null ? "" : visualPromptEn)).toLowerCase(Locale.ROOT);
        int middleIdx = Math.max(0, sceneNo - 2);

        if (containsAny(ctx, "기숙사", "생활관", "도서관", "복지", "dormitory", "library", "facility")) {
            if (!facilities.isEmpty()) return facilities.get(middleIdx % facilities.size()).id();
        }
        if (containsAny(ctx, "특강", "행사", "설명회", "세미나", "event", "seminar")) {
            if (!events.isEmpty()) return events.get(middleIdx % events.size()).id();
            if (!labs.isEmpty()) return labs.get(middleIdx % labs.size()).id();
        }
        if (containsAny(ctx, "실습", "강의", "컴퓨터", "게임", "iot", "아두이노", "코딩", "프로젝트",
                "lab", "classroom", "lecture", "monitor", "workstation", "kitchen", "coding")) {
            if (!labs.isEmpty()) return labs.get(middleIdx % labs.size()).id();
        }
        if (containsAny(ctx, "캠퍼스", "전경", "산책", "잔디", "드론", "campus", "lawn", "aerial")) {
            if (!aerials.isEmpty()) return aerials.get(middleIdx % aerials.size()).id();
        }

        // 태그 기반 기본 순환 (2~3컷: 강의실·실습실 우선, 4컷: 시설/행사, 5컷: 인물/캠퍼스)
        if (!labs.isEmpty() && middleIdx < Math.max(2, labs.size())) {
            return labs.get(middleIdx % labs.size()).id();
        }
        if (!facilities.isEmpty()) {
            return facilities.get(middleIdx % facilities.size()).id();
        }
        if (!events.isEmpty()) {
            return events.get(middleIdx % events.size()).id();
        }
        if (!labs.isEmpty()) {
            return labs.get(middleIdx % labs.size()).id();
        }
        if (!characters.isEmpty()) {
            return characters.get(0).id();
        }
        if (!others.isEmpty()) {
            return others.get(middleIdx % others.size()).id();
        }
        return !aerials.isEmpty() ? aerials.get(middleIdx % aerials.size()).id() : photos.get(0).id();
    }

    private static String inferEffectiveTag(ScriptPlannerAdapter.PhotoContext p) {
        if (p.sceneTag() != null && !p.sceneTag().isBlank()) {
            return p.sceneTag().trim().toUpperCase(Locale.ROOT);
        }
        String text = ((p.name() == null ? "" : p.name()) + " "
                + (p.description() == null ? "" : p.description()) + " "
                + (p.imageUrl() == null ? "" : p.imageUrl())).toLowerCase(Locale.ROOT);
        if (containsAny(text, "전경", "항공", "캠퍼스", "본관", "campus", "aerial")) {
            return "CAMPUS_AERIAL";
        }
        if (containsAny(text, "실습", "강의실", "컴퓨터", "게임", "iot", "아두이노", "조리", "lab", "lecture")) {
            return "CLASSROOM_LAB";
        }
        if (containsAny(text, "기숙사", "도서관", "생활관", "dormitory", "library")) {
            return "FACILITY";
        }
        if (containsAny(text, "선배", "인물", "모델", "주인공", "학생 얼굴", "portrait")) {
            return "CHARACTER";
        }
        if (containsAny(text, "특강", "행사", "축제", "설명회", "event")) {
            return "EVENT";
        }
        return "";
    }

    private static String buildDefaultAssistantMessage(
            ScriptPlannerAdapter.ClarifyCommand cmd,
            int filledCount,
            int total,
            List<SlotSpec> missingRequired,
            List<SlotSpec> missingOptional,
            boolean ready
    ) {
        String photoNote = "";
        if (cmd.photos() != null && !cmd.photos().isEmpty()) {
            String names = cmd.photos().stream()
                    .limit(3)
                    .map(p -> "'" + nonBlankOr(p.name(), "참조 사진") + "'")
                    .reduce((a, b) -> a + ", " + b)
                    .orElse("");
            photoNote = " 첨부하신 사진 " + cmd.photos().size() + "장(" + names + ")을 컷별 Kling 참조 이미지로 자동 반영해 구성합니다.";
        }
        if (ready && missingOptional.isEmpty()) {
            return "10개 항목이 모두 구체화되었습니다!" + photoNote + " 아래 완성 프롬프트를 확인하고 바로 3가지 시안·Kling 영상 제작으로 넘어가실 수 있습니다.";
        }
        if (ready) {
            String optNames = missingOptional.stream().map(SlotSpec::label).reduce((a, b) -> a + ", " + b).orElse("");
            return "필수 항목이 모두 채워져 바로 제작할 수 있습니다 (" + filledCount + "/" + total
                    + ")." + photoNote + " 선택 항목(" + optNames + ")까지 더 다듬거나 바로 시안을 만들어 보세요.";
        }
        String reqNames = missingRequired.stream().limit(2).map(SlotSpec::label).reduce((a, b) -> a + ", " + b).orElse("");
        return "현재 프롬프트 완성도 " + filledCount + "/" + total + "입니다." + photoNote
                + " Kling 영상 퀄리티를 높이기 위해 [" + reqNames + "] 부분을 먼저 구체화해 볼까요?";
    }

    private static String inferDefaultOutfitForDept(String dept) {
        if (dept.contains("호텔") || dept.contains("조리")) {
            return "대학생(여) · 깔끔한 조리복·실습복 (고교 교복 금지)";
        }
        if (dept.contains("경찰") || dept.contains("소방")) {
            return "대학생(남/여) · 학과 실습복·과잠 (고교 교복 금지)";
        }
        if (dept.contains("작업치료") || dept.contains("뷰티")) {
            return "대학생(여) · 학과 실습 가운·과잠 (고교 교복 금지)";
        }
        return "대학생(여) · 캐주얼 사복/과잠 (고교 교복 금지)";
    }

    private static boolean hasValue(Map<String, String> map, String key) {
        String v = map.get(key);
        return v != null && !v.isBlank();
    }

    private static boolean containsAny(String haystack, String... needles) {
        for (String n : needles) {
            if (haystack.contains(n.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private static void appendText(StringBuilder sb, String s) {
        if (s != null && !s.isBlank()) {
            if (!sb.isEmpty()) {
                sb.append('\n');
            }
            sb.append(s.trim());
        }
    }

    private static String nonBlankOr(String s, String fallback) {
        return (s == null || s.isBlank()) ? fallback : s.trim();
    }

    public record SlotSpec(
            String key,
            String category,
            String label,
            boolean required,
            String hint,
            String questionPrompt,
            ClarifyMode mode,
            int maxSelect,
            List<String> options
    ) {}
}
