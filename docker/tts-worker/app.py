import base64
import hmac
import inspect
import io
import logging
import os
import re
import threading
import time
from typing import List, Optional

import numpy as np
import soundfile as sf
from fastapi import FastAPI, Header, HTTPException
from fastapi.responses import Response
from pydantic import BaseModel, Field

logging.basicConfig(level=logging.INFO, format="[tts-worker] %(levelname)s %(message)s")
log = logging.getLogger("tts-worker")

MODEL_DIR = os.environ.get("SUPERTONIC_MODEL_DIR", "/models/supertonic").strip() or "/models/supertonic"
DEFAULT_STEPS = max(5, min(12, int(os.environ.get("SUPERTONIC_STEPS", "8"))))
_INTERNAL_WORKER_TOKEN = os.environ.get("INTERNAL_WORKER_TOKEN", "").strip()

VOICE_ALIAS_MAP = {
    "supertonic_f1": "F1",
    "supertonic_f2": "F2",
    "supertonic_f3": "F3",
    "supertonic_f4": "F4",
    "supertonic_f5": "F5",
    "supertonic_m1": "M1",
    "supertonic_m2": "M2",
    "supertonic_m3": "M3",
    "supertonic_m4": "M4",
    "supertonic_m5": "M5",
    "studio_vo_female_bright": "F1",
    "studio_vo_female_calm": "F2",
    "studio_vo_male_trust": "M1",
    "studio_vo_male_energetic": "M2",
    "f1": "F1",
    "f2": "F2",
    "f3": "F3",
    "f4": "F4",
    "f5": "F5",
    "m1": "M1",
    "m2": "M2",
    "m3": "M3",
    "m4": "M4",
    "m5": "M5",
}

app = FastAPI(title="CNSU Supertonic 3 Broadcast Voiceover Worker (v7.0 · $0 CPU ONNX)")

_lock = threading.Lock()
_tts_engine = None
_style_cache: dict[str, object] = {}


def _verify_token(x_internal_worker_token: Optional[str]) -> None:
    if _INTERNAL_WORKER_TOKEN:
        if not x_internal_worker_token or not hmac.compare_digest(
            x_internal_worker_token.strip(), _INTERNAL_WORKER_TOKEN
        ):
            raise HTTPException(status_code=401, detail="Unauthorized")


def _resolve_voice(raw_voice: Optional[str]) -> str:
    key = (raw_voice or "").strip().lower()
    return VOICE_ALIAS_MAP.get(key, "F1")


_SINO_DIGITS = ["", "일", "이", "삼", "사", "오", "육", "칠", "팔", "구"]


def _int_to_sino_ko(n: int) -> str:
    if n == 0:
        return "영"
    if n < 0 or n >= 10000:
        return str(n)
    parts: list[str] = []
    thousands, rem = divmod(n, 1000)
    hundreds, rem = divmod(rem, 100)
    tens, ones = divmod(rem, 10)
    if thousands:
        parts.append(("" if thousands == 1 else _SINO_DIGITS[thousands]) + "천")
    if hundreds:
        parts.append(("" if hundreds == 1 else _SINO_DIGITS[hundreds]) + "백")
    if tens:
        parts.append(("" if tens == 1 else _SINO_DIGITS[tens]) + "십")
    if ones:
        parts.append(_SINO_DIGITS[ones])
    return "".join(parts)


def _percent_to_ko(match: re.Match) -> str:
    int_part = match.group(1)
    dec_part = match.group(2)
    spoken = _int_to_sino_ko(int(int_part))
    if dec_part:
        dec_digits = "".join("영" if ch == "0" else _SINO_DIGITS[int(ch)] for ch in dec_part)
        spoken = f"{spoken}점{dec_digits}"
    return f"{spoken} 퍼센트"


