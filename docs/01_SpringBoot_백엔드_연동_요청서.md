# 충남도립대학교 입시 홍보영상 포털 — Spring Boot 백엔드 연동 요청서

- **최종 개정일**: 2026-12-03 (`Gemini Omni 1.2 Flash` 5초×N컷 병렬 파이프라인 반영)
- **프론트엔드 저장소**: `https://github.com/tjgksmf1012/admission-shorts-studio` (Next.js 16 · Vercel 배포 `https://admission-shorts-studio.vercel.app`)
- **백엔드 대상 저장소**: `https://github.com/Junyeong0721/AI-video-production-backend` (`kr.cnsu.shortsapi`)
- **바로 복붙·참조 가능한 연계 문서**:
  - **PostgreSQL Flyway DDL**: [`docs/sql/V1__init.sql`](./sql/V1__init.sql) (`src/main/resources/db/migration/V1__init.sql`에 반영 완료)
  - **Java 21 Enum · Record DTO 전체 명세**: [`docs/02_PostgreSQL_Flyway_DDL_및_SpringBoot_DTO_가이드.md`](./02_PostgreSQL_Flyway_DDL_및_SpringBoot_DTO_가이드.md)
  - **AI 영상생성 모델 비교 · 파이프라인 가이드**: [`docs/03_AI_영상생성_모델비교_및_파이프라인_가이드.md`](./03_AI_영상생성_모델비교_및_파이프라인_가이드.md)
- **백엔드 현재 세팅 확인 결과 (`AI-video-production-backend` `main` 기준)**:
  - Spring Boot `4.2.0` / Java `21` / Gradle (`rootProject.name = 'shortsapi'`)
  - 반영 완료된 기본 골격: `webmvc`, `data-jpa`, `flyway` + `flyway-database-postgresql`, `postgresql`, `security`, `validation`, `lombok`, `devtools`, **`com.google.genai:google-genai:2.6.0`**
  - 선반영 완료된 코드·CI: Flyway `V1__init.sql`(17개 테이블 + 초기 정책/일정 시드), 공통 Enum 19종, Java 21 Record DTO 46종, `SecurityConfig`·`CorsProperties`, `GET /api/v1/health`, `.env.example`, GitHub Actions `Backend CI`(PostgreSQL 16 실 DB Flyway 검증 통과)

> **결론 요약**: 프론트엔드(Next.js)는 표준 HTTP REST JSON(`/api/v1/**`)으로만 통신하며, **Google 공식 Java SDK(`com.google.genai:google-genai:2.6.0`) 기반 `Gemini 3.5 Flash-Lite`(기획·컷 분할) + `Gemini Omni 1.2 Flash`(5초 단위 병렬 영상 생성)** 아키텍처에 맞춰 모든 요청·응답 DTO가 준비되어 있습니다. 아래 공통 규약과 엔드포인트 명세만 맞춰주시면 프론트엔드에서 하드코딩 0건으로 즉시 실서버 연동됩니다.

---

## 1. 백엔드 세팅 시 먼저 추가/확인 부탁드리는 항목

### 1.1 `build.gradle` 추가 권장 의존성 및 런타임 도구
현재 기본 스타터(JPA, Flyway, Security, Validation, WebMVC, PostgreSQL)와 `google-genai:2.6.0`은 반영 완료되어 있습니다. 아래 나머지 항목(Swagger, JWT, S3, PDF/DOCX 파싱)을 구현 단계에 맞춰 추가해 주세요.

```groovy
dependencies {
    // 1. Google Gen AI 공식 Java SDK (Gemini 3.5 Flash-Lite + Gemini Omni 1.2 Flash 통합)
    implementation 'com.google.genai:google-genai:2.6.0'

    // 2. Swagger / OpenAPI 자동 문서화 (/v3/api-docs 노출)
    implementation 'org.springdoc:springdoc-openapi-starter-webmvc-ui:3.0.0'

    // 3. JWT 인증 (HttpOnly 쿠키 또는 Authorization: Bearer 발급용)
    implementation 'io.jsonwebtoken:jjwt-api:0.12.6'
    runtimeOnly 'io.jsonwebtoken:jjwt-impl:0.12.6'
    runtimeOnly 'io.jsonwebtoken:jjwt-jackson:0.12.6'

    // 4. S3 호환 오브젝트 스토리지 (MinIO / AWS S3 / Cloudflare R2 — 사진·문서·최종 MP4)
    implementation 'software.amazon.awssdk:s3:2.31.0'

    // 5. 참고 문서 텍스트 추출 (PDF / DOCX)
    implementation 'org.apache.pdfbox:pdfbox:3.0.4'
    implementation 'org.apache.poi:poi-ooxml:5.4.0'
}
```

