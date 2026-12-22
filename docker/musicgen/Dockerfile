FROM pytorch/pytorch:2.5.1-cuda12.4-cudnn9-runtime

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    HF_HOME=/models/hf \
    MUSICGEN_MODEL=facebook/musicgen-small

WORKDIR /app

# Keep base image torch 2.5.1+cu124 intact so torchvision/CUDA bindings never mismatch
RUN pip install --no-cache-dir --upgrade-strategy only-if-needed \
    "fastapi>=0.115,<1.0" \
    "uvicorn[standard]>=0.32,<1.0" \
    "transformers==4.46.3" \
    "sentencepiece>=0.2.0,<1.0" \
    "protobuf>=4.25,<6.0" \
    "scipy>=1.13,<2.0"

COPY app.py /app/app.py

RUN groupadd --gid 1000 appuser \
    && useradd --uid 1000 --gid 1000 --create-home appuser \
    && mkdir -p /models/hf \
    && chown -R appuser:appuser /app /models

USER appuser

EXPOSE 8001

CMD ["uvicorn", "app:app", "--host", "0.0.0.0", "--port", "8001", "--workers", "1"]
