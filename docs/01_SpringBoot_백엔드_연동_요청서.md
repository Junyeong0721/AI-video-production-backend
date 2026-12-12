# 충남도립대학교 입시 홍보영상 포털 — Spring Boot 백엔드 연동 요청서

- **최종 개정일**: 2026-12-12 *(v2.16 — 30초 6컷 기본화 · 충남도립대 공식 실사 4장 백엔드/프론트 내장 · `V5` `request_assets` 사진 역할(`sceneTag`)·한 줄 설명(`description`) · Step 2 코치 사진 연동 & 6컷 자동 `photoId` 매핑 · Kling 4.0 `omni-video` 다중 참조 `@ref_1`+`@ref_2` · `V1` 17테이블 무변경)*
- **프론트엔드 저장소**: `https://github.com/tjgksmf1012/AI-video-production-frontend` (Next.js 16 · Vercel 배포 `https://admission-shorts-studio.vercel.app`)
- **백엔드 대상 저장소**: `https://github.com/Junyeong0721/AI-video-production-backend` (`kr.cnsu.shortsapi`)
- **바로 복붙·참조 가능한 연계 문서**:
  - **문서 변경 이력 (패치노트)**: [`docs/00_문서_변경이력_패치노트.md`](./00_문서_변경이력_패치노트.md)
  - **PostgreSQL Flyway DDL**: [`docs/sql/V1__init.sql`](./sql/V1__init.sql) + [`V2`](./sql/V2__system_policy_role_permissions.sql) + [`V3`](./sql/V3__users_locked_until.sql) + [`V4`](./sql/V4__users_token_cutoff.sql) + [`V5`](./sql/V5__request_assets_scene_meta.sql) (`src/main/resources/db/migration/` 반영 완료)
  - **Java 21 Enum · Record DTO 전체 명세**: [`docs/02_PostgreSQL_Flyway_DDL_및_SpringBoot_DTO_가이드.md`](./02_PostgreSQL_Flyway_DDL_및_SpringBoot_DTO_가이드.md)
  - **AI 영상생성 모델 비교 · 파이프라인 가이드**: [`docs/03_AI_영상생성_모델비교_및_파이프라인_가이드.md`](./03_AI_영상생성_모델비교_및_파이프라인_가이드.md)
  - **프롬프트·영상 변화이력 로그**: [`docs/04_프롬프트_및_영상_변화이력_로그.md`](./04_프롬프트_및_영상_변화이력_로그.md)
  - **학교 상시 PC 배포·운영 가이드**: [`docs/05_학교서버_배포_및_운영_가이드.md`](./05_학교서버_배포_및_운영_가이드.md)
- **백엔드 현재 구현 완료 현황 (`AI-video-production-backend` `main` 기준, `v2.16` · 2026-12-12)**:
  - Spring Boot `4.2.0` / Java `21` / Gradle (`rootProject.name = 'shortsapi'`) / **PostgreSQL `16.16`** (팀 버전 통일)
  - **완료된 실 API · 워커 · 인프라 (404 제로 · 테스트 `.env` 완전 격리)**:
    - **S01 인증/로그인 (`/api/v1/auth/*`)**: ✅ 완료 (`AccountEnforcementFilter`, 단조 ms JWT 즉시 폐기, 로그인 행 락, `ApiRateLimitFilter` 429 속도 제한 포함)
    - **S02 대시보드 · 알림 (`/api/v1/dashboard/summary`, `/api/v1/notifications/*`)**: ✅ 완료
    - **S03~S06 요청 · 첨부 · 10항목 프롬프트 코치 · 진행 · 검수 · 부분 재생성 (`/api/v1/requests/*`, `/api/v1/uploads/*`, `/api/v1/files/*`)**: ✅ **전 엔드포인트 완료** (10항목 4분류 다중 턴 `POST /clarify` · `proposals` · `regenerate`, PDF/DOCX/HWPX 실추출, 업로드 이미지 무손실 EXIF/GPS/XMP 제거, **HMAC-SHA256 만료 서명 미디어 URL(`?exp=&sig=`)** 기반 HTTP `GET`/`HEAD` `Range 206` 지연 오픈 O(1) 스트리밍, `PipelineJobWorker` 4스레드 전용 풀 + 하트비트 워커, FFmpeg 클린 마스터(`-raw.mp4`) 기반 자막 `$0` 실재합성·정규화 오디오 믹싱·BGM 프리셋·대표 썸네일 자동 추출)
    - **S07 배포 관리 · 공개 뷰어 (`/api/v1/publications/*`, `GET`/`HEAD` `/api/v1/public/publications/{requestId}`)**: ✅ 완료 (즉시/예약 배포 · 예약 취소 + `PublicationScheduler` + 비인증 공개 영상 뷰어 `/shorts/[id]` · 2시간 서명 MP4/썸네일 URL · `cnsu.ac.kr` 루트/서브도메인 임베드 허용)
    - **S08 시스템 설정 · 런타임 진단 · 자동 규칙 (`/api/v1/admin/*`, `/api/v1/admin/system-status`, `/api/v1/triggers/*`)**: ✅ 완료 (`AutoTriggerScheduler` D-n 자동 요청 생성 + 관리자 로컬 GPU LLM/Kling/FFmpeg/스토리지/워커 진단 대시보드 포함)
    - **AI 실연동 어댑터 (`app.ai.mode=live`)**: ✅ **`LiveScriptPlannerAdapter`(로컬 GPU `Ollama`/OpenAI 호환 `/chat/completions`, 기본 `$0`) · `LiveVideoGeneratorAdapter`(Kling JWT/Bearer I2V · SSRF/스트리밍 방어) · `KlingNativeAudioAdapter`(Kling 네이티브 한국어 음성 단일화 · Google TTS 영구 제거)** 3종 구현 및 검증 완료 — `.env`에 Kling 키와 로컬 Ollama 실행 + `APP_AI_MODE=live` 전환만으로 즉시 실호출 가능
    - **학교 상시 PC 배포 패키지 & 스토리지 추상화**: ✅ `Dockerfile`(JRE 21 + `ffmpeg` + `fonts-noto-cjk`), `docker-compose.yml`(PostgreSQL 16.16 + API + `cloudflared` 터널), `MediaStorageService` 인터페이스 분리 완료

