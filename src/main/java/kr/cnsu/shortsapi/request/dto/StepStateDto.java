package kr.cnsu.shortsapi.request.dto;

import java.math.BigDecimal;
import kr.cnsu.shortsapi.common.enums.PipelineStep;
import kr.cnsu.shortsapi.common.enums.StepStatus;

/**
 * S05 영상 생성 파이프라인의 개별 단계 진행 상태 DTO.
 *
 * <p>{@link RequestProgressResponseDto#steps()} 및 {@link ContentRequestResponseDto#steps()}에 포함되어
 * 대본 작성 · TTS 음성 합성 · AI 영상 클립 렌더링 · FFmpeg 최종 합성 등 각 단계의
 * 실행 상태, 소요 시간, 비용, 미리보기 결과, 오류 메시지를 단계별 카드에 표시합니다.
 * DB {@code generation_steps} 테이블과 대응합니다.
 *
 * @param step            파이프라인 단계 식별자 ({@link PipelineStep})
 * @param status          단계 현재 상태 ({@link StepStatus}: 대기·진행중·완료·실패·건너뜀)
 * @param attempts        해당 단계 시도(재시도 포함) 누적 횟수
 * @param costUsd         해당 단계에서 발생한 AI API 비용(USD)
 * @param durationSec     단계 수행에 걸린 시간(초, 미완료 시 null)
 * @param log             실행 진행 요약 로그 문구
 * @param previewText     대본/프롬프트 단계의 중간 텍스트 미리보기
 * @param audioPreviewUrl TTS 단계 완료 후 미리듣기용 MP3 URL (응답 시 HMAC 서명 부착)
 * @param error           실패 시 사용자에게 표시할 정제된 오류 메시지
 */
public record StepStateDto(
        PipelineStep step,
        StepStatus status,
        int attempts,
        BigDecimal costUsd,
        Integer durationSec,
        String log,
        String previewText,
        String audioPreviewUrl,
        String error
) {}