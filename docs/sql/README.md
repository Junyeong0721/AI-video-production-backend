# PostgreSQL DB 구축 및 SQL 마이그레이션 가이드 (학교 리눅스 SSH 서버 · 로컬 공용)

- **작성일**: 2026-12-14 *(최종 최신화: `2026-12-22` · `Admission Shorts Studio FE v2.42 · BE v2.36` · `V1`~`V12` 및 공용 SSH 터널 DB 반영)*
- **작성 목적**:
  1. **학교 리눅스(Ubuntu) SSH 통합 서버 · 공용 DB(`shorts-db`)**에 PostgreSQL 16과 `shortsapi` 데이터베이스를 처음부터 설치·초기화하기 위한 실행 가이드 *(최소 권한 계정 `shorts_app`/`shorts_read` + SSH 터널 127.0.0.1:15432 접속 절차는 [`DB_SSH_QUICKSTART.md`](./DB_SSH_QUICKSTART.md) 참고)*
  2. **기관 평가 및 프로젝트 결과물 공유** 시 누구나 동일한 DB 구조(`V1`~`V12`)를 5분 안에 재현할 수 있도록 절차 문서화
  3. 팀원 간 스키마 수정(`V13__*.sql` 등) 시 기존 테이블·체크섬 충돌 없이 안전하게 협업하기 위한 규칙 정리

---

## 1. SQL 파일 구성 (`V1` ~ `V12`, 총 12개)

백엔드 서버(`Spring Boot`)는 **Flyway**를 사용하므로, 빈 데이터베이스(`shortsapi`)만 만들어 두고 서버를 실행하면 아래 SQL 파일이 번호 순서대로 **자동 실행**됩니다. *(필요 시 `psql`로 수동 적용도 가능)*

| 버전 | 파일명 | 핵심 내용 | 비고 |
| :---: | :--- | :--- | :--- |
| **`V1`** | [`V1__init.sql`](./V1__init.sql) | 핵심 17개 도메인 테이블 + 인덱스 + 초기 정책(`system_policies`) · 2027 입시일정 시드 | **원형 불변 (직접 수정 금지)** |
| **`V2`** | [`V2__system_policy_role_permissions.sql`](./V2__system_policy_role_permissions.sql) | `system_policies.role_permissions_json` (역할별 권한 매트릭스) | 증분 |
| **`V3`** | [`V3__users_locked_until.sql`](./V3__users_locked_until.sql) | `users.locked_until` (로그인 5회 실패 15분 잠금 해제 시각) | 현 상태 유지 *(추가 기능 개발 보류)* |
| **`V4`** | [`V4__users_token_cutoff.sql`](./V4__users_token_cutoff.sql) | `users.tokens_revoked_before_ms` (서버 재시작 후에도 JWT 무효화 유지) | 증분 |
| **`V5`** | [`V5__request_assets_scene_meta.sql`](./V5__request_assets_scene_meta.sql) | `request_assets.scene_tag`, `description` (캠퍼스·실습실 사진 역할/한 줄 설명) | 증분 |
| **`V6`** | [`V6__security_and_cost_hardening.sql`](./V6__security_and_cost_hardening.sql) | `uploaded_media`(업로드 소유권·고아 파일 정리) · `ai_cost_ledger`(삭제 불가 월 비용 원장) | 증분 |
| **`V7`** | [`V7__continuous_video_source_columns.sql`](./V7__continuous_video_source_columns.sql) | `pipeline_jobs.source_task_id`, `source_video_key`, `source_duration_sec` (연속 멀티샷 원본 추적) | 증분 |
| **`V8`** | [`V8__video_version_plan_and_dialogue.sql`](./V8__video_version_plan_and_dialogue.sql) | `request_scenes` 뷰 · `video_versions.plan_snapshot_json`(자동 스냅샷 트리거) · 화자별 `cues_json` 제약 | 증분 (`2026-12-17` 반영 완료) |
| **`V9`** | [`V9__scenario_presets.sql`](./V9__scenario_presets.sql) | `scenario_presets` 테이블 + 충남도립대 기본 시나리오 프리셋 7종 시드 | 증분 (`2026-12-21` `v2.31` 반영) |
| **`V10`** | [`V10__duration_5sec_steps_and_preset_defaults.sql`](./V10__duration_5sec_steps_and_preset_defaults.sql) | 5초 단위 영상 길이(`10·15·20·25·30초`) 제약 확장 및 기본 프리셋 `auto_official_photos = FALSE` 전환 | 증분 (`2026-12-21` `v2.32` 반영) |
| **`V11`** | [`V11__scenario_preset_photos.sql`](./V11__scenario_preset_photos.sql) | `scenario_presets.preset_photos_json`(프리셋별 맞춤 사진 최대 6장) 추가 및 학과·전형별 사진 분리 시드 | 증분 (`2026-12-22` `v2.36` 반영) |
| **`V12`** | [`V12__preset_tour_dialogue_photos.sql`](./V12__preset_tour_dialogue_photos.sql) | `'캠퍼스 체험 (2인 대화 · 30초)'`(`story-campus-tour-dialogue-30s`) 맞춤 사진 3장 시드 보정 | 증분 (`2026-12-22` `v2.36` 반영) |

