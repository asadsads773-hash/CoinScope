#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
: "${RESEARCH_DATA:?export RESEARCH_DATA as absolute restored directory}"
[[ $RESEARCH_DATA == /* && -f $RESEARCH_DATA/snapshot.json ]]
dc=(docker compose --env-file .env.research -p coinscope-research -f compose.research.yaml)
nproc; free -h; df -h "$RESEARCH_DATA"
docker stats --no-stream --format '{{.Name}} {{.CPUPerc}} {{.MemUsage}}'
"${dc[@]}" --profile offline config -q
"${dc[@]}" build observer
"${dc[@]}" run --rm --no-deps observer python quant/research_service.py audit
if [[ ${RESEARCH_MODE:-rehearsal} == active ]]; then
  [[ -f $RESEARCH_DATA/TAKEOVER ]] || { echo 'Missing exclusive handoff'; exit 1; }
fi
"${dc[@]}" up -d --no-build observer
if [[ ${ENABLE_QUEUE:-0} == 1 ]]; then
  "${dc[@]}" --profile offline up -d --build queue
fi
sleep 3
bash scripts/check-research.sh
