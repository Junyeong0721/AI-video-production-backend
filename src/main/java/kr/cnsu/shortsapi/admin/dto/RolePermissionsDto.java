package kr.cnsu.shortsapi.admin.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import kr.cnsu.shortsapi.common.enums.UserRole;

/**
 * S08 역할별 기능 권한 플래그 매트릭스 DTO (v2.14).
 *
 * <ul>
 *   <li>연결 화면/API: S08 정책·권한 설정 탭 및 프론트 전역 권한 체크 → {@code /api/v1/admin/policy}</li>
 *   <li>영속화 위치: {@code system_policies.role_permissions_json} (PostgreSQL JSONB 컬럼, {@code id = 1})</li>
 *   <li>핵심 보안 불변식(RBAC 가드레일):
 *     <ul>
 *       <li>{@code ADMIN} 역할은 모든 기능 권한이 항상 {@code true}로 고정되어 관리자 스스로 설정 접근을 잠그는 사고를 방지합니다.</li>
 *       <li>관리 전용 기능({@code manageTriggers}, {@code publishVideo}, {@code manageSettings})과
 *           요청자의 검수 권한({@code reviewVideo})은 {@link #sanitize()}에서 강제로 {@code false}로 내려
 *           변조된 API 요청이나 DB JSON을 통한 권한 상승을 원천 차단합니다.</li>
 *     </ul>
 *   </li>
 * </ul>
 */
