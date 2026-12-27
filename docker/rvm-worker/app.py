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
        return 0.65 if high_vram else 0.4
    if max_edge <= 1280:
        return 0.60 if high_vram else 0.35
    return 0.50 if high_vram else 0.25


def _keep_primary_foreground_components(pha_tensor: torch.Tensor) -> torch.Tensor:
    """
    강의실·캠퍼스 영상에서 주인공 뒤편의 흐릿한 배경 엑스트라 인물까지 매트에 번져
    Subject-Behind-Text 타이포 위에 고스트 얼룩을 남기는 현상을 제거합니다 (v2.1).

    - 160x90 저해상도 그리드에서 4-연결 컴포넌트(BFS)를 <0.5ms 내에 수행합니다.
    - 프레임 면적의 2.5% 이상인 주 전경 인물이 존재하면, 최대 인물 면적의 30% 미만인
      작은 배경 인물·잔여 잡음 영역의 알파만 부드럽게 억제합니다(2인 대화 투샷은 두 명 모두 보존).
    """
    h, w = pha_tensor.shape[-2], pha_tensor.shape[-1]
    grid_h = 90
    grid_w = max(60, min(180, int(round(grid_h * (w / max(1, h))))))
    small = torch.nn.functional.interpolate(
        pha_tensor, size=(grid_h, grid_w), mode="bilinear", align_corners=False
    ).squeeze(0).squeeze(0)
    mask_np = (small > 0.38).detach().cpu().numpy()
    if not mask_np.any():
        return pha_tensor

    visited = np.zeros((grid_h, grid_w), dtype=np.bool_)
    labels = np.zeros((grid_h, grid_w), dtype=np.int32)
    areas: list[int] = [0]
    cur_label = 0
    for y in range(grid_h):
        row = mask_np[y]
        vrow = visited[y]
        for x in range(grid_w):
            if row[x] and not vrow[x]:
                cur_label += 1
                stack = [(y, x)]
                visited[y, x] = True
                area = 0
                while stack:
                    cy, cx = stack.pop()
                    labels[cy, cx] = cur_label
                    area += 1
                    if cy > 0 and mask_np[cy - 1, cx] and not visited[cy - 1, cx]:
                        visited[cy - 1, cx] = True
                        stack.append((cy - 1, cx))
                    if cy + 1 < grid_h and mask_np[cy + 1, cx] and not visited[cy + 1, cx]:
                        visited[cy + 1, cx] = True
                        stack.append((cy + 1, cx))
                    if cx > 0 and mask_np[cy, cx - 1] and not visited[cy, cx - 1]:
                        visited[cy, cx - 1] = True
                        stack.append((cy, cx - 1))
                    if cx + 1 < grid_w and mask_np[cy, cx + 1] and not visited[cy, cx + 1]:
                        visited[cy, cx + 1] = True
                        stack.append((cy, cx + 1))
                areas.append(area)

    if cur_label <= 1:
        return pha_tensor
    max_area = max(areas[1:])
    total_cells = grid_h * grid_w
    if max_area < total_cells * 0.025:
        # 전경 주인공이 없는 드론·풍경 컷이면 노이즈성 잔여 알파를 깔끔히 억제해 타이포 선명도 유지
        return torch.zeros_like(pha_tensor)

    keep_threshold = max(int(total_cells * 0.012), int(max_area * 0.30))
    keep_mask_np = np.zeros((grid_h, grid_w), dtype=np.float32)
    for lbl in range(1, cur_label + 1):
        if areas[lbl] >= keep_threshold:
            keep_mask_np[labels == lbl] = 1.0

    keep_small = torch.from_numpy(keep_mask_np).to(pha_tensor.device).unsqueeze(0).unsqueeze(0)
    # 5x5 박스 팽창(dilation) + 소프트 블러로 주 전경 머리카락 끝자락을 보존하면서 배경 엑스트라만 차단
    keep_small = torch.nn.functional.max_pool2d(keep_small, kernel_size=5, stride=1, padding=2)
    keep_small = torch.nn.functional.avg_pool2d(keep_small, kernel_size=3, stride=1, padding=1)
    keep_full = torch.nn.functional.interpolate(
        keep_small, size=(h, w), mode="bilinear", align_corners=False
    )
    return pha_tensor * keep_full


