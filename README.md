# AI-video-production-backend (`shortsapi`)

충남도립대학교 입시 홍보영상 자동 제작 포털(**Admission Shorts Studio**)의 **Spring Boot 4.2.0 / Java 21 / PostgreSQL** 백엔드 API 저장소입니다.

## 연동 저장소 및 배포 현황

| 영역 | 저장소 / URL | 기술 스택 |
| --- | --- | --- |
| **Backend (본 저장소)** | `https://github.com/Junyeong0721/AI-video-production-backend` | Spring Boot 4.2.0, Java 21, Gradle, PostgreSQL 16, Flyway, Spring Security, `com.google.genai:google-genai:2.6.0` |
| **Frontend** | `https://github.com/tjgksmf1012/admission-shorts-studio` | Next.js 16 (App Router), React 19, TypeScript, Tailwind CSS v4 |
| **Frontend 미리보기** | https://admission-shorts-studio.vercel.app | Vercel 자동 배포 |

## 기본 세팅 완료 항목

- **PostgreSQL Flyway 스키마**: [`src/main/resources/db/migration/V1__init.sql`](./src/main/resources/db/migration/V1__init.sql) (17개 테이블 + 인덱스 + 초기 정책/2027 입시 일정 시드)
- **공통 Enum (19종)**: `kr.cnsu.shortsapi.common.enums` (프론트엔드 JSON 코드값 1:1 일치, `@JsonValue`/`@JsonCreator` 적용)
- **도메인별 Java 21 `record` DTO 전체**:
  - `kr.cnsu.shortsapi.common.dto` (`ErrorResponse`)
  - `kr.cnsu.shortsapi.auth.dto` (로그인·비밀번호 변경/초기화·사용자 요약)
  - `kr.cnsu.shortsapi.request.dto` (대시보드·요청 CRUD·3단계 스마트 제작·5초 컷 편집·진행 폴링·검수·컷 단위 부분 재생성·자동 규칙)
  - `kr.cnsu.shortsapi.publication.dto` (즉시/예약 배포)
  - `kr.cnsu.shortsapi.admin.dto` (알림·사용자/일정/정책/감사로그)
- **기본 CORS · Security · Health 체크**: `http://localhost:3000` 및 `https://admission-shorts-studio.vercel.app` CORS 허용, `BCryptPasswordEncoder` 빈, `GET /api/v1/health`
- **GitHub Actions CI**: PostgreSQL 16 컨테이너로 Flyway 마이그레이션·스프링 컨텍스트 부팅·DTO 직렬화 테스트 자동 검증

## 빠른 실행 방법

1. `.env.example`을 참고해 환경변수(`DB_URL`, `DB_USERNAME`, `DB_PASSWORD`, `GEMINI_API_KEY`)를 설정합니다.
   - 팀 공용 개발 DB는 **Neon** 또는 **Supabase** 무료 PostgreSQL 인스턴스를 연결하면 각자 별도 설치 없이 동일한 스키마로 협업할 수 있습니다.
2. Spring Boot 서버를 실행하면 Flyway가 `V1__init.sql`을 자동으로 적용합니다.
   ```bash
   ./gradlew bootRun
   ```
3. 상태 확인:
   ```bash
   curl http://localhost:8080/api/v1/health
   ```

## 협업 참고 문서

- [07. Spring Boot 4.2.0 백엔드 연동 요청서 (API 명세 · Gemini Omni 1.2 Flash 구현 주의사항)](./docs/07_SpringBoot_백엔드_연동_요청서.md)
- [09. PostgreSQL Flyway DDL 및 Java 21 DTO 가이드](./docs/09_PostgreSQL_Flyway_DDL_및_SpringBoot_DTO_가이드.md)