public record RolePermissionsDto(
        @JsonProperty("REQUESTER") RoleFeatureFlags requester,
        @JsonProperty("REVIEWER") RoleFeatureFlags reviewer,
        @JsonProperty("ADMIN") RoleFeatureFlags admin
) {
    // ==========================================================================
    // 1. 기능 권한 키 상수 (프론트엔드 권한 매트릭스 및 백엔드 hasPermission() 공용)
    // ==========================================================================

    /** S03 숏폼 영상 제작 요청 생성 권한 */
    public static final String FEATURE_CREATE_REQUEST = "createRequest";
    /** 생성 완료된 영상 MP4 파일 직접 다운로드 권한 */
    public static final String FEATURE_DOWNLOAD_MP4 = "downloadMp4";
    /** S07 입시 일정 연동 자동 생성 트리거 규칙 관리 권한 (관리자 전용 고정) */
    public static final String FEATURE_MANAGE_TRIGGERS = "manageTriggers";
    /** 실패한 AI 파이프라인 작업 재시도 실행 권한 */
    public static final String FEATURE_RETRY_FAILED = "retryFailed";
    /** S05 영상 검수(승인·반려) 수행 권한 (검수자/관리자) */
    public static final String FEATURE_REVIEW_VIDEO = "reviewVideo";
    /** S06 승인된 영상의 대외 배포·게시 권한 (관리자 전용 고정) */
    public static final String FEATURE_PUBLISH_VIDEO = "publishVideo";
    /** S08 사용자·정책·프리셋·일정 등 시스템 운영 설정 권한 (관리자 전용 고정) */
    public static final String FEATURE_MANAGE_SETTINGS = "manageSettings";

    // ==========================================================================
    // 2. 단일 역할의 기능별 허용 플래그 레코드
    // ==========================================================================

    /**
     * 한 역할(REQUESTER / REVIEWER / ADMIN)에 대한 7개 기능의 허용 여부 묶음.
     *
     * <p><strong>설계 의도({@code Boolean} 래퍼 사용):</strong> 원시 {@code boolean} 대신 nullable {@link Boolean}을 사용해
     * 클라이언트가 일부 필드만 보낸 부분 패치 요청에서 "생략됨(null)"과 "명시적 차단(false)"을 구분하고
     * {@link #mergeOnto(RoleFeatureFlags)}로 기존 설정을 안전하게 보존합니다.
     */
    public record RoleFeatureFlags(
            Boolean createRequest,
            Boolean downloadMp4,
            Boolean manageTriggers,
            Boolean retryFailed,
            Boolean reviewVideo,
            Boolean publishVideo,
            Boolean manageSettings
    ) {
        /** 지정된 기능 키({@code FEATURE_*})가 현재 플래그에서 명시적으로 허용({@code true})되어 있는지 확인합니다. */
        public boolean allows(String feature) {
            return switch (feature) {
                case FEATURE_CREATE_REQUEST -> Boolean.TRUE.equals(createRequest);
                case FEATURE_DOWNLOAD_MP4 -> Boolean.TRUE.equals(downloadMp4);
                case FEATURE_MANAGE_TRIGGERS -> Boolean.TRUE.equals(manageTriggers);
                case FEATURE_RETRY_FAILED -> Boolean.TRUE.equals(retryFailed);
                case FEATURE_REVIEW_VIDEO -> Boolean.TRUE.equals(reviewVideo);
                case FEATURE_PUBLISH_VIDEO -> Boolean.TRUE.equals(publishVideo);
                case FEATURE_MANAGE_SETTINGS -> Boolean.TRUE.equals(manageSettings);
                default -> false;
            };
        }

        /**
         * 부분 JSON 패치 시 누락({@code null})된 권한 필드는 기존 영속 값({@code base})으로 채워 넣습니다 (v2.27).
         *
         * <p>예: 구버전 클라이언트나 특정 토글만 전송하는 요청이 새로 추가된 권한 필드를 의도치 않게 {@code false}로 덮어쓰는 문제를 방지합니다.
         */
        public RoleFeatureFlags mergeOnto(RoleFeatureFlags base) {
            RoleFeatureFlags fallback = base != null
                    ? base
                    : new RoleFeatureFlags(false, false, false, false, false, false, false);
            return new RoleFeatureFlags(
                    createRequest != null ? createRequest : fallback.createRequest(),
                    downloadMp4 != null ? downloadMp4 : fallback.downloadMp4(),
                    manageTriggers != null ? manageTriggers : fallback.manageTriggers(),
                    retryFailed != null ? retryFailed : fallback.retryFailed(),
                    reviewVideo != null ? reviewVideo : fallback.reviewVideo(),
                    publishVideo != null ? publishVideo : fallback.publishVideo(),
                    manageSettings != null ? manageSettings : fallback.manageSettings()
            );
        }
    }

    // ==========================================================================
    // 3. 기본값 생성 · 병합 · 보안 정규화(RBAC 잠금 가드레일)
    // ==========================================================================

    /**
     * 초기 설치 시 또는 DB JSON 파싱 실패 시 적용되는 안전한 기본 권한 매트릭스.
     * - REQUESTER: 제작 요청만 허용 (MP4 다운로드/재시도는 기본 차단)
     * - REVIEWER: 검수만 허용
     * - ADMIN: 전체 기능 허용
     */
    public static RolePermissionsDto defaults() {
        return new RolePermissionsDto(
                new RoleFeatureFlags(true, false, false, false, false, false, false),
                new RoleFeatureFlags(false, false, false, false, true, false, false),
                new RoleFeatureFlags(true, true, true, true, true, true, true)
        );
    }

    /**
     * 부분 {@code rolePermissions} 업데이트 시 생략된 역할이나 필드는 기존 저장된 권한({@code base})을 보존합니다 (v2.27).
     *
     * <p>관리자 권한은 요청 본문과 무관하게 항상 {@code defaults().admin()}(전체 허용)으로 고정합니다.
     */
    public RolePermissionsDto mergeOnto(RolePermissionsDto base) {
        RolePermissionsDto fallback = (base != null ? base : defaults()).sanitize();
        RoleFeatureFlags req = requester != null ? requester.mergeOnto(fallback.requester()) : fallback.requester();
        RoleFeatureFlags rev = reviewer != null ? reviewer.mergeOnto(fallback.reviewer()) : fallback.reviewer();
        return new RolePermissionsDto(req, rev, defaults().admin());
    }

    /**
     * 관리자 잠금 방지 및 관리 전용 권한 상승 차단을 위한 최종 정규화 메서드.
     *
     * <p><strong>보안 이유:</strong>
     * <ul>
     *   <li>REQUESTER: {@code manageTriggers}, {@code reviewVideo}, {@code publishVideo}, {@code manageSettings} 강제 {@code false}</li>
     *   <li>REVIEWER: {@code manageTriggers}, {@code publishVideo}, {@code manageSettings} 강제 {@code false}</li>
     *   <li>ADMIN: 모든 플래그 강제 {@code true} (최고 관리자의 설정 화면 잠금 사고 원천 차단)</li>
     * </ul>
     */
    public RolePermissionsDto sanitize() {
        RolePermissionsDto def = defaults();
        RoleFeatureFlags req = requester == null ? def.requester : requester.mergeOnto(def.requester);
        RoleFeatureFlags rev = reviewer == null ? def.reviewer : reviewer.mergeOnto(def.reviewer);
        return new RolePermissionsDto(
                new RoleFeatureFlags(
                        Boolean.TRUE.equals(req.createRequest()),
                        Boolean.TRUE.equals(req.downloadMp4()),
                        false,
                        Boolean.TRUE.equals(req.retryFailed()),
                        false,
                        false,
                        false
                ),
                new RoleFeatureFlags(
                        Boolean.TRUE.equals(rev.createRequest()),
                        Boolean.TRUE.equals(rev.downloadMp4()),
                        false,
                        Boolean.TRUE.equals(rev.retryFailed()),
                        Boolean.TRUE.equals(rev.reviewVideo()),
                        false,
                        false
                ),
                def.admin
        );
    }

    /**
     * 특정 역할({@code role})에 요청된 기능({@code feature}) 실행 권한이 있는지 정규화된 매트릭스 기준으로 판정합니다.
     */
    public boolean allows(UserRole role, String feature) {
        if (role == null || feature == null) {
            return false;
        }
        // 조회 시점에도 sanitize()를 거쳐 DB 수동 편집 등으로 오염된 권한 상승을 차단합니다.
        RolePermissionsDto safe = sanitize();
        return switch (role) {
            case REQUESTER -> safe.requester.allows(feature);
            case REVIEWER -> safe.reviewer.allows(feature);
            case ADMIN -> safe.admin.allows(feature);
        };
    }
}
