import base64
import gc
import hmac
import inspect
import io
import json
import logging
import os
import re
import shutil
import subprocess
import threading
import time
import urllib.request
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
TTS_ENGINE_PREF = os.environ.get("TTS_ENGINE", "auto").strip().lower() or "auto"
QWEN_TTS_MODEL = os.environ.get("QWEN_TTS_MODEL", "Qwen/Qwen3-TTS-12Hz-1.7B-CustomVoice").strip()
IDLE_UNLOAD_SECONDS = max(60, int(os.environ.get("TTS_IDLE_UNLOAD_SECONDS", "900")))
PRELOAD_GPU_MODEL = os.environ.get("TTS_PRELOAD", "true").strip().lower() not in ("0", "false", "no")
MIN_FREE_VRAM_GB = float(os.environ.get("TTS_MIN_FREE_VRAM_GB", "5.0"))
OLLAMA_API_URL = os.environ.get("OLLAMA_API_URL", "http://ollama:11434").rstrip("/")
_INTERNAL_WORKER_TOKEN = os.environ.get("INTERNAL_WORKER_TOKEN", "").strip()
TARGET_SAMPLE_RATE = 44100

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
    "qwen_sohee_cf": "F1",
    "qwen_sohee_warm": "F2",
    "qwen_sohee_anchor": "F3",
    "qwen_ryan_trust": "M1",
    "qwen_ryan_energy": "M2",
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

# Qwen3-TTS 1.7B CustomVoice 한국어 상업 광고 성우 프로필 (Sohee: 네이티브 한국어 여성 · Ryan: 깔끔한 남성)
QWEN_VOICE_PROFILES = {
    "F1": (
        "Sohee",
        "따뜻하고 생동감 있는 20대 한국어 TV 광고 성우처럼 자연스러운 호흡과 친근한 억양으로 말하기",
    ),
    "F2": (
        "Sohee",
        "진정성 있고 다정한 선배가 후배에게 이야기하듯 부드럽고 편안한 한국어 내레이션 톤으로 말하기",
    ),
    "F3": (
        "Sohee",
        "또렷하고 신뢰감 있는 한국어 방송 아나운서처럼 명료하고 품격 있는 발음으로 말하기",
    ),
    "F4": (
        "Sohee",
        "밝고 경쾌한 대학 캠퍼스 홍보 영상 내레이터처럼 생동감 있게 말하기",
    ),
    "F5": (
        "Sohee",
        "따뜻하고 설득력 있는 한국어 브랜드 광고 성우 톤으로 자연스럽게 말하기",
    ),
    "M1": (
        "Ryan",
        "신뢰감 있고 차분한 젊은 한국어 남성 아나운서처럼 안정적이고 자연스러운 톤으로 말하기",
    ),
    "M2": (
        "Ryan",
        "밝고 활기찬 20대 한국어 남성 성우처럼 에너지 넘치고 친근한 광고 톤으로 말하기",
    ),
    "M3": (
        "Ryan",
        "따뜻하고 진중한 한국어 남성 다큐 내레이터처럼 차분하게 말하기",
    ),
    "M4": (
        "Ryan",
        "신뢰감 있고 또렷한 한국어 남성 아나운서 톤으로 말하기",
    ),
    "M5": (
        "Ryan",
        "친근하고 밝은 한국어 남성 홍보 성우 톤으로 말하기",
    ),
}

app = FastAPI(title="CNSU Broadcast Voiceover Worker (v1.0.5 · RTX 4090 Qwen3-TTS 1.7B + Supertonic 3 Fallback)")

_lock = threading.Lock()
_tts_engine = None
_style_cache: dict[str, object] = {}
_qwen_model = None
_qwen_last_used_at: float = 0.0
_qwen_available_cached: Optional[bool] = None
_ffmpeg_bin = shutil.which("ffmpeg")


def _can_use_qwen_gpu() -> bool:
    global _qwen_available_cached
    if TTS_ENGINE_PREF == "supertonic":
        return False
    if _qwen_available_cached is not None:
        return _qwen_available_cached
    try:
        import torch  # type: ignore
        import qwen_tts  # noqa: F401  # type: ignore

        ok = bool(torch.cuda.is_available())
        _qwen_available_cached = ok
        log.info("Qwen3-TTS GPU capability probe: available=%s (pref=%s)", ok, TTS_ENGINE_PREF)
        return ok
    except Exception as exc:
        _qwen_available_cached = False
        log.info("Qwen3-TTS GPU unavailable (%s); falling back to Supertonic 3 CPU ONNX", exc)
        return False


