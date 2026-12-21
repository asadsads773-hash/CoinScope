#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
dc=(docker compose --env-file .env.research -p coinscope-research -f compose.research.yaml)
"${dc[@]}" ps
"${dc[@]}" exec -T observer python quant/research_service.py audit
"${dc[@]}" exec -T observer python quant/research_service.py health
docker stats --no-stream --format '{{.Name}} {{.MemUsage}} {{.CPUPerc}}' "$("${dc[@]}" ps -q observer)"
