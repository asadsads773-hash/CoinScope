#!/usr/bin/env bash
set -euo pipefail
umask 077
cd "$HOME/coinscope09/v10"
export TZ=UTC PYTHONDONTWRITEBYTECODE=1
test "$(date +%s)" -lt 1812843900 || exit 0
test "$(df -Pk . | awk 'END{print $4}')" -gt 5242880
mkdir -p daily
test "$(du -sk daily | cut -f1)" -lt 1048576
folder="daily/$(date +%Y%m%d)"
if test -e "$folder/done"; then exit 0; fi
python3 research_markets10.py --rolling --proxy http://172.17.0.1:17891 --out "$folder"
# The experiment assumes 8h settlements. Reject interval changes and stale feeds.
python3 - "$folder" <<'PY'
import json, sys
from pathlib import Path
from research_markets10 import SYMBOLS, STEP
root = Path(sys.argv[1])
for symbol in SYMBOLS:
    data = json.loads((root / (symbol + '.json')).read_bytes())
    times = [int(r['fundingTime']) for r in data['funding']]
    if not times or times[0] % (2*STEP) or times != list(range(times[0],data['cutoff'],2*STEP)):
        raise ValueError('incomplete or changed funding schedule for ' + symbol)
PY
python3 research_factors10.py "$folder"
date -u > "$folder/done"
