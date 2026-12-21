from alpha_archive import ROOT,BASE,get,hashlib,cf
import csv,zipfile,datetime as dt

def missing(coin,kind):
    times=set()
    for p in (ROOT/'dev'/coin/kind).glob('*.zip'):
        with zipfile.ZipFile(p) as z:
            times.update(int(r[0]) for r in csv.reader(z.read(z.namelist()[0]).decode().splitlines()) if r[0].isdigit())
    return sorted(set(range(1640995200000,1767225600000,900000))-times)

def download(job):
    coin,kind,month=job
    p=ROOT/'daily'/coin/kind/(month+'.zip')
    url=BASE.replace('/monthly/','/daily/')+f'{kind}/{coin}/15m/{coin}-15m-{month}.zip'
    p.parent.mkdir(parents=True,exist_ok=True)
    if not p.exists():
        raw=get(url)
        digest=get(url+'.CHECKSUM').decode().split()[0]
        if hashlib.sha256(raw).hexdigest()!=digest:
            raise ValueError(url)
        p.with_suffix('.sha256').write_text(digest)
        p.write_bytes(raw)
    return p

if __name__=='__main__':
    jobs=set()
    for coin in ('BTCUSDT','ETHUSDT'):
        for kind in ('markPriceKlines','premiumIndexKlines'):
            for ts in missing(coin,kind):
                jobs.add((coin,kind,dt.datetime.fromtimestamp(ts/1000,dt.timezone.utc).strftime('%Y-%m-%d')))
    with cf.ThreadPoolExecutor(5) as pool:
        for p in pool.map(download,sorted(jobs)):
            print(p)

