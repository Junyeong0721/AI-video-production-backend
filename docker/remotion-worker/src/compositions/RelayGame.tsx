import React from "react";
import { AbsoluteFill, interpolate, spring, useCurrentFrame, useVideoConfig } from "remotion";
import type { TvcfBeat, TvcfOverlayProps } from "../types";
import { formatKineticHeadline, sampleAudioEnergy } from "../utils/kineticMotion";
import { AudioPulseBars, CinemaLightLeakLayer } from "../components/CinemaLightLeakLayer";

/**
 * 도미노 생존게임 TVCF '릴레이 챌린지 · 3D 그라데이션 타이틀' 컴포지션 (v3.0).
 * 720p/1080p 비례 스케일 + 숫자 카운트업 + 오디오 반응 게이지 + scdet 광학 라이트리크 지원.
 */
export const RelayGame: React.FC<TvcfOverlayProps> = ({
  layer,
  deptBadge,
  accentColor,
  beats,
  audioEnvelope,
  cutPointsSec,
}) => {
  const frame = useCurrentFrame();
  const { fps, width, height, durationInFrames } = useVideoConfig();
  const sec = frame / fps;
  const portrait = height > width;
  const s = Math.max(0.85, (portrait ? width : height) / 720);
  const primary = accentColor && /^#[0-9a-fA-F]{6}$/.test(accentColor) ? accentColor : "#F59E0B";
  const energy = sampleAudioEnergy(audioEnvelope, sec);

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
            WebkitTextStroke: `${Math.round(4 * s)}px ${primary}AA`,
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
  const titleSize = portrait ? Math.round(width * 0.088) : Math.round(height * 0.084);
  const beatVisible = activeBeat && localFrame < Math.round(fps * 2.4);
  const kinetic = activeBeat
    ? formatKineticHeadline(activeBeat.headline, localFrame, fps)
    : { text: "", isCounting: false, hitBoost: 0 };

  const safePrimary = primary && /^#[0-9a-fA-F]{6}$/.test(primary) ? primary : "#F59E0B";
  return (
    <AbsoluteFill style={{ backgroundColor: "transparent", pointerEvents: "none" }}>
      <CinemaLightLeakLayer cutPointsSec={cutPointsSec} accentColor={primary} />

      {/* 상단 릴레이 진행 게이지 바 */}
      <div
        style={{
          position: "absolute",
          top: 0,
          left: 0,
          right: 0,
          height: Math.round(8 * s),
          backgroundColor: "rgba(15, 23, 42, 0.35)",
        }}
      >
        <div
          style={{
            width: `${progressPct}%`,
            height: "100%",
            background: `linear-gradient(90deg, #38BDF8 0%, ${primary} 100%)`,
            boxShadow: `0 0 ${Math.round((12 + energy * 14) * s)}px ${primary}`,
          }}
        />
      </div>

      {/* 좌상단 릴레이 스테이지 뱃지 (9:16은 YouTube Shorts 상단 UI 안전 존 준수) */}
      <div
        style={{
          position: "absolute",
          top: Math.round((portrait ? 114 : 34) * s),
          left: Math.round((portrait ? 38 : 48) * s),
          display: "flex",
          alignItems: "center",
          gap: Math.round(10 * s),
          backgroundColor: "rgba(15, 23, 42, 0.85)",
          border: `${Math.max(1.5, Math.round(2 * s))}px solid ${primary}`,
          borderRadius: Math.round(14 * s),
          padding: `${Math.round(8 * s)}px ${Math.round(18 * s)}px`,
        }}
      >
        <span
          style={{
            fontFamily: "'Black Han Sans', sans-serif",
            fontSize: Math.round((portrait ? 24 : 22) * s),
            color: primary,
          }}
        >
          STAGE {Math.max(1, activeIdx + 1)}
        </span>
        <span
          style={{
            fontFamily: "'Pretendard', sans-serif",
            fontWeight: 800,
            fontSize: Math.round((portrait ? 22 : 20) * s),
            color: "#FFFFFF",
          }}
        >
          {deptBadge || "충남도립대학교"}
        </span>
        <AudioPulseBars energy={energy} color={primary} scale={s} />
      </div>

      {/* 비트 초반 2.4초 펀치인 3D 그라데이션 타이틀 카드 */}
      {beatVisible && activeBeat ? (
        <div
          style={{
            position: "absolute",
            top: portrait ? Math.round(height * 0.175) : Math.round(height * 0.13),
            left: 0,
            right: 0,
            display: "flex",
            justifyContent: "center",
            transform: `scale(${interpolate(titleSpring, [0, 1], [0.65, 1]) * (1 + kinetic.hitBoost * 0.07)}) rotate(-2deg)`,
            opacity: interpolate(localFrame, [0, 4, Math.round(fps * 1.9), Math.round(fps * 2.4)], [0, 1, 1, 0], {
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
              padding: portrait
                ? `${Math.round(14 * s)}px ${Math.round(32 * s)}px`
                : `${Math.round(12 * s)}px ${Math.round(36 * s)}px`,
              borderRadius: Math.round(20 * s),
              border: `${Math.round(3 * s)}px solid #FFFFFF`,
              boxShadow: `0 ${Math.round(10 * s)}px 0 rgba(15,23,42,0.85), 0 ${Math.round(18 * s)}px ${Math.round(36 * s)}px rgba(0,0,0,0.45)`,
              letterSpacing: "-0.02em",
              fontVariantNumeric: "tabular-nums",
            }}
          >
            {kinetic.text}
          </div>
        </div>
      ) : null}
    </AbsoluteFill>
  );
};
