/**
 * v3.0 K-TVCF 키네틱 숫자 카운트업/다운 · 오디오 에너지 샘플링 유틸리티.
 *
 * - "등록금 0원" / "0원?" 감지 시 초반 0.7초 동안 320만 → 0원 고속 카운트다운 후 히트 펄스!
 * - "취업률 73.6%" / "100%" 등 퍼센트 수치 감지 시 0% → 목표 수치 고속 카운트업!
 * - "2027 수시모집" 등 입시 연도 감지 시 2024 → 2027 오도미터 팝인!
 * - audioEnvelope(10Hz RMS) 선형 보간으로 대사·음악 비트에 맞춘 자연스러운 글로우·이퀄라이저 반응!
 */

export interface KineticHeadlineResult {
  text: string;
  isCounting: boolean;
  hitBoost: number; // 0..1 peak right as counter locks onto target value
}

export function sampleAudioEnergy(
  envelope: number[] | undefined,
  sec: number,
  sampleRate = 10
): number {
  if (!envelope || envelope.length === 0) {
    return 0.28;
  }
  const exactIdx = Math.max(0, sec * sampleRate);
  const lo = Math.min(envelope.length - 1, Math.floor(exactIdx));
  const hi = Math.min(envelope.length - 1, lo + 1);
  const frac = exactIdx - lo;
  const v = envelope[lo] * (1 - frac) + envelope[hi] * frac;
  return Math.max(0, Math.min(1, Number.isFinite(v) ? v : 0.25));
}

export function isQuestionHook(headline: string | undefined): boolean {
  if (!headline) return false;
  const h = headline.trim();
  return h.includes("?") || h.endsWith("까") || h.includes("진짜");
}

function easeOutCubic(t: number): number {
  const c = Math.max(0, Math.min(1, t));
  return 1 - Math.pow(1 - c, 3);
}

export function formatKineticHeadline(
  rawHeadline: string,
  localFrame: number,
  fps: number
): KineticHeadlineResult {
  const headline = (rawHeadline || "").trim();
  if (!headline) {
    return { text: "", isCounting: false, hitBoost: 0 };
  }
  const safeFps = Math.max(15, fps || 24);
  const countFrames = Math.max(10, Math.round(safeFps * 0.72));

  // 1) "등록금 0원" / "0원?" -> 320만 -> 0원 TVCF 고속 카운트다운
  const zeroWonMatch = headline.match(/(.*?)0원(\??)$/);
  if (zeroWonMatch) {
    if (localFrame < countFrames) {
      const p = easeOutCubic(localFrame / countFrames);
      const valMan = Math.max(10, Math.round(320 * (1 - p) / 10) * 10);
      const prefix = zeroWonMatch[1];
      return {
        text: `${prefix}${valMan}만`,
        isCounting: true,
        hitBoost: 0,
      };
    }
    const post = localFrame - countFrames;
    const hitBoost = post < 8 ? Math.sin((post / 8) * Math.PI) : 0;
    return { text: headline, isCounting: false, hitBoost };
  }

  // 2) 퍼센트 수치 (예: "취업률 73.6%", "장학금 100%") -> 0% -> 목표치 카운트업
  const pctMatch = headline.match(/^(.*?)(\d+(?:\.\d+)?)%(.*)$/);
  if (pctMatch) {
    const target = parseFloat(pctMatch[2]);
    const hasDecimal = pctMatch[2].includes(".");
    if (Number.isFinite(target) && target > 0) {
      if (localFrame < countFrames) {
        const p = easeOutCubic(localFrame / countFrames);
        const cur = target * p;
        const formatted = hasDecimal ? cur.toFixed(1) : String(Math.round(cur));
        return {
          text: `${pctMatch[1]}${formatted}%${pctMatch[3]}`,
          isCounting: true,
          hitBoost: 0,
        };
      }
      const post = localFrame - countFrames;
      const hitBoost = post < 8 ? Math.sin((post / 8) * Math.PI) : 0;
      return { text: headline, isCounting: false, hitBoost };
    }
  }

  // 3) "2027" 입시 연도 고속 틱 (2024 -> 2027)
  const yearMatch = headline.match(/^(.*?)(2027)(.*)$/);
  if (yearMatch) {
    const yearFrames = Math.max(8, Math.round(safeFps * 0.42));
    if (localFrame < yearFrames) {
      const step = Math.min(3, Math.floor((localFrame / yearFrames) * 3));
      const yr = 2024 + step;
      return {
        text: `${yearMatch[1]}${yr}${yearMatch[3]}`,
        isCounting: true,
        hitBoost: 0,
      };
    }
    const post = localFrame - yearFrames;
    const hitBoost = post < 6 ? Math.sin((post / 6) * Math.PI) : 0;
    return { text: headline, isCounting: false, hitBoost };
  }

  return { text: headline, isCounting: false, hitBoost: 0 };
}
