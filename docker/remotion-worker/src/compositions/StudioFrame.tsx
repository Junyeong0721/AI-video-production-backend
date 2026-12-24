import React from "react";
import { AbsoluteFill, interpolate, spring, useCurrentFrame, useVideoConfig } from "remotion";
import type { TvcfBeat, TvcfOverlayProps } from "../types";

/**
 * NH TVCF '스튜디오 프레임 · 인물 뒤 헤드라인' 컴포지션 (v2.2.2).
 *
 * - layer="behind": 인물 정수리 상단 안전 존(y=9~24%)에 배치되어 3D 깊이감과 100% 가독성을 양립하는 대형 화이트 에디토리얼 타이포.
 * - layer="front": 우상단 AI 표기 바(y=16~46)를 침범하지 않고 EndingCard와 정렬되는 라운드 스튜디오 프레임(top=54px) +
 *                  좌상단 브랜드 필 & 고대비 반투명 서브라인 필(인물 머리 잘림·흰 배경 저대비 원천 해결).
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
    // v2.3: OTS 클로즈업에서 배우 얼굴·표정이 시원하게 살도록 초반 2.9초 임팩트 노출 후 깨끗하게 페이드아웃
    const visibleFrames = Math.min(Math.max(12, beatFrames - 4), Math.round(fps * 2.9));
    if (localFrame >= visibleFrames) {
      return <AbsoluteFill style={{ backgroundColor: "transparent" }} />;
    }
    const rise = spring({
      frame: localFrame,
      fps,
      config: { damping: 18, stiffness: 135 },
    });
    const outOpacity = interpolate(
      localFrame,
      [Math.max(1, visibleFrames - 8), visibleFrames],
      [1, 0],
      { extrapolateLeft: "clamp", extrapolateRight: "clamp" }
    );
    // v2.3: OTS 좌/우 1/3 인물 머리 위로 첫·끝 글자 가림 없이 100% 판독되도록 상단 안전 높이와 절제된 에디토리얼 크기 적용
    const charUnits = Math.max(4, activeBeat.headline.replace(/\s+/g, "").length + 0.6);
    const baseHead = portrait ? Math.round(width * 0.118) : Math.round(height * 0.108);
    const headSize = Math.max(38, Math.min(baseHead, Math.floor((width * (portrait ? 0.78 : 0.54)) / charUnits)));

    return (
      <AbsoluteFill
        style={{
          backgroundColor: "transparent",
          justifyContent: "flex-start",
          alignItems: "center",
          paddingTop: portrait ? Math.round(height * 0.11) : Math.round(height * 0.080),
          paddingLeft: portrait ? 0 : Math.round(width * 0.03),
          opacity: outOpacity,
        }}
      >
        <div
          style={{
            transform: `translateY(${interpolate(rise, [0, 1], [36, 0])}px)`,
            opacity: rise,
            textAlign: "center",
            padding: "0 48px",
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
              textShadow: `0 10px 36px rgba(10, 22, 44, 0.78), 0 2px 10px rgba(0, 0, 0, 0.50)`,
              whiteSpace: "nowrap",
            }}
          >
            {activeBeat.headline}
          </div>
        </div>
      </AbsoluteFill>
    );
  }

  // layer === "front": EndingCard(padY=54)와 정확히 정렬되어 AI 표기 바(y<=46)와 0% 겹침을 보장하는 라운드 창틀 + 브랜드·서브라인 스택
  const topInset = portrait ? 78 : 54;
  const sideInset = portrait ? 28 : 42;
  const bottomInset = portrait ? 190 : 28;
  const enter = spring({ frame, fps, config: { damping: 20, stiffness: 100 } });

  let subVisible = false;
  let subOpacity = 0;
  let subSlideX = 0;
  if (activeBeat && activeBeat.subline && activeBeat.subline.trim().length > 0) {
    const localFrame = Math.max(0, Math.round((sec - activeBeat.startSec) * fps));
    const beatFrames = Math.max(12, Math.round((activeBeat.endSec - activeBeat.startSec) * fps));
    subVisible = true;
    const subSpring = spring({
      frame: Math.max(0, localFrame - 3),
      fps,
      config: { damping: 16, stiffness: 160 },
    });
    const fadeOut = interpolate(
      localFrame,
      [Math.max(1, beatFrames - 9), beatFrames],
      [1, 0],
      { extrapolateLeft: "clamp", extrapolateRight: "clamp" }
    );
    subOpacity = subSpring * fadeOut;
    subSlideX = interpolate(subSpring, [0, 1], [-16, 0]);
  }

  return (
    <AbsoluteFill style={{ backgroundColor: "transparent", pointerEvents: "none" }}>
      <div
        style={{
          position: "absolute",
          top: topInset,
          left: sideInset,
          right: sideInset,
          bottom: bottomInset,
          borderRadius: 26,
          border: `2.5px solid rgba(255, 255, 255, 0.62)`,
          boxShadow: `inset 0 0 0 1px ${accent}55`,
          opacity: enter,
        }}
      />
      <div
        style={{
          position: "absolute",
          top: topInset + 16,
          left: sideInset + 20,
          display: "flex",
          flexDirection: "column",
          alignItems: "flex-start",
          gap: 8,
        }}
      >
        <div
          style={{
            display: "inline-flex",
            alignItems: "center",
            gap: 10,
            backgroundColor: "rgba(15, 39, 68, 0.86)",
            padding: "8px 18px",
            borderRadius: 999,
            border: `1.5px solid ${accent}`,
            boxShadow: "0 6px 20px rgba(0,0,0,0.32)",
            opacity: enter,
          }}
        >
          <span
            style={{
              fontFamily: "'Pretendard', sans-serif",
              fontWeight: 800,
              fontSize: portrait ? 22 : 19,
              color: "#FFFFFF",
              letterSpacing: "0.02em",
            }}
          >
            {deptBadge || brandTitle || "충남도립대학교"}
          </span>
        </div>

        {subVisible && activeBeat?.subline ? (
          <div
            style={{
              display: "inline-flex",
              alignItems: "center",
              padding: portrait ? "6px 15px" : "5px 14px",
              borderRadius: 10,
              backgroundColor: "rgba(12, 24, 44, 0.82)",
              borderLeft: `3.5px solid ${accent}`,
              boxShadow: "0 6px 18px rgba(0,0,0,0.34)",
              transform: `translateX(${subSlideX}px)`,
              opacity: subOpacity,
              maxWidth: portrait ? width - sideInset * 2 - 40 : Math.round(width * 0.30),
            }}
          >
            <span
              style={{
                fontFamily: "'Pretendard', sans-serif",
                fontWeight: 700,
                fontSize: portrait ? 18 : 15,
                color: "#E0F2FE",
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
    </AbsoluteFill>
  );
};
