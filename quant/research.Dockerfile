ARG RUNTIME_IMAGE=real-time-quotes-quant:latest
FROM ${RUNTIME_IMAGE}
COPY candidate_baseline.py fetch_research_snapshot.py instruments.py maker_stress.py research_batch.py research_factors.py robustness.py runner.py trade_ledger.py /app/
ENV HOME=/tmp OPENBLAS_NUM_THREADS=1
WORKDIR /tmp
USER 10001:10001
ENTRYPOINT ["python", "-m", "research_batch"]
