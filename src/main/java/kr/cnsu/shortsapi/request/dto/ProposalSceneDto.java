package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.constraints.Size;

/**
 * AI 시안({@link ProposalVariantDto})을 구성하는 개별 장면(컷) 스토리보드 DTO.
 *
 * <p>S03 Step 3 시안 비교·편집 UI에서 컷별 타임라인 카드, 한국어 내레이션, 영문 영상 프롬프트,
 * 매핑된 캠퍼스 사진을 표현하며, DB {@code proposal_scenes} 테이블과 대응합니다.
 *
 * @param sceneNo        장면 순서 번호 (1부터 시작)
 * @param durationSec    해당 컷의 목표 길이(초, 보통 5초 단위)
 * @param timeRangeLabel UI 타임라인 표시 라벨 (예: {@code "00:00~00:05"}, 최대 32자)
 * @param label          장면 역할/소제목 (예: {@code "훅(오프닝)"}, {@code "캠퍼스 전경"}, 최대 120자)
 * @param bg             이미지 없을 때 카드에 사용할 폴백 배경색 코드 (최대 16자)
 * @param imageUrl       장면에 매핑된 사진/프리뷰 이미지 URL (응답 시 로컬 파일은 HMAC 서명 부착, 최대 2,048자)
 * @param narrationKo    TTS 음성 합성 및 자막 생성에 쓰이는 한국어 내레이션 문장 (최대 500자)
 * @param visualPromptEn AI 영상 생성 모델(Kling/Seedance 등)에 전달할 영문 비주얼 연출 프롬프트 (최대 2,000자)
 * @param photoId        참조 첨부 사진({@link RequestPhotoDto#id()}) 연결 ID (I2V 기준 이미지 지정용, 최대 64자)
 */
public record ProposalSceneDto(
        int sceneNo,
        Integer durationSec,
        @Size(max = 32) String timeRangeLabel,
        @Size(max = 120) String label,
        @Size(max = 16) String bg,
        @Size(max = 2048) String imageUrl,
        @Size(max = 500) String narrationKo,
        @Size(max = 2000) String visualPromptEn,
        @Size(max = 64) String photoId
) {}
