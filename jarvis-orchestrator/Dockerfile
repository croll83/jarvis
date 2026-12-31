# Jarvis Core Orchestrator

# TinyASR (STT su CPU, vedi tiny_stt.py): libreria e modelli dallo stesso commit.
# Si scaricano solo i file che servono: il repo porta i modelli di 75 lingue.
FROM rust:1-slim-bookworm AS tinyasr
ARG TINYASR_COMMIT=c2e03f26442ab2e4b9e14c3919a85eede2f86d84
RUN apt-get update && apt-get install -y --no-install-recommends git ca-certificates \
    && rm -rf /var/lib/apt/lists/*
RUN git clone -q --filter=blob:none --no-checkout https://github.com/dkaraush/tinyasr.git /src \
    && cd /src \
    && git sparse-checkout set --no-cone '/src/' '/include/' '/Cargo.*' '/LICENSE' \
       '/models/en-es-it-pt.tzf.gz' '/models/silero_vad.onnx.gz' \
    && git checkout -q "$TINYASR_COMMIT" \
    && cargo rustc --release --features c-api --crate-type cdylib \
    && mkdir /out && cp target/release/libtinyasr.so LICENSE /out/ \
    && gunzip -c models/en-es-it-pt.tzf.gz > /out/en-es-it-pt.tzf \
    && gunzip -c models/silero_vad.onnx.gz > /out/silero_vad.onnx \
    && cd /out && printf '%s\n' \
       '93d31b5893148bc52012611ad0075fd84d1b51eee5b32bac8fca39fa1c8afdf3  en-es-it-pt.tzf' \
       'f6f4407b41e05e277e7f5cfd9b9ae957b1dfe763c6076a934734c0b448e09b31  silero_vad.onnx' \
       | sha256sum -c -

FROM python:3.11-slim

# Metadata
LABEL maintainer="WAGMI Villa"
LABEL description="Jarvis AI Home Assistant Orchestrator"

# Variabili d'ambiente
ENV PYTHONUNBUFFERED=1
ENV PYTHONDONTWRITEBYTECODE=1

# Cartella di lavoro
WORKDIR /app

# Installa dipendenze di sistema (per websockets, audio, resemblyzer)
RUN apt-get update && apt-get install -y --no-install-recommends \
    gcc \
    curl \
    g++ \
    python3-dev \
    libsndfile1 \
    ffmpeg \
    cmake \
    libopus-dev \
    && rm -rf /var/lib/apt/lists/*

# Copia requirements prima (per cache Docker)
COPY requirements.txt .

# Installa PyTorch CPU-only PRIMA delle altre dipendenze
# Evita che resemblyzer tiri dentro nvidia-cuda (~15 GB)
RUN pip install --no-cache-dir \
    torch --index-url https://download.pytorch.org/whl/cpu && \
    pip install --no-cache-dir onnxruntime && \
    pip install --no-cache-dir -r requirements.txt

COPY --from=tinyasr /out /opt/tinyasr

# Copia il codice
COPY . .

# Crea cartelle necessarie
RUN mkdir -p /app/data /app/config

# Esponi porta API
EXPOSE 5000

# Healthcheck
HEALTHCHECK --interval=30s --timeout=10s --start-period=5s --retries=3 \
    CMD python -c "import urllib.request; urllib.request.urlopen('http://localhost:5000/health')" || exit 1

# Comando di avvio
CMD ["uvicorn", "main:app", "--host", "0.0.0.0", "--port", "5000"]
