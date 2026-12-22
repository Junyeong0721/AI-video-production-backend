# PostgreSQL Flyway DDL(`V1__init.sql`) 및 Spring Boot 4.2 Java 21 DTO 가이드

- **최종 개정일**: 2026-12-22 *(백엔드 `v2.33` · 프론트엔드 `v2.38` — PostgreSQL `16.16` Flyway `V1__init.sql` 17테이블 원형 무변경 유지 + 증분 마이그레이션 `V2`~`V10` · 앱 20테이블 + `V8` 뷰 1개 · `V8` 버전별 시나리오 스냅샷(`VideoVersionPlanSnapshotDto`)·화자(`SubtitleCueDto.speaker`) · `V9` 시나리오 프리셋(`ScenarioPresetDto`) CRUD · `V10` 5초 간격 길이 `10·15·20·25·30초` · 57종 DTO · 백엔드 테스트 **170/170 통과** 반영)*
- **전달 대상**: 백엔드 개발 담당 (`https://github.com/Junyeong0721/AI-video-production-backend`, `kr.cnsu.shortsapi`)
- **기준 버전**: Java 21 · Spring Boot 4.2.0 · **PostgreSQL `16.16`** (팀 버전 통일) · Flyway (`V1`~`V10`) · Jackson 3 / Spring WebMVC
- **실행용 SQL 원본 파일**: [`docs/sql/V1__init.sql`](./sql/V1__init.sql) *(백엔드 저장소 `src/main/resources/db/migration/V1__init.sql` · 체크섬 `88FD3F0FF71878AACC1FD7B376A23D759FD2E95736B4E92604CAB6D04E4B9AB1` 100% 보존)* + 증분 [`V2`](./sql/V2__system_policy_role_permissions.sql) · [`V3`](./sql/V3__users_locked_until.sql) · [`V4`](./sql/V4__users_token_cutoff.sql) · [`V5`](./sql/V5__request_assets_scene_meta.sql) · [`V6`](./sql/V6__security_and_cost_hardening.sql) · [`V7`](./sql/V7__continuous_video_source_columns.sql) · [`V8`](./sql/V8__video_version_plan_and_dialogue.sql) · [`V9`](./sql/V9__scenario_presets.sql) · [`V10`](./sql/V10__duration_5sec_steps_and_preset_defaults.sql) *(PostgreSQL 통합·단위 테스트 **170/170 통과**)*
- **연계 문서**:
  - [00. 문서 변경 이력 (패치노트)](./00_문서_변경이력_패치노트.md)
  - [01. Spring Boot 4.2.0 백엔드 연동 요청서](./01_SpringBoot_백엔드_연동_요청서.md)
  - [03. AI 영상생성 모델 비교 및 파이프라인 가이드](./03_AI_영상생성_모델비교_및_파이프라인_가이드.md)

