import React from "react";
import { AbsoluteFill, interpolate, spring, useCurrentFrame, useVideoConfig } from "remotion";
import type { TvcfBeat, TvcfOverlayProps } from "../types";

/**
 * UNICON '네온 팝 · 인물 뒤 타이포' TVCF 컴포지션 (v2.1).
 *
 * - layer="behind": 상단 배경 존(y=10~36%)에 배치되는 초대형 네온 한글 타이포그래피.
 *   인물 정수리 끝 15~20%만 살짝 겹치도록 상단 정렬해 깊이감과 한글 100% 가독성을 동시에 확보합니다.
 * - layer="front": 좌상단 브랜드 필, 그 아래 비트 연동 서브라인 뱃지(몸통 잘림 원천 차단), 코너 브래킷.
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
    // 각 컷의 초반 3.1초 동안 임팩트 있게 펀치인하고 다음 컷 0.2초 전에는 깨끗하게 페이드아웃
    const visibleFrames = Math.min(Math.max(12, beatFrames - 4), Math.round(fps * 3.1));
    if (localFrame >= visibleFrames) {
      return <AbsoluteFill style={{ backgroundColor: "transparent" }} />;
    }
    const slam = spring({
      frame: localFrame,
      fps,
      config: { damping: 14, stiffness: 195, mass: 0.68 },
    });
    const outOpacity = interpolate(
      localFrame,
      [Math.max(1, visibleFrames - 8), visibleFrames],
      [1, 0],
      { extrapolateLeft: "clamp", extrapolateRight: "clamp" }
    );
    const scale = interpolate(slam, [0, 1], [1.22, 1]);
    const translateY = interpolate(slam, [0, 1], [28, 0]);
    const kineticShift = interpolate(localFrame, [0, visibleFrames], [-12, 12]);
    // 글자 수에 비례해 자동 축소 + 16:9 가로형에서 좌상단 뱃지(x<=300)와 우상단 AI 표기 바(y<=56) 모두 0% 겹침 보장
    const charUnits = Math.max(4, activeBeat.headline.replace(/\s+/g, "").length + 0.6);
    const maxFitPx = Math.floor((width * (portrait ? 0.82 : 0.56)) / charUnits);
    const baseGiant = portrait ? Math.round(width * 0.168) : Math.round(height * 0.155);
    const giantSize = Math.max(portrait ? 46 : 52, Math.min(baseGiant, maxFitPx));
    const repeatWord = (activeBeat.accentWord || activeBeat.headline || brandTitle).trim();

    return (
      <AbsoluteFill
        style={{
          backgroundColor: "transparent",
          justifyContent: "flex-start",
          alignItems: "center",
          paddingTop: portrait ? Math.round(height * 0.115) : Math.round(height * 0.098),
          paddingLeft: portrait ? 0 : Math.round(width * 0.05),
          overflow: "hidden",
          opacity: outOpacity,
        }}
      >
        {/* v2.2.1: 한글 메인 헤드라인을 안전 상단 존(y=10~25%, 좌상단 뱃지·우상단 AI 표기 회피)에 우선 배치하고,
            반투명 영문 아웃라인을 하단 보조 레이어로 깔아 4면 여백과 인물 뒤 깊이감을 동시에 완성 */}
        <div
          style={{
            transform: `rotate(-2.0deg) scale(${scale}) translateY(${translateY}px)`,
            display: "flex",
            flexDirection: "column",
            alignItems: "center",
            gap: portrait ? 6 : 2,
            width: "116%",
          }}
        >
          <div
            style={{
              fontFamily: "'Black Han Sans', 'Pretendard', sans-serif",
              fontSize: giantSize,
              lineHeight: 0.96,
              letterSpacing: "-0.03em",
              color: neon,
              textShadow: `0 10px 32px rgba(0, 0, 0, 0.54), 0 0 26px ${neon}66`,
              transform: `translateX(${kineticShift * 0.45}px)`,
              whiteSpace: "nowrap",
            }}
          >
            {activeBeat.headline}
          </div>
          <div
            style={{
              fontFamily: "'Black Han Sans', 'Pretendard', sans-serif",
              fontSize: Math.round(giantSize * 0.44),
              lineHeight: 0.92,
              letterSpacing: "0.06em",
              color: "transparent",
              WebkitTextStroke: `2px rgba(255,255,255,0.36)`,
              transform: `translateX(${-kineticShift}px)`,
              whiteSpace: "nowrap",
              textTransform: "uppercase",
              opacity: 0.85,
            }}
          >
            {repeatWord} · {repeatWord}
          </div>
        </div>
      </AbsoluteFill>
    );
  }

  // layer === "front": 좌상단 공식 네온 브랜드 뱃지 + 전면 보조 서브라인 필(인물 몸통 잘림 원천 방지)
  const badgeEnter = spring({
    frame,
    fps,
    config: { damping: 16, stiffness: 140 },
  });
  const padX = portrait ? 42 : 52;
  const padY = portrait ? 64 : 38;

  let subVisible = false;
  let subOpacity = 0;
  let subTranslateX = 0;
  if (activeBeat && activeBeat.subline && activeBeat.subline.trim().length > 0) {
    const localFrame = Math.max(0, Math.round((sec - activeBeat.startSec) * fps));
    const beatFrames = Math.max(12, Math.round((activeBeat.endSec - activeBeat.startSec) * fps));
    const visFrames = Math.min(Math.max(12, beatFrames - 4), Math.round(fps * 3.1));
    if (localFrame < visFrames) {
      subVisible = true;
      const subSpring = spring({
        frame: Math.max(0, localFrame - 3),
        fps,
        config: { damping: 16, stiffness: 170 },
      });
      const fadeOut = interpolate(
        localFrame,
        [Math.max(1, visFrames - 8), visFrames],
        [1, 0],
        { extrapolateLeft: "clamp", extrapolateRight: "clamp" }
      );
      subOpacity = subSpring * fadeOut;
      subTranslateX = interpolate(subSpring, [0, 1], [-18, 0]);
    }
  }

  return (
    <AbsoluteFill style={{ backgroundColor: "transparent", pointerEvents: "none" }}>
      {/* 좌상단 공식 네온 브랜드 뱃지 + 전면 서브라인 보조 태그 스택 */}
      <div
        style={{
          position: "absolute",
          top: padY,
          left: padX,
          display: "flex",
          flexDirection: "column",
          alignItems: "flex-start",
          gap: 10,
        }}
      >
        <div
          style={{
            display: "flex",
            alignItems: "center",
            gap: 11,
            padding: portrait ? "11px 20px" : "9px 18px",
            borderRadius: 999,
            backgroundColor: "rgba(10, 15, 28, 0.78)",
            border: `2px solid ${neon}`,
            boxShadow: `0 8px 24px rgba(0,0,0,0.34)`,
            transform: `translateY(${interpolate(badgeEnter, [0, 1], [-22, 0])}px)`,
            opacity: badgeEnter,
          }}
        >
          <div
            style={{
              width: 10,
              height: 10,
              borderRadius: "50%",
              backgroundColor: neon,
              boxShadow: `0 0 12px ${neon}`,
            }}
          />
          <span
            style={{
              fontFamily: "'Pretendard', sans-serif",
              fontWeight: 800,
              fontSize: portrait ? 23 : 20,
              color: "#FFFFFF",
              letterSpacing: "-0.01em",
            }}
          >
            {deptBadge || "충남도립대학교"}
          </span>
        </div>

        {subVisible && activeBeat?.subline ? (
          <div
            style={{
              display: "inline-flex",
              alignItems: "center",
              gap: 8,
              padding: portrait ? "7px 16px" : "6px 14px",
              borderRadius: 11,
              backgroundColor: "rgba(15, 23, 42, 0.82)",
              borderLeft: `4px solid ${neon}`,
              boxShadow: "0 6px 20px rgba(0,0,0,0.32)",
              transform: `translateX(${subTranslateX}px)`,
              opacity: subOpacity,
              maxWidth: portrait ? width - padX * 2 : Math.round(width * 0.34),
            }}
          >
            <span
              style={{
                fontFamily: "'Pretendard', sans-serif",
                fontWeight: 700,
                fontSize: portrait ? 19 : 16,
                color: "#F8FAFC",
                letterSpacing: "0.01em",
                whiteSpace: "nowrap",
                overflow: "hidden",
                textOverflow: "ellipsis",
              }}
            >
              {activeBeat.subline}
            </span>
          </div>
        ) : null}
      </div>

      {/* 네온 코너 프레임 브래킷 (우상단은 AI 기본법 표기 바 하단으로 배치해 겹침 방지) */}
      <div
        style={{
          position: "absolute",
          top: portrait ? padY + 56 : padY + 46,
          right: padX - 8,
          width: 28,
          height: 28,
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
          left: padX - 8,
          width: 32,
          height: 32,
          borderBottom: `4px solid ${neon}`,
          borderLeft: `4px solid ${neon}`,
          borderBottomLeftRadius: 8,
          opacity: 0.85,
        }}
      />
    </AbsoluteFill>
  );
};
