package kr.cnsu.shortsapi.admin.dto;

import java.util.List;
import kr.cnsu.shortsapi.common.enums.UserRole;

/**
 * 상단 알림 벨 및 알림 목록 응답 DTO.
 *
 * <ul>
 *   <li>연결 화면/API: 헤더 알림 드롭다운({@code /api/v1/notifications})</li>
 *   <li>연결 서비스/DB: {@code NotificationService} → {@code notifications} 테이블</li>
 *   <li>수신 대상 규칙: 특정 개인({@code targetUserId}) 지정 알림이거나, 역할 그룹({@code audienceRoles}) 전체 브로드캐스트 알림으로 동작합니다.</li>
 * </ul>
 *
 * @param id            알림 PK
 * @param message       사용자에게 표시할 알림 본문
 * @param targetUrl     알림 클릭 시 이동할 프론트엔드 내부 경로 (예: "/requests/12", "/review")
 * @param createdAt     알림 생성 시각 문자열(KST)
 * @param read          현재 사용자의 읽음 여부
 * @param audienceRoles 알림 수신 대상 역할 목록 (예: [REVIEWER, ADMIN])
 * @param targetUserId  특정 1인에게 발송된 경우 대상 사용자 ID (역할 브로드캐스트인 경우 null)
 */
public record NotificationResponseDto(
        Long id,
        String message,
        String targetUrl,
        String createdAt,
        boolean read,
        List<UserRole> audienceRoles,
        Long targetUserId
) {}