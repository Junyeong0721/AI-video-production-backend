export type TvcfTemplate =
  | "neon_pop"
  | "studio_frame"
  | "relay_game"
  | "cinema_trailer";

export type OverlayLayer = "behind" | "front";

export interface TvcfBeat {
  startSec: number;
  endSec: number;
  headline: string;
  subline?: string;
  accentWord?: string;
}

export interface TvcfOverlayProps {
  template: TvcfTemplate;
  layer: OverlayLayer;
  width: number;
  height: number;
  fps: number;
  durationSec: number;
  deptBadge: string;
  brandTitle: string;
  accentColor: string;
  beats: TvcfBeat[];
  /** v3.0: FFmpeg에서 추출한 10Hz 정규화 오디오 RMS 에너지 곡선(0.0~1.0) */
  audioEnvelope?: number[];
  /** v3.0: FFmpeg scdet이 감지한 실제 시각 컷 전환 경계(초) — 라이트리크 광학 전환용 */
  cutPointsSec?: number[];
  /** v3.0: 선택된 시네마 컬러 룩 코드 */
  colorLook?: string;
}

export interface EndingCardProps {
  width: number;
  height: number;
  fps: number;
  durationSec: number;
  badge: string;
  headline: string;
  subline: string;
  cta: string;
  accentColor?: string;
}