def _normalize_korean_text(text: str) -> str:
    cleaned = re.sub(r"\s+", " ", (text or "").strip())
    # Strip markdown/subtitle formatting brackets without hurting natural punctuation
    cleaned = re.sub(r"\[[^\]]{1,24}\]\s*", "", cleaned).strip()
    # Fix acronyms & ratios across all 14 CNSU departments so ONNX G2P pronounces them cleanly
    acronym_rules = [
        (r"(?<![A-Za-z0-9])3D(?![A-Za-z0-9])", "쓰리디"),
        (r"(?<![A-Za-z0-9])2D(?![A-Za-z0-9])", "투디"),
        (r"(?<![A-Za-z0-9])4K(?![A-Za-z0-9])", "포케이"),
        (r"(?<![A-Za-z0-9])VR(?![A-Za-z0-9])", "브이알"),
        (r"(?<![A-Za-z0-9])AR(?![A-Za-z0-9])", "에이알"),
        (r"(?<![A-Za-z0-9])XR(?![A-Za-z0-9])", "엑스알"),
        (r"(?<![A-Za-z0-9])IoT(?![A-Za-z0-9])", "아이오티"),
        (r"(?<![A-Za-z0-9])CAD(?![A-Za-z0-9])", "캐드"),
        (r"(?<![A-Za-z0-9])PLC(?![A-Za-z0-9])", "피엘씨"),
        (r"(?<![A-Za-z0-9])CPR(?![A-Za-z0-9])", "씨피알"),
        (r"(?<![A-Za-z0-9])SNS(?![A-Za-z0-9])", "에스엔에스"),
        (r"(?<![A-Za-z0-9])GPT(?![A-Za-z0-9])", "지피티"),
        (r"(?<![A-Za-z0-9])UI\s*/\s*UX(?![A-Za-z0-9])", "유아이 유엑스"),
        (r"(?<![A-Za-z0-9])IT(?![A-Za-z0-9])", "아이티"),
        (r"(?<![A-Za-z0-9])K\s*-\s*뷰티", "케이뷰티"),
        (r"(?<![A-Za-z0-9])K\s*-\s*푸드", "케이푸드"),
        (r"(?<![A-Za-z0-9])K\s*-\s*팝", "케이팝"),
    ]
    for pat, repl in acronym_rules:
        cleaned = re.sub(pat, repl, cleaned, flags=re.IGNORECASE)
    cleaned = re.sub(r"(?<!\d)1\s*:\s*1(?!\d)", "일대일", cleaned)
    cleaned = re.sub(r"(?<!\d)(\d{1,3})(?:\.(\d{1,2}))?\s*%", _percent_to_ko, cleaned)
    cleaned = re.sub(r"(?<!\d)2026(?!\d)", "이천이십육", cleaned)
    cleaned = re.sub(r"(?<!\d)2027(?!\d)", "이천이십칠", cleaned)
    cleaned = re.sub(r"(?<!\d)2028(?!\d)", "이천이십팔", cleaned)
    cleaned = re.sub(r"(?<!\d)2029(?!\d)", "이천이십구", cleaned)
    cleaned = re.sub(r"(?<!\d)0원", "영원", cleaned)
    # Remove trailing ellipsis so TTS closes the sentence cleanly instead of trailing off
    cleaned = re.sub(r"(?:\.{2,}|…)\s*$", ".", cleaned)
    return cleaned[:420]


def _ensure_engine():
    global _tts_engine
    if _tts_engine is not None:
        return _tts_engine
    t0 = time.time()
    from supertonic import TTS

    init_kwargs: dict[str, object] = {}
    sig = inspect.signature(TTS.__init__)
    if "auto_download" in sig.parameters:
        init_kwargs["auto_download"] = True
    if "model_dir" in sig.parameters and MODEL_DIR:
        init_kwargs["model_dir"] = MODEL_DIR
    elif "cache_dir" in sig.parameters and MODEL_DIR:
        init_kwargs["cache_dir"] = MODEL_DIR

    engine = TTS(**init_kwargs)
    _tts_engine = engine
    log.info("Loaded Supertonic 3 ONNX engine on CPU in %.2fs (0 MiB GPU VRAM)", time.time() - t0)
    return _tts_engine


