"""Compare the server observer and web chart at every archived 4H cutoff."""
import json, subprocess, sys
from pathlib import Path
sys.path.insert(0,'quant')
from research_forward10 import analyze,STEP,SYMBOLS
out={}
for sym in SYMBOLS:
    data=json.loads(Path('output/v10/okx',sym+'.json').read_bytes())
    bars=data['bars']
    out[sym]=[analyze(bars[i-60:i+1],int(bars[i][0])+STEP) for i in range(60,len(bars))]
Path('output/v10/parity.json').write_text(json.dumps(out))
subprocess.run(['node','--input-type=module'],input=r"""
import fs from 'node:fs'
import {structure4h,H4} from './frontend/src/utils/structure4h.js'
import assert from 'node:assert/strict'
const audit=JSON.parse(fs.readFileSync('output/v10/parity.json'))
for(const [sym,expected] of Object.entries(audit)){
const bars=JSON.parse(fs.readFileSync('output/v10/okx/'+sym+'.json')).bars.map(([t,open,high,low,close,volume])=>({datetime:new Date(+t).toISOString(),open,high,low,close,volume,confirmed:true}))
expected.forEach((p,i)=>{
const a=structure4h(bars.slice(i,i+61),Date.parse(bars[i+60].datetime)+H4)
for(const k of ['zoneSide','baseSide','atr'])assert.equal(a[k],p[k])
for(const k of ['zones','base']) for(const side of ['support','resistance'])assert.equal(a[k][side]?.center,p[k][side])
})
console.log(sym,expected.length,'matched')
}
""",text=True,check=True)
