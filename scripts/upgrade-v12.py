"""Archived ledger rehearsal. Production upgrades are retired."""
from pathlib import Path
import sys, sqlite3, tempfile, time
sys.path.insert(0,'quant')
import unified12 as u
from reconcile12 import reconcile

def verify(db):
    print(reconcile(db))
    u.check(db.execute("SELECT code FROM freeze").fetchall()==[(u.PREVIOUS,)],'expected revision 1')
    u.check(not u.book(u.replay(db))[0],'flat account required')
    u.check(not db.execute("SELECT 1 FROM sqlite_master WHERE name='upgrades'").fetchone(),'already upgraded')
    t,nav=db.execute('SELECT at,nav FROM ticks ORDER BY at DESC LIMIT 1').fetchone()
    u.check(0<=u.now()-t<180000 and nav is not None,'stale account')

def main():
    if sys.argv[1:] == ['prepare']:
        raise SystemExit('Ledger migration retired. No account was modified.')
    db=sqlite3.connect('file:../state/shadow.sqlite?mode=ro',uri=True)
    db.execute('BEGIN')
    verify(db)
    with tempfile.TemporaryDirectory() as tmp:
        path=Path(tmp)/'shadow.sqlite'
        path.touch(exist_ok=False)
        copy=sqlite3.connect(path)
        db.backup(copy)
        copy.close()
        test=u.connect(path,upgrade=True)
        u.snapshot(test,path,int(time.time()//86400))
        test.close()
        restored=u.connect(path)
        print('rehearsal',reconcile(restored),u.CODE)
        restored.close()
    db.close()

if __name__=='__main__':
    main()
