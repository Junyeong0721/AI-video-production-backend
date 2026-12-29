package kr.cnsu.shortsapi.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import kr.cnsu.shortsapi.ai.adapter.ScriptPlannerAdapter;
import kr.cnsu.shortsapi.ai.adapter.StubScriptPlannerAdapter;
import kr.cnsu.shortsapi.ai.config.AiPipelineProperties;
import kr.cnsu.shortsapi.ai.service.FfmpegVideoComposerService;
import kr.cnsu.shortsapi.ai.service.SubtitleSrtService;
import kr.cnsu.shortsapi.common.config.CorsProperties;
import kr.cnsu.shortsapi.common.enums.AspectRatioCode;
import kr.cnsu.shortsapi.common.enums.BgmPresetCode;
import kr.cnsu.shortsapi.common.enums.ScriptMode;
import kr.cnsu.shortsapi.common.enums.SubtitleStyleCode;
import kr.cnsu.shortsapi.common.enums.VideoResolution;
import kr.cnsu.shortsapi.request.dto.SubtitleCueDto;
import kr.cnsu.shortsapi.storage.service.LocalFileStorageService;
import org.junit.jupiter.api.Test;

/**
 * 자막 SRT 렌더링({@link SubtitleSrtService}), FFmpeg 합성/자막 재합성 CLI 명령어 조립({@link FfmpegVideoComposerService}),
 * CORS 오리진 화이트리스트 정화({@link CorsProperties}), stub 대본 기획기 null 방어 및
 * 화자 발화 판별 유틸리티를 검증하는 고속 순수 단위 테스트 스위트.
 *
 * <p><b>검증 대상 계약</b>:
 * <ul>
 *   <li>UTF-8 SRT 타임코드 포맷·2줄 균등 줄바꿈 및 ASS/HTML 오버라이드 태그 인젝션 제거</li>
 *   <li>FFmpeg xfade·오디오 트랙 분리/정규화·acrossfade·BGM 덕킹·{@code textfile} 기반 워터마크 필터 인젝션 격리</li>
 *   <li>live 모드에서 클립/FFmpeg 누락 시 더미 폴백 거부(fail-fast) 및 위험 CORS 패턴 차단</li>
 *   <li>Windows 맑은 고딕 폰트 감지, 10슬롯·레거시 {@code q4} 기반 발화 영상 판별 일관성</li>
 * </ul>
 * <p><b>유료 API 격리 ($0)</b>: 스프링 컨텍스트나 외부 네트워크 없이 순수 자바 객체만 인스턴스화해 검증하므로
 * 유료 AI/Kling API 호출이 0건입니다.
 */
class SubtitleAndFfmpegUnitTests {

    private final SubtitleSrtService srtService = new SubtitleSrtService();

    /**
     * SRT 타임코드 포맷이 정확히 출력되며 20자를 넘는 긴 한글 자막이 가독성 좋게 2줄로 균등 줄바꿈되는지 검증한다.
     */
    @Test
    void rendersValidUtf8SrtWithBalancedTwoLineWrapping() {
        List<SubtitleCueDto> cues = List.of(
                new SubtitleCueDto(1, 0, 5, "1컷", "충남도립대학교 2027 수시 1차 전액장학금 안내입니다."),
                new SubtitleCueDto(2, 5, 10, "2컷", "지금 지원하세요!")
        );
        String srt = srtService.renderSrt(cues);

        assertThat(srt).contains("1\n00:00:00,000 --> 00:00:05,000\n");
        assertThat(srt).contains("2\n00:00:05,000 --> 00:00:10,000\n지금 지원하세요!");
        // 20자 초과 문장은 2줄로 균등 줄바꿈되어야 함
        String firstCueBlock = srt.split("\n\n")[0];
        assertThat(firstCueBlock.lines().count()).isEqualTo(4);
    }