> **중요**: 백엔드 실제 실행 경로는 `AI-video-production-backend/src/main/resources/db/migration/`이며, 본 `docs/sql/` 폴더는 문서 공유·수동 설치용 동일 사본입니다.

---

## 2. 학교 리눅스(Ubuntu) SSH 서버에 PostgreSQL 16 설치하기

학교 통합 서버 PC에 SSH로 접속한 상태에서 아래 순서대로 실행합니다. (`Ubuntu 22.04 / 24.04 LTS` 기준)

```bash
ssh <서버계정>@<학교서버_IP>
```

### 방법 A) 리눅스 네이티브 PostgreSQL 16 직접 설치 *(학교 단일 서버 권장)*

#### 1단계: PostgreSQL 16 설치 및 자동 시작 등록
```bash
sudo apt update
sudo apt install -y postgresql-16 postgresql-client-16
# Ubuntu 22.04 기본 저장소에 16이 없을 경우 아래 공식 PGDG 저장소 추가 후 재실행:
# sudo apt install -y curl ca-certificates
# sudo install -d /usr/share/postgresql-common/pgdg
# sudo curl -o /usr/share/postgresql-common/pgdg/apt.postgresql.org.asc --fail https://www.postgresql.org/media/keys/ACCC4CF8.asc
# echo "deb [signed-by=/usr/share/postgresql-common/pgdg/apt.postgresql.org.asc] https://apt.postgresql.org/pub/repos/apt $(lsb_release -cs)-pgdg main" | sudo tee /etc/apt/sources.list.d/pgdg.list
# sudo apt update && sudo apt install -y postgresql-16

sudo systemctl enable --now postgresql
sudo systemctl status postgresql --no-pager
```

#### 2단계: `shortsapi` 데이터베이스 및 계정 설정
보안상 비밀번호는 반드시 영문·숫자·특수문자 혼합 12자 이상으로 지정합니다.
```bash
sudo -u postgres psql <<'SQL'
ALTER USER postgres WITH PASSWORD '<강력한_DB_비밀번호>';
CREATE DATABASE shortsapi
  WITH ENCODING = 'UTF8'
       LC_COLLATE = 'C.UTF-8'
       LC_CTYPE = 'C.UTF-8'
       TEMPLATE = template0;
SQL
```

#### 3단계: 로컬 접속 보안 확인 (`127.0.0.1` 전용)
백엔드와 PostgreSQL이 **같은 학교 서버 PC**에서 돌아가므로, DB 포트(`5432`)는 외부에 열지 않고 로컬호스트(`127.0.0.1`)에서만 접속하도록 유지합니다.
```bash
# listen_addresses가 'localhost'인지 확인
sudo grep -E "^#?listen_addresses" /etc/postgresql/16/main/postgresql.conf

# 로컬 TCP 접속 테스트 (방금 설정한 비밀번호 입력)
PGPASSWORD='<강력한_DB_비밀번호>' psql -h 127.0.0.1 -U postgres -d shortsapi -c "SELECT version();"
```

#### 4단계: SQL 스키마 적용 (자동 vs 수동 택 1)

