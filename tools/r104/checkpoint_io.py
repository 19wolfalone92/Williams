"""Bounded-memory research-only restore of the original R103 checkpoint schema.
Never unpickle untrusted data. All archived bytes and semantic contract checked
before unpickling; original SHA256 transcript is continued without replacement.
"""
import hashlib,json,os,pickle,tempfile,zipfile
from pathlib import Path
from tools.r103.checkpoint import Journal,IMMUTABLE


def _copy_hash(source,dest):
 h=hashlib.sha256()
 while (b:=source.read(1<<20)):
  dest.write(b);h.update(b)
 return h


def restore_stream(sim,path,expected_sha,input_contract,journal_path):
 if sim._run_started:raise RuntimeError('restore into fresh simulator')
 path=Path(path);journal_path=Path(journal_path)
 with path.open('rb') as f:
  if hashlib.file_digest(f,'sha256').hexdigest()!=expected_sha:raise ValueError('checkpoint SHA mismatch')
 # Temporary files on the same filesystem; no full payload in RAM. CRC is
 # enforced by reading each member to EOF, and metadata/schema checked first.
 state_path=None;prior_path=None
 try:
  with zipfile.ZipFile(path) as z:
   if len(z.namelist())!=3 or set(z.namelist())!={'metadata.json','state.pkl','digest.bin'}:raise ValueError('checkpoint members mismatch')
   meta=json.loads(z.read('metadata.json'))
   if meta['schema']!=1 or meta['input_contract']!=input_contract:raise ValueError('checkpoint contract mismatch')
   with tempfile.NamedTemporaryFile(dir=journal_path.parent,delete=False) as out:
    state_path=Path(out.name)
    with z.open('state.pkl') as source:sh=_copy_hash(source,out)
   with tempfile.NamedTemporaryFile(dir=journal_path.parent,delete=False) as out:
    prior_path=Path(out.name)
    with z.open('digest.bin') as source:dh=_copy_hash(source,out)
    out.flush();os.fsync(out.fileno())
   if sh.hexdigest()!=meta['state_sha256'] or dh.hexdigest()!=meta['digest']:raise ValueError('checkpoint contract mismatch')
  with state_path.open('rb') as f:state=pickle.load(f)
  if (set(state)&IMMUTABLE or not state.get('_run_started') or state.get('_advance_failed') or state.get('_finished') or state.get('_cursor')!=meta['cursor'] or state.get('_terminal_index')!=meta['terminal'] or not 0<=meta['cursor']<=meta['terminal']<=len(sim.timeline)):
   raise ValueError('checkpoint state mismatch')
  for k in ('symbols','initial_capital','fee_rate','slippage_rate','trail_bars','collect','intrabar_policy','opposite_policy','funding_boundary_policy','_funding_schedule'):
   if state[k]!=getattr(sim,k):raise ValueError('checkpoint configuration mismatch: '+k)
  os.replace(prior_path,journal_path);prior_path=None
  journal=Journal.__new__(Journal);journal.path=journal_path;journal.hash=dh;journal.file=journal_path.open('ab')
  sim.__dict__.update(state);sim.digest=journal
  return meta
 finally:
  if state_path:state_path.unlink(missing_ok=True)
  if prior_path:prior_path.unlink(missing_ok=True)
