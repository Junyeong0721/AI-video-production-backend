import React from "react";
import { AbsoluteFill, interpolate, useCurrentFrame, useVideoConfig } from "remotion";

interface CinemaLightLeakLayerProps {
  cutPointsSec?: number[];
  accentColor: string;
}

/**
 * v3.0 시네마 아나모픽 라이트리크(Light-Leak) 광학 컷 전환 오버레이.
 * FFmpeg scdet이 실측한 컷 경계(±0.16초)에만 은은한 빛 번짐이 스쳐 지나가며
 * AI 컷 전환을 상업 TVCF/DaVinci 스타일의 매끄러운 광학 전환으로 연결합니다.
 */
export const CinemaLightLeakLayer: React.FC<CinemaLightLeakLayerProps> = ({
  cutPointsSec,
  accentColor,
}) => {
  const frame = useCurrentFrame();
  const { fps } = useVideoConfig();
  if (!cutPointsSec || cutPointsSec.length === 0) {
    return null;
  }
  const sec = frame / fps;
  const halfWindow = 0.16;

  let activeDelta: number | null = null;
  for (const cutSec of cutPointsSec) {
    const d = sec - cutSec;
    if (Math.abs(d) <= halfWindow) {
      activeDelta = d;
      break;
    }
  }
  if (activeDelta === null) {
    return null;
  }

  // -0.16s -> 0.0s -> +0.16s : 부드러운 종형 곡선(최대 불투명도 0.28, 눈부심 방지)
  const norm = (activeDelta + halfWindow) / (halfWindow * 2); // 0..1
  const bell = Math.sin(norm * Math.PI);
  const opacity = Math.max(0, Math.min(0.30, bell * 0.30));
  const sweepLeft = interpolate(norm, [0, 1], [-28, 72]);

  const safeAccent = accentColor && /^#[0-9a-fA-F]{6}$/.test(accentColor) ? accentColor : "#38BDF8";

  return (
    <AbsoluteFill style={{ pointerEvents: "none", overflow: "hidden" }}>
      {/* 사선 골드·액센트 광원 스윕 */}
      <div
        style={{
          position: "absolute",
          top: "-18%",
          left: `${sweepLeft}%`,
          width: "56%",
          height: "136%",
          transform: "rotate(14deg)",
          background: `linear-gradient(90deg, rgba(255,255,255,0) 0%, ${safeAccent}55 38%, rgba(255,248,225,0.72) 52%, ${safeAccent}44 68%, rgba(255,255,255,0) 100%)`,
          opacity,
          filter: "blur(26px)",
        }}
      />
      {/* 화면 가장자리 미세 웜 할레이션 */}
      <div
        style={{
          position: "absolute",
          inset: 0,
          background: `radial-gradient(ellipse at ${Math.round(norm * 100)}% 45%, rgba(255,244,214,0.22) 0%, rgba(255,255,255,0) 65%)`,
          opacity: opacity * 0.9,
        }}
      />
    </AbsoluteFill>
  );
};

interface AudioPulseBarsProps {
  energy: number;
  color: string;
  scale?: number;
}

/**
 * v3.0 오디오 에너지 연동 3-바 방송 보이스 인디케이터.
 * 좌상단 공식 브랜드 뱃지 내부에 배치되어 대사·음악 강세에 맞춰 자연스럽게 호흡합니다.
 */
export const AudioPulseBars: React.FC<AudioPulseBarsProps> = ({
  energy,
  color,
  scale = 1,
}) => {
  const frame = useCurrentFrame();
  const base = Math.max(0.18, Math.min(1, energy));
  const phase = frame * 0.45;
  const h1 = Math.max(4, Math.round((5 + 11 * base * (0.65 + 0.35 * Math.abs(Math.sin(phase)))) * scale));
  const h2 = Math.max(5, Math.round((6 + 13 * base * (0.70 + 0.30 * Math.abs(Math.cos(phase * 1.15)))) * scale));
  const h3 = Math.max(4, Math.round((5 + 10 * base * (0.60 + 0.40 * Math.abs(Math.sin(phase * 0.85 + 1.2)))) * scale));
  const barW = Math.max(2, Math.round(3 * scale));
  const gap = Math.max(2, Math.round(2.5 * scale));

  return (
    <div
      style={{
        display: "inline-flex",
        alignItems: "center",
        gap,
        height: Math.round(18 * scale),
        marginLeft: Math.round(4 * scale),
      }}
    >
      {[h1, h2, h3].map((h, i) => (
        <div
          key={i}
          style={{
            width: barW,
            height: h,
            borderRadius: 99,
            backgroundColor: color,
            boxShadow: `0 0 ${Math.round(6 * scale)}px ${color}AA`,
          }}
        />
      ))}
    </div>
  );
};