> **결론 요약**: 프론트엔드(Next.js)는 표준 HTTP REST JSON(`/api/v1/**`)으로만 통신합니다. **12/4 회의에서 영상 AI를 `Kling (울트라+)` 단일 모델(영상 생성 + 립싱크 통합)로 확정**했고, **1단계 핵심 목표는 "프론트 → 백엔드 → AI(`Kling`) 영상 생성 → 결과 반환" E2E 연결**입니다. 이미 구현된 S01·S08 API는 프론트 `src/lib/api/`와 100% 호환되며, 아래 요청·진행·영상 생성 엔드포인트만 순차 연동하면 하드코딩 0건으로 실서버 전환됩니다.

---

## 1. 백엔드 세팅 시 추가/확인 항목

### 1.1 `build.gradle` 의존성 및 런타임 도구
현재 기본 스타터(JPA, Flyway, Security, OAuth2 Resource Server JWT, Validation, WebMVC, PostgreSQL)는 반영 완료되어 있습니다. 1단계 영상 생성 및 파일 연동을 진행할 때 아래 항목을 단계적으로 추가해 주세요.

```groovy
dependencies {
    // 1. 외부 AI REST 호출 (Kling API / fal.ai / Claude·GPT / Google Cloud TTS)
    //    → Spring Boot 4 기본 RestClient / WebClient 사용 가능 (별도 SDK 없이 REST 호출 가능)

    // 2. Swagger / OpenAPI 자동 문서화 (/v3/api-docs 노출, 선택)
    implementation 'org.springdoc:springdoc-openapi-starter-webmvc-ui:3.0.0'

    // 3. 파일 스토리지 (초기 로컬 파일시스템 저장 가능, 외부 스토리지 전환 시 S3 호환 SDK 추가)
    implementation 'software.amazon.awssdk:s3:2.31.0'

    // 4. 참고 문서 텍스트 추출 (PDF / DOCX — 2단계 고도화 시)
    implementation 'org.apache.pdfbox:pdfbox:3.0.4'
    implementation 'org.apache.poi:poi-ooxml:5.4.0'
}
```

- **환경변수 (`.env` 자동 로드 적용 완료)**: `DB_URL`, `DB_USERNAME`, `DB_PASSWORD`, `JWT_SECRET`, `APP_AI_MODE`(`stub`/`live`), `APP_LLM_MODE`(비우면 `APP_AI_MODE` 추종 · `live` 지정 시 Kling과 독립적으로 프롬프트 LLM만 실연동), `APP_LLM_PROVIDER`(`ollama` 기본 · `$0`), `APP_LLM_BASE_URL`(`http://127.0.0.1:11434/v1`), `APP_LLM_MODEL`(`exaone3.5:7.8b` 기본 · 대안 `qwen2.5:7b`), `APP_LLM_API_KEY`(외부 OpenAI 호환 선택), `KLING_API_KEY`(Kling 4.0 / 4.0 Flash 공식 Bearer 키 필수), `KLING_BASE_URL`(`https://api-singapore.klingai.com`), `KLING_MODEL`(`kling-4.0` 기본 · 저비용 QA `kling-4.0-flash`), `APP_RATE_LIMIT_*_PER_MIN` *(Google TTS·Gemini 키 영구 제거)*
- **서버 컨테이너/호스트 필수 바이너리**: `ffmpeg`, `ffprobe`, 한글 폰트(`Pretendard` 또는 `Noto Sans CJK KR` — 자막·AI 워터마크 합성용)

