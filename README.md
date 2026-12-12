# AI-video-production-backend (`shortsapi`)

충남도립대학교 입시 홍보영상 자동 제작 포털(**Admission Shorts Studio**)의 **Spring Boot 4.2.0 / Java 21 / PostgreSQL** 백엔드 API 저장소입니다.

## 연동 저장소 및 배포 현황

| 영역 | 저장소 / URL | 기술 스택 |
| --- | --- | --- |
| **Backend (본 저장소)** | `https://github.com/Junyeong0721/AI-video-production-backend` | Spring Boot 4.2.0, Java 21, Gradle, PostgreSQL 16, Flyway, Spring Security, `com.google.genai:google-genai:2.6.0` |
| **Frontend** | `https://github.com/tjgksmf1012/admission-shorts-studio` | Next.js 16 (App Router), React 19, TypeScript, Tailwind CSS v4 |
| **Frontend 미리보기** | https://admission-shorts-studio.vercel.app | Vercel 자동 배포 |

## 최근 변경 사항

| 날짜 | 브랜치 / PR | 내용 |
| --- | --- | --- |
| 2026-12-04 | `JJY` → PR #1 | **S08 사용자 관리 API**: 목록·등록·수정·활성/비활성·잠금 해제·임시 비밀번호 발급, `/api/v1/admin/**` 관리자 전용, 모든 작업 감사 로그 기록(`AuditLogService`) |
| 2026-12-04 | `main` | **S01 로그인 API + JWT 인증**: 로그인·내 정보·비밀번호 변경·초기화 요청·로그아웃, 5회 실패 잠금, 개발용 시드 계정 |
| 2026-12-04 | `main` | **구조 정리**: 기능별 `controller / service / dto` 패키지 분리, 모든 DTO 이름 끝에 `Dto` 추가(37개, 예: `LoginRequest` → `LoginRequestDto`) |
| 2026-12-04 | `main` | **`.env` 자동 로드**: DB 비밀번호·JWT 키를 프로젝트 폴더 `.env`에 적으면 서버가 읽음(`spring.config.import`) |

CI(GitHub Actions)에서 실제 PostgreSQL로 테스트 26개 통과 (로그인 11 · 사용자 관리 11 · 기존 4).

## 기본 세팅 완료 항목

- **PostgreSQL Flyway 스키마**: [`src/main/resources/db/migration/V1__init.sql`](./src/main/resources/db/migration/V1__init.sql) (17개 테이블 + 인덱스 + 초기 정책/2027 입시 일정 시드)
- **공통 Enum (19종)**: `kr.cnsu.shortsapi.common.enums` (프론트엔드 JSON 코드값 1:1 일치, `@JsonValue`/`@JsonCreator` 적용)
- **도메인별 Java 21 `record` DTO 전체** (이름 규칙: 끝에 `Dto`):
  - `kr.cnsu.shortsapi.common.dto` (`ErrorResponseDto`)
  - `kr.cnsu.shortsapi.auth.dto` (로그인·비밀번호 변경/초기화·사용자 요약)
  - `kr.cnsu.shortsapi.request.dto` (대시보드·요청 CRUD·3단계 스마트 제작·5초 컷 편집·진행 폴링·검수·컷 단위 부분 재생성·자동 규칙)
  - `kr.cnsu.shortsapi.publication.dto` (즉시/예약 배포)
  - `kr.cnsu.shortsapi.admin.dto` (알림·사용자/일정/정책/감사로그)
- **CORS · Security · Health 체크**: `http://localhost:3000` 및 `https://admission-shorts-studio.vercel.app` CORS 허용, JWT(Bearer) 인증, `GET /api/v1/health`
- **공통 오류 응답**: `{ "code": "...", "message": "...", "fieldErrors": {...} }` (`ApiException`, `GlobalExceptionHandler`)
- **GitHub Actions CI**: PostgreSQL 16 컨테이너로 Flyway 마이그레이션·스프링 컨텍스트 부팅·API 테스트 자동 검증

## 패키지 구조