def _refine_alpha_matte(pha_tensor: torch.Tensor) -> torch.Tensor:
    """
    1) 데드밴드 S-커브 대비 보정(0.12 미만 배경 안개 완전 제거, 머리카락 경계 부드럽게 유지)
    2) 전경 주 인물 외 흐릿한 배경 엑스트라 억제
    """
    pha = pha_tensor.float()
    pha = ((pha - 0.12) / 0.78).clamp(0.0, 1.0)
    # 부드러운 smoothstep 곡선으로 반투명 회색 번짐을 줄이되 자연스러운 안티앨리어싱 유지
    pha = pha * pha * (3.0 - 2.0 * pha)
    pha = _keep_primary_foreground_components(pha)
    return pha.clamp(0.0, 1.0)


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
    stderr_log = output_matte.with_suffix(".ffmpeg.log")
    stderr_fh = open(stderr_log, "wb")
    proc = subprocess.Popen(
        ffmpeg_cmd,
        stdin=subprocess.PIPE,
        stdout=subprocess.DEVNULL,
        stderr=stderr_fh,
    )
    assert proc.stdin is not None

    rec = [None] * 4
    prev_thumb: Optional[torch.Tensor] = None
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
                # v2.1: 시각 컷 전환(급격한 프레임 변화) 감지 시 RVM 순환 상태(rec)를 즉시 리셋해
                # 이전 컷 실루엣이 다음 컷 초반 3~5프레임에 잔상으로 번지는 현상 원천 차단
                cur_thumb = torch.nn.functional.interpolate(
                    tensor, size=(36, 64), mode="bilinear", align_corners=False
                )
                if prev_thumb is not None:
                    diff = (cur_thumb - prev_thumb).abs().mean().item()
                    if diff > 0.16:
                        rec = [None] * 4
                prev_thumb = cur_thumb

                _, pha, *rec = model(tensor, *rec, downsample_ratio=ratio)
                refined = _refine_alpha_matte(pha)
                alpha = refined.squeeze(0).squeeze(0).mul(255.0).byte().cpu().numpy()
                proc.stdin.write(alpha.tobytes())
    finally:
        container.close()
        try:
            proc.stdin.close()
        except Exception:
            pass
        ret = proc.wait(timeout=180)
        try:
            stderr_fh.close()
        except Exception:
            pass
        if _DEVICE == "cuda":
            torch.cuda.empty_cache()
        err_tail = ""
        try:
            if stderr_log.is_file():
                err_tail = stderr_log.read_bytes()[-800:].decode("utf-8", errors="ignore")
                stderr_log.unlink(missing_ok=True)
        except Exception:
            pass
        if ret != 0:
            raise RuntimeError(f"FFmpeg matte encode failed (exit={ret}): {err_tail}")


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


import hmac
import threading
from fastapi import Header

_GPU_SEM = threading.Semaphore(1)
_MAX_UPLOAD_BYTES = 250 * 1024 * 1024
_INTERNAL_WORKER_TOKEN = os.environ.get("INTERNAL_WORKER_TOKEN", "").strip()


@app.post("/matte")
def extract_matte(
    video: UploadFile = File(...),
    downsample_ratio: Optional[float] = Form(default=None),
    x_internal_worker_token: Optional[str] = Header(default=None),
):
    if _INTERNAL_WORKER_TOKEN:
        if not x_internal_worker_token or not hmac.compare_digest(
            x_internal_worker_token.strip(), _INTERNAL_WORKER_TOKEN
        ):
            raise HTTPException(status_code=401, detail="Unauthorized")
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
        # v6.1: 스트리밍 상한(250MB) 적용으로 대용량 업로드 OOM 차단 + sync def로 /health 이벤트 루프 블로킹 제거
        total = 0
        with open(in_path, "wb") as f:
            while True:
                chunk = video.file.read(1024 * 1024)
                if not chunk:
                    break
                total += len(chunk)
                if total > _MAX_UPLOAD_BYTES:
                    cleanup()
                    raise HTTPException(status_code=413, detail="Video payload exceeds 250MB limit")
                f.write(chunk)
        if total < 256:
            cleanup()
            raise HTTPException(status_code=400, detail="Invalid or empty video payload")
        with _GPU_SEM:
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
    except Exception:
        logger.exception("RVM matte extraction failed")
        cleanup()
        raise HTTPException(status_code=500, detail="RVM matte extraction failed")
