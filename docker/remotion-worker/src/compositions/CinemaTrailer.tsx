import React from "react";
import { AbsoluteFill, interpolate, useCurrentFrame, useVideoConfig } from "remotion";
import type { TvcfBeat, TvcfOverlayProps } from "../types";

/**
 * 살목지 영화 예고편 스타일 '시네마 트레일러' 컴포지션.
 *
 * - layer="behind": 은은한 명조(Gowun Batang) 워터마크 타이틀이 공간 뒤로 천천히 트래킹.
 * - layer="front": 2.39:1 시네마 레터박스 바(16:9 전용) + 골드 헤어라인 + 품격 있는 명조 후킹 타이틀.
 */
export const CinemaTrailer: React.FC<TvcfOverlayProps> = ({
  layer,
  deptBadge,
  accentColor,
  beats,
}) => {
  const frame = useCurrentFrame();
  const { fps, width, height } = useVideoConfig();
  const sec = frame / fps;
  const portrait = height > width;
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
    const trailerSize = Math.max(38, Math.min(baseTrailer, Math.floor((width * 0.74) / charUnits)));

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
            textShadow: "0 8px 32px rgba(0,0,0,0.65)",
            whiteSpace: "nowrap",
          }}
        >
          {activeBeat.headline}
        </div>
      </AbsoluteFill>
    );
  }

  // layer === "front": 상·하단 시네마 레터박스(16:9에서 품격 있는 52px 시네마 바) + 오프닝 훅 명조 타이틀
  const letterboxH = portrait ? 0 : Math.round(height * 0.058);
  const openingVisible = sec < 3.6;
  const openOpacity = interpolate(sec, [0.2, 0.9, 2.8, 3.6], [0, 1, 1, 0], {
    extrapolateLeft: "clamp",
    extrapolateRight: "clamp",
  });
  const firstHeadline = beats[0]?.headline || deptBadge || "충남도립대학교";

  return (
    <AbsoluteFill style={{ backgroundColor: "transparent", pointerEvents: "none" }}>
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

      {/* 상단 절제된 크레딧 라벨 */}
      <div
        style={{
          position: "absolute",
          top: letterboxH > 0 ? Math.round(letterboxH * 0.28) : 56,
          left: portrait ? 40 : 56,
          fontFamily: "'Pretendard', sans-serif",
          fontWeight: 600,
          fontSize: portrait ? 20 : 17,
          letterSpacing: "0.22em",
          color: gold,
          opacity: 0.9,
        }}
      >
        CHUNGNAM STATE UNIVERSITY · {deptBadge || "OFFICIAL FILM"}
      </div>

      {/* 오프닝 시네마 명조 훅 타이틀 */}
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
            padding: "0 80px",
          }}
        >
          <div
            style={{
              width: 72,
              height: 2,
              backgroundColor: gold,
              marginBottom: 22,
              opacity: 0.85,
            }}
          />
          <div
            style={{
              fontFamily: "'Gowun Batang', serif",
              fontWeight: 700,
              fontSize: portrait ? 54 : 62,
              letterSpacing: "0.14em",
              color: "#F8FAFC",
              textAlign: "center",
              textShadow: "0 6px 28px rgba(0,0,0,0.75)",
            }}
          >
            {firstHeadline}
          </div>
          <div
            style={{
              width: 72,
              height: 2,
              backgroundColor: gold,
              marginTop: 22,
              opacity: 0.85,
            }}
          />
        </div>
      ) : null}
    </AbsoluteFill>
  );
};
