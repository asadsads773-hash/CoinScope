FROM python:3.12-slim-bookworm AS collector
WORKDIR /research
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1 TZ=UTC OPENBLAS_NUM_THREADS=1
COPY quant/alpha3_observe.py quant/alpha4_forward.py quant/
CMD ["python","quant/alpha4_forward.py","--cycles","168"]
FROM collector AS offline
RUN pip install --no-cache-dir numpy==2.5.5 pandas==3.1.2 scipy==1.18.1
COPY quant/alpha*.py quant/
COPY docs/Alpha04协议.md docs/
CMD ["python","quant/alpha4_engine.py"]
