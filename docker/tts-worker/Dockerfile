FROM python:3.11-slim

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    HOME=/models \
    HF_HOME=/models/hf \
    SUPERTONIC_MODEL_DIR=/models/supertonic \
    SUPERTONIC_STEPS=8 \
    OMP_NUM_THREADS=4

WORKDIR /app

RUN apt-get update && apt-get install -y --no-install-recommends \
    libsndfile1 \
    curl \
    && rm -rf /var/lib/apt/lists/* \
    && useradd -m -u 1000 -s /usr/sbin/nologin appuser

RUN pip install --no-cache-dir \
    "supertonic>=1.0.0" \
    "fastapi>=0.115,<1.0" \
    "uvicorn[standard]>=0.32,<1.0" \
    "numpy>=1.26,<3.0" \
    "soundfile>=0.12" \
    "onnxruntime>=1.19"

COPY app.py /app/app.py

RUN mkdir -p /models/hf /models/supertonic \
    && chown -R appuser:appuser /app /models

USER appuser

EXPOSE 8105
CMD ["uvicorn", "app:app", "--host", "0.0.0.0", "--port", "8105", "--workers", "1"]
