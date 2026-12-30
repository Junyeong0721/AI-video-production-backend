# AI-video-production-backend (`shortsapi`)

충남도립대학교 입시 홍보영상 자동 제작 포털(**Admission Shorts Studio**, 현재 **`v1.1.0`** — 백엔드 API **`v1.1.0`** · 프론트엔드 **`v1.1.0`**, SemVer `MAJOR.MINOR.PATCH` 기준)의 **Spring Boot 4.2.0 / Java 21 / PostgreSQL 16** 백엔드 API · 비동기 AI 파이프라인 워커 저장소입니다.

> **처음 내려받는 팀원·개발자라면?**
> GPU나 유료 Kling API 키가 없어도 **`0원` 완전 무료 테스트 모드(`stub`)** 또는 **로컬 GPU `Ollama` 프롬프트 코치만 실연동하는 0원 안전 QA 모드(`APP_AI_MODE=stub` + `APP_LLM_MODE=live`)**로 모든 화면(S01~S08)과 API를 즉시 테스트할 수 있습니다. 아래 [로컬 테스트 빠른 시작 가이드](#로컬-테스트-빠른-시작-가이드-처음부터-실행하기)를 순서대로 따라 하세요.

---

## 연동 저장소 및 기술 스택

| 영역 | 저장소 / URL | 기술 스택 |
| --- | --- | --- |
| **Backend (본 저장소)** | `https://github.com/Junyeong0721/AI-video-production-backend` | Spring Boot 4.2.0, Java 21, Gradle 9, PostgreSQL `16.16`, Flyway(`V1`~`V17`), Spring Security (JWT), 로컬 GPU LLM(`Ollama` `qwen2.5:14b` / `exaone3.5:7.8b`) + 로컬 VLM(`qwen2.5vl:7b` Vision QA + `qwen2.5:14b` 매력도 심사), GPU `whisper.cpp` CUDA(`0.27s`), GPU `MusicGen` CUDA + 방송 `sidechaincompress` 덕킹, GPU `RVM` 인물 분리·9:16 스마트 리프레임, GPU `MMAudio` 44.1kHz Foley, `Remotion` VP8 720p LRU 캐시(5.7배 가속), RTX 4090 GPU `Qwen3-TTS 1.7B` 방송 성우(유휴 `0 MiB VRAM` 자동 해제 · CPU `Supertonic 3` 폴백), `Kling 4.5 Preview / 4.0 / 4.0 Flash` 연속 멀티샷, `FFmpeg` 단일 패스 마스터링 |
| **Frontend** | `https://github.com/tjgksmf1012/AI-video-production-frontend` | Next.js 16 (App Router), React 19, TypeScript, Tailwind CSS v4, Radix UI, Vitest (`45/45` 통과) |
| **Frontend 미리보기** | https://admission-shorts-studio.vercel.app | Vercel 자동 배포 |

---

## 버전 관리 정책 및 변경 이력 (SemVer `v1.1.0`)

> **버전 규칙 (`MAJOR.MINOR.PATCH`)**: 과제 목표 1차 완성 = **`v1.0.0`** · 주요 기능/마일스톤 = **2자리(`0.Y.0`, `1.Y.0`)** · 소규모 품질 패치/수정 = **3자리(`1.0.Z`)**. 전체 상세 이력은 [`CHANGELOG.md`](./CHANGELOG.md) 참고.

| 버전 | 날짜 | 구분 | 핵심 내용 |
| :---: | :---: | :---: | --- |
| **`v1.1.0`** | 2026-12-29 | 기능 확장 (2자리) | **현재 운영 버전** — 요청별 영상 AI 모델 4종 선택(`Kling 4.0 표준` / `4.0 Flash -40%` / `4.5 초안 480p -58%` / `4.5 Preview 1080p`), DB `V18` 마이그레이션, 실시간 유닛·예상 제작비·예산 가드 연동 |
| **`v1.0.5`** | 2026-12-29 | 패치 (3자리) | 방송 성우 TTS RTX 4090 GPU `Qwen3-TTS 1.7B`(`Sohee`/`Ryan` 감정 연출 · 유휴 `0 MiB VRAM` · CPU 폴백) 업그레이드, BGM 덕킹·보이스 EQ 자연화, `Kling 4.5 Preview`(`kling-4.5-preview` `/image-to-video`·45초·1080p) 정식 지원 |
| **`v1.0.4`** | 2026-12-29 | 패치 (3자리) | 학과 추천 4장 내 신축 기숙사(열정관 `FACILITY`) 자동 포함·강제 매칭, 방안 B 학과 DNA/실습 액션 강화(`#37 60→71점`), 매력도 심사 객관화, 전 시스템·산출물 SemVer 통일 |
| **`v1.0.3`** | 2026-12-29 | 패치 (3자리) | Pre-Flight 스토리 강화 단조 비하락(Non-Regression) 가드(뷰티 페르소나 `60→82점`), 인접 컷 어미 반복 차단, `'~해?'` 존댓말 교정 |
| **`v1.0.2`** | 2026-12-29 | 패치 (3자리) | 한국어 반말(`~할까?`/`~보자!`)·말줄임표 자동 교정 + 14개 학과 영문 약어(`3D/AI/VR/CAD/PLC/CPR` 등) Supertonic 3 발음 정규화 |
| **`v1.0.1`** | 2026-12-29 | 패치 (3자리) | 시네마 무테두리 흰 자막 기본화, 방안 B 메타 지문·따옴표 제거, `CAMPUS_EXTERIOR` 가짜 영문 간판 생성 차단 |
| **`v1.0.0`** | 2026-12-29 | **1차 정식 완성** | **과제 목표 범위 1차 완성** — 교내 RTX 4090 실서버 10컨테이너 통합 배포, 30초 6컷 플래그십(`#45`)·무료 리마스터(`#38`)·9:16 RVM 변환 검증 및 최종 산출물 5종 완결 |
| `v0.5.0` | 2026-12-28 | 마일스톤 (2자리) | `Remotion` VP8 LRU 캐시(5.7배 가속)·`RVM` 9:16 리프레임·`MMAudio` Foley·`Supertonic 3` 성우·14개 학과 DNA·Pre-Flight 심사(`V14~V17`) |
| `v0.4.0` | 2026-12-23 | 마일스톤 (2자리) | RTX 4090 GPU `whisper.cpp` CUDA(`0.27s`)·`MusicGen` AI BGM·공식 사진 6중 정제·버전 스냅샷(`V8~V13`)·중간 시연 |
| `v0.3.0` | 2026-12-16 | 마일스톤 (2자리) | Kling 4.0 실연동·연속 멀티샷·5초 슬라이스·방안 A/B 재촬영·보안/비용 원장(`V6~V7`)·18라운드 QA |
| `v0.2.0` | 2026-12-09 | 마일스톤 (2자리) | 포털 `SC-01~SC-08`·백엔드 코어 REST API·Ollama 10항목 코치·권한 매트릭스(`V2~V5`)·중간 설계 확정 |
| `v0.1.0` | 2026-12-02 | 마일스톤 (2자리) | 초기 기획·AI 모델 비교·PostgreSQL 16 스키마(`V1` 17테이블)·화면설계 와이어프레임 확정 |

<details>
<summary>세부 개발 스프린트 기록 (2026-12-04 ~ 12-24 원문 보존)</summary>

| 날짜 | 내부 기록 | 핵심 내용 |
| --- | --- | --- |
| 2026-12-24 | **`v4.1 ~ v4.1.2` (9:16 세로 쇼츠 안전 존 · 의상 전환 아크 · 발화 밀도 · S08 9종 엔진 진단)** | **YouTube Shorts / Instagram Reels `9:16 (1080×1920)` 완벽 대응 및 실운영 복원력 고도화 (`V1`~`V15` 무변경, 추가 유료 API `$0`)** — ① **`9:16` 크로스플랫폼 공식 세이프존 전면 적용**(Remotion 5종 `StudioFrame`/`NeonPop`/`CinemaTrailer`/`RelayGame`/`EndingCard` 상단 UI·하단 채널 바 회피 및 세로 `sideCard` 수평 충돌 해소 · `EndingCard` 단줄 브랜드 배지 · ASS 자막 `176/176/450` 대칭 중앙 정렬 · AI 워터마크 단변 기준 `24px` 보정) · ② **중반/엔딩 컷 발화 밀도 보정 & 방송 컴프레서(`2.6:1`)**(5~10자 초단문 자동 확장 + `+0.3s` 즉각 발화 + 3안 핵심 숫자·학과명 필수 보존으로 `LRA 20.9 LU → 8.5 LU` 대폭 안정화) · ③ **스토리 연계 전공 실습복 변신 아크(`resolvePracticeAttireArcNote`)**(1컷 사복 → 2·3컷 무로고 셰프복/네이비 소방 안전조끼 매치컷 변신 실연동 검증 `#40`) · ④ **S08 RTX 4090 무료 스튜디오 엔진 실시간 `/health` 진단(`studio.*`)** 신설(`Remotion`·`RVM`·`MMAudio`·`Vision+수험생 QA`·`1080p CAS`·공모전 프리셋 4종) · ⑤ **Kling 해외 CDN 다운로드 3회 자동 재시도** + 소방/실전/팀워크 TVCF 헤드라인 정제 (**205/205 JUnit + 44/44 Vitest 통과**) |
| 2026-12-24 | **`v4.0 ~ v4.0.2` (공모전 대상급 스토리 · 13개 학과 DNA · 수험생/심사위원 냉정 QA)** | **"아나운서 정면 낭독" 탈피 및 공모전 수상작급 대학 홍보영상 엔진 완결 (`V1`~`V15`, 추가 유료 API `$0`)** — ① **`CnsuDepartmentDnaCatalog`** 신설(충남도립대 전 13개 학과 팩트·수험생 공감 훅·시그니처 행동 액션·무지 복장·진로 선망 DNA 자동 주입 · 사용자 지정 컷 핵심내용 보호) · ② **`L-Cut Action-VO` 하이브리드 영화 연출**(첫 컷 공감 훅 + 중반 전공 몰입 액션 보이스오버 L-Cut + 엔딩 미소 · `2027→이천이십칠`/`0원→영원` Kling 발음 전용 보정 · 상의 로고/자수 차단) · ③ **`V15__contest_story_presets.sql`** 공모전 대상형 20초 4컷 프리셋 4종(컴공·호텔조리·자치행정·소방안전) 추가 · ④ **`VisualFrameQaService` 2단계 수험생·공모전 심사위원 냉정 평가(`viewerAppeal`)** 신설(5대 매력도 지표 100점 + 고3 솔직 한줄평 + 공모전 심사평 + `v2` 2차 개편 자동 주입) · ⑤ **`CinemaTrailer v4.0`** 얼굴 보호(Face-Safe) 우상단 에디토리얼 챕터 타이틀·확장 골드 헤어라인 + 연속 헤드라인 중복 방지 (**204/204 JUnit + 43/43 Vitest 통과**) |
| 2026-12-24 | **`v3.0 ~ v3.1.2` (시네마 마스터링 · RVM 아트디렉터 · MMAudio Foley)** | **추가 유료 API `$0` 상업 TVCF 시네마 마스터링 완결 (`V1`~`V14` 무변경)** — ① 원패스 **시네마 색보정 LUT 5종**(`clean_campus`/`warm_golden`/`cinema_2383`/`vibrant_pop`/`none`) + 35mm 필름 그레인 + **`720p→1080p` Lanczos+CAS 무료 마스터링** (원본 영상에만 선적용해 Remotion/ASS 텍스트 선명도 100% 보존) · ② **방송 성우 EQ(`85Hz HPF`·`2.8kHz 명료도`·`6.8kHz 디에서`·`2.2:1 컴프레서`)** + 실키 핑크노이즈 라이저 + `0.45s` `qsin` 페이드아웃 · ③ **가변 상업 리듬(`10s: 3.2/6.8s`, `15s: 3/6/6s`, `30s: 3/5/5.5/6/5.5/5s`)** + 첫 2초 인물 클로즈업 훅(B안) + 실습실 모니터 전원 ON 연출 + `scdet` 실측 컷 보존 · ④ **Remotion v3** (`1080p` 비례 스케일링 · 숫자 카운트다운/업/연도 오도미터 · `10Hz` 오디오 반응형 펄스 바 · `0.16s` 광학 라이트리크 전환) + **RVM 아트디렉터 자동 배치**(인물 머리 가림률 `>=22%` 컷은 우상단 에디토리얼 카드로 자동 전환) · ⑤ 학교 RTX 4090 로컬 **`MMAudio`(`small_44k`) 44.1kHz Foley 워커**(`docker/mmaudio-worker`, 유휴 `0 MiB VRAM` + Ollama VRAM 자동 핸드셰이크 + 스마트 Foley 게이팅: 토킹 TVCF는 히스 없는 스튜디오 음향 유지, 비발화 B-roll은 `mode=visual` 현장음 자동 합성) (**200/200 JUnit + 43/43 Vitest 통과**) |
| 2026-12-24 | **`v2.2` (TVCF 스튜디오 품질 고도화)** | **방송급 TVCF 3-Layer 모션그래픽(`NeonPop`/`StudioFrame`/`RelayGame`/`CinemaTrailer`) + RTX 4090 로컬 `$0` AI 품질 파이프라인 완결 (`V1`~`V14`)** — ① `Ollama qwen2.5:14b`(24GB VRAM 권장) 업그레이드 + 2인 대화 남/여 화자 교대(`122Hz` 남 ↔ `210Hz` 여 실측) 및 A/B/C 시안 차별화·조사 짤림 자동 재작성 · ② FFmpeg `scdet` 시각 컷 전환 정밀 동기화 + `whisper.cpp` 프롬프트 조기종료 자동 복구 & 숫자 발음(`0원↔영원`) 정규화 · ③ RTX 4090 `RVM` 인물 분리 매트(4-연결 노이즈 제거·컷 리셋) + `Remotion` 4코너 안전영역(`NeonPop`/`StudioFrame`) 및 애니메이션 골드 엔딩카드·차임 · ④ `MusicGen` GPU HTTP/1.1 실연동(`2.6~3.9s`) + 방송 `sidechaincompress` 자동 덕킹(`-16 LUFS`) · ⑤ `qwen2.5vl:7b` 컷별 단독 Vision QA(`$0` · 온디맨드 재검수 + Video-Aware v2 수정 컨텍스트 자동 주입) · ⑥ 공식 실습실 사진(`cnsu-game-lab.jpg`) 책상 음료·잡동사니 완전 정제 및 조사 제거 TVCF 헤드라인 추출기 (**191/191 JUnit + 43/43 Vitest 통과**) |
| 2026-12-22 | **`정식 v1.0`** | **정식 `v1.0` 릴리스 · 영상 내 깨진 텍스트·현수막 4계층 차단 · 기본 배경음악 `'배경음악 없음'`(Kling 네이티브 BGM) 전환 (`V1`~`V12` 무변경)** — 공식 실습실 사진 2종(`cnsu-iot-lab.jpg`, `cnsu-game-lab.jpg`) 현수막·스크린 텍스트 제거 + `stripForbiddenOnScreenText` 및 간판 유발 프롬프트 제거 + 화면 밖 나레이션 자동 인식 · 기본 `bgmPreset=NONE` 시 Kling `no background music` 제거(별도 분위기 선택 시에만 `MusicGen` 믹싱) + 5초 부분 재생성 `0.3s acrossfade`/`dynaudnorm` 평탄화 + Whisper/적응형 `-19dB` 자막 싱크 보강 (**171/171 JUnit + 50/50 Vitest = 221건 PASS**) |
| 2026-12-22 | `BE v2.36 / FE v2.42` | **프롬프트 맞춤 AI 배경음악(`MusicGen` GPU `$0` 작곡 · 3단계 폴백) + `V11`~`V12` 프리셋별 맞춤 사진(최대 6장) 관리 구축 (`V1`~`V10` 무변경)** — 학교 RTX 4090 `cnsu-shorts-musicgen`(`docker/musicgen/`, `facebook/musicgen-small` FP16 · 15초 4.2초 / 30초 7.9초) 연동 + `BgmAssetResolver` 3단계 파이프라인(선택 분위기 유지 + `Ollama` 음악 디렉터 + `MusicGen` 고유 작곡 · SSRF/25MB 제한 · 18종 변주 폴백) · `V11`~`V12`(`preset_photos_json`) 및 `AdminScenarioPresetService` 프리셋별 사진 CRUD(공식 사진함+PC 업로드 · 고아 정리/삭제 보호) · 프론트 S08 사진 편집기·S03 프리셋 사진 분리 적용·진단 표시 (**171/171 JUnit + 50/50 Vitest = 221건 PASS**) |
| 2026-12-22 | `BE v2.35 / FE v2.41` | **실무 중심 `S07 영상 보관 · 배포` 재정비 + 심층 보안·동시성·메모리 감사 완료 (`V1`~`V10` 무변경)** — 프론트엔드 `v2.41`에서 유튜브·SNS·공식 홈페이지 업로드용 MP4 · 자막(`.srt`) · AI 고지 포함 업로드 문구 보관함을 전면화하고 홈페이지 직접 삽입 링크/`<iframe>`는 선택 기능으로 분리 · 백엔드 `v2.35`(Whisper SSRF/BoundedHttpReader · 저메모리 스마트 썸네일 · 재비공개 서명 세대 · 유니코드 자막/화자 · 프리셋 원자 처리) 연동 유지 (**171/171 JUnit + 49/49 Vitest = 220건 PASS**) |
| 2026-12-22 | `BE v2.34 / FE v2.39` | **학교 서버 RTX 4090 GPU `whisper-server`(`0.27초/$0`) 연동 · 스마트 썸네일 추출 · 매일 자동 백업 · 12/24 공식 산출물 4종(`v2.39`) 완성** — `SubtitleTimingAlignerService` Tier 1a 로컬/Docker GPU Whisper HTTP API(`APP_WHISPER_API_URL` + SSRF 방어 + 15초 헬스 캐시) 추가(RTX 4090 실측 `271ms`) · `FfmpegVideoComposerService` `thumbnail=n=75` 스마트 대표 프레임 추출 및 `PipelineJobWorker` 최신 버전 썸네일 DB 반영(`COALESCE(?, thumb_image_url)`) · 학교 서버 매일 `03:15 KST` DB+미디어 자동 백업 구축 · 12/24 제출용 보고서(DOCX/PDF)·기능명세서(XLSX)·발표자료(PPTX) 4종 신규 제작 (**171/171 JUnit + 46/46 Vitest = 217건 PASS**) |
| 2026-12-22 | `v2.34` ~ `v2.38` (FE 중심 · 문서/주석 동기화) | **백엔드 전 파일(189개) 한글 구조 주석 완비(`0659016`) + 프론트엔드 5차 연속 심층 QA·성능/접근성 대수술(`v2.34`~`v2.38`, Vitest **45/45**) 및 양 저장소 문서 전수 최신화** — 백엔드 REST API·DB 스키마(`V1`~`V10`, 62 APIs, **170/170 JUnit 통과**) 무변경 유지 · 프론트엔드 6슬라이스 컨텍스트 분리 + 불변 액션 프록시 + `NotificationBell` 분리 · S08 5탭(`진단 · 이력`) · `LOCKED` 계정 즉시 비활성화 수정 · 검수실 경량 Sticky 플레이어 + 하단 2열 참조 영역 · `/shorts/[id]?embed=1` 임베드 플레이어 · `rem` 폰트 전면 정규화 |
| 2026-12-21 | `v2.33` | **전 화면 IA·논리 일관화 및 `highlight_yellow` 4계층 통일 대정비** — GNB `검수실`을 `제작 현황`(검수 대기 배지+6단계 1줄 칩)으로 통합 · `일정 알림·초안 예약`을 S08 `입시 일정 · 예약` 탭으로 이관 · `highlight_yellow`를 스튜디오·검수실·공개뷰어·FFmpeg MP4 전부 노란 박스(`#FACC15`+`#111827`)로 통일 · `10초(2컷)` 프롬프트 핵심포인트 보존 · `REQUESTER.reviewVideo` 자체승인 잠금 · 로그 정제 (`V1`~`V10` 100% 무변경 · **170/170 JUnit 통과**) |
| 2026-12-21 | `v2.32` | **`V10` 5초 간격 길이(`10·15·20·25·30초`) 확장 및 스튜디오 UX 대정비** — `V10__duration_5sec_steps_and_preset_defaults.sql`로 `10·15·20·25·30초`(2~6컷) 지원 및 기본 프리셋 `auto_official_photos = FALSE` 전환(스토리/사진 역할 분리) · 스튜디오 가로 슬라이더·자막 색상 미리보기 드롭다운·`표준 (720p)` 표기·우측 패널 다이어트 (`V1`~`V9` 100% 무변경) |
| 2026-12-21 | `v2.31` | **`V8` 버전별 시나리오 스냅샷(`planSnapshot`)·화자(`speaker`) 풀스택 연동 + `V9` 관리자 시나리오 프리셋 DB CRUD** — `V9__scenario_presets.sql` (`scenario_presets` 테이블 + 기본 7종 시드) 및 `/api/v1/admin/scenario-presets` CRUD · 2인 대화 시 `"수험생"`/`"선배"` 화자 자동 배정 및 자막 수정 시 공백→`null` 정규화(`V8` 체크 제약 준수) · S06 버전별 시나리오 스냅샷 비교 (`V1`~`V8` 100% 무변경) |
| 2026-12-16 | `v2.26` ~ `v2.30` | **연속 Round 9~18 심층 QA·2차 회귀 감사 142건 전수 해소** — 문서 PDFBox 글리프 폭주 OOM 차단·DOCX/HWPX XML 전용 상한·MS949/UTF-16LE BOM 한글 `.txt` 복구 · 사전서명 업로드 토큰 단조 시계 즉시 폐기(비밀번호 초기화·변경 후 재활성화 차단) · 전역 JSON `\u0000` NUL `400` 차단(`JacksonNullByteGuardConfig`) · 고아 업로드 MVCC 직렬화 · FFmpeg/ffprobe 경화(단일 클립 `apad/atrim`, 엔딩카드 비율 보존, 꼬리 링 버퍼·프로세스 트리 정리) · `MediaUrlSigner` Fail-Closed · `AutoTrigger`/`AdminPolicy` 비관적 락 · 연속 마스터 재사용·컷 업서트·자막 싱크 클램핑 (`V1`~`V7` 무변경) |
| 2026-12-15 | `v2.20` ~ `v2.25` | **5-페르소나 UX 대수술 및 Round 1~8 풀스택 QA 하드닝** — 비인증 공개 목록 API(`GET /api/v1/public/publications`) 및 `publicationId` 폴백 · 검수자(`REVIEWER`) `GET /api/v1/publications` 읽기 전용 열람 · CORS `HEAD` 메서드 허용 · HTTP 응답 스트리밍 데드라인(`BoundedHttpReader`) · AI 코치 교명(`충남대`→`충남도립대`) 자동 교정 · 권한·락 순서·JSON 파싱·SSR/OG 정합성 보강 |
| 2026-12-14 | `v2.19` | **30초 6컷 프롬프트 2,400자 잘림 원천 해소**(`[Voice]` 헤더 통합 + 6컷 균등 글자 예산 배분으로 6컷 엔딩 100% 보존) · **로컬 7B 대본 가드 4종**(임의 인명·미완성 조사·금지 화면 글자 제거 · 2인 화자 남/여 목소리 강제 분리) · **`FFmpeg 9.1` 내장 `whisper.cpp` GPU 정밀 싱크(`queue=10` 14.5초 · 대본 의미 정렬 · 자동 발음 검수) + `v2` 길이 보정** · **2.5초 공식 대학 그래픽 엔딩카드(`$0` 토글 · `V1`~`V7` 무변경)** |
| 2026-12-14 | `v2.18` ~ `v2.18.1` | **4종 시나리오(반전/체험 × 1인 독백/2인 대화) 실측 고도화** · **주인공 외형 자동 유지(`@ref_2`/`@ref_char`, 복장 변경 인식) + `1차→2차` 반복 수정(방안 A+B)** · **`자막 없음(none)` 및 무료 음성 싱크** · **학교 리눅스 SSH·PostgreSQL(SQL) 설치 가이드(`docs/sql/README.md`) · `720p` vs `1080p` 실연동 소비량 로그 · 대표님 30분 시연 대본(`docs/09`)** |
| 2026-12-13 | `v2.17` | **Kling 4.0 연속 멀티샷 생성(`KLING_CONTINUOUS_MODE=true`)으로 5초 끊김 원천 해소** (`kling-4.0` 최대 30초 1편 · `kling-4.0-flash` 30초 시 15초×2막 + 최대 10장 `@ref` 다중 참조) · **`V7` 원본 영상 추적(`pipeline_jobs.source_task_id`/`source_video_key`/`source_duration_sec`) + FFmpeg 5초 슬라이스 분할**로 S06 구간별 `$0` 부분재생성 100% 호환 · **스토리 시나리오(캠퍼스 드라마형) 모드** 및 S08 연속 멀티샷 진단 |
| 2026-12-12 | `v2.16.1` ~ `v2.16.2` | **13·14차 자율 적대적 풀스택 QA 46건 전수 패치** — `V6` 업로드 소유권(`uploaded_media`)·삭제 불가 월간 비용 원장(`ai_cost_ledger`), URL 경로 정규화(`RequestPathNormalizer`)·프록시 범위 축소(`APP_TRUSTED_PROXY_REGEX`)·presign 분당 20회 제한, BCrypt 72바이트 500 차단, WebP/PNG/DOCX 파서 하드닝, MP4 힙 스트리밍·고아 파일 24시간 자동 정리·디스크 200MB 하한, Kling 알 수 없는 오류 이중 과금 차단, Step 1→2 업로드 사진 보존·`/clarify` 단일 호출 보장 |
| 2026-12-12 | `v2.16` + PR #6·#7·#8 통합 | **30초(6컷) 기본화 · 충남도립대 공식 실사 4장 내장 · Kling 4.0 다중 참조(`@ref_1` 장소 + `@ref_2` 인물)** · `V5` 사진 역할/설명 코치 연동 · **핵심 내용 컷별 순서 배정 · 1컷 무인 캠퍼스 · 첫 1초 대사 동기화 · 컷 3병렬 생성 · Kling 작업 ID 이어받기 · S08 `/kling-quota` · 90초 타임아웃 · `V3` 15분 잠금 자동해제 · `V4` 토큰 무효화 영속화** |
| 2026-12-12 | `v2.15` ~ `v2.15.2` | **Kling 4.0 / 4.0 Flash 공식 글로벌 API(`api-singapore.klingai.com`, Bearer 키, `/omni-video`, `GET /tasks`) 전환** · Kling 4.0 Flash 풀 E2E 실연동 검증 · 11차 풀스택 QA 22건 전수 패치 (HMAC 서명 오라클·`-raw.mp4` 차단, 초상권 서버 강제, 게시 내리기 `unpublish`, 테스트 `.env` 완전 격리) |
| 2026-12-10 | `v2.14.1` | RTX 4070(8GB) 1:1 실측 벤치마크로 **LG 한국어 특화 `exaone3.5:7.8b` 기본 로컬 LLM 확정** · `APP_LLM_MODE` 독립 스위치 분리 |
| 2026-12-09 | `v2.13` ~ `v2.14` | Google TTS 영구 제거(`Kling` 네이티브 음성 단일화) · 10항목 다중 턴 AI 프롬프트 코치 · HMAC 서명 미디어 URL · 무손실 EXIF/GPS 자동 제거 · MP4 관리자 전용 통제 & `V2` 역할별 체크박스 권한 매트릭스 · S06 컷별 수정 프롬프트(`cutPrompts`) |
| 2026-12-04 ~ 12-07 | `v2.0` ~ `v2.12` | S01~S08 전체 REST API 100% 완성 · `PipelineJobWorker` 비동기 워커 · D-n 자동 트리거/예약 배포 스케줄러 · PDF/DOCX/HWPX 텍스트 추출 · FFmpeg 클린 마스터(`-raw.mp4`) `$0` 자막 재합성 · Docker Compose 배포 패키지 |

- **자동 검증 현황**: 실제 PostgreSQL 통합·단위 테스트 전수 통과 (테스트 실행 시 `.env`와 자동 격리되어 외부 유료 Kling 호출 `0건` 보장).

</details>

---

## 로컬 테스트 빠른 시작 가이드 (처음부터 실행하기)

### 0. 사전 준비물 체크리스트

| 도구 | 필수 여부 | 권장 버전 | 용도 |
| --- | :---: | --- | --- |
| **Java (JDK)** | **필수** | **JDK 21** (Temurin / Corretto / Oracle) | Spring Boot 4.2 백엔드 실행 |
| **PostgreSQL** | **필수** | **16.x** (팀 통일 `16.16`, 16~18 호환) | DB 저장 *(Docker Desktop이 있으면 컨테이너로 1줄 실행 가능)* |
| **Ollama (로컬 GPU LLM)** | 선택 *(추천)* | 최신 버전 + `exaone3.5:7.8b` | `$0` 무료 프롬프트 코치·3안 6컷 기획 실연동 *(미설치 시 `stub` 모드로 무료 테스트 가능)* |
| **FFmpeg + 한글 폰트** | 선택 *(실합성 시 필수)* | FFmpeg 7+ (`whisper-gpu` 정밀 싱크 시 **FFmpeg 9.1+ `--enable-whisper`**) · `malgun.ttf` / `Noto Sans CJK` | 컷 연결(`xfade`)·BGM 믹싱·한글 자막·엔딩카드·AI 표기 워터마크·무료 음성 싱크 합성 |
| **Node.js** | 프론트 연동 시 | **Node.js 20 LTS** 이상 | Next.js 16 프론트엔드 실행 |

---

### 1단계: 로컬 GPU LLM (`Ollama` + `exaone3.5:7.8b`) 설치 및 실행

> GPU가 없거나 가볍게 UI/API만 먼저 보고 싶다면 이 단계를 건너뛰고 [4단계 모드 A(`stub`)](#4단계-env-작성-테스트-목적별-3가지-모드-중-선택)로 바로 실행해도 됩니다.

#### 1) Ollama 설치
- **Windows (PowerShell)**:
  ```powershell
  winget install Ollama.Ollama
  ```
  *(또는 https://ollama.com/download 에서 설치 프로그램 다운로드)*
- **macOS (Apple Silicon 권장)**:
  ```bash
  brew install ollama
  ```
- **Ubuntu / Linux**:
  ```bash
  curl -fsSL https://ollama.com/install.sh | sh
  ```

#### 2) 한국어 특화 기본 모델(`exaone3.5:7.8b`) 다운로드
RTX 4070(VRAM 8GB) 실측 벤치마크에서 한국어 코칭·3안 차별화·한자 미혼입 1위로 선정된 모델입니다(약 4.8 GB).
```bash
ollama pull exaone3.5:7.8b
```
- **하드웨어별 권장 모델 가이드**:
  - **NVIDIA GPU VRAM 8GB 이상 / Apple Silicon RAM 16GB 이상 (권장)**: `exaone3.5:7.8b` *(기본값 · 턴당 7~10초, 3안 생성 25~40초)*
  - **2순위 대안 모델**: `ollama pull qwen2.5:7b` 후 `.env`에 `APP_LLM_MODEL=qwen2.5:7b` 지정
  - **외장 GPU가 없는 저사양 노트북**: CPU 추론은 90초 타임아웃을 넘길 수 있으므로 `.env`에 `APP_LLM_MODE=stub`으로 테스트하거나, 가벼운 모델(`ollama pull exaone3.5:2.4b` + `APP_LLM_MODEL=exaone3.5:2.4b`)을 사용하세요.

#### 3) 로컬호스트 전용 안전 실행 및 동작 확인
보안상 Ollama가 외부 네트워크에 열리지 않도록 반드시 **`127.0.0.1:11434`**에 바인딩하고, 30초 6컷×3안(총 18컷) + 실사 사진 4장 설명이 안정적으로 들어가도록 **`OLLAMA_CONTEXT_LENGTH=8192`** 지정을 권장합니다.
- **Windows (PowerShell)**:
  ```powershell
  $env:OLLAMA_HOST = "127.0.0.1:11434"
  $env:OLLAMA_CONTEXT_LENGTH = "8192"
  ollama serve
  ```
  *(이미 Windows 트레이에 Ollama가 자동 실행 중이라면 트레이 종료 후 위 명령으로 재기동하거나 시스템 환경변수에 `OLLAMA_CONTEXT_LENGTH=8192`를 등록하세요.)*
- **macOS / Linux**:
  ```bash
  OLLAMA_HOST=127.0.0.1:11434 OLLAMA_CONTEXT_LENGTH=8192 ollama serve
  ```
- **정상 작동 확인** (새 터미널에서 실행):
  ```bash
  curl http://127.0.0.1:11434/api/tags
  ollama list
  ```
  `exaone3.5:7.8b`가 목록에 보이면 완료입니다. 추론 중 `ollama ps`를 치면 `100% GPU` 적재 여부도 확인할 수 있습니다.

---

### 2단계: FFmpeg & 한글 폰트 설치 (선택 · 실영상/자막 합성용)

자막 소각(`libass`), 컷 연결(`xfade`), 썸네일 추출을 실제로 테스트하려면 FFmpeg를 설치합니다.
- **Windows (PowerShell)**:
  ```powershell
  winget install Gyan.FFmpeg
  ```
  설치 후 새 터미널에서 `ffmpeg -version`을 확인하고, `.env`에 Windows 기본 한글 폰트를 지정하세요:
  ```env
  APP_FFMPEG_BINARY=ffmpeg
  APP_FFMPEG_FONT_PATH=C:/Windows/Fonts/malgun.ttf
  ```
  *(PATH에 바로 안 잡히면 `where.exe ffmpeg`로 나온 전체 경로를 `APP_FFMPEG_BINARY`에 입력)*
- **macOS**:
  ```bash
  brew install ffmpeg
  ```
- **Ubuntu / Debian**:
  ```bash
  sudo apt update && sudo apt install -y ffmpeg fonts-noto-cjk
  ```

---

### 3단계: PostgreSQL 데이터베이스 준비 *(학교 리눅스 SSH 설치·SQL 상세 가이드: [`docs/sql/README.md`](./docs/sql/README.md))*

테이블(`V1`~`V10`, 앱 테이블 20개 [`V1` 핵심 17 + `V6` 보안·비용 2 + `V9` `scenario_presets` 1] + Flyway 이력 1개 + `V8` 뷰 1개 `request_scenes`)은 서버 실행 시 **Flyway가 자동으로 생성**합니다. 빈 데이터베이스(`shortsapi`)만 만들어 두면 됩니다.
- **학교 리눅스(Ubuntu) SSH 통합 서버 · 공용 DB(`shorts-db`) 구축** 시 PostgreSQL 16 설치 · SSH 터널(`127.0.0.1:15432`) · `psql` 수동 SQL 적용 · `V11` 협업 규칙 · 백업/복구는 **[`docs/sql/README.md`](./docs/sql/README.md)**, **[`docs/sql/DB_SSH_QUICKSTART.md`](./docs/sql/DB_SSH_QUICKSTART.md)**, **[`docs/05_학교서버_배포_및_운영_가이드.md`](./docs/05_학교서버_배포_및_운영_가이드.md)**를 그대로 따라 하세요.

- **방법 1) 로컬 PostgreSQL 16 직접 사용**:
  ```sql
  CREATE DATABASE shortsapi;
  ```
- **방법 2) Docker로 PostgreSQL만 10초 만에 띄우기 (설치 없이 깔끔하게 테스트)**:
  ```bash
  docker run -d --name cnsu-postgres \
    -e POSTGRES_DB=shortsapi \
    -e POSTGRES_USER=postgres \
    -e POSTGRES_PASSWORD=postgres \
    -p 127.0.0.1:5432:5432 \
    postgres:16.16-alpine
  ```

---

### 4단계: `.env` 작성 (테스트 목적별 3가지 모드 중 선택)

프로젝트 루트의 [`.env.example`](./.env.example)을 `.env`로 복사한 뒤 목적에 맞게 채웁니다. (`.env`는 `.gitignore` 처리되어 Git에 절대 올라가지 않습니다.)

```bash
cp .env.example .env
```

#### 테스트 모드 비교표

| 모드 | `APP_AI_MODE` | `APP_LLM_MODE` | 필요한 것 | Kling 과금 | 추천 대상 |
| --- | :---: | :---: | --- | :---: | --- |
| **모드 A (완전 무료 스텁)** | `stub` | `stub` | Java 21 + PostgreSQL | **`0원`** | GPU·Ollama 없이 화면·권한·CRUD·배포 흐름만 빠르게 확인 |
| **모드 B (로컬 LLM 실연동 · ⭐ 추천)** | `stub` | `live` | + Ollama(`exaone3.5:7.8b`) | **`0원`** | **팀원 로컬 개발/QA 표준** — 실제 AI 프롬프트 코치·30초 6컷 3안 생성 검증 + 과금 0원 |
| **모드 C (풀 실연동 · Kling 실영상)** | `live` | `live` | + `KLING_API_KEY` + FFmpeg | **실제 유닛 차감** | 최종 실영상 품질 확인 *(테스트 시 `KLING_MODEL=kling-4.0-flash` 권장)* |

#### 복붙용 `.env` 예시 (⭐ 팀원 로컬 QA 추천: 모드 B — 로컬 Ollama 실연동 + 0원 안전 모드)

```env
PORT=8080
DB_URL=jdbc:postgresql://localhost:5432/shortsapi
DB_USERNAME=postgres
DB_PASSWORD=postgres

# 반드시 32자 이상의 임의 문자열 입력 (비우면 서버 재시작 시 로그인 풀림)
JWT_SECRET=local-dev-jwt-secret-please-replace-with-32plus-chars-2026

# 최초 1회 개발용 계정 4개 자동 생성 (운영 서버에서는 반드시 false!)
# APP_SEED_PASSWORD를 비워두면 안전한 임의 비밀번호가 서버 콘솔에 1회 출력됩니다.
APP_SEED_ENABLED=true
APP_SEED_PASSWORD=MyLocalDevPass2027!

# AI 모드: 영상은 무료 스텁(0 Units), 프롬프트 코치·3안 기획만 실제 로컬 Ollama 사용
APP_AI_MODE=stub
APP_LLM_MODE=live
APP_LLM_PROVIDER=ollama
APP_LLM_BASE_URL=http://127.0.0.1:11434/v1
APP_LLM_MODEL=exaone3.5:7.8b
APP_LLM_TIMEOUT_SECONDS=90

# (선택) 모드 C 실영상 생성 시에만 APP_AI_MODE=live 로 바꾸고 아래 키 입력
KLING_API_KEY=
KLING_BASE_URL=https://api-singapore.klingai.com
# 저비용 QA: kling-4.0-flash (720p 0.6 Units/초) | 본제작: kling-4.0 (720p 1.0 / 1080p 1.5 Units/초)
KLING_MODEL=kling-4.0-flash
KLING_CONTINUOUS_MODE=true

# FFmpeg 한글 자막 · 무료($0) 음성 싱크 자동 정렬 (whisper-gpu 사용 시 FFmpeg 9.1+ 필요)
# APP_FFMPEG_BINARY=ffmpeg
# APP_FFMPEG_FONT_PATH=C:/Windows/Fonts/malgun.ttf
APP_SUBTITLE_AUTO_ALIGN=true
# APP_FFMPEG_WHISPER_MODEL=models/whisper/ggml-small.bin
# APP_WHISPER_USE_GPU=true

# (운영 서버 선택) 리버스 프록시 신뢰 대역 및 외부 공개 Origin
# APP_TRUSTED_PROXY_REGEX=^(127\.0\.0\.1|::1|10\..*|172\.(1[6-9]|2[0-9]|3[0-1])\..*|192\.168\..*)$
# APP_PUBLIC_API_ORIGIN=http://<학교서버_IP>:8080
```

> **주의 (시드 비밀번호 보안 규칙)**: `APP_SEED_PASSWORD`를 비워 두거나 공개 기본값(`cnsu2027!`)을 그대로 쓰면 보안 정책에 따라 **일회성 무작위 비밀번호가 자동 생성되어 서버 시작 로그에 1회 표시**됩니다. 로컬에서 원하는 비밀번호로 고정하려면 위 예시처럼 `APP_SEED_PASSWORD`에 다른 8자 이상 비밀번호를 직접 지정하세요.

---

### 5단계: 백엔드 서버 실행 및 헬스체크

- **macOS / Linux**:
  ```bash
  ./gradlew bootRun
  ```
- **Windows (PowerShell)**:
  ```powershell
  .\gradlew.bat bootRun
  ```
- **정상 기동 확인**:
  ```bash
  curl http://localhost:8080/api/v1/health
  # {"status":"UP","service":"shortsapi","timestamp":"..."} 응답이 나오면 성공!
  ```
- **최초 시드 계정 4개** (`users` 테이블이 비어 있고 `APP_SEED_ENABLED=true`일 때 자동 생성):
  - 관리자(`ADMIN`): `admin@cnsu.ac.kr`
  - 요청자(`REQUESTER`): `requester@cnsu.ac.kr`
  - 검수자(`REVIEWER`): `reviewer@cnsu.ac.kr`
  - 잠김 테스트 계정(`LOCKED`): `daeun@cnsu.ac.kr`
  *(비밀번호는 `.env`의 `APP_SEED_PASSWORD` 또는 서버 시작 로그에 1회 출력된 랜덤 비밀번호)*

### 6단계: 프론트엔드 연결해서 브라우저로 테스트하기

별도 터미널에서 프론트엔드 저장소(`AI-video-production-frontend`)를 클론해 실행합니다:
```bash
git clone https://github.com/tjgksmf1012/AI-video-production-frontend.git
cd AI-video-production-frontend
cp .env.example .env.local
npm install
npm run dev
```
프론트 `.env.local` 확인:
```env
NEXT_PUBLIC_API_BASE_URL=http://localhost:8080/api/v1
NEXT_PUBLIC_USE_MOCK=false
```
브라우저에서 **`http://localhost:3000`**에 접속 → 관리자 로그인 → **S08 시스템 설정 (`진단 · 이력` 탭 `?tab=diagnostics`)**에서 `AI · 서버 런타임 진단` 카드의 **`API v2.35`**(프론트 **`v2.41`**) · `대본 코치 (로컬 GPU): 연결됨` · `연속 멀티샷` · `자막 자동 정렬` (`Whisper GPU 정렬` 또는 `음성 구간 정렬`) · `FFmpeg` 상태를 확인한 뒤, **S03 새 영상 만들기**에서 **`10~30초` 5초 간격 슬라이더 + 자막 색상 미리보기 드롭다운 + 7종 시나리오 프리셋(스토리 전용) + 공식 사진함(4장)/캠퍼스 전경 빠른 담기 + 2.5초 공식 엔딩카드(무료) + 로컬 Ollama 기획 도우미**와 **S06 검수실**의 **`자막 · 엔딩카드 (무료)` / `영상 재생성 · 수정` 2탭(방안 A · 방안 B)**을 바로 체험해 볼 수 있습니다!

---

### Docker Compose로 한 번에 실행하기 (학교 서버 / Docker 사용자)

PostgreSQL 16.16 + Spring Boot + FFmpeg + Noto Sans CJK 한글 폰트가 컨테이너에 모두 내장되어 있습니다.
```bash
cp .env.example .env
# .env에 DB_PASSWORD, JWT_SECRET 등 필수값 입력
# 호스트 PC에서 돌고 있는 Ollama에 연결하려면 Docker용으로 아래 주소 사용:
# APP_LLM_BASE_URL=http://host.docker.internal:11434/v1

docker compose up -d --build
```
자세한 학교 상시 PC 운영·Cloudflare Tunnel 연결 절차는 [`docs/05_학교서버_배포_및_운영_가이드.md`](./docs/05_학교서버_배포_및_운영_가이드.md)를 참고하세요.

---

## 자동 테스트 & 빌드 검증

통합 테스트(`ApiTestSupport`)는 `app.ai.mode=stub`, `app.ai.llm.mode=stub`, 임시 업로드 폴더로 **`.env`와 완전 격리**되어 실행되므로, `.env`에 실제 `KLING_API_KEY`가 들어 있어도 테스트 중 유료 크레딧이 절대 소모되지 않습니다.

```bash
# macOS / Linux
./gradlew test bootJar --no-daemon

# Windows (PowerShell)
.\gradlew.bat test bootJar --no-daemon
```

---

## 자주 겪는 문제 해결 (Troubleshooting)

| 증상 | 원인 | 해결 방법 |
| --- | --- | --- |
| `JAVA_HOME is not set` 또는 Java 버전 오류 | 시스템 기본 JDK가 21이 아님 | JDK 21 설치 후 `$env:JAVA_HOME="C:\...\jdk-21"` 지정 또는 IntelliJ Project SDK를 21로 설정 |
| `504 AI_PROVIDER_TIMEOUT` 또는 2단계 코치·3안 생성 오류 | Ollama 미실행, 모델 미다운로드, CPU 추론 지연, 또는 기본 `4096` 컨텍스트 초과 | `ollama list`로 `exaone3.5:7.8b` 확인 → `OLLAMA_CONTEXT_LENGTH=8192` 설정 후 `ollama serve` 실행 → GPU가 없으면 `APP_LLM_MODE=stub` 또는 `exaone3.5:2.4b` 사용 |
| `cnsu2027!`로 개발용 계정이 로그인 안 됨 | `APP_SEED_PASSWORD`를 비우거나 공개 기본값을 넣으면 임의 비밀번호가 발급됨 | 서버 최초 시작 로그의 1회 표시 비밀번호를 확인하거나, 로컬 개발용으로 다른 비밀번호를 `APP_SEED_PASSWORD`에 지정 |
| `Port 8080 was already in use` | 8080 포트를 다른 프로세스가 점유 중 | 기존 Java 프로세스를 종료하거나 `.env`에서 `PORT=8081`로 변경(프론트 `.env.local`의 `NEXT_PUBLIC_API_BASE_URL`도 함께 변경) |
| 영상 자막이 네모(□□)로 깨짐 | Windows/Linux 한글 폰트 경로 미지정 | Windows는 `APP_FFMPEG_FONT_PATH=C:/Windows/Fonts/malgun.ttf`, Linux는 `fonts-noto-cjk` 설치 |
| Kling 호출 시 `KLING_API_KEY` 오류 | Kling 4.0에 구버전 AK/SK만 입력함 | Kling 개발자 콘솔(`kling.ai/dev`)에서 발급한 신규 Bearer API Key를 `KLING_API_KEY`에 입력 |

---

## 패키지 구조 & Flyway 마이그레이션

```text
kr.cnsu.shortsapi
├─ auth/         로그인·JWT 인증·비밀번호 변경·토큰 영구 무효화(TokenRevocationService)
├─ admin/        사용자 관리·입시 일정·시나리오 프리셋(AdminScenarioPresetController)·정책/역할 권한·감사 로그·시스템 런타임 진단 & Kling 잔여 유닛 조회(KlingAccountService)
├─ schedule/     입시 일정 마스터(AdmissionSchedule · AdmissionScheduleRepository 비관적 락)
├─ ai/           Ollama/OpenAI 호환 프롬프트 코치(10항목)·Kling 4.0 연속 멀티샷·Kling 네이티브 음성·FFmpeg 합성/엔딩카드·자막 자동 정렬(SubtitleTimingAlignerService)·3병렬 파이프라인 워커
├─ request/      S02 대시보드 · S03 3단계 스마트 제작(10~30초 2~6컷 · 공식 사진함 · 문서 추출) · S05 진행 · S06 검수·자막 교정·부분/2차 연속 재생성
├─ publication/  S07 즉시/예약 배포·게시 내리기(unpublish)·비인증 공개 목록/뷰어(/api/v1/public/publications/**)
├─ trigger/      S08 입시 일정 · 예약 탭 연계 D-n 자동 초안 생성 규칙(비관적 락) & 스케줄러
├─ notification/ 역할/사용자별 실시간 알림
├─ storage/      파일시스템 스토리지·클래스패스 공식 사진 로더·무손실 EXIF 제거·HMAC-SHA256 만료 서명 URL(Fail-Closed)·HTTP 206 Range 스트리밍·PDF/DOCX/HWPX/MS949·UTF-16LE 문서 추출
├─ audit/        전 도메인 감사 로그 기록
├─ user/         User 엔티티·Repository·개발용 시드 초기화(DevSeedUsersInitializer)
└─ common/       SecurityConfig·AccountEnforcementFilter·ApiRateLimitFilter(429)·RequestPathNormalizer·JacksonNullByteGuardConfig(\u0000 차단)·BoundedHttpReader·Enum 19종·전역 예외 처리
```

- **Flyway 마이그레이션 (`src/main/resources/db/migration/`, `V1` 17테이블 원형 불변)**:
  - `V1__init.sql` — 17개 기본 테이블 + 인덱스 + 초기 정책/2027 입시 일정 시드
  - `V2__system_policy_role_permissions.sql` — `system_policies.role_permissions_json` (S08 실시간 역할 권한 매트릭스)
  - `V3__users_locked_until.sql` — `users.locked_until` (5회 로그인 실패 15분 자동 잠금 해제)
  - `V4__users_token_cutoff.sql` — `users.tokens_revoked_before_ms` (서버 재시작 후에도 유지되는 토큰 무효화)
  - `V5__request_assets_scene_meta.sql` — `request_assets.scene_tag`, `description` (사진별 역할 태그·한 줄 설명 영속화)
  - `V6__security_and_cost_hardening.sql` — `uploaded_media`(직접 업로드 소유권·고아 파일 정리) · `ai_cost_ledger`(삭제 불가 월간 AI 비용 원장)
  - `V7__continuous_video_source_columns.sql` — `pipeline_jobs.source_task_id`, `source_video_key`, `source_duration_sec` (Kling 4.0 연속 멀티샷 원본 추적)
  - `V8__video_version_plan_and_dialogue.sql` — `public.request_scenes` 뷰 · `video_versions.plan_snapshot_json`(+ 자동 캡처 트리거 `trg_capture_video_version_plan`) · `ck_video_versions_cues`(화자 `speaker` 선택 컬럼 검증)
  - `V9__scenario_presets.sql` — `scenario_presets` 테이블 생성 + 충남도립대 기본 시나리오 프리셋 7종 시드
  - `V10__duration_5sec_steps_and_preset_defaults.sql` — `content_requests`/`auto_triggers`/`scenario_presets` 5초 간격 영상 길이(`10·15·20·25·30초`) 확장 및 기본 프리셋 `auto_official_photos = FALSE` 전환(스토리·사진 역할 분리)

---

## 주요 API 요약 (S01 ~ S08 전체 100% 구현)

### 인증 (S01)
| 메서드 | 경로 | 설명 |
| --- | --- | --- |
| `POST` | `/api/v1/auth/login` | `{ email, password, remember }` → `{ user, accessToken }` (7일 / 12시간, 5회 실패 시 15분 자동 잠금 `423 ACCOUNT_LOCKED`) |
| `GET` | `/api/v1/auth/me` | 현재 로그인 사용자 정보 |
| `POST` | `/api/v1/auth/change-password` | 비밀번호 변경 (`mustChangePassword=false`, 이전 토큰 영구 무효화 `V4`) |
| `POST` | `/api/v1/auth/password-reset-request` | 비밀번호 초기화 요청 (실제 계정일 때만 관리자 알림) |
| `POST` | `/api/v1/auth/logout` | 현재 세션 토큰 즉시 폐기 |

### 제작·코치·파이프라인·검수·배포 (S02 ~ S07)
| 영역 | 주요 엔드포인트 |
| --- | --- |
| **대시보드 · 알림** | `GET /api/v1/dashboard/summary`, `GET/PATCH /api/v1/notifications/**` |
| **요청 · 첨부** | `GET/POST/PUT /api/v1/requests`, `POST /{id}/duplicate`, `DELETE /bulk`, `POST /{id}/documents`, `POST /api/v1/uploads/presign`(초상권 동의 강제 + 무손실 EXIF 제거) |
| **AI 코치 · 3안 · 진행** | `POST /{id}/clarify`(10항목 코치 + 사진 동기화), `POST /{id}/proposals`(30초 6컷 자동 실사 매핑), `PATCH/POST /{id}/proposals/{pid}/select`, `GET /{id}/progress`, `POST /{id}/retry`, `POST /{id}/cancel` |
| **검수 · 자막 · 재생성** | `PATCH /{id}/versions/{v}/subtitles`(`$0` 클린 마스터 재합성 · `subtitleStyle`(4종 `none` 포함) · `autoAlignTiming` · `includeEndingCard`), `POST /{id}/review`(승인/반려 · 자가 승인 금지), `POST /{id}/regenerate`(방안 A `sceneNos`/`cutPrompts` · 방안 B `revisionPrompt`/`keepProtagonist`), `GET /{id}/versions/{v}/download`(기본 `ADMIN` 전용) |
| **배포 · 공개 뷰어 · 규칙** | `GET /api/v1/publications`(`ADMIN` 및 `reviewVideo` 보유 검수자 읽기 전용 열람), `POST /api/v1/publications`, `POST /{id}/cancel`, `POST /{id}/unpublish`, `GET /api/v1/public/publications`(비인증 공개 목록), `GET /api/v1/public/publications/{id}`(비인증 공개 뷰어 · `requestId`/`publicationId` 폴백), `/api/v1/triggers/**` |

### 시스템 관리 (S08 — 관리자 전용)
| 메서드 | 경로 | 설명 |
| --- | --- | --- |
| `GET/POST/PATCH` | `/api/v1/admin/users/**` | 사용자 관리 (`@cnsu.ac.kr` 전용, 계정별 1회용 `tempPassword` 자동 발급, 잠금 해제, 마지막 활성 관리자 보호 `409`) |
| `GET/PUT` | `/api/v1/admin/policy`, `/api/v1/admin/schedules/**`, `/api/v1/admin/audit-logs` | 비용 가드레일·AI 표기·역할별 체크박스 권한, 입시 일정, 감사 로그 |
| `GET/POST/PUT/DELETE` | `/api/v1/admin/scenario-presets/**` | 시나리오 프리셋 마스터 조회(로그인 사용자 활성 목록/관리자 전체) 및 CRUD(관리자 전용 · `V9`/`V10`) |
| `GET` | `/api/v1/admin/system-status` | 서버·로컬 Ollama LLM·Kling·FFmpeg·스토리지·워커 실시간 런타임 진단 |
| `GET` | `/api/v1/admin/system-status/kling-quota` | Kling 공식 `/account/costs` 기반 잔여 유닛 실시간 조회 (5분 캐시, `?refresh=true`) |

---

## 문서 목록 (총 35종 · 양쪽 저장소 동기화)

### 문서 변경 이력 (패치노트)
- [00. 문서 변경 이력 · 패치노트 (`v1.0` ~ `v2.41`)](./docs/00_문서_변경이력_패치노트.md)

### 최신 12/24 공식 제출 산출물 (4종 · `FE v2.39 / BE v2.34` 최신 기준)
- **[★ 종합 기능명세 및 추진 현황 보고서 — A4 3장 인쇄 최적화 (DOCX)](./docs/AI기반%20입시홍보영상_자동%20생성%20시스템_기능명세_및_추진보고서_v2.39.docx)** · **[PDF](./docs/AI기반%20입시홍보영상_자동%20생성%20시스템_기능명세_및_추진보고서_v2.39.pdf)**
- **[★ 전체 기능명세서 Excel — 62개 기능 100% · API/Flyway V1~V10 3시트 (XLSX)](./docs/AI기반%20입시홍보영상_자동%20생성%20시스템_기능명세서_v2.39.xlsx)**
- **[★ 중간시연 및 1차 결과발표 프레젠테이션 — 12슬라이드 · 실영상 비교 증빙 수록 (PPTX)](./docs/AI기반%20입시홍보영상_자동%20생성%20시스템_중간시연_및_결과발표_v2.39.pptx)**

### 아카이브 프로젝트 산출물 (9종 · `v2.13` / `2026-12-09` 마일스톤 보존본)
- **[인쇄용 기능명세 및 추진 현황 보고서 — A4 5장 (DOCX)](./docs/AI기반%20입시홍보영상_자동%20생성%20시스템_기능명세_및_추진보고서_v2.13.docx)** · **[PDF](./docs/AI기반%20입시홍보영상_자동%20생성%20시스템_기능명세_및_추진보고서_v2.13.pdf)**
- **[기능명세서 Excel — 48개 기능 · 10항목 코치 · 보안 매트릭스 (XLSX)](./docs/AI기반%20입시홍보영상_자동%20생성%20시스템_기능명세서_v2.13.xlsx)**
- [3주 개발계획서 (DOCX)](./docs/AI기반%20입시홍보영상_자동%20생성%20시스템_시스템_3주_개발계획서.docx) · [PDF](./docs/AI기반%20입시홍보영상_자동%20생성%20시스템__3주_개발계획서.pdf)
- [개발 일정표 WBS (XLSX)](./docs/AI기반%20입시홍보영상_자동%20생성%20시스템_개발%20일정표%28WBS%29_20251202.xlsx)
- [화면설계서 상세문서 (DOCX)](./docs/AI기반%20입시홍보영상_자동%20생성%20시스템_화면설계서_상세문서_20261202.docx)
- [화면설계서 화면목록 · 항목정의 (XLSX)](./docs/AI기반%20입시홍보영상_자동%20생성%20시스템_화면설계서_화면목록_항목정의_20261202.xlsx)
- [화면설계서 와이어프레임 (PPTX)](./docs/AI기반%20입시홍보영상_자동%20생성%20시스템_화면설계서_와이어프레임_20261202.pptx)

### 개발 · 연동 · 운영 기술 문서 (21종)
- [01. Spring Boot 4.2.0 백엔드 연동 요청서 (전체 REST API 명세)](./docs/01_SpringBoot_백엔드_연동_요청서.md)
- [02. PostgreSQL Flyway DDL 및 Java 21 DTO 가이드](./docs/02_PostgreSQL_Flyway_DDL_및_SpringBoot_DTO_가이드.md)
- [03. AI 영상생성 모델 비교 및 파이프라인 가이드 (`Kling 4.0` · `Ollama exaone3.5:7.8b`)](./docs/03_AI_영상생성_모델비교_및_파이프라인_가이드.md)
- [04. 프롬프트 · 영상 변화 이력 및 유닛 소비량 비교 로그](./docs/04_프롬프트_및_영상_변화이력_로그.md)
- [05. 학교 리눅스(Ubuntu) 통합 서버 배포 및 SSH 원격 운영 가이드](./docs/05_학교서버_배포_및_운영_가이드.md)
- [06. PostgreSQL 핵심 17개 테이블 (+ V6/V8/V9 확장 = 앱 20테이블·1뷰) 1장 요약 치트시트](./docs/06_DB_17개_테이블_1장_요약_치트시트.md)
- [07. 자막 STT · 로컬 VLM 검수 · BM 과금 및 확장 아이디어 조사보고서](./docs/07_자막STT_VLM검수_및_BM확장_조사보고서.md)
- [08. v2.18 4종 시나리오 실측 · 1차→2차 반복 수정 · 무료 음성 싱크 심층 연구 보고서](./docs/08_v218_시나리오_반복수정_자막싱크_심층연구보고서.md)
- [09. 대표님 30분 화상 중간 시연 대본 및 체크리스트](./docs/09_대표님_중간시연_30분_발표대본_및_체크리스트.md)
- **PostgreSQL Flyway DDL (`V1`~`V10`) 및 학교 SSH DB 설치·접속 가이드**:
  - **[`docs/sql/README.md` (학교 리눅스 SSH · PostgreSQL 16 설치 및 SQL 적용 가이드)](./docs/sql/README.md)** · **[`docs/sql/DB_SSH_QUICKSTART.md` (공용 DB SSH 터널 · DBeaver 퀵스타트)](./docs/sql/DB_SSH_QUICKSTART.md)**
  - [`V1__init.sql`](./docs/sql/V1__init.sql) · [`V2__system_policy_role_permissions.sql`](./docs/sql/V2__system_policy_role_permissions.sql) · [`V3__users_locked_until.sql`](./docs/sql/V3__users_locked_until.sql) · [`V4__users_token_cutoff.sql`](./docs/sql/V4__users_token_cutoff.sql) · [`V5__request_assets_scene_meta.sql`](./docs/sql/V5__request_assets_scene_meta.sql) · [`V6__security_and_cost_hardening.sql`](./docs/sql/V6__security_and_cost_hardening.sql) · [`V7__continuous_video_source_columns.sql`](./docs/sql/V7__continuous_video_source_columns.sql) · [`V8__video_version_plan_and_dialogue.sql`](./docs/sql/V8__video_version_plan_and_dialogue.sql) · [`V9__scenario_presets.sql`](./docs/sql/V9__scenario_presets.sql) · [`V10__duration_5sec_steps_and_preset_defaults.sql`](./docs/sql/V10__duration_5sec_steps_and_preset_defaults.sql)
