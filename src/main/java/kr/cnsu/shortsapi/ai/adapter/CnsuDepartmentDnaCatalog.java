package kr.cnsu.shortsapi.ai.adapter;

import java.util.List;
import java.util.Locale;

/**
 * 충남도립대학교(CNSU) 전 13개 학과 + 대학 공통 킬러 팩트 기반 공모전급 스토리텔링 DNA 카탈로그 (v4.0 · $0).
 *
 * <p>단순한 입학 요강 나열("실무 중심 교육을 제공합니다")을 탈피해, 실제 고3 수험생과 학부모의 마음을 움직이는
 * <b>현실 공감 훅 · Show-Don't-Tell 시그니처 액션 샷 · 자연스러운 대학생 복장 · 진로 선망 페이오프</b>를
 * AI 프롬프트 코치(Step 2), 3안 시안 디렉터(Step 3), 수험생·공모전 심사위원 AI QA에 일관 주입합니다.</p>
 */
public final class CnsuDepartmentDnaCatalog {

    /** 충남도립대학교 전체에 공통 적용되는 검증된 핵심 차별점 팩트 (2026~2027 기준). */
    public static final String UNIVERSITY_KILLER_FACTS_KO =
            "충청남도 설립 공립대학 · 신입생 등록금 전액장학금(실부담 0원) · 공직자 누적 1,200명+ 배출 · "
                    + "취업률 73%+ 최상위권 · 신입생 우선 배정 열정관(2인1실)/청춘관 기숙사 + 연 100만 원 주거장학금 · "
                    + "천안/세종/대전/아산/공주/서산/당진 주말 무료 통학버스 · 칠갑산 청양 힐링 캠퍼스";

    /** 개별 학과의 스토리텔링·시각연출·진로 선망 DNA 레코드. */
    public record DepartmentDna(
            String deptName,
            List<String> matchKeywords,
            String teenHookKo,
            String misconceptionTwistKo,
            String signatureActionShotEn,
            String authenticWardrobeEn,
            String careerPayoffKo,
            String verifiedDeptFactKo
    ) {}

