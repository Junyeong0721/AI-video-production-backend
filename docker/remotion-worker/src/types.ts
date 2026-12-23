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
