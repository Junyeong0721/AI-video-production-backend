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

# Pin preinstalled torch/torchvision/torchaudio (2.5.1+cu124) via constraints so pip NEVER overwrites CUDA wheels!
RUN python3 -c "import torch, torchvision, torchaudio; open('/tmp/torch-pin.txt','w').write(f'torch=={torch.__version__}\ntorchvision=={torchvision.__version__}\ntorchaudio=={torchaudio.__version__}\nnumpy<2.1\n')" \
    && git clone --depth 1 https://github.com/hkchengrex/MMAudio.git /opt/mmaudio \
    && pip install --no-cache-dir --no-deps -e /opt/mmaudio \
    && pip install --no-cache-dir -c /tmp/torch-pin.txt --upgrade-strategy only-if-needed \
       "fastapi>=0.115,<1.0" \
       "uvicorn[standard]>=0.32,<1.0" \
       "python-multipart>=0.0.9" \
       "huggingface_hub>=0.26,<1.0" \
       "av>=14.0.1,<15.0" \
       "open_clip_torch>=2.29.0,<3.0" \
       "timm>=1.0.12,<1.0.16" \
       "einops>=0.7,<1.0" \
       "tensordict==0.6.2" \
       "torchdiffeq>=0.2.5,<1.0" \
       "nitrous-ema" \
       "hydra-core>=1.3.2,<2.0" \
       "hydra_colorlog" \
       "colorlog" \
       "opencv-python-headless>=4.8,<4.11" \
       "Pillow>=9.5,<12.0" \
       "scipy>=1.13,<2.0" \
       "soundfile>=0.12" \
       "librosa>=0.10,<1.0" \
       "tqdm>=4.66.1" \
       "gitpython>=3.1" \
       "python-dotenv" \
       "requests" \
    && rm -f /tmp/torch-pin.txt

COPY app.py /app/app.py

# Persist downloaded MMAudio checkpoints inside the mounted /models Docker volume
RUN mkdir -p /models/hf /models/torch /models/weights /models/ext_weights \
    && ln -sfn /models/weights /app/weights \
    && ln -sfn /models/ext_weights /app/ext_weights

EXPOSE 8104
CMD ["uvicorn", "app:app", "--host", "0.0.0.0", "--port", "8104", "--workers", "1"]
