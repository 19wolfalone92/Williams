"""R63 input preparation: original R54 archive; no extrapolation or future rows."""
import json, hashlib, sys
from argparse import ArgumentParser
from pathlib import Path
from decimal import Decimal as D
from collections import defaultdict
parser=ArgumentParser()
parser.add_argument("output",type=Path)
parser.add_argument("--h6-extension",type=Path)
args=parser.parse_args()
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
# Extension is used exclusively for H6. Original decision frames stay identical.
extensions={}
extension_provenance={}
if args.h6_extension:
    for path in sorted(args.h6_extension.glob("batch-*.json")):
        raw=path.read_bytes()
        batch=json.loads(raw)
        assert batch["schema"]==1 and batch["interval"]=="1h" and batch["cutoff_ms"]==cutoff
        assert batch["source_head"]=="2220fbc6f7920f9045d9b62556a4a4bef1f667e9"
        for symbol,item in batch["symbols"].items():
            key=symbol+":1h"
            assert key not in extensions and key in frames
            original=frames[key]
            source=(root/"data"/(symbol+"-1h.json")).read_bytes()
            assert hashlib.sha1(b"blob "+str(len(source)).encode()+b"\0"+source).hexdigest()==item["original_h1_blob"]
            rows=item["rows"]
            assert len(rows)==item["limit"] and rows[0][0]==item["startTime"] and rows[-1][6]==item["endTime"]
            assert [r[0] for r in rows]==list(range(rows[0][0],rows[-1][0]+3600000,3600000))
            for r in rows:
                assert len(r)==12 and r[0]%3600000==0 and r[6]==r[0]+3599999 and r[6]<cutoff
                assert D(r[2])>=max(D(r[1]),D(r[4])) and D(r[3])<=min(D(r[1]),D(r[4]))
                assert all(D(r[i])>=0 for i in (5,7,8,9,10))
            old={r[0]:r for r in original}
            overlap=[r for r in rows if r[0] in old]
            earlier=[r for r in rows if r[0]<original[0][0]]
            assert len(overlap)>=6 and len(overlap)==item["overlap_count"] and all(old[r[0]]==r for r in overlap)
            assert len(earlier)==item["new_h1_rows"] and earlier[-1][0]+3600000==original[0][0]
            assert len(earlier)+len(overlap)==len(rows)
            extensions[key]=earlier
            extension_provenance[key]={"new_h1_rows":len(earlier),"overlap_count":len(overlap),"batch_sha256":hashlib.sha256(raw).hexdigest(),"original_h1_blob":item["original_h1_blob"]}
    assert set(extensions)=={k for k in frames if k.endswith(":1h")}
# Aggregate only complete UTC-aligned blocks; no interpolation.
for key,rows in list(frames.items()):
    if not key.endswith(":1h"): continue
    groups=defaultdict(list)
    for r in extensions.get(key,[])+rows: groups[r[0]//21600000*21600000].append(r)
    result=[]
    for t,rs in sorted(groups.items()):
        if [r[0] for r in rs]!=list(range(t,t+21600000,3600000)):continue
        row=[t,rs[0][1],str(max(D(r[2]) for r in rs)),str(min(D(r[3]) for r in rs)),rs[-1][4],
             str(sum(D(r[5]) for r in rs)),t+21600000-1,str(sum(D(r[7]) for r in rs)),
             sum(int(r[8]) for r in rs),str(sum(D(r[9]) for r in rs)),str(sum(D(r[10]) for r in rs)),"0"]
        assert row[6]<cutoff
        result.append(row)
    if args.h6_extension: assert len(result)==140, (key,len(result))
    frames[key.replace(":1h",":6h")]=result
out=args.output;out.mkdir(parents=True,exist_ok=True)
(out/"r63-original-history.json").write_text(json.dumps(frames,separators=(",",":")))
(out/"r63-history-provenance.json").write_text(json.dumps({"cutoff":cutoff,"original":provenance,"h6_extension":extension_provenance,"derived_6h_counts":{k:len(v) for k,v in frames.items() if k.endswith(":6h")}},indent=2))
