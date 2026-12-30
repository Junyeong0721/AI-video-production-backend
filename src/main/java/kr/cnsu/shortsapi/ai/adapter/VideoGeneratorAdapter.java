package kr.cnsu.shortsapi.ai.adapter;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import kr.cnsu.shortsapi.common.enums.AspectRatioCode;
import kr.cnsu.shortsapi.common.enums.VideoResolution;
import kr.cnsu.shortsapi.request.dto.ProposalSceneDto;

/**
 * STEP 3: 영상 AI(Kling 4.0 / 4.0 Flash 등) 컷 생성 및 15~30초 연속 멀티샷 생성·다중 참조({@code @ref_1..@ref_N})·립싱크 어댑터 인터페이스.
 *
 * <p>영상 생성 파이프라인 워커가 외부 영상 생성 엔진과 통신할 때 의존하는 핵심 포트(Port)입니다.
 * <ul>
 *   <li>구현체 전환: {@code app.ai.mode=live}에서는 {@link LiveVideoGeneratorAdapter}가 실외부 Kling API를 호출하고,
 *       {@code stub}(기본값)에서는 {@link StubVideoGeneratorAdapter}가 로컬 시뮬레이션 결과를 반환합니다.</li>
 *   <li>생성 방식 이원화:
 *       <ul>
 *         <li>{@link #generateCut}: 개별 컷(5~10초) 생성 및 S06 부분 컷 재생성</li>
 *         <li>{@link #generateContinuous}: 10~30초 전체(또는 분할 세그먼트)를 단일 패스 멀티샷으로 생성해 5초 경계 끊김 해소</li>
 *       </ul>
 *   </li>
 *   <li>이중 과금 방지 영속화: 비동기 제출 시 반환된 외부 작업 ID({@code interactionId})는
 *       DB의 {@code job_cut_tasks.interaction_id} 및 {@code pipeline_jobs.source_task_id}에 선기록되어,
 *       타임아웃·재시작 후 재시도 시 {@link CutTaskTracker}를 통해 기존 작업을 이어받습니다.</li>
 * </ul>
 */
public interface VideoGeneratorAdapter {

    // ==========================================================================
    // 1. 단일 컷 생성 및 연속 멀티샷 생성 메서드
    // ==========================================================================

    /**
     * 추적기 없이 단일 영상 컷을 생성합니다 (단순 호출 및 하위 호환용).
     *
     * @param command 단일 컷 생성 명령 (프롬프트, 대사, 참조 사진, 해상도·비율 등)
     * @return 외부 작업 ID, 저장된 MP4 키/URL, 실과금(또는 추정) USD 비용, 요약 정보
     */
    CutGenerationResult generateCut(CutGenerationCommand command);

    /**
     * 작업 ID 추적기와 함께 컷을 생성합니다.
     * - 외부 작업을 제출한 직후 {@link CutTaskTracker#onTaskSubmitted(String)}로 작업 ID를 알려 DB에 먼저 기록하게 합니다.
     * - {@link CutTaskTracker#resumableTaskId()}가 있으면 새로 제출하지 않고 그 작업의 결과를 이어받습니다.
     *   (대기 시간 초과·네트워크 오류 후 재시도할 때 같은 컷이 두 번 과금되는 것을 막습니다.)
     * 외부 작업 ID가 없는 어댑터(stub 등)는 추적기를 무시하고 기존 방식으로 동작합니다.
     */
    default CutGenerationResult generateCut(CutGenerationCommand command, CutTaskTracker tracker) {
        return generateCut(command);
    }

