FROM pytorch/pytorch:2.4.1-cuda12.1-cudnn9-runtime

WORKDIR /app

RUN apt-get update && apt-get install -y --no-install-recommends \
    ffmpeg \
    git \
    curl \
    && rm -rf /var/lib/apt/lists/*

COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt

# Pre-download RobustVideoMatting checkpoints (resnet50 for school RTX 4090 24GB + mobilenetv3 fallback)
RUN python3 -c "import torch; torch.hub.load('PeterL1n/RobustVideoMatting', 'resnet50', trust_repo=True); torch.hub.load('PeterL1n/RobustVideoMatting', 'mobilenetv3', trust_repo=True)" || true

COPY app.py .

EXPOSE 8102
CMD ["uvicorn", "app:app", "--host", "0.0.0.0", "--port", "8102", "--workers", "1"]