    private static final List<DepartmentDna> CATALOG = List.of(
            new DepartmentDna(
                    "컴퓨터공학과",
                    List.of("컴퓨터", "컴공", "소프트웨어", "게임", "ai", "인공지능", "iot"),
                    "알바하느라 꿈 접을 뻔했죠? 여긴 등록금 0원, 내 3D 게임에 올인하는 곳!",
                    "코딩 처음인데 따라갈 수 있을까? → 첫 학기부터 3D·AI 실전 프로젝트를 동료와 함께 완성",
                    "Hands flying naturally over a mechanical keyboard in a sunlit modern computer studio while dual monitors glow with vibrant abstract 3D game character/geometry models (zero readable text), a smiling teammate leaning in to point and celebrate a breakthrough",
                    "clean unbranded casual oversized knit sweater, denim overshirt, or minimalist cardigan with zero chest logos or patches",
                    "게임·AI 개발자 · IT 대기업 · 전산직 공무원",
                    "3년제 체계적 실무 교육 · 3D 게임/AI/IoT 실습실 · 면접 40% · 전산직 공무원 및 IT 취업 연계"
            ),
            new DepartmentDna(
                    "호텔조리제빵학과",
                    List.of("호텔", "조리", "제빵", "제과", "베이커리", "요리", "셰프"),
                    "내신 숫자보다, 내 칼끝과 불꽃의 열정을 봐주는 곳!",
                    "요리 학원비·등록금 부담? → 등록금 0원에 호텔급 라이브 키친에서 매일 실전 플레이팅",
                    "Dramatic slow-motion culinary action in a gleaming sunlit stainless-steel kitchen: golden butter sizzling in a pan with rising aromatic steam, crisp fresh croissants lifted from a baking tray, young Korean student chef plating delicately with focused eyes and proud micro-smile",
                    "crisp clean unbranded white culinary chef jacket and dark apron with zero embroidered text or logos",
                    "특급호텔 셰프 · 파티시에 · 외식/베이커리 창업",
                    "면접 80% 잠재력 중심 선발 · 한식/양식/제과제빵/바리스타 현장 실습실"
            ),
            new DepartmentDna(
                    "자치행정학과",
                    List.of("자치행정", "행정", "공무원", "공직"),
                    "스물둘, 내 첫 출근은 충남도청이었다!",
                    "공무원 준비는 막막한 독학? → 공립대 체계적 특강·도내 공무원 특채 연계·누적 1,200명+ 공직 배출",
                    "Young Korean university student focused in a sunlit modern wood-toned library exchanging crisp study notes with a supportive senior, match-cutting to a confident stride across the red-brick sunlit campus lawn in golden hour",
                    "neat unbranded smart-casual knitwear or clean light beige jacket with zero chest badges or embroidery",
                    "충남도·시군 지방공무원 · 공공기관 · 공기업",
                    "주·야간 운영 · 학사학위 심화과정 · 공직자 1,200명+ 배출 명문 · 도내 공무원 특채 기회"
            ),
            new DepartmentDna(
                    "경찰행정학과",
                    List.of("경찰", "공안", "교정", "해경"),
                    "제복이 어울리는 사람, 말보다 실전으로 증명한다!",
                    "경찰 준비는 체력·필기 따로 학원 다녀야 한다? → 캠퍼스 안에서 무도·체력·형법 원스톱 완성",
                    "Dynamic gimbal tracking shot of an athletic young Korean university student practicing focused martial-arts stance and crisp fitness drill in a bright sunlit campus gym, match-cutting to a warm confident smile on the sunlit campus walkway",
                    "clean unbranded athletic training wear in gym or neat solid casual jacket outdoors with zero logos or patches",
                    "경찰공무원 · 해양경찰 · 교정·검찰·공안직 공무원",
                    "무도 단증·경찰 체력검정·형법/경찰학 특강 원스톱 지원 · 공직 진출 명문"
            ),
            new DepartmentDna(
                    "소방안전관리학과",
                    List.of("소방", "방재", "구조", "구급", "안전관리"),
                    "누군가의 내일을 지키는 스무 살의 가장 뜨거운 선택!",
                    "소방관은 멀기만 한 꿈? → 등록금 0원 공립대에서 소방 공채·특채와 국가자격증을 실전으로 준비",
                    "Heroic low-angle golden-hour tracking shot of a determined young Korean university student inspecting clean safety rescue gear and fire-safety equipment in a modern sunlit training lab, transitioning to a warm reassuring smile",
                    "clean unbranded navy safety training vest or solid dark casual jacket with zero text or patches",
                    "소방공무원(공채·특채) · 소방설비·방재 공공기관",
                    "화재 예방·진압·구조·구급 실무 교육 · 소방공무원 특채 및 국가자격증 집중 지원"
            ),
            new DepartmentDna(
                    "작업치료학과",
                    List.of("작업치료", "재활", "보건", "치료"),
                    "누군가의 소중한 일상을 되찾아 주는 따뜻한 손길!",
                    "의료·재활 전공은 내신 커트라인이 높다? → 면접 80%로 사람에 대한 진심과 가능성을 평가",
                    "Warm natural-light medium shot inside a bright clean rehabilitation practice studio where a compassionate young Korean university student gently guides tactile therapy tools with attentive eye contact and an encouraging smile",
                    "clean unbranded soft pastel cardigan or plain unprinted clinic practice top with zero logos or badges",
                    "작업치료사 국가면허 · 대학병원 · 재활전문병원 · 보건소",
                    "면접 80% 선발 · 국가면허 취득 맞춤형 교육 · 대학병원/재활센터 취업 연계"
            ),
            new DepartmentDna(
                    "뷰티코디네이션학과",
                    List.of("뷰티", "미용", "메이크업", "헤어", "네일", "피부"),
                    "거울 속 자신감을 디자인하는 K-뷰티 스튜디오!",
                    "미용 자격증만 따고 끝? → 1:1 실전 스튜디오에서 헤어·메이크업·스타일링 포트폴리오까지 완성",
                    "Editorial macro close-up under luminous vanity ring-light in a sleek modern beauty studio: delicate makeup brush touch and hair styling motion, pulling back smoothly to a proud radiant smile between student stylist and model",
                    "stylish unbranded minimalist black or cream casual studio attire with zero logos or text",
                    "K-뷰티 아티스트 · 헤어/메이크업 디자이너 · 뷰티숍 창업",
                    "헤어·메이크업·피부·네일 1:1 실전 스튜디오 · 국가자격증 동시 취득 지원"
            ),
            new DepartmentDna(
                    "건축인테리어학과",
                    List.of("건축", "인테리어", "공간", "설계"),
                    "머릿속으로 그리던 공간이 3D 도면에서 살아 움직인다!",
                    "건축은 어렵고 딱딱하다? → 3D 공간 렌더링과 미니어처 모형 제작으로 내 공간을 직접 설계",
                    "Slow dolly-in across a bright minimalist architecture studio desk where a young Korean student rotates a sleek illuminated architectural scale model beside a monitor glowing with clean abstract 3D spatial geometry (zero text)",
                    "minimalist unbranded monochrome knit or clean casual shirt with zero logos or patches",
                    "건축직 공무원 · 공간/인테리어 디자이너 · 건설사",
                    "3D 건축/인테리어 설계 실무 · 건축직 공무원 및 공간 디자인 전문 진로"
            ),
            new DepartmentDna(
                    "전기전자공학과",
                    List.of("전기", "전자", "반도체", "회로", "자동화"),
                    "세상을 깨우는 빛과 회로, 내 손끝에서 켜진다!",
                    "이론만 외우는 공대? → 실습실에서 회로·센서·자동화 시스템을 직접 연결하고 테스트",
                    "Crisp macro close-up of hands gently connecting glowing colorful LED circuit modules on a spotless lab workbench, smoothly racking focus to the young Korean student's excited smile as the circuit lights up",
                    "clean unbranded solid casual sweater or neat shirt with zero logos or patches",
                    "전기·전자 기술직 공무원 · 공기업 · 반도체/자동화 엔지니어",
                    "전기기사/산업기사 실무 중심 · 공기업 및 기술직 공무원 강세"
            ),
            new DepartmentDna(
                    "건설안전방재학과",
                    List.of("건설", "토목", "안전방재"),
                    "도시가 흔들리지 않게, 안전을 설계하는 젊은 전문가!",
                    "현장 기술직은 전망이 불투명하다? → 기술직 공무원·안전관리 전문가로 흔들림 없는 커리어",
                    "Cinematic golden-hour outdoor medium tracking shot of a confident young Korean university student operating sleek optical surveying gear on a sunlit green campus overlook with clean red-brick buildings in bokeh",
                    "clean unbranded casual field jacket or neat solid knitwear with zero text or patches",
                    "토목·건설 기술직 공무원 · 국가 안전관리 전문가 · 공기업",
                    "토목/건설안전 실무 자격증 · 도내 기술직 공무원 및 공공 인프라 취업 강세"
            ),
            new DepartmentDna(
                    "토지행정학과",
                    List.of("토지", "지적", "측량", "공간정보"),
                    "하늘에서 땅의 가치를 읽는 스마트 지적 전문가!",
                    "지적직이 생소하다? → 드론 측량과 공간정보로 전국 어디서나 귀한 지적직 공무원 배출",
                    "Smooth cinematic upward tilt as a sleek compact survey drone lifts off over the sunlit green Chungnam State University hillside while a focused young Korean student tracks its path with a clean handheld tablet",
                    "clean unbranded casual windbreaker or minimalist knitwear with zero logos or patches",
                    "지적직 공무원 · 한국국토정보공사(LX) · 공간정보 전문가",
                    "드론 측량·공간정보 실무 · 지적직 공무원 및 국토정보 공기업 특화"
            ),
            new DepartmentDna(
                    "환경에너지학과",
                    List.of("환경", "에너지", "탄소", "신재생"),
                    "지구의 내일을 바꾸는 그린테크, 내 전공이 되다!",
                    "환경 전공은 막연하다? → 탄소중립·신재생에너지 시대의 핵심 환경직 공무원과 공기업 직결",
                    "Luminous natural-light close-up in a spotless modern eco-lab with sparkling clean glass apparatus catching golden sunbeams, pulling back to a bright smiling young Korean student checking eco-energy data on a clean glowing screen",
                    "clean unbranded fresh white or sage casual knitwear with zero logos or text",
                    "환경직 공무원 · 신재생에너지 공기업 · ESG 환경 전문가",
                    "탄소중립·신재생에너지 현장 실무 · 환경직 공무원 및 공공기관 연계"
            ),
            new DepartmentDna(
                    "스마트농생명학과",
                    List.of("스마트농생명", "스마트팜", "스마트농업", "농생명", "영농", "농업"),
                    "태블릿 하나로 미래 농업을 코딩하는 청년 CEO!",
                    "농업은 힘들고 낡았다? → ICT 자동 제어 유리 온실과 충남 청년 정착 지원으로 미래 농생명 산업 선도",
                    "Sun-drenched cinematic glide through a futuristic glass smart-greenhouse glowing with lush green plants as a young Korean student taps a sleek tablet controlling gentle mist irrigation with an inspired smile",
                    "clean unbranded relaxed denim shirt or soft casual knitwear with zero logos or patches",
                    "청년 스마트팜 창업 · 농업 기술직 공무원 · 애그테크 연구원",
                    "ICT 스마트 온실·식물유전자원 실무 · 충남 청년 영농 창업·정착 지원 연계"
            ),
            new DepartmentDna(
                    "첨단기술융합학부",
                    List.of("첨단기술", "스마트기술", "융합학부", "조기취업", "계약학과"),
                    "입학과 동시에 취업 확정! 1.5년 만에 첨단기술 현장으로!",
                    "졸업하고 취업 걱정? → 조기취업형 계약학과로 전기·전자·환경 첨단 기업 취업과 학위를 한 번에",
                    "Dynamic push-in inside a sleek modern industrial tech lab as a focused young Korean student tests automated sensor modules alongside clean glowing telemetry screens with confident energy",
                    "clean unbranded dark casual knit or modern minimalist jacket with zero chest logos or patches",
                    "충남 첨단기업 조기취업 확정 · 전기/전자/환경 융합 엔지니어",
                    "조기취업형 계약학과(1.5년제) · 입학과 동시 취업 연계 · 등록금 부담 제로"
            )
    );

