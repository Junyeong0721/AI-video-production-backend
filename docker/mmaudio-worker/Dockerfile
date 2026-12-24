FROM pytorch/pytorch:2.5.1-cuda12.4-cudnn9-runtime

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    HF_HOME=/models/hf \
    TORCH_HOME=/models/torch \
    MMAUDIO_VARIANT=small_44k

WORKDIR /app

RUN apt-get update && apt-get install -y --no-install-recommends \
    ffmpeg \
    git \
    curl \
    libsndfile1 \
    libgl1 \
    libglib2.0-0 \
    && rm -rf /var/lib/apt/lists/*

# Keep base image torch 2.5.1+cu124 + torchaudio intact; install MMAudio runtime deps without replacing torch
RUN git clone --depth 1 https://github.com/hkchengrex/MMAudio.git /opt/mmaudio \
    && pip install --no-cache-dir --upgrade pip \
    && pip install --no-cache-dir --no-deps -e /opt/mmaudio \
    && pip install --no-cache-dir --upgrade-strategy only-if-needed \
       "fastapi>=0.115,<1.0" \
       "uvicorn[standard]>=0.32,<1.0" \
       "python-multipart>=0.0.9" \
       "huggingface_hub>=0.26" \
       "av>=14.0.1" \
       "open_clip_torch>=2.29.0" \
       "timm>=1.0.12" \
       "einops>=0.7" \
       "tensordict>=0.6.1" \
       "torchdiffeq>=0.2.5" \
       "nitrous-ema" \
       "hydra-core>=1.3.2" \
       "hydra_colorlog" \
       "colorlog" \
       "opencv-python-headless>=4.8" \
       "Pillow>=9.5" \
       "scipy>=1.13,<2.0" \
       "soundfile>=0.12" \
       "librosa>=0.10" \
       "tqdm>=4.66.1" \
       "gitpython>=3.1" \
       "python-dotenv" \
       "requests"

COPY app.py /app/app.py

# Persist downloaded MMAudio checkpoints inside the mounted /models Docker volume
RUN mkdir -p /models/hf /models/torch /models/weights /models/ext_weights \
    && ln -sfn /models/weights /app/weights \
    && ln -sfn /models/ext_weights /app/ext_weights

EXPOSE 8104
CMD ["uvicorn", "app:app", "--host", "0.0.0.0", "--port", "8104", "--workers", "1"]
