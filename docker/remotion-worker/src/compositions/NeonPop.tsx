import React from "react";
import { AbsoluteFill, interpolate, spring, useCurrentFrame, useVideoConfig } from "remotion";
import type { TvcfBeat, TvcfOverlayProps } from "../types";
import { formatKineticHeadline, isQuestionHook, sampleAudioEnergy } from "../utils/kineticMotion";
import { AudioPulseBars, CinemaLightLeakLayer } from "../components/CinemaLightLeakLayer";

/**
 * UNICON '네온 팝 · 인물 뒤 타이포' TVCF 컴포지션 (v3.0).
 *
 * - layer="behind": 상단 배경 존(y=10~36%) 초대형 네온 한글 타이포그래피 + 숫자 카운트다운/업 + 오디오 에너지 글로우 펄스.
 * - layer="front": 720p/1080p 비례 스케일 좌상단 브랜드 필(+실시간 보이스 바), 질문 훅 칩, 서브라인 필, 코너 브래킷, scdet 광학 라이트리크.
 */
export const NeonPop: React.FC<TvcfOverlayProps> = ({
  layer,
  deptBadge,
  brandTitle,
  accentColor,
  beats,
  audioEnvelope,
  cutPointsSec,
}) => {
  const frame = useCurrentFrame();
  const { fps, width, height } = useVideoConfig();
  const sec = frame / fps;
  const portrait = height > width;
  const s = Math.max(0.85, (portrait ? width : height) / 720);
  const neon = accentColor || "#B4FF00";
  const energy = sampleAudioEnergy(audioEnvelope, sec);

  const activeBeat: TvcfBeat | undefined = beats.find(
    (b) => sec >= b.startSec && sec < b.endSec
  );

  if (layer === "behind") {
    if (!activeBeat || activeBeat.placement === "front_side") {
      return <AbsoluteFill style={{ backgroundColor: "transparent" }} />;
    }
    const localFrame = Math.max(0, Math.round((sec - activeBeat.startSec) * fps));
    const beatFrames = Math.max(12, Math.round((activeBeat.endSec - activeBeat.startSec) * fps));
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
    const kinetic = formatKineticHeadline(activeBeat.headline, localFrame, fps);
    const hitScale = 1 + kinetic.hitBoost * 0.08 + energy * 0.015;
    const scale = interpolate(slam, [0, 1], [1.22, 1]) * hitScale;
    const translateY = interpolate(slam, [0, 1], [Math.round(28 * s), 0]);
    const kineticShift = interpolate(localFrame, [0, visibleFrames], [-12 * s, 12 * s]);
    const charUnits = Math.max(4, activeBeat.headline.replace(/\s+/g, "").length + 0.6);
    const maxFitPx = Math.floor((width * (portrait ? 0.82 : 0.56)) / charUnits);
    const baseGiant = portrait ? Math.round(width * 0.168) : Math.round(height * 0.155);
    const giantSize = Math.max(Math.round((portrait ? 46 : 52) * s), Math.min(baseGiant, maxFitPx));
    const repeatWord = (activeBeat.accentWord || activeBeat.headline || brandTitle).trim();
    const glowPx = Math.round((24 + energy * 16 + kinetic.hitBoost * 18) * s);

    return (
      <AbsoluteFill
        style={{
          backgroundColor: "transparent",
          justifyContent: "flex-start",
          alignItems: "center",
          paddingTop: portrait ? Math.round(height * 0.205) : Math.round(height * 0.098),
          paddingLeft: portrait ? 0 : Math.round(width * 0.05),
          overflow: "hidden",
          opacity: outOpacity,
        }}
      >
        <div
          style={{
            transform: `rotate(-2.0deg) scale(${scale}) translateY(${translateY}px)`,
            display: "flex",
            flexDirection: "column",
            alignItems: "center",
            gap: Math.round((portrait ? 6 : 2) * s),
            width: "116%",
          }}
        >
          <div
            style={{
              fontFamily: "'Black Han Sans', 'Pretendard', sans-serif",
              fontSize: giantSize,
              lineHeight: 0.96,
              letterSpacing: "-0.03em",
              color: kinetic.hitBoost > 0.35 ? "#FFFFFF" : neon,
              textShadow: `0 ${Math.round(10 * s)}px ${Math.round(32 * s)}px rgba(0, 0, 0, 0.56), 0 0 ${glowPx}px ${neon}88`,
              transform: `translateX(${kineticShift * 0.45}px)`,
              whiteSpace: "nowrap",
              fontVariantNumeric: "tabular-nums",
            }}
          >
            {kinetic.text}
          </div>
          <div
            style={{
              fontFamily: "'Black Han Sans', 'Pretendard', sans-serif",
              fontSize: Math.round(giantSize * 0.44),
              lineHeight: 0.92,
              letterSpacing: "0.06em",
              color: "transparent",
              WebkitTextStroke: `${Math.max(1.5, Math.round(2 * s))}px rgba(255,255,255,0.36)`,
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

  // layer === "front": 비례 스케일 좌상단 공식 네온 브랜드 뱃지 + 보이스 바 + 질문 훅 칩 + 서브라인 + 라이트리크
  const badgeEnter = spring({
    frame,
    fps,
    config: { damping: 16, stiffness: 140 },
  });
  const padX = Math.round((portrait ? 42 : 52) * s);
  const padY = Math.round((portrait ? 116 : 38) * s);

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
      subTranslateX = interpolate(subSpring, [0, 1], [-18 * s, 0]);
    }
  }
  const showHookChip = subVisible && isQuestionHook(activeBeat?.headline);
  let sideCardVisible = false;
  let sideCardOpacity = 0;
  let sideCardSlide = 0;
  let sideCardScale = 1;
  let sideCardText = "";
  let sideCardHit = 0;
  if (activeBeat && activeBeat.placement === "front_side") {
    const localFrame = Math.max(0, Math.round((sec - activeBeat.startSec) * fps));
    const beatFrames = Math.max(12, Math.round((activeBeat.endSec - activeBeat.startSec) * fps));
    const visFrames = Math.min(Math.max(12, beatFrames - 3), Math.round(fps * 3.0));
    if (localFrame < visFrames) {
      sideCardVisible = true;
      const enterSp = spring({ frame: localFrame, fps, config: { damping: 14, stiffness: 190 } });
      const fadeOut = interpolate(localFrame, [Math.max(1, visFrames - 7), visFrames], [1, 0], {
        extrapolateLeft: "clamp",
        extrapolateRight: "clamp",
      });
      const kin = formatKineticHeadline(activeBeat.headline, localFrame, fps);
      sideCardOpacity = enterSp * fadeOut;
      sideCardSlide = interpolate(enterSp, [0, 1], [24 * s, 0]);
      sideCardScale = 1 + kin.hitBoost * 0.08;
      sideCardText = kin.text;
      sideCardHit = kin.hitBoost;
    }
  }

  return (
    <AbsoluteFill style={{ backgroundColor: "transparent", pointerEvents: "none" }}>
      {/* scdet 컷 경계 0.16초 시네마 라이트리크 전환 */}
      <CinemaLightLeakLayer cutPointsSec={cutPointsSec} accentColor={neon} />

      {sideCardVisible && sideCardText ? (
        <div
          style={{
            position: "absolute",
            top: portrait ? padY + Math.round(138 * s) : padY + Math.round(52 * s),
            right: padX,
            padding: `${Math.round(10 * s)}px ${Math.round(20 * s)}px`,
            borderRadius: Math.round(16 * s),
            backgroundColor: "rgba(10, 15, 28, 0.86)",
            border: `${Math.max(1.5, Math.round(2 * s))}px solid ${neon}`,
            boxShadow: `0 ${Math.round(10 * s)}px ${Math.round(28 * s)}px rgba(0,0,0,0.46), 0 0 ${Math.round((14 + sideCardHit * 20) * s)}px ${neon}66`,
            transform: `rotate(-1.5deg) translateX(${sideCardSlide}px) scale(${sideCardScale})`,
            opacity: sideCardOpacity,
            maxWidth: portrait ? Math.round(width * 0.72) : undefined,
          }}
        >
          <span
            style={{
              fontFamily: "'Black Han Sans', 'Pretendard', sans-serif",
              fontSize: Math.round((portrait ? 34 : 42) * s),
              lineHeight: 1.04,
              letterSpacing: "-0.02em",
              color: sideCardHit > 0.35 ? "#FFFFFF" : neon,
              whiteSpace: "nowrap",
              fontVariantNumeric: "tabular-nums",
            }}
          >
            {sideCardText}
          </span>
        </div>
      ) : null}

      {/* 좌상단 공식 네온 브랜드 뱃지 + 전면 서브라인 보조 태그 스택 */}
      <div
        style={{
          position: "absolute",
          top: padY,
          left: padX,
          display: "flex",
          flexDirection: "column",
          alignItems: "flex-start",
          gap: Math.round(10 * s),
        }}
      >
        <div
          style={{
            display: "flex",
            alignItems: "center",
            gap: Math.round(11 * s),
            padding: portrait
              ? `${Math.round(11 * s)}px ${Math.round(20 * s)}px`
              : `${Math.round(9 * s)}px ${Math.round(18 * s)}px`,
            borderRadius: 999,
            backgroundColor: "rgba(10, 15, 28, 0.80)",
            border: `${Math.max(1.5, Math.round(2 * s))}px solid ${neon}`,
            boxShadow: `0 ${Math.round(8 * s)}px ${Math.round(24 * s)}px rgba(0,0,0,0.34), 0 0 ${Math.round((8 + energy * 14) * s)}px ${neon}44`,
            transform: `translateY(${interpolate(badgeEnter, [0, 1], [-22 * s, 0])}px)`,
            maxWidth: portrait ? width - padX * 2 : Math.round(width * 0.36),
            opacity: badgeEnter,
          }}
        >
          <div
            style={{
              width: Math.round(10 * s),
              height: Math.round(10 * s),
              borderRadius: "50%",
              backgroundColor: neon,
              boxShadow: `0 0 ${Math.round(12 * s)}px ${neon}`,
              flexShrink: 0,
            }}
          />
          <span
            style={{
              fontFamily: "'Pretendard', sans-serif",
              fontWeight: 800,
              fontSize: Math.round((portrait ? 23 : 20) * s),
              color: "#FFFFFF",
              letterSpacing: "-0.01em",
              whiteSpace: "nowrap",
              overflow: "hidden",
              textOverflow: "ellipsis",
            }}
          >
            {deptBadge || "충남도립대학교"}
          </span>
          <AudioPulseBars energy={energy} color={neon} scale={s} />
        </div>

        {subVisible && activeBeat?.subline ? (
          <div
            style={{
              display: "inline-flex",
              alignItems: "center",
              gap: Math.round(8 * s),
              padding: portrait
                ? `${Math.round(7 * s)}px ${Math.round(16 * s)}px`
                : `${Math.round(6 * s)}px ${Math.round(14 * s)}px`,
              borderRadius: Math.round(11 * s),
              backgroundColor: "rgba(15, 23, 42, 0.84)",
              borderLeft: `${Math.round(4 * s)}px solid ${neon}`,
              boxShadow: `0 ${Math.round(6 * s)}px ${Math.round(20 * s)}px rgba(0,0,0,0.34)`,
              transform: `translateX(${subTranslateX}px)`,
              opacity: subOpacity,
              maxWidth: portrait ? width - padX * 2 : Math.round(width * 0.34),
            }}
          >
            {showHookChip ? (
              <span
                style={{
                  fontFamily: "'Pretendard', sans-serif",
                  fontWeight: 900,
                  fontSize: Math.round(12 * s),
                  padding: `${Math.round(2 * s)}px ${Math.round(7 * s)}px`,
                  borderRadius: Math.round(6 * s),
                  backgroundColor: neon,
                  color: "#0A0F1C",
                  letterSpacing: "0.04em",
                  flexShrink: 0,
                }}
              >
                CHECK
              </span>
            ) : null}
            <span
              style={{
                fontFamily: "'Pretendard', sans-serif",
                fontWeight: 700,
                fontSize: Math.round((portrait ? 19 : 16) * s),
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

      {/* 네온 코너 프레임 브래킷 (16:9는 AI 표기 바 하단, 9:16은 YouTube Shorts/Reels 상단·하단 UI 안전 존 준수) */}
      <div
        style={{
          position: "absolute",
          top: portrait ? padY + Math.round(6 * s) : padY + Math.round(46 * s),
          right: padX - Math.round(8 * s),
          width: Math.round(28 * s),
          height: Math.round(28 * s),
          borderTop: `${Math.max(2, Math.round(3.5 * s))}px solid ${neon}`,
          borderRight: `${Math.max(2, Math.round(3.5 * s))}px solid ${neon}`,
          borderTopRightRadius: Math.round(8 * s),
          opacity: 0.72 + energy * 0.24,
        }}
      />
      <div
        style={{
          position: "absolute",
          bottom: Math.round((portrait ? 290 : 40) * s),
          left: padX - Math.round(8 * s),
          width: Math.round(32 * s),
          height: Math.round(32 * s),
          borderBottom: `${Math.max(2, Math.round(4 * s))}px solid ${neon}`,
          borderLeft: `${Math.max(2, Math.round(4 * s))}px solid ${neon}`,
          borderBottomLeftRadius: Math.round(8 * s),
          opacity: 0.76 + energy * 0.22,
        }}
      />
    </AbsoluteFill>
  );
};