    private static final DepartmentDna DEFAULT_UNIVERSITY_DNA = new DepartmentDna(
            "충남도립대학교",
            List.of(),
            "등록금 걱정 때문에 꿈을 줄이지 마세요 — 여긴 등록금 0원 공립대학!",
            "지방 전문대는 부족할 거라는 편견 → 신입생 전액장학금 · 공직자 1,200명+ · 열정관 2인1실 기숙사 · 취업률 73%+",
            "Golden-hour cinematic glide over the sunlit red-brick Cheongyang campus nestled by green Chilgapsan hills, match-cutting into vibrant students collaborating energetically in a sunlit modern lab and laughing warmly along a cherry-blossom walkway",
            "stylish unbranded Korean college casual wear (solid knitwear, clean cardigan, or denim jacket) with zero chest logos or patches",
            "공직 진출(1,200명+) · 대기업/공기업 실무 취업(73%+)",
            UNIVERSITY_KILLER_FACTS_KO
    );

    private CnsuDepartmentDnaCatalog() {}

    /** 요청 학과명(또는 제목)에 가장 잘 맞는 충남도립대학교 학과 DNA를 반환합니다. */
    public static DepartmentDna resolve(String dept) {
        if (dept == null || dept.isBlank()) {
            return DEFAULT_UNIVERSITY_DNA;
        }
        String norm = dept.trim().toLowerCase(Locale.ROOT);
        for (DepartmentDna dna : CATALOG) {
            if (norm.contains(dna.deptName().toLowerCase(Locale.ROOT))) {
                return dna;
            }
            for (String kw : dna.matchKeywords()) {
                if (norm.contains(kw)) {
                    return dna;
                }
            }
        }
        return DEFAULT_UNIVERSITY_DNA;
    }