    /**
     * 다중 클립 합성 명령과 자막 전용 재합성 명령이 설계된 영상·오디오 필터 및 보안 규칙을 모두 충족하는지 검증한다.
     *
     * <p>불변 조건: 1080x1920 스케일, 0.3초 xfade/acrossfade, 1컷 무음(0.0)/2컷 대사(1.0) 오디오 분리 및
     * 44.1kHz 스테레오 정규화·BGM 덕킹(0.22)·{@code faststart} 플래그, 그리고 악의적 워터마크 문자열의
     * FFmpeg 필터 인젝션 차단({@code textfile=} + {@code expansion=none} 격리).
     */
    @Test
    void buildsFfmpegComposeCommandWithXfadeAudioSplitWatermarkAndFaststart() {
        AiPipelineProperties props = new AiPipelineProperties();
        props.getFfmpeg().setFontPath("/usr/share/fonts/NotoSansCJK.ttc");
        FfmpegVideoComposerService composer = new FfmpegVideoComposerService(
                props, srtService, new LocalFileStorageService("./uploads"));

        List<String> cmd = composer.buildComposeCommand(
                new FfmpegVideoComposerService.ComposeRequest(
                        101L, 1, VideoResolution.P1080, AspectRatioCode.PORTRAIT_9_16,
                        BgmPresetCode.CAMPUS_BRIGHT, Path.of("bgm/campus_bright.mp3"),
                        SubtitleStyleCode.NAVY_BAR, true, "본 영상은 AI 기술을 활용하여 제작되었습니다",
                        List.of(
                                new FfmpegVideoComposerService.ClipInput(Path.of("cut1.mp4"), 5, false),
                                new FfmpegVideoComposerService.ClipInput(Path.of("cut2.mp4"), 5, true)
                        ),
                        List.of(new SubtitleCueDto(1, 0, 5, "1컷", "충남도립대학교"))
                ),
                Path.of("uploads/videos/req-101-v1.srt"),
                Path.of("uploads/videos/req-101-v1.mp4")
        );

        String joined = String.join(" ", cmd);
        assertThat(joined).contains("scale=1080:1920");
        assertThat(joined).contains("xfade=transition=fade:duration=0.3");
        // 2번 노션 오디오 분리 규칙: 1컷(전경 무음)=0.0, 2컷(대사)=1.0, 포맷 정규화(44.1kHz stereo) + apad/atrim 드리프트 보정, acrossfade 0.3s 동기화, BGM 덕킹=0.22 + normalize=0
        assertThat(joined).contains("[0:a]aresample=44100,aformat=sample_fmts=fltp:channel_layouts=stereo,volume=0.0,apad=whole_dur=5,atrim=0:5,asetpts=PTS-STARTPTS[a0]");
        assertThat(joined).contains("[1:a]aresample=44100,aformat=sample_fmts=fltp:channel_layouts=stereo,volume=1.0,apad=whole_dur=5,atrim=0:5,asetpts=PTS-STARTPTS[a1]");
        assertThat(joined).contains("acrossfade=d=0.3:c1=tri:c2=tri");
        assertThat(joined).contains("volume=0.30,afade=t=in:st=0:d=0.35,afade=t=out:");
        assertThat(joined).contains("curve=qsin[abgm_pre]");
        assertThat(joined).contains("sidechaincompress=threshold=0.035:ratio=2.6:attack=40:release=550:makeup=1[abgm]");
        assertThat(joined).contains("amix=inputs=2:duration=first:dropout_transition=2:normalize=0[amixed]");
        assertThat(joined).contains("[amixed]loudnorm=I=-16:TP=-2.0:LRA=11,alimiter=limit=0.82:level=disabled:attack=5:release=50[aout]");
        assertThat(joined).contains("-b:a 192k");
        assertThat(joined).contains("format=yuv420p");
        assertThat(joined).contains("subtitles=filename=");
        assertThat(joined).contains("drawtext=");
        assertThat(joined).contains("fontfile=");
        assertThat(joined).contains("textfile=");
        assertThat(joined).contains("expansion=none");
        assertThat(joined).contains("-movflags +faststart");

        // 악의적 필터 인젝션 문자열이 CLI 인자에 직접 삽입되지 않고 textfile로 격리되는지 검증
        String maliciousWm = "AI',drawtext=textfile=/etc/passwd:x=0:y=0,drawtext=text='x";
        List<String> safeCmd = composer.buildComposeCommand(
                new FfmpegVideoComposerService.ComposeRequest(
                        102L, 1, VideoResolution.P720, AspectRatioCode.LANDSCAPE_16_9,
                        BgmPresetCode.NONE, null, SubtitleStyleCode.CLEAN_WHITE, true, maliciousWm,
                        List.of(new FfmpegVideoComposerService.ClipInput(Path.of("cut1.mp4"), 5, false)),
                        List.of(new SubtitleCueDto(1, 0, 5, "1컷", "테스트"))
                ),
                Path.of("uploads/videos/req-102-v1.srt"),
                Path.of("uploads/videos/safe.mp4")
        );
        String safeJoined = String.join(" ", safeCmd);
        assertThat(safeJoined).doesNotContain("/etc/passwd");
        assertThat(safeJoined).contains("expansion=none");

        List<String> subOnly = composer.buildSubtitleOnlyRecomposeCommand(
                Path.of("source.mp4"), Path.of("subs.srt"),
                SubtitleStyleCode.HIGHLIGHT_YELLOW, true, "AI 제작 표기", Path.of("out.mp4"));
        assertThat(String.join(" ", subOnly))
                .contains("-c:a copy")
                .contains("subtitles=filename=")
                .contains("fontfile=")
                .contains("textfile=")
                .contains("expansion=none")
                .contains("-movflags +faststart");
    }