- **환경변수**: `GEMINI_API_KEY` (Google Gen AI SDK가 자동 인식하거나 `Client.builder().apiKey(...)`로 주입)
- **서버 컨테이너/호스트 필수 바이너리**: `ffmpeg`, `ffprobe`, 한글 폰트(`Pretendard` 또는 `Noto Sans CJK KR` — 자막·AI 워터마크 합성용)

### 1.2 필수 공통 규약 (프론트엔드 `src/lib/api/client.ts` 기준)

| 항목 | 규약 | 비고 |
| --- | --- | --- |
| **Base Path** | `/api/v1` (로컬 기본 포트 `8080`) | 프론트 환경변수 `NEXT_PUBLIC_API_BASE_URL`로 주입 |
| **JSON 네이밍** | **camelCase** (`desiredPublishDate`, `totalCostUsd`) | Jackson 기본 설정 그대로 사용 (프론트 `src/types/domain.ts`, `src/lib/api/types.ts`와 1:1 일치) |
| **목록 응답 호환** | `T[]` 또는 Spring Data `Page<T>` (`{ content: T[] }`) 또는 `{ items: T[] }` | 프론트 `unwrapListResponse`가 3가지 포맷을 모두 자동 언래핑 |
| **날짜/시각 포맷** | ISO-8601 KST 또는 `YYYY-MM-DD` / `YYYY-MM-DD HH:mm` | `Asia/Seoul` 기준 |
| **CORS 허용 Origin** | `http://localhost:3000`, `https://admission-shorts-studio.vercel.app`, `https://*.vercel.app` | **`allowCredentials(true)` 필수**, 허용 메서드 `GET,POST,PUT,PATCH,DELETE,OPTIONS`, 헤더 `Authorization,Content-Type` |
| **세션 만료 응답** | 미인증 / 토큰 만료 시 **HTTP `401 Unauthorized`** 반환 | 프론트 `apiFetch`가 401 수신 시 자동으로 재로그인 모달 표시 (잠긴 계정은 `423` 또는 `code: "ACCOUNT_LOCKED"`) |
| **에러 응답 형식** | `{ "code": "BUDGET_EXCEEDED", "message": "요청당 비용 상한을 초과했습니다." }` | Spring `ProblemDetail` (`detail`/`title`) 또는 `{ code, message, fieldErrors }` 모두 자동 파싱 |

### 1.3 인증 · 보안 요구사항 (Spring Security)
- **비밀번호 저장**: `BCryptPasswordEncoder` 해시 저장
- **로그인 실패 잠금**: 비밀번호 5회 연속 실패 시 계정 `status = LOCKED` 전환, 관리자가 잠금 해제(`/admin/users/{id}/unlock`)
- **최초 로그인 / 초기화 비밀번호 강제 변경**:
  - 신규 사용자 등록 또는 관리자의 비밀번호 초기화 시 `mustChangePassword = true` 설정
  - 프론트엔드는 `mustChangePassword: true`를 받으면 비밀번호 변경 모달을 강제로 띄워 `POST /api/v1/auth/change-password`를 호출합니다.
- **크로스 도메인 쿠키 주의 (Vercel ↔ Spring Boot 배포 시)**:
  - HttpOnly 쿠키 인증을 쓰실 경우 운영 환경에서 `Set-Cookie: SameSite=None; Secure; HttpOnly; Path=/` 설정이 필요합니다(HTTPS 필수).
  - 초기 연동 시 `Authorization: Bearer <accessToken>` 헤더 방식도 프론트 `apiFetch`가 기본 지원합니다.

---

## 2. 반드시 일치해야 하는 공통 Enum 코드값

