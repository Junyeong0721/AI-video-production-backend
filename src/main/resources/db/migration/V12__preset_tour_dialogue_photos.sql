-- =============================================================================
-- V12: '캠퍼스 체험 (2인 대화 · 30초)' 기본 프리셋 맞춤 사진 3장 시드 보정 (v2.36)
-- - V1~V11은 Flyway 체크섬 무결성을 위해 수정하지 않으며,
--   V9 시드 코드(`story-campus-tour-dialogue-30s`)에 맞춤 사진 3장을 증분 반영합니다.
-- =============================================================================

UPDATE public.scenario_presets
SET preset_photos_json = '[
  {
    "name": "충남도립대 본관·학생회관 (여름 항공).jpg",
    "imageUrl": "/samples/campus/cnsu-campus-summer.jpg",
    "sceneTag": "CAMPUS_AERIAL",
    "description": "담쟁이 덩굴이 덮인 붉은 벽돌 본관, 학생회관, 푸른 산자락의 충남도립대학교 간판이 선명한 여름 캠퍼스 항공 전경",
    "color": "#1B365D"
  },
  {
    "name": "컴퓨터·게임 3D 실습실.jpg",
    "imageUrl": "/samples/campus/cnsu-game-lab.jpg",
    "sceneTag": "CLASSROOM_LAB",
    "description": "대형 모니터로 게임 디자인·3D 모델링을 실습하는 학생들과 교수님 수업 현장",
    "color": "#1E4337"
  },
  {
    "name": "예지관 2211호 IoT·아두이노 실습실.jpg",
    "imageUrl": "/samples/campus/cnsu-iot-lab.jpg",
    "sceneTag": "CLASSROOM_LAB",
    "description": "깔끔한 대형 모니터가 배치된 예지관 2211호 컴퓨터 실습실의 IoT·아두이노 기초 실습 특강 현장",
    "color": "#1F3B4D"
  }
]'::jsonb
WHERE code = 'story-campus-tour-dialogue-30s'
  AND preset_photos_json = '[]'::jsonb;