- **① 자동 적용 (⭐ 가장 권장 — 백엔드 실행 시 Flyway 자동 반영)**
  - 백엔드 `.env`에 아래 3줄을 넣고 서버를 실행하면 `V1`~`V12`이 자동 적용되고 `flyway_schema_history` 테이블로 버전이 관리됩니다.
    ```env
    DB_URL=jdbc:postgresql://127.0.0.1:5432/shortsapi
    DB_USERNAME=postgres
    DB_PASSWORD=<강력한_DB_비밀번호>
    ```
  - 백엔드 기동:
    ```bash
    cd ~/AI-video-production-backend
    ./gradlew bootJar --no-daemon
    java -jar build/libs/shortsapi-0.0.1-SNAPSHOT.jar
    ```

- **② 수동 SQL 적용 (백엔드 실행 전 DB 테이블만 먼저 구축·검증할 때)**
  ```bash
  cd ~/AI-video-production-backend/docs/sql
  for f in V1__init.sql \
           V2__system_policy_role_permissions.sql \
           V3__users_locked_until.sql \
           V4__users_token_cutoff.sql \
           V5__request_assets_scene_meta.sql \
           V6__security_and_cost_hardening.sql \
           V7__continuous_video_source_columns.sql \
           V8__video_version_plan_and_dialogue.sql \
           V9__scenario_presets.sql \
           V10__duration_5sec_steps_and_preset_defaults.sql; do
    echo ">>> Applying $f"
    PGPASSWORD='<강력한_DB_비밀번호>' psql -v ON_ERROR_STOP=1 -h 127.0.0.1 -U postgres -d shortsapi -f "$f"
  done
  ```
  > **주의**: 수동으로 `V1`~`V10`을 먼저 넣은 DB에 나중에 Spring Boot Flyway를 처음 연결하면 `Found non-empty schema without schema history table` 오류가 날 수 있습니다. **운영 서버에서는 백엔드 실행 시 Flyway 자동 적용(①)을 표준**으로 사용하시고, 수동 적용 후 Flyway를 켤 경우에만 `SPRING_FLYWAY_BASELINE_ON_MIGRATE=true` 또는 DB 초기화 후 ①로 실행하세요.

---

### 방법 B) Docker로 PostgreSQL 16.16만 10초 만에 띄우기 *(로컬·테스트 PC 권장)*

리눅스/macOS/Windows 어디서나 Docker가 있으면 1줄로 동일한 `PostgreSQL 16.16`을 띄울 수 있습니다.
```bash
docker run -d --name cnsu-postgres \
  -e POSTGRES_DB=shortsapi \
  -e POSTGRES_USER=postgres \
  -e POSTGRES_PASSWORD='<강력한_DB_비밀번호>' \
  -p 127.0.0.1:5432:5432 \
  -v cnsu_pgdata:/var/lib/postgresql/data \
  postgres:16.16-alpine
```
또는 백엔드 루트에서 `docker compose up -d postgres`만 실행해도 `shortsapi` DB가 자동 생성됩니다.

---

## 3. 설치 완료 검증 체크리스트

아래 명령을 실행해 테이블 개수와 Flyway 이력이 모두 정상인지 확인합니다.

```bash
# 1) 전체 테이블 목록 확인 (핵심 17개 + V6 2개 + V9 1개 + flyway_schema_history = 총 21개)
PGPASSWORD='<강력한_DB_비밀번호>' psql -h 127.0.0.1 -U postgres -d shortsapi -c "\dt"

# 2) Flyway 마이그레이션 적용 이력 확인 (V1~V10 모두 success = t)
PGPASSWORD='<강력한_DB_비밀번호>' psql -h 127.0.0.1 -U postgres -d shortsapi \
  -c "SELECT version, description, success, installed_on FROM flyway_schema_history ORDER BY installed_rank;"

# 3) 초기 정책 · 2027 입시 일정 · 시나리오 프리셋 시드 확인
PGPASSWORD='<강력한_DB_비밀번호>' psql -h 127.0.0.1 -U postgres -d shortsapi \
  -c "SELECT id, monthly_budget_usd, cost_limit_usd FROM system_policies;" \
  -c "SELECT COUNT(*) AS schedule_count FROM admission_schedules;" \
  -c "SELECT COUNT(*) AS preset_count FROM scenario_presets;"
```