    /** Step 2 코치 · Step 3 3안 기획 · 수험생 매력도 AI 심사에 주입할 학과 디렉팅 브리프 블록을 생성합니다. */
    public static String formatDirectorBrief(String dept) {
        DepartmentDna dna = resolve(dept);
        String attireArc = resolvePracticeAttireArcNote(dna.deptName());
        boolean isPublicServiceDept = dna.deptName().contains("행정") || dna.deptName().contains("경찰")
                || dna.deptName().contains("소방") || dna.deptName().contains("토지")
                || dna.deptName().contains("건설") || dna.deptName().contains("환경")
                || dna.deptName().equals("충남도립대학교");
        String uniFacts = isPublicServiceDept
                ? UNIVERSITY_KILLER_FACTS_KO
                : "충청남도 설립 공립대학 · 신입생 등록금 전액장학금(실부담 0원) · 취업률 73%+ 최상위권 · "
                        + "신입생 우선 배정 열정관(2인1실)/청춘관 기숙사 + 연 100만 원 주거장학금 · 주말 무료 통학버스 · 칠갑산 청양 힐링 캠퍼스";
        return "[충남도립대학교 & 학과 스토리텔링 DNA]\n"
                + "- 대학 공통 킬러 팩트: " + uniFacts + "\n"
                + "- 대상 학과: " + dna.deptName() + " (" + dna.verifiedDeptFactKo() + ")\n"
                + "- 수험생 공감 훅 참고: " + dna.teenHookKo() + "\n"
                + "- 편견 깨기 반전 포인트: " + dna.misconceptionTwistKo() + "\n"
                + "- 시그니처 행동 액션 샷(영문 참고): " + dna.signatureActionShotEn() + "\n"
                + "- 자연스러운 복장 가이드: " + dna.authenticWardrobeEn()
                + (attireArc.isEmpty() ? "" : "\n- 의상 전환 아크(v4.1): " + attireArc) + "\n"
                + "- 진로 선망 페이오프: " + dna.careerPayoffKo();
    }

