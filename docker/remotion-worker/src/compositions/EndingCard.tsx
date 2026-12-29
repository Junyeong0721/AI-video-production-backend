import React from "react";
import { AbsoluteFill, interpolate, spring, useCurrentFrame, useVideoConfig } from "remotion";
import type { EndingCardProps } from "../types";

/**
 * 충남도립대학교 공식 애니메이션 모션 엔딩카드 컴포지션 (v3.0 · 720p/1080p 비례 스케일 · $0).
 */
export const EndingCard: React.FC<EndingCardProps> = ({
  badge,
  headline,
  subline,
  cta,
  accentColor,
}) => {
  const frame = useCurrentFrame();
  const { fps, width, height, durationInFrames } = useVideoConfig();
  const portrait = height > width;
  const s = Math.max(0.85, (portrait ? width : height) / 720);
  const gold = accentColor && /^#[0-9a-fA-F]{6}$/.test(accentColor) ? accentColor : "#E8D28A";

  const frameEnter = spring({ frame, fps, config: { damping: 18, stiffness: 120 } });
  const lineSpring = spring({ frame: Math.max(0, frame - 3), fps, config: { damping: 16, stiffness: 140 } });
  const headSpring = spring({ frame: Math.max(0, frame - 6), fps, config: { damping: 15, stiffness: 155 } });
  const subSpring = spring({ frame: Math.max(0, frame - 11), fps, config: { damping: 16, stiffness: 145 } });
  const ctaSpring = spring({ frame: Math.max(0, frame - 16), fps, config: { damping: 14, stiffness: 170 } });

  const masterOpacity = interpolate(
    frame,
    [0, 6, Math.max(10, durationInFrames - 9), durationInFrames],
    [0, 1, 1, 0],
    { extrapolateLeft: "clamp", extrapolateRight: "clamp" }
  );

  const sweepX = interpolate(frame, [0, durationInFrames], [-35, 115]);
  // v6.1: StudioFrame과 외곽 프레임 여백·라운드를 픽셀 단위로 완벽 일치시켜 본편→엔딩 전환 점프 제거
  const padX = Math.round((portrait ? 30 : 42) * s);
  const padTop = Math.round((portrait ? 112 : 54) * s);
  const padBottom = Math.round((portrait ? 270 : 28) * s);

  const headUnits = Math.max(6, (headline || "충남도립대학교").length);
  const maxHeadPx = Math.floor(((width - padX * 2 - Math.round(48 * s)) * 0.92) / headUnits);
  const headSize = Math.max(
    Math.round((portrait ? 40 : 46) * s),
    Math.min(Math.round((portrait ? 62 : 70) * s), maxHeadPx)
  );
  const badgeText = badge || "충남도립대학교";
  const badgeMaxFit = Math.floor(((width - padX * 2 - Math.round(80 * s)) * 1.15) / Math.max(12, badgeText.length));
  const badgeSize = portrait
    ? Math.max(Math.round(14 * s), Math.min(Math.round(19 * s), badgeMaxFit))
    : Math.round(24 * s);
  const subLen = (subline || "").trim().length;
  const subSize = Math.round(
    (portrait ? (subLen > 34 ? 23 : 27) : (subLen > 38 ? 22 : 26)) * s
  );
  const ctaSize = Math.round((portrait ? 24 : 22) * s);

  return (
    <AbsoluteFill
      style={{
        background: "radial-gradient(circle at 50% 35%, #1A3A68 0%, #0F2744 52%, #081528 100%)",
        opacity: masterOpacity,
        overflow: "hidden",
      }}
    >
      {/* 은은한 시네마 골드 라이트 스윕 */}
      <div
        style={{
          position: "absolute",
          top: "-20%",
          left: `${sweepX}%`,
          width: "34%",
          height: "140%",
          transform: "rotate(18deg)",
          background:
            "linear-gradient(90deg, rgba(232,210,138,0) 0%, rgba(232,210,138,0.11) 50%, rgba(232,210,138,0) 100%)",
        }}
      />

      {/* 브랜드 골드 더블 아웃라인 프레임 (9:16은 StudioFrame · YouTube Shorts 안전 존과 정확히 정렬) */}
      <div
        style={{
          position: "absolute",
          top: padTop,
          left: padX,
          right: padX,
          bottom: padBottom,
          borderRadius: Math.round(26 * s),
          border: `${Math.max(1.5, Math.round(2 * s))}px solid rgba(232, 210, 138, 0.36)`,
          boxShadow: "inset 0 0 0 1px rgba(255, 255, 255, 0.08)",
          transform: `scale(${interpolate(frameEnter, [0, 1], [1.04, 1])})`,
          opacity: frameEnter,
        }}
      />

      {/* 중앙 브랜드 타이포그래피 스택 */}
      <AbsoluteFill
        style={{
          justifyContent: "center",
          alignItems: "center",
          padding: `${padTop + Math.round(32 * s)}px ${padX + Math.round(40 * s)}px ${padBottom + Math.round(32 * s)}px`,
        }}
      >
        <div
          style={{
            display: "flex",
            flexDirection: "column",
            alignItems: "center",
            textAlign: "center",
            maxWidth: "100%",
          }}
        >
          <div
            style={{
              fontFamily: "'Pretendard', sans-serif",
              fontWeight: 700,
              fontSize: badgeSize,
              letterSpacing: portrait ? "0.04em" : "0.14em",
              color: gold,
              maxWidth: "100%",
              wordBreak: "keep-all",
              transform: `translateY(${interpolate(frameEnter, [0, 1], [Math.round(18 * s), 0])}px)`,
              opacity: frameEnter,
            }}
          >
            {badgeText}
          </div>

          <div
            style={{
              marginTop: Math.round(18 * s),
              marginBottom: Math.round(26 * s),
              height: Math.round(4 * s),
              width: Math.round(interpolate(lineSpring, [0, 1], [0, Math.round((portrait ? 132 : 168) * s)])),
              borderRadius: 999,
              background: `linear-gradient(90deg, #38BDF8 0%, ${gold} 100%)`,
              boxShadow: `0 0 ${Math.round(18 * s)}px ${gold}66`,
            }}
          />

          <div
            style={{
              fontFamily: "'Pretendard', sans-serif",
              fontWeight: 900,
              fontSize: headSize,
              lineHeight: 1.16,
              letterSpacing: "-0.03em",
              color: "#FFFFFF",
              textShadow: `0 ${Math.round(10 * s)}px ${Math.round(30 * s)}px rgba(0, 0, 0, 0.42)`,
              transform: `translateY(${interpolate(headSpring, [0, 1], [Math.round(28 * s), 0])}px) scale(${interpolate(headSpring, [0, 1], [0.95, 1])})`,
              opacity: headSpring,
              wordBreak: "keep-all",
            }}
          >
            {headline || "충남도립대학교"}
          </div>

          {subline ? (
            <div
              style={{
                marginTop: Math.round(18 * s),
                fontFamily: "'Pretendard', sans-serif",
                fontWeight: 600,
                fontSize: subSize,
                lineHeight: 1.35,
                color: "#D6E4F5",
                letterSpacing: "-0.01em",
                transform: `translateY(${interpolate(subSpring, [0, 1], [Math.round(20 * s), 0])}px)`,
                opacity: subSpring,
                wordBreak: "keep-all",
              }}
            >
              {subline}
            </div>
          ) : null}

          {cta ? (
            <div
              style={{
                marginTop: Math.round(34 * s),
                padding: portrait
                  ? `${Math.round(14 * s)}px ${Math.round(34 * s)}px`
                  : `${Math.round(12 * s)}px ${Math.round(32 * s)}px`,
                borderRadius: 999,
                background: "linear-gradient(135deg, #2563EB 0%, #1D4ED8 60%, #0EA5E9 100%)",
                border: `${Math.max(1.5, Math.round(2 * s))}px solid rgba(255, 255, 255, 0.35)`,
                boxShadow: `0 ${Math.round(12 * s)}px ${Math.round(32 * s)}px rgba(29, 78, 216, 0.48)`,
                transform: `translateY(${interpolate(ctaSpring, [0, 1], [Math.round(22 * s), 0])}px) scale(${interpolate(ctaSpring, [0, 1], [0.88, 1])})`,
                opacity: ctaSpring,
              }}
            >
              <span
                style={{
                  fontFamily: "'Pretendard', sans-serif",
                  fontWeight: 800,
                  fontSize: ctaSize,
                  color: "#FFFFFF",
                  letterSpacing: "0.02em",
                }}
              >
                {cta}
              </span>
            </div>
          ) : null}
        </div>
      </AbsoluteFill>
    </AbsoluteFill>
  );
};