def _free_ollama_vram_if_needed() -> None:
    """RTX 4090 여유 VRAM이 부족할 때(<5GB) 유휴 상주 중인 Ollama 모델만 잠시 언로드해 OOM을 차단합니다."""
    if not OLLAMA_API_URL:
        return
    try:
        import torch  # type: ignore

        if not torch.cuda.is_available():
            return
        free_bytes, _ = torch.cuda.mem_get_info()
        if free_bytes >= MIN_FREE_VRAM_GB * (1024 ** 3):
            return
        req = urllib.request.Request(f"{OLLAMA_API_URL}/api/ps", method="GET")
        with urllib.request.urlopen(req, timeout=3) as resp:
            data = json.loads(resp.read().decode("utf-8"))
        for m in data.get("models", []):
            name = m.get("name")
            if not name:
                continue
            payload = json.dumps({"model": name, "keep_alive": 0}).encode("utf-8")
            evict = urllib.request.Request(
                f"{OLLAMA_API_URL}/api/generate",
                data=payload,
                headers={"Content-Type": "application/json"},
                method="POST",
            )
            try:
                with urllib.request.urlopen(evict, timeout=5):
                    pass
                log.info("Unloaded idle Ollama model %s to free VRAM for Qwen3-TTS", name)
            except Exception as exc:
                log.debug("Could not unload Ollama model %s: %s", name, exc)
        time.sleep(0.5)
        torch.cuda.empty_cache()
    except Exception as exc:
        log.debug("VRAM check / Ollama handshake skipped: %s", exc)


def _ensure_qwen_model():
    global _qwen_model, _qwen_last_used_at
    _qwen_last_used_at = time.time()
    if _qwen_model is not None:
        return _qwen_model
    import torch  # type: ignore
    from qwen_tts import Qwen3TTSModel  # type: ignore

    _free_ollama_vram_if_needed()
    t0 = time.time()
    model = Qwen3TTSModel.from_pretrained(
        QWEN_TTS_MODEL,
        device_map="cuda:0",
        dtype=torch.bfloat16,
    )
    _qwen_model = model
    _qwen_last_used_at = time.time()
    vram_mib = torch.cuda.memory_allocated() / (1024 ** 2)
    log.info(
        "Loaded %s on RTX GPU in %.2fs (VRAM=%.0f MiB)",
        QWEN_TTS_MODEL,
        time.time() - t0,
        vram_mib,
    )
    return _qwen_model


def _idle_vram_reaper() -> None:
    """유휴 시간이 IDLE_UNLOAD_SECONDS를 넘으면 Qwen3-TTS GPU 메모리를 자동 해제해 0 MiB 유휴 VRAM을 유지합니다."""
    global _qwen_model
    while True:
        time.sleep(20)
        if _qwen_model is None:
            continue
        if time.time() - _qwen_last_used_at < IDLE_UNLOAD_SECONDS:
            continue
        with _lock:
            if _qwen_model is not None and (time.time() - _qwen_last_used_at) >= IDLE_UNLOAD_SECONDS:
                try:
                    import torch  # type: ignore

                    del _qwen_model
                    _qwen_model = None
                    gc.collect()
                    if torch.cuda.is_available():
                        torch.cuda.empty_cache()
                    log.info("Offloaded idle Qwen3-TTS from GPU (0 MiB idle VRAM)")
                except Exception as exc:
                    log.warning("Idle VRAM offload warning: %s", exc)


_reaper_thread = threading.Thread(target=_idle_vram_reaper, daemon=True, name="qwen3-vram-reaper")
_reaper_thread.start()


def _background_preload() -> None:
    """컨테이너 기동 직후 백그라운드에서 Qwen3-TTS 1.7B를 미리 올려 첫 요청 대기 시간을 제거합니다."""
    if not PRELOAD_GPU_MODEL or not _can_use_qwen_gpu():
        return
    try:
        with _lock:
            _ensure_qwen_model()
    except Exception as exc:
        log.warning("Background Qwen3-TTS preload skipped: %s", exc)


