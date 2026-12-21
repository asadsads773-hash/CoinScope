"""Isolated boot tests. All Docker operations use a temporary fixture."""
import os
import subprocess
import tempfile
from pathlib import Path

root=Path(__file__).resolve().parent
with tempfile.TemporaryDirectory() as folder:
    dest=Path(folder)
    binary=dest/'docker'
    binary.write_text("""#!/bin/bash
set -eu
case "$1" in
  inspect)
    case "$3" in
      *Labels*) echo coinscope ;;
      *Health*) echo healthy ;;
      *) if test -f "$4"; then echo running; else echo exited; fi ;;
    esac ;;
  start) echo "$2" >> calls; touch "$2" ;;
  exec) cat >/dev/null; echo checked >> calls; echo "$REPORT" ;;
  *) exit 2 ;;
esac
""")
    binary.chmod(0o700)
    deps=['coinscope-'+s+'-1' for s in ['mysql','clickhouse','quant']]
    backend='coinscope-backend-1'
    def test(report,code,expected):
        (dest/'calls').write_text('')
        run=subprocess.run(['/bin/bash',root/'boot-v12.sh'],cwd=dest,
            env=dict(PATH=folder+':/usr/bin:/bin',REPORT=report),capture_output=True,text=True,timeout=5)
        assert run.returncode==code,(run.returncode,run.stderr)
        assert (dest/'calls').read_text().splitlines()==expected,(report,expected)
    test('0,1',78,deps+['checked'])
    test('1,0',78,['checked'])
    test('unknown',78,['checked'])
    test('0,0',0,['checked',backend])
    test('0,0',0,[])
    print('5 passed: real active, demo active, unknown, clean boot, already running')
