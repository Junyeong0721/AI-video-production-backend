"""
충남도립대학교 AI TVCF 스튜디오 — RobustVideoMatting (RVM) 인물 전경 알파 매트 추출 워커.

학교 RTX 4090(24GB VRAM, $0 무료 로컬 GPU)에서 영상의 인물 전경 마스크(matte.mp4, 흑백)를
추출하여 FFmpeg alphamerge 기반 'Subject-Behind-Text (인물이 대형 한글 타이포 앞을 걸어가는 TVCF)' 합성을 지원합니다.
- 16GB 이상 CUDA GPU(RTX 4090): 고정밀 resnet50 백본 + FP16 가속 자동 선택
- 그 외 GPU/CPU: 경량 mobilenetv3 백본 자동 폴백
"""

from __future__ import annotations

import logging
import os
import subprocess
import tempfile
import threading
from pathlib import Path
from typing import Optional

import av
import numpy as np
import torch
from fastapi import FastAPI, File, Form, HTTPException, UploadFile
from fastapi.responses import FileResponse
from starlette.background import BackgroundTask

logging.basicConfig(level=logging.INFO)
logger = logging.getLogger("rvm-worker")

app = FastAPI(title="CNSU RVM Foreground Matte Worker", version="2.0.0")

_MODEL = None
_ACTIVE_BACKBONE = "mobilenetv3"
_DEVICE = "cuda" if torch.cuda.is_available() else "cpu"
_MODEL_LOCK = threading.Lock()


def _gpu_vram_gb() -> float:
    if not torch.cuda.is_available():
        return 0.0
    try:
        return torch.cuda.get_device_properties(0).total_memory / (1024 ** 3)
    except Exception:
        return 0.0


def _resolve_backbone() -> str:
    requested = os.environ.get("RVM_BACKBONE", "auto").strip().lower()
    if requested in ("resnet50", "mobilenetv3"):
        return requested
    # 학교 RTX 4090(24GB VRAM) 등 16GB 이상 GPU에서는 머리카락·교복 경계가 더 선명한 resnet50 자동 사용
    return "resnet50" if _gpu_vram_gb() >= 15.0 else "mobilenetv3"


def get_model():
    global _MODEL, _ACTIVE_BACKBONE
    if _MODEL is not None:
        return _MODEL
    with _MODEL_LOCK:
        if _MODEL is not None:
            return _MODEL
        backbone = _resolve_backbone()
        logger.info(
            "Loading RobustVideoMatting(%s) on device=%s (vram=%.1fGB)",
            backbone,
            _DEVICE,
            _gpu_vram_gb(),
        )
        model = torch.hub.load(
            "PeterL1n/RobustVideoMatting",
            backbone,
            trust_repo=True,
        )
        model = model.eval().to(_DEVICE)
        _ACTIVE_BACKBONE = backbone
        _MODEL = model
        return _MODEL


def auto_downsample_ratio(width: int, height: int) -> float:
    max_edge = max(width, height)
    high_vram = _gpu_vram_gb() >= 15.0
    if max_edge <= 720:
        return 0.5 if high_vram else 0.4
    if max_edge <= 1280:
        return 0.45 if high_vram else 0.35
    return 0.375 if high_vram else 0.25


def run_rvm_matte(
    input_video: Path,
    output_matte: Path,
    downsample_ratio: Optional[float] = None,
) -> None:
    model = get_model()
    container = av.open(str(input_video))
    v_stream = container.streams.video[0]
    width = v_stream.width
    height = v_stream.height
    fps = float(v_stream.average_rate or 24)
    ratio = downsample_ratio if downsample_ratio and 0.1 <= downsample_ratio <= 1.0 else auto_downsample_ratio(width, height)

    ffmpeg_cmd = [
        "ffmpeg",
        "-y",
        "-f",
        "rawvideo",
        "-vcodec",
        "rawvideo",
        "-pix_fmt",
        "gray",
        "-s",
        f"{width}x{height}",
        "-r",
        f"{fps:.3f}",
        "-i",
        "-",
        "-c:v",
        "libx264",
        "-crf",
        "18",
        "-preset",
        "fast",
        "-pix_fmt",
        "yuv420p",
        "-movflags",
        "+faststart",
        str(output_matte),
    ]
    proc = subprocess.Popen(
        ffmpeg_cmd,
        stdin=subprocess.PIPE,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.PIPE,
    )
    assert proc.stdin is not None

    rec = [None] * 4
    try:
        with torch.no_grad(), torch.amp.autocast("cuda", enabled=(_DEVICE == "cuda")):
            for frame in container.decode(video=0):
                rgb = frame.to_ndarray(format="rgb24")
                tensor = (
                    torch.from_numpy(rgb)
                    .permute(2, 0, 1)
                    .unsqueeze(0)
                    .float()
                    .div_(255.0)
                    .to(_DEVICE)
                )
                _, pha, *rec = model(tensor, *rec, downsample_ratio=ratio)
                alpha = pha.float().squeeze(0).squeeze(0).clamp(0.0, 1.0).mul(255.0).byte().cpu().numpy()
                proc.stdin.write(alpha.tobytes())
    finally:
        container.close()
        try:
            proc.stdin.close()
        except Exception:
            pass
        ret = proc.wait(timeout=180)
        if _DEVICE == "cuda":
            torch.cuda.empty_cache()
        if ret != 0:
            err = proc.stderr.read().decode("utf-8", errors="ignore")[-800:] if proc.stderr else ""
            raise RuntimeError(f"FFmpeg matte encode failed (exit={ret}): {err}")


@app.get("/health")
def health():
    gpu_name = torch.cuda.get_device_name(0) if torch.cuda.is_available() else None
    backbone = _ACTIVE_BACKBONE if _MODEL is not None else _resolve_backbone()
    return {
        "status": "ok",
        "device": _DEVICE,
        "gpu": gpu_name,
        "vram_gb": round(_gpu_vram_gb(), 1),
        "model": f"RobustVideoMatting-{backbone}",
    }


@app.post("/matte")
async def extract_matte(
    video: UploadFile = File(...),
    downsample_ratio: Optional[float] = Form(default=None),
):
    tmp_dir = Path(tempfile.mkdtemp(prefix="cnsu-rvm-"))
    in_path = tmp_dir / "input.mp4"
    out_path = tmp_dir / "matte.mp4"

    def cleanup():
        for p in (in_path, out_path):
            try:
                p.unlink(missing_ok=True)
            except Exception:
                pass
        try:
            tmp_dir.rmdir()
        except Exception:
            pass

    try:
        data = await video.read()
        if not data or len(data) < 256:
            cleanup()
            raise HTTPException(status_code=400, detail="Invalid or empty video payload")
        in_path.write_bytes(data)
        run_rvm_matte(in_path, out_path, downsample_ratio)
        if not out_path.is_file() or out_path.stat().st_size < 256:
            cleanup()
            raise HTTPException(status_code=500, detail="Matte output file was not created")
        return FileResponse(
            path=str(out_path),
            media_type="video/mp4",
            filename="matte.mp4",
            background=BackgroundTask(cleanup),
        )
    except HTTPException:
        raise
    except Exception as exc:
        logger.exception("RVM matte extraction failed")
        cleanup()
        raise HTTPException(status_code=500, detail=str(exc))