> **프론트엔드 1:1 정합성 보장**: 아래 모든 `enum` 코드값과 Java `record` 필드명은 프론트엔드 저장소의 `src/types/domain.ts`([GitHub](https://github.com/tjgksmf1012/AI-video-production-frontend/blob/main/src/types/domain.ts)) 및 `src/lib/api/types.ts`([GitHub](https://github.com/tjgksmf1012/AI-video-production-frontend/blob/main/src/lib/api/types.ts))와 **단 한 글자도 틀리지 않게 대조 완료**되었습니다.

---

## 1. 팀 공용 PostgreSQL · Flyway · 파일 저장소 빠른 세팅

### 1.1 팀원 3명이 같은 DB를 편하게 쓰는 방법 (PostgreSQL `16.16` 통일)
로컬 환경은 **PostgreSQL `16.16`**으로 버전을 통일하며, 공용 개발 DB가 필요할 경우 아래 구성을 사용할 수 있습니다.
1. 로컬 PostgreSQL `16.16`에서 `CREATE DATABASE shortsapi;` 생성 *(또는 `Neon` / `Supabase` 무료 PostgreSQL 인스턴스 공유)*
2. 프로젝트 폴더에 `.env.example`을 복사해 `.env` 파일 작성 (`DB_PASSWORD`, `JWT_SECRET` 등 — `spring.config.import`로 자동 로드, Git 커밋 금지)
3. 백엔드 레포에 이미 추가된 **`flyway-database-postgresql`** 이 앱 시작 시 `src/main/resources/db/migration/V1`~`V10` SQL을 자동 실행하므로 **모든 팀원·배포 환경에 앱 20개 테이블(`V1` 17 + `V6` 2 + `V9` 1) + `V8` 뷰 1개(`request_scenes`)가 똑같이 생성**됩니다.

### 1.2 영상·사진·자막 파일 저장소 원칙 (DB 용량 보호 · 12/9 최종 확정)
- 생성된 MP4 영상, 썸네일, 참조 사진, 참고 문서(PDF/DOCX/HWPX/TXT), 자막(`.srt`)은 **PostgreSQL(`BYTEA`)에 직접 저장하지 않습니다.**
- 파일 원본은 **백엔드 서버 파일시스템(`uploads/{photos,docs,videos,bgm}` · `MediaStorageService` 추상화로 추후 R2/S3 즉시 교체 가능)**에 저장하고, DB 테이블(`request_assets`, `request_documents`, `job_cut_tasks`, `video_versions`)에는 서명 없는 원본 `storage_key`와 `url`만 저장합니다.
- 자막은 DB `video_versions.cues_json`과 서버 파일시스템 `.srt`를 함께 관리하며(`.srt`·`docs/` 직접 웹 접근 `404` 차단), 사진·영상 URL은 API 응답 시점에만 **HMAC-SHA256 만료 서명(`?exp=&sig=`)**을 부착해 보호합니다.

### 1.3 `application.yaml` 권장 핵심 설정
```yaml
server:
  port: ${PORT:8080}

spring:
  application:
    name: shortsapi
  config:
    import: optional:file:.env[.properties]
  datasource:
    url: ${DB_URL:jdbc:postgresql://localhost:5432/shortsapi}
    username: ${DB_USERNAME:postgres}
    password: ${DB_PASSWORD:postgres}
  jpa:
    open-in-view: false
    hibernate:
      ddl-auto: validate # 스키마 변경은 Flyway(V1__init.sql 등)로만 관리
    properties:
      hibernate:
        jdbc.time_zone: Asia/Seoul
  flyway:
    enabled: true
    locations: classpath:db/migration
    baseline-on-migrate: true
  jackson:
    time-zone: Asia/Seoul

app:
  cors:
    allowed-origins:
      - http://localhost:3000
      - https://admission-shorts-studio.vercel.app
  ai:
    kling-api-key: ${KLING_API_KEY:}
```

---

## 2. DB 테이블 요약 (`docs/sql/V1__init.sql` 총 17개 테이블)

| # | 테이블명 | 역할 | 핵심 특징 |
| :-: | :--- | :--- | :--- |
| 1 | `users` | 교내 사용자 계정 | `failed_login_count`(5회 잠금), `locked_until`(V3, 15분 뒤 자동 해제), `tokens_revoked_before_ms`·`token_exempt_digest`(V4, 비밀번호 변경·초기화 후 이전 토큰 무효), `must_change_password` |
| 2 | `system_policies` | 전역 비용·AI 표기 정책 | `id = 1` 싱글톤 행, 기본값 자동 INSERT |
| 3 | `admission_schedules` | 2027 입시 일정 마스터 | 4개 기본 일정 자동 INSERT |
| 4 | `auto_triggers` | D-n 자동 생성 규칙 | `schedule_id` `ON DELETE RESTRICT` (연결 일정 삭제 차단) |
| 5 | `content_requests` | 영상 제작 요청 본체 | `duration_sec`, `resolution`, `aspect_ratio`, `bgm_preset` 포함 |
| 6 | `request_documents` | 첨부 참고 문서 | `facts_json(JSONB)` + 오브젝트 스토리지 `storage_key` |
| 7 | `request_assets` | 첨부 캠퍼스 사진 (최대 6장) | `sort_order`, `role(I2V_REF\|ENDING_CARD)` |
| 8 | `request_proposals` | AI 3안 시안 (A/B/C) | `(request_id, code)` 유니크 |
| 9 | `proposal_scenes` | 5초 단위 컷 (2·3·4·5·6컷, `V10`) | 한글 `narration_ko` + 영문 `visual_prompt_en` 분리 |
| 10 | `pipeline_jobs` | 비동기 렌더링 잡 큐 | `SELECT ... FOR UPDATE SKIP LOCKED` 폴링 대상 |
| 11 | `job_steps` | 5단계 파이프라인 상태 | `SCRIPT·TTS·CLIPS·SUBTITLE·COMPOSE` 진행/비용 |
| 12 | `job_cut_tasks` | **AI 영상 컷·작업 추적** | **외부 작업 ID(`interaction_id` / `task_id`) 영속화 + 특정 컷 부분 재생성 재사용** |
| 13 | `video_versions` | 버전별 최종 MP4·자막 | `cues_json(JSONB)`으로 v1↔v2 Diff 및 무료 자막 재합성 |
| 14 | `reviews` | 검수 승인·반려·재생성 이력 | `decision`, `reason_code`, `comment` |
| 15 | `publications` | 홈페이지 URL 발행·예약 배포 | `mode(IMMEDIATE\|SCHEDULED)`, `external_url` |
| 16 | `notifications` | 포털 알림 | `target_user_id` 및 `audience_roles_json` 스코핑 |
| 17 | `audit_logs` | 관리자 감사 로그 | 주요 보안·운영 이력 기록 (`AuditLogService` 구현 완료) |

### 2.1 증분 Flyway 마이그레이션 (`V2` ~ `V10`, `V1__init.sql` 원형 100% 보존)
- **`V2__system_policy_role_permissions.sql`**: `system_policies.role_permissions_json` 추가 (S08 실시간 역할별 권한 매트릭스 · MP4 다운로드 기본 `ADMIN` 전용 통제).
- **`V3__users_locked_until.sql`**: `users.locked_until` 추가 (5회 로그인 실패 시 15분 후 자동 잠금 해제).
- **`V4__users_token_cutoff.sql`**: `users.tokens_revoked_before_ms` · `token_exempt_digest` 추가 (서버 재시작 후에도 비밀번호 변경·초기화·로그아웃 이전 JWT 무효화 영속 유지).
- **`V5__request_assets_scene_meta.sql`**: `request_assets.scene_tag` · `description` 추가 (공식 실사·업로드 사진 역할 태그 5종 및 한 줄 설명 영속화).
- **`V6__security_and_cost_hardening.sql`** *(v2.16.1~v2.16.2 QA 13·14차 보안·예산 원장)*:
  - `uploaded_media(storage_key PK, owner_id, created_at)` — 직접 업로드 파일 소유권 레지스트리(타인 업로드 사진 가로채기 IDOR 차단 + 24시간 미연결 고아 업로드 자동 정리 기준).
  - `ai_cost_ledger(id, request_id, year_month, cost_usd, source, created_at)` — 삭제 불가(append-only) 월간 AI 비용 원장(요청 삭제를 통한 당월 예산 리셋 우회 원천 차단).
- **`V7__continuous_video_source_columns.sql`** *(v2.17 Kling 4.0 연속 멀티샷 원본 영상 추적)*:
  - `pipeline_jobs.source_task_id` · `source_video_key` · `source_duration_sec` 추가 + `ck_pipeline_jobs_source_video` 제약 + `uq_pipeline_jobs_source_per_version` 부분 유니크 인덱스 (`RUNNING`/`DONE` 범위).
- **`V8__video_version_plan_and_dialogue.sql`** *(팀원 DB 확장 · v2.31 풀스택 연동)*:
  - `public.request_scenes` 뷰 신설 (`request_proposals` + `proposal_scenes` 조회 통합), `video_versions.plan_snapshot_json`(+ 자동 캡처 트리거 `trg_capture_video_version_plan`), `ck_video_versions_cues`(자막 항목별 선택 `speaker` 화자 검증).
- **`V9__scenario_presets.sql`** *(v2.31 관리자 시나리오 프리셋 DB 마스터)*:
  - `scenario_presets` 테이블 생성 + 충남도립대 기본 시나리오 프리셋 7종 시드 (관리자 S08 CRUD 연동).
- **`V10__duration_5sec_steps_and_preset_defaults.sql`** *(v2.32 5초 간격 길이 확장 및 프리셋/사진 분리)*:
  - `content_requests`/`auto_triggers`/`scenario_presets` `duration_sec IN (10, 15, 20, 25, 30)` 확장 (2~6컷) 및 기본 7종 프리셋 `auto_official_photos = FALSE` 전환.

> **JPA Enum 매핑 주의사항 (필독 — `be79f9a` 반영 완료)**:  
> - `V1__init.sql`은 `VARCHAR + CHECK`를 사용합니다.  
> - **UPPER_SNAKE_CASE Enum 14종**(`UserRole`, `UserStatus`, `RequestStatus`, `PipelineStep`, `StepStatus`, `ScriptMode` 등)은 `@Enumerated(EnumType.STRING)`을 사용합니다.  
> - **소문자·특수기호 코드 Enum 5종**(`VideoResolution("720p"|"1080p")`, `AspectRatioCode("16:9"|"9:16")`, `BgmPresetCode`, `SubtitleStyleCode`, `ClarifyMode`)은 **`@Enumerated(EnumType.STRING)`을 절대 사용하면 안 됩니다**(DB `CHECK` 제약이 `P720`·`LANDSCAPE_16_9`를 거부). 대신 백엔드 `common/enums/converter/`에 구현된 **`@Converter(autoApply = true)` JPA `AttributeConverter` 5종**이 `getCode()` ↔ Enum 변환을 자동 처리합니다.

---

## 3. 실제 백엔드 패키지 구조 (`kr.cnsu.shortsapi` · BE `v2.33` / FE `v2.38` 기준)

```text
src/main/java/kr/cnsu/shortsapi/
├── common/
│   ├── config/         # SecurityConfig (JWT · CORS), AccountEnforcementFilter, ApiRateLimitFilter(429), RequestPathNormalizer, JacksonNullByteGuardConfig(\u0000 400 차단), CorsProperties ✅
│   ├── controller/     # HealthController (/api/v1/health) ✅
│   ├── enums/          # 공통 Enum 19종(SubtitleStyleCode 4종 NONE 포함) + converter/ (JPA @Converter(autoApply=true) 5종) ✅
│   ├── dto/            # ErrorResponseDto ✅
│   ├── http/           # BoundedHttpReader (HTTP 스트리밍 응답 데드라인·용량 방어) ✅
│   └── exception/      # ApiException, GlobalExceptionHandler (400/403/404/405/409/413/415/429/500) ✅
├── auth/               # S01 인증 (AuthController, AuthService, JwtTokenService, TokenRevocationService) ✅
├── admin/              # S08 관리자 (사용자 · CreatedUserResponseDto · 시나리오 프리셋 AdminScenarioPresetController/Service · 정책/RolePermissionsDto · 감사 로그 · AdminSystemStatusController · KlingAccountService/KlingQuotaResponseDto) ✅
├── schedule/           # 입시 일정 마스터 (AdmissionSchedule, AdmissionScheduleRepository 비관적 락) ✅
├── ai/                 # Live/StubScriptPlannerAdapter(Ollama/OpenAI 10항목 코치), PromptChecklistSupport, KlingNativeAudioAdapter($0), Live/StubVideoGeneratorAdapter(Kling 연속 멀티샷 · SSRF 방어), BgmAssetResolver, SubtitleSrtService, SubtitleTimingAlignerService(whisper-gpu/silencedetect), FfmpegVideoComposerService(엔딩카드 · 꼬리 링 버퍼), PipelineJobWorker ✅
├── notification/       # S02 알림 API (DB 실시간 역할 기준 필터링) ✅
├── trigger/            # S08 입시 일정 · 예약 탭 연계 자동 생성 규칙 API(비관적 락) + AutoTriggerScheduler ✅
├── user/               # User 엔티티, UserRepository(행 락), DevSeedUsersInitializer(보안 일회성 패스워드) ✅
├── audit/              # AuditLogService (감사 로그 기록/조회) ✅
├── storage/            # MediaStorageService, LocalFileStorageService(PDF/DOCX/HWPX/MS949·UTF-16LE · 업로드 토큰 단조 시계 폐기), MediaUrlSigner(HMAC Fail-Closed), ImageMetadataStripper(무손실 EXIF 제거), UploadController(Range 206·HEAD·미서명 403) ✅
├── request/            # S02~S06 대시보드 · 요청 · 문서 · 10항목 코치(/clarify) · 3안 시안 · 진행 · 검수 · 부분/2차 연속 재생성 API + *Dto ✅
└── publication/        # S07 배포 관리 API + PublicationScheduler + PublicPublicationController(비인증 목록/단건 PublicPublicationResponseDto) ✅
```

> **DTO 클래스 명명 규칙 (`v2.33` 총 57종 `*Dto.java`)**: 백엔드 저장소의 모든 DTO 클래스는 끝에 `Dto`를 붙이는 규칙(`LoginRequestDto`, `UserSummaryResponseDto`, `CreatedUserResponseDto`, `PublicPublicationResponseDto`, `KlingQuotaResponseDto`, `RolePermissionsDto`, `ScenarioPresetDto`, `ScenarioPresetRequestDto`, `VideoVersionPlanSnapshotDto`, `ErrorResponseDto` 등 **57종**)으로 통일되어 있습니다. 아래 스니펫의 JSON 필드명·타입은 백엔드 `*Dto` 레코드와 1:1 일치합니다.

---

## 4. 공통 Enum 코드 (`common/enums`)

> **중요 주의사항**: 프론트엔드 JSON에서는 `720p`, `16:9`, `clean_white`, `campus_bright`, `single`처럼 **소문자나 특수문자(`:`)가 포함된 코드값**을 사용합니다. 아래 `@JsonValue`와 `@JsonCreator`를 그대로 넣어야 Jackson 직렬화/역직렬화가 오류 없이 동작합니다.

```java
package kr.cnsu.shortsapi.common.enums;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Arrays;

// 1) UPPER_SNAKE_CASE 그대로 JSON 송수신하는 Enum들
public enum UserRole { REQUESTER, REVIEWER, ADMIN }
public enum UserStatus { ACTIVE, INACTIVE, LOCKED }

public enum RequestStatus {
    DRAFT, PROPOSAL_READY, QUEUED, GENERATING,
    REVIEW_PENDING, REJECTED, FAILED,
    PUBLISH_PENDING, PUBLISH_SCHEDULED, PUBLISHED, CANCELED
}

public enum PipelineStep { SCRIPT, TTS, CLIPS, SUBTITLE, COMPOSE }
public enum StepStatus { PENDING, RUNNING, DONE, FAILED }
public enum ScriptMode { AI, MANUAL }
public enum PhotoRole { I2V_REF, ENDING_CARD }
public enum ProposalCode { A, B, C }
public enum ReviewDecision { APPROVED, REJECTED, PARTIAL_REGEN }
public enum RejectReasonCode { SCRIPT_ERROR, VOICE_UNNATURAL, SUBTITLE_SYNC, VIDEO_QUALITY, OTHER }
public enum RegenTarget { SCRIPT, TTS, CLIPS, SUBTITLE }
public enum PublicationChannel { HOMEPAGE, YOUTUBE, INSTAGRAM }
public enum PublicationMode { IMMEDIATE, SCHEDULED }
public enum PublicationStatus { SCHEDULED, PUBLISHED, FAILED, CANCELED }

// 2) 소문자·기호 문자열로 JSON 송수신하는 Enum들 (@JsonValue / @JsonCreator 필수)
public enum VideoResolution {
    P720("720p"),
    P1080("1080p");

    private final String code;
    VideoResolution(String code) { this.code = code; }

    @JsonValue
    public String getCode() { return code; }

    @JsonCreator
    public static VideoResolution from(String value) {
        return Arrays.stream(values())
                .filter(v -> v.code.equalsIgnoreCase(value))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unsupported resolution: " + value));
    }
}

public enum AspectRatioCode {
    LANDSCAPE_16_9("16:9"),
    PORTRAIT_9_16("9:16");

    private final String code;
    AspectRatioCode(String code) { this.code = code; }

    @JsonValue
    public String getCode() { return code; }

    @JsonCreator
    public static AspectRatioCode from(String value) {
        return Arrays.stream(values())
                .filter(v -> v.code.equals(value))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unsupported aspectRatio: " + value));
    }
}

public enum BgmPresetCode {
    CAMPUS_BRIGHT("campus_bright"),
    ACOUSTIC_CALM("acoustic_calm"),
    TRENDY_BEAT("trendy_beat"),
    NONE("none");

    private final String code;
    BgmPresetCode(String code) { this.code = code; }

    @JsonValue
    public String getCode() { return code; }

    @JsonCreator
    public static BgmPresetCode from(String value) {
        return Arrays.stream(values())
                .filter(v -> v.code.equalsIgnoreCase(value))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unsupported bgmPreset: " + value));
    }
}

public enum SubtitleStyleCode {
    CLEAN_WHITE("clean_white"),
    HIGHLIGHT_YELLOW("highlight_yellow"),
    NAVY_BAR("navy_bar"),
    NONE("none"); // v2.18 자막 없음 (V1 CHECK 무변경: clarify_answers_json._subtitleMode 영속화)

    private final String code;
    SubtitleStyleCode(String code) { this.code = code; }

    @JsonValue
    public String getCode() { return code; }
    // 실제 구현에는 V1 CHECK 호환용 toDbColumnCode() / fromDbWithClarifyJson() 포함

    @JsonCreator
    public static SubtitleStyleCode from(String value) {
        return Arrays.stream(values())
                .filter(v -> v.code.equalsIgnoreCase(value))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unsupported subtitleStyle: " + value));
    }
}

public enum ClarifyMode {
    SINGLE("single"),
    MULTI("multi");

    private final String code;
    ClarifyMode(String code) { this.code = code; }

    @JsonValue
    public String getCode() { return code; }

    @JsonCreator
    public static ClarifyMode from(String value) {
        return Arrays.stream(values())
                .filter(v -> v.code.equalsIgnoreCase(value))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unsupported clarifyMode: " + value));
    }
}
```
*(실제 Java 파일로 작성할 때는 public enum마다 별도 `.java` 파일로 분리하세요.)*

---

## 5. 도메인별 Java 21 `record` DTO 전체 명세

### 5.1 공통 에러 응답 (`common/dto`)
```java
package kr.cnsu.shortsapi.common.dto;

import java.util.Map;

public record ErrorResponse(
        String code,                     // 예: "BUDGET_EXCEEDED", "ACCOUNT_LOCKED", "VALIDATION_ERROR"
        String message,                  // 사용자에게 토스트/배너로 바로 노출할 한글 메시지
        Map<String, String> fieldErrors  // 선택: 필드별 검증 실패 사유
) {
    public static ErrorResponse of(String code, String message) {
        return new ErrorResponse(code, message, null);
    }
}
```

### 5.2 인증 DTO (`auth/dto` — S01)
```java
package kr.cnsu.shortsapi.auth.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.common.enums.UserStatus;

// POST /api/v1/auth/login
public record LoginRequest(
        @NotBlank @Email String email,
        @NotBlank String password,
        Boolean remember
) {}

// GET /api/v1/auth/me, User 목록·단건 공통 응답
public record UserSummaryResponse(
        Long id,
        String name,
        String dept,
        String email,
        UserRole role,
        UserStatus status,
        int failedLoginCount,
        String lastLoginAt,          // "YYYY-MM-DD HH:mm" 또는 "-"
        boolean mustChangePassword
) {}

// POST /api/v1/auth/login 응답 (HttpOnly 쿠키를 쓰면 accessToken은 null 가능)
public record LoginResponse(
        UserSummaryResponse user,
        String accessToken
) {}

// POST /api/v1/auth/change-password
public record ChangePasswordRequest(
        @NotBlank String currentPassword,
        @NotBlank @Size(min = 8, max = 100) String newPassword
) {}

// POST /api/v1/auth/password-reset-request
public record PasswordResetRequest(
        @NotBlank @Email String email
) {}
```

### 5.3 대시보드 · 영상 제작 요청 · 3단계 스튜디오 DTO (`request/dto` — S02~S06)

#### ① 하위 중첩 DTO (`ContentRequestResponse` 구성요소)
```java
package kr.cnsu.shortsapi.request.dto;

import java.math.BigDecimal;
import java.util.List;
import kr.cnsu.shortsapi.common.enums.*;

public record RequestDocumentDto(
        String id,
        String name,
        String sizeLabel,
        List<String> facts
) {}

public record RequestPhotoDto(
        String id,
        String name,
        String color,
        String imageUrl,
        PhotoRole role,
        String sceneTag,          // V5: CAMPUS_AERIAL | CLASSROOM_LAB | STUDENT_LIFE | DORMITORY | FREE_CUSTOM
        String description        // V5: 사진 한 줄 설명 (최대 300자)
) {}

public record ProposalSceneDto(
        int sceneNo,
        Integer durationSec,      // 기본 5
        String timeRangeLabel,    // 예: "00:00~00:05"
        String label,
        String bg,
        String imageUrl,
        String narrationKo,
        String visualPromptEn,    // Kling 등 영상 AI 영문 프롬프트 ("no school uniforms, no text" 포함)
        String photoId            // nullable
) {}

public record ProposalVariantDto(
        String id,
        ProposalCode code,        // A | B | C
        String name,
        String tone,
        List<ProposalSceneDto> scenes
) {}

public record SubtitleCueDto(
        @Min(1) int index,        // 1-based 순번 (1, 2, 3...)
        double startSec,          // v2.18: 0.1초 단위 소수 초 지원
        double endSec,
        String sceneLabel,
        String text,
        @Size(max = 30) String speaker  // V8: 선택 화자명 (예: "수험생", "선배"; 공백은 null 정규화)
) {}

public record VideoVersionDto(
        int version,
        String createdAt,
        String videoUrl,          // nullable (HMAC 서명 URL)
        String thumbnailUrl,      // nullable (대표 썸네일 서명 URL)
        VideoResolution resolution,
        List<SubtitleCueDto> cues,
        String note,
        VideoVersionPlanSnapshotDto planSnapshot // V8: 해당 버전 생성 시점의 대본·장면 구성 스냅샷
) {}

public record ReviewEntryDto(
        String id,
        int version,
        String reviewerName,
        ReviewDecision decision,
        RejectReasonCode reasonCode,
        String comment,
        String createdAt
) {}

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
```

#### ② 요청 본체 · 대시보드 · 일괄삭제 · Presigned 업로드
```java
// GET /api/v1/requests, GET /api/v1/requests/{id}, POST/PUT 응답 본체
public record ContentRequestResponse(
        Long id,
        String title,
        String dept,
        String requesterName,
        Long requesterId,
        String purpose,
        int durationSec,                 // 10 | 15 | 20 | 25 | 30 (V10)
        VideoResolution resolution,      // "720p" | "1080p"
        AspectRatioCode aspectRatio,     // "16:9" | "9:16"
        BgmPresetCode bgmPreset,         // "campus_bright" | ...
        ScriptMode scriptMode,
        String scriptText,
        String ttsVoice,
        SubtitleStyleCode subtitleStyle,
        boolean showAiWatermark,
        String desiredPublishDate,       // "YYYY-MM-DD"
        RequestStatus status,
        int currentVersion,
        BigDecimal totalCostUsd,
        String thumbColor,
        String thumbImageUrl,
        String createdAt,                // "YYYY-MM-DD HH:mm"
        String updatedAt,                // "YYYY-MM-DD HH:mm"
        List<RequestDocumentDto> documents,
        List<RequestPhotoDto> photos,
        List<ProposalVariantDto> proposals,
        String selectedProposalId,
        Map<String, List<String>> clarifyAnswers,
        List<String> selectedFacts,
        List<StepStateDto> steps,
        List<VideoVersionDto> versions,
        List<ReviewEntryDto> reviews,
        boolean includeEndingCard        // v2.19: 2.5초 공식 충남도립대 그래픽 엔딩카드
) {}

// POST /api/v1/requests, PUT /api/v1/requests/{id}
public record RequestUpsertRequest(
        @NotBlank @Size(max = 160) String title,
        @NotBlank @Size(max = 80) String dept,
        String purpose,
        @NotNull Integer durationSec,           // 10, 15, 20, 25, 30 검증 (V10)
        VideoResolution resolution,             // null이면 기본 720p
        AspectRatioCode aspectRatio,            // null이면 기본 16:9
        BgmPresetCode bgmPreset,                // null이면 기본 campus_bright
        @NotNull ScriptMode scriptMode,
        String scriptText,
        @NotBlank String ttsVoice,
        @NotNull SubtitleStyleCode subtitleStyle,
        boolean showAiWatermark,
        @NotBlank String desiredPublishDate,    // "YYYY-MM-DD"
        List<RequestDocumentDto> documents,
        List<RequestPhotoDto> photos,
        List<ProposalVariantDto> proposals,
        String selectedProposalId,
        Map<String, List<String>> clarifyAnswers,
        List<String> selectedFacts,
        RequestStatus status,                   // DRAFT | PROPOSAL_READY | GENERATING(서버에서 QUEUED 처리)
        Boolean includeEndingCard               // v2.19: nullable (기본 false)
) {}

// GET /api/v1/dashboard/summary
public record DashboardSummaryResponse(
        long generating,
        long reviewPending,
        long publishPending,
        long published,
        long failed,
        BigDecimal monthlySpentUsd,
        BigDecimal monthlyBudgetUsd,
        List<ContentRequestResponse> recentRequests
) {}

// DELETE /api/v1/requests/bulk
public record BulkDeleteRequest(
        @NotEmpty List<Long> ids
) {}

// POST /api/v1/uploads/presign
public record PresignUploadRequest(
        @NotBlank String fileName,
        @NotBlank String contentType,
        @Min(1) @Max(10 * 1024 * 1024) long sizeBytes,
        Boolean portraitConsentConfirmed         // 서버 강제 true 필수 (미확인 시 400 PORTRAIT_CONSENT_REQUIRED)
) {}

public record PresignUploadResponse(
        String uploadUrl,
        String publicUrl,
        String fileKey,
        Map<String, String> headers
) {}
```

#### ③ AI 기획 질문 · 3안 시안 · 컷 편집 · 시안 확정 (S03 Step 2~3)
```java
// POST /api/v1/requests/{id}/clarify (10항목 다중 턴 코치 + 사진 연동)
public record ClarifyRequest(
        @NotBlank String title,
        @NotBlank String dept,
        String purpose,
        @NotNull Integer durationSec,
        List<String> documentIds,
        String draftPrompt,
        AspectRatioCode aspectRatio,
        VideoResolution resolution,
        BgmPresetCode bgmPreset,
        SubtitleStyleCode subtitleStyle,
        Integer photoCount,
        Boolean autoFillRemaining,
        Map<String, String> currentSlots,
        List<PromptInterviewTurnDto> conversation,
        List<RequestPhotoDto> photos
) {}

public record ClarifyQuestionDto(
        String id,
        String question,
        ClarifyMode mode,        // "single" | "multi"
        int maxSelect,
        String hint,
        List<String> chips
) {}

public record ClarifyResponse(
        String extractedSummary,
        List<String> extractedFacts,
        int turn,
        int maxTurns,
        int completionScore,
        boolean readyForGeneration,
        String assistantMessage,
        List<PromptSlotStatusDto> slots,
        String refinedPromptPreview,
        List<ClarifyQuestionDto> questions
) {}

// POST /api/v1/requests/{id}/proposals
public record GenerateProposalsRequest(
        @NotBlank String title,
        @NotBlank String dept,
        String purpose,
        @NotNull Integer durationSec,
        VideoResolution resolution,
        AspectRatioCode aspectRatio,
        BgmPresetCode bgmPreset,
        @NotNull ScriptMode scriptMode,
        String scriptText,
        List<String> selectedFacts,
        Map<String, List<String>> clarifyAnswers,
        List<RequestPhotoDto> photos
) {}

public record GenerateProposalsResponse(
        RequestStatus status,                  // PROPOSAL_READY
        List<ProposalVariantDto> proposals,    // 3안 × (durationSec / 5)컷
        BigDecimal generationCostUsd
) {}

// PATCH /api/v1/requests/{id}/proposals/{proposalId}
public record UpdateProposalSceneItem(
        @Min(1) int sceneNo,
        @NotBlank String narrationKo,
        String visualPromptEn,
        String photoId
) {}

public record UpdateProposalRequest(
        @NotEmpty List<@Valid UpdateProposalSceneItem> scenes
) {}

// POST /api/v1/requests/{id}/proposals/{proposalId}/select
public record SelectProposalRequest(
        VideoResolution resolution,
        AspectRatioCode aspectRatio,
        BgmPresetCode bgmPreset
) {}
```

#### ④ 진행 폴링 · 검수 · 5초 컷 부분 재생성 · 다운로드 (S05~S06)
```java
// GET /api/v1/requests/{id}/progress (5초 폴링)
public record RequestProgressResponse(
        Long id,
        RequestStatus status,
        BigDecimal totalCostUsd,
        Integer currentVersion,
        String updatedAt,
        List<StepStateDto> steps
) {}

// PATCH /api/v1/requests/{id}/versions/{version}/subtitles
public record UpdateSubtitlesRequest(
        @NotEmpty List<@Valid SubtitleCueDto> cues,
        SubtitleStyleCode subtitleStyle,    // 선택 (4종 none 포함)
        Boolean autoAlignTiming,            // 선택 (whisper-gpu / silencedetect 자동 싱크)
        Boolean includeEndingCard           // 선택 (v2.19 2.5초 공식 엔딩카드 토글)
) {}

// POST /api/v1/requests/{id}/review
public record SubmitReviewRequest(
        @NotNull ReviewDecision decision,   // APPROVED | REJECTED
        RejectReasonCode reasonCode,        // REJECTED 시 필수
        String comment
) {}

// POST /api/v1/requests/{id}/regenerate (방안 A 부분 교체 + 방안 B 2차 연속 개편)
public record PartialRegenRequest(
        @NotNull RegenTarget target,        // SCRIPT | TTS | CLIPS | SUBTITLE
        List<Integer> sceneNos,             // 예: [4] → 방안 A 4번 컷 단독 재생성
        VideoResolution resolution,
        String comment,
        Map<Integer, String> cutPrompts,    // 컷별 수정 지시
        String revisionPrompt,              // v2.18 방안 B 전체 2차 연속 수정 지시
        Boolean keepProtagonist             // v2.18 방안 B 주인공 외형 자동 유지 (기본 true)
) {}

// GET /api/v1/requests/{id}/versions/{version}/download
public record DownloadUrlResponse(
        String downloadUrl,
        String filename
) {}
```

#### ⑤ 자동 생성 규칙 (S08 `입시 일정 · 예약` 탭)
```java
// POST /api/v1/triggers, PUT /api/v1/triggers/{id}
public record AutoTriggerRequest(
        @NotBlank @Size(max = 120) String name,
        @NotNull Long scheduleId,
        @Min(0) @Max(90) int offsetDays,
        @NotNull Integer durationSec,       // 10 | 15 | 20 | 25 | 30 (V10)
        @NotBlank String ttsVoice,
        boolean active
) {}

public record AutoTriggerResponse(
        Long id,
        String name,
        Long scheduleId,
        int offsetDays,
        int durationSec,
        String ttsVoice,
        boolean active,
        String lastTriggeredAt
) {}

// PATCH /api/v1/triggers/{id}/toggle
public record ToggleTriggerRequest(boolean active) {}
```

### 5.4 배포 관리 DTO (`publication/dto` — S07)
```java
package kr.cnsu.shortsapi.publication.dto;

import jakarta.validation.constraints.NotNull;
import kr.cnsu.shortsapi.common.enums.*;

// POST /api/v1/publications
public record CreatePublicationRequest(
        @NotNull Long requestId,
        @NotNull PublicationMode mode,      // IMMEDIATE | SCHEDULED
        String scheduledAt                  // SCHEDULED 시 "YYYY-MM-DD HH:mm"
) {}

// GET /api/v1/publications, POST 응답
public record PublicationResponse(
        Long id,
        Long requestId,
        String requestTitle,
        String dept,
        PublicationChannel channel,         // HOMEPAGE
        PublicationMode mode,
        String scheduledAt,
        String publishedAt,
        PublicationStatus status,
        String externalUrl
) {}
```

### 5.5 알림 & 시스템 설정 DTO (`admin/dto` — S08)
```java
package kr.cnsu.shortsapi.admin.dto;

import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.util.List;
import kr.cnsu.shortsapi.common.enums.*;

// GET /api/v1/notifications
public record NotificationResponse(
        Long id,
        String message,
        String targetUrl,
        String createdAt,
        boolean read,                       // 주의: DB 컬럼은 is_read, JSON 키는 반드시 "read"
        List<UserRole> audienceRoles,
        Long targetUserId
) {}

// POST /api/v1/admin/users → CreatedUserResponseDto (user + 1회용 tempPassword 반환)
public record CreateUserRequest(
        @NotBlank @Size(max = 60) String name,
        @NotBlank @Size(max = 80) String dept,
        @NotBlank @Email String email,
        @NotNull UserRole role
) {}

// PATCH /api/v1/admin/users/{id}
public record UpdateUserRequest(
        @NotBlank @Size(max = 60) String name,
        @NotBlank @Size(max = 80) String dept,
        @NotNull UserRole role
) {}

// PATCH /api/v1/admin/users/{id}/status
public record UpdateUserStatusRequest(
        @NotNull UserStatus status          // ACTIVE | INACTIVE
) {}

// POST /api/v1/admin/users/{id}/reset-password
public record TempPasswordResponse(
        String tempPassword,
        String name,
        String email
) {}

// POST /api/v1/admin/schedules, PUT /api/v1/admin/schedules/{id}
public record AdmissionScheduleRequest(
        @NotBlank @Size(max = 120) String name,
        @NotBlank String baseDate           // "YYYY-MM-DD"
) {}

public record AdmissionScheduleResponse(
        Long id,
        String name,
        String baseDate
) {}

// GET / PUT /api/v1/admin/policy
public record SystemPolicyDto(
        @NotNull @DecimalMin("2.0") @DecimalMax("50.0") BigDecimal costLimitUsd,
        @NotNull @DecimalMin("20.0") @DecimalMax("2000.0") BigDecimal monthlyBudgetUsd,
        boolean aiWatermarkEnabled,
        boolean enforceAiWatermark,
        @NotBlank @Size(max = 120) String aiWatermarkText,
        RolePermissionsDto rolePermissions  // V2: 역할별 체크박스 권한 (부분 수정 시 기존 플래그 병합 보존)
) {}

// 이 외 추가 실구현 DTO: PublicPublicationResponseDto(비인증 공개 목록/뷰어),
// SystemStatusResponseDto(런타임 진단), KlingQuotaResponseDto(잔여 유닛),
// RolePermissionsDto(역할 권한 매트릭스), PromptInterviewTurnDto / PromptSlotStatusDto(코치),
// ScenarioPresetDto / ScenarioPresetRequestDto(V9 시나리오 프리셋 CRUD),
// VideoVersionPlanSnapshotDto(V8 버전별 시나리오 스냅샷)

// GET /api/v1/admin/audit-logs
public record AuditLogResponse(
        Long id,
        String actor,
        String action,
        String target,
        String createdAt
) {}
```

---

## 6. 초기 개발 계정 시더 (`DevSeedUsersInitializer` — 실제 구현 요약)

`V1__init.sql`에는 평문 비밀번호를 넣지 않으며, 실제 백엔드의 `DevSeedUsersInitializer`는 **`@ConditionalOnProperty(name = "app.seed.enabled", havingValue = "true")`**일 때(`users` 테이블이 비어 있는 최초 1회 한정) **계정 4개**(`admin@cnsu.ac.kr`, `requester@cnsu.ac.kr`, `reviewer@cnsu.ac.kr`, 잠금 테스트 계정 `daeun@cnsu.ac.kr`)를 BCrypt 해시로 자동 생성합니다.
- **보안 규칙**: `APP_SEED_PASSWORD`를 비워 두거나 공개 기본값(`cnsu2027!`)을 그대로 쓰면 하드코딩 비밀번호 유출을 막기 위해 **안전한 일회성 무작위 비밀번호를 자동 생성해 서버 시작 로그에 1회만 출력**합니다. (운영 서버 배포 후에는 반드시 `APP_SEED_ENABLED=false`로 전환)

---

## 7. 프론트엔드 ↔ 백엔드 연동 전 최종 체크리스트

1. **JSON 키 `read` 주의**: `NotificationResponse`의 `boolean read` 필드는 Java `record`를 쓰면 자동으로 JSON 키가 `"read"`로 직렬화됩니다(일반 class + `isRead()` getter를 쓸 경우 Jackson이 `"read"`로 뽑는지 꼭 확인).
2. **목록 API 반환 타입 자유도**: `List<T>`를 그대로 반환해도 되고, Spring Data JPA `Page<T>`를 그대로 반환해도 프론트엔드 `unwrapListResponse`가 자동으로 파싱합니다.
3. **CORS 설정**: `allowCredentials(true)` + 허용 Origin(`http://localhost:3000`, `https://admission-shorts-studio.vercel.app`) 필수.
4. **프론트 실서버 전환 테스트 방법**: 프론트엔드 `.env.local`에 아래 두 줄만 넣고 `npm run dev` 실행 시 하드코딩 0건으로 백엔드에 즉시 붙습니다.
   ```env
   NEXT_PUBLIC_USE_MOCK=false
   NEXT_PUBLIC_API_BASE_URL=http://localhost:8080/api/v1
   ```
