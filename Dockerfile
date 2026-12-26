FROM python:3.12-slim

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    HOST=0.0.0.0 \
    PORT=3000

RUN apt-get update \
    && apt-get install -y --no-install-recommends ffmpeg ca-certificates \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /app

COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt

COPY server.py index.html app.js styles.css sites.json catalog.json domain_overrides.json manifest.webmanifest ./
COPY favicon-32.png icon-192.png icon-512.png apple-touch-icon.png ./

EXPOSE 3000

HEALTHCHECK --interval=30s --timeout=5s --start-period=15s --retries=3 \
    CMD python -c "import os, urllib.request; p = os.environ.get('PORT', '3000'); urllib.request.urlopen(f'http://127.0.0.1:{p}/api/health', timeout=4).read()" || exit 1

CMD ["python", "-u", "server.py"]