### 1.2 필수 공통 규약 (프론트엔드 `src/lib/api/client.ts` 기준)

| 항목 | 규약 | 비고 |
| --- | --- | --- |
| **Base Path** | `/api/v1` (로컬 기본 포트 `8080`) | 프론트 환경변수 `NEXT_PUBLIC_API_BASE_URL`로 주입 |
| **JSON 네이밍** | **camelCase** (`desiredPublishDate`, `totalCostUsd`) | Jackson 기본 설정 그대로 사용 (프론트 `src/types/domain.ts`, `src/lib/api/types.ts`와 1:1 일치) |
| **목록 응답 호환** | `T[]` 또는 Spring Data `Page<T>` (`{ content: T[] }`) 또는 `{ items: T[] }` | 프론트 `unwrapListResponse`가 3가지 포맷을 모두 자동 언래핑 |
| **날짜/시각 포맷** | ISO-8601 KST 또는 `YYYY-MM-DD` / `YYYY-MM-DD HH:mm` | `Asia/Seoul` 기준 |
| **CORS 허용 Origin** | `http://localhost:3000`, `http://127.0.0.1:3000`, `https://admission-shorts-studio.vercel.app` + `APP_CORS_ALLOWED_ORIGINS` | **`allowCredentials(true)` 필수**, 허용 메서드 `GET,POST,PUT,PATCH,DELETE,OPTIONS`, 허용 헤더 `Authorization,Content-Type,Accept,X-Requested-With,Idempotency-Key,Range`, 노출 헤더 `Accept-Ranges,Content-Range,Content-Length,Content-Disposition` |
| **세션 만료 · 계정 강제** | 미인증/만료/비활성화 시 **`401`/`403`**, 임시 비밀번호 미변경 시 **`403 PASSWORD_CHANGE_REQUIRED`**, 5회 실패 잠금 **`423 ACCOUNT_LOCKED`** | `AccountEnforcementFilter`가 매 요청마다 DB 실시간 상태·역할·`mustChangePassword`를 검증 |
| **파일 업로드 한도** | Multipart 파일당 `20MB` · 요청당 `25MB` 초과 시 **`413 FILE_TOO_LARGE`** JSON 반환 | 문서(15MB)·사진(10MB) 업로드 수용 및 HTML 에러 페이지 방지 |
| **에러 응답 형식** | `{ "code": "BUDGET_EXCEEDED", "message": "요청당 비용 상한을 초과했습니다." }` | `ErrorResponseDto` (`code`, `message`, `fieldErrors`) 자동 파싱 |

### 1.3 인증 · 보안 요구사항 (Spring Security — 구현 완료)
- **비밀번호 저장**: `BCryptPasswordEncoder` 해시 저장
- **로그인 실패 잠금**: 비밀번호 5회 연속 실패 시 계정 `status = LOCKED` 전환(`423 ACCOUNT_LOCKED`), 관리자가 잠금 해제(`/admin/users/{id}/unlock`)
- **최초 로그인 / 초기화 비밀번호 강제 변경**: 신규 등록 또는 비밀번호 초기화 시 `mustChangePassword = true` → 로그인 후 변경 모달 강제 노출 → `POST /api/v1/auth/change-password`
- **인증 방식**: `Authorization: Bearer <accessToken>` JWT 인증 구현 완료 (`remember=true` 7일 / `false` 12시간, 공개 경로는 만료 토큰 무시)

---

## 2. 반드시 일치해야 하는 공통 Enum 코드값

프론트엔드 [`src/types/domain.ts`](../src/types/domain.ts)와 문자열이 정확히 같아야 합니다.

- **`UserRole`**: `REQUESTER` (요청자) | `REVIEWER` (검수자) | `ADMIN` (관리자)
- **`UserStatus`**: `ACTIVE` | `INACTIVE` | `LOCKED`
- **`RequestStatus` (11종)**:
  - `DRAFT` (임시저장)
  - `PROPOSAL_READY` (시안 선택 대기)
  - `QUEUED` (제작 대기열)
  - `GENERATING` (만드는 중)
  - `REVIEW_PENDING` (검수 대기)
  - `REJECTED` (수정 요청됨)
  - `FAILED` (생성 실패)
  - `PUBLISH_PENDING` (배포 대기)
  - `PUBLISH_SCHEDULED` (배포 예약)
  - `PUBLISHED` (배포 완료)
  - `CANCELED` (취소)
