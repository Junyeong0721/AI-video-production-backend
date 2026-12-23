import React from "react";
import { AbsoluteFill, interpolate, spring, useCurrentFrame, useVideoConfig } from "remotion";
import type { TvcfBeat, TvcfOverlayProps } from "../types";

/**
 * 도미노 생존게임 TVCF '릴레이 챌린지 · 3D 그라데이션 타이틀' 컴포지션.
 *
 * - layer="behind": 비트 전환 시 사선 스피드 웨이브 및 큼지막한 넘버링 배경.
 * - layer="front": 3D 입체 그라데이션 펀치인 타이틀 + 상단 릴레이 진행 게이지.
 */
export const RelayGame: React.FC<TvcfOverlayProps> = ({
  layer,
  deptBadge,
  accentColor,
  beats,
}) => {
  const frame = useCurrentFrame();
  const { fps, width, height, durationInFrames } = useVideoConfig();
  const sec = frame / fps;
  const portrait = height > width;
  const primary = accentColor || "#F59E0B";

  const activeIdx = beats.findIndex((b) => sec >= b.startSec && sec < b.endSec);
  const activeBeat: TvcfBeat | undefined = activeIdx >= 0 ? beats[activeIdx] : undefined;

  if (layer === "behind") {
    if (!activeBeat) {
      return <AbsoluteFill style={{ backgroundColor: "transparent" }} />;
    }
    const localFrame = Math.max(0, Math.round((sec - activeBeat.startSec) * fps));
    const pop = spring({ frame: localFrame, fps, config: { damping: 12, stiffness: 220 } });
    const numSize = portrait ? Math.round(width * 0.42) : Math.round(height * 0.48);

    return (
      <AbsoluteFill
        style={{
          backgroundColor: "transparent",
          justifyContent: "center",
          alignItems: "center",
          overflow: "hidden",
        }}
      >
        <div
          style={{
            fontFamily: "'Black Han Sans', 'Pretendard', sans-serif",
            fontSize: numSize,
            color: `${primary}33`,
            WebkitTextStroke: `4px ${primary}AA`,
            transform: `scale(${interpolate(pop, [0, 1], [1.45, 1])}) rotate(-6deg)`,
            opacity: interpolate(localFrame, [0, 5, 36, 48], [0, 0.9, 0.75, 0], {
              extrapolateLeft: "clamp",
              extrapolateRight: "clamp",
            }),
          }}
        >
          0{activeIdx + 1}
        </div>
      </AbsoluteFill>
    );
  }

  // layer === "front"
  const progressPct = Math.min(100, Math.max(0, (frame / Math.max(1, durationInFrames)) * 100));
  const localFrame = activeBeat ? Math.max(0, Math.round((sec - activeBeat.startSec) * fps)) : 0;
  const titleSpring = spring({ frame: localFrame, fps, config: { damping: 13, stiffness: 210 } });
  const titleSize = portrait ? Math.round(width * 0.092) : Math.round(height * 0.088);
  const beatVisible = activeBeat && localFrame < Math.round(fps * 2.2);

  return (
    <AbsoluteFill style={{ backgroundColor: "transparent", pointerEvents: "none" }}>
      {/* 상단 릴레이 진행 게이지 바 */}
      <div
        style={{
          position: "absolute",
          top: 0,
          left: 0,
          right: 0,
          height: 8,
          backgroundColor: "rgba(15, 23, 42, 0.35)",
        }}
      >
        <div
          style={{
            width: `${progressPct}%`,
            height: "100%",
            background: `linear-gradient(90deg, #38BDF8 0%, ${primary} 100%)`,
            boxShadow: `0 0 14px ${primary}`,
          }}
        />
      </div>

      {/* 좌상단 릴레이 스테이지 뱃지 */}
      <div
        style={{
          position: "absolute",
          top: portrait ? 56 : 34,
          left: portrait ? 38 : 48,
          display: "flex",
          alignItems: "center",
          gap: 10,
          backgroundColor: "rgba(15, 23, 42, 0.85)",
          border: `2px solid ${primary}`,
          borderRadius: 14,
          padding: "8px 18px",
        }}
      >
        <span
          style={{
            fontFamily: "'Black Han Sans', sans-serif",
            fontSize: portrait ? 24 : 22,
            color: primary,
          }}
        >
          STAGE {Math.max(1, activeIdx + 1)}
        </span>
        <span
          style={{
            fontFamily: "'Pretendard', sans-serif",
            fontWeight: 800,
            fontSize: portrait ? 22 : 20,
            color: "#FFFFFF",
          }}
        >
          {deptBadge || "충남도립대학교"}
        </span>
      </div>

      {/* 비트 초반 2.2초 펀치인 3D 그라데이션 타이틀 카드 */}
      {beatVisible && activeBeat ? (
        <div
          style={{
            position: "absolute",
            top: portrait ? Math.round(height * 0.14) : Math.round(height * 0.13),
            left: 0,
            right: 0,
            display: "flex",
            justifyContent: "center",
            transform: `scale(${interpolate(titleSpring, [0, 1], [0.65, 1])}) rotate(-2deg)`,
            opacity: interpolate(localFrame, [0, 4, 42, 52], [0, 1, 1, 0], {
              extrapolateLeft: "clamp",
              extrapolateRight: "clamp",
            }),
          }}
        >
          <div
            style={{
              fontFamily: "'Black Han Sans', 'Pretendard', sans-serif",
              fontSize: titleSize,
              color: "#FFFFFF",
              background: `linear-gradient(135deg, #0F2744 0%, #1D4ED8 60%, ${primary} 100%)`,
              padding: portrait ? "14px 32px" : "12px 36px",
              borderRadius: 20,
              border: "3px solid #FFFFFF",
              boxShadow: `0 10px 0 rgba(15,23,42,0.85), 0 18px 36px rgba(0,0,0,0.45)`,
              letterSpacing: "-0.02em",
            }}
          >
            {activeBeat.headline}
          </div>
        </div>
      ) : null}
    </AbsoluteFill>
  );
};