    /**
     * Kling 4.0 / 4.0 Flash 연속 멀티샷(10~30초 단일 패스) 생성 (v2.17 — 5초마다 끊기는 현상 해소).
     * - 여러 5초 비트를 시간대별([0-5s], [5-10s], ...) 인라인 타임라인과 다중 참조 이미지(@ref_1..@ref_N)로 묶어
     *   한 번의 연속 영상으로 생성합니다.
     * - 기본 구현은 연속 멀티샷을 네이티브 지원하지 않는 구현체(레거시 v1 모델 등)를 위한 안전 폴백으로,
     *   모든 씬 프롬프트·대사를 합치고 첫 번째 참조 사진만 붙여 {@link #generateCut}으로 위임합니다.
     */
    default CutGenerationResult generateContinuous(ContinuousGenerationCommand command, CutTaskTracker tracker) {
        ProposalSceneDto first = (command.scenes() != null && !command.scenes().isEmpty())
                ? command.scenes().get(0)
                : null;
        String combinedPrompt = command.scenes() == null ? "" : command.scenes().stream()
                .map(s -> s.visualPromptEn() == null ? "" : s.visualPromptEn().trim())
                .filter(s -> !s.isBlank())
                .reduce((a, b) -> a + " " + b)
                .orElse("");
        String combinedNarration = command.scenes() == null ? "" : command.scenes().stream()
                .map(s -> s.narrationKo() == null ? "" : s.narrationKo().trim())
                .filter(s -> !s.isBlank())
                .reduce((a, b) -> a + " " + b)
                .orElse("");
        String primaryKey = (command.refImages() != null && !command.refImages().isEmpty())
                ? command.refImages().get(0).storageKey()
                : null;
        return generateCut(new CutGenerationCommand(
                command.requestId(),
                command.version(),
                first == null ? 1 : first.sceneNo(),
                command.totalDurationSec(),
                command.resolution(),
                command.aspectRatio(),
                combinedPrompt,
                combinedNarration,
                primaryKey,
                command.lipsyncMode(),
                command.anyTalkingScene(),
                null, null, null, command.allowNativeBgm(), false, command.videoModel()
        ), tracker);
    }

    // ==========================================================================
    // 2. 연속 멀티샷 요청 모델 (참조 이미지 / 생성 명령)
    // ==========================================================================

    /**
     * 연속 멀티샷 참조 이미지 항목 ({@code @ref_1 .. @ref_10}).
     *
     * @param refId       Kling 프롬프트 내에서 {@code @refId} 형태로 참조할 고유 식별자 (예: {@code "ref_1"})
     * @param storageKey  로컬 스토리지 키({@code photos/...}) 또는 내장 캠퍼스 샘플 경로({@code /samples/campus/...})
     * @param sceneTag    장면 역할 태그 ({@code CAMPUS_AERIAL}, {@code CLASSROOM_LAB}, {@code CHARACTER}, {@code FACILITY}, {@code EVENT})
     * @param description 사진 내용 설명 (프롬프트 역할 선언 보조용)
     */
    record MultiShotRefImage(
            String refId,
            String storageKey,
            String sceneTag,
            String description
    ) {}

    /**
     * Kling 4.0 연속 멀티샷 생성 명령 (15~30초 단일 또는 분할 연속 패스).
     *
     * @param requestId         영상 제작 요청 ID
     * @param version           제작 버전 번호
     * @param segmentIndex      분할 세그먼트 순번 (단일 30초 패스면 1, 20초 Flash 분할 시 1·2 등)
     * @param totalDurationSec  이번 연속 패스의 총 길이 (초 단위, Kling 4.0 최대 30초 / Flash 최대 20초)
     * @param resolution        목표 해상도 ({@code P720} / {@code P1080})
     * @param aspectRatio       화면 비율 ({@code 16:9} / {@code 9:16} 등)
     * @param scenes            시간순으로 이어질 컷(비트) 시안 목록
     * @param refImages         이번 패스에 첨부할 최대 10장의 참조 이미지 목록
     * @param sceneRefIdMap     컷 번호({@code sceneNo})별 주 배경/장소 {@code refId} 매핑
     * @param characterRefId    주인공 얼굴·헤어 일관성 유지용 인물 {@code refId} (2컷 이상에 자동 참조)
     * @param lipsyncMode       음성·립싱크 모드 ({@code "kling-native"} 등)
     * @param anyTalkingScene   포함된 컷 중 하나라도 말하는(또는 내레이션) 장면이 있는지 여부
     * @param storyScenarioMode 스토리형 시나리오(연속 서사·반전 흐름) 연출 강화 여부
     */
    record ContinuousGenerationCommand(
            Long requestId,
            int version,
            int segmentIndex,
            int totalDurationSec,
            VideoResolution resolution,
            AspectRatioCode aspectRatio,
            List<ProposalSceneDto> scenes,
            List<MultiShotRefImage> refImages,
            Map<Integer, String> sceneRefIdMap,
            String characterRefId,
            String lipsyncMode,
            boolean anyTalkingScene,
            boolean storyScenarioMode,
            boolean allowNativeBgm,
            String videoModel
    ) {
        /** 기존 14-인자 호환 생성자 (기본값: 서버 설정 모델 사용). */
        public ContinuousGenerationCommand(
                Long requestId,
                int version,
                int segmentIndex,
                int totalDurationSec,
                VideoResolution resolution,
                AspectRatioCode aspectRatio,
                List<ProposalSceneDto> scenes,
                List<MultiShotRefImage> refImages,
                Map<Integer, String> sceneRefIdMap,
                String characterRefId,
                String lipsyncMode,
                boolean anyTalkingScene,
                boolean storyScenarioMode,
                boolean allowNativeBgm
        ) {
            this(requestId, version, segmentIndex, totalDurationSec, resolution, aspectRatio,
                    scenes, refImages, sceneRefIdMap, characterRefId, lipsyncMode,
                    anyTalkingScene, storyScenarioMode, allowNativeBgm, null);
        }

        /** 기존 13-인자 호환 생성자 (기본값: Kling 네이티브 BGM 허용 = true, 서버 설정 모델 사용). */
        public ContinuousGenerationCommand(
                Long requestId,
                int version,
                int segmentIndex,
                int totalDurationSec,
                VideoResolution resolution,
                AspectRatioCode aspectRatio,
                List<ProposalSceneDto> scenes,
                List<MultiShotRefImage> refImages,
                Map<Integer, String> sceneRefIdMap,
                String characterRefId,
                String lipsyncMode,
                boolean anyTalkingScene,
                boolean storyScenarioMode
        ) {
            this(requestId, version, segmentIndex, totalDurationSec, resolution, aspectRatio,
                    scenes, refImages, sceneRefIdMap, characterRefId, lipsyncMode,
                    anyTalkingScene, storyScenarioMode, true, null);
        }
    }

