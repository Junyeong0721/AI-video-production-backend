import React from "react";
import { AbsoluteFill, interpolate, spring, useCurrentFrame, useVideoConfig } from "remotion";
import type { TvcfBeat, TvcfOverlayProps } from "../types";

/**
 * UNICON '네온 팝 · 인물 뒤 타이포' TVCF 컴포지션.
 *
 * - layer="behind": 인물 뒤(RVM 알파 매트 하단)에 배치되는 초대형 사선 네온 한글 타이포그래피.
 * - layer="front": 좌상단 브랜드 필, 우상단 컷 인디케이터, 핵심 혜택 펀치인 뱃지.
 */
export const NeonPop: React.FC<TvcfOverlayProps> = ({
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
  const neon = accentColor || "#B4FF00";

  const activeBeat: TvcfBeat | undefined = beats.find(
    (b) => sec >= b.startSec && sec < b.endSec
  );

  if (layer === "behind") {
    if (!activeBeat) {
      return <AbsoluteFill style={{ backgroundColor: "transparent" }} />;
    }
    const localFrame = Math.max(0, Math.round((sec - activeBeat.startSec) * fps));
    const beatFrames = Math.max(12, Math.round((activeBeat.endSec - activeBeat.startSec) * fps));
    // 각 컷의 초반 3.0초 동안 임팩트 있게 펀치인하고 자연스럽게 페이드아웃해 실사 영상이 숨 쉴 공간을 확보
    const visibleFrames = Math.min(beatFrames, Math.round(fps * 3.0));
    if (localFrame >= visibleFrames) {
      return <AbsoluteFill style={{ backgroundColor: "transparent" }} />;
    }
    const slam = spring({
      frame: localFrame,
      fps,
      config: { damping: 14, stiffness: 190, mass: 0.7 },
    });
    const outOpacity = interpolate(
      localFrame,
      [Math.max(1, visibleFrames - 8), visibleFrames],
      [1, 0],
      { extrapolateLeft: "clamp", extrapolateRight: "clamp" }
    );
    const scale = interpolate(slam, [0, 1], [1.24, 1]);
    const translateY = interpolate(slam, [0, 1], [36, 0]);
    const kineticShift = interpolate(localFrame, [0, visibleFrames], [-14, 14]);
    // 글자 수에 비례해 자동 축소하여 어떤 길이의 한글 카피도 화면 좌우로 절대 잘리지 않도록 보장
    const charUnits = Math.max(4, activeBeat.headline.replace(/\s+/g, "").length + 0.6);
    const maxFitPx = Math.floor((width * (portrait ? 0.84 : 0.80)) / charUnits);
    const baseGiant = portrait ? Math.round(width * 0.19) : Math.round(height * 0.22);
    const giantSize = Math.max(portrait ? 52 : 66, Math.min(baseGiant, maxFitPx));
    const subSize = Math.max(20, Math.min(portrait ? 28 : 30, Math.round(giantSize * 0.25)));
    const repeatWord = (activeBeat.accentWord || activeBeat.headline || brandTitle).trim();

    return (
      <AbsoluteFill
        style={{
          backgroundColor: "transparent",
          justifyContent: "center",
          alignItems: "center",
          overflow: "hidden",
          opacity: outOpacity,
        }}
      >
        {/* 3단 초대형 사선 키네틱 타이포그래피 (인물 뒤로 자연스럽게 가려짐) */}
        <div
          style={{
            transform: `rotate(-7deg) scale(${scale}) translateY(${translateY}px)`,
            display: "flex",
            flexDirection: "column",
            alignItems: "center",
            gap: portrait ? 10 : 6,
            width: "125%",
          }}
        >
          <div
            style={{
              fontFamily: "'Black Han Sans', 'Pretendard', sans-serif",
              fontSize: giantSize * 0.72,
              lineHeight: 0.94,
              letterSpacing: "-0.02em",
              color: "transparent",
              WebkitTextStroke: `3px rgba(255,255,255,0.42)`,
              transform: `translateX(${-kineticShift}px)`,
              whiteSpace: "nowrap",
              textTransform: "uppercase",
            }}
          >
            {repeatWord} · {repeatWord}
          </div>
          <div
            style={{
              fontFamily: "'Black Han Sans', 'Pretendard', sans-serif",
              fontSize: giantSize,
              lineHeight: 0.96,
              letterSpacing: "-0.03em",
              color: neon,
              textShadow: `0 12px 36px rgba(0, 0, 0, 0.45), 0 0 28px ${neon}66`,
              transform: `translateX(${kineticShift * 0.5}px)`,
              whiteSpace: "nowrap",
            }}
          >
            {activeBeat.headline}
          </div>
          {activeBeat.subline ? (
            <div
              style={{
                fontFamily: "'Pretendard', sans-serif",
                fontWeight: 800,
                fontSize: subSize,
                lineHeight: 1.1,
                letterSpacing: "0.06em",
                color: "#FFFFFF",
                backgroundColor: "rgba(15, 23, 42, 0.78)",
                padding: "8px 24px",
                borderRadius: 999,
                border: `2px solid ${neon}`,
                whiteSpace: "nowrap",
                maxWidth: "82%",
                overflow: "hidden",
                textOverflow: "ellipsis",
              }}
            >
              {activeBeat.subline}
            </div>
          ) : null}
        </div>
      </AbsoluteFill>
    );
  }

  // layer === "front"
  const badgeEnter = spring({
    frame,
    fps,
    config: { damping: 16, stiffness: 140 },
  });
  const padX = portrait ? 44 : 56;
  const padY = portrait ? 68 : 44;

  return (
    <AbsoluteFill style={{ backgroundColor: "transparent", pointerEvents: "none" }}>
      {/* 좌상단 공식 네온 브랜드 뱃지 */}
      <div
        style={{
          position: "absolute",
          top: padY,
          left: padX,
          display: "flex",
          alignItems: "center",
          gap: 12,
          padding: portrait ? "12px 22px" : "10px 20px",
          borderRadius: 999,
          backgroundColor: "rgba(10, 15, 28, 0.76)",
          border: `2px solid ${neon}`,
          boxShadow: `0 8px 24px rgba(0,0,0,0.32)`,
          transform: `translateY(${interpolate(badgeEnter, [0, 1], [-24, 0])}px)`,
          opacity: badgeEnter,
        }}
      >
        <div
          style={{
            width: 11,
            height: 11,
            borderRadius: "50%",
            backgroundColor: neon,
            boxShadow: `0 0 12px ${neon}`,
          }}
        />
        <span
          style={{
            fontFamily: "'Pretendard', sans-serif",
            fontWeight: 800,
            fontSize: portrait ? 24 : 22,
            color: "#FFFFFF",
            letterSpacing: "-0.01em",
          }}
        >
          {deptBadge || "충남도립대학교"}
        </span>
      </div>

      {/* 네온 코너 프레임 브래킷 (우상단은 AI 기본법 표기 바 하단으로 배치해 겹침 방지) */}
      <div
        style={{
          position: "absolute",
          top: portrait ? padY + 56 : padY + 46,
          right: padX - 10,
          width: 30,
          height: 30,
          borderTop: `3.5px solid ${neon}`,
          borderRight: `3.5px solid ${neon}`,
          borderTopRightRadius: 8,
          opacity: 0.78,
        }}
      />
      <div
        style={{
          position: "absolute",
          bottom: portrait ? 240 : 40,
          left: padX - 10,
          width: 34,
          height: 34,
          borderBottom: `4px solid ${neon}`,
          borderLeft: `4px solid ${neon}`,
          borderBottomLeftRadius: 8,
          opacity: 0.85,
        }}
      />
    </AbsoluteFill>
  );
};
