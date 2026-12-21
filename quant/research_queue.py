"""One offline engine at a time. No exchange network, dedup by alpha4_engine."""
import fcntl,os,shutil,subprocess,sys,time,signal,threading
from pathlib import Path
from alpha6_guard import STOP
root=Path("output/alpha04")
os.nice(12)
closing=threading.Event()
signal.signal(signal.SIGTERM, lambda *_: closing.set())
with (root/".scheduler.lck").open("a+b") as f:
    fcntl.flock(f,fcntl.LOCK_EX|fcntl.LOCK_NB)
    stamp=root/"last-run"
    while not closing.is_set() and time.time()+210<STOP and not Path("output/STOP").exists():
        now=time.time()
        if (not stamp.exists() or now-stamp.stat().st_mtime>=86400) and shutil.disk_usage(root).free>3*1024**3:
            mutex=(root/".queue.lck").open("a+b")
            fcntl.flock(mutex,fcntl.LOCK_EX)
            if time.time()+210>=STOP or closing.is_set():break
            stamp.touch()
            try:
                result=subprocess.run([sys.executable,"quant/alpha4_engine.py"],timeout=200)
                print("engine",result.returncode,flush=True)
            except subprocess.TimeoutExpired:print("engine timeout",flush=True)
            finally:mutex.close()
        closing.wait(600)
    closing.wait()

