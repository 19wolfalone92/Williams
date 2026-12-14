"""Synthetic negative controls for research tooling only; not market or Android evidence."""
import tempfile,unittest,json,hashlib
from pathlib import Path
from decimal import Decimal as D
from research.autonomous_r91 import engine
from research.autonomous_r91.review import stop_violations,economics
from research.autonomous_r91.source_audit import compare_hourly,write_json,file_sha

class ResearchTests(unittest.TestCase):
    def test_plans_pinned(self):
        for name,n in [('plan.json',2),('plan_15.json',15)]:
            plan,p=engine.plan_load(name);self.assertEqual(len(plan['symbols']),n)
            self.assertEqual(len(set(plan['symbols'])),n)
            self.assertEqual(plan['source_tree'],engine.BASE)
            self.assertEqual(plan['wallet_usdt'],5000)
        with self.assertRaises(ValueError):engine.plan_load('../plan.json')
    def test_source_compare(self):
        h1=[[0,'10','12','9','11','12',3599999,'120','12','6','60','0']]
        m5=[[j*300000,'10','12','9','11','1',(j+1)*300000-1,'10','1','.5','5','0'] for j in range(12)]
        self.assertEqual(compare_hourly(h1,m5),[])
        m5[-1][5]='2';self.assertIn('5',compare_hourly(h1,m5)[0]['fields'])
        m5[-1][0]=0
        with self.assertRaises(ValueError):compare_hourly(h1,m5)
    def test_stop_monotonic_negative(self):
        row={'direction':'LONG','entry_price':100,'initial_stop':95,'entry_time_ms':3600001,'campaign_id':'synthetic','symbol':'ETHUSDT','final_stop':96,'stop_history':json.dumps([{'stop':95},{'stop':96,'old_stop':95,'time_ms':7200000,'reason':'TC2_LAST_5_CLOSED_BARS'}])}
        err,early=stop_violations(row);self.assertFalse(err);self.assertEqual(early[0]['observed_full_h1'],0)
        row['final_stop']=94;row['stop_history']=json.dumps([{'stop':95},{'stop':94,'old_stop':95,'time_ms':7200000,'reason':'TC2_LAST_5_CLOSED_BARS'}]);self.assertIn('stop_not_strictly_tighter',stop_violations(row)[0])
    def test_exact_ledger(self):
        r=economics([{'status':'CLOSED','net_pnl':'1.1','funding':'0','fees':'.01'},{'status':'CLOSED','net_pnl':'-2.2','funding':'.1','fees':'.02'},{'status':'OPEN','net_pnl':'999','funding':'0','fees':'0'}]);self.assertEqual(r['net_pnl'],D('-1.1'));self.assertEqual(r['profit_factor'],D('.5'));self.assertEqual(r['win_rate_pct'],D(50))
    def test_seal_negative_controls(self):
        with tempfile.TemporaryDirectory() as tmp:
            p=Path(tmp);raw=p/'raw';raw.mkdir();plan={'experiments':[{'id':'U'}]};(raw/'U').mkdir();a=p/'audit.json';a.write_text('{}')
            for k in engine.RAW:(raw/'U'/k).write_text('one')
            for k in ('coverage.json','exchange_info_proxy.json','indicator_config.json','replay_summary.json'):(raw/k).write_text('two')
            seal=p/'seal.json';write_json(seal,engine.evidence_seal(raw,plan,a));digest=file_sha(seal);engine.verify_seal(raw,plan,a,seal,digest)
            path=raw/'U/events.jsonl';path.write_text('mutated')
            with self.assertRaisesRegex(ValueError,'changed'):engine.verify_seal(raw,plan,a,seal,digest)
            path.write_text('one');a.write_text('{"changed":true}')
            with self.assertRaisesRegex(ValueError,'changed'):engine.verify_seal(raw,plan,a,seal,digest)
            a.write_text('{}');path.unlink()
            with self.assertRaises(ValueError):engine.verify_seal(raw,plan,a,seal,digest)
            path.write_text('one');seal.write_text('{}')
            with self.assertRaisesRegex(ValueError,'untrusted'):engine.verify_seal(raw,plan,a,seal,digest)
    def test_fail_closed_decision(self):
        one={'arithmetic':'PASS','net_equity':'-1','closed_metrics':{'profit_factor':'.5'},'early_funding':1,'outside_funding':0,'stop_errors':0,'early_stop':1,'reserve_excess_m5':0,'reserve_transitions':0,'margin_excess_m5':0,'bad_context':0}
        e={k:[] for k in ('archive_funding_errors','duplicate_funding','fill_transition_arithmetic_errors','observed_fill_reserve_excess','daily_latch_m5_errors','late_arms_after_streak_latch','overlap_filled_campaigns','nonpositive_equity')}
        d=engine.decision({'status':'PASS'},{'symbols':[{'prefix_checks':[{'signals_equal':True,'max_indicator_difference':0}],'future_context':[]}]},{'results':{'U':one},'repeat_exact':True},{'U':e});self.assertEqual(d['decision'],'NO_GO');self.assertEqual(d['roles']['Trading Risk Auditor']['funding_chronology'],'FAIL');self.assertEqual(d['roles']['Economic Evaluator']['diagnostic_economics'],'FAIL');self.assertEqual(d['roles']['Android Parity Tester']['actual_junit'],'BLOCKED')
if __name__=='__main__':unittest.main()
