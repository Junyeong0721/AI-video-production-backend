package kr.cnsu.shortsapi.admin.dto;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;

/**
 * S08 시스템 운영 정책 및 역할별 기능 권한 요청·응답 공용 DTO.
 *
 * <ul>
 *   <li>연결 화면/API: S08 정책 설정 탭, 홈 월 예산 카드, S03 비용/워터마크 확인 → {@code GET/PUT /api/v1/admin/policy}</li>
 *   <li>연결 서비스/DB: {@code AdminPolicyService} → {@code system_policies} 테이블({@code id = 1})</li>
 *   <li>주요 정책 제약:
 *     <ul>
 *       <li>요청당 비용 상한({@code $2.0 ~ $50.0})은 월 전체 예산({@code $20.0 ~ $2,000.0})을 초과할 수 없습니다.</li>
 *       <li>{@code enforceAiWatermark = true}이면 AI 기본법 표기({@code aiWatermarkEnabled})도 강제로 켜집니다.</li>
 *       <li>{@code rolePermissions}가 {@code null}이면 기존 저장된 역할 권한 JSONB를 건드리지 않고 정책 값만 갱신합니다.</li>
 *     </ul>
 *   </li>
 * </ul>
 *
 * @param costLimitUsd       영상 제작 1건당 AI API 예상 비용 상한(USD, 소수 둘째 자리 반올림)
 * @param monthlyBudgetUsd   월 전체 AI 제작 예산 한도(USD, 소수 둘째 자리 반올림)
 * @param aiWatermarkEnabled 생성 영상 내 AI 생성물 안내 표기 활성화 여부
 * @param enforceAiWatermark 요청자가 AI 표기를 끌 수 없도록 강제 고정할지 여부(AI 기본법 대응)
 * @param aiWatermarkText    영상에 삽입할 AI 생성 고지 문구 (제어 문자 제거 후 저장, 최대 120자)
 * @param rolePermissions    역할별(REQUESTER/REVIEWER/ADMIN) 기능 권한 플래그 매트릭스(생략 가능)
 */
public record SystemPolicyDto(
        @NotNull @DecimalMin("2.0") @DecimalMax("50.0") BigDecimal costLimitUsd,
        @NotNull @DecimalMin("20.0") @DecimalMax("2000.0") BigDecimal monthlyBudgetUsd,
        boolean aiWatermarkEnabled,
        boolean enforceAiWatermark,
        @NotNull @Size(max = 120) String aiWatermarkText,
        RolePermissionsDto rolePermissions
) {
    /**
     * 역할 권한({@code rolePermissions}) 없이 정책 기본 필드 5개만 지정할 때 사용하는 하위 호환 생성자.
     */
    public SystemPolicyDto(
            BigDecimal costLimitUsd,
            BigDecimal monthlyBudgetUsd,
            boolean aiWatermarkEnabled,
            boolean enforceAiWatermark,
            String aiWatermarkText
    ) {
        this(costLimitUsd, monthlyBudgetUsd, aiWatermarkEnabled, enforceAiWatermark, aiWatermarkText, null);
    }
}