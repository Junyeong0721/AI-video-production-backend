# Changelog — Admission Shorts Studio

본 프로젝트는 **유의적 버전 관리(Semantic Versioning, `MAJOR.MINOR.PATCH`)** 규칙을 따릅니다.

- **`MAJOR` (1자리, `1.0.0`, `2.0.0`)**: 과제 목표 범위 정식 완성(1차 완성 = **`1.0.0`**) 또는 차세대 대규모 아키텍처 개편
- **`MINOR` (2자리, `0.Y.0`, `1.Y.0`)**: 주요 기능 추가·마일스톤 단위 개편
- **`PATCH` (3자리, `1.0.Z`)**: 품질 개선·버그 수정·프롬프트/발음/매칭 등 소규모 업데이트

---

## 정식 릴리즈 및 패치 이력

### `v1.0.5` (2026-12-29) — 현재 운영 버전
- **방송 성우 TTS 엔진 RTX 4090 GPU `Qwen3-TTS 1.7B` 업그레이드**: 기존 CPU ONNX(`Supertonic 3`) 기계음·뚝뚝 끊김 문제를 해소하기 위해 교내 RTX 4090 GPU 기반 `Qwen/Qwen3-TTS-12Hz-1.7B-CustomVoice`(`Sohee`/`Ryan` 한국어 감정 연출 `instruct` + 유휴 150초 후 `0 MiB` VRAM 자동 해제 + CPU 환경 Supertonic 3 무중단 폴백 + FFmpeg 피치보존 `atempo` 컷 싱크) 적용
- **BGM 사이드체인 덕킹·보이스 EQ 자연화**: 과도한 펌핑(`ratio=4.5, release=320ms`)을 부드러운 방송형 덕킹(`threshold=0.035, ratio=2.6, attack=40ms, release=550ms`)으로 개선하고, 보이스 컴프레서(`ratio=2.0`)를 완화해 성우 호흡·온기 보존
- **Kling 4.5 Preview(`kling-4.5-preview`) 프로토콜 정식 지원**: 다중 참조 사진 `/image-to-video/kling-4.5-preview` 라우팅, 480p/1080p 해상도 가드, 3~45초 단일 패스 연속 생성 및 `1.57 Units/s` 단가 정산 지원(`KLING_MODEL=kling-4.5-preview` 전환 즉시 동작)

### `v1.0.4` (2026-12-29)
- **학과 추천 사진 4장 신축 기숙사 자동 포함**: 학과 선택 시 `공식 DSLR 실사 2장 + 캠퍼스 전경 1장 + 신축 기숙사(열정관, FACILITY) 1장` 자동 조합 및 기숙사·도서관 컷 `FACILITY` 강제 매칭(`PromptChecklistSupport`, `PipelineJobWorker`)
- **저득점 방안 B 2차 수정 품질 고도화**: 학과 DNA 팩트 자동 주입, 중반 컷 정면 토킹헤드 반복 금지·실습 액션 연출, 대사 분량(18~24자) 균형 보정(`#37 v2 60점 → v3 71점` 실서버 검증)
- **매력도 심사 프롬프트 객관화**: 과도 감점 편향 완화(`#45 v1` 시각 95점·매력도 77점 실서버 검증)
- **전 시스템·산출물 SemVer 통일**: 포털 UI(`PORTAL_META.version`), 백엔드 API(`APP_VERSION`), `package.json`, `build.gradle`, 최종 산출물 5종 `.hwpx` 전체 **`v1.0.4`** 통일

### `v1.0.3` (2026-12-29)
- **Pre-Flight 스토리 강화 단조 비하락(Non-Regression) 가드**: DB 저장 전 재채점·1회 자동 재시도·최고점 보존으로 점수 하락 원천 차단(뷰티 페르소나 `60점 → 82점` 실서버 검증)
- **인접 컷 종결어미 반복 차단 및 `'~해?'` 반말 자동 존댓말 교정**

### `v1.0.2` (2026-12-29)
- **한국어 존댓말·완결형 자동 교정 가드**: `~할까? → ~할까요?`, `~보자! → ~봐요!`, `~하자! → ~해요!`, 말줄임표(`... → !`) 자동 정제
- **14개 학과 영문 약어 TTS 발음 정규화**: `3D/2D/4K/VR/AR/XR/IoT/CAD/PLC/CPR/SNS/GPT/UI/UX/IT/K-뷰티/K-푸드/K-팝/1:1/%` Supertonic 3 한글 발음 교정

### `v1.0.1` (2026-12-29)
- **시네마 무테두리 흰 자막 기본화**: 구형 프레임 테두리/배지 제거(`tvcfTemplate=none`, `subtitleStyle=cinema_white`)
- **방안 B 메타 화자 지문 및 미완성 따옴표 제거**: `"실제 소방관의 목소리로, \""` 등 프롬프트 잔여문 차단
- **캠퍼스 외관(`CAMPUS_EXTERIOR`) 가짜 영문 간판 생성 차단 지시 추가**

