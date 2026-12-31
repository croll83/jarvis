FROM python:3.12-slim

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    DATA_DIR=/app/data \
    BIND_ADDR=0.0.0.0

WORKDIR /app
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt \
 && useradd --system --uid 10011 --home-dir /app --shell /usr/sbin/nologin glasses \
 && mkdir -p /app/data && chown glasses:glasses /app/data && chmod 0700 /app/data

COPY glasses_remote ./glasses_remote
COPY web ./web

USER glasses
EXPOSE 5011 5012
CMD ["python", "-m", "glasses_remote"]
