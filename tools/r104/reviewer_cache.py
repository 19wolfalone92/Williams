"""Research-only validation cache for immutable, equal closed WaveBar windows.
No cached trading decision. Negative results are never cached. Every request
still executes Kotlin and the Python decision logic with the current mark,
position and time. Comparison includes every WaveBar, not just timestamps.
"""
from collections import OrderedDict
import williams_exit_policy as policy

class ClosedWindowCache:
 def __init__(self,maxsize=64):
  self.original=policy._verified_closed_review_bars;self.entries=OrderedDict();self.maxsize=maxsize;self.hits=0;self.misses=0
 def __call__(self,bars,duration,asof):
  if not bars:return self.original(bars,duration,asof)
  key=(duration,asof//duration,bars[0],bars[-1],len(bars));stored=self.entries.get(key)
  if stored is not None and tuple(bars)==stored[0]:
   self.hits+=1;self.entries.move_to_end(key);return list(stored[1])
  self.misses+=1;result=self.original(bars,duration,asof)
  # A valid grid plus successful freshness check means the same integer time
  # bucket has the identical set of causally closed bars. Do not retain input
  # with non-grid or future rows (even if original filtered them out).
  if result is not None and len(result)==len(bars):
   self.entries[key]=(tuple(bars),tuple(result));self.entries.move_to_end(key)
   while len(self.entries)>self.maxsize:self.entries.popitem(last=False)
  return result
 def install(self):policy._verified_closed_review_bars=self
 def uninstall(self):policy._verified_closed_review_bars=self.original