### `v1.0.0` (2026-12-29) — 과제 목표 범위 1차 정식 완성
- **교내 RTX 4090 실서버 10컨테이너 풀스택 통합 배포**: `web`, `api`, `postgres`, `ollama`, `whisper`, `musicgen`, `remotion`, `rvm`, `mmaudio`, `tts-worker(Supertonic 3)` 전체 정상 가동
- **30초 6컷 플래그십(`#45`) · 무료(`$0`) 리마스터(`#38`) · 9:16 쇼츠 스마트 리프레임 실서버 E2E 검증 완료**
- **자동화 테스트 전수 통과** (백엔드 JUnit 5, 프론트엔드 TypeScript·Vitest 45/45) 및 공식 최종 산출물 5종 완결

---

## 개발 마일스톤 이력 (`v0.x.0`)

### `v0.5.0` (2026-12-28) — RTX 4090 로컬 AI 스튜디오 풀스택 통합
- `Remotion` VP8 720p 알파 + SHA-256 디스크 LRU 캐시(Warm 24.7초 · 5.7배 가속, 용량 270배 경량화)
- `RVM` 인물 분리·4-연결 정제·상단 13% 머리 회피 아트디렉터·3지점 가중 중심 `16:9↔9:16` 무료 스마트 리프레임
- `MMAudio` 44.1kHz B-roll Foley 워커(유휴 0 MiB VRAM), `Supertonic 3` CPU ONNX 방송 성우(0 MiB VRAM) 및 `-c:v copy` 1초 무료 재녹음
- 14개 학과 스토리텔링 DNA, 결제 전 `$0` 5축(100점) Pre-Flight 심사·강화, `qwen2.5vl:7b` Vision QA, Flyway `V14~V17`

### `v0.4.0` (2026-12-23) — 교내 RTX 4090 GPU 연동 · 공식 사진함 · 중간 시연
- `whisper.cpp` CUDA GPU 자막 정렬(`0.27초`, `$0`) 및 전역 단조 DP 2음절(Bigram) 타임코드 매칭
- `MusicGen` CUDA 맞춤형 AI 배경음악(`$0`) + 방송용 `sidechaincompress` 자동 덕킹(`-16 LUFS`)
- `www.cnsu.ac.kr` 공식 사진 자동 수집 및 6중 정제 필터(CMYK 감지·64×64 히스토그램 58% 카드뉴스 판별·SHA-256 중복 차단)
- 영상 버전별 기획 스냅샷(`plan_snapshot_json`)·화자 자막 체크 제약(`V8`), 시나리오 프리셋 CRUD(`V9~V13`), 중간 시연 완료

### `v0.3.0` (2026-12-16) — Kling 4.0 실연동 · 연속 멀티샷 · 보안/비용 원장 하드닝
- Kling 4.0 / 4.0 Flash 글로벌 공식 API 실연동, 10~30초 연속 멀티샷 생성 + FFmpeg 5초 슬라이스 병행 저장(`V7`)
- 24시간 Task-ID 이어받기(이중 과금 차단), 주인공 외형 고정(`@ref_2`) 방안 A/B 부분·전체 재촬영
- 업로드 소유권·삭제 불가 월간 비용 원장(`V6`), 18라운드 심층 보안·동시성 QA(SSRF·ZipBomb·NUL 바이트·BOLA 차단)

### `v0.2.0` (2026-12-09) — 포털 전 화면 · 백엔드 코어 · 로컬 LLM 코치
- Next.js 16 포털 `SC-01~SC-08` 및 Spring Boot 4.2 코어 REST API 구현
- 로컬 GPU `Ollama` 10항목 프롬프트 코치·3안 시안 기획, 무손실 바이너리 EXIF 제거, HMAC-SHA256 만료 서명 URL
- 역할별 7개 기능 플래그 권한 매트릭스·계정 잠금·영속 JWT 철회(`V2~V5`), 중간 설계 확정

### `v0.1.0` (2026-12-02) — 초기 기획 · DB 설계 · 화면설계 확정
- 요구사항 정의, 5개 상용 AI 영상 모델 비교 분석, PostgreSQL 16 초기 스키마(`V1` 17테이블), 화면설계서(`SC-01~SC-08`) 와이어프레임 및 WBS 확정

---

## 향후 로드맵
- **`v1.1.0` (기능 확장)**: 운영 DB 스키마 툴 추출 기반 정식 데이터설계서 완결, 다중 Kling 계정 풀링 및 백업 영상 모델 어댑터(MiniMax/Veo) 자동 전환
- **`v2.0.0` (차세대)**: 유튜브·인스타그램 외부 채널 자동 업로드, 대학 통합 SSO(SAML/OAuth2) 연동