```
kr.cnsu.shortsapi
├─ auth/       controller · service(AuthService, JwtTokenService) · dto · config(JwtConfig)
├─ admin/      controller(AdminUserController) · service(AdminUserService) · dto
├─ user/       entity(User) · repository(UserRepository) · config(개발용 시드 계정)
├─ audit/      service(AuditLogService) — 감사 로그 기록
├─ request/    dto
├─ publication/dto
└─ common/     config(SecurityConfig, CORS) · controller(Health) · dto · enums · exception
```

## 빠른 실행 방법

1. PostgreSQL 16을 설치하고 데이터베이스를 하나 만듭니다. 테이블은 서버가 자동으로 만듭니다.
   ```sql
   CREATE DATABASE shortsapi;
   ```
   - 팀 공용 개발 DB는 **Neon** 또는 **Supabase** 무료 PostgreSQL 인스턴스를 연결하면 각자 별도 설치 없이 동일한 스키마로 협업할 수 있습니다.
2. `.env.example`을 복사해 프로젝트 폴더에 `.env`를 만들고 값을 채웁니다. `.env`는 Git에 올라가지 않습니다.
   ```
   DB_PASSWORD=내 PostgreSQL 비밀번호
   JWT_SECRET=32자 이상 랜덤 문자열
   PORT=8080   # 8080을 다른 프로그램이 쓰면 8081 등으로 변경
   ```
3. 서버를 실행하면 Flyway가 `V1__init.sql`을 적용하고, users 테이블이 비어 있으면 개발용 계정 4개를 만듭니다.
   ```bash
   ./gradlew bootRun
   ```
4. 상태 확인:
   ```bash
   curl http://localhost:8080/api/v1/health
   ```

## 로그인 (S01) API

| 메서드 | 주소 | 설명 |
| --- | --- | --- |
| `POST` | `/api/v1/auth/login` | `{ email, password, remember }` → `{ user, accessToken }` (JWT, 로그인 유지 7일 / 해제 12시간) |
| `GET` | `/api/v1/auth/me` | `Authorization: Bearer <accessToken>` → 현재 사용자 |
| `POST` | `/api/v1/auth/change-password` | `{ currentPassword, newPassword }` → `204`, `mustChangePassword=false` |
| `POST` | `/api/v1/auth/password-reset-request` | `{ email }` → `204` (실제 계정일 때만 관리자 알림 생성) |
| `POST` | `/api/v1/auth/logout` | `204` (토큰은 프론트가 삭제) |

- 비밀번호 5회 연속 실패 시 계정 잠금 → `423 { code: "ACCOUNT_LOCKED" }`, 감사 로그 기록. 15분(`app.security.lockout-minutes`) 뒤 다음 로그인 때 자동 해제 (관리자가 직접 잠근 계정은 자동 해제 안 됨, V3 `users.locked_until`)
- 없는 계정·틀린 비밀번호는 같은 응답 `401 { code: "INVALID_CREDENTIALS" }`
- **개발용 시드 계정**: users 테이블이 비어 있으면 `admin@cnsu.ac.kr`, `requester@cnsu.ac.kr`, `reviewer@cnsu.ac.kr`, `daeun@cnsu.ac.kr`(잠김)을 비밀번호 `APP_SEED_PASSWORD`로 만듭니다. 비워 두면 공개 기본값 대신 임의 비밀번호를 만들어 **서버 시작 로그에 한 번** 보여 줍니다. **운영 서버는 `APP_SEED_ENABLED=false`**
- `JWT_SECRET`을 비워두면 서버를 켤 때마다 임의 키가 생겨 재시작 시 로그인이 풀립니다. 팀 공용 서버는 같은 값을 넣으세요.

## 사용자 관리 (S08) API — 관리자 전용

