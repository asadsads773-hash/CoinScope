FROM python:3.13-slim-bookworm@sha256:a1165e272e578941b84abc79e4ab38a0305cd12803a5c4247979ac7655f4d641
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1 PYTHONPATH=/opt/upstream:/app TZ=UTC
WORKDIR /app
COPY quant/requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt
COPY integrations/vnpy-cta/runtime/ /opt/upstream/
COPY quant/ .
RUN mkdir -p /app/.vntrader && useradd --uid 10001 --create-home quant && chown -R quant:quant /app
USER quant
EXPOSE 8091
CMD ["python", "server.py"]