if PRELOAD_GPU_MODEL:
    threading.Thread(target=_background_preload, daemon=True, name="qwen3-preload").start()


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
    # Fix acronyms & ratios across all 14 CNSU departments so TTS pronounces them cleanly in Korean
    acronym_rules = [
        (r"(?<![A-Za-z0-9])AI(?![A-Za-z0-9])", "에이아이"),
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


def _ensure_supertonic_engine():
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


def _resample_to_44k(arr: np.ndarray, orig_sr: int) -> tuple[np.ndarray, int]:
    if orig_sr == TARGET_SAMPLE_RATE or arr.size == 0:
        return arr.astype(np.float32, copy=False), orig_sr
    try:
        from math import gcd
        from scipy.signal import resample_poly  # type: ignore

        g = gcd(int(orig_sr), TARGET_SAMPLE_RATE)
        up = TARGET_SAMPLE_RATE // g
        down = int(orig_sr) // g
        out = resample_poly(arr.astype(np.float32, copy=False), up, down).astype(np.float32, copy=False)
        return out, TARGET_SAMPLE_RATE
    except Exception:
        # Linear interpolation fallback if scipy is unavailable
        new_len = max(1, int(round(arr.size * (TARGET_SAMPLE_RATE / float(orig_sr)))))
        x_old = np.linspace(0.0, 1.0, num=arr.size, dtype=np.float32)
        x_new = np.linspace(0.0, 1.0, num=new_len, dtype=np.float32)
        return np.interp(x_new, x_old, arr).astype(np.float32), TARGET_SAMPLE_RATE


def _trim_and_fade(arr: np.ndarray, sr: int) -> np.ndarray:
    arr = np.asarray(arr, dtype=np.float32)
    if arr.ndim > 1:
        arr = np.squeeze(arr)
        if arr.ndim > 1:
            arr = arr[0] if arr.shape[0] <= arr.shape[1] else arr[:, 0]
    if arr.size > int(sr * 0.1):
        abs_arr = np.abs(arr)
        thresh = max(0.008, float(np.max(abs_arr)) * 0.015)
        nz = np.where(abs_arr > thresh)[0]
        if nz.size > 0:
            pad = int(sr * 0.045)
            start_i = max(0, int(nz[0]) - pad)
            end_i = min(arr.size, int(nz[-1]) + pad)
            arr = arr[start_i:end_i]
    fade_len = min(int(sr * 0.014), arr.size // 4)
    if fade_len > 4:
        ramp = 0.5 * (1.0 - np.cos(np.linspace(0.0, np.pi, fade_len, dtype=np.float32)))
        arr = arr.copy()
        arr[:fade_len] *= ramp
        arr[-fade_len:] *= ramp[::-1]
    return arr


def _time_stretch_mono(arr: np.ndarray, sr: int, tempo: float) -> np.ndarray:
    """음높이(피치)와 음색을 유지한 채 FFmpeg WSOLA atempo로 발화 속도만 자연스럽게 보정합니다."""
    if arr.size < int(sr * 0.15) or abs(tempo - 1.0) < 0.015 or not _ffmpeg_bin:
        return arr
    clamped = max(0.82, min(1.26, float(tempo)))
    try:
        proc = subprocess.run(
            [
                _ffmpeg_bin,
                "-hide_banner",
                "-loglevel",
                "error",
                "-f",
                "f32le",
                "-ar",
                str(sr),
                "-ac",
                "1",
                "-i",
                "pipe:0",
                "-af",
                f"atempo={clamped:.4f}",
                "-f",
                "f32le",
                "-ar",
                str(sr),
                "-ac",
                "1",
                "pipe:1",
            ],
            input=arr.astype(np.float32, copy=False).tobytes(),
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            timeout=15,
            check=False,
        )
        if proc.returncode == 0 and len(proc.stdout) >= 400:
            stretched = np.frombuffer(proc.stdout, dtype=np.float32).copy()
            return _trim_and_fade(stretched, sr)
    except Exception as exc:
        log.debug("atempo stretch skipped (%s)", exc)
    return arr


def _map_lang_for_qwen(lang: str) -> str:
    norm = (lang or "ko").strip().lower()
    return {
        "ko": "Korean",
        "korean": "Korean",
        "en": "English",
        "english": "English",
        "ja": "Japanese",
        "japanese": "Japanese",
        "zh": "Chinese",
        "chinese": "Chinese",
    }.get(norm, "Korean")


def _build_qwen_instruct(voice_name: str, cut_role: str = "middle", custom_instruct: Optional[str] = None) -> tuple[str, str]:
    speaker, base_inst = QWEN_VOICE_PROFILES.get(voice_name, QWEN_VOICE_PROFILES["F1"])
    if custom_instruct and custom_instruct.strip():
        return speaker, custom_instruct.strip()[:220]
    if cut_role == "hook":
        return speaker, f"{base_inst}, 첫 문장 호기심을 끄는 밝고 친근한 도입 호흡으로 말하기"
    if cut_role == "cta":
        return speaker, f"{base_inst}, 마지막에 따뜻하게 미소 지으며 초대하듯 힘 있고 여운 있게 마무리하기"
    return speaker, base_inst


def _synthesize_qwen_mono(
    text: str,
    voice_name: str,
    speed: float,
    lang: str,
    cut_role: str = "middle",
    custom_instruct: Optional[str] = None,
) -> tuple[np.ndarray, int]:
    model = _ensure_qwen_model()
    speaker, instruct = _build_qwen_instruct(voice_name, cut_role=cut_role, custom_instruct=custom_instruct)
    qwen_lang = _map_lang_for_qwen(lang)
    wavs, sr = model.generate_custom_voice(
        text=text,
        language=qwen_lang,
        speaker=speaker,
        instruct=instruct,
    )
    arr = _trim_and_fade(wavs[0], int(sr))
    arr, sr = _resample_to_44k(arr, int(sr))
    # Subtle commercial pace adjustment (Qwen3-TTS defaults to slightly relaxed cadence)
    desired_tempo = max(0.92, min(1.20, float(speed)))
    if abs(desired_tempo - 1.0) >= 0.02:
        arr = _time_stretch_mono(arr, sr, desired_tempo)
    return arr, sr


def _synthesize_supertonic_mono(engine, text: str, voice_name: str, speed: float, lang: str) -> tuple[np.ndarray, int]:
    style = _get_voice_style(engine, voice_name)
    clamped_speed = max(0.75, min(1.35, float(speed)))
    wav, _duration = engine.synthesize(
        text=text,
        voice_style=style,
        lang=lang or "ko",
        total_steps=DEFAULT_STEPS,
        speed=clamped_speed,
    )
    sr = int(getattr(engine, "sample_rate", TARGET_SAMPLE_RATE) or TARGET_SAMPLE_RATE)
    arr = _trim_and_fade(wav, sr)
    return arr, sr


def _synthesize_mono(
    text: str,
    voice_name: str,
    speed: float,
    lang: str,
    cut_role: str = "middle",
    custom_instruct: Optional[str] = None,
) -> tuple[np.ndarray, int, str]:
    if _can_use_qwen_gpu():
        try:
            arr, sr = _synthesize_qwen_mono(
                text, voice_name, speed, lang, cut_role=cut_role, custom_instruct=custom_instruct
            )
            return arr, sr, "qwen3-tts-1.7b"
        except Exception as exc:
            log.warning("Qwen3-TTS synthesis failed (%s); falling back to Supertonic 3 CPU", exc)
    engine = _ensure_supertonic_engine()
    arr, sr = _synthesize_supertonic_mono(engine, text, voice_name, speed, lang)
    return arr, sr, "supertonic-3"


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
    instruct: Optional[str] = Field(default=None, max_length=240)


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
    use_qwen = _can_use_qwen_gpu()
    vram_mib = 0
    if use_qwen and _qwen_model is not None:
        try:
            import torch  # type: ignore

            if torch.cuda.is_available():
                vram_mib = int(torch.cuda.memory_allocated() / (1024 ** 2))
        except Exception:
            vram_mib = 0
    return {
        "status": "ok",
        "service": "cnsu-broadcast-tts-worker",
        "engine": "qwen3-tts-1.7b" if use_qwen else "supertonic-3",
        "model": QWEN_TTS_MODEL if use_qwen else "supertonic-3-onnx",
        "device": "cuda" if use_qwen else "cpu-onnx",
        "loaded": (_qwen_model is not None) if use_qwen else (_tts_engine is not None),
        "vramMiB": vram_mib,
        "voices": ["supertonic_f1", "supertonic_f2", "supertonic_f3", "supertonic_m1", "supertonic_m2"],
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
        mono, sr, engine_used = _synthesize_mono(
            spoken, voice_name, req.speed, req.lang, custom_instruct=req.instruct
        )
        wav_bytes = _encode_stereo_wav(mono, sr)
        log.info(
            "Synthesized single clip engine=%s voice=%s dur=%.2fs bytes=%d in %.2fs",
            engine_used,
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
    lead_in_sec = 0.20
    tail_guard_sec = 0.25
    pause_sec = 0.22

    has_visual_windows = all(
        c.windowStartSec is not None
        and c.windowEndSec is not None
        and c.windowEndSec > c.windowStartSec + 0.4
        for c in req.cuts
    )

    def _cut_role(idx_i: int, total_cuts: int) -> str:
        if total_cuts <= 1:
            return "middle"
        if idx_i == 0:
            return "hook"
        if idx_i == total_cuts - 1:
            return "cta"
        return "middle"

    def _fit_segment_duration(
        seg: np.ndarray,
        sr: int,
        spoken: str,
        engine_used: str,
        current_speed: float,
        target_max_sec: float,
        max_stretch: float = 1.24,
    ) -> np.ndarray:
        seg_dur = seg.size / float(sr)
        if seg_dur <= target_max_sec * 1.01 or seg.size == 0:
            return seg
        if engine_used == "qwen3-tts-1.7b" and _ffmpeg_bin:
            factor = min(max_stretch, max(1.02, (seg_dur / target_max_sec) * 1.03))
            return _time_stretch_mono(seg, sr, factor)
        # Supertonic 3 CPU fallback re-synthesizes cleanly with native speed parameter
        needed_speed = min(1.35, max(current_speed + 0.05, current_speed * (seg_dur / target_max_sec) * 1.04))
        if needed_speed > current_speed + 0.02:
            engine = _ensure_supertonic_engine()
            seg2, _ = _synthesize_supertonic_mono(engine, spoken, voice_name, needed_speed, req.lang)
            return seg2
        return seg

    with _lock:
        t0 = time.time()
        # Qwen3-TTS 1.7B는 원음이 이미 자연스러운 속도이므로 기본 1.04x만 미세 적용
        base_speed = max(0.88, min(1.22, float(req.speed)))
        engine_used = "qwen3-tts-1.7b" if _can_use_qwen_gpu() else "supertonic-3"

        if has_visual_windows:
            sr = TARGET_SAMPLE_RATE
            max_window_end = max(float(c.windowEndSec or target_total) for c in req.cuts)
            total_sec = max(target_total, max_window_end)
            total_samples = int(round((total_sec + 0.5) * sr))
            timeline = np.zeros(total_samples, dtype=np.float32)
            cues_out = []
            prev_end_sample = 0
            total_cuts = len(req.cuts)

            for idx_i, cut in enumerate(req.cuts):
                display_txt = (cut.text or "").strip()
                spoken = _normalize_korean_text(display_txt)
                if not spoken:
                    continue
                w_start = max(0.0, float(cut.windowStartSec))
                w_end = max(w_start + 0.6, float(cut.windowEndSec))
                is_first = idx_i == 0
                is_last = idx_i == total_cuts - 1

                lead_margin = 0.16 if is_first else 0.12
                tail_margin = 0.20 if is_last else 0.16
                slot_start = w_start + lead_margin
                slot_end = max(slot_start + 0.6, w_end - tail_margin)
                slot_avail = slot_end - slot_start

                role = _cut_role(idx_i, total_cuts)
                seg, sr, engine_used = _synthesize_mono(spoken, voice_name, base_speed, req.lang, cut_role=role)
                seg_dur = seg.size / float(sr)

                if seg_dur > slot_avail * 1.01:
                    log.info(
                        "Cut #%d visual-window pace fit (engine=%s, %.2fs into %.2fs slot [%.2f..%.2f])",
                        cut.index,
                        engine_used,
                        seg_dur,
                        slot_avail,
                        w_start,
                        w_end,
                    )
                    seg = _fit_segment_duration(seg, sr, spoken, engine_used, base_speed, slot_avail, max_stretch=1.22)
                    seg_dur = seg.size / float(sr)

                spare = max(0.0, slot_avail - seg_dur)
                chosen_start = slot_start + min(0.22, spare * 0.20)
                start_sample = max(prev_end_sample + int(round(0.08 * sr)), int(round(chosen_start * sr)))

                if not is_last:
                    next_w_start = float(req.cuts[idx_i + 1].windowStartSec)
                    hard_end_sample = min(total_samples, int(round((next_w_start + 0.18) * sr)))
                else:
                    hard_end_sample = total_samples

                if start_sample + seg.size > hard_end_sample:
                    earliest = max(prev_end_sample + int(round(0.05 * sr)), int(round((w_start + 0.04) * sr)))
                    start_sample = max(earliest, hard_end_sample - seg.size)
                    avail_hard = max(0.5, (hard_end_sample - start_sample) / float(sr))
                    if seg.size / float(sr) > avail_hard:
                        seg = _fit_segment_duration(seg, sr, spoken, engine_used, base_speed, avail_hard, max_stretch=1.26)
                        start_sample = max(earliest, min(start_sample, hard_end_sample - seg.size))

                end_sample = min(hard_end_sample, start_sample + seg.size)
                actual_len = max(0, end_sample - start_sample)
                if actual_len > 0:
                    piece = seg[:actual_len].copy()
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
                "Synthesized %d visual-window-locked cuts engine=%s voice=%s dur=%.2fs bytes=%d in %.2fs",
                len(cues_out),
                engine_used,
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
                "engineUsed": engine_used,
                "cues": cues_out,
            }

        # Non-windowed synthesis (initial STEP 2 before visual cut detection or review-room remaster)
        total_cuts = len(req.cuts)
        rendered: list[tuple[CutInput, str, np.ndarray]] = []
        sr = TARGET_SAMPLE_RATE
        for idx_i, cut in enumerate(req.cuts):
            display_txt = (cut.text or "").strip()
            spoken = _normalize_korean_text(display_txt)
            if not spoken:
                rendered.append((cut, "", np.zeros(0, dtype=np.float32)))
                continue
            role = _cut_role(idx_i, total_cuts)
            seg, sr, engine_used = _synthesize_mono(spoken, voice_name, base_speed, req.lang, cut_role=role)
            rendered.append((cut, spoken, seg))

        non_empty_count = sum(1 for _, _, seg in rendered if seg.size > 0)
        speech_sum_sec = sum(seg.size / float(sr) for _, _, seg in rendered)
        overhead_sec = lead_in_sec + tail_guard_sec + max(0, non_empty_count - 1) * pause_sec
        available_speech_sec = max(2.0, target_total - overhead_sec)

        if speech_sum_sec > available_speech_sec * 1.03:
            needed_ratio = speech_sum_sec / available_speech_sec
            log.info(
                "Fitting total speech %.1fs into %.1fs video (engine=%s, ratio=%.2f)",
                speech_sum_sec,
                target_total,
                engine_used,
                needed_ratio,
            )
            fitted: list[tuple[CutInput, str, np.ndarray]] = []
            for cut, spoken, seg in rendered:
                if seg.size == 0:
                    fitted.append((cut, spoken, seg))
                    continue
                target_seg_sec = (seg.size / float(sr)) / needed_ratio
                seg2 = _fit_segment_duration(seg, sr, spoken, engine_used, base_speed, target_seg_sec, max_stretch=1.22)
                fitted.append((cut, spoken, seg2))
            rendered = fitted
            speech_sum_sec = sum(seg.size / float(sr) for _, _, seg in rendered)

        effective_pause = pause_sec
        if non_empty_count > 1 and speech_sum_sec + overhead_sec < target_total:
            spare = target_total - (speech_sum_sec + lead_in_sec + tail_guard_sec)
            effective_pause = min(0.55, max(0.18, spare / float(non_empty_count - 1)))

        cursor_samples = int(round(lead_in_sec * sr))
        pause_samples = int(round(effective_pause * sr))
        total_samples = max(
            int(round(target_total * sr)),
            cursor_samples
            + sum(seg.size for _, _, seg in rendered)
            + max(0, non_empty_count - 1) * pause_samples
            + int(round(tail_guard_sec * sr)),
        )
        timeline = np.zeros(total_samples, dtype=np.float32)
        cues_out = []

        for cut, _, seg in rendered:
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

        final_samples = min(total_samples, max(int(round(target_total * sr)), cursor_samples))
        wav_bytes = _encode_stereo_wav(timeline[:final_samples], sr)
        actual_dur = round(final_samples / float(sr), 2)

        log.info(
            "Synthesized %d cuts engine=%s voice=%s dur=%.2fs bytes=%d in %.2fs",
            len(cues_out),
            engine_used,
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
            "engineUsed": engine_used,
            "cues": cues_out,
        }