| 메서드 | 주소 | 설명 |
| --- | --- | --- |
| `GET` | `/api/v1/admin/users` | 사용자 목록 |
| `POST` | `/api/v1/admin/users` | `{ name, dept, email, role }` → `201` 사용자. `@cnsu.ac.kr`만 허용(`400 INVALID_EMAIL_DOMAIN`), 중복 `409 EMAIL_ALREADY_EXISTS` |
| `PATCH` | `/api/v1/admin/users/{id}` | `{ name, dept, role }` 수정. 본인 역할 변경 `400 CANNOT_CHANGE_OWN_ROLE` |
| `PATCH` | `/api/v1/admin/users/{id}/status` | `{ status: "ACTIVE" \| "INACTIVE" }`. 본인 비활성화 `400 CANNOT_DEACTIVATE_SELF` |
| `POST` | `/api/v1/admin/users/{id}/unlock` | 5회 실패 잠금 해제 |
| `POST` | `/api/v1/admin/users/{id}/reset-password` | `{ tempPassword, name, email }` — 임시 비밀번호는 응답으로 1회만 반환, 다음 로그인 때 변경 강제 |

- 활성 관리자는 항상 1명 이상 유지(`409 LAST_ACTIVE_ADMIN`)
- 비활성화·강등된 관리자는 토큰이 남아 있어도 `403`
- 비밀번호 변경·관리자 비밀번호 초기화·비활성화로 무효화한 이전 토큰은 서버를 다시 켜도 계속 거절 (V4 `users.tokens_revoked_before_ms`). 개별 로그아웃 토큰 목록은 메모리에만 보관
- 새 사용자 초기 비밀번호: 계정마다 1회용 임시 비밀번호 자동 발급(추가 응답 `tempPassword`로 한 번만 표시), 첫 로그인 때 변경 강제
- 등록·수정·상태 변경·잠금 해제·임시 비밀번호 발급은 모두 `audit_logs`에 기록

## 프론트엔드 연결

프론트 폴더의 `.env.local`:
```
NEXT_PUBLIC_API_BASE_URL=http://localhost:8080/api/v1
NEXT_PUBLIC_USE_MOCK=false
```
`NEXT_PUBLIC_USE_MOCK=false`이면 실제 백엔드를 사용합니다. 아직 백엔드에 없는 API(요청, 알림, 일정 등)의 화면은 비어 보입니다.

## 문서 목록

### 공식 프로젝트 산출물 (원본 6종 최신화 · 2026-12-03)
- [3주 개발계획서 (DOCX)](./docs/AI기반%20입시홍보영상_자동%20생성%20시스템_시스템_3주_개발계획서.docx) · [3주 개발계획서 (PDF)](./docs/AI기반%20입시홍보영상_자동%20생성%20시스템__3주_개발계획서.pdf)
- [개발 일정표 WBS (XLSX)](./docs/AI기반%20입시홍보영상_자동%20생성%20시스템_개발%20일정표(WBS)_20251202.xlsx)
- [화면설계서 상세문서 (DOCX)](./docs/AI기반%20입시홍보영상_자동%20생성%20시스템_화면설계서_상세문서_20261202.docx)
- [화면설계서 화면목록 · 항목정의 (XLSX)](./docs/AI기반%20입시홍보영상_자동%20생성%20시스템_화면설계서_화면목록_항목정의_20261202.xlsx)
- [화면설계서 와이어프레임 (PPTX)](./docs/AI기반%20입시홍보영상_자동%20생성%20시스템_화면설계서_와이어프레임_20261202.pptx)

### 개발 · 연동 기술 문서
- [01. Spring Boot 4.2.0 백엔드 연동 요청서 (API 명세 · Gemini Omni 1.2 Flash 구현 주의사항)](./docs/01_SpringBoot_백엔드_연동_요청서.md)
- [02. PostgreSQL Flyway DDL 및 Java 21 DTO 가이드](./docs/02_PostgreSQL_Flyway_DDL_및_SpringBoot_DTO_가이드.md)
- [03. AI 영상생성 모델 비교 및 파이프라인 가이드](./docs/03_AI_영상생성_모델비교_및_파이프라인_가이드.md)
- [PostgreSQL Flyway 초기 DDL (`V1__init.sql`, 17개 테이블)](./docs/sql/V1__init.sql) *(실행용 원본: [`src/main/resources/db/migration/V1__init.sql`](./src/main/resources/db/migration/V1__init.sql))*
