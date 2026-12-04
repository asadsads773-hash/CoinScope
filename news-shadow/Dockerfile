ARG NEWS_SHADOW_BASE=real-time-quotes-quant:latest
FROM ${NEWS_SHADOW_BASE}
USER root
WORKDIR /shadow
COPY wheel/ /wheel/
RUN python -m pip install --no-index --no-deps /wheel/pymysql-1.1.2-py3-none-any.whl
COPY logic.py worker.py calendar.json /shadow/
USER quant
ENTRYPOINT ["python", "-u", "/shadow/worker.py"]
