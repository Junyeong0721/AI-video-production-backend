import React from "react";
import { AbsoluteFill, interpolate, useCurrentFrame, useVideoConfig } from "remotion";
import type { TvcfBeat, TvcfOverlayProps } from "../types";
import { formatKineticHeadline, sampleAudioEnergy } from "../utils/kineticMotion";
import { AudioPulseBars, CinemaLightLeakLayer } from "../components/CinemaLightLeakLayer";

/**
 * 살목지 · 칸 라이언즈 영화 예고편 스타일 '시네마 트레일러' 컴포지션 (v4.0).
 * - 720p/1080p 비례 스케일 + 2.39:1 시네마 레터박스 + scdet 골드 라이트리크
 * - 얼굴 보호(Face-Safe) 우상단 에디토리얼 챕터 타이틀 + 확장 골드 헤어라인 + 숫자 카운트다운/오도미터 지원
 *   (중앙 얼굴 정면 클로즈업 훅을 가리지 않고 모든 컷에서 일관된 영화 예고편 타이포 리듬 유지!)
 */
export const CinemaTrailer: React.FC<TvcfOverlayProps> = ({
  layer,
  deptBadge,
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
  const gold = accentColor || "#E8D28A";
  const energy = sampleAudioEnergy(audioEnvelope, sec);

  const activeIdx = beats.findIndex((b) => sec >= b.startSec && sec < b.endSec);
  const activeBeat: TvcfBeat | undefined = activeIdx >= 0 ? beats[activeIdx] : undefined;

  if (layer === "behind") {
    if (!activeBeat) {
      return <AbsoluteFill style={{ backgroundColor: "transparent" }} />;
    }
    const localFrame = Math.max(0, Math.round((sec - activeBeat.startSec) * fps));
    const beatFrames = Math.max(24, Math.round((activeBeat.endSec - activeBeat.startSec) * fps));
    const opacity = interpolate(
      localFrame,
      [0, 14, Math.max(15, beatFrames - 14), beatFrames],
      [0, 0.36, 0.36, 0],
      { extrapolateLeft: "clamp", extrapolateRight: "clamp" }
    );
    const tracking = interpolate(localFrame, [0, beatFrames], [0.16, 0.30]);
    const charUnits = Math.max(4, activeBeat.headline.replace(/\s+/g, "").length + 1);
    const baseTrailer = portrait ? Math.round(width * 0.10) : Math.round(height * 0.11);
    const trailerSize = Math.max(Math.round(36 * s), Math.min(baseTrailer, Math.floor((width * 0.72) / charUnits)));

    return (
      <AbsoluteFill
        style={{
          backgroundColor: "transparent",
          justifyContent: "flex-start",
          alignItems: "center",
          paddingTop: portrait ? Math.round(height * 0.19) : Math.round(height * 0.11),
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
            textShadow: `0 ${Math.round(8 * s)}px ${Math.round(32 * s)}px rgba(0,0,0,0.65)`,
            whiteSpace: "nowrap",
          }}
        >
          {activeBeat.headline}
        </div>
      </AbsoluteFill>
    );
  }

  // layer === "front"
  const letterboxH = portrait ? 0 : Math.round(height * 0.058);
  const localFrame = activeBeat ? Math.max(0, Math.round((sec - activeBeat.startSec) * fps)) : 0;
  const beatDurFrames = activeBeat ? Math.max(30, Math.round((activeBeat.endSec - activeBeat.startSec) * fps)) : 60;
  const displayFrames = Math.min(beatDurFrames, Math.round(fps * 2.55));
  const titleOpacity = activeBeat
    ? interpolate(
        localFrame,
        [0, 10, Math.max(12, displayFrames - 12), displayFrames],
        [0, 1, 1, 0],
        { extrapolateLeft: "clamp", extrapolateRight: "clamp" }
      )
    : 0;
  const lineExpand = activeBeat
    ? interpolate(localFrame, [0, 18], [0, 1], { extrapolateLeft: "clamp", extrapolateRight: "clamp" })
    : 0;
  const kinetic = activeBeat
    ? formatKineticHeadline(activeBeat.headline, localFrame, fps)
    : { text: "", isCounting: false, hitBoost: 0 };

  const titleUnits = Math.max(4, kinetic.text.replace(/\s+/g, "").length + 1);
  const cardFontSize = Math.max(
    Math.round(24 * s),
    Math.min(Math.round((portrait ? 34 : 36) * s), Math.floor((width * (portrait ? 0.62 : 0.34)) / titleUnits))
  );

  return (
    <AbsoluteFill style={{ backgroundColor: "transparent", pointerEvents: "none" }}>
      <CinemaLightLeakLayer cutPointsSec={cutPointsSec} accentColor={gold} />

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

      {/* 좌상단 시네마 브랜드 바 + 10Hz 오디오 펄스 (9:16은 YouTube Shorts 상단 안전 존 준수) */}
      <div
        style={{
          position: "absolute",
          top: letterboxH > 0 ? Math.round(letterboxH * 0.26) : Math.round(112 * s),
          left: Math.round((portrait ? 38 : 56) * s),
          maxWidth: portrait ? width - Math.round(76 * s) : undefined,
          display: "flex",
          alignItems: "center",
          gap: Math.round(10 * s),
          fontFamily: "'Pretendard', sans-serif",
          fontWeight: 600,
          fontSize: Math.round((portrait ? 15 : 16) * s),
          letterSpacing: portrait ? "0.12em" : "0.20em",
          color: gold,
          opacity: 0.92,
          whiteSpace: "nowrap",
        }}
      >
        <span>{portrait ? `CNSU · ${deptBadge || "OFFICIAL FILM"}` : `CHUNGNAM STATE UNIVERSITY · ${deptBadge || "OFFICIAL FILM"}`}</span>
        <AudioPulseBars energy={energy} color={gold} scale={s * 0.85} />
      </div>

      {/* 각 컷 초반 2.55초 얼굴 보호(Face-Safe) 우상단 에디토리얼 챕터 타이틀 + 골드 헤어라인 */}
      {activeBeat && titleOpacity > 0.01 ? (
        <div
          style={{
            position: "absolute",
            top: letterboxH > 0 ? letterboxH + Math.round(28 * s) : Math.round(166 * s),
            right: Math.round((portrait ? 38 : 56) * s),
            display: "flex",
            flexDirection: "column",
            alignItems: "flex-end",
            opacity: titleOpacity,
            transform: `translateY(${interpolate(lineExpand, [0, 1], [10 * s, 0])}px)`,
          }}
        >
          <div
            style={{
              display: "flex",
              alignItems: "center",
              gap: Math.round(8 * s),
              marginBottom: Math.round(6 * s),
            }}
          >
            <span
              style={{
                fontFamily: "'Pretendard', sans-serif",
                fontWeight: 700,
                fontSize: Math.round(13 * s),
                letterSpacing: "0.22em",
                color: gold,
                textShadow: "0 2px 10px rgba(0,0,0,0.8)",
              }}
            >
              SCENE 0{activeIdx + 1}
            </span>
            <div
              style={{
                width: Math.round(48 * s * lineExpand),
                height: Math.max(1.5, Math.round(2 * s)),
                backgroundColor: gold,
              }}
            />
          </div>
          <div
            style={{
              fontFamily: "'Gowun Batang', serif",
              fontWeight: 700,
              fontSize: cardFontSize,
              letterSpacing: "0.08em",
              color: "#F8FAFC",
              padding: `${Math.round(8 * s)}px ${Math.round(18 * s)}px`,
              background: "linear-gradient(135deg, rgba(6, 12, 24, 0.72) 0%, rgba(15, 23, 42, 0.56) 100%)",
              borderRight: `${Math.round(3 * s)}px solid ${gold}`,
              borderRadius: `${Math.round(8 * s)}px 0 0 ${Math.round(8 * s)}px`,
              boxShadow: `0 ${Math.round(10 * s)}px ${Math.round(28 * s)}px rgba(0,0,0,0.45)`,
              textShadow: `0 ${Math.round(3 * s)}px ${Math.round(14 * s)}px rgba(0,0,0,0.8)`,
              fontVariantNumeric: "tabular-nums",
              whiteSpace: "nowrap",
            }}
          >
            {kinetic.text}
          </div>
          {activeBeat.subline ? (
            <div
              style={{
                marginTop: Math.round(6 * s),
                fontFamily: "'Pretendard', sans-serif",
                fontWeight: 500,
                fontSize: Math.round(14 * s),
                color: "rgba(241, 245, 249, 0.92)",
                letterSpacing: "0.04em",
                textShadow: "0 2px 12px rgba(0,0,0,0.85)",
              }}
            >
              {activeBeat.subline}
            </div>
          ) : null}
        </div>
      ) : null}
    </AbsoluteFill>
  );
};
