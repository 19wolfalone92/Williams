from dataclasses import replace
from williams_wave_hierarchy import WaveBar
from tools.r104.reviewer_cache import ClosedWindowCache
H=3600000

def test_exact_window_and_time_bucket():
 c=ClosedWindowCache();bars=[WaveBar(i*H,100.,102.,99.,101.,1.) for i in range(1,501)];t=501*H
 for dt in (0,300000,3300000):assert c(bars,H,t+dt)==c.original(bars,H,t+dt)
 assert c.hits==2
 assert c(bars,H,t+H) is None
 changed=bars[:];changed[40]=replace(changed[40],h=98.)
 assert c(changed,H,t) is None
 assert c(bars,H,t)==bars

def test_future_and_invalid_grid():
 c=ClosedWindowCache();bars=[WaveBar(i*H,100.,102.,99.,101.,1.) for i in range(1,501)];t=500*H
 assert c(bars,H,t)==c.original(bars,H,t)
 assert c.hits==0
 shifted=bars[:];shifted[50]=replace(shifted[50],t=shifted[50].t+1)
 assert c(shifted,H,501*H) is None

def test_interleaved_different_instruments_do_not_evict_equal_time_windows():
 c=ClosedWindowCache();a=[WaveBar(i*H,100.,102.,99.,101.,1.) for i in range(1,501)];b=[WaveBar(i*H,200.,202.,199.,201.,2.) for i in range(1,501)];t=501*H
 for _ in range(10):
  assert c(a,H,t)==a
  assert c(b,H,t)==b
 assert (c.hits,c.misses)==(18,2)
 # Same endpoints, changed middle candle: never reuse stale verification.
 bad=a.copy();bad[200]=WaveBar(a[200].t,100.,98.,99.,101.,1.)
 assert c(bad,H,t) is None
