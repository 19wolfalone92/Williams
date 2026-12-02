"""R54 frozen development-data scanner examination; strictly no exchange transport."""
import json, os, sys, pathlib, hashlib, math, warnings
from decimal import Decimal as D, localcontext
from unittest.mock import patch
from collections import Counter
import pandas as pd
from data import _frame
from strategy import calculate_indicators, canonical_indicator_config_from_env
from futures_williams_runtime import FuturesWilliamsScanner
from williams_edition_rules import TC2
warnings.filterwarnings("ignore")
ROOT=pathlib.Path("research/r54")
FRAMES={"1h":3600000,"4h":14400000,"1d":86400000,"15m":900000,"5m":300000}
M=json.loads((ROOT/"case-manifest.json").read_text())
DATA={}
for path in sorted((ROOT/"data").glob("*.json")):
    x=json.loads(path.read_text()); rows=x["rows"]; frame=x["interval"]; step=FRAMES[frame]
    assert len(rows)==x["limit"] and rows[0][0]==x["startTime"] and rows[-1][6]==x["endTime"],path
    for i,r in enumerate(rows):
        assert len(r)==12 and r[0]%step==0 and r[6]==r[0]+step-1 and (not i or r[0]-rows[i-1][0]==step),path
        o,h,l,c,v=map(D,r[1:6])
        assert min(o,h,l,c)>0 and h>=max(o,c,l) and l<=min(o,c,h) and v>=0,path
    DATA[x["symbol"],frame]=rows
assert len(DATA)==75
for symbol,proof in M["h1_overlap"].items():
    rows=[r for r in DATA[symbol,"1h"] if r[0]>=proof["first_open_ms"]][:proof["rows"]]
    raw="".join(",".join([str(r[0])]+[format(D(x).normalize(),"f") for x in r[1:6]])+"\n" for r in rows)
    assert len(rows)==proof["rows"] and hashlib.sha256(raw.encode()).hexdigest()==proof["sha256"],symbol

def asof(symbol,frame,cutoff,limit=None):
    rows=[r for r in DATA.get((symbol,frame),[]) if r[6]<cutoff]
    return rows[-limit:] if limit else rows

def digest(rows):
    return hashlib.sha256(json.dumps(rows,separators=(",",":")).encode()).hexdigest()

def reference(rows):
    # Decimal mathematical oracle: independent of production implementation.
    with localcontext() as ctx:
        ctx.prec=60
        mid=[(D(r[2])+D(r[3]))/2 for r in rows]; n=len(mid)
        def avg(x):return sum(x,D(0))/len(x)
        ao=[avg(mid[i-4:i+1])-avg(mid[i-33:i+1]) for i in range(33,n)]
        result={"ao":ao[-1],"ac":ao[-1]-avg(ao[-5:])}
        for name,p,s in [("jaw",13,8),("teeth",8,5),("lips",5,3)]:
            v=avg(mid[:p])
            for x in mid[p:n-s]:v=(v*(p-1)+x)/p
            result[name]=v
        # These are RAW AO ordinal predicates, not independent entry labels.
        for side,op in [("long",lambda a,b:a>b),("short",lambda a,b:a<b)]:
            streak=0
            for a,b in zip(reversed(ao[1:]),reversed(ao[:-1])):
                if not op(a,b):break
                streak+=1
            result["ao_"+side+"_run3"]=streak>=3
            result["ao_"+side+"_third"]=streak==3
        return {k:str(v) if isinstance(v,D) else v for k,v in result.items()}

class HistoricalReadOnlyClient:
    def __init__(self,symbol,cutoff):self.symbol=symbol;self.cutoff=cutoff;self.reads=[]
    def klines(self,symbol,interval,limit=200):
        assert symbol==self.symbol
        rows=asof(symbol,interval,self.cutoff,limit);self.reads.append([interval,limit,len(rows)])
        if not rows:raise RuntimeError("ARCHIVE_FRAME_UNAVAILABLE")
        return rows
    def exchange_info(self,symbol):
        assert symbol==self.symbol
        # Inferred observed price quantum; NOT historical exchangeInfo.
        prices=[D(r[i]) for r in asof(symbol,"1h",self.cutoff,501) for i in range(1,5)]
        digits=max(0,max(-x.normalize().as_tuple().exponent for x in prices))
        return {"symbols":[{"symbol":symbol,"filters":[{"filterType":"PRICE_FILTER","tickSize":str(D(1).scaleb(-digits))}]}]}
    def book_ticker(self,symbol):raise RuntimeError("HISTORICAL_BOOK_UNAVAILABLE")

def clean(x):
    if isinstance(x,dict):return {str(k):clean(v) for k,v in x.items()}
    if isinstance(x,(list,tuple)):return [clean(v) for v in x]
    if hasattr(x,"item"):return clean(x.item())
    if isinstance(x,float) and not math.isfinite(x):return None
    if hasattr(x,"value"):return clean(x.value)
    return x

