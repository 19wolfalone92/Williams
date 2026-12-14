"""Frozen-archive restoration is fail closed before original data access."""
import hashlib,pickle
import pytest
from tools.r104.restore_prepared import restore
from tools.r103 import corpus

def test_frozen_signal_archive_rejects_wrong_hash(tmp_path):
    p=tmp_path/'BTCUSDT.pkl';p.write_bytes(b'wrong bytes')
    with pytest.raises(ValueError,match='signal archive digest mismatch'):
        restore((tmp_path,'BTCUSDT',[],[],tmp_path,{'prepared_sha256':'0'*64},tmp_path,corpus.END))

def test_frozen_signal_archive_rejects_wrong_cutoff(tmp_path):
    p=tmp_path/'BTCUSDT.pkl';p.write_bytes(pickle.dumps({'signal_end':corpus.END-1,'signals':{}},protocol=5))
    with pytest.raises(ValueError,match='not full-cutoff'):
        restore((tmp_path,'BTCUSDT',[],[],tmp_path,{'prepared_sha256':hashlib.sha256(p.read_bytes()).hexdigest()},tmp_path,corpus.END))
