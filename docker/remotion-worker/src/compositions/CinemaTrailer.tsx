import React from "react";
import { AbsoluteFill, interpolate, useCurrentFrame, useVideoConfig } from "remotion";
import type { TvcfBeat, TvcfOverlayProps } from "../types";
import { CinemaLightLeakLayer } from "../components/CinemaLightLeakLayer";

/**
 * 살목지 영화 예고편 스타일 '시네마 트레일러' 컴포지션 (v3.0).
 * 720p/1080p 비례 스케일 + 2.39:1 시네마 레터박스 + 골드 명조 훅 타이틀 + scdet 골드 라이트리크.
 */
export const CinemaTrailer: React.FC<TvcfOverlayProps> = ({
  layer,
  deptBadge,
  accentColor,
  beats,
  cutPointsSec,
}) => {
  const frame = useCurrentFrame();
  const { fps, width, height } = useVideoConfig();
  const sec = frame / fps;
  const portrait = height > width;
  const s = Math.max(0.85, (portrait ? width : height) / 720);
  const gold = accentColor || "#E8D28A";

  const activeBeat: TvcfBeat | undefined = beats.find(
    (b) => sec >= b.startSec && sec < b.endSec
  );

  if (layer === "behind") {
    if (!activeBeat) {
      return <AbsoluteFill style={{ backgroundColor: "transparent" }} />;
    }
    const localFrame = Math.max(0, Math.round((sec - activeBeat.startSec) * fps));
    const beatFrames = Math.max(24, Math.round((activeBeat.endSec - activeBeat.startSec) * fps));
    const opacity = interpolate(
      localFrame,
      [0, 14, Math.max(15, beatFrames - 14), beatFrames],
      [0, 0.42, 0.42, 0],
      { extrapolateLeft: "clamp", extrapolateRight: "clamp" }
    );
    const tracking = interpolate(localFrame, [0, beatFrames], [0.16, 0.34]);

    const charUnits = Math.max(4, activeBeat.headline.replace(/\s+/g, "").length + 1);
    const baseTrailer = portrait ? Math.round(width * 0.11) : Math.round(height * 0.13);
    const trailerSize = Math.max(Math.round(38 * s), Math.min(baseTrailer, Math.floor((width * 0.74) / charUnits)));

    return (
      <AbsoluteFill
        style={{
          backgroundColor: "transparent",
          justifyContent: "center",
          alignItems: "center",
          opacity,
        }}
      >
        <div
          style={{
            fontFamily: "'Gowun Batang', serif",
            fontWeight: 700,
            fontSize: trailerSize,
            color: "#F8FAFC",
            letterSpacing: `${tracking}em`,
            textShadow: `0 ${Math.round(8 * s)}px ${Math.round(32 * s)}px rgba(0,0,0,0.65)`,
            whiteSpace: "nowrap",
          }}
        >
          {activeBeat.headline}
        </div>
      </AbsoluteFill>
    );
  }

  const letterboxH = portrait ? 0 : Math.round(height * 0.058);
  const openingVisible = sec < 3.0;
  const openOpacity = interpolate(sec, [0.15, 0.75, 2.35, 3.0], [0, 1, 1, 0], {
    extrapolateLeft: "clamp",
    extrapolateRight: "clamp",
  });
  const firstHeadline = beats[0]?.headline || deptBadge || "충남도립대학교";

  return (
    <AbsoluteFill style={{ backgroundColor: "transparent", pointerEvents: "none" }}>
      <CinemaLightLeakLayer cutPointsSec={cutPointsSec} accentColor={gold} />

      {letterboxH > 0 ? (
        <>
          <div
            style={{
              position: "absolute",
              top: 0,
              left: 0,
              right: 0,
              height: letterboxH,
              backgroundColor: "rgba(5, 8, 14, 0.92)",
            }}
          />
          <div
            style={{
              position: "absolute",
              bottom: 0,
              left: 0,
              right: 0,
              height: letterboxH,
              backgroundColor: "rgba(5, 8, 14, 0.92)",
            }}
          />
        </>
      ) : null}

      <div
        style={{
          position: "absolute",
          top: letterboxH > 0 ? Math.round(letterboxH * 0.28) : Math.round(56 * s),
          left: Math.round((portrait ? 40 : 56) * s),
          fontFamily: "'Pretendard', sans-serif",
          fontWeight: 600,
          fontSize: Math.round((portrait ? 20 : 17) * s),
          letterSpacing: "0.22em",
          color: gold,
          opacity: 0.9,
        }}
      >
        CHUNGNAM STATE UNIVERSITY · {deptBadge || "OFFICIAL FILM"}
      </div>

      {openingVisible ? (
        <div
          style={{
            position: "absolute",
            inset: 0,
            display: "flex",
            flexDirection: "column",
            justifyContent: "center",
            alignItems: "center",
            opacity: openOpacity,
            padding: `0 ${Math.round(80 * s)}px`,
          }}
        >
          <div
            style={{
              width: Math.round(72 * s),
              height: Math.max(2, Math.round(2 * s)),
              backgroundColor: gold,
              marginBottom: Math.round(22 * s),
              opacity: 0.85,
            }}
          />
          <div
            style={{
              fontFamily: "'Gowun Batang', serif",
              fontWeight: 700,
              fontSize: Math.round((portrait ? 54 : 62) * s),
              letterSpacing: "0.14em",
              color: "#F8FAFC",
              textAlign: "center",
              textShadow: `0 ${Math.round(6 * s)}px ${Math.round(28 * s)}px rgba(0,0,0,0.75)`,
            }}
          >
            {firstHeadline}
          </div>
          <div
            style={{
              width: Math.round(72 * s),
              height: Math.max(2, Math.round(2 * s)),
              backgroundColor: gold,
              marginTop: Math.round(22 * s),
              opacity: 0.85,
            }}
          />
        </div>
      ) : null}
    </AbsoluteFill>
  );
};