- **`PipelineStep` (5단계)**: `SCRIPT` | `TTS` | `CLIPS` | `SUBTITLE` | `COMPOSE`
- **`StepStatus`**: `PENDING` | `RUNNING` | `DONE` | `FAILED`
- **`ScriptMode`**: `AI` | `MANUAL`
- **`VideoDurationSec`**: `15` | `20` | `30`
- **`VideoResolution`**: `"720p"` (기본 권장) | `"1080p"` (고화질)
- **`AspectRatioCode`**: `"16:9"` (기본 가로형) | `"9:16"` (숏폼 세로형)
- **`BgmPresetCode`**: `"campus_bright"` | `"acoustic_calm"` | `"trendy_beat"` | `"none"`
- **`SubtitleStyleCode`**: `"clean_white"` | `"highlight_yellow"` | `"navy_bar"`
- **`RejectReasonCode`**: `SCRIPT_ERROR` | `VOICE_UNNATURAL` | `SUBTITLE_SYNC` | `VIDEO_QUALITY` | `OTHER`

---

## 3. 화면별 필수 REST API 명세 (`/api/v1`)

### 3.1 인증 · 사용자 (S01 · 공통 헤더) — ✅ 구현 완료
| Method | Endpoint | 권한 | 설명 / 핵심 Payload |
| --- | --- | --- | --- |
| `POST` | `/auth/login` | 공개 | Req: `{ email, password, remember }` → Res: `{ user: UserSummary, accessToken }` |
| `POST` | `/auth/logout` | 공개/로그인 | `204` (프론트 토큰 삭제) |
| `GET` | `/auth/me` | 로그인 | 현재 로그인 사용자 `UserSummary` 반환 |
| `POST` | `/auth/change-password` | 로그인 | Req: `{ currentPassword, newPassword }` → `204`, `mustChangePassword=false` |
| `POST` | `/auth/password-reset-request` | 공개 | Req: `{ email }` → `204`, 관리자에게 초기화 알림 생성 |

### 3.2 홈 대시보드 · 알림 (S02)
| Method | Endpoint | 권한 | 설명 |
| --- | --- | --- | --- |
| `GET` | `/dashboard/summary` | 로그인 | 상태별 건수(`generating`, `reviewPending`, `publishPending`, `published`, `failed`), 월간 누적 비용(`monthlySpentUsd`, `monthlyBudgetUsd`), 최근 영상 목록 |
| `GET` | `/notifications` | 로그인 | 역할·본인 기준으로 스코핑된 알림 목록 |
| `PATCH` | `/notifications/{id}/read` | 로그인 | 단건 읽음 처리 |
| `POST` | `/notifications/read-all` | 로그인 | 전체 읽음 처리 |

