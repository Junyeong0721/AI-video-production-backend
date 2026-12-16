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
            Boolean createRequest,
            Boolean downloadMp4,
            Boolean manageTriggers,
            Boolean retryFailed,
            Boolean reviewVideo,
            Boolean publishVideo,
            Boolean manageSettings
    ) {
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
         * 부분 JSON 패치 시 누락(null)된 권한 필드는 기존 영속 값(base)을 유지합니다 (v2.27).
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

    public static RolePermissionsDto defaults() {
        return new RolePermissionsDto(
                new RoleFeatureFlags(true, false, false, false, false, false, false),
                new RoleFeatureFlags(false, false, false, false, true, false, false),
                new RoleFeatureFlags(true, true, true, true, true, true, true)
        );
    }

    /**
     * 부분 rolePermissions 업데이트 시 생략된 역할/필드는 기존 저장된 권한을 보존합니다 (v2.27).
     */
    public RolePermissionsDto mergeOnto(RolePermissionsDto base) {
        RolePermissionsDto fallback = (base != null ? base : defaults()).sanitize();
        RoleFeatureFlags req = requester != null ? requester.mergeOnto(fallback.requester()) : fallback.requester();
        RoleFeatureFlags rev = reviewer != null ? reviewer.mergeOnto(fallback.reviewer()) : fallback.reviewer();
        return new RolePermissionsDto(req, rev, defaults().admin());
    }

    /**
     * 관리자 잠금 방지 및 관리 전용 권한 상승 차단 정규화.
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
                        Boolean.TRUE.equals(req.reviewVideo()),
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