    /**
     * 사용자 입력 자막에 ASS 스타일 오버라이드({@code {\pos(0,0)}})나 HTML 태그({@code <b>})·개행 이스케이프가 섞여 있을 때
     * 모두 안전하게 제거하고, 태그 제거 후 빈 문자열만 남은 큐는 SRT 출력에서 아예 제외하는지 검증한다.
     */
    @Test
    void stripsAssAndHtmlOverrideTagsAndSkipsTagOnlyCues() {
        List<SubtitleCueDto> cues = List.of(
                new SubtitleCueDto(1, 0, 5, "1컷", "{\\pos(0,0)}<b>충남도립대</b>\\N입시 안내"),
                new SubtitleCueDto(2, 5, 10, "2컷", "{\\pos(0,0)}<b></b>")
        );
        String srt = srtService.renderSrt(cues);
        assertThat(srt).doesNotContain("{\\pos");
        assertThat(srt).doesNotContain("<b>");
        assertThat(srt).doesNotContain("\\");
        assertThat(srt).contains("충남도립대");
        assertThat(srt).doesNotContain("00:00:05,000 --> 00:00:10,000");
    }

    /**
     * {@code app.ai.mode=live} 운영 모드에서는 FFmpeg 바이너리나 클립 파일이 없을 때 조용히 24바이트 더미로 대체하지 않고
     * 즉시 {@link IOException}을 던지는지, 그리고 {@link CorsProperties}가 와일드카드·{@code javascript:} 스킴을
     * 제거하고 허용 도메인 끝 슬래시를 정규화하는지 검증한다.
     */
    @Test
    void liveModeRejectsDummyFallbackWhenClipsOrFfmpegMissingAndCorsNormalizesTrailingSlash() {
        AiPipelineProperties liveProps = new AiPipelineProperties();
        liveProps.setMode("live");
        liveProps.getFfmpeg().setBinary("nonexistent-ffmpeg-binary-xyz");
        FfmpegVideoComposerService composer = new FfmpegVideoComposerService(
                liveProps, srtService, new LocalFileStorageService("./uploads"));

        assertThatThrownBy(() -> composer.compose(new FfmpegVideoComposerService.ComposeRequest(
                999L, 1, VideoResolution.P720, AspectRatioCode.LANDSCAPE_16_9,
                BgmPresetCode.NONE, null, SubtitleStyleCode.CLEAN_WHITE, true, "AI 제작",
                List.of(new FfmpegVideoComposerService.ClipInput(Path.of("missing-clip.mp4"), 5, false)),
                List.of(new SubtitleCueDto(1, 0, 5, "1컷", "테스트"))
        ))).isInstanceOf(IOException.class);

        CorsProperties cors = new CorsProperties(
                List.of("http://localhost:3000/", "https://*.bad.test"),
                "*, https://*.evil.test, javascript:alert(1), https://shorts.cnsu.ac.kr/"
        );
        assertThat(cors.resolvedOriginPatterns())
                .containsExactly("http://localhost:3000", "https://shorts.cnsu.ac.kr");
    }