### 3.3 새 영상 만들기 · 3단계 스마트 제작 (S03) — 🔥 1단계 핵심 연동
| Method | Endpoint | 권한 | 설명 / 핵심 Payload |
| --- | --- | --- | --- |
| `POST` | `/requests` | REQUESTER, ADMIN | 요청 생성(`DRAFT` / `PROPOSAL_READY` / `QUEUED`). `title`, `dept`, `purpose`, `durationSec(15\|20\|30)`, `resolution("720p"\|"1080p")`, `aspectRatio("16:9"\|"9:16")`, `bgmPreset`, `scriptMode`, `scriptText`(직접 입력 시 공백 제외 `15s≤72자`, `20s≤96자`, `30s≤144자`), `ttsVoice`, `subtitleStyle`, `showAiWatermark`, `desiredPublishDate`, `clarifyAnswers?`, `selectedFacts?` |
| `PUT` | `/requests/{id}` | 본인(DRAFT/PROPOSAL_READY/REJECTED), ADMIN | 요청 수정 및 반려 건 재제출 (`clarifyAnswers?`/`selectedFacts?` 생략 시 기존 값 유지, `proposals` 영문 프롬프트 서버측 화면비율·교복/문자 금지 안전 정규화) |
| `POST` | `/requests/{id}/duplicate` | REQUESTER, ADMIN | 기존 요청을 복제해 새 `DRAFT` 생성 후 반환 |
| `POST` | `/requests/{id}/documents` | 본인, ADMIN | `multipart/form-data` (필드명 **`file`**, `PDF/DOCX/HWP/HWPX/TXT`, ≤15MB) → `{ id, name, sizeLabel, facts: string[] }` |
| `DELETE` | `/requests/{id}/documents/{docId}` | 본인, ADMIN | 첨부 문서 삭제 (`204`) |
| `POST` | `/uploads/presign` | `createRequest` 권한 (기본 REQUESTER, ADMIN) | Req: `{ fileName, contentType, sizeBytes, portraitConsentConfirmed: true }` → Res: `{ uploadUrl, publicUrl, fileKey?, headers? }` (초상권 동의 미확인 시 `400 PORTRAIT_CONSENT_REQUIRED`, 동의 시 감사 로그 기록, 카테고리 `photos` 한정 서명 URL 발급, `*-raw.mp4` 외부 접근 404 차단) |
| `POST` | `/requests/{id}/clarify` | 본인, ADMIN | **10항목 다중 턴 프롬프트 코치(`v2.13`)** — Req: `{ title, dept, purpose, durationSec, documentIds, draftPrompt?, aspectRatio?, resolution?, bgmPreset?, subtitleStyle?, photoCount?, autoFillRemaining?, currentSlots?, conversation? }` → Res: `{ extractedSummary?, extractedFacts?, turn, maxTurns, completionScore, readyForGeneration, assistantMessage, slots[10], refinedPromptPreview, questions[0..2] }` |
| `POST` | `/requests/{id}/proposals` | 본인, ADMIN | 로컬 GPU LLM(`Ollama`) / OpenAI 호환 호출. Req: `{ title, dept, purpose, durationSec, resolution?, aspectRatio?, bgmPreset?, scriptMode, scriptText, selectedFacts, clarifyAnswers }` → Res: `{ status: "PROPOSAL_READY", proposals: ProposalVariant[3], generationCostUsd }` (`scenes`에 한글 `narrationKo` + 영문 `visualPromptEn` 포함, `ollama` 기본 `generationCostUsd = 0.00`) |
| `PATCH` | `/requests/{id}/proposals/{proposalId}` | 본인, ADMIN | Req: `{ scenes: [{ sceneNo, narrationKo, visualPromptEn?, photoId }] }` — 장면별 한글 대본·영문 프롬프트 수정 및 참조 사진(`photoId`) 매핑 |
| `POST` | `/requests/{id}/proposals/{proposalId}/select` | 본인, ADMIN | Req(선택): `{ resolution?, aspectRatio?, bgmPreset? }` → 최종 시안 확정, `ContentRequestItem` 반환 (`status = QUEUED`, 비동기 `Kling` 파이프라인 잡 등록) |

### 3.4 제작 현황 · 자동 생성 규칙 (S04)
| Method | Endpoint | 권한 | 설명 |
| --- | --- | --- | --- |
| `GET` | `/requests` | 로그인 | 쿼리: `q`, `dept`, `status`, `sort(latest\|date\|cost)`, `page`, `size(10\|20\|50)` (`REQUESTER`는 본인 요청만 반환) |
| `GET` | `/requests/{id}` | 본인 / REVIEWER / ADMIN | 요청 단건 상세 (단계·버전·자막·검수이력 포함, **REQUESTER 타인 요청 403 차단 필수**) |
| `DELETE` | `/requests/bulk` | 본인(삭제가능상태), ADMIN | Req: `{ ids: number[] }` — `GENERATING`, `PUBLISH_SCHEDULED`, `PUBLISHED`는 삭제 차단 |
| `POST` | `/requests/{id}/cancel` | 본인, ADMIN | `QUEUED` 상태 요청 취소 → `CANCELED` |
| `GET` / `POST` / `PUT` / `DELETE` | `/triggers`, `/triggers/{id}` | ADMIN | *(2단계 확장)* 입시일정 기준 `D-n` 자동 생성 규칙 CRUD |
| `PATCH` | `/triggers/{id}/toggle` | ADMIN | *(2단계 확장)* Req: `{ active: boolean }` → 자동 생성 규칙 ON/OFF 토글 |

### 3.5 진행 현황 · 파이프라인 추적 (S05) — 🔥 1단계 핵심 연동
| Method | Endpoint | 권한 | 설명 |
| --- | --- | --- | --- |
| `GET` | `/requests/{id}/progress` | 본인 / REVIEWER / ADMIN | 5초 폴링 대상. `status`, `totalCostUsd`, `steps[5]`(`step`, `status`, `attempts`, `costUsd`, `durationSec`, `log`, `previewText`, `error`, `audioPreviewUrl?`) |
| `POST` | `/requests/{id}/retry` | `retryFailed` 권한 (기본 ADMIN) | `FAILED` 단계(또는 실패한 특정 컷 작업)만 수동 재시도 (`costLimitUsd` 초과 시 400 차단, 기완료 컷 무과금 재사용) |

