import gc
import json
import logging
import os
import tempfile
import threading
import time
import urllib.request
from pathlib import Path
from typing import Optional

import soundfile as sf
import torch
from fastapi import FastAPI, File, Form, HTTPException, UploadFile
from fastapi.responses import Response

from mmaudio.eval_utils import ModelConfig, all_model_cfg, generate, load_video
from mmaudio.model.flow_matching import FlowMatching
from mmaudio.model.networks import MMAudio, get_my_mmaudio
from mmaudio.model.utils.features_utils import FeaturesUtils

torch.backends.cuda.matmul.allow_tf32 = True
torch.backends.cudnn.allow_tf32 = True

logging.basicConfig(level=logging.INFO, format="[mmaudio-worker] %(levelname)s %(message)s")
log = logging.getLogger("mmaudio-worker")

VARIANT = os.environ.get("MMAUDIO_VARIANT", "small_44k").strip() or "small_44k"
NUM_STEPS = int(os.environ.get("MMAUDIO_STEPS", "20"))
CFG_STRENGTH = float(os.environ.get("MMAUDIO_CFG", "4.5"))
OLLAMA_API_URL = os.environ.get("OLLAMA_API_URL", "http://ollama:11434").rstrip("/")
MIN_FREE_VRAM_GB = float(os.environ.get("MMAUDIO_MIN_FREE_VRAM_GB", "5.5"))
DEFAULT_NEG_PROMPT = (
    "speech, human voice, talking, whispering, chatter, crowd voices, mouth sounds, "
    "shouting, singing, vocals, music, melody, instruments, "
    "wind roar, wind hiss, white noise, air hiss, loud harsh noise, distortion, static, clipping, siren"
)


def _free_ollama_vram_if_needed() -> None:
    """RTX 4090 여유 VRAM이 부족할 때(<5.5GB) 유휴 상주 중인 Ollama 모델만 잠시 언로드해 OOM을 원천 차단합니다."""
    if not torch.cuda.is_available() or not OLLAMA_API_URL:
        return
    try:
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
                log.info("Unloaded idle Ollama model %s to free VRAM for MMAudio", name)
            except Exception as exc:
                log.debug("Could not unload Ollama model %s: %s", name, exc)
        time.sleep(0.6)
        torch.cuda.empty_cache()
    except Exception as exc:
        log.debug("VRAM check / Ollama handshake skipped: %s", exc)

app = FastAPI(title="CNSU RTX 4090 MMAudio 44.1kHz Foley Worker (Phase 3C · $0)")

_lock = threading.Lock()
_net: Optional[MMAudio] = None
_feature_utils: Optional[FeaturesUtils] = None
_model_cfg: Optional[ModelConfig] = None
_dtype = torch.bfloat16 if torch.cuda.is_available() else torch.float32


def _ensure_loaded_on_cpu() -> tuple[MMAudio, FeaturesUtils, ModelConfig]:
    """
    가중치를 1회 다운로드·초기화해 시스템 RAM(CPU)에 상주시킵니다.
    유휴 시 GPU VRAM 점유율 0 MiB를 유지해 Ollama(14B/7B-VL)·Whisper·RVM·MusicGen과 충돌하지 않습니다.
    """
    global _net, _feature_utils, _model_cfg
    if _net is not None and _feature_utils is not None and _model_cfg is not None:
        return _net, _feature_utils, _model_cfg

    if VARIANT not in all_model_cfg:
        raise RuntimeError(f"Unsupported MMAudio variant: {VARIANT}")
    t0 = time.time()
    cfg: ModelConfig = all_model_cfg[VARIANT]
    cfg.download_if_needed()

    net: MMAudio = get_my_mmaudio(cfg.model_name).to("cpu", _dtype).eval()
    net.load_weights(torch.load(cfg.model_path, map_location="cpu", weights_only=True))

    feature_utils = FeaturesUtils(
        tod_vae_ckpt=cfg.vae_path,
        synchformer_ckpt=cfg.synchformer_ckpt,
        enable_conditions=True,
        mode=cfg.mode,
        bigvgan_vocoder_ckpt=cfg.bigvgan_16k_path,
        need_vae_encoder=False,
    ).to("cpu", _dtype).eval()

    _net = net
    _feature_utils = feature_utils
    _model_cfg = cfg
    log.info("Loaded MMAudio (%s) on CPU standby in %.1fs (0 MiB idle VRAM)", VARIANT, time.time() - t0)
    return _net, _feature_utils, _model_cfg


@app.get("/health")
def health():
    return {
        "status": "ok",
        "service": "cnsu-mmaudio-foley-worker",
        "variant": VARIANT,
        "cuda": torch.cuda.is_available(),
        "loaded_in_ram": _net is not None,
    }


import hmac
from fastapi import Header

_INTERNAL_WORKER_TOKEN = os.environ.get("INTERNAL_WORKER_TOKEN", "").strip()


