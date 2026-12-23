import React from "react";
import { AbsoluteFill, interpolate, spring, useCurrentFrame, useVideoConfig } from "remotion";
import type { EndingCardProps } from "../types";

/**
 * 충남도립대학교 공식 애니메이션 모션 엔딩카드 컴포지션 (v2.1 · $0).
 *
 * <p>기존 FFmpeg 정적 단색 판(color=#0F2744) 대신 브랜드 네이비 시네마 그라데이션,
 * 골드 광원 스윕, 골드 라인 드로잉, Pretendard 스프링 타이틀, CTA 알약 팝인으로
 * 방송 TVCF 마무리에 걸맞은 품격 있는 2.5초 엔딩을 렌더링합니다.</p>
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
  const gold = accentColor || "#E8D28A";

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
  const padX = portrait ? 48 : 72;
  const padY = portrait ? 88 : 54;

  const headUnits = Math.max(6, (headline || "충남도립대학교").length);
  const maxHeadPx = Math.floor(((width - padX * 2 - 48) * 0.92) / headUnits);
  const headSize = Math.max(
    portrait ? 40 : 46,
    Math.min(portrait ? 62 : 70, maxHeadPx)
  );
  const badgeSize = portrait ? 26 : 24;
  const subSize = portrait ? 27 : 26;
  const ctaSize = portrait ? 24 : 22;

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

      {/* 브랜드 골드 더블 아웃라인 프레임 */}
      <div
        style={{
          position: "absolute",
          top: padY,
          left: padX,
          right: padX,
          bottom: padY,
          borderRadius: 24,
          border: `2px solid rgba(232, 210, 138, 0.36)`,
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
          padding: `${padY + 32}px ${padX + 40}px`,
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
          {/* 상단 브랜드 아이브로우 */}
          <div
            style={{
              fontFamily: "'Pretendard', sans-serif",
              fontWeight: 700,
              fontSize: badgeSize,
              letterSpacing: "0.14em",
              color: gold,
              transform: `translateY(${interpolate(frameEnter, [0, 1], [18, 0])}px)`,
              opacity: frameEnter,
            }}
          >
            {badge || "충남도립대학교"}
          </div>

          {/* 골드 액센트 드로잉 라인 */}
          <div
            style={{
              marginTop: 18,
              marginBottom: 26,
              height: 4,
              width: Math.round(interpolate(lineSpring, [0, 1], [0, portrait ? 132 : 168])),
              borderRadius: 999,
              background: `linear-gradient(90deg, #38BDF8 0%, ${gold} 100%)`,
              boxShadow: `0 0 18px ${gold}66`,
            }}
          />

          {/* 메인 헤드라인 */}
          <div
            style={{
              fontFamily: "'Pretendard', sans-serif",
              fontWeight: 900,
              fontSize: headSize,
              lineHeight: 1.16,
              letterSpacing: "-0.03em",
              color: "#FFFFFF",
              textShadow: "0 10px 30px rgba(0, 0, 0, 0.42)",
              transform: `translateY(${interpolate(headSpring, [0, 1], [28, 0])}px) scale(${interpolate(headSpring, [0, 1], [0.95, 1])})`,
              opacity: headSpring,
              wordBreak: "keep-all",
            }}
          >
            {headline || "충남도립대학교"}
          </div>

          {/* 서브라인 핵심 혜택 */}
          {subline ? (
            <div
              style={{
                marginTop: 18,
                fontFamily: "'Pretendard', sans-serif",
                fontWeight: 600,
                fontSize: subSize,
                lineHeight: 1.35,
                color: "#D6E4F5",
                letterSpacing: "-0.01em",
                transform: `translateY(${interpolate(subSpring, [0, 1], [20, 0])}px)`,
                opacity: subSpring,
                wordBreak: "keep-all",
              }}
            >
              {subline}
            </div>
          ) : null}

          {/* 하단 CTA 알약 버튼 */}
          {cta ? (
            <div
              style={{
                marginTop: 34,
                padding: portrait ? "14px 34px" : "12px 32px",
                borderRadius: 999,
                background: "linear-gradient(135deg, #2563EB 0%, #1D4ED8 60%, #0EA5E9 100%)",
                border: `2px solid rgba(255, 255, 255, 0.35)`,
                boxShadow: "0 12px 32px rgba(29, 78, 216, 0.48)",
                transform: `translateY(${interpolate(ctaSpring, [0, 1], [22, 0])}px) scale(${interpolate(ctaSpring, [0, 1], [0.88, 1])})`,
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