    // ==========================================================================
    // 3. 이중 과금 방지용 작업 ID 추적기 (CutTaskTracker)
    // ==========================================================================

    /**
     * 컷별·세그먼트별 외부 작업 ID 기록·재개·하트비트 추적기.
     * 워커 서비스가 익명/람다 구현체로 전달해 어댑터와 DB 영속화 계층을 느슨하게 연결합니다.
     */
    interface CutTaskTracker {
        /** 추적 동작이 필요 없는 단순 호출·테스트용 Null Object 구현체. */
        CutTaskTracker NONE = new CutTaskTracker() { };

        /** 이전 시도에서 이미 제출해 둔, 이어받을 수 있는 외부 작업 ID (없으면 null) */
        default String resumableTaskId() {
            return null;
        }

        /** 외부 작업을 새로 제출한 직후 호출됩니다. */
        default void onTaskSubmitted(String taskId) {
        }

        /** 장기 외부 폴링 중 잡 하트비트(updated_at) 갱신을 위해 주기적으로 호출됩니다 (QA13 P2-14). */
        default void onPollHeartbeat() {
        }
    }

    // ==========================================================================
    // 4. 단일 컷 생성 명령 및 공통 결과 모델
    // ==========================================================================

    /**
     * 단일 영상 컷 생성 명령 (개별 5~10초 컷 생성 및 S06 부분 재생성용).
     *
     * @param requestId                   영상 제작 요청 ID
     * @param version                     제작 버전 번호
     * @param sceneNo                     컷 번호 (1부터 시작; 1컷은 오프닝 캠퍼스 전경 가드 대상)
     * @param durationSec                 컷 길이 (초 단위)
     * @param resolution                  목표 해상도
     * @param aspectRatio                 화면 비율
     * @param visualPromptEn              영문 시각 연출 프롬프트
     * @param narrationKo                 한국어 자막·발화 대사 (Kling 네이티브 발화 동기화 대상)
     * @param refPhotoStorageKey          1차 참조 사진 키/경로 ({@code @ref_1}: 장소·배경 우선)
     * @param lipsyncMode                 음성·립싱크 모드 ({@code "kling-native"} 등)
     * @param talkingScene                이 컷에서 실제 음성 발화·내레이션을 포함할지 여부
     * @param secondaryRefPhotoStorageKey 2차 참조 사진 키/경로 ({@code @ref_2}: 주인공 인물 일관성용, 선택)
     * @param refSceneTag                 1차 참조 사진의 역할 태그 ({@code CAMPUS_AERIAL}, {@code CLASSROOM_LAB} 등)
     * @param refPhotoDescription         1차 참조 사진 설명 (선택)
     */
    record CutGenerationCommand(
            Long requestId,
            int version,
            int sceneNo,
            int durationSec,
            VideoResolution resolution,
            AspectRatioCode aspectRatio,
            String visualPromptEn,
            String narrationKo,
            String refPhotoStorageKey,
            String lipsyncMode,
            boolean talkingScene,
            String secondaryRefPhotoStorageKey,
            String refSceneTag,
            String refPhotoDescription,
            boolean allowNativeBgm,
            boolean partialRegenCut,
            String videoModel,
            String speaker
    ) {
        /** 기존 17-인자 호환 생성자 (화자 정보 생략 시 null). */
        public CutGenerationCommand(
                Long requestId,
                int version,
                int sceneNo,
                int durationSec,
                VideoResolution resolution,
                AspectRatioCode aspectRatio,
                String visualPromptEn,
                String narrationKo,
                String refPhotoStorageKey,
                String lipsyncMode,
                boolean talkingScene,
                String secondaryRefPhotoStorageKey,
                String refSceneTag,
                String refPhotoDescription,
                boolean allowNativeBgm,
                boolean partialRegenCut,
                String videoModel
        ) {
            this(requestId, version, sceneNo, durationSec, resolution, aspectRatio,
                    visualPromptEn, narrationKo, refPhotoStorageKey, lipsyncMode, talkingScene,
                    secondaryRefPhotoStorageKey, refSceneTag, refPhotoDescription,
                    allowNativeBgm, partialRegenCut, videoModel, null);
        }

        /** 기존 16-인자 호환 생성자 (기본값: 서버 설정 모델 사용, 화자 미지정). */
        public CutGenerationCommand(
                Long requestId,
                int version,
                int sceneNo,
                int durationSec,
                VideoResolution resolution,
                AspectRatioCode aspectRatio,
                String visualPromptEn,
                String narrationKo,
                String refPhotoStorageKey,
                String lipsyncMode,
                boolean talkingScene,
                String secondaryRefPhotoStorageKey,
                String refSceneTag,
                String refPhotoDescription,
                boolean allowNativeBgm,
                boolean partialRegenCut
        ) {
            this(requestId, version, sceneNo, durationSec, resolution, aspectRatio,
                    visualPromptEn, narrationKo, refPhotoStorageKey, lipsyncMode, talkingScene,
                    secondaryRefPhotoStorageKey, refSceneTag, refPhotoDescription,
                    allowNativeBgm, partialRegenCut, null, null);
        }

        /** 기존 14-인자 호환 생성자 (기본값: Kling 네이티브 BGM 허용 = true, 부분 재생성 여부 = false). */
        public CutGenerationCommand(
                Long requestId,
                int version,
                int sceneNo,
                int durationSec,
                VideoResolution resolution,
                AspectRatioCode aspectRatio,
                String visualPromptEn,
                String narrationKo,
                String refPhotoStorageKey,
                String lipsyncMode,
                boolean talkingScene,
                String secondaryRefPhotoStorageKey,
                String refSceneTag,
                String refPhotoDescription
        ) {
            this(requestId, version, sceneNo, durationSec, resolution, aspectRatio,
                    visualPromptEn, narrationKo, refPhotoStorageKey, lipsyncMode, talkingScene,
                    secondaryRefPhotoStorageKey, refSceneTag, refPhotoDescription, true, false, null, null);
        }

        /** 기존 11-인자 호환 생성자 (2차 인물 참조·태그·설명 생략 시 null로 초기화). */
        public CutGenerationCommand(
                Long requestId,
                int version,
                int sceneNo,
                int durationSec,
                VideoResolution resolution,
                AspectRatioCode aspectRatio,
                String visualPromptEn,
                String narrationKo,
                String refPhotoStorageKey,
                String lipsyncMode,
                boolean talkingScene
        ) {
            this(requestId, version, sceneNo, durationSec, resolution, aspectRatio,
                    visualPromptEn, narrationKo, refPhotoStorageKey, lipsyncMode, talkingScene,
                    null, null, null, true, false, null, null);
        }
    }

    /**
     * 단일 컷 또는 연속 멀티샷 생성 완료 결과.
     *
     * @param interactionId   외부 Kling 작업 ID (DB 영속화 및 장애 추적 키)
     * @param clipStorageKey  로컬 스토리지에 저장된 MP4 상대 키 (예: {@code videos/2026..._xxxx.mp4})
     * @param clipPublicUrl   프론트엔드 미리보기·다운로드 API 경로 (예: {@code /api/v1/files/videos/...})
     * @param costUsd         실과금(`billing[]`) 또는 단가표 기반 산정 비용 (USD, 소수점 4자리)
     * @param providerSummary 모델·모드·해상도·길이·실과금·원본 파일명을 요약한 운영 로그 문자열
     */
    record CutGenerationResult(
            String interactionId,
            String clipStorageKey,
            String clipPublicUrl,
            BigDecimal costUsd,
            String providerSummary
    ) {}
}
