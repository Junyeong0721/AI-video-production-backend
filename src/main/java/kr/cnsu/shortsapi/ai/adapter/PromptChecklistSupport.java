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
 *
 * <p>영상 제작 파이프라인의 앞단(1~2단계 프롬프트 코칭 및 3가지 시안 기획)에서 공통 기준으로 동작합니다.
 * <ul>
 *   <li>연결 구성요소: {@code StubScriptPlannerAdapter}(결정적 로컬 모드)와
 *       {@code LiveScriptPlannerAdapter}(로컬 GPU Ollama 모드)가 이 클래스를 공유해
 *       모드와 무관하게 동일한 10슬롯 규격·음성 판별·사진 매핑 품질을 보장합니다.</li>
 *   <li>프론트엔드 연계: {@link ClarifyResponseDto}를 생성해 코칭 화면의 완성도(%) 게이지,
 *       선택형/직접입력 질문 카드, 실시간 Kling 프롬프트 초안 미리보기를 구동합니다.</li>
 *   <li>Kling 영상 생성 연계: {@link #isTalkingVoicePreference}, {@link #isTwoPersonDialogue},
 *       {@link #resolveBestPhotoIdForCut}을 단일 진실 원천(SSOT)으로 제공해 대본 기획과
 *       {@link LiveVideoGeneratorAdapter}의 발화·{@code @ref} 참조 이미지 바인딩이 어긋나지 않게 합니다.</li>
 * </ul>
 */
public final class PromptChecklistSupport {

    // ==========================================================================
    // 1. 체크리스트 10개 슬롯 상수 및 스펙 정의 (PLAN / CAST_AUDIO / VISUAL / SPEC_SAFETY)
    // ==========================================================================

    /** [PLAN] 영상 타깃 시청자 (예: 고3 수험생, 학부모, 성인학습자). */
    public static final String SLOT_TARGET_AUDIENCE = "targetAudience";
    /** [PLAN] 학과·학교 핵심 강점 및 문서 추출 팩트 (최대 3개 다중 선택). */
    public static final String SLOT_KEY_STRENGTHS = "keyStrengths";
    /** [PLAN] 엔딩 5초 행동 유도(CTA: 수시 원서접수, 입학설명회 등). */
    public static final String SLOT_CALL_TO_ACTION = "callToAction";
    /** [CAST_AUDIO] 주인공 구성 및 의상 (고교 교복 자동 금지, 대학생 사복/과잠/실습복). */
    public static final String SLOT_CHARACTERS_OUTFIT = "charactersAndOutfit";
    /** [CAST_AUDIO] Kling 네이티브 한국어 발화 방식(1인 독백 / 2인 대화 / 자막 중심)과 톤. */
    public static final String SLOT_VOICE_DIALOGUE = "voiceAndDialogueStyle";
    /** [VISUAL] 오프닝→본론→엔딩 공간 전개 및 첨부 사진 활용 순서. */
    public static final String SLOT_SCENE_LOCATIONS = "sceneFlowAndLocations";
    /** [VISUAL] 전체 컷에 통일할 시간대·조명·색감 분위기 (선택 슬롯). */
    public static final String SLOT_LIGHTING_MOOD = "lightingAndMood";
    /** [VISUAL] 드론·트래킹·클로즈업 등 카메라 구도 및 무빙 스타일 (선택 슬롯). */
    public static final String SLOT_CAMERA_WORK = "cameraWork";
    /** [SPEC_SAFETY] 1단계 제작 설정(화면비·길이·해상도·BGM 프리셋)에서 자동 충족되는 규격 슬롯. */
    public static final String SLOT_FORMAT_BGM = "formatAndBgm";
    /** [SPEC_SAFETY] 교복·문자·로고 금지 및 2026 AI 기본법 제31조 표기 자동 충족 슬롯. */
    public static final String SLOT_SAFETY_COMPLIANCE = "safetyAndCompliance";

    /**
     * 코칭 UI 체크리스트와 질문 생성의 기준이 되는 10개 슬롯 메타데이터 정의.
     * 필수 8개(자동 충족 2개 포함) + 선택 2개(조명·카메라)로 구성되며, 정의 순서가 질문 우선순위가 됩니다.
     */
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
                    "예: 대학생(여) 과잠, 수험생+선배 2인 대화, 교수+학생, 인물 없이 캠퍼스 중심",
                    "주인공 구성과 복장을 정해 주세요. (고교 교복은 자동 금지됩니다)",
                    ClarifyMode.SINGLE, 1,
                    List.of("대학생(여) · 캐주얼 사복/과잠", "대학생(남) · 캐주얼 사복/과잠", "수험생+선배 2인 대화 · 캐주얼 사복/과잠", "학과 특화 실습복 (조리·경찰·소방·실습가운)", "교수님+대학생 멘토링", "인물 없이 캠퍼스·실습 장비 중심")),
            new SlotSpec(SLOT_VOICE_DIALOGUE, "CAST_AUDIO", "말하는 방식 & 대사 톤 (Kling 네이티브)", true,
                    "예: 1인 독백(밝고 활기찬 톤), 2인 대화(수험생 질문↔선배 안내), 1컷 전경 무음",
                    "Kling 네이티브 한국어 음성 연출 방식(1인 독백 / 2인 대화)과 말투를 골라 주세요.",
                    ClarifyMode.SINGLE, 1,
                    List.of("1컷 전경 무음 + 본론 1인 독백 직접 말하기 (밝고 경쾌한 톤)", "2인 대화 · 수험생 질문 ↔ 선배 친근한 안내 톤", "주인공 직접 말하기 · 신뢰감 있는 공식 안내 톤", "친근한 선배 브이로그 · 따뜻한 대화 톤", "대사 최소화 · 캠퍼스 분위기 및 자막 중심")),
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
                    "예: 상단 여백 30% TVCF 구도, 드론 상승 → 트래킹 샷 → 줌아웃 엔딩",
                    "선호하는 카메라 움직임과 구도 스타일을 골라 주세요.",
                    ClarifyMode.SINGLE, 1,
                    List.of("TVCF 상단 여백 구도 + 드론 오프닝 · 짐벌 트래킹", "인물 아이레벨 미디엄샷 + 실습 클로즈업 중심", "빠른 컷 전환의 트렌디 숏폼 무빙", "안정적인 고정/슬로우 팬 공식 홍보 스타일")),
            new SlotSpec(SLOT_FORMAT_BGM, "SPEC_SAFETY", "포맷 · 길이 · BGM 규격", true,
                    "1단계 제작 설정에서 자동 반영", "", ClarifyMode.SINGLE, 1, List.of()),
            new SlotSpec(SLOT_SAFETY_COMPLIANCE, "SPEC_SAFETY", "금지 규칙 & AI 기본법 표기", true,
                    "교복·깨진문자·로고 금지 및 2026 AI 기본법 표기 자동 반영", "", ClarifyMode.SINGLE, 1, List.of())
    );

    private PromptChecklistSupport() {}

    // ==========================================================================
    // 2. 음성·화자·시나리오 스타일 단일 판별 규칙 (말하기 / 2인 대화 / 반전 스토리)
    // ==========================================================================

    /**
     * 10슬롯 코칭(voiceAndDialogueStyle / charactersAndOutfit) 및 레거시 q4/q5 답변에서
     * Kling 네이티브 한국어 대사(말하는 영상) 활성화 여부를 단일 규칙으로 판별합니다 (QA11 P1-4).
     *
     * <p>판별 우선순위 이유:
     * <ol>
     *   <li>인물 슬롯이 "인물 없/장비 중심"이면 말하는 화자가 없으므로 최우선으로 {@code false}</li>
     *   <li>명시적 무음·자막 중심 프리셋("대사 최소화", "BGM만" 등)이면 {@code false}</li>
     *   <li>"1컷 전경 무음 + 본론 주인공 직접 말하기"처럼 <b>무음과 직접 말하기가 한 문장에 공존</b>하는
     *       기본 프리셋을 오판하지 않도록, 단순 {@code "무음"} 검사보다 {@code "직접 말/주인공/대화"} 검사를 먼저 수행</li>
     * </ol>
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
        // 기본 프리셋("1컷 전경 무음 + 본론 직접 말하기")에서 "무음" 단어에 낚이지 않도록 긍정 발화 키워드를 우선 판별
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

    /**
     * 사용자가 등장인물의 입 모양(직접 발화) 없이 화면 밖 성우/내레이션(Voice-over)만 원했는지 판별합니다 (v1.0).
     * - "등장인물은 직접 말하지 않고 화면 밖 나레이션", "입 모양 만들지 않고", "보이스오버", "나레이션만" 등을 탐지해
     *   Kling에 인물이 카메라를 보고 말하는 대신 {@code [VO:"..."]} 오프스크린 내레이션을 지시하도록 합니다.
     */
    public static boolean isOffScreenVoiceoverOnly(String... texts) {
        if (texts == null) {
            return false;
        }
        StringBuilder sb = new StringBuilder();
        for (String t : texts) {
            if (t != null && !t.isBlank()) {
                sb.append(' ').append(t);
            }
        }
        String s = sb.toString().toLowerCase(Locale.ROOT);
        if (s.isBlank()) {
            return false;
        }
        // v4.0.1: "첫 컷 공감 훅 + 중반 액션 보이스오버(L-cut) + 엔딩 미소" 같은 하이브리드 영화 연출은
        // 전 구간 화면 밖 나레이션 전용(isOffScreenVo=true)이 아니라 정면 훅/엔딩 + 중반 L-Cut 혼합 모드!
        boolean hybridLcutMode = (s.contains("l-cut") || s.contains("중반 액션") || s.contains("하이브리드"))
                && (s.contains("공감 훅") || s.contains("결과 훅") || s.contains("엔딩 미소") || s.contains("첫 컷"));
        if (hybridLcutMode) {
            return false;
        }
        return s.contains("직접 말하지 않")
                || s.contains("말하지 않고")
                || s.contains("입 모양을 만들지")
                || s.contains("입모양을 만들지")
                || s.contains("입을 열지 않")
                || s.contains("화면 밖")
                || s.contains("화면밖")
                || s.contains("보이스오버만")
                || s.contains("보이스오버 전용")
                || s.contains("voice-over only")
                || s.contains("off-screen narration")
                || s.contains("나레이션만")
                || s.contains("내레이션만");
    }

    /**
     * 2인 대화형(수험생↔선배, 남녀 학생 Q&A, 교수+대학생 멘토링 등) 여부 판별 (v2.21 / v1.0.1).
     *
     * <p>"친근한 선배 브이로그"나 "1인 독백"에 "선배"·"대화 톤" 같은 단어가 섞여 있어도
     * 2인 화자(Speaker A/B) 프롬프트로 잘못 분기하지 않도록 1인/브이로그 제외 가드를 먼저 적용합니다.
     */
    public static boolean isTwoPersonDialogue(String voiceAns, String charAns) {
        return isTwoPersonDialogue(voiceAns, charAns, new String[0]);
    }

    /**
     * 코칭 슬롯(voice/char)과 사용자 요청 목적({@code purpose})·대본({@code scriptText})까지 함께 검사해
     * 2인 대화형 여부를 판별합니다 (v1.0.1).
     * <p>코칭 단계에서 명시적으로 "1인 독백"·"인물 없음"·"1인 브이로그"를 고른 경우에는 항상 {@code false}를 우선 존중합니다.</p>
     */
    public static boolean isTwoPersonDialogue(String voiceAns, String charAns, String... extraTexts) {
        String primary = ((voiceAns == null ? "" : voiceAns) + " " + (charAns == null ? "" : charAns))
                .toLowerCase(Locale.ROOT);
        if (primary.contains("1인 독백") || primary.contains("1인 소개")
                || primary.contains("인물 없") || primary.contains("장비 중심")) {
            return false;
        }
        if ((primary.contains("브이로그") || primary.contains("1인")) && !primary.contains("2인")) {
            return false;
        }
        StringBuilder sb = new StringBuilder(primary);
        if (extraTexts != null) {
            for (String t : extraTexts) {
                if (t != null && !t.isBlank()) {
                    sb.append(' ').append(t.toLowerCase(Locale.ROOT));
                }
            }
        }
        String combined = sb.toString();
        // v5.0: "열정관 2인1실 기숙사"의 "2인1실/2인실"을 2인 대화("2인")로 오판하지 않도록 정규화
        String normalizedForDialogue = combined.replaceAll("2인\\s*1?실", "기숙사룸");
        // v5.0: 목적/대본에 "1인 스토리"·"L-Cut"이 명시되어 있으면 2인 대화로 오판하지 않음
        if ((normalizedForDialogue.contains("1인 스토리") || normalizedForDialogue.contains("1인 독백") || normalizedForDialogue.contains("l-cut"))
                && !normalizedForDialogue.contains("2인") && !normalizedForDialogue.contains("대화형") && !normalizedForDialogue.contains("질문 ↔")) {
            return false;
        }
        if (normalizedForDialogue.contains("2인")
                || normalizedForDialogue.contains("대화형")
                || normalizedForDialogue.contains("질문 ↔")
                || normalizedForDialogue.contains("번갈아")
                || normalizedForDialogue.contains("주고받")
                || normalizedForDialogue.contains("주고 받")
                || normalizedForDialogue.contains("수험생+선배")
                || normalizedForDialogue.contains("선배와 q&a")
                || normalizedForDialogue.contains("선배와 대화")
                || normalizedForDialogue.contains("교수님+대학생")
                || normalizedForDialogue.contains("투샷")
                || normalizedForDialogue.contains("인터뷰")
                || normalizedForDialogue.contains("두 명")
                || normalizedForDialogue.contains("두 사람")
                || normalizedForDialogue.contains("남녀")) {
            return true;
        }
        boolean hasFemale = combined.contains("여학생") || combined.contains("여자 대학생") || combined.contains("여대생");
        boolean hasMale = combined.contains("남학생") || combined.contains("남자 대학생") || combined.contains("남대생");
        if (hasFemale && hasMale) {
            return true;
        }
        return combined.contains("질문") && (combined.contains("답변") || combined.contains("대답"));
    }

    /**
     * 1인 화자 성별 또는 2인 대화의 첫 번째 화자(질문자)가 남성인지 판별합니다 (v1.0.1).
     * <p>"남학생이 짧게 질문하고 여학생이 답변하는 방식"처럼 요청문에 남학생 선행 발화가 명시되면 {@code true}를 반환해
     * 짝수/홀수 컷의 성별·음색 프로필이 사용자 지시와 반대로 뒤집히지 않도록 합니다.</p>
     */
    public static boolean isMaleFirstSpeaker(String charAns, String... extraTexts) {
        if (charAns != null && !charAns.isBlank()) {
            boolean charHasFemale = charAns.contains("여대생") || charAns.contains("여학생")
                    || charAns.contains("여성") || charAns.contains("여자") || charAns.contains("(여)");
            boolean charHasMale = charAns.contains("(남)") || charAns.contains("남학생")
                    || charAns.contains("남대생") || charAns.contains("남성") || charAns.contains("남자");
            if (charHasMale && !charHasFemale) {
                return true;
            }
            if (charHasFemale && !charHasMale) {
                return false;
            }
        }
        if (extraTexts != null) {
            StringBuilder sb = new StringBuilder();
            for (String t : extraTexts) {
                if (t != null && !t.isBlank()) {
                    sb.append(' ').append(t);
                }
            }
            String extra = sb.toString();
            if (extra.matches("(?s).*남(?:학생|대생|자)[^.!?\\n]{0,60}(?:질문|먼저|물어|수험생).*")) {
                return true;
            }
            if (extra.matches("(?s).*여(?:학생|대생|자)[^.!?\\n]{0,60}(?:질문|먼저|물어|수험생).*")) {
                return false;
            }
        }
        return false;
    }

    /** 반전 스토리형(초반 호기심·긴장감 → 반전 전환, 살목지 스타일) 요청 여부 판별 (v2.18) */
    public static boolean isTwistScenario(String... texts) {
        if (texts == null) {
            return false;
        }
        for (String t : texts) {
            if (t == null || t.isBlank()) {
                continue;
            }
            if (t.contains("반전") || t.contains("호기심") || t.contains("긴장감")
                    || t.contains("살목지") || t.contains("미스터리") || t.contains("서스펜스")) {
                return true;
            }
        }
        return false;
    }

    // ==========================================================================
    // 3. 대화·초안 기반 슬롯 자동 추론 및 미충족 기본값 채우기
    // ==========================================================================

    /**
     * 사용자가 입력한 제목·목적·초안·누적 대화(`user` 발화)·첨부 문서 팩트에서
     * 10개 체크리스트 슬롯의 기본값을 규칙 기반으로 추론합니다.
     *
     * <p>이미 이전 턴에서 확정된 {@code currentSlots} 값은 덮어쓰지 않으며({@code !hasValue}),
     * 9번(포맷·BGM)·10번(금지 규칙·AI 기본법 표기) 슬롯은 1단계 설정에서 항상 자동 충족됩니다.
     * {@code autoFillRemaining=true}("바로 완성")인 경우 남은 빈 슬롯까지 기본값으로 채워 반환합니다.
     */
    public static Map<String, String> inferBaseSlots(ScriptPlannerAdapter.ClarifyCommand cmd) {
        Map<String, String> slots = new LinkedHashMap<>();
        if (cmd.currentSlots() != null) {
            for (Map.Entry<String, String> entry : cmd.currentSlots().entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null && !entry.getValue().isBlank()) {
                    slots.put(entry.getKey().trim(), entry.getValue().trim());
                }
            }
        }

        // 어시스턴트 질문 문구의 키워드가 사용자 의도로 오인되지 않도록 user 발화만 코퍼스로 결합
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
                slots.put(SLOT_CALL_TO_ACTION, "충남도립대학교 공식 홈페이지 안내");
            }
        }

        // 4. 등장인물 & 복장 추론 (2인 대화 의도가 있으면 1인 남/여학생 분기보다 최우선으로 보전 — BUG-7 수정)
        boolean detectedTwoPerson = isTwoPersonDialogue(null, null, lower);
        if (!hasValue(slots, SLOT_CHARACTERS_OUTFIT)) {
            if (containsAny(lower, "인물 없", "풍경만", "배경만", "장비 중심")) {
                slots.put(SLOT_CHARACTERS_OUTFIT, "인물 없이 캠퍼스·실습 장비 중심");
            } else if (detectedTwoPerson) {
                if (containsAny(lower, "교수", "멘토링")) {
                    slots.put(SLOT_CHARACTERS_OUTFIT, "교수님+대학생 2인 대화 · 캐주얼 사복/과잠");
                } else {
                    slots.put(SLOT_CHARACTERS_OUTFIT, "수험생+선배 2인 대화 · 캐주얼 사복/과잠");
                }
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

        // 5. 말하는 방식 & 대사 톤 (Kling 네이티브) 추론 — 2인 대화 감지 시 브이로그 강제 해제 방지 (BUG-7 수정)
        if (!hasValue(slots, SLOT_VOICE_DIALOGUE)) {
            if (detectedTwoPerson) {
                slots.put(SLOT_VOICE_DIALOGUE, "2인 대화 · 수험생 질문 ↔ 선배 친근한 안내 톤");
            } else if (containsAny(lower, "브이로그", "선배", "친근")) {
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
        String bgm = nonBlankOr(cmd.bgmPreset(), "none");
        slots.put(SLOT_FORMAT_BGM, aspect + " · " + cmd.durationSec() + "초(5초×"
                + Math.max(2, Math.min(6, cmd.durationSec() / 5)) + "컷) · " + res + " · BGM(" + bgm + ")");

        // 10. 금지 규칙 & AI 기본법 표기 (자동 충족)
        String subStyle = nonBlankOr(cmd.subtitleStyle(), "clean_white");
        slots.put(SLOT_SAFETY_COMPLIANCE, "교복·깨진문자·로고 금지 자동 주입 · 자막(" + subStyle + ") · 2026 AI 기본법 제31조 표기");

        if (cmd.autoFillRemaining()) {
            fillDefaultsForRemaining(slots, cmd);
        }

        return slots;
    }

    /**
     * 사용자가 "나머지 자동 채우기"를 선택했거나 최종 확정 단계에 진입했을 때,
     * 아직 비어 있는 슬롯에만 학과 특화 복장·입시 기본 프리셋을 채웁니다 ({@code putIfAbsent}).
     */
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

    // ==========================================================================
    // 4. 코칭 응답(ClarifyResponseDto) 및 Kling 통합 프롬프트 초안 조립
    // ==========================================================================

    /**
     * 추론·병합된 슬롯 맵을 바탕으로 프론트엔드 코칭 UI용 {@link ClarifyResponseDto}를 조립합니다.
     *
     * <p>핵심 규칙:
     * <ul>
     *   <li>완성도 점수: 충족 슬롯 수 / 10 × 100 (반올림)</li>
     *   <li>제작 준비 완료({@code ready}): 필수 슬롯이 모두 채워졌거나, 자동 채우기 요청이거나, 최대 턴(2~8턴)에 도달한 경우</li>
     *   <li>후속 질문 생성: LLM이 생성한 {@code customQuestions}가 있으면 우선 사용하고,
     *       없으면 미충족 필수 슬롯 → 선택 슬롯 순으로 최대 2개씩만 질문해 사용자 피로도를 줄입니다.</li>
     * </ul>
     */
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

    /**
     * 현재까지 확정된 체크리스트 슬롯과 첨부 참조 사진 목록을
     * 사용자가 2단계 화면에서 바로 검토할 수 있는 읽기 쉬운 한국어 통합 프롬프트 초안으로 포맷팅합니다.
     * 컷당 공백 제외 21자 이하 발화 규격과 Kling {@code @ref} 사진 연동 목록을 함께 표시합니다.
     */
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
            sb.append("• Kling 음성/톤: ").append(slots.get(SLOT_VOICE_DIALOGUE))
                    .append(" (컷당 공백제외 ≤21자 · 쉼표 호흡·교명 또박 발음)\n");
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
        sb.append("• TVCF 디렉팅: 인물 상단 30% 여백 확보(타이포 가독성) · 배경 현수막/소품 잡음 최소화 · 얕은 심도 보케\n");
        if (hasValue(slots, SLOT_CALL_TO_ACTION)) {
            sb.append("• 마무리 CTA: ").append(slots.get(SLOT_CALL_TO_ACTION)).append("\n");
        }
        if (cmd.photos() != null && !cmd.photos().isEmpty()) {
            List<ScriptPlannerAdapter.PhotoContext> nonNullPhotos = cmd.photos().stream()
                    .filter(java.util.Objects::nonNull)
                    .toList();
            if (!nonNullPhotos.isEmpty()) {
                sb.append("• 첨부 참조 사진(").append(nonNullPhotos.size()).append("장 · Kling @ref 연동):\n");
                int idx = 1;
                for (ScriptPlannerAdapter.PhotoContext p : nonNullPhotos) {
                    sb.append("   ").append(idx++).append(") ")
                            .append(nonBlankOr(p.name(), "참조 사진"))
                            .append(" [").append(sceneTagLabelKo(p.sceneTag())).append("]");
                    if (p.description() != null && !p.description().isBlank()) {
                        sb.append(" — ").append(p.description().trim());
                    }
                    sb.append("\n");
                }
            }
        }
        sb.append("• 안전 규칙: ").append(slots.getOrDefault(SLOT_SAFETY_COMPLIANCE, "교복·문자·로고 금지 + AI 기본법 표기"));
        return sb.toString();
    }

    // ==========================================================================
    // 5. 참조 사진 컨텍스트 직렬화 및 컷별 최적 사진 자동 매핑·교정
    // ==========================================================================

    /** 내부 영문 {@code sceneTag} 코드를 코칭 화면·LLM 프롬프트에 표시할 한국어 역할 라벨로 변환합니다. */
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
     * LLM이 반환한 photoId를 역할·연속 중복·키워드 매칭 기준으로 검증·보정합니다 (v2.18).
     * - 1컷(오프닝): 캠퍼스 항공 전경이 있으면 반드시 CAMPUS_AERIAL(여름 본관 등 1번 항공) 강제
     * - 마지막 컷(엔딩): 두 번째 캠퍼스 전경(봄 벚꽃 등)이 있고 직전 컷 실내 실습실 중복이면 캠퍼스 전경 우선
     * - 본론 컷: 각 사진의 이름·설명 키워드 점수 매칭 + 직전 컷과 동일 사진 연속 중복 방지
     */
    public static String resolveBestPhotoIdForCut(
            int sceneNo,
            int cutCount,
            String label,
            String narrationKo,
            String visualPromptEn,
            String llmPhotoId,
            String prevPhotoId,
            List<ScriptPlannerAdapter.PhotoContext> photos
    ) {
        return resolveBestPhotoIdForCut(sceneNo, cutCount, label, narrationKo, visualPromptEn,
                llmPhotoId, prevPhotoId, photos, null);
    }

    /**
     * v6.0 화자·연출 인식 컷 사진 매칭기:
     * - A안 항공 오프닝({@code speaker="NARRATOR"} + 캠퍼스 항공 연출)일 때만 1컷에 항공 전경을 우선 강제하고,
     * - B안 0초 인물 공감 클로즈업 훅({@code speaker="A"}) 또는 C안 전공 시그니처 매크로 훅일 때는
     *   항공샷을 강제 덮어쓰지 않고 학과 실습실·도서관·시설 실사를 자연스럽게 매칭해 0초 훅 파괴를 차단합니다.
     */
    public static String resolveBestPhotoIdForCut(
            int sceneNo,
            int cutCount,
            String label,
            String narrationKo,
            String visualPromptEn,
            String llmPhotoId,
            String prevPhotoId,
            List<ScriptPlannerAdapter.PhotoContext> photos,
            String speaker
    ) {
        if (photos == null || photos.isEmpty()) {
            return null;
        }
        Map<String, ScriptPlannerAdapter.PhotoContext> byId = new LinkedHashMap<>();
        List<ScriptPlannerAdapter.PhotoContext> aerials = new ArrayList<>();
        List<ScriptPlannerAdapter.PhotoContext> labs = new ArrayList<>();
        List<ScriptPlannerAdapter.PhotoContext> facilities = new ArrayList<>();
        for (ScriptPlannerAdapter.PhotoContext p : photos) {
            if (p == null || p.id() == null || p.id().isBlank()) {
                continue;
            }
            byId.put(p.id().trim(), p);
            String tag = inferEffectiveTag(p);
            if ("CAMPUS_AERIAL".equals(tag)) {
                aerials.add(p);
            } else if ("CLASSROOM_LAB".equals(tag)) {
                labs.add(p);
            } else if ("FACILITY".equals(tag)) {
                facilities.add(p);
            }
        }

        // v6.0: B안 0초 정면 인물 훅(speaker="A"/"B") 또는 C안 실내 매크로 훅은 항공샷 강제 금지!
        String normSpeaker = speaker == null ? "" : speaker.trim().toUpperCase(Locale.ROOT);
        String openingCtx = ((label == null ? "" : label) + " " + (visualPromptEn == null ? "" : visualPromptEn))
                .toLowerCase(Locale.ROOT);
        boolean openingPersonOrMacroHook = "A".equals(normSpeaker) || "B".equals(normSpeaker)
                || containsAny(openingCtx, "macro", "close-up", "kitchen", "library", "lab", "studio", "gym", "실습", "도서관", "공감", "고민", "시그니처");
        if (sceneNo == 1 && !aerials.isEmpty() && !openingPersonOrMacroHook) {
            if (llmPhotoId != null && byId.containsKey(llmPhotoId.trim())
                    && "CAMPUS_AERIAL".equals(inferEffectiveTag(byId.get(llmPhotoId.trim())))) {
                return llmPhotoId.trim();
            }
            return pickPreferredOpeningAerial(aerials).id();
        }
        if (sceneNo == 1 && openingPersonOrMacroHook) {
            if (llmPhotoId != null && byId.containsKey(llmPhotoId.trim())
                    && !"CAMPUS_AERIAL".equals(inferEffectiveTag(byId.get(llmPhotoId.trim())))) {
                return llmPhotoId.trim();
            }
            if (!labs.isEmpty()) {
                return pickBestScoredPhoto(labs, label, narrationKo, visualPromptEn, prevPhotoId).id();
            }
            if (!facilities.isEmpty()) {
                return facilities.get(0).id();
            }
        }

        // 마지막 컷 엔딩: 두 번째 캠퍼스 전경(봄 벚꽃 등)이 있으면 실내 실습실 중복 대신 캠퍼스 엔딩 우선
        if (sceneNo >= cutCount && !aerials.isEmpty()) {
            String koCtx = ((label == null ? "" : label) + " " + (narrationKo == null ? "" : narrationKo))
                    .toLowerCase(Locale.ROOT);
            boolean explicitlyIndoor = containsAny(koCtx, "실습실", "강의실", "주방", "아두이노", "3d");
            if (!explicitlyIndoor) {
                ScriptPlannerAdapter.PhotoContext endingAerial = pickPreferredEndingAerial(aerials, prevPhotoId);
                if (llmPhotoId == null || !byId.containsKey(llmPhotoId.trim())
                        || !"CAMPUS_AERIAL".equals(inferEffectiveTag(byId.get(llmPhotoId.trim())))) {
                    return endingAerial.id();
                }
            }
        }

        // LLM이 유효한 사진 ID를 반환했고, 본론 컷에서 명백히 어긋나거나 직전 컷과 불필요하게 중복되지 않은지 검증
        String cleanedLlm = llmPhotoId == null ? "" : llmPhotoId.trim();
        if (!cleanedLlm.isEmpty() && byId.containsKey(cleanedLlm)) {
            ScriptPlannerAdapter.PhotoContext chosen = byId.get(cleanedLlm);
            String chosenTag = inferEffectiveTag(chosen);
            String koCtx = ((label == null ? "" : label) + " " + (narrationKo == null ? "" : narrationKo))
                    .toLowerCase(Locale.ROOT);
            boolean wantsLab = containsAny(koCtx, "실습", "강의", "게임", "3d", "iot", "아두이노", "코딩", "예지관", "프로젝트", "장비");
            boolean wantsFacility = containsAny(koCtx, "기숙사", "생활관", "열정관", "청춘관", "도서관", "면암관", "복지", "학생회관")
                    || containsAny(visualPromptEn == null ? "" : visualPromptEn.toLowerCase(Locale.ROOT), "dormitory", "library");
            boolean wantsSpring = containsAny(koCtx, "봄", "벚꽃", "운동장", "해오름관", "캠퍼스");
            boolean mismatchFacility = wantsFacility && !"FACILITY".equals(chosenTag) && !facilities.isEmpty();
            boolean mismatchLab = wantsLab && !wantsFacility && !"CLASSROOM_LAB".equals(chosenTag) && !labs.isEmpty();
            boolean dupConsecutiveLab = cleanedLlm.equals(prevPhotoId) && "CLASSROOM_LAB".equals(chosenTag) && labs.size() >= 2;
            boolean misplacedAerialOnIndoor = !wantsSpring && "CAMPUS_AERIAL".equals(chosenTag)
                    && sceneNo > 1 && sceneNo < cutCount && wantsLab && !labs.isEmpty();
            if (!mismatchFacility && !mismatchLab && !dupConsecutiveLab && !misplacedAerialOnIndoor) {
                // 실습실이 2개 이상이고 특정 실습실 키워드(3D/게임 vs IoT/아두이노)가 명확히 다른 사진을 가리키면 교정
                if ("CLASSROOM_LAB".equals(chosenTag) && labs.size() >= 2) {
                    ScriptPlannerAdapter.PhotoContext bestLab = pickBestScoredPhoto(labs, label, narrationKo, visualPromptEn, prevPhotoId);
                    if (bestLab != null && scorePhotoMatch(bestLab, label, narrationKo, visualPromptEn)
                            > scorePhotoMatch(chosen, label, narrationKo, visualPromptEn) + 1) {
                        return bestLab.id();
                    }
                }
                if ("FACILITY".equals(chosenTag) && facilities.size() >= 2) {
                    ScriptPlannerAdapter.PhotoContext bestFac = pickBestScoredPhoto(facilities, label, narrationKo, visualPromptEn, prevPhotoId);
                    if (bestFac != null && scorePhotoMatch(bestFac, label, narrationKo, visualPromptEn)
                            > scorePhotoMatch(chosen, label, narrationKo, visualPromptEn) + 1) {
                        return bestFac.id();
                    }
                }
                return cleanedLlm;
            }
        }

        return inferAutoPhotoIdForCut(sceneNo, cutCount, label, narrationKo, visualPromptEn, prevPhotoId, photos);
    }

    /**
     * 15·20·30초(3/4/6컷) 시안 생성 시 컷 위치와 장면 문맥에 가장 잘 맞는 첨부 사진 ID를 자동 매핑합니다 (v2.18).
     * 직전 컷 사진 ID가 없는 단일 컷 호출용 오버로드입니다.
     */
    public static String inferAutoPhotoIdForCut(
            int sceneNo,
            int cutCount,
            String label,
            String narrationKo,
            String visualPromptEn,
            List<ScriptPlannerAdapter.PhotoContext> photos
    ) {
        return inferAutoPhotoIdForCut(sceneNo, cutCount, label, narrationKo, visualPromptEn, null, photos);
    }

    /**
     * 컷 위치(오프닝·본론·엔딩)와 한국어 대본 문맥, 직전 컷 사진({@code prevPhotoId})을 종합해
     * 가장 자연스러운 참조 사진 ID를 결정적으로 선택합니다.
     *
     * <p>왜 영문 {@code visualPromptEn}보다 한국어 {@code label + narrationKo}를 우선 판단하는가:
     * 모든 컷의 영문 시각 프롬프트에는 공통 배경어로 {@code "Korean university campus"}가 자주 포함되므로,
     * 영문 전체 문자열에서 {@code "campus"}를 매칭하면 실내 실습 컷까지 항공 전경 사진으로 쏠리는 함정이 생깁니다.
     */
    public static String inferAutoPhotoIdForCut(
            int sceneNo,
            int cutCount,
            String label,
            String narrationKo,
            String visualPromptEn,
            String prevPhotoId,
            List<ScriptPlannerAdapter.PhotoContext> photos
    ) {
        if (photos == null || photos.isEmpty()) {
            return null;
        }
        List<ScriptPlannerAdapter.PhotoContext> validPhotos = new ArrayList<>();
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
            validPhotos.add(p);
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
        if (validPhotos.isEmpty()) {
            return null;
        }

        // 1컷 오프닝: 캠퍼스 항공 전경(여름 본관 우선) → 시설 → 실습실 → 행사 → 기타 (인물 컷은 최후순위 — v2.27)
        if (sceneNo == 1) {
            if (!aerials.isEmpty()) return pickPreferredOpeningAerial(aerials).id();
            if (!facilities.isEmpty()) return facilities.get(0).id();
            if (!labs.isEmpty()) return labs.get(0).id();
            if (!events.isEmpty()) return events.get(0).id();
            if (!others.isEmpty()) return others.get(0).id();
            return validPhotos.get(0).id();
        }
        // 마지막 컷 엔딩: 두 번째 캠퍼스 전경(봄 벚꽃 우선) → 등장인물 → 첫 번째 캠퍼스 전경
        if (sceneNo >= cutCount) {
            if (!aerials.isEmpty()) return pickPreferredEndingAerial(aerials, prevPhotoId).id();
            if (!characters.isEmpty()) return characters.get(0).id();
            if (!labs.isEmpty()) return labs.get(labs.size() - 1).id();
            return validPhotos.get(validPhotos.size() - 1).id();
        }

        // 본론 컷 (2 .. cutCount-1): 영문 일반어("Korean university campus") 함정을 피해 한국어 대본·장면명 우선 판단
        String koCtx = ((label == null ? "" : label) + " " + (narrationKo == null ? "" : narrationKo))
                .toLowerCase(Locale.ROOT);
        String fullCtx = (koCtx + " " + (visualPromptEn == null ? "" : visualPromptEn)).toLowerCase(Locale.ROOT);
        int middleIdx = Math.max(0, sceneNo - 2);

        if (containsAny(koCtx, "기숙사", "생활관", "열정관", "청춘관", "도서관", "면암관", "복지", "학생회관")
                || containsAny(fullCtx, "dormitory", "library", "facility")) {
            if (!facilities.isEmpty()) return pickBestScoredPhoto(facilities, label, narrationKo, visualPromptEn, prevPhotoId).id();
            if (containsAny(koCtx, "기숙사", "생활관") && aerials.size() >= 2) {
                return pickPreferredEndingAerial(aerials, prevPhotoId).id();
            }
        }
        if (containsAny(koCtx, "특강", "행사", "설명회", "세미나")
                || containsAny(fullCtx, "seminar")) {
            if (!events.isEmpty()) return events.get(middleIdx % events.size()).id();
            if (!labs.isEmpty()) return pickBestScoredPhoto(labs, label, narrationKo, visualPromptEn, prevPhotoId).id();
        }
        if (containsAny(koCtx, "실습", "강의", "컴퓨터", "게임", "3d", "iot", "아두이노", "코딩", "프로젝트", "예지관", "장비")
                || containsAny(fullCtx, "3d modeling", "arduino", "iot", "workstation", "kitchen", "coding")) {
            if (!labs.isEmpty()) return pickBestScoredPhoto(labs, label, narrationKo, visualPromptEn, prevPhotoId).id();
        }
        if (containsAny(koCtx, "캠퍼스", "전경", "산책", "잔디", "드론", "벚꽃", "투어")) {
            if (!aerials.isEmpty()) return pickBestScoredPhoto(aerials, label, narrationKo, visualPromptEn, prevPhotoId).id();
        }

        // 본론 기본 순환: 실습실 사진 키워드 점수 + 직전 컷 중복 방지
        if (!labs.isEmpty()) {
            return pickBestScoredPhoto(labs, label, narrationKo, visualPromptEn, prevPhotoId).id();
        }
        if (!facilities.isEmpty()) {
            return facilities.get(middleIdx % facilities.size()).id();
        }
        if (!events.isEmpty()) {
            return events.get(middleIdx % events.size()).id();
        }
        if (!characters.isEmpty()) {
            return characters.get(0).id();
        }
        if (!others.isEmpty()) {
            return others.get(middleIdx % others.size()).id();
        }
        return !aerials.isEmpty() ? pickBestScoredPhoto(aerials, label, narrationKo, visualPromptEn, prevPhotoId).id() : validPhotos.get(0).id();
    }

    // ==========================================================================
    // 6. 내부 점수 계산 · 태그 추론 · 안내 문구 · 문자열 헬퍼 및 레코드
    // ==========================================================================

    /** 오프닝(1컷) 항공 전경 후보 중 대표 여름/본관 전경을 우선 선택하고, 없으면 첫 번째 항공 사진을 반환합니다. */
    private static ScriptPlannerAdapter.PhotoContext pickPreferredOpeningAerial(List<ScriptPlannerAdapter.PhotoContext> aerials) {
        for (ScriptPlannerAdapter.PhotoContext p : aerials) {
            String text = photoSearchText(p);
            if (containsAny(text, "여름", "본관", "summer")) {
                return p;
            }
        }
        return aerials.get(0);
    }

    /** 엔딩(마지막 컷) 항공 전경 후보 중 오프닝과 다른 봄/벚꽃/전체 전경을 우선 선택해 시각적 수미상관을 만듭니다. */
    private static ScriptPlannerAdapter.PhotoContext pickPreferredEndingAerial(
            List<ScriptPlannerAdapter.PhotoContext> aerials, String prevPhotoId) {
        for (ScriptPlannerAdapter.PhotoContext p : aerials) {
            String text = photoSearchText(p);
            if (containsAny(text, "봄", "벚꽃", "spring", "전체") && !p.id().equals(prevPhotoId)) {
                return p;
            }
        }
        if (aerials.size() >= 2) {
            for (int i = aerials.size() - 1; i >= 0; i--) {
                if (!aerials.get(i).id().equals(prevPhotoId)) {
                    return aerials.get(i);
                }
            }
            return aerials.get(1);
        }
        return aerials.get(0);
    }

    /**
     * 동일 역할 태그 후보 사진들 중 키워드 매칭 점수가 가장 높은 사진을 선택합니다.
     * 후보가 2장 이상이면 직전 컷과 동일한 사진에 -2점 페널티를 부여해 같은 배경이 연속 반복되는 것을 막습니다.
     */
    private static ScriptPlannerAdapter.PhotoContext pickBestScoredPhoto(
            List<ScriptPlannerAdapter.PhotoContext> candidates,
            String label,
            String narrationKo,
            String visualPromptEn,
            String prevPhotoId
    ) {
        ScriptPlannerAdapter.PhotoContext best = candidates.get(0);
        int bestScore = Integer.MIN_VALUE;
        for (ScriptPlannerAdapter.PhotoContext p : candidates) {
            int score = scorePhotoMatch(p, label, narrationKo, visualPromptEn);
            // 직전 컷과 동일한 사진 연속 배정 페널티 (2장 이상일 때 자연스럽게 순환)
            if (candidates.size() >= 2 && prevPhotoId != null && prevPhotoId.equals(p.id())) {
                score -= 2;
            }
            if (score > bestScore) {
                bestScore = score;
                best = p;
            }
        }
        return best;
    }

    /** 사진 메타데이터(이름·설명·파일명)와 컷 문맥이 동일 도메인 키워드 그룹(게임/3D/IoT/조리/소방/경찰/계절 등)을 공유할 때마다 +4점을 가산합니다. */
    private static int scorePhotoMatch(
            ScriptPlannerAdapter.PhotoContext photo,
            String label,
            String narrationKo,
            String visualPromptEn
    ) {
        String pText = photoSearchText(photo);
        String cutText = ((label == null ? "" : label) + " "
                + (narrationKo == null ? "" : narrationKo) + " "
                + (visualPromptEn == null ? "" : visualPromptEn)).toLowerCase(Locale.ROOT);
        int score = 0;
        String[][] keywordPairs = {
                { "게임", "게임", "game" },
                { "3d", "3d", "모델링", "modeling" },
                { "iot", "iot", "아두이노", "arduino", "예지관", "2211", "센서" },
                { "여름", "여름", "본관", "summer", "담쟁이" },
                { "봄", "봄", "벚꽃", "spring", "운동장", "해오름관" },
                { "기숙사", "기숙사", "생활관", "열정관", "청춘관", "dorm", "dormitory" },
                { "도서관", "도서관", "면암관", "학술정보관", "library" },
                { "조리", "조리", "주방", "제빵", "kitchen" },
                { "소방", "소방", "구급", "안전", "fire" },
                { "경찰", "경찰", "행정", "police" }
        };
        for (String[] group : keywordPairs) {
            boolean photoHas = false;
            boolean cutHas = false;
            for (String kw : group) {
                if (pText.contains(kw)) photoHas = true;
                if (cutText.contains(kw)) cutHas = true;
            }
            if (photoHas && cutHas) {
                score += 4;
            }
        }
        return score;
    }

    /** 이미지 URL에서 쿼리스트링·프래그먼트를 제거한 마지막 파일명만 추출합니다 (키워드 매칭 보조용). */
    private static String urlBasename(String imageUrl) {
        if (imageUrl == null || imageUrl.isBlank()) {
            return "";
        }
        String trimmed = imageUrl.trim();
        int qIdx = trimmed.indexOf('?');
        if (qIdx >= 0) {
            trimmed = trimmed.substring(0, qIdx);
        }
        int hIdx = trimmed.indexOf('#');
        if (hIdx >= 0) {
            trimmed = trimmed.substring(0, hIdx);
        }
        int slash = trimmed.lastIndexOf('/');
        return slash >= 0 ? trimmed.substring(slash + 1) : trimmed;
    }

    /** 사진의 이름·설명·URL 파일명을 소문자 단일 검색 문자열로 합칩니다. */
    private static String photoSearchText(ScriptPlannerAdapter.PhotoContext p) {
        return ((p.name() == null ? "" : p.name()) + " "
                + (p.description() == null ? "" : p.description()) + " "
                + urlBasename(p.imageUrl())).toLowerCase(Locale.ROOT);
    }

    /**
     * 사진에 명시적 {@code sceneTag}가 있으면 그대로 대문자 정규화해 쓰고,
     * 비어 있으면 이름·설명·파일명 키워드로부터 유효 역할 태그를 추론합니다.
     */
    private static String inferEffectiveTag(ScriptPlannerAdapter.PhotoContext p) {
        if (p.sceneTag() != null && !p.sceneTag().isBlank()) {
            return p.sceneTag().trim().toUpperCase(Locale.ROOT);
        }
        String text = ((p.name() == null ? "" : p.name()) + " "
                + (p.description() == null ? "" : p.description()) + " "
                + urlBasename(p.imageUrl())).toLowerCase(Locale.ROOT);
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

    /** LLM 커스텀 메시지가 없을 때 현재 완성도·첨부 사진·미충족 슬롯을 요약한 기본 코칭 안내 문구를 만듭니다. */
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
            List<ScriptPlannerAdapter.PhotoContext> nonNullPhotos = cmd.photos().stream()
                    .filter(java.util.Objects::nonNull)
                    .toList();
            if (!nonNullPhotos.isEmpty()) {
                String names = nonNullPhotos.stream()
                        .limit(3)
                        .map(p -> "'" + nonBlankOr(p.name(), "참조 사진") + "'")
                        .reduce((a, b) -> a + ", " + b)
                        .orElse("");
                photoNote = " 첨부하신 사진 " + nonNullPhotos.size() + "장(" + names + ")을 컷별 Kling 참조 이미지로 자동 반영해 구성합니다.";
            }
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

    /** 학과명 키워드에 맞춰 기본 등장인물 복장(조리복·실습복·가운·사복/과잠)을 추천하며 고교 교복 금지를 병기합니다. */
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

    /**
     * 10개 프롬프트 체크리스트 개별 슬롯의 메타데이터 명세.
     *
     * @param key            슬롯 식별 키 ({@code SLOT_*} 상수)
     * @param category       상위 4대 영역 코드 ({@code PLAN}, {@code CAST_AUDIO}, {@code VISUAL}, {@code SPEC_SAFETY})
     * @param label          UI에 표시할 항목 한글명
     * @param required       제작 진행({@code ready=true})을 위한 필수 충족 여부
     * @param hint           입력 예시 힌트 문구
     * @param questionPrompt 미충족 시 사용자에게 표시할 보완 질문 본문
     * @param mode           선택 방식 ({@link ClarifyMode#SINGLE} / {@link ClarifyMode#MULTI})
     * @param maxSelect      다중 선택 시 최대 선택 개수
     * @param options        선택 버튼으로 제시할 추천 프리셋 목록
     */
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
