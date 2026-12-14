"""Actual simulator, funding boundary and durable resume regression."""
import hashlib
import pytest
from test_r101_exact_funding import simulator, START, M5_MS
from tools.r103.checkpoint import attach_journal, save
from tools.r104.checkpoint_io import restore_stream as restore

@pytest.mark.parametrize('policy',['BEFORE_OPEN_ACTIONS','AFTER_OPEN_ACTIONS','BEFORE_PREVIOUS_BAR_END'])
@pytest.mark.parametrize('side',['BUY','SELL'])
@pytest.mark.parametrize('cut',[1,2])
def test_exact_resume(tmp_path,policy,side,cut):
    rows=[(START+M5_MS-1,.001),(START+M5_MS,.002),(START+M5_MS+1,.003),(START+2*M5_MS,.004)]
    def make():return simulator(rows,policy=policy,side=side,signal=True)
    continuous=make().run();a=make();attach_journal(a,tmp_path/'a.log');a.advance(cut,terminal_index=3)
    assert a._cursor==cut and not a.closed and a.active
    p=tmp_path/'checkpoint.zip';digest=save(a,p,'fixture-contract');a.digest.close()
    b=make();restore(b,p,digest,'fixture-contract',tmp_path/'b.log');b.advance(3);result=b.finish();b.digest.close()
    assert result==continuous


def test_fail_closed_checkpoint(tmp_path):
    a=simulator(signal=True);attach_journal(a,tmp_path/'a.log');a.advance(1,terminal_index=3)
    p=tmp_path/'checkpoint.zip';digest=save(a,p,'fixture-contract');a.digest.close()
    for wrong_sha,wrong_contract in [('0'*64,'fixture-contract'),(digest,'different')]:
        with pytest.raises(ValueError):restore(simulator(signal=True),p,wrong_sha,wrong_contract,tmp_path/'b.log')
    a=simulator(signal=True);a.advance(1,terminal_index=3)
    with pytest.raises(RuntimeError):a.finish()
    with pytest.raises(ValueError):a.advance(0)
    with pytest.raises(ValueError):a.advance(4)
    with pytest.raises(ValueError):a.advance(2,terminal_index=2)

def test_state_tamper_fails_before_restore(tmp_path):
 import zipfile
 a=simulator(signal=True);attach_journal(a,tmp_path/'a.log');a.advance(1,terminal_index=3)
 p=tmp_path/'checkpoint.zip';save(a,p,'fixture-contract');a.digest.close()
 bad=tmp_path/'bad.zip'
 with zipfile.ZipFile(p) as src,zipfile.ZipFile(bad,'w') as dest:
  for n in src.namelist():dest.writestr(n,src.read(n)+(b'x' if n=='state.pkl' else b''))
 b=simulator(signal=True);target=tmp_path/'b.log';target.write_bytes(b'prior')
 with pytest.raises(ValueError):restore(b,bad,hashlib.sha256(bad.read_bytes()).hexdigest(),'fixture-contract',target)
 assert not b._run_started and target.read_bytes()==b'prior'