### 3.6 결과 영상 확인 · 검수 · 부분 재생성 (S06)
| Method | Endpoint | 권한 | 설명 |
| --- | --- | --- | --- |
| `GET` | `/requests/{id}/versions/{version}/download` | `downloadMp4` 권한 (기본 ADMIN, S08 체크박스 인가 가능) | *(보안 통제)* Res: `{ downloadUrl: string, filename?: string }` — 최종 MP4 다운로드 서명 URL 반환 + `"MP4 파일 다운로드"` 감사 로그 기록 (`PUBLISHED` 건은 `downloadMp4` 인가 로그인 사용자 허용) |
| `PATCH` | `/requests/{id}/versions/{version}/subtitles` | `reviewVideo` 권한 + 열람 가능 대상 (기본 REVIEWER, ADMIN) | 자막 오타 수정 후 `$0` FFmpeg 경량 재합성 (`cues: SubtitleCue[]`, 클린 마스터 `-raw.mp4` 기반 · 요청별 락/CAS `409 SUBTITLE_CONFLICT` · FFmpeg 실패 시 `502` 반환) |
| `POST` | `/requests/{id}/review` | `reviewVideo` 권한 + 열람 가능 대상 (기본 REVIEWER, ADMIN) | Req: `{ decision: "APPROVED" \| "REJECTED", reasonCode?, comment? }` → 승인 시 `PUBLISH_PENDING`, 반려 시 `REJECTED` (비관리자 본인 요청 자가 승인 `403 SELF_APPROVAL_FORBIDDEN` 차단) |
| `POST` | `/requests/{id}/regenerate` | `reviewVideo` 권한 + 열람 가능 대상 (기본 REVIEWER, ADMIN) | Req: `{ target: "SCRIPT" \| "TTS" \| "CLIPS" \| "SUBTITLE", comment?, sceneNos?: number[], resolution?: "720p" \| "1080p", cutPrompts?: Record<number, string> }` → `sceneNos` 지정 시 해당 5초 컷만 재호출하고 정상 컷 재사용 (`cutPrompts`로 컷별 수정 프롬프트 전달) |

### 3.7 배포 관리 · 공개 뷰어 (S07) — ✅ 구현 완료
| Method | Endpoint | 권한 | 설명 |
| --- | --- | --- | --- |
| `GET` | `/publications` | ADMIN | 배포 이력 (`q`, `page`, `size`) |
| `POST` | `/publications` | ADMIN | Req: `{ requestId, mode: "IMMEDIATE" \| "SCHEDULED", scheduledAt? }` → 즉시 시 `PUBLISHED` + 게시용 `externalUrl` 발급, 예약 시 `PUBLISH_SCHEDULED` |
| `POST` | `/publications/{id}/cancel` | ADMIN | 예약 배포 취소 → 요청 상태를 `PUBLISH_PENDING`으로 복귀 |
| `POST` | `/publications/{id}/unpublish` | ADMIN | *(v2.15.2 신규)* 배포 완료(`PUBLISHED`) 영상 게시 내리기 → `publications.status = CANCELED` + 요청 상태 `PUBLISH_PENDING` 복귀 · 공개 뷰어 즉시 `404` 차단 |
| `GET` | `/public/publications/{requestId}` | **공개 (비인증)** | `PUBLISHED` 상태인 배포 영상만 안전 조회 (`/shorts/[id]` 공개 뷰어용 · 이메일/비용/프롬프트 미포함 · 미배포/게시철회 건 404 은닉) |