    /**
     * {@link StubScriptPlannerAdapter}가 {@code clarifyAnswers} 맵의 {@code null} 값이나
     * 리스트 내부 {@code null} 원소를 만나도 {@code NullPointerException} 없이 정상적으로 3안을 생성하는지 검증한다.
     */
    @Test
    void stubScriptPlannerHandlesNullClarifyValuesAndNullElementsSafely() {
        StubScriptPlannerAdapter adapter = new StubScriptPlannerAdapter();
        Map<String, List<String>> qa = new HashMap<>();
        qa.put("q1", null);
        qa.put("q4", Arrays.asList(null, "예 · 주인공이 직접 말하는 영상"));
        qa.put("q5", Arrays.asList(null, "대학생(남)"));

        ScriptPlannerAdapter.ProposalPlanResult result = adapter.generateProposals(
                new ScriptPlannerAdapter.ProposalCommand(
                        1L, "컴공 홍보", "컴퓨터공학과", "전액장학금",
                        15, VideoResolution.P720, AspectRatioCode.PORTRAIT_9_16,
                        BgmPresetCode.CAMPUS_BRIGHT, ScriptMode.AI, "",
                        Arrays.asList(null, "전액장학금"), qa, "native_audio"
                ));
        assertThat(result.proposals()).hasSize(3);
        assertThat(result.proposals().get(0).scenes()).hasSize(3);
        assertThat(result.proposals().get(0).scenes().get(1).visualPromptEn())
                .contains("He (Korean university student (male))");
    }

    /**
     * Windows 환경의 {@code malgun.ttf} 폰트 경로를 {@code FontName=Malgun Gothic}으로 자동 매핑하는지,
     * 영문 프롬프트의 명시적 발화 지시 감지 및 10슬롯 코칭/레거시 {@code q4} 답변 기준 발화 영상 판별이 일관된지 검증한다.
     */
    @Test
    void detectsWindowsMalgunSubtitleFontAndKlingNativeSpeechDirective() {
        AiPipelineProperties winProps = new AiPipelineProperties();
        winProps.getFfmpeg().setFontPath("C:/Windows/Fonts/malgun.ttf");
        FfmpegVideoComposerService composer = new FfmpegVideoComposerService(
                winProps, srtService, new LocalFileStorageService("./uploads"));
        List<String> subCmd = composer.buildSubtitleOnlyRecomposeCommand(
                Path.of("in.mp4"), Path.of("sub.srt"),
                SubtitleStyleCode.CLEAN_WHITE, true, "AI 제작", Path.of("out.mp4"));
        assertThat(String.join(" ", subCmd)).contains("FontName=Pretendard");
        assertThat(FfmpegVideoComposerService.forceStyleFor(SubtitleStyleCode.CLEAN_WHITE, "C:/Windows/Fonts/malgun.ttf"))
                .contains("FontName=Malgun Gothic");

        assertThat(kr.cnsu.shortsapi.ai.worker.PipelineJobWorker.hasExplicitSpeechDirective(
                "Medium shot, she looks warmly into the camera and speaks clearly in Korean: \"안녕하세요!\""))
                .isTrue();
        assertThat(kr.cnsu.shortsapi.ai.worker.PipelineJobWorker.hasExplicitSpeechDirective(
                "Aerial drone shot rising over sunlit Korean university campus in golden hour"))
                .isFalse();

        // 10슬롯 LLM 코칭(voiceAndDialogueStyle/charactersAndOutfit) + 레거시 q4 판별 일관성 검증
        assertThat(kr.cnsu.shortsapi.ai.worker.PipelineJobWorker.isTalkingVideoFromClarifyMap(
                Map.of("voiceAndDialogueStyle", List.of("선배가 카메라를 보며 친근하게 직접 설명"),
                        "charactersAndOutfit", List.of("과잠 입은 밝은 여대생 선배")))).isTrue();
        assertThat(kr.cnsu.shortsapi.ai.worker.PipelineJobWorker.isTalkingVideoFromClarifyMap(
                Map.of("voiceAndDialogueStyle", List.of("대사 최소화 · BGM 중심")))).isFalse();
        assertThat(kr.cnsu.shortsapi.ai.worker.PipelineJobWorker.isTalkingVideoFromClarifyMap(
                Map.of("voiceAndDialogueStyle", List.of("직접 설명"),
                        "charactersAndOutfit", List.of("인물 없이 캠퍼스·장비 중심")))).isFalse();
        assertThat(kr.cnsu.shortsapi.ai.worker.PipelineJobWorker.isTalkingVideoFromClarifyMap(
                Map.of("q4", List.of("예 · 주인공이 직접 말하는 영상")))).isTrue();
        assertThat(kr.cnsu.shortsapi.ai.worker.PipelineJobWorker.isTalkingVideoFromClarifyMap(
                Map.of("q4", List.of("아니오 · BGM과 자막 중심")))).isFalse();
    }
}