def run(case,refs):
    cid,symbol,cutoff=case["case_id"],case["symbol"],case["cutoff_ms"]
    client=HistoricalReadOnlyClient(symbol,cutoff)
    with patch("time.time",return_value=cutoff/1000):
        scanner=FuturesWilliamsScanner(client)
        candidates=scanner.analyse(symbol)
        trace=scanner.decision_traces.get(symbol,{})
        readiness=scanner.history_readiness.get(symbol,{})
        assert readiness.get("state")=="READY",readiness
        assert trace.get("as_of_close_ms")==cutoff and trace.get("history_contiguous") is True
        assert trace["closed_bar_count"]==501
        raw=asof(symbol,"1h",cutoff,501);ind=calculate_indicators(_frame(raw),scanner.config);last=ind.iloc[-1]
        phase=trace["market_phase"];reading=trace["market_reading"];h1=next(x for x in phase["frames"] if x["frame"]=="1h")
        hierarchy=scanner.wave_reports[symbol].to_dict()
        signals={s.signal_id:s.to_dict() for c in candidates for s in c.all_signals if s.strategy_profile==TC2}
        entries=[s for s in signals.values() if s["role"]=="ENTRY"]
        families={"WM1":"REVERSAL","WM2":"SUPER_AO","WM3":"FRACTAL"}
        fields={"market_structure":phase["frames"],"direction":reading.get("observed_bias"),
                "market_phase":h1,"scale":{f:len(asof(symbol,f,cutoff)) for f in FRAMES},
                "primary_scenario":h1.get("hypotheses",[]),
                "alternative_scenario":[s for s in hierarchy.get("scenarios",[]) if s.get("status")=="ALTERNATIVE"],
                "possible_wave_structure":hierarchy,"AO":float(last["ao"]),"AC":float(last["ac"]),
                "Alligator":{k:float(last[k+"_current"]) for k in ("jaw","teeth","lips")},
                "angulation":reading.get("angulation"),
                **{name:[s for s in entries if s["signal_type"]==family] for name,family in families.items()},
                "signal_validity":{"scanner_ready":readiness,"candidate_count":len(candidates),"entry_count":len(entries),"not_final_admission":True,"trace":trace["decision"]},
                "pending_entry":entries,"initial_protection":[{k:s[k] for k in ("signal_id","side","protective_reference")} for s in entries],
                "invalidation_basis":[{"signal_id":s["signal_id"],"protective_reference":s["protective_reference"]} for s in entries],
                "addition_possible":[s for s in signals.values() if s["role"]=="ADD_ON"],"trailing":None,"exit_bases":None,
                "uncertainty":{"source":"R44 development only","missing_historical_tick_and_book":True,"missing_campaign_state":True,"observer_errors":trace.get("observer_errors",{})}}
        actual={"ao":float(last["ao"]),"ac":float(last["ac"]),**{k:float(last[k+"_current"]) for k in ("jaw","teeth","lips")},
                "ao_long_run3":bool(last["long_super_ao_signal"]),"ao_short_run3":bool(last["short_super_ao_signal"]),
                "ao_long_third":int(last["ao_green_streak"])==3,"ao_short_third":int(last["ao_red_streak"])==3}
        math_rows=[]
        for iv,ref in refs.items():
            rows=asof(symbol,iv,cutoff,501)
            assert digest(rows)==ref["input_sha256"]
            if iv=="1h":values=actual
            else:
                x=calculate_indicators(_frame(rows),scanner.config).iloc[-1]
                values={"ao":float(x["ao"]),"ac":float(x["ac"]),**{k:float(x[k+"_current"]) for k in ("jaw","teeth","lips")}}
            for k in ("ao","ac","jaw","teeth","lips"):
                err=abs(D(str(values[k]))-D(ref["reference"][k]))
                math_rows.append({"frame":iv,"indicator":k,"expected":ref["reference"][k],"actual":values[k],"absolute_error":str(err),"pass":err<=D("1e-8")})
        return clean({"case_id":cid,"symbol":symbol,"cutoff_ms":cutoff,"history_readiness":readiness,"reads":client.reads,"fields":fields,
            "indicator_input_sha256":digest(raw),"numbers":actual,"entries":entries,"math":math_rows,"trace":trace})

def main():
    out=pathlib.Path(sys.argv[1]);out.mkdir(parents=True,exist_ok=True)
    symbols=set(sys.argv[2].split(","))
    cases=[c for c in M["cases"] if c["symbol"] in symbols]
    assert cases
    os.environ["WILLIAMS_SIGNAL_PROFILE"]=TC2
    # Freeze deterministic reference before any production scanner result is computed.
    ref_file=out/"references.jsonl"
    refs={}
    with ref_file.open("w") as f:
        for c in cases:
            ref={}
            for iv in FRAMES:
                rows=asof(c["symbol"],iv,c["cutoff_ms"],501)
                if len(rows)<501:
                    assert iv=="5m"  # M5 only at each symbol's last cutoff.
                    continue
                assert rows[-1][6]<c["cutoff_ms"]
                r={"case_id":c["case_id"],"frame":iv,"input_sha256":digest(rows),"reference":reference(rows)}
                f.write(json.dumps(r,separators=(",",":"))+"\n");ref[iv]=r
            refs[c["case_id"]]=ref
    (out/"references.sha256").write_text(hashlib.sha256(ref_file.read_bytes()).hexdigest()+"\n")
    with (out/"exam.jsonl").open("w") as f:
        for c in cases:
            result=run(c,refs[c["case_id"]])
            f.write(json.dumps(result,ensure_ascii=False,allow_nan=False,default=str)+"\n");f.flush()
            print(c["case_id"],result["history_readiness"]["state"],"entry hypotheses",len(result["entries"]),flush=True)
    print("R54 diagnostic cases processed:",len(cases),"No independent expert labels or final signed admission.",flush=True)

if __name__=="__main__":main()
