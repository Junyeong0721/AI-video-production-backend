package kr.cnsu.shortsapi.common.enums;

/**
 * 시스템 사용자 권한 역할(RBAC) 열거형.
 *
 * <p>시스템 내 역할 및 연결 구조:
 * <ul>
 *   <li>DB {@code users.role} 컬럼과 JWT {@code role} 클레임에 저장되며,
 *       {@link kr.cnsu.shortsapi.common.config.SecurityConfig} 및
 *       {@link kr.cnsu.shortsapi.common.config.AccountEnforcementFilter}에서
 *       {@code ROLE_} 접두어를 붙여 Spring Security 권한으로 변환합니다.</li>
 *   <li>프론트엔드 사이드바 메뉴 노출 및 기능 접근 권한 매트릭스({@code RolePermission})의 기준 키로 사용됩니다.</li>
 * </ul>
 */
public enum UserRole {
    /** 요청자(학과·부서 담당자): 영상 제작 요청 생성, 기획안 선택, 본인 요청 조회·수정 */
    REQUESTER,
    /** 검수자(홍보/입학 검수 담당): 생성 완료된 영상 검수(승인·반려·부분 재생성) 및 배포 현황 조회 */
    REVIEWER,
    /** 관리자(시스템·입학처 총괄): 계정/권한/정책/스케줄/트리거 관리 및 영상 최종 배포·취소 권한 보유 */
    ADMIN
}