프론트엔드 [`src/types/domain.ts`](https://github.com/tjgksmf1012/admission-shorts-studio/blob/main/src/types/domain.ts)와 문자열이 정확히 같아야 합니다.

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
- **`VideoDurationSec`**: `15` (5초×3컷) | `20` (5초×4컷) | `30` (5초×6컷)
- **`VideoResolution`**: `"720p"` (기본 권장, `$0.070/초`) | `"1080p"` (고화질 업스케일, `$0.104/초`)
- **`AspectRatioCode`**: `"16:9"` (기본 가로형) | `"9:16"` (숏폼 세로형)
- **`BgmPresetCode`**: `"campus_bright"` | `"acoustic_calm"` | `"trendy_beat"` | `"none"`
- **`SubtitleStyleCode`**: `"clean_white"` | `"highlight_yellow"` | `"navy_bar"`
- **`RejectReasonCode`**: `SCRIPT_ERROR` | `VOICE_UNNATURAL` | `SUBTITLE_SYNC` | `VIDEO_QUALITY` | `OTHER`

---

## 3. 화면별 필수 REST API 명세 (`/api/v1`)

### 3.1 인증 · 사용자 (S01 · 공통 헤더)
| Method | Endpoint | 권한 | 설명 / 핵심 Payload |
| --- | --- | --- | --- |
| `POST` | `/auth/login` | 공개 | Req: `{ email, password, remember }` → Res: `{ user: UserSummary, accessToken? }` |
| `POST` | `/auth/logout` | 로그인 | 쿠키 삭제 / 리프레시 토큰 무효화 (`204`) |
| `GET` | `/auth/me` | 로그인 | 현재 로그인 사용자 `UserSummary` 반환 |
| `POST` | `/auth/change-password` | 로그인 | Req: `{ currentPassword, newPassword }` → 성공 시 `mustChangePassword=false` |
| `POST` | `/auth/password-reset-request` | 공개 | Req: `{ email }` → 관리자에게 초기화 알림 생성 |

### 3.2 홈 대시보드 · 알림 (S02)
| Method | Endpoint | 권한 | 설명 |
| --- | --- | --- | --- |
| `GET` | `/dashboard/summary` | 로그인 | 상태별 건수(`generating`, `reviewPending`, `publishPending`, `published`, `failed`), 월간 누적 비용(`monthlySpentUsd`, `monthlyBudgetUsd`), 최근 영상 목록 |
| `GET` | `/notifications` | 로그인 | 역할·본인 기준으로 스코핑된 알림 목록 |
| `PATCH` | `/notifications/{id}/read` | 로그인 | 단건 읽음 처리 |
| `POST` | `/notifications/read-all` | 로그인 | 전체 읽음 처리 |

### 3.3 새 영상 만들기 · 3단계 스마트 제작 (S03)
| Method | Endpoint | 권한 | 설명 / 핵심 Payload |
| --- | --- | --- | --- |
| `POST` | `/requests` | REQUESTER, ADMIN | 요청 생성(`DRAFT` / `PROPOSAL_READY` / `QUEUED`). `title`, `dept`, `purpose`, `durationSec(15\|20\|30)`, `resolution("720p"\|"1080p")`, `aspectRatio("16:9"\|"9:16")`, `bgmPreset`, `scriptMode`, `scriptText`, `ttsVoice`, `subtitleStyle`, `showAiWatermark`, `desiredPublishDate` |
| `PUT` | `/requests/{id}` | 본인(DRAFT/PROPOSAL_READY/REJECTED), ADMIN | 요청 수정 및 반려 건 재제출 |
| `POST` | `/requests/{id}/duplicate` | REQUESTER, ADMIN | 기존 요청을 복제해 새 `DRAFT` 생성 후 반환 |
| `POST` | `/requests/{id}/documents` | 본인, ADMIN | `multipart/form-data` (필드명 **`file`**, `PDF/DOCX/HWP/HWPX/TXT`, ≤15MB) → `{ id, name, sizeLabel, facts: string[] }` |
| `DELETE` | `/requests/{id}/documents/{docId}` | 본인, ADMIN | 첨부 문서 삭제 (`204`) |
| `POST` | `/uploads/presign` | REQUESTER, ADMIN | Req: `{ fileName, contentType, sizeBytes }` → Res: `{ uploadUrl, publicUrl, fileKey?, headers? }` (프론트가 `uploadUrl`로 직접 `PUT`, 요청당 최대 6장) |
| `POST` | `/requests/{id}/clarify` | 본인, ADMIN | Req: `{ title, dept, purpose, durationSec, documentIds }` → Res: `{ extractedSummary?, extractedFacts?, questions: [{ id, question, mode, maxSelect, hint, chips }] }` |
| `POST` | `/requests/{id}/proposals` | 본인, ADMIN | `Gemini 3.5 Flash-Lite` 호출. Req: `{ title, dept, purpose, durationSec, resolution?, aspectRatio?, bgmPreset?, scriptMode, scriptText, selectedFacts, clarifyAnswers }` → Res: `{ status: "PROPOSAL_READY", proposals: ProposalVariant[3], generationCostUsd }` (`scenes` 개수는 `durationSec / 5`인 **3·4·6컷**, 각 컷에 한글 `narrationKo` + 영문 `visualPromptEn` 포함) |
| `PATCH` | `/requests/{id}/proposals/{proposalId}` | 본인, ADMIN | Req: `{ scenes: [{ sceneNo, narrationKo, visualPromptEn?, photoId }] }` — 5초 컷별 한글 대본·영문 프롬프트 수정 및 참조 사진(`photoId`) 매핑 |
| `POST` | `/requests/{id}/proposals/{proposalId}/select` | 본인, ADMIN | Req(선택): `{ resolution?, aspectRatio?, bgmPreset? }` → 최종 시안 확정, `ContentRequestItem` 반환 (`status = QUEUED`, 비동기 파이프라인 잡 등록) |

### 3.4 제작 현황 · 자동 생성 규칙 (S04)
| Method | Endpoint | 권한 | 설명 |
| --- | --- | --- | --- |
| `GET` | `/requests` | 로그인 | 쿼리: `q`, `dept`, `status`, `sort(latest\|date\|cost)`, `page`, `size(10\|20\|50)` (`REQUESTER`는 본인 요청만 반환) |
| `GET` | `/requests/{id}` | 본인 / REVIEWER / ADMIN | 요청 단건 상세 (단계·버전·자막·검수이력 포함, **REQUESTER 타인 요청 403 차단 필수**) |
| `DELETE` | `/requests/bulk` | 본인(삭제가능상태), ADMIN | Req: `{ ids: number[] }` — `GENERATING`, `PUBLISH_SCHEDULED`, `PUBLISHED`는 삭제 차단 |
| `POST` | `/requests/{id}/cancel` | 본인, ADMIN | `QUEUED` 상태 요청 취소 → `CANCELED` |
| `GET` / `POST` / `PUT` / `DELETE` | `/triggers`, `/triggers/{id}` | ADMIN | 입시일정 기준 `D-n` 자동 생성 규칙 CRUD |
| `PATCH` | `/triggers/{id}/toggle` | ADMIN | Req: `{ active: boolean }` → 자동 생성 규칙 ON/OFF 토글 |

### 3.5 진행 현황 · 파이프라인 추적 (S05)
| Method | Endpoint | 권한 | 설명 |
| --- | --- | --- | --- |
| `GET` | `/requests/{id}/progress` | 본인 / REVIEWER / ADMIN | 5초 폴링 대상. `status`, `totalCostUsd`, `steps[5]`(`step`, `status`, `attempts`, `costUsd`, `durationSec`, `log`, `previewText`, `error`, `audioPreviewUrl?`) |
| `POST` | `/requests/{id}/retry` | ADMIN | `FAILED` 단계(또는 실패한 특정 `interaction_id` 컷)만 수동 재시도 (`costLimitUsd` 초과 시 400 차단) |

### 3.6 검수실 · 5초 컷 단위 부분 재생성 (S06)
| Method | Endpoint | 권한 | 설명 |
| --- | --- | --- | --- |
| `PATCH` | `/requests/{id}/versions/{version}/subtitles` | REVIEWER, ADMIN | 자막 오타 수정 후 `$0` FFmpeg 경량 재합성 (`cues: SubtitleCue[]`, 공백 자막 차단 · 컷당 최대 60자 · 2줄 줄바꿈 지원) |
| `POST` | `/requests/{id}/review` | REVIEWER, ADMIN | Req: `{ decision: "APPROVED" \| "REJECTED", reasonCode?, comment? }` → 승인 시 `PUBLISH_PENDING`, 반려 시 `REJECTED` |
| `POST` | `/requests/{id}/regenerate` | REVIEWER, ADMIN | Req: `{ target: "SCRIPT" \| "TTS" \| "CLIPS" \| "SUBTITLE", comment?, sceneNos?: number[], resolution?: "720p" \| "1080p" }` → **`target="CLIPS"` + `sceneNos`(예: `[4]`) 전달 시 해당 5초 컷만 Omni로 다시 뽑고 나머지 정상 컷은 재사용하여 FFmpeg 재조립!** (`sceneNos` 미지정 시 전체 컷 재생성) |
| `GET` | `/requests/{id}/versions/{version}/download` | 본인 / REVIEWER / ADMIN | Res: `{ downloadUrl: string, filename?: string }` — 최종 MP4 Presigned Download URL |

### 3.7 배포 관리 (S07)
| Method | Endpoint | 권한 | 설명 |
| --- | --- | --- | --- |
| `GET` | `/publications` | ADMIN | 배포 이력 (`q`, `page`, `size`) |
| `POST` | `/publications` | ADMIN | Req: `{ requestId, mode: "IMMEDIATE" \| "SCHEDULED", scheduledAt? }` → 즉시 시 `PUBLISHED` + 게시용 `externalUrl`(`https://ipsi.cnsu.ac.kr/shorts/v/{id}`) 발급, 예약 시 `PUBLISH_SCHEDULED` |
| `POST` | `/publications/{id}/cancel` | ADMIN | 예약 배포 취소 → 요청 상태를 `PUBLISH_PENDING`으로 복귀 |

### 3.8 시스템 설정 (S08)
| Method | Endpoint | 권한 | 설명 |
| --- | --- | --- | --- |
| `GET` / `POST` / `PATCH` | `/admin/users`, `/admin/users/{id}` | ADMIN | 사용자 목록·등록(`@cnsu.ac.kr` 교내 도메인 검증)·정보 수정 (**본인 역할 변경 및 마지막 활성 `ADMIN` 강등 400/409 차단 필수**) |
| `PATCH` | `/admin/users/{id}/status` | ADMIN | Req: `{ status: "ACTIVE" \| "INACTIVE" }` — 계정 활성/비활성 전환 (**본인 및 마지막 활성 `ADMIN` 비활성화 차단 필수**) |
| `POST` | `/admin/users/{id}/unlock` | ADMIN | 5회 실패 잠금 해제 |
| `POST` | `/admin/users/{id}/reset-password` | ADMIN | 1회용 임시 비밀번호 발급 (응답에 1회만 반환 + `mustChangePassword=true`) |
| `GET` / `POST` / `PUT` / `DELETE` | `/admin/schedules`, `/admin/schedules/{id}` | ADMIN | 입시 일정 마스터 CRUD (과거 날짜 차단 · 연결된 자동 트리거가 있으면 삭제 차단) |
| `GET` / `PUT` | `/admin/policy` | ADMIN | `costLimitUsd`, `monthlyBudgetUsd`, `aiWatermarkEnabled`, `enforceAiWatermark`, `aiWatermarkText` |
| `GET` | `/admin/audit-logs` | ADMIN | 감사 로그 조회 (`q`, `page`, `size`) |

---

## 4. `Gemini Omni 1.2 Flash` 기반 5초×N컷 병렬 파이프라인 구현 가이드 (필독)

### 4.1 왜 30초를 한 번에 호출하지 않고 `5초 × N컷`으로 쪼개는가?
`gemini-omni-1.2-flash` 모델은 **단일 호출 생성 길이가 최소 `3초` ~ 최대 `15초`**(미지정 시 기본 `10초`)로 제한됩니다. 따라서 프론트엔드와 백엔드는 영상 길이를 다음과 같이 **5초 단위 병렬 컷**으로 통일합니다.

| 전체 영상 길이 (`durationSec`) | 분할 구조 | `720p` 표준 비용 (`$0.070/초`) | `1080p` 고화질 비용 (`$0.104/초`) | 특정 1컷(5초)만 부분 재생성 시 |
| --- | --- | --- | --- | --- |
| **15초** | `5초 × 3컷` | `$1.05` (약 1,500원) | `$1.56` (약 2,200원) | `720p $0.35` / `1080p $0.52` |
| **20초** | `5초 × 4컷` | `$1.40` (약 2,000원) | `$2.08` (약 2,900원) | `720p $0.35` / `1080p $0.52` |
| **30초** | `5초 × 6컷` | `$2.10` (약 2,900원) | `$3.12` (약 4,400원) | `720p $0.35` / `1080p $0.52` |

> 참고: `Gemini 3.5 Flash-Lite` 3안 기획·영문 프롬프트 분할 비용은 요청당 약 `$0.005` 수준이며, 선택적으로 `360p` 저해상도 영상 프리뷰를 붙일 경우 `$0.023/초`(30초 `$0.69`)입니다.

### 4.2 백엔드 구현 시 반드시 지켜야 할 5가지 핵심 주의사항 (Java / Spring Boot)

1. **`generateContent`가 아닌 `Interactions API` 비동기 호출 + DB 폴링 필수**
   - 영상 생성은 `client.interactions.create(...)`에 **`background: true`** 옵션을 주어 호출해야 합니다.
   - HTTP 요청 스레드 안에서 `Thread.sleep()`으로 완료를 기다리면 타임아웃이나 서버 재시작 시 이미 과금된 영상 결과를 잃어버립니다.
   - 반드시 컷별 생성 요청 직후 반환받은 **`interaction_id`를 PostgreSQL(`job_cut_tasks` 테이블 등)에 즉시 `COMMIT`** 하고, 별도 `@Scheduled(fixedDelay = 5000)` 워커가 미완료 `interaction_id`들을 조회(`status == completed | failed`)해 S3에 저장하도록 구현해 주세요.

2. **`duration` 파라미터는 반드시 문자열 `"5s"`로 전달 (정수 `5` 금지)**
   - `generation_config`에서 `duration`에 숫자 `5`를 넘기면 API가 무시하거나 `400` 에러를 내고 기본값인 **`10초`로 렌더링해 비용이 2배로 청구**될 수 있습니다.
   - 반드시 문자열 **`"5s"`**, `resolution: "720p"`(또는 `"1080p"`), `aspect_ratio: "16:9"`(또는 `"9:16"`)으로 전달하세요.

3. **한국어 기획 → 영문 영상 프롬프트 분리 + `no music, no text` 강제 부착**
   - 영상 모델에 한글 텍스트 렌더링을 맡기면 글자가 깨지고, 컷마다 자체 배경음악이 들어가면 5초마다 음악이 뚝뚝 끊깁니다.
   - `STEP 1 (SCRIPT)`에서 `Gemini 3.5 Flash-Lite`의 Structured JSON 출력으로 컷별 `narrationKo`(한국어 TTS·자막용)와 `visualPromptEn`(Omni 영문 시각 묘사)을 생성하되, 모든 `visualPromptEn` 끝에 아래 공통 접미사를 강제로 붙여주세요:
     ```text
     Warm golden-hour sunlight, natural cinematic color grading, realistic live-action, shallow depth of field, soft ambient sound only, no music, no text, no logos, no captions, no watermark.
     ```

4. **참조 사진(Image-to-Video) 최대 6장 제한 준수**
   - `gemini-omni-1.2-flash`는 단일 호출당 참조 이미지를 최대 **6장**까지 지원합니다(프론트 스튜디오도 최대 6장으로 제한됨).
   - 컷별로 매핑된 학교 사진(`photoId` → S3 이미지 바이트/URI)을 해당 5초 컷 호출 시 함께 전달하면 실제 충남도립대 캠퍼스·실습실 외관이 자연스럽게 유지됩니다.

5. **FFmpeg 최종 합성 (`STEP 5: COMPOSE`)**
   - `ProcessBuilder`로 완료된 N개의 5초 MP4 클립을 `xfade=transition=fade:duration=0.3` (또는 깔끔한 컷 연결)로 이어 붙이고,
   - 요청의 `bgmPreset`(`campus_bright` / `acoustic_calm` / `trendy_beat`)에 해당하는 서버 내장 저작권 프리 BGM 트랙을 **처음부터 끝까지 통으로 믹싱**(내레이션 구간 볼륨 덕킹 `0.15~0.20`),
   - `STEP 2`에서 생성한 한국어 TTS 음성 + `STEP 4`의 한글 자막(`clean_white` / `highlight_yellow` / `navy_bar`) + 우측 상단 AI 기본법 워터마크(`aiWatermarkText`)를 입혀 최종 MP4를 S3에 업로드합니다.

### 4.3 Flyway 권장 테이블 구성 (`src/main/resources/db/migration/V1__init.sql`)
- 핵심 테이블: `users`, `content_requests` (`resolution`, `aspect_ratio`, `bgm_preset` 컬럼 포함), `request_documents`, `request_assets`, `request_proposals`, `proposal_scenes` (`visual_prompt_en` 포함), `pipeline_jobs`, `job_steps`, **`job_cut_tasks` (`scene_no`, `interaction_id`, `status`, `clip_s3_key`, `cost_usd`)**, `video_versions`, `reviews`, `publications`, `admission_schedules`, `auto_triggers`, `notifications`, `system_policies`, `audit_logs`
- **`job_cut_tasks` 테이블을 분리해 두면 좋은 이유**: 검수실에서 `POST /api/v1/requests/{id}/regenerate`로 `{ "target": "CLIPS", "sceneNos": [4] }` 요청이 들어왔을 때, 1·2·3·5·6번 컷의 기존 `clip_s3_key`는 그대로 재사용하고 **4번 컷의 `interaction_id`만 새로 발급받아 렌더링 후 FFmpeg로 즉시 재합성**할 수 있습니다.

---

## 5. 추천 협업 구현 순서 (프론트엔드 단계적 연동)

| 단계 | 백엔드 구현 목표 | 프론트엔드 연동 확인 |
| --- | --- | --- |
| **1단계 (핵심 MVP)** | Flyway 스키마 + `Security/JWT/CORS` + `/auth/*` + `/requests` CRUD + `/dashboard/summary` | Vercel/로컬 프론트에서 실 로그인 및 요청 생성·목록·필터 연동 |
| **2단계 (AI 제작 & 검수)** | S3 Presigned 업로드 + `Gemini 3.5 Flash-Lite`(`clarify`, `proposals`) + `Gemini Omni 1.2 Flash` 5초 병렬 폴링 워커 + FFmpeg 합성 + 컷 단위 부분 재생성(`regenerate`) | 3단계 스마트 제작(3/4/6컷) → 5초 폴링 → 검수실 실제 MP4 재생·자막 교정·특정 컷 재생성 연동 |
| **3단계 (배포 & 운영)** | `/publications` (즉시/예약) + `/triggers` 스케줄러 + `/admin/*` + 감사 로그 | 홈페이지 URL 발행, 예산 경고, 계정 잠금 해제 등 전 기능 완성 |

> **프론트엔드 실서버 연동 방법 (하드코딩 0건 전환)**  
> 프론트엔드 저장소의 [`src/lib/api/`](https://github.com/tjgksmf1012/admission-shorts-studio/tree/main/src/lib/api) 모듈(`client.ts`, `types.ts`, `auth.ts`, `requests.ts`, `publications.ts`, `admin.ts`)에 위 모든 엔드포인트 호출 코드가 이미 구현되어 있습니다.  
> - 기본값(`NEXT_PUBLIC_USE_MOCK=true`): Vercel 미리보기·시연용 단독 모드  
> - 실서버 연동(`NEXT_PUBLIC_USE_MOCK=false` + `NEXT_PUBLIC_API_BASE_URL=http://localhost:8080/api/v1` 또는 운영 API 주소): 하드코딩 더미 데이터 없이 100% 실제 Spring Boot API 요청/응답으로 즉시 작동합니다.