- 정상 기준:
  - `flyway_schema_history`: `1` ~ `10` 모두 `success = t`
  - `request_scenes` 뷰 생성 및 `video_versions.plan_snapshot_json` 컬럼 존재
  - `system_policies`: 1건 존재 (`cost_limit_usd = 10.00`, `monthly_budget_usd = 150.00`)
  - `admission_schedules`: 2027 입시 일정 기본 시드 `4건` 존재
  - `scenario_presets`: 충남도립대 기본 시나리오 프리셋 시드 `7건` 존재 (`auto_official_photos = false` · 글/톤 전용)

---

## 4. 백업 · 복구 명령 (SSH 원격 운영)

```bash
# 전체 DB 백업 (네이티브 PostgreSQL)
PGPASSWORD='<강력한_DB_비밀번호>' pg_dump -h 127.0.0.1 -U postgres -d shortsapi \
  > ~/backups/shortsapi_$(date +%Y%m%d_%H%M).sql

# 백업 파일로 복구 (기존 DB 초기화 후 복원 시)
PGPASSWORD='<강력한_DB_비밀번호>' psql -h 127.0.0.1 -U postgres -d shortsapi \
  < ~/backups/shortsapi_20261214_1700.sql
```

---

## 5. 스키마 수정 (`V11__*.sql` 추가) 협업 규칙

1. **기존 `V1` ~ `V10` 파일은 절대 수정·삭제하지 않습니다.** *(이미 실행된 DB에서 Flyway 체크섬 불일치로 서버 기동이 실패합니다.)*
2. 새 컬럼이나 테이블을 추가할 때는 반드시 다음 번호 파일로 생성합니다:
   - 백엔드 적용 경로: `AI-video-production-backend/src/main/resources/db/migration/V11__<영문_스네이크케이스>.sql`
   - 문서 동기화 경로: `docs/sql/V11__<영문_스네이크케이스>.sql` (프론트/백엔드 양쪽 동일 복사)
3. `ADD COLUMN IF NOT EXISTS`, `CREATE TABLE IF NOT EXISTS`, `CREATE INDEX IF NOT EXISTS` 구문을 사용해 재실행 안전성을 확보합니다.
4. 새 `V11` 파일을 커밋하기 전에 로컬에서 `./gradlew test --no-daemon`을 실행해 기존 테스트(현재 **170건**)와 Flyway 적용이 모두 통과하는지 확인하고, `main`에 머지된 것만 공용 DB(`shorts-db`)에 적용합니다.
5. **공용 SSH 터널 DB(`shorts-db`) 운영 가이드**: 팀원별 SSH 공개키 등록, `127.0.0.1:15432` 터널 및 DBeaver 조회 권한(`shorts_read`), `shorts_app` 백엔드 단일 실행 원칙은 [`DB_SSH_QUICKSTART.md`](./DB_SSH_QUICKSTART.md)를 참고하세요.

---

## 6. 자주 발생하는 DB 오류 해결

| 오류 메시지 / 증상 | 원인 | 해결 방법 |
| :--- | :--- | :--- |
| `Migration checksum mismatch for migration version X` | 이미 적용된 `V1`~`V10` 파일을 수정함 | 수정된 `V1`~`V10`을 원복하고 변경 사항을 새 `V11__*.sql`로 분리 |
| `password authentication failed for user "postgres"` | `.env`의 `DB_PASSWORD`와 PostgreSQL 비밀번호 불일치 | `sudo -u postgres psql -c "ALTER USER postgres WITH PASSWORD '<비밀번호>';"` 후 `.env` 일치 |
| `database "shortsapi" does not exist` | 빈 DB 미생성 | 2단계 `CREATE DATABASE shortsapi ...;` 실행 |
| `Connection refused (127.0.0.1:5432)` | PostgreSQL 서비스 미기동 또는 포트 다름 | `sudo systemctl start postgresql` 후 `ss -tlnp \| grep 5432` 확인 |
| 한글 데이터가 깨지거나 정렬이 이상함 | DB 인코딩이 UTF-8이 아님 | `shortsapi`를 `ENCODING = 'UTF8'`로 재생성 |
