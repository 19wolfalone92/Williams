"""Run the existing Kotlin test peer with the immutable R65 tape and captured ACKs.
Counterfactual held-entry experiment: no scanner, no new Android order or STOP,
no order-cancellation logic, no realized closure qualification. No network.
"""
from pathlib import Path
from decimal import Decimal as D, ROUND_HALF_UP, ROUND_CEILING
import argparse, csv, hashlib, json, subprocess, tempfile

ROOT=Path(__file__).resolve().parents[1]
TAPE_SHA='755ef9f827c22e87effa8ed52e30d284662cf93a635352dc4612b458e96a933e'

def sha(p): return hashlib.sha256(p.read_bytes()).hexdigest()

def main():
    ap=argparse.ArgumentParser();ap.add_argument('recovery',type=Path);ap.add_argument('out',type=Path);a=ap.parse_args()
    root=a.recovery; out=a.out;out.mkdir(parents=True,exist_ok=True)
    tape=root/'evidence/r65-synchronized-tape-24h.json';assert sha(tape)==TAPE_SHA
    manifest=json.loads((root/'MANIFEST.json').read_text())
    cases=json.loads(tape.read_text())['cases']; results=[];checks=0
    with tempfile.TemporaryDirectory() as tmp:
        tmp=Path(tmp);jar=tmp/'peer.jar';shared=ROOT/'app/src/testShared/java/com/williamsbot'
        subprocess.run(['kotlinc',str(shared/'R65CausalExchangeLedger.kt'),str(shared/'R65PendingExchange.kt'),str(ROOT/'tools/R66CausalPeerReplayCli.kt'),'-include-runtime','-d',str(jar)],check=True)
        for case,rec in cases.items():
            evidence=root/f'evidence/build5492-{case}.json';assert sha(evidence)==manifest['files'][str(evidence.relative_to(root))]['sha256']
            ev=json.loads(evidence.read_text());assert ev['status']=='OBSERVED'
            posts=[r for r in ev['requests'] if r['method']=='POST' and r['path']=='/fapi/v1/algoOrder']
            assert len(posts)==1;post=posts[0];assert post['signature_verified'] and post['http_status']==200
            order=post['order_parameters'];intent=next(s for s in ev['snapshots'] if s['stage']=='r65_durable_acknowledgement')['intents'][0]
            assert intent['client_id']==order['clientAlgoId'];epoch=rec['observed_at_ms'];end=rec['end_exclusive_ms']
            records=[['CASE',case,epoch,end]]
            for symbol,item in sorted(rec['symbols'].items()):
                c=item['klines']['rows'];m=item['markPriceKlines']['rows'];assert len(c)==len(m)==288
                assert [r[0] for r in c]==[r[0] for r in m]
                h=json.loads((ROOT/'research/r54/data'/f'{symbol}-1h.json').read_text())['rows'];observed=[r for r in h if int(r[6])<epoch]
                scale=max(max(0,-D(str(r[i])).normalize().as_tuple().exponent) for r in observed for i in range(1,5));tick=str(D(1).scaleb(-scale))
                seed=[(x,y) for x,y in zip(c,m) if x[6]<epoch];assert len(seed)==1
                records.append(['SYMBOL',symbol,tick,seed[0][0][4],seed[0][1][4]])
                for x,y in zip(c,m):
                    if x[6]>=epoch: records.append(['BAR',symbol,x[0],*x[1:5],*y[1:5]])
            records.append(['ORDER',post['order_response']['createTime'],order['symbol'],order['clientAlgoId'],order['side'],order['triggerPrice'],order['quantity'],intent['confirmed_leverage']])
            inp=tmp/f'{case}.tsv';inp.write_text(''.join('\t'.join(map(str,r))+'\n' for r in records))
            log=subprocess.check_output(['java','-cp',str(jar),'com.williamsbot.R66CausalPeerReplayCli',str(inp)],text=True)
            (out/f'{case}-peer.tsv').write_text(log)
            rows=[r.split('\t') for r in log.splitlines()];fill=[r for r in rows if r[0]=='FILL'];bounds=[r for r in rows if r[0]=='BOUNDARY'];res=next(r for r in rows if r[0]=='RESULT')
            assert len(bounds)==287 and all(int(r[3])==15 for r in bounds)
            for b in bounds:
                at=int(b[2]);wallet,unreal,equity,margin,avail,amount,entry,mark=map(D,b[4:]);seen=[r for r in fill if int(r[4])<=at]
                if seen:
                    f=seen[0];qty,price,realized,fee=map(D,f[8:12]);assert fee==(qty*price*D('0.0004')).quantize(D('0.00000001'),rounding=ROUND_HALF_UP)
                    assert amount==qty*(1 if f[7]=='BUY' else -1) and entry==price
                    assert wallet==D(10000)+realized-fee and unreal==(mark-entry)*amount
                    expected_margin=(abs(amount)*mark/D(intent['confirmed_leverage'])).quantize(D('0.000000000000000001'),rounding=ROUND_CEILING)
                else:
                    assert amount==unreal==0 and wallet==D(10000)
                    expected_margin=(D(order['quantity'])*D(order['triggerPrice'])/D(intent['confirmed_leverage'])).quantize(D('0.000000000000000001'),rounding=ROUND_CEILING)
                assert equity==wallet+unreal and margin==expected_margin and avail==equity-margin;checks+=1
            # Independent OHLC crossing check, eligible complete bars only.
            r=rec['symbols'][order['symbol']]['klines']['rows'];level=D(order['triggerPrice']);accepted=post['order_response']['createTime']
            crossing=next((x for x in r if x[0]>=accepted and ((D(x[2])>=level) if order['side']=='BUY' else (D(x[3])<=level))),None)
            assert bool(fill)==bool(crossing)
            if fill: assert int(fill[0][4])==crossing[6]+1 and D(fill[0][9])==D(crossing[4])
            results.append({'case':case,'symbol':order['symbol'],'side':order['side'],'accepted_ms':accepted,'leverage':intent['confirmed_leverage'],'trigger':order['triggerPrice'],'qty':order['quantity'],'boundaries':int(res[2]),'symbol_bars':int(res[3]),'modeled_fills':int(res[4]),'terminal_parent':res[5],'open_positions':int(res[6]),'wallet':res[7],'equity':res[8],'income_rows':int(res[9]),'fill':fill,'first_eligible_crossing':crossing,'scope':'host counterfactual held entry; no Android runtime or automatic STOP/exit'})
    payload={'tape_sha256':TAPE_SHA,'scope':'host Kotlin peer; actual recorded ACK parameters replayed without operator cancellation; counterfactual, not autonomous qualification','decimal_boundary_checks':checks,'results':results}
    (out/'replay-summary.json').write_text(json.dumps(payload,indent=2)+'\n');print(json.dumps(payload,indent=2))
if __name__=='__main__':main()
