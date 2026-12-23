import React from "react";
import { AbsoluteFill, interpolate, spring, useCurrentFrame, useVideoConfig } from "remotion";
import type { TvcfBeat, TvcfOverlayProps } from "../types";

/**
 * NH TVCF '스튜디오 프레임 · 인물 뒤 헤드라인' 컴포지션.
 *
 * - layer="behind": 인물 머리 뒤편 상단 30% 영역에서 부드럽게 솟아오르는 에디토리얼 대형 한글 타이포.
 * - layer="front": 라운드 스튜디오 액자 프레임 + 세련된 상단 브랜드 헤더 바.
 */
export const StudioFrame: React.FC<TvcfOverlayProps> = ({
  layer,
  deptBadge,
  brandTitle,
  accentColor,
  beats,
}) => {
  const frame = useCurrentFrame();
  const { fps, width, height } = useVideoConfig();
  const sec = frame / fps;
  const portrait = height > width;
  const accent = accentColor || "#38BDF8";

  const activeBeat: TvcfBeat | undefined = beats.find(
    (b) => sec >= b.startSec && sec < b.endSec
  );

  if (layer === "behind") {
    if (!activeBeat) {
      return <AbsoluteFill style={{ backgroundColor: "transparent" }} />;
    }
    const localFrame = Math.max(0, Math.round((sec - activeBeat.startSec) * fps));
    const beatFrames = Math.max(12, Math.round((activeBeat.endSec - activeBeat.startSec) * fps));
    const rise = spring({
      frame: localFrame,
      fps,
      config: { damping: 18, stiffness: 120 },
    });
    const outOpacity = interpolate(
      localFrame,
      [Math.max(1, beatFrames - 9), beatFrames],
      [1, 0],
      { extrapolateLeft: "clamp", extrapolateRight: "clamp" }
    );
    const charUnits = Math.max(4, activeBeat.headline.replace(/\s+/g, "").length + 0.6);
    const baseHead = portrait ? Math.round(width * 0.14) : Math.round(height * 0.16);
    const headSize = Math.max(42, Math.min(baseHead, Math.floor((width * 0.78) / charUnits)));

    return (
      <AbsoluteFill
        style={{
          backgroundColor: "transparent",
          alignItems: "center",
          paddingTop: portrait ? Math.round(height * 0.14) : Math.round(height * 0.11),
          opacity: outOpacity,
        }}
      >
        <div
          style={{
            transform: `translateY(${interpolate(rise, [0, 1], [65, 0])}px)`,
            opacity: rise,
            textAlign: "center",
            padding: "0 60px",
          }}
        >
          <div
            style={{
              fontFamily: "'Pretendard', sans-serif",
              fontWeight: 900,
              fontSize: headSize,
              lineHeight: 1.04,
              letterSpacing: "-0.04em",
              color: "#FFFFFF",
              textShadow: `0 10px 34px rgba(15, 39, 68, 0.55)`,
            }}
          >
            {activeBeat.headline}
          </div>
          {activeBeat.subline ? (
            <div
              style={{
                marginTop: 12,
                fontFamily: "'Pretendard', sans-serif",
                fontWeight: 700,
                fontSize: Math.round(headSize * 0.28),
                letterSpacing: "0.06em",
                color: accent,
                textShadow: "0 4px 16px rgba(0,0,0,0.45)",
              }}
            >
              {activeBeat.subline}
            </div>
          ) : null}
        </div>
      </AbsoluteFill>
    );
  }

  // layer === "front": 라운드 스튜디오 창틀 프레임 + 깔끔한 상단 브랜드 필
  const inset = portrait ? 28 : 34;
  const enter = spring({ frame, fps, config: { damping: 20, stiffness: 100 } });

  return (
    <AbsoluteFill style={{ backgroundColor: "transparent", pointerEvents: "none" }}>
      <div
        style={{
          position: "absolute",
          top: inset,
          left: inset,
          right: inset,
          bottom: portrait ? 190 : inset,
          borderRadius: 34,
          border: `3px solid rgba(255, 255, 255, 0.65)`,
          boxShadow: `inset 0 0 0 1px ${accent}55`,
          opacity: enter,
        }}
      />
      <div
        style={{
          position: "absolute",
          top: inset + 18,
          left: inset + 24,
          display: "flex",
          alignItems: "center",
          gap: 10,
          backgroundColor: "rgba(15, 39, 68, 0.82)",
          padding: "8px 18px",
          borderRadius: 999,
          border: `1.5px solid ${accent}`,
          opacity: enter,
        }}
      >
        <span
          style={{
            fontFamily: "'Pretendard', sans-serif",
            fontWeight: 800,
            fontSize: portrait ? 22 : 20,
            color: "#FFFFFF",
            letterSpacing: "0.02em",
          }}
        >
          {deptBadge || brandTitle || "충남도립대학교"}
        </span>
      </div>
    </AbsoluteFill>
  );
};
