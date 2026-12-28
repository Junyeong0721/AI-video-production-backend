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


def _normalize_korean_text(text: str) -> str:
    cleaned = re.sub(r"\s+", " ", (text or "").strip())
    # Strip markdown/subtitle formatting brackets without hurting natural punctuation
    cleaned = re.sub(r"\[[^\]]{1,24}\]\s*", "", cleaned).strip()
    cleaned = re.sub(r"(?<!\d)2026(?!\d)", "이천이십육", cleaned)
    cleaned = re.sub(r"(?<!\d)2027(?!\d)", "이천이십칠", cleaned)
    cleaned = re.sub(r"(?<!\d)2028(?!\d)", "이천이십팔", cleaned)
    cleaned = re.sub(r"(?<!\d)2029(?!\d)", "이천이십구", cleaned)
    cleaned = re.sub(r"(?<!\d)0원", "영원", cleaned)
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