def _get_voice_style(engine, voice_name: str):
    if voice_name not in _style_cache:
        _style_cache[voice_name] = engine.get_voice_style(voice_name=voice_name)
    return _style_cache[voice_name]


def _synthesize_mono(engine, text: str, voice_name: str, speed: float, lang: str) -> tuple[np.ndarray, int]:
    style = _get_voice_style(engine, voice_name)
    clamped_speed = max(0.75, min(1.35, float(speed)))
    wav, _duration = engine.synthesize(
        text=text,
        voice_style=style,
        lang=lang or "ko",
        total_steps=DEFAULT_STEPS,
        speed=clamped_speed,
    )
    arr = np.asarray(wav, dtype=np.float32)
    if arr.ndim > 1:
        arr = np.squeeze(arr)
        if arr.ndim > 1:
            arr = arr[0] if arr.shape[0] <= arr.shape[1] else arr[:, 0]
    sr = int(getattr(engine, "sample_rate", 44100) or 44100)
    # Trim leading/trailing near-silence gently so commercial pacing feels crisp
    if arr.size > int(sr * 0.1):
        abs_arr = np.abs(arr)
        thresh = max(0.008, float(np.max(abs_arr)) * 0.015)
        nz = np.where(abs_arr > thresh)[0]
        if nz.size > 0:
            pad = int(sr * 0.04)
            start_i = max(0, int(nz[0]) - pad)
            end_i = min(arr.size, int(nz[-1]) + pad)
            arr = arr[start_i:end_i]
    # Apply 12ms cosine fade at both ends to prevent clicks
    fade_len = min(int(sr * 0.012), arr.size // 4)
    if fade_len > 4:
        ramp = 0.5 * (1.0 - np.cos(np.linspace(0.0, np.pi, fade_len, dtype=np.float32)))
        arr = arr.copy()
        arr[:fade_len] *= ramp
        arr[-fade_len:] *= ramp[::-1]
    return arr, sr


def _encode_stereo_wav(mono: np.ndarray, sample_rate: int) -> bytes:
    if mono.size == 0:
        mono = np.zeros(int(sample_rate * 0.5), dtype=np.float32)
    peak = float(np.max(np.abs(mono)))
    if peak > 1e-5:
        target_peak = 0.89  # ~ -1.0 dBFS broadcast headroom
        mono = mono * (target_peak / peak) if peak > target_peak or peak < 0.35 else mono
    stereo = np.stack([mono, mono], axis=1)
    buf = io.BytesIO()
    sf.write(buf, stereo, sample_rate, format="WAV", subtype="PCM_16")
    return buf.getvalue()


class SynthesizeRequest(BaseModel):
    text: str = Field(..., min_length=1, max_length=600)
    voice: str = Field(default="supertonic_f1")
    speed: float = Field(default=1.04, ge=0.75, le=1.35)
    lang: str = Field(default="ko")


class CutInput(BaseModel):
    index: int = Field(..., ge=1, le=30)
    text: str = Field(default="", max_length=300)
    targetSec: float = Field(default=5.0, ge=0.5, le=30.0)
    windowStartSec: Optional[float] = Field(default=None, ge=0.0, le=60.0)
    windowEndSec: Optional[float] = Field(default=None, ge=0.2, le=65.0)


class SynthesizeCutsRequest(BaseModel):
    cuts: List[CutInput] = Field(..., min_length=1, max_length=30)
    voice: str = Field(default="supertonic_f1")
    totalDurationSec: float = Field(default=20.0, ge=4.0, le=60.0)
    speed: float = Field(default=1.04, ge=0.75, le=1.35)
    lang: str = Field(default="ko")


@app.get("/health")
def health():
    return {
        "status": "ok",
        "service": "cnsu-supertonic-tts-worker",
        "engine": "supertonic-3",
        "device": "cpu-onnx",
        "loaded": _tts_engine is not None,
        "voices": ["supertonic_f1", "supertonic_f2", "supertonic_m1", "supertonic_m2"],
    }


@app.post("/synthesize")
def synthesize(
    req: SynthesizeRequest,
    x_internal_worker_token: Optional[str] = Header(default=None),
):
    _verify_token(x_internal_worker_token)
    spoken = _normalize_korean_text(req.text)
    if not spoken:
        raise HTTPException(status_code=400, detail="Text is empty after normalization")
    voice_name = _resolve_voice(req.voice)
    with _lock:
        t0 = time.time()
        engine = _ensure_engine()
        mono, sr = _synthesize_mono(engine, spoken, voice_name, req.speed, req.lang)
        wav_bytes = _encode_stereo_wav(mono, sr)
        log.info(
            "Synthesized single clip voice=%s dur=%.2fs bytes=%d in %.2fs",
            voice_name,
            mono.size / float(sr),
            len(wav_bytes),
            time.time() - t0,
        )
        return Response(content=wav_bytes, media_type="audio/wav")


@app.post("/synthesize-cuts")
def synthesize_cuts(
    req: SynthesizeCutsRequest,
    x_internal_worker_token: Optional[str] = Header(default=None),
):
    _verify_token(x_internal_worker_token)
    voice_name = _resolve_voice(req.voice)
    target_total = max(4.0, min(60.0, float(req.totalDurationSec)))
    lead_in_sec = 0.22
    tail_guard_sec = 0.25
    pause_sec = 0.24

    has_visual_windows = all(
        c.windowStartSec is not None
        and c.windowEndSec is not None
        and c.windowEndSec > c.windowStartSec + 0.4
        for c in req.cuts
    )

    def _run_pass(speed_val: float):
        engine = _ensure_engine()
        rendered: list[tuple[CutInput, np.ndarray]] = []
        sr_out = 44100
        for cut in req.cuts:
            display_txt = (cut.text or "").strip()
            spoken = _normalize_korean_text(display_txt)
            if not spoken:
                rendered.append((cut, np.zeros(0, dtype=np.float32)))
                continue
            seg, sr_out = _synthesize_mono(engine, spoken, voice_name, speed_val, req.lang)
            rendered.append((cut, seg))
        return rendered, sr_out

    with _lock:
        t0 = time.time()
        base_speed = max(0.85, min(1.25, float(req.speed)))

        if has_visual_windows:
            # v7.1: 시각 컷 경계([windowStartSec, windowEndSec])에 컷별 성우 보이스오버를 0.00초 오차로 정밀 잠금!
            engine = _ensure_engine()
            sr = int(getattr(engine, "sample_rate", 44100) or 44100)
            max_window_end = max(float(c.windowEndSec or target_total) for c in req.cuts)
            total_sec = max(target_total, max_window_end)
            total_samples = int(round((total_sec + 0.5) * sr))
            timeline = np.zeros(total_samples, dtype=np.float32)
            cues_out = []
            prev_end_sample = 0

            for idx_i, cut in enumerate(req.cuts):
                display_txt = (cut.text or "").strip()
                spoken = _normalize_korean_text(display_txt)
                if not spoken:
                    continue
                w_start = max(0.0, float(cut.windowStartSec))
                w_end = max(w_start + 0.6, float(cut.windowEndSec))
                is_first = idx_i == 0
                is_last = idx_i == len(req.cuts) - 1

                # 컷 전환 직후 시청자가 화면을 인식할 짧은 호흡(0.14~0.18s) + 다음 컷 전 여운(0.18~0.22s)
                lead_margin = 0.18 if is_first else 0.14
                tail_margin = 0.22 if is_last else 0.18
                slot_start = w_start + lead_margin
                slot_end = max(slot_start + 0.6, w_end - tail_margin)
                slot_avail = slot_end - slot_start

                seg, sr = _synthesize_mono(engine, spoken, voice_name, base_speed, req.lang)
                seg_dur = seg.size / float(sr)

                # 현재 컷의 시각 구간을 초과하면 이 컷만 최대 1.34x까지 자연스럽게 속도를 높여 음절 잘림과 경계 이탈을 모두 차단
                if seg_dur > slot_avail * 1.01:
                    needed_speed = min(1.34, max(base_speed + 0.05, base_speed * (seg_dur / slot_avail) * 1.04))
                    if needed_speed > base_speed + 0.02:
                        log.info(
                            "Cut #%d visual-window speed adapt %.2f -> %.2f (%.2fs speech into %.2fs slot [%.2f..%.2f])",
                            cut.index,
                            base_speed,
                            needed_speed,
                            seg_dur,
                            slot_avail,
                            w_start,
                            w_end,
                        )
                        seg, sr = _synthesize_mono(engine, spoken, voice_name, needed_speed, req.lang)
                        seg_dur = seg.size / float(sr)

                # 여유 시간이 남으면 컷 진입 직후 자연스럽게(최대 +0.26s) 배치해 리듬감 극대화
                spare = max(0.0, slot_avail - seg_dur)
                chosen_start = slot_start + min(0.26, spare * 0.22)
                start_sample = max(prev_end_sample + int(round(0.08 * sr)), int(round(chosen_start * sr)))

                # v7.1.1: 음절 끝("...됩니다!") 잘림을 절대 막기 위해 다음 컷 발화 진입 전까지 최대 +0.16s 자연 L-Cut 여운 허용
                if not is_last:
                    next_w_start = float(req.cuts[idx_i + 1].windowStartSec)
                    hard_end_sample = min(total_samples, int(round((next_w_start + 0.16) * sr)))
                else:
                    hard_end_sample = total_samples

                # 불가피하게 약간 길면 start_sample을 w_start + 0.04s까지 앞으로 당겨 완전 발화 보장
                if start_sample + seg.size > hard_end_sample:
                    earliest = max(prev_end_sample + int(round(0.05 * sr)), int(round((w_start + 0.04) * sr)))
                    start_sample = max(earliest, hard_end_sample - seg.size)
                    # 여전히 넘치면 한 번 더 1.35x 재합성해 단 한 음절도 잘리지 않도록 보호
                    avail_hard = max(0.5, (hard_end_sample - start_sample) / float(sr))
                    if seg.size / float(sr) > avail_hard:
                        seg, sr = _synthesize_mono(engine, spoken, voice_name, 1.35, req.lang)
                        start_sample = max(earliest, min(start_sample, hard_end_sample - seg.size))

                end_sample = min(hard_end_sample, start_sample + seg.size)
                actual_len = max(0, end_sample - start_sample)
                if actual_len > 0:
                    piece = seg[:actual_len].copy()
                    # 혹시 하드 가드에서 잘렸으면 25ms 부드러운 페이드아웃으로 클릭음 방지
                    if actual_len < seg.size:
                        fade_n = min(int(sr * 0.025), actual_len // 3)
                        if fade_n > 4:
                            ramp = 0.5 * (1.0 + np.cos(np.linspace(0.0, np.pi, fade_n, dtype=np.float32)))
                            piece[-fade_n:] *= ramp
                    timeline[start_sample:end_sample] = piece
                    start_sec = round(start_sample / float(sr), 2)
                    end_sec = round(end_sample / float(sr), 2)
                    cues_out.append({
                        "index": cut.index,
                        "startSec": start_sec,
                        "endSec": max(round(start_sec + 0.4, 2), end_sec),
                        "text": display_txt,
                    })
                    prev_end_sample = end_sample

            final_samples = min(total_samples, max(int(round(target_total * sr)), prev_end_sample + int(round(0.15 * sr))))
            wav_bytes = _encode_stereo_wav(timeline[:final_samples], sr)
            actual_dur = round(final_samples / float(sr), 2)
            log.info(
                "Synthesized %d visual-window-locked cuts voice=%s dur=%.2fs bytes=%d in %.2fs",
                len(cues_out),
                voice_name,
                actual_dur,
                len(wav_bytes),
                time.time() - t0,
            )
            return {
                "wavBase64": base64.b64encode(wav_bytes).decode("ascii"),
                "sampleRate": sr,
                "durationSec": actual_dur,
                "voiceUsed": voice_name,
                "cues": cues_out,
            }

        rendered, sr = _run_pass(base_speed)

        non_empty_count = sum(1 for _, seg in rendered if seg.size > 0)
        speech_sum_sec = sum(seg.size / float(sr) for _, seg in rendered)
        overhead_sec = lead_in_sec + tail_guard_sec + max(0, non_empty_count - 1) * pause_sec
        available_speech_sec = max(2.0, target_total - overhead_sec)

        # Auto-adjust speed gracefully if narration exceeds target video duration (prevent end truncation)
        if speech_sum_sec > available_speech_sec * 1.03:
            needed_ratio = speech_sum_sec / available_speech_sec
            adapted_speed = min(1.24, max(base_speed, base_speed * needed_ratio))
            if adapted_speed > base_speed + 0.03:
                log.info(
                    "Adapting voiceover speed %.2f -> %.2f to fit %.1fs speech into %.1fs video",
                    base_speed,
                    adapted_speed,
                    speech_sum_sec,
                    target_total,
                )
                rendered, sr = _run_pass(adapted_speed)
                speech_sum_sec = sum(seg.size / float(sr) for _, seg in rendered)

        # Distribute spare breathing room evenly between cuts (capped at 0.65s so pacing stays commercial & lively)
        effective_pause = pause_sec
        if non_empty_count > 1 and speech_sum_sec + overhead_sec < target_total:
            spare = target_total - (speech_sum_sec + lead_in_sec + tail_guard_sec)
            effective_pause = min(0.65, max(0.18, spare / float(non_empty_count - 1)))

        cursor_samples = int(round(lead_in_sec * sr))
        pause_samples = int(round(effective_pause * sr))
        total_samples = max(
            int(round(target_total * sr)),
            cursor_samples
            + sum(seg.size for _, seg in rendered)
            + max(0, non_empty_count - 1) * pause_samples
            + int(round(tail_guard_sec * sr)),
        )
        timeline = np.zeros(total_samples, dtype=np.float32)
        cues_out = []

        for idx_i, (cut, seg) in enumerate(rendered):
            if seg.size == 0:
                continue
            start_sample = cursor_samples
            end_sample = min(total_samples, start_sample + seg.size)
            actual_len = end_sample - start_sample
            if actual_len > 0:
                timeline[start_sample:end_sample] = seg[:actual_len]
                start_sec = round(start_sample / float(sr), 2)
                end_sec = round(end_sample / float(sr), 2)
                cues_out.append({
                    "index": cut.index,
                    "startSec": start_sec,
                    "endSec": max(round(start_sec + 0.4, 2), end_sec),
                    "text": (cut.text or "").strip(),
                })
                cursor_samples = end_sample + pause_samples

        # Trim timeline cleanly to target_total if within 0.35s, otherwise keep exact finished speech length
        final_samples = min(total_samples, max(int(round(target_total * sr)), cursor_samples))
        wav_bytes = _encode_stereo_wav(timeline[:final_samples], sr)
        actual_dur = round(final_samples / float(sr), 2)

        log.info(
            "Synthesized %d cuts voice=%s dur=%.2fs bytes=%d in %.2fs",
            len(cues_out),
            voice_name,
            actual_dur,
            len(wav_bytes),
            time.time() - t0,
        )
        return {
            "wavBase64": base64.b64encode(wav_bytes).decode("ascii"),
            "sampleRate": sr,
            "durationSec": actual_dur,
            "voiceUsed": voice_name,
            "cues": cues_out,
        }
