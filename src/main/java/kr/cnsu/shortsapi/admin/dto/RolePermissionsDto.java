package kr.cnsu.shortsapi.admin.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import kr.cnsu.shortsapi.common.enums.UserRole;

/**
 * S08 역할별 기능 권한 플래그 매트릭스 (v2.14).
 * - 요청자(REQUESTER) · 검수자(REVIEWER) · 관리자(ADMIN) 3종 역할별 실행 권한을 JSONB로 영속화합니다.
 * - 보안 가드레일: ADMIN 전 권한은 항상 true, 관리 전용(manageTriggers·publishVideo·manageSettings)은 비관리자에게 항상 false로 고정합니다.
 */
public record RolePermissionsDto(
        @JsonProperty("REQUESTER") RoleFeatureFlags requester,
        @JsonProperty("REVIEWER") RoleFeatureFlags reviewer,
        @JsonProperty("ADMIN") RoleFeatureFlags admin
) {
    public static final String FEATURE_CREATE_REQUEST = "createRequest";
    public static final String FEATURE_DOWNLOAD_MP4 = "downloadMp4";
    public static final String FEATURE_MANAGE_TRIGGERS = "manageTriggers";
    public static final String FEATURE_RETRY_FAILED = "retryFailed";
    public static final String FEATURE_REVIEW_VIDEO = "reviewVideo";
    public static final String FEATURE_PUBLISH_VIDEO = "publishVideo";
    public static final String FEATURE_MANAGE_SETTINGS = "manageSettings";

    public record RoleFeatureFlags(
            boolean createRequest,
            boolean downloadMp4,
            boolean manageTriggers,
            boolean retryFailed,
            boolean reviewVideo,
            boolean publishVideo,
            boolean manageSettings
    ) {
        public boolean allows(String feature) {
            return switch (feature) {
                case FEATURE_CREATE_REQUEST -> createRequest;
                case FEATURE_DOWNLOAD_MP4 -> downloadMp4;
                case FEATURE_MANAGE_TRIGGERS -> manageTriggers;
                case FEATURE_RETRY_FAILED -> retryFailed;
                case FEATURE_REVIEW_VIDEO -> reviewVideo;
                case FEATURE_PUBLISH_VIDEO -> publishVideo;
                case FEATURE_MANAGE_SETTINGS -> manageSettings;
                default -> false;
            };
        }
    }

    public static RolePermissionsDto defaults() {
        return new RolePermissionsDto(
                new RoleFeatureFlags(true, false, false, false, false, false, false),
                new RoleFeatureFlags(false, false, false, false, true, false, false),
                new RoleFeatureFlags(true, true, true, true, true, true, true)
        );
    }

    /**
     * 관리자 잠금 방지 및 관리 전용 권한 상승 차단 정규화.
     */
    public RolePermissionsDto sanitize() {
        RolePermissionsDto def = defaults();
        RoleFeatureFlags req = requester == null ? def.requester : requester;
        RoleFeatureFlags rev = reviewer == null ? def.reviewer : reviewer;
        return new RolePermissionsDto(
                new RoleFeatureFlags(
                        req.createRequest(),
                        req.downloadMp4(),
                        false,
                        req.retryFailed(),
                        req.reviewVideo(),
                        false,
                        false
                ),
                new RoleFeatureFlags(
                        rev.createRequest(),
                        rev.downloadMp4(),
                        false,
                        rev.retryFailed(),
                        rev.reviewVideo(),
                        false,
                        false
                ),
                def.admin
        );
    }

    public boolean allows(UserRole role, String feature) {
        if (role == null || feature == null) {
            return false;
        }
        RolePermissionsDto safe = sanitize();
        return switch (role) {
            case REQUESTER -> safe.requester.allows(feature);
            case REVIEWER -> safe.reviewer.allows(feature);
            case ADMIN -> safe.admin.allows(feature);
        };
    }
}
