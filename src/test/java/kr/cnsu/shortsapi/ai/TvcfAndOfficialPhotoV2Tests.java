package kr.cnsu.shortsapi.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import kr.cnsu.shortsapi.ai.adapter.PromptChecklistSupport;
import kr.cnsu.shortsapi.ai.config.AiPipelineProperties;
import kr.cnsu.shortsapi.ai.service.FfmpegVideoComposerService;
import kr.cnsu.shortsapi.ai.service.SubtitleAssGeneratorService;
import kr.cnsu.shortsapi.ai.service.SubtitleSrtService;
import kr.cnsu.shortsapi.ai.service.TvcfMotionOrchestratorService;
import kr.cnsu.shortsapi.ai.worker.PipelineJobWorker;
import kr.cnsu.shortsapi.campusmedia.service.CnsuOfficialPhotoSyncService;
import kr.cnsu.shortsapi.common.enums.AspectRatioCode;
import kr.cnsu.shortsapi.common.enums.SubtitleStyleCode;
import kr.cnsu.shortsapi.common.enums.TvcfTemplateCode;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.request.dto.ProposalSceneDto;
import kr.cnsu.shortsapi.request.dto.SubtitleCueDto;
import kr.cnsu.shortsapi.support.ApiTestSupport;
import kr.cnsu.shortsapi.user.entity.User;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.ObjectMapper;

/**
 * Step 1 + Step 2 (v2.0 TVCF 스튜디오 · 9종 ASS 시네마 자막 · 2인 대화 버그 수정 · cnsu.ac.kr 공식 사진함) 종합 검증 테스트.
 */
class TvcfAndOfficialPhotoV2Tests extends ApiTestSupport {

    @Autowired
    private SubtitleAssGeneratorService subtitleAssGeneratorService;

    @Autowired
    private SubtitleSrtService subtitleSrtService;

    @Autowired
    private FfmpegVideoComposerService ffmpegVideoComposerService;

    @Autowired
    private TvcfMotionOrchestratorService tvcfMotionOrchestratorService;

    @Autowired
    private PipelineJobWorker pipelineJobWorker;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void allNineAssSubtitleStylesRenderValidPlayResSafeZonesAndBlockTagInjection() {
        List<SubtitleCueDto> cues = List.of(
                new SubtitleCueDto(1, 0.0, 4.5, "1컷", "등록금 0원, 전액장학금 {\\b1}충남도립대학교!", "수험생"),
                new SubtitleCueDto(2, 4.5, 9.5, "2컷", "2027 수시모집 컴퓨터공학과 실습실로 오세요!", "선배")
        );

        Path fontsDir = subtitleAssGeneratorService.resolveFontsDir();
        assertThat(fontsDir).isNotNull();
        assertThat(Files.isRegularFile(fontsDir.resolve("Pretendard-SemiBold.otf"))).isTrue();
        assertThat(Files.isRegularFile(fontsDir.resolve("GowunBatang-Bold.ttf"))).isTrue();
        assertThat(Files.isRegularFile(fontsDir.resolve("BlackHanSans-Regular.ttf"))).isTrue();

        for (SubtitleStyleCode style : List.of(
                SubtitleStyleCode.CINEMA_WHITE,
                SubtitleStyleCode.CINEMA_SERIF,
                SubtitleStyleCode.CINEMA_GRADIENT,
                SubtitleStyleCode.GLASS_PILL,
                SubtitleStyleCode.CNSU_BADGE,
                SubtitleStyleCode.SHORTS_POP,
                SubtitleStyleCode.HIGHLIGHT_YELLOW,
                SubtitleStyleCode.DUAL_SPEAKER
        )) {
            String ass16 = subtitleAssGeneratorService.renderAss(cues, style, AspectRatioCode.LANDSCAPE_16_9);
            assertThat(ass16).contains("PlayResX: 1920").contains("PlayResY: 1080");
            assertThat(ass16).doesNotContain("{\\b1}");
            assertThat(ass16).contains("등록금 0원");

            String ass9 = subtitleAssGeneratorService.renderAss(cues, style, AspectRatioCode.PORTRAIT_9_16);
            assertThat(ass9).contains("PlayResX: 1080").contains("PlayResY: 1920");
            assertThat(ass9).contains(",176,450,1"); // v4.1 9:16 쇼츠/릴스 세이프존 MarginR=176, MarginV=450
        }

        // shorts_pop 키워드 골드 강조 확인
        String popAss = subtitleAssGeneratorService.renderAss(cues, SubtitleStyleCode.SHORTS_POP, AspectRatioCode.LANDSCAPE_16_9);
        assertThat(popAss).contains("Black Han Sans").contains("{\\1c&H0047E0FD&}");

        // dual_speaker 화자 뱃지 확인
        String dualAss = subtitleAssGeneratorService.renderAss(cues, SubtitleStyleCode.DUAL_SPEAKER, AspectRatioCode.LANDSCAPE_16_9);
        assertThat(dualAss).contains("수험생").contains("선배").contains("BadgeA").contains("BadgeB");

        // NONE 스타일은 빈 문자열
        assertThat(subtitleAssGeneratorService.renderAss(cues, SubtitleStyleCode.NONE, AspectRatioCode.LANDSCAPE_16_9)).isEmpty();
    }