    /**
     * 사용자가 컷별 핵심 내용 목록을 직접 지정한 경우, 사용자가 적지 않은 대학 주제(기숙사·공직 등)를
     * 덮어쓰지 않고 해당 학과의 시각 액션·복장·연출 문법만 안전하게 주입하는 경량 브리프를 생성합니다.
     */
    public static String formatVisualCraftBrief(String dept) {
        DepartmentDna dna = resolve(dept);
        String attireArc = resolvePracticeAttireArcNote(dna.deptName());
        return "[학과 시네마 연출 DNA — 사용자 컷별 핵심 내용을 최우선 보존]\n"
                + "- 대상 학과: " + dna.deptName() + "\n"
                + "- 시그니처 행동 액션 샷(영문 참고): " + dna.signatureActionShotEn() + "\n"
                + "- 자연스러운 복장 가이드: " + dna.authenticWardrobeEn()
                + (attireArc.isEmpty() ? "" : "\n- 의상 전환 아크(v4.1): " + attireArc);
    }

    /** 실습복·유니폼 특화 학과일 때 1컷 사복 공감 훅 → 2·3컷 무지 학과 실습복 변신 매치컷 가이드를 반환합니다. */
    public static String resolvePracticeAttireArcNote(String deptName) {
        if (deptName == null) return "";
        return switch (deptName) {
            case "호텔조리제빵학과" -> "Keep exact same face & hair; Cut 1 casual Korean college outfit -> Cut 2-3 match-cut transformation into crisp unbranded white double-breasted chef coat and dark apron (ZERO chest logos/embroidery) inside the kitchen!";
            case "소방안전관리학과" -> "Keep exact same face & hair; Cut 1 casual college knitwear -> Cut 2-3 match-cut transformation into clean unbranded navy rescue safety training vest & gloves (ZERO text/patches) during safety drill!";
            case "경찰행정학과" -> "Keep exact same face & hair; Cut 1 casual college jacket -> Cut 2-3 crisp unbranded athletic martial-arts/fitness training attire inside sunlit gym!";
            case "작업치료학과" -> "Keep exact same face & hair; Cut 1 soft casual cardigan -> Cut 2-3 clean unbranded pastel rehabilitation clinic practice top inside bright therapy studio!";
            case "뷰티코디네이션학과" -> "Keep exact same face & hair; Cut 1 stylish casual knit -> Cut 2-3 chic unbranded minimalist black beauty stylist apron inside luminous studio!";
            default -> "";
        };
    }
}
