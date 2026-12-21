package kr.cnsu.shortsapi.common.enums;

/**
 * AI가 요청 1건당 생성하는 3가지 기획안(3안)의 식별 코드 열거형.
 *
 * <p>시스템 내 역할 및 연결 구조:
 * <ul>
 *   <li>{@code POST /api/v1/requests/{id}/proposals} 호출 시 LLM이 A·B·C 3가지 컨셉의 기획안을 생성해
 *       {@code proposals} 테이블에 저장합니다.</li>
 *   <li>프론트엔드 기획안 선택 화면에서 사용자가 마음에 드는 안({@code A}/{@code B}/{@code C})을 선택하면
 *       해당 안을 기반으로 영상 생성 파이프라인이 시작됩니다.</li>
 * </ul>
 */
public enum ProposalCode {
    /** 기획안 A (첫 번째 컨셉 시안) */
    A,
    /** 기획안 B (두 번째 컨셉 시안) */
    B,
    /** 기획안 C (세 번째 컨셉 시안) */
    C
}