@app.post("/foley")
def generate_foley(
    video: UploadFile = File(...),
    prompt: str = Form("crisp light footsteps on sunny campus walkway, faint distant morning birdsong, clean realistic foley"),
    duration: float = Form(10.0),
    negative_prompt: str = Form(DEFAULT_NEG_PROMPT),
    mode: str = Form("ambient"),
    x_internal_worker_token: Optional[str] = Header(default=None),
):
    if _INTERNAL_WORKER_TOKEN:
        if not x_internal_worker_token or not hmac.compare_digest(
            x_internal_worker_token.strip(), _INTERNAL_WORKER_TOKEN
        ):
            raise HTTPException(status_code=401, detail="Unauthorized")
    max_upload_bytes = 250 * 1024 * 1024
    video_bytes = video.file.read(max_upload_bytes + 1)
    if len(video_bytes) > max_upload_bytes:
        raise HTTPException(status_code=413, detail="Video payload exceeds 250MB limit")
    if not video_bytes or len(video_bytes) < 512:
        raise HTTPException(status_code=400, detail="Invalid or empty video payload")

    target_dur = max(3.0, min(32.0, float(duration)))
    safe_prompt = (prompt or "").strip()[:300] or "crisp light footsteps on sunny campus walkway, faint distant morning birdsong"
    safe_neg = (negative_prompt or DEFAULT_NEG_PROMPT).strip()[:300]
    visual_sync = (mode or "ambient").strip().lower() == "visual"

    with tempfile.TemporaryDirectory(prefix="cnsu-mmaudio-") as tmpdir:
        in_path = Path(tmpdir) / "input.mp4"
        out_wav = Path(tmpdir) / "foley.wav"
        in_path.write_bytes(video_bytes)

        with _lock:
            t0 = time.time()
            net, feature_utils, cfg = _ensure_loaded_on_cpu()
            device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
            try:
                if device.type == "cuda":
                    _free_ollama_vram_if_needed()
                net.to(device, _dtype)
                feature_utils.to(device, _dtype)

                with torch.inference_mode():
                    if visual_sync:
                        video_info = load_video(in_path, target_dur)
                        clip_frames = video_info.clip_frames.unsqueeze(0)
                        sync_frames = video_info.sync_frames.unsqueeze(0)
                        eff_dur = max(3.0, min(32.0, float(video_info.duration_sec)))
                    else:
                        # 말하는 영상(Talking Head)에서는 Synchformer가 입 모양을 보고 영어 잡음을 생성하는 현상을
                        # 원천 차단하기 위해 순수 텍스트 조건 44.1kHz 공간 앰비언스 모드로 생성합니다.
                        clip_frames = None
                        sync_frames = None
                        eff_dur = target_dur

                    seq_cfg = cfg.seq_cfg
                    seq_cfg.duration = eff_dur
                    net.update_seq_lengths(seq_cfg.latent_seq_len, seq_cfg.clip_seq_len, seq_cfg.sync_seq_len)

                    rng = torch.Generator(device=device)
                    rng.manual_seed(42)
                    fm = FlowMatching(min_sigma=0, inference_mode="euler", num_steps=NUM_STEPS)

                    audios = generate(
                        clip_frames,
                        sync_frames,
                        [safe_prompt],
                        negative_text=[safe_neg],
                        feature_utils=feature_utils,
                        net=net,
                        fm=fm,
                        rng=rng,
                        cfg_strength=CFG_STRENGTH,
                    )
                    audio = audios.float().cpu()[0]
                    if audio.ndim == 1:
                        audio = audio.unsqueeze(0)
                    # 스테레오 44.1kHz WAV 저장 (모노 출력일 경우 자연스럽게 2채널 복제)
                    if audio.shape[0] == 1:
                        audio = audio.repeat(2, 1)
                    peak = float(audio.abs().max().item()) if audio.numel() > 0 else 0.0
                    if peak > 0.95:
                        audio = audio * (0.90 / peak)
                    # soundfile expects [samples, channels] float32/PCM16
                    sf.write(str(out_wav), audio.transpose(0, 1).numpy(), int(seq_cfg.sampling_rate), subtype="PCM_16")

                wav_bytes = out_wav.read_bytes()
                log.info(
                    "Generated %.1fs 44.1kHz %s foley (%d bytes) in %.1fs on %s",
                    eff_dur,
                    "visual" if visual_sync else "ambient",
                    len(wav_bytes),
                    time.time() - t0,
                    device,
                )
                return Response(content=wav_bytes, media_type="audio/wav")
            except Exception:
                log.exception("MMAudio foley generation failed")
                raise HTTPException(status_code=500, detail="MMAudio foley generation failed")
            finally:
                # 추론 완료 즉시 CPU RAM으로 오프로드해 RTX 4090 VRAM 0 MiB 반환!
                if device.type == "cuda":
                    net.to("cpu")
                    feature_utils.to("cpu")
                    gc.collect()
                    torch.cuda.empty_cache()
