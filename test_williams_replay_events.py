import csv
import random
import subprocess
import sys
from concurrent.futures import ThreadPoolExecutor
import sqlite3
import tempfile
import unittest
from pathlib import Path
from williams_replay_events import ReplayEvent, ReplayEventJournal


def make_case(first_formation, first_trigger, long_wm="WM1", short_wm="WM2"):
    events=[]
    def add(cid,kind,side="",family=""):
        n=len(events)+1
        events.append(ReplayEvent(f"e{n}",n,cid,kind,side,family))
    for side in (first_formation, "SHORT" if first_formation=="LONG" else "LONG"):
        add(side,"FORMED",side,long_wm if side=="LONG" else short_wm)
        for kind in ("CONFIRMED","ADMITTED","ARMED"): add(side,kind)
    add(first_trigger,"TRIGGER_CONFIRMED")
    add("SHORT" if first_trigger=="LONG" else "LONG","TRIGGER_CONFIRMED")
    return events


class ReplayEventsTest(unittest.TestCase):
    def setUp(self):
        self.tmp=tempfile.TemporaryDirectory()
        self.path=Path(self.tmp.name)/"replay.sqlite"
        self.conn=sqlite3.connect(self.path)
        self.journal=ReplayEventJournal(self.conn)
    def tearDown(self):
        self.conn.close(); self.tmp.cleanup()
    def test_original_36(self):
        with Path(__file__).with_name("first-trigger-36-synthetic-cases.csv").open() as f:
            rows=list(csv.DictReader(f))
        self.assertEqual(len(rows),36)
        for i,row in enumerate(rows):
            events=make_case(row['formation_first'],row['trigger_first'],row['long_wm'],row['short_wm'])
            random.Random(i).shuffle(events)
            stream=str(i)
            self.assertEqual(self.journal.append(stream,events),10)
            self.assertEqual(self.journal.append(stream,events),0)
            result=self.journal.evaluate(stream,complete_through=10)
            self.assertEqual(result['status'],'KNOWN')
            self.assertEqual(result['first_direction'],row['reference'])
            self.assertIsNone(result['owner'])
    def test_gap_tie_unknown_watermark_and_local_touch(self):
        events=make_case('LONG','SHORT')
        self.journal.append('gap',events[:8]+events[9:])
        self.assertEqual(self.journal.evaluate('gap',complete_through=10)['status'],'AMBIGUOUS')
        self.assertEqual(self.journal.evaluate('gap',complete_through=None)['status'],'AMBIGUOUS')
        self.journal.append('tie',events+[ReplayEvent('tie',9,'LONG','LOCAL_TOUCH')])
        self.assertEqual(self.journal.evaluate('tie',complete_through=10)['status'],'AMBIGUOUS')
        self.journal.append('unknown',events+[ReplayEvent('unknown',None,'LONG','LOCAL_TOUCH')])
        self.assertEqual(self.journal.evaluate('unknown',complete_through=10)['status'],'AMBIGUOUS')
        self.journal.append('touch',events[:8]+[ReplayEvent('touch',9,'LONG','LOCAL_TOUCH')])
        r=self.journal.evaluate('touch',complete_through=9)
        self.assertIsNone(r['first_trigger']); self.assertIsNone(r['owner'])
    def test_partial_fill_cancel_remainder_restart(self):
        events=make_case('LONG','SHORT')+[ReplayEvent('partial',11,'SHORT','FILL_PARTIAL'),ReplayEvent('cancel',12,'SHORT','CANCEL_CONFIRMED')]
        self.journal.append('x',events)
        self.conn.close(); self.conn=sqlite3.connect(self.path); self.journal=ReplayEventJournal(self.conn)
        r=self.journal.evaluate('x',complete_through=12)
        self.assertEqual(r['first_trigger'],'SHORT'); self.assertEqual(r['owner'],'SHORT')
        self.assertEqual(r['registry']['SHORT']['fill'],'PARTIAL')
        self.assertEqual(r['registry']['SHORT']['state'],'CANCEL_CONFIRMED')
    def test_multiple_fill_owners_are_explicit_conflict(self):
        events=make_case('SHORT','LONG')+[ReplayEvent('a',11,'LONG','FILL_PARTIAL'),ReplayEvent('b',12,'SHORT','FILL_FULL')]
        self.journal.append('x',events)
        r=self.journal.evaluate('x',complete_through=12)
        self.assertEqual(r['status'],'CONFLICT'); self.assertEqual(r['conflicting_candidate'],'SHORT')
    def test_fill_requires_confirmed_trigger(self):
        events=make_case('SHORT','LONG')[:8]+[ReplayEvent('fill',9,'LONG','FILL_FULL')]
        self.journal.append('x',events)
        self.assertEqual(self.journal.evaluate('x',complete_through=9)['status'],'INVALID_SEQUENCE')
    def test_atomic_batch_conflict_rolls_back(self):
        events=make_case('SHORT','LONG')
        self.journal.append('x',events[:1])
        with self.assertRaises(ValueError):
            self.journal.append('x',[events[1],ReplayEvent('e1',1,'LONG','FORMED','LONG','WM3')])
        self.assertEqual(self.conn.execute('SELECT count(*) FROM replay_causal_events').fetchone()[0],1)
    def test_15_streams_and_second_connection(self):
        second=sqlite3.connect(self.path)
        try:
            other=ReplayEventJournal(second)
            for i in range(15):
                events=make_case('LONG','SHORT' if i%2 else 'LONG')
                self.assertEqual(self.journal.append(str(i),events[::2]),5)
                self.assertEqual(other.append(str(i),events[1::2]),5)
                self.assertEqual(other.append(str(i),events),0)
                self.assertEqual(self.journal.evaluate(str(i),complete_through=10)['first_direction'],'SHORT' if i%2 else 'LONG')
        finally: second.close()
    def test_corruption_and_prefix_causality(self):
        events=make_case('SHORT','LONG')
        self.journal.append('x',events)
        self.assertIsNone(self.journal.evaluate('x',complete_through=8)['first_trigger'])
        self.assertEqual(self.journal.evaluate('x',complete_through=9)['first_trigger'],'LONG')
        self.conn.execute("UPDATE replay_causal_events SET payload='tampered' WHERE event_id='e10'"); self.conn.commit()
        self.assertEqual(self.journal.evaluate('x',complete_through=9)['first_trigger'],'LONG')
        self.conn.execute("UPDATE replay_causal_events SET payload='tampered' WHERE event_id='e1'"); self.conn.commit()
        self.assertEqual(self.journal.evaluate('x',complete_through=10)['status'],'CORRUPT')
    def test_concurrent_duplicate_writers(self):
        events=make_case('LONG','SHORT')
        def writer(_):
            c=sqlite3.connect(self.path,timeout=10)
            try: return ReplayEventJournal(c).append('race',events)
            finally: c.close()
        with ThreadPoolExecutor(max_workers=8) as pool:
            counts=list(pool.map(writer,range(16)))
        self.assertEqual(sum(counts),10)
        self.assertEqual(counts.count(10),1)
        self.assertEqual(self.journal.evaluate('race',complete_through=10)['first_trigger'],'SHORT')
    def test_process_crash_before_commit(self):
        program="""import os,sqlite3,sys
from williams_replay_events import ReplayEvent,ReplayEventJournal
class Connection(sqlite3.Connection):
    armed=False
    def commit(self):
        if self.armed: os._exit(73)
        return super().commit()
c=sqlite3.connect(sys.argv[1],factory=Connection)
j=ReplayEventJournal(c); c.armed=True
j.append('crash',[ReplayEvent('e1',1,'LONG','FORMED','LONG','WM1')])
"""
        r=subprocess.run([sys.executable,'-c',program,str(self.path)],cwd=Path(__file__).parent)
        self.assertEqual(r.returncode,73)
        self.assertEqual(self.conn.execute("SELECT count(*) FROM replay_causal_events WHERE stream='crash'").fetchone()[0],0)
        self.assertEqual(self.journal.append('crash',[ReplayEvent('e1',1,'LONG','FORMED','LONG','WM1')]),1)
    def test_invalidated_candidate_cannot_trigger(self):
        events=make_case('LONG','SHORT')[:8]+[ReplayEvent('cancel',9,'SHORT','INVALIDATED'),ReplayEvent('trig',10,'SHORT','TRIGGER_CONFIRMED')]
        self.journal.append('x',events)
        self.assertEqual(self.journal.evaluate('x',complete_through=10)['status'],'INVALID_SEQUENCE')

if __name__=='__main__': unittest.main()