### 3.8 시스템 설정 · 런타임 진단 (S08) — ✅ 전 기능 구현 완료
| Method | Endpoint | 권한 | 설명 |
| --- | --- | --- | --- |
| `GET` / `POST` / `PATCH` | `/admin/users`, `/admin/users/{id}` | ADMIN | ✅ 구현 완료 — 사용자 목록·등록(`@cnsu.ac.kr` 검증)·정보 수정 (본인 역할 변경 및 마지막 활성 `ADMIN` 강등 400/409 차단) |
| `PATCH` | `/admin/users/{id}/status` | ADMIN | ✅ 구현 완료 — 계정 활성/비활성 전환 (본인 및 마지막 활성 `ADMIN` 비활성화 차단 + 기존 JWT 즉시 폐기) |
| `POST` | `/admin/users/{id}/unlock` | ADMIN | ✅ 구현 완료 — 5회 실패 잠금 해제 |
| `POST` | `/admin/users/{id}/reset-password` | ADMIN | ✅ 구현 완료 — 1회용 임시 비밀번호 발급 (`mustChangePassword=true`, 본인 계정 초기화 `400 CANNOT_RESET_OWN_PASSWORD` 차단) |
| `GET` | `/admin/schedules`, `/admin/policy` | 로그인 전체 (`authenticated`) | ✅ 구현 완료 — 스튜디오·규칙 화면에서 입시 일정 및 AI 워터마크·비용 정책 조회 |
| `POST` / `PUT` / `DELETE` | `/admin/schedules`, `/admin/schedules/{id}` | ADMIN | ✅ 구현 완료 — 입시 일정 마스터 CUD (연결된 자동 규칙 존재 시 삭제 차단) |
| `PUT` | `/admin/policy` | ADMIN | ✅ 구현 완료 — `costLimitUsd`, `monthlyBudgetUsd`, `aiWatermarkEnabled`, `enforceAiWatermark`, `aiWatermarkText`, **`rolePermissions` (`v2.14` 체크박스 권한 · `ADMIN` 고정 및 비관리자 권한상승 자동 차단)** 수정 |
| `GET` | `/admin/audit-logs` | ADMIN | ✅ 구현 완료 — 감사 로그 조회 (`q`, `page`, `size`) |
| `GET` | `/admin/system-status` | ADMIN | ✅ 구현 완료 — AI 모드(`aiMode`)·LLM 독립 모드(`providers.llmMode`)·API 키/Ollama 연결 여부(값 미노출)·FFmpeg/폰트/BGM 상태·스토리지 여유 공간·스케줄러 큐 실시간 진단 |
| `GET` | `/admin/system-status/kling-quota` | ADMIN | ✅ 구현 완료 — Kling 리소스 패키지 남은 유닛(`GET /account/costs`, 5분 캐시, `refresh=true` 즉시 조회, 최대 12시간 반영 지연 안내) |

---

## 4. `Kling 4.0 / 4.0 Flash` 네이티브 음성 · 로컬 GPU `Ollama` 파이프라인 구현 가이드 (12/12 실API 확정 기준)

### 4.1 12/12 확정 아키텍처 요약 (`v2.15`)
12/12 손우용 교수님 결제 완료(팀원 3인 각자 **`Trial-Video-Flagship-637Units-5Con-1Months`** · `Kling 4.0` / `Kling 4.0 Flash` 전용, 유효기간 `2026-12-11 ~ 2027-01-10`) 및 공식 API 문서 검증을 반영해 **Kling 4.0 글로벌 경로 기반 API(`https://api-singapore.klingai.com`, Bearer `KLING_API_KEY`)** 와 **로컬 GPU LLM(`Ollama` · `exaone3.5:7.8b`, `$0` 무료)** 파이프라인을 확정했다.

| 구간 | 확정 모델 / 도구 | 비고 |
| --- | --- | --- |
| **프롬프트 코치 · 대본 · 장면 분할 (`SCRIPT`)** | **로컬 GPU LLM (`Ollama` · `exaone3.5:7.8b` 기본 / `qwen2.5:7b` 대안, `$0`)** | OpenAI 호환 `/chat/completions` 표준 · RTX 4070(8GB) 1:1 벤치마크 우승 · `APP_LLM_MODE=live` 단독 실행 지원 · 한글 대본(`narrationKo`) + 영문 Kling 프롬프트(`visualPromptEn`) 분리 |
| **한국어 음성 · 립싱크 설정 (`TTS` 단계명 DB 유지)** | **`KlingNativeAudioAdapter` (`$0.00`)** | Google TTS 영구 제거 · 선택 음성 톤을 Kling 4.0 네이티브 한국어 음성 지시문으로 직결 |
| **영상 생성 · 네이티브 음성 · 립싱크 (`CLIPS`)** | **`Kling 4.0` (`1.0`/`1.5 Units/초`) & `Kling 4.0 Flash` (`0.6 Units/초`, 720p)** | `https://api-singapore.klingai.com` · 텍스트 전용 `POST /text-to-video/{model}`, 참조 사진 포함 `POST /omni-video/{model}`(`refer_image` + `aspect_ratio` + `audio="native"`), 조회 `GET /tasks?task_ids={id}` (`data[0].outputs[].url` + `billing[]` 실과금 반영) |
| **자막 · 최종 합성 (`SUBTITLE` · `COMPOSE`)** | `FFmpeg` + DB `cues_json` + 로컬 파일시스템(`/uploads`) | 클립 연결(`xfade`), 통 BGM 덕킹, 한글 자막 3종, 2026 AI 기본법 워터마크, `-movflags +faststart`, **HMAC-SHA256 만료 서명 URL** 보호 |

