"""Local research checkpoint, not a live execution or authorization boundary.

Only restore trusted locally generated checkpoints with independently recorded
SHA-256 and exact input contract. Pickle is unsafe for untrusted input. The
hash transcript preserves the ORIGINAL digest; no substitute chain hash.
"""
import hashlib,json,os,pickle,zipfile
from pathlib import Path

IMMUTABLE={'data','timeline','signals_by_index','funding_by_index','specs','stop_reviewer','digest'}

class Journal:
    def __init__(self,path,prior=b''):
        self.path=Path(path);self.hash=hashlib.sha256(prior)
        self.file=self.path.open('wb');self.file.write(prior)
    def update(self,chunk):
        self.file.write(chunk);self.hash.update(chunk)
    def hexdigest(self):return self.hash.hexdigest()
    def flush(self):self.file.flush();os.fsync(self.file.fileno())
    def close(self):self.file.close()

def attach_journal(sim,path):
    if sim._run_started:raise RuntimeError('attach before replay')
    sim.digest=Journal(path)

def save(sim,path,input_contract):
    if not sim._run_started or getattr(sim,'_advance_failed',False) or getattr(sim,'_finished',False):raise RuntimeError('not a clean replay boundary')
    path=Path(path);temp=path.with_suffix('.tmp');sim.digest.flush()
    state={k:v for k,v in vars(sim).items() if k not in IMMUTABLE}
    payload=pickle.dumps(state,protocol=5)
    meta={'schema':1,'input_contract':input_contract,'cursor':sim._cursor,'terminal':sim._terminal_index,'state_sha256':hashlib.sha256(payload).hexdigest(),'digest':sim.digest.hexdigest()}
    with zipfile.ZipFile(temp,'w',zipfile.ZIP_DEFLATED) as z:
        z.writestr('metadata.json',json.dumps(meta,sort_keys=True));z.writestr('state.pkl',payload);z.write(sim.digest.path,'digest.bin')
    with temp.open('rb') as f:os.fsync(f.fileno())
    os.replace(temp,path)
    fd=os.open(path.parent,os.O_DIRECTORY)
    try:os.fsync(fd)
    finally:os.close(fd)
    return hashlib.sha256(path.read_bytes()).hexdigest()

def restore(sim,path,expected_sha,input_contract,journal_path):
    if sim._run_started:raise RuntimeError('restore into fresh simulator')
    path=Path(path);raw=path.read_bytes()
    if hashlib.sha256(raw).hexdigest()!=expected_sha:raise ValueError('checkpoint SHA mismatch')
    with zipfile.ZipFile(path) as z:
        if z.testzip() is not None:raise ValueError('corrupt checkpoint')
        meta=json.loads(z.read('metadata.json'));payload=z.read('state.pkl');prior=z.read('digest.bin')
    if (meta['schema']!=1 or meta['input_contract']!=input_contract or hashlib.sha256(payload).hexdigest()!=meta['state_sha256'] or hashlib.sha256(prior).hexdigest()!=meta['digest']):raise ValueError('checkpoint contract mismatch')
    state=pickle.loads(payload) # trusted hash-pinned local evidence only
    if (set(state)&IMMUTABLE or not state.get('_run_started') or state.get('_advance_failed') or state.get('_finished') or state.get('_cursor')!=meta['cursor'] or state.get('_terminal_index')!=meta['terminal'] or not 0<=meta['cursor']<=meta['terminal']<=len(sim.timeline)):
        raise ValueError('checkpoint state mismatch')
    # Configuration is checked independently of the caller-provided identity.
    for k in ('symbols','initial_capital','fee_rate','slippage_rate','trail_bars','collect','intrabar_policy','opposite_policy','funding_boundary_policy','_funding_schedule'):
        if state[k]!=getattr(sim,k):raise ValueError('checkpoint configuration mismatch: '+k)
    sim.__dict__.update(state);sim.digest=Journal(journal_path,prior)
    return meta
