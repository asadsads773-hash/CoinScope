#!/usr/bin/env bash
set -euo pipefail
umask 077
cd "$HOME/coinscope09/v10"
test -f research_forward_v102.py
test -f research-daily10.sh
test "$(date +%z)" = +0000
list=$(mktemp)
if ! LC_ALL=C crontab -l >"$list" 2>cron-read.log; then
  grep -q '^no crontab for ' cron-read.log || exit 1
fi
job='2,7,12 0,4,8,12,16,20 * * * cd "$HOME/coinscope09/v10" && /usr/bin/flock -n forward.lock /usr/bin/timeout 130 /usr/bin/python3 -B research_forward_v102.py --out observations --proxy http://172.17.0.1:17891 >> forward.log 2>&1'
daily='21 0 * * * cd "$HOME/coinscope09/v10" && /usr/bin/flock -n daily.lock /usr/bin/timeout 480 /usr/bin/nice -n 15 bash research-daily10.sh >> daily.log 2>&1'
if ! grep -Fxq "$daily" "$list"; then
  if grep -q 'research-daily10.sh' "$list"; then exit 1; fi
  printf '\n%s\n' "$daily" >> "$list"
fi
if ! grep -Fxq "$job" "$list"; then
  if grep -q 'research_forward_v102.py' "$list"; then exit 1; fi
  printf '\n%s\n' "$job" >> "$list"
fi
crontab "$list"
crontab -l | grep -Fx "$daily"
crontab -l | grep -Fx "$job"
