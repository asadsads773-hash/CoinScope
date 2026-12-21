FROM python:3.12-slim-bookworm
ENV PYTHONPATH=/opt/upstream:/app PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1 TZ=UTC \
    HOME=/tmp NUMBA_CACHE_DIR=/tmp/numba OPENBLAS_NUM_THREADS=1 OMP_NUM_THREADS=1 \
    NUMBA_NUM_THREADS=2 MKL_NUM_THREADS=1 MLFLOW_DISABLE_AGENT_HINT=1
RUN apt-get update && apt-get install -y --no-install-recommends libgomp1 && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY quant/fusion-requirements.txt .
RUN pip install --no-cache-dir -r fusion-requirements.txt && pip check
COPY integrations/vnpy-cta/runtime/ /opt/upstream/
COPY quant/ /app/
# The backend runs as UID 10001 and reads the atomically published mode-0600 report.
RUN groupadd --gid 10001 fusion && useradd --no-create-home --home-dir /tmp --uid 10001 --gid fusion fusion \
    && install -d -o fusion -g fusion /reports/fusion
USER 10001:10001
WORKDIR /tmp
CMD ["python", "-m", "fusion_worker", "/reports/fusion", "--watch"]
