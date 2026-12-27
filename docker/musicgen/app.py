"""
충남도립대학교 입시 홍보영상 포털 — 로컬 GPU 프롬프트 맞춤 AI 배경음악(BGM) 생성 사이드카.

- 모델: HuggingFace `facebook/musicgen-small` (300M, FP16 CUDA ~1.4GB VRAM)
- 역할: Spring Boot `BgmAssetResolver`로부터 영문 음악 디렉팅 프롬프트, 길이(10~30초),
        시드(seed)를 받아 시나리오·분위기에 맞는 순수 연주곡(Instrumental) 32kHz WAV를 생성합니다.
- 보안/안정성:
  - 내부 Docker 네트워크(`shorts_default`) 전용, 외부 포트 미노출
  - 단일 `asyncio.Lock`으로 동시 GPU 추론 직렬화(VRAM OOM 방지)
  - 프롬프트 길이(<=400자), 생성 길이(5~30초), 출력 피크 정규화 및 앞/뒤 페이드 적용
"""

from __future__ import annotations

import asyncio
import hmac
import io
import logging
import os
import time
from contextlib import asynccontextmanager

import numpy as np
import scipy.io.wavfile
import torch
from fastapi import FastAPI, Header, HTTPException, Response
from pydantic import BaseModel, Field
from transformers import AutoProcessor, MusicgenForConditionalGeneration

logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
log = logging.getLogger("musicgen-sidecar")

MODEL_ID = os.environ.get("MUSICGEN_MODEL", "facebook/musicgen-small")
DEVICE = "cuda" if torch.cuda.is_available() else "cpu"
DTYPE = torch.float16 if DEVICE == "cuda" else torch.float32

_processor: AutoProcessor | None = None
_model: MusicgenForConditionalGeneration | None = None
_gpu_lock = asyncio.Lock()


class GenerateRequest(BaseModel):
    prompt: str = Field(..., min_length=3, max_length=400)
    durationSec: int = Field(default=15, ge=5, le=30)
    seed: int = Field(default=42, ge=0, le=2_147_483_647)
    guidanceScale: float = Field(default=3.2, ge=1.0, le=7.0)


@asynccontextmanager
async def lifespan(_app: FastAPI):
    global _processor, _model
    t0 = time.monotonic()
    log.info("Loading MusicGen model=%s device=%s dtype=%s ...", MODEL_ID, DEVICE, DTYPE)
    _processor = AutoProcessor.from_pretrained(MODEL_ID)
    _model = MusicgenForConditionalGeneration.from_pretrained(MODEL_ID, torch_dtype=DTYPE)
    _model.to(DEVICE)
    _model.eval()
    log.info("MusicGen ready in %.1fs (device=%s)", time.monotonic() - t0, DEVICE)
    yield


app = FastAPI(title="CNSU MusicGen BGM Sidecar", lifespan=lifespan)


@app.get("/health")
async def health():
    ready = _model is not None and _processor is not None
    return {
        "status": "ok" if ready else "loading",
        "model": MODEL_ID,
        "device": DEVICE,
        "ready": ready,
    }


def _generate_wav_bytes(prompt: str, duration_sec: int, seed: int, guidance_scale: float) -> bytes:
    assert _processor is not None and _model is not None
    # MusicGen-small frame_rate = 50 tokens/sec (최대 30초 = 1500 tokens)
    max_new_tokens = max(250, min(1500, int(duration_sec * 50)))

    torch.manual_seed(seed)
    if DEVICE == "cuda":
        torch.cuda.manual_seed_all(seed)

    inputs = _processor(text=[prompt], padding=True, return_tensors="pt").to(DEVICE)
    with torch.inference_mode():
        audio_values = _model.generate(
            **inputs,
            do_sample=True,
            guidance_scale=guidance_scale,
            max_new_tokens=max_new_tokens,
        )

    sample_rate = int(getattr(_model.config.audio_encoder, "sampling_rate", 32000))
    audio = audio_values[0, 0].detach().float().cpu().numpy()

    # DC 오프셋 제거 + 피크 정규화(0.88) + 앞 0.35초 / 뒤 1.0초 부드러운 페이드
    audio = audio - float(np.mean(audio))
    peak = float(np.max(np.abs(audio))) if audio.size > 0 else 0.0
    if peak > 1e-6:
        audio = audio * (0.88 / peak)

    fade_in = min(int(sample_rate * 0.35), audio.size // 4)
    if fade_in > 0:
        audio[:fade_in] *= np.linspace(0.0, 1.0, fade_in, dtype=np.float32)

    fade_out = min(int(sample_rate * 1.0), audio.size // 3)
    if fade_out > 0:
        audio[-fade_out:] *= np.linspace(1.0, 0.0, fade_out, dtype=np.float32)

    pcm16 = np.clip(audio * 32767.0, -32768.0, 32767.0).astype(np.int16)
    # FFmpeg amix 호환성을 위해 스테레오 2채널로 패킹
    stereo = np.stack([pcm16, pcm16], axis=-1)

    buf = io.BytesIO()
    scipy.io.wavfile.write(buf, sample_rate, stereo)
    return buf.getvalue()


_INTERNAL_WORKER_TOKEN = os.environ.get("INTERNAL_WORKER_TOKEN", "").strip()


@app.post("/generate")
async def generate(
    req: GenerateRequest,
    x_internal_worker_token: str | None = Header(default=None),
):
    if _INTERNAL_WORKER_TOKEN:
        if not x_internal_worker_token or not hmac.compare_digest(
            x_internal_worker_token.strip(), _INTERNAL_WORKER_TOKEN
        ):
            raise HTTPException(status_code=401, detail="Unauthorized")
    if _model is None or _processor is None:
        raise HTTPException(status_code=503, detail="MusicGen model is still loading")

    clean_prompt = " ".join(req.prompt.split()).strip()
    if len(clean_prompt) < 3:
        raise HTTPException(status_code=400, detail="Prompt is too short")

    t0 = time.monotonic()
    async with _gpu_lock:
        try:
            wav_bytes = await asyncio.to_thread(
                _generate_wav_bytes,
                clean_prompt,
                req.durationSec,
                req.seed,
                req.guidanceScale,
            )
        except Exception as exc:
            log.exception("MusicGen inference failed: %s", exc)
            raise HTTPException(status_code=500, detail="MusicGen inference failed") from exc
        finally:
            if DEVICE == "cuda":
                torch.cuda.empty_cache()

    elapsed = time.monotonic() - t0
    log.info(
        "Generated %ds WAV (%d bytes) in %.2fs seed=%d prompt=%.80s",
        req.durationSec,
        len(wav_bytes),
        elapsed,
        req.seed,
        clean_prompt,
    )
    return Response(content=wav_bytes, media_type="audio/wav")
