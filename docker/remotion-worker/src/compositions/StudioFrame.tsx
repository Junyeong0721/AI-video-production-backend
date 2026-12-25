import React from "react";
import { AbsoluteFill, interpolate, spring, useCurrentFrame, useVideoConfig } from "remotion";
import type { TvcfBeat, TvcfOverlayProps } from "../types";
import { formatKineticHeadline, isQuestionHook, sampleAudioEnergy } from "../utils/kineticMotion";
import { AudioPulseBars, CinemaLightLeakLayer } from "../components/CinemaLightLeakLayer";

/**
 * NH TVCF '스튜디오 프레임 · 인물 뒤 헤드라인' 컴포지션 (v3.0).
 *
 * - layer="behind": 상단 안전 존(y=8~22%) 화이트 에디토리얼 타이포 + 숫자 카운트다운/업(320만→0원 / 0%→73.6%) + 히트 글로우.
 * - layer="front": 720p/1080p 비례 스케일 라운드 창틀(EndingCard 정렬·AI 표기 0% 겹침) + 오디오 반응 보이스 바 + 질문 훅 칩 + scdet 라이트리크.
 */
export const StudioFrame: React.FC<TvcfOverlayProps> = ({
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
  const accent = accentColor || "#38BDF8";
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
    const kinetic = formatKineticHeadline(activeBeat.headline, localFrame, fps);
    const charUnits = Math.max(4, activeBeat.headline.replace(/\s+/g, "").length + 0.6);
    const baseHead = portrait ? Math.round(width * 0.118) : Math.round(height * 0.108);
    const headSize = Math.max(Math.round(38 * s), Math.min(baseHead, Math.floor((width * (portrait ? 0.78 : 0.54)) / charUnits)));
    const popScale = 1 + kinetic.hitBoost * 0.065;

    return (
      <AbsoluteFill
        style={{
          backgroundColor: "transparent",
          justifyContent: "flex-start",
          alignItems: "center",
          paddingTop: portrait ? Math.round(height * 0.205) : Math.round(height * 0.080),
          paddingLeft: portrait ? 0 : Math.round(width * 0.03),
          opacity: outOpacity,
        }}
      >
        <div
          style={{
            transform: `translateY(${interpolate(rise, [0, 1], [Math.round(36 * s), 0])}px) scale(${popScale})`,
            opacity: rise,
            textAlign: "center",
            padding: `0 ${Math.round(48 * s)}px`,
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
              textShadow: `0 ${Math.round(10 * s)}px ${Math.round(36 * s)}px rgba(10, 22, 44, 0.78), 0 0 ${Math.round((12 + kinetic.hitBoost * 24 + energy * 10) * s)}px ${accent}66`,
              whiteSpace: "nowrap",
              fontVariantNumeric: "tabular-nums",
            }}
          >
            {kinetic.text}
          </div>
        </div>
      </AbsoluteFill>
    );
  }

  // layer === "front": EndingCard와 정렬 · 16:9는 AI 표기 바(y<=64) 회피, 9:16은 YouTube Shorts/Reels 상단·하단 UI 안전 존 준수 (v4.1)
  const topInset = Math.round((portrait ? 112 : 54) * s);
  const sideInset = Math.round((portrait ? 30 : 42) * s);
  const bottomInset = Math.round((portrait ? 270 : 28) * s);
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
    subSlideX = interpolate(subSpring, [0, 1], [-16 * s, 0]);
  }
  const showHookChip = subVisible && isQuestionHook(activeBeat?.headline);
  // v3.1 RVM 아트디렉터 적응형 배치: 클로즈업 샷에서 머리가 상단 중앙을 가릴 때 우상단(AI 워터마크 아래)에 K-TVCF 플로팅 헤드라인 카드 노출
  let sideCardVisible = false;
  let sideCardOpacity = 0;
  let sideCardSlide = 0;
  let sideCardScale = 1;
  let sideCardText = "";
  let sideCardHit = 0;
  if (activeBeat && activeBeat.placement === "front_side") {
    const localFrame = Math.max(0, Math.round((sec - activeBeat.startSec) * fps));
    const beatFrames = Math.max(12, Math.round((activeBeat.endSec - activeBeat.startSec) * fps));
    const visFrames = Math.min(Math.max(12, beatFrames - 3), Math.round(fps * 2.9));
    if (localFrame < visFrames) {
      sideCardVisible = true;
      const enterSp = spring({ frame: localFrame, fps, config: { damping: 15, stiffness: 175 } });
      const fadeOut = interpolate(localFrame, [Math.max(1, visFrames - 7), visFrames], [1, 0], {
        extrapolateLeft: "clamp",
        extrapolateRight: "clamp",
      });
      const kin = formatKineticHeadline(activeBeat.headline, localFrame, fps);
      sideCardOpacity = enterSp * fadeOut;
      sideCardSlide = interpolate(enterSp, [0, 1], [24 * s, 0]);
      sideCardScale = 1 + kin.hitBoost * 0.07;
      sideCardText = kin.text;
      sideCardHit = kin.hitBoost;
    }
  }

  return (
    <AbsoluteFill style={{ backgroundColor: "transparent", pointerEvents: "none" }}>
      {/* scdet 컷 경계 0.16초 시네마 라이트리크 전환 */}
      <CinemaLightLeakLayer cutPointsSec={cutPointsSec} accentColor={accent} />

      <div
        style={{
          position: "absolute",
          top: topInset,
          left: sideInset,
          right: sideInset,
          bottom: bottomInset,
          borderRadius: Math.round(26 * s),
          border: `${Math.max(2, Math.round(2.5 * s))}px solid rgba(255, 255, 255, 0.62)`,
          boxShadow: `inset 0 0 0 1px ${accent}66, 0 0 ${Math.round((8 + energy * 14) * s)}px ${accent}22`,
          overflow: "hidden",
          opacity: enter,
        }}
      >
        {/* v6.1 하단 자막 시인성 확보용 라운드 프레임 내부 소프트 그라데이션 스크림 (밝은 흰 조리복·강의실 배경 대비 향상 + 9:16 경계 100% 정렬) */}
        <div
          style={{
            position: "absolute",
            left: 0,
            right: 0,
            bottom: 0,
            height: portrait ? "22%" : "24%",
            background:
              "linear-gradient(to top, rgba(4, 10, 22, 0.58) 0%, rgba(4, 10, 22, 0.24) 52%, rgba(4, 10, 22, 0) 100%)",
          }}
        />
      </div>
      {sideCardVisible && sideCardText ? (
        <div
          style={{
            position: "absolute",
            top: portrait ? topInset + Math.round(138 * s) : topInset + Math.round(16 * s),
            right: sideInset + Math.round(20 * s),
            display: "flex",
            flexDirection: "column",
            alignItems: "flex-end",
            padding: `${Math.round(11 * s)}px ${Math.round(20 * s)}px`,
            borderRadius: Math.round(16 * s),
            backgroundColor: "rgba(10, 24, 48, 0.84)",
            border: `${Math.max(1.5, Math.round(2 * s))}px solid ${accent}`,
            boxShadow: `0 ${Math.round(10 * s)}px ${Math.round(28 * s)}px rgba(0,0,0,0.45), 0 0 ${Math.round((12 + sideCardHit * 20) * s)}px ${accent}55`,
            transform: `translateX(${sideCardSlide}px) scale(${sideCardScale})`,
            opacity: sideCardOpacity,
            maxWidth: portrait ? Math.round(width * 0.68) : Math.round(width * 0.31),
          }}
        >
          <span
            style={{
              fontFamily: "'Pretendard', sans-serif",
              fontWeight: 900,
              fontSize: Math.round((portrait ? 32 : 38) * s),
              lineHeight: 1.08,
              letterSpacing: "-0.03em",
              color: "#FFFFFF",
              whiteSpace: "nowrap",
              fontVariantNumeric: "tabular-nums",
              textShadow: `0 0 ${Math.round(14 * s)}px ${accent}66`,
            }}
          >
            {sideCardText}
          </span>
        </div>
      ) : null}
      <div
        style={{
          position: "absolute",
          top: topInset + Math.round(16 * s),
          left: sideInset + Math.round(20 * s),
          display: "flex",
          flexDirection: "column",
          alignItems: "flex-start",
          gap: Math.round(8 * s),
        }}
      >
        <div
          style={{
            display: "inline-flex",
            alignItems: "center",
            gap: Math.round(10 * s),
            backgroundColor: "rgba(15, 39, 68, 0.86)",
            padding: `${Math.round(8 * s)}px ${Math.round(18 * s)}px`,
            borderRadius: 999,
            border: `${Math.max(1.5, Math.round(1.5 * s))}px solid ${accent}`,
            boxShadow: `0 ${Math.round(6 * s)}px ${Math.round(20 * s)}px rgba(0,0,0,0.32)`,
            maxWidth: portrait ? width - sideInset * 2 - Math.round(40 * s) : Math.round(width * 0.34),
            opacity: enter,
          }}
        >
          <span
            style={{
              fontFamily: "'Pretendard', sans-serif",
              fontWeight: 800,
              fontSize: Math.round((portrait ? 22 : 19) * s),
              color: "#FFFFFF",
              letterSpacing: "0.02em",
              whiteSpace: "nowrap",
              overflow: "hidden",
              textOverflow: "ellipsis",
            }}
          >
            {deptBadge || brandTitle || "충남도립대학교"}
          </span>
          <AudioPulseBars energy={energy} color={accent} scale={s} />
        </div>

        {subVisible && activeBeat?.subline ? (
          <div
            style={{
              display: "inline-flex",
              alignItems: "center",
              gap: Math.round(7 * s),
              padding: portrait
                ? `${Math.round(6 * s)}px ${Math.round(15 * s)}px`
                : `${Math.round(5 * s)}px ${Math.round(14 * s)}px`,
              borderRadius: Math.round(10 * s),
              backgroundColor: "rgba(12, 24, 44, 0.84)",
              borderLeft: `${Math.round(3.5 * s)}px solid ${accent}`,
              boxShadow: `0 ${Math.round(6 * s)}px ${Math.round(18 * s)}px rgba(0,0,0,0.34)`,
              transform: `translateX(${subSlideX}px)`,
              opacity: subOpacity,
              maxWidth: portrait ? width - sideInset * 2 - Math.round(40 * s) : Math.round(width * 0.30),
            }}
          >
            {showHookChip ? (
              <span
                style={{
                  fontFamily: "'Pretendard', sans-serif",
                  fontWeight: 800,
                  fontSize: Math.round(11 * s),
                  padding: `${Math.round(2 * s)}px ${Math.round(6 * s)}px`,
                  borderRadius: Math.round(5 * s),
                  backgroundColor: accent,
                  color: "#0B192E",
                  letterSpacing: "0.03em",
                  flexShrink: 0,
                }}
              >
                Q&amp;A
              </span>
            ) : null}
            <span
              style={{
                fontFamily: "'Pretendard', sans-serif",
                fontWeight: 700,
                fontSize: Math.round((portrait ? 18 : 15) * s),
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
