"""Run on host with staged quant sources, independent of the trading stack."""
import fcntl,json,sqlite3,sys,hashlib,shutil,tempfile
from pathlib import Path
sys.path.insert(0,'quant')
import unified12 as u
from reconcile12 import reconcile

state=Path('state')
active='active' in sys.argv
name='shadow' if active else 'preflight'
d=json.loads((state/'public/unified.json').read_bytes())
assert d['code']==u.CODE and d['active']==active and 0<=u.now()-d['at']<180000
assert set(d['rows'])==set(u.ASSETS) and d['gross']<=200 and d['risk']<=4
lock=(state/'worker.lock').open('rb')
try:
    fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
except BlockingIOError:
    pass
else:
    raise RuntimeError('no exclusive worker')
db=sqlite3.connect('file:state/'+name+'.sqlite?mode=ro',uri=True)
db.execute('BEGIN')
events=reconcile(db)['events']
assert db.execute('select nav from ticks where digest=?',(d['digest'],)).fetchone()==(d['nav'],)
for sym,row in d['rows'].items():
    raw=db.execute('select raw from evidence where end=? and sym=?',(d['end'],sym)).fetchone()[0]
    assert row['hash']==hashlib.sha256(raw.encode()).hexdigest()
    result=u.study(json.loads(raw)['raw'],d['end'])
    assert all(row[k]==v for k,v in result.items())
    assert 0<=d['at']-d['quotes'][sym]['ts']<=30000
with tempfile.TemporaryDirectory() as root:
    backup=max((state/'backup').glob(name+'-*.sqlite'),key=lambda p:p.stat().st_mtime_ns)
    restored=shutil.copyfile(backup,Path(root)/'restored.sqlite')
    copy=u.connect(restored)
    reconcile(copy)
    assert copy.execute('select count(*) from ticks').fetchone()[0]>0
    copy.close()
print('verified',name,d['at'],d['nav'],events,'events',db.execute('select count(*) from ticks').fetchone()[0],'ticks, backup restored, lock verified')