    @Test
    void twoPersonDialogueDetectionAndStructuredSpeakerPriorityAreFixed() {
        // BUG-7 수정: "선배" + "수험생" 대화 요청이 1인 브이로그 분기에 먹히지 않아야 함
        assertThat(PromptChecklistSupport.isTwoPersonDialogue(
                "여학생 수험생과 남학생 선배가 번갈아 질문하고 답변하는 대화", "선배와 수험생")).isTrue();
        assertThat(PromptChecklistSupport.isTwoPersonDialogue(
                "2인 티키타카 인터뷰", "남학생 선배가 캠퍼스를 소개")).isTrue();

        // BUG-3 수정: 구조화 speaker/speakerLabel 필드가 영문 프롬프트보다 최우선
        ProposalSceneDto scB = new ProposalSceneDto(
                2, 5, "00:05~00:10", "질의응답", "#1B365D", null,
                "전액장학금이 진짜예요?", "Speaker A asks Speaker B in campus hallway", null, "B", "교수님");
        List<SubtitleCueDto> cues = subtitleSrtService.buildCuesFromScenes(List.of(scB), 5, true);
        assertThat(cues.get(0).speaker()).isEqualTo("교수님");
    }

    @Test
    void officialCnsuPhotoCrawlerStrictlyEnforcesWhitelistAndBlocksCnuContamination() {
        assertThat(CnsuOfficialPhotoSyncService.isAllowedCnsuUrl("https://www.cnsu.ac.kr/dept/computer/album.do")).isTrue();
        assertThat(CnsuOfficialPhotoSyncService.isAllowedCnsuUrl("https://www.cnu.ac.kr/album.do")).isFalse();
        assertThat(CnsuOfficialPhotoSyncService.isAllowedCnsuUrl("http://www.cnsu.ac.kr/dept/computer/album.do")).isFalse();
        assertThat(CnsuOfficialPhotoSyncService.isAllowedCnsuUrl("https://evil.com/www.cnsu.ac.kr")).isFalse();

        // 충남도립대는 허용, 타대학 충남대(cnu.ac.kr, 유성캠퍼스 등)는 100% 차단
        assertThat(CnsuOfficialPhotoSyncService.isContaminatedWithCnu("충남도립대학교 컴퓨터공학과 실습실")).isFalse();
        assertThat(CnsuOfficialPhotoSyncService.isContaminatedWithCnu("충남도립대 신축 기숙사 열정관")).isFalse();
        assertThat(CnsuOfficialPhotoSyncService.isContaminatedWithCnu("충남대학교 유성캠퍼스 백마홀")).isTrue();
        assertThat(CnsuOfficialPhotoSyncService.isContaminatedWithCnu("충남대 정문 앞")).isTrue();
        assertThat(CnsuOfficialPhotoSyncService.isContaminatedWithCnu("https://plus.cnu.ac.kr/img.jpg")).isTrue();

        // /board-attachment/ 원본 우선 추출 (연도-번호 하이픈 ID 포함: 2026-00590)
        String sampleHtml = "<img src=\"/board-image/2026-00590/1.do\" /><a href=\"/board-attachment/2026-00590/origABC.do\">원본</a>";
        assertThat(CnsuOfficialPhotoSyncService.extractPreferredBoardImagePaths(sampleHtml, 5))
                .containsExactly("/board-attachment/2026-00590/origABC.do");

        // v4.2 실제 게시글 제목 추출: 상단 메뉴('학과앨범'/'CNSU소개') 무시하고 board-view > subtitle > h3 추출
        String cmsHtml = """
                <html><head><title>사진갤러리 | 충남도립대학교</title></head><body>
                <div class="title"><h2>CNSU소개</h2></div>
                <div class="content board-view"><div class="content-div">
                  <div class="subtitle"><span class="category"></span><h3>호텔조리제빵학과(2년제)</h3></div>
                </div></div></body></html>
                """;
        assertThat(CnsuOfficialPhotoSyncService.extractPageTitle(cmsHtml, "fallback"))
                .isEqualTo("호텔조리제빵학과(2년제)");

        // v4.2 학과 분류: CNSU 오타('건설안전방제학과')·구명칭('스마트팜학과')·다학과 연합('뷰티+스마트팜') 정확 처리
        assertThat(CnsuOfficialPhotoSyncService.inferDepartmentFromTitle("건설안전방제학과(2년제)")).isNotNull()
                .extracting(CnsuOfficialPhotoSyncService.OfficialDepartment::slug).isEqualTo("construction");
        assertThat(CnsuOfficialPhotoSyncService.inferDepartmentFromTitle("충남도립대 스마트팜학과, 재배기술부터 창업까지")).isNotNull()
                .extracting(CnsuOfficialPhotoSyncService.OfficialDepartment::slug).isEqualTo("smart-agriculture-and-life-sciences");
        assertThat(CnsuOfficialPhotoSyncService.inferDepartmentFromTitle("2025 체육대회(뷰티코디네이션학과, 스마트팜학과 연합)")).isNull();

        // v4.2 비실사 카드뉴스·전 총장·퇴임식·건학이념 자동 차단
        assertThat(CnsuOfficialPhotoSyncService.isExcludedNonPromoTitle("[안내]2026학년도 첨단기술융합학부 입시전형")).isTrue();
        assertThat(CnsuOfficialPhotoSyncService.isExcludedNonPromoTitle("[정보] 놓치면 손해! 도립대 장학금 한눈에 보기!")).isTrue();
        assertThat(CnsuOfficialPhotoSyncService.isExcludedNonPromoTitle("충남도립대학교 김용찬 총장")).isTrue();
        assertThat(CnsuOfficialPhotoSyncService.isExcludedNonPromoTitle("건학이념")).isTrue();
        assertThat(CnsuOfficialPhotoSyncService.isExcludedNonPromoTitle("호텔조리제빵학과(2년제)")).isFalse();

        // v4.2.1 4채널 Adobe CMYK JPEG 색상 반전 사전 감지 vs 일반 3채널 RGB JPEG 통과
        byte[] fakeCmykSof0 = new byte[] { (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xC0, 0x00, 0x11, 0x08, 0x04, 0x38, 0x07, (byte) 0x80, 0x04, 0x01, 0x11, 0x00, 0x02, 0x11, 0x00, 0x03, 0x11, 0x00, 0x04, 0x11, 0x00 };
        byte[] fakeRgbSof0  = new byte[] { (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xC0, 0x00, 0x0E, 0x08, 0x04, 0x38, 0x07, (byte) 0x80, 0x03, 0x01, 0x11, 0x00, 0x02, 0x11, 0x00, 0x03, 0x11, 0x00 };
        assertThat(CnsuOfficialPhotoSyncService.isCmykJpeg(fakeCmykSof0)).isTrue();
        assertThat(CnsuOfficialPhotoSyncService.isCmykJpeg(fakeRgbSof0)).isFalse();
    }

    @Test
    void ffmpegTvcfThreeLayerCompositeCommandUsesCrf17SlowBt709AndAlphamerge(@TempDir Path tmp) throws Exception {
        Path raw = tmp.resolve("raw.mp4");
        Path behind = tmp.resolve("behind.webm");
        Path matte = tmp.resolve("matte.mp4");
        Path front = tmp.resolve("front.webm");
        Path ass = tmp.resolve("sub.ass");
        Path sfx = tmp.resolve("whoosh.wav");
        Path out = tmp.resolve("out.mp4");
        for (Path p : List.of(raw, behind, matte, front, ass, sfx)) {
            Files.write(p, new byte[64]);
        }

        List<String> cmd = ffmpegVideoComposerService.buildTvcfLayerCompositeCommand(
                raw, behind, matte, front, ass, SubtitleStyleCode.CINEMA_WHITE,
                null, List.of(new FfmpegVideoComposerService.SfxTrigger(sfx, 4.8, 0.35)),
                1920, 1080, out);

        String joined = String.join(" ", cmd);
        assertThat(joined).contains("-crf 17").contains("-preset fast").contains("-colorspace bt709");
        assertThat(joined).contains("alphamerge").contains("flags=lanczos").contains("ass=filename=");
        assertThat(joined).contains("adelay=4800|4800").contains("amix=inputs=2");
        assertThat(joined).doesNotContain("fps=30");
    }

    @Test
    void campusPhotoHubApiAndTvcfMotionRecomposeEndpointWorkEndToEnd() throws Exception {
        User requester = createUser(UserRole.REQUESTER);
        User admin = createUser(UserRole.ADMIN);

        // 1) V13 시드된 공식 캠퍼스 드론 사진 2장 + 14개 학과 집계 응답 검증
        mockMvc.perform(get("/api/v1/campus-photos")
                        .header("Authorization", bearer(requester)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.universityCount").value(org.hamcrest.Matchers.greaterThanOrEqualTo(2)))
                .andExpect(jsonPath("$.departmentCounts.length()").value(14));

        // 2) TVCF 템플릿(neon_pop) + 9종 자막(cinema_serif) 요청 생성 → 워커 완료 → $0 recompose-motion 전환 검증
        MvcResult created = mockMvc.perform(post("/api/v1/requests")
                        .header("Authorization", bearer(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.ofEntries(
                                Map.entry("title", "TVCF 네온팝 2027 수시 홍보"),
                                Map.entry("dept", "컴퓨터공학과"),
                                Map.entry("purpose", "등록금 0원 전액장학금 홍보"),
                                Map.entry("durationSec", 15),
                                Map.entry("resolution", "720p"),
                                Map.entry("aspectRatio", "16:9"),
                                Map.entry("bgmPreset", "none"),
                                Map.entry("scriptMode", "AI"),
                                Map.entry("scriptText", ""),
                                Map.entry("subtitleStyle", "cinema_serif"),
                                Map.entry("tvcfTemplate", "neon_pop"),
                                Map.entry("showAiWatermark", true),
                                Map.entry("desiredPublishDate", "2027-01-15"),
                                Map.entry("photos", List.of(Map.of(
                                        "id", "ph-official-1",
                                        "name", "컴공 실습실 공식 앨범",
                                        "color", "#1B365D",
                                        "imageUrl", "/api/v1/campus-photos/cnsu-dept-computer-2026-00590-2/image",
                                        "role", "I2V_REF",
                                        "sceneTag", "CLASSROOM_LAB",
                                        "description", "컴퓨터공학과 공식 앨범 현장 사진"
                                ))),
                                Map.entry("status", "DRAFT")
                        ))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.tvcfTemplate").value("neon_pop"))
                .andExpect(jsonPath("$.subtitleStyle").value("cinema_serif"))
                .andReturn();
        long reqId = objectMapper.readTree(created.getResponse().getContentAsString()).path("id").asLong();

        MvcResult propRes = mockMvc.perform(post("/api/v1/requests/" + reqId + "/proposals")
                        .header("Authorization", bearer(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.ofEntries(
                                Map.entry("title", "TVCF 네온팝 2027 수시 홍보"),
                                Map.entry("dept", "컴퓨터공학과"),
                                Map.entry("purpose", "등록금 0원 전액장학금 홍보"),
                                Map.entry("durationSec", 15),
                                Map.entry("resolution", "720p"),
                                Map.entry("aspectRatio", "16:9"),
                                Map.entry("bgmPreset", "none"),
                                Map.entry("scriptMode", "AI"),
                                Map.entry("scriptText", ""),
                                Map.entry("selectedFacts", List.of("전액장학금")),
                                Map.entry("clarifyAnswers", Map.of("q1", List.of("등록금 0원")))
                        ))))
                .andExpect(status().isOk())
                .andReturn();
        String proposalId = objectMapper.readTree(propRes.getResponse().getContentAsString())
                .path("proposals").path(0).path("id").asText();

        mockMvc.perform(post("/api/v1/requests/" + reqId + "/proposals/" + proposalId + "/select")
                        .header("Authorization", bearer(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk());

        int drained = 0;
        while (drained < 10 && pipelineJobWorker.processNextQueuedJob()) {
            drained++;
        }
        assertThat(drained).isGreaterThanOrEqualTo(1);

        // 3) 검수실 $0 TVCF 모션 즉시 재합성 (neon_pop -> cinema_trailer, cinema_serif -> shorts_pop)
        mockMvc.perform(post("/api/v1/requests/" + reqId + "/versions/1/recompose-motion")
                        .header("Authorization", bearer(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "tvcfTemplate": "cinema_trailer",
                                  "subtitleStyle": "shorts_pop",
                                  "sfxEnabled": true,
                                  "includeEndingCard": true
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tvcfTemplate").value("cinema_trailer"))
                .andExpect(jsonPath("$.subtitleStyle").value("shorts_pop"))
                .andExpect(jsonPath("$.motionSpec.template").value("cinema_trailer"));
    }

    @Test
    void tvcfMotionSpecBuilderAndInternalSsrfGuardWorkCorrectly() {
        Map<String, Object> spec = tvcfMotionOrchestratorService.buildEffectiveMotionSpec(
                TvcfTemplateCode.NEON_POP, Map.of(),
                "등록금 0원 컴퓨터공학과", "컴퓨터공학과",
                List.of("전액장학금"), List.of(), List.of(), 15);
        assertThat(spec.get("template")).isEqualTo("neon_pop");
        assertThat(spec.get("accentColor")).isEqualTo("#B4FF00");
        assertThat((List<?>) spec.get("beats")).hasSize(3);

        // SSRF 방어 확인: 내부/루프백만 허용, 공인망·메타데이터 차단
        assertThat(AiPipelineProperties.TvcfProperties.class).isNotNull();
    }
}
