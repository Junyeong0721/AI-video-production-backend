import React from "react";
import { Composition, staticFile } from "remotion";
import { NeonPop } from "./compositions/NeonPop";
import { StudioFrame } from "./compositions/StudioFrame";
import { RelayGame } from "./compositions/RelayGame";
import { CinemaTrailer } from "./compositions/CinemaTrailer";
import { EndingCard } from "./compositions/EndingCard";
import type { EndingCardProps, TvcfOverlayProps } from "./types";

const FontStyleInjector: React.FC = () => (
  <style>{`
    @font-face {
      font-family: 'Pretendard';
      src: url('${staticFile("fonts/Pretendard-SemiBold.otf")}') format('opentype');
      font-weight: 600;
      font-style: normal;
    }
    @font-face {
      font-family: 'Pretendard';
      src: url('${staticFile("fonts/Pretendard-Bold.otf")}') format('opentype');
      font-weight: 700;
      font-style: normal;
    }
    @font-face {
      font-family: 'Pretendard';
      src: url('${staticFile("fonts/Pretendard-Black.otf")}') format('opentype');
      font-weight: 900;
      font-style: normal;
    }
    @font-face {
      font-family: 'Black Han Sans';
      src: url('${staticFile("fonts/BlackHanSans-Regular.ttf")}') format('truetype');
      font-weight: 400;
      font-style: normal;
    }
    @font-face {
      font-family: 'Gowun Batang';
      src: url('${staticFile("fonts/GowunBatang-Bold.ttf")}') format('truetype');
      font-weight: 700;
      font-style: normal;
    }
  `}</style>
);

const TvcfOverlayRouter: React.FC<TvcfOverlayProps> = (props) => {
  return (
    <>
      <FontStyleInjector />
      {props.template === "studio_frame" ? (
        <StudioFrame {...props} />
      ) : props.template === "relay_game" ? (
        <RelayGame {...props} />
      ) : props.template === "cinema_trailer" ? (
        <CinemaTrailer {...props} />
      ) : (
        <NeonPop {...props} />
      )}
    </>
  );
};

const defaultProps: TvcfOverlayProps = {
  template: "neon_pop",
  layer: "behind",
  width: 1280,
  height: 720,
  fps: 24,
  durationSec: 15,
  deptBadge: "충남도립대학교 · 컴퓨터공학과",
  brandTitle: "충남도립대학교",
  accentColor: "#B4FF00",
  beats: [
    { startSec: 0.4, endSec: 4.5, headline: "등록금 0원", subline: "충남도립대학교 전액장학금", accentWord: "ZERO" },
    { startSec: 5.0, endSec: 9.8, headline: "실무 중심 AI", subline: "최신 실습실 100% 프로젝트", accentWord: "PRACTICE" },
    { startSec: 10.2, endSec: 14.5, headline: "2027 수시", subline: "지금 바로 지원하세요", accentWord: "CNSU" },
  ],
};

const EndingCardWrapper: React.FC<EndingCardProps> = (props) => (
  <>
    <FontStyleInjector />
    <EndingCard {...props} />
  </>
);

const defaultEndingProps: EndingCardProps = {
  width: 1280,
  height: 720,
  fps: 24,
  durationSec: 2.5,
  badge: "충남도립대학교",
  headline: "충남도립대학교",
  subline: "등록금 0원 · 신입생 전액장학금",
  cta: "2027 수시모집 · cnsu.ac.kr",
  accentColor: "#E8D28A",
};

export const RemotionRoot: React.FC = () => {
  return (
    <>
      <Composition
        id="TvcfOverlay"
        component={TvcfOverlayRouter as unknown as React.FC<Record<string, unknown>>}
        durationInFrames={360}
        fps={24}
        width={1280}
        height={720}
        defaultProps={defaultProps as unknown as Record<string, unknown>}
        calculateMetadata={({ props }) => {
          const p = props as unknown as TvcfOverlayProps;
          const fps = Math.max(15, Math.min(60, Math.round(p.fps || 24)));
          const durationSec = Math.max(2, Math.min(45, Number(p.durationSec || 15)));
          const width = Math.max(320, Math.min(1920, Math.round(p.width || 1280)));
          const height = Math.max(320, Math.min(1920, Math.round(p.height || 720)));
          return {
            fps,
            width,
            height,
            durationInFrames: Math.max(24, Math.round(durationSec * fps)),
          };
        }}
      />
      <Composition
        id="EndingCard"
        component={EndingCardWrapper as unknown as React.FC<Record<string, unknown>>}
        durationInFrames={60}
        fps={24}
        width={1280}
        height={720}
        defaultProps={defaultEndingProps as unknown as Record<string, unknown>}
        calculateMetadata={({ props }) => {
          const p = props as unknown as EndingCardProps;
          const fps = Math.max(15, Math.min(60, Math.round(p.fps || 24)));
          const durationSec = Math.max(1.5, Math.min(6.0, Number(p.durationSec || 2.5)));
          const width = Math.max(320, Math.min(1920, Math.round(p.width || 1280)));
          const height = Math.max(320, Math.min(1920, Math.round(p.height || 720)));
          return {
            fps,
            width,
            height,
            durationInFrames: Math.max(24, Math.round(durationSec * fps)),
          };
        }}
      />
    </>
  );
};