### 4.2 백엔드 구현 시 5가지 핵심 주의사항 (Java / Spring Boot)
1. **비동기 작업 ID 영속화 + 백그라운드 폴링 필수**
   - 영상 생성·립싱크 API는 수십 초~수 분이 걸리므로 HTTP 요청 스레드 안에서 `Thread.sleep()`으로 대기하지 않는다.
   - 호출 직후 반환받은 외부 작업 ID(`task_id` / `request_id`)를 PostgreSQL **`job_cut_tasks.interaction_id`** 컬럼에 즉시 `COMMIT`하고, 별도 `@Scheduled(fixedDelay = 5000)` 워커가 상태를 조회해 완료된 MP4를 저장소로 이관한다.
2. **한국어 기획 → 영문 영상 프롬프트 분리 + 오출력 방지 접미사 자동 부착**
   - 12/3 테스트에서 확인된 **대학생 교복 오출력 및 화면 속 글자 깨짐**을 방지하기 위해 모든 `visualPromptEn` 끝에 아래 공통 지시를 강제 부착한다:
     ```text
     Korean university campus, college students in casual clothes, no school uniforms, natural cinematic color grading, realistic live-action, soft ambient sound only, no music, no text on screen, no logos, no captions, no watermark.
     ```
3. **캠퍼스 참조 사진(Image-to-Video) 및 립싱크 연계**
   - 첨부된 실제 충남도립대 캠퍼스 사진(`photoId` → 저장소 이미지 URI/바이트)을 I2V 입력으로 전달해 학교 외관 일관성을 확보한다.
   - 인물 발화 장면은 `STEP 2 (TTS)` 음성과 연계해 `Kling` 립싱크 기능을 적용한다.
4. **파일 저장 규칙 통일 (12/9 회의 확정 예정)**
   - 영상·썸네일·사진 원본은 DB(`BYTEA`)에 넣지 않고 지정된 파일시스템 디렉터리 또는 S3 호환 스토리지에 저장하며, DB에는 `storage_key`와 URL만 보관한다.
5. **FFmpeg 최종 합성 (`STEP 5: COMPOSE`)**
   - 개별 클립 연결 + 요청의 `bgmPreset` 통 BGM 믹싱(내레이션 구간 볼륨 덕킹) + 한글 자막(`clean_white` / `highlight_yellow` / `navy_bar`) + 우측 상단 AI 기본법 워터마크(`aiWatermarkText`)를 입혀 최종 MP4를 저장한다.

---

## 5. 단계별 협업 구현 순서 (12/3~12/4 회의 합의 반영)

| 단계 | 백엔드 구현 목표 | 프론트엔드 연동 확인 |
| --- | --- | --- |
| **1단계 (핵심 MVP — 최우선)** | ✅ Flyway 17테이블 + Security/JWT + `/auth/*` + `/admin/users/*` *(완료)*<br>🔥 `/requests` 생성/조회 + 파일 저장소 + `Kling` 비동기 생성·립싱크 워커 + `/requests/{id}/progress` + 최종 MP4 재생/다운로드 | **프론트 → 백엔드 → AI(`Kling`) → 완성 영상 재생** 핵심 E2E 1차 완성 |
| **2단계 (반복 수정 · 검수 고도화)** | `/requests/{id}/clarify` · `/proposals` 3안 기획 + `/regenerate` 반복 수정/부분 재생성 + 자막 교정(`subtitles`) + 검수 승인/반려(`/review`) | 교수님 지시 **텍스트 기반 반복 수정 시나리오** + 검수실 `v1↔v2` 비교 연동 |
| **3단계 (배포 · 운영 완성)** | `/dashboard/summary` + `/notifications` + `/publications` + `/triggers` + `/admin/schedules` · `/policy` · `/audit-logs` 조회 | 대시보드 통계, 홈페이지 배포, 예산 경고, 감사 로그 등 포털 전 기능 완성 |

> **프론트엔드 실서버 연동 방법 (Fail-Closed 기본값 적용)**  
> 프론트엔드 저장소의 [`src/lib/api/`](../src/lib/api/) 모듈(`client.ts`, `types.ts`, `auth.ts`, `requests.ts`, `publications.ts`, `admin.ts`)에 위 모든 엔드포인트 호출 코드가 이미 구현되어 있습니다.  
> - **기본값 (`NEXT_PUBLIC_USE_MOCK=false` 또는 미설정)**: 실제 Spring Boot 백엔드(`NEXT_PUBLIC_API_BASE_URL`, 기본 `http://localhost:8080/api/v1`)와 즉시 통신합니다.  
> - **로컬 단독 미리보기 모드**: `NEXT_PUBLIC_USE_MOCK=true`를 명시적으로 설정한 경우에만 브라우저 목업 스토어로 동작합니다.
