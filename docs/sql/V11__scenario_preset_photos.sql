-- =============================================================================
-- V11: 시나리오 프리셋별 맞춤 사진 목록(`preset_photos_json`) 지원 (v2.36)
-- - 기존 V1~V10 파일은 절대 수정하지 않고 증분 컬럼만 추가합니다.
-- - 모든 프리셋에 동일한 컴퓨터공학과 실습실 사진 4장이 일괄 들어가던 한계를 해소하고,
--   프리셋마다 공식 사진 선택 + 관리자 직접 업로드 사진(최대 6장)을 개별 지정합니다.
-- =============================================================================

ALTER TABLE public.scenario_presets
    ADD COLUMN IF NOT EXISTS preset_photos_json JSONB NOT NULL DEFAULT '[]'::jsonb;

COMMENT ON COLUMN public.scenario_presets.preset_photos_json IS
    '프리셋별 맞춤 참조 사진 JSON 배열 (최대 6장: name, imageUrl, sceneTag, description, color)';

-- 1) 입시 일반·자치/경찰행정 프리셋: 범용 캠퍼스 항공 전경만 매칭 (타 학과 실습실 사진 배제)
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
    "name": "충남도립대 전체 캠퍼스 (봄 항공).jpg",
    "imageUrl": "/samples/campus/cnsu-campus-spring.jpg",
    "sceneTag": "CAMPUS_AERIAL",
    "description": "벚꽃 핀 교정, 넓은 운동장, 기숙사, 해오름관, 칠갑산 자락이 한눈에 담긴 충남도립대학교 봄 전체 항공 전경",
    "color": "#224468"
  }
]'::jsonb
WHERE code IN ('admission-early-scholarship', 'dept-public-police-admin')
  AND preset_photos_json = '[]'::jsonb;

-- 2) 호텔조리·작업치료 프리셋: 범용 봄 캠퍼스 전경 1장만 기본 지정 (관리자가 S08에서 학과 전용 사진 추가 가능)
UPDATE public.scenario_presets
SET preset_photos_json = '[
  {
    "name": "충남도립대 전체 캠퍼스 (봄 항공).jpg",
    "imageUrl": "/samples/campus/cnsu-campus-spring.jpg",
    "sceneTag": "CAMPUS_AERIAL",
    "description": "벚꽃 핀 교정, 넓은 운동장, 기숙사, 해오름관, 칠갑산 자락이 한눈에 담긴 충남도립대학교 봄 전체 항공 전경",
    "color": "#224468"
  }
]'::jsonb
WHERE code = 'dept-culinary-therapy-interview80'
  AND preset_photos_json = '[]'::jsonb;

-- 3) 컴퓨터공학과 및 컴퓨터공학과 스토리/반전/체험 프리셋: 본관 전경 + 공식 컴퓨터/IoT 실습실 3장 맞춤 지정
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
WHERE code IN (
    'dept-computer-engineering',
    'story-campus-drama-30s',
    'story-twist-monologue-30s',
    'story-campus-experience-dialogue-30s'
)
  AND preset_photos_json = '[]'::jsonb;
