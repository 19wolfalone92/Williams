"""R63 input preparation: original R54 archive; no extrapolation or future rows."""
import json, hashlib, sys
from pathlib import Path
from decimal import Decimal as D
from collections import defaultdict
root=Path("research/r54")
cutoff=1732726830000
raw=(root/"case-manifest.json").read_bytes()
assert hashlib.sha256(raw).hexdigest()=="26ebaca8afbe6d5f5bd2dc91daec405bdc94481e4244a639579fef9314a5775a"
frames={}
provenance={}
for path in sorted((root/"data").glob("*.json")):
    data=path.read_bytes()
    item=json.loads(data)
    key=item["symbol"]+":"+item["interval"]
    assert key not in frames
    rows=[r for r in item["rows"] if r[6]<cutoff]
    frames[key]=rows
    provenance[key]={"source_sha256":hashlib.sha256(data).hexdigest(),"rows":len(rows),
                     "first":rows[0][0],"last_close":rows[-1][6]}
assert len(frames)==75
assert all(len(rows)>=500 for key,rows in frames.items() if key.endswith(":1h"))
# Aggregate only complete UTC-aligned blocks; insufficient original 6h
# history is deliberately retained as an explicit optional-context gap.
for key,rows in list(frames.items()):
    if not key.endswith(":1h"): continue
    groups=defaultdict(list)
    for r in rows: groups[r[0]//21600000*21600000].append(r)
    result=[]
    for t,rs in sorted(groups.items()):
        if [r[0] for r in rs]!=list(range(t,t+21600000,3600000)):continue
        row=[t,rs[0][1],str(max(D(r[2]) for r in rs)),str(min(D(r[3]) for r in rs)),rs[-1][4],
             str(sum(D(r[5]) for r in rs)),t+21600000-1,str(sum(D(r[7]) for r in rs)),
             sum(int(r[8]) for r in rs),str(sum(D(r[9]) for r in rs)),str(sum(D(r[10]) for r in rs)),"0"]
        assert row[6]<cutoff
        result.append(row)
    frames[key.replace(":1h",":6h")]=result
out=Path(sys.argv[1]);out.mkdir(parents=True,exist_ok=True)
(out/"r63-original-history.json").write_text(json.dumps(frames,separators=(",",":")))
(out/"r63-history-provenance.json").write_text(json.dumps({"cutoff":cutoff,"original":provenance,"derived_6h_counts":{k:len(v) for k,v in frames.items() if k.endswith(":6h")}},indent=2))
