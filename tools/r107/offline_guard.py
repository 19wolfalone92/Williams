import socket,ipaddress,os
from pathlib import Path
import pytest
# Guard external socket calls; mock transports and loopback remain available.
old_connect=socket.socket.connect;old_ex=socket.socket.connect_ex;old_getaddr=socket.getaddrinfo;old_sendto=socket.socket.sendto

def allowed(address):
 if not isinstance(address,tuple):return True # UNIX socket
 h=address[0]
 if h=='localhost':return True
 try:return ipaddress.ip_address(h).is_loopback
 except ValueError:return False

def connect(s,address):
 if not allowed(address):raise OSError('R105_OFFLINE_NETWORK_BLOCKED')
 return old_connect(s,address)
def connect_ex(s,address):
 if not allowed(address):return 13
 return old_ex(s,address)
def resolve(host,*a,**k):
 if host is not None and not allowed((host,0)):raise socket.gaierror('R105_OFFLINE_NETWORK_BLOCKED')
 return old_getaddr(host,*a,**k)
def sendto(s,data,*args):
 if not allowed(args[-1]):raise OSError('R105_OFFLINE_NETWORK_BLOCKED')
 return old_sendto(s,data,*args)
socket.socket.connect=connect;socket.socket.connect_ex=connect_ex;socket.getaddrinfo=resolve;socket.socket.sendto=sendto
for k in list(os.environ):
 if 'BINANCE' in k and any(x in k for x in ('KEY','SECRET','TOKEN','PASSWORD')):os.environ.pop(k,None)
if __name__ == '__main__':
 import sys
 files=Path(sys.argv[1]).read_text().splitlines()
 raise SystemExit(pytest.main(['-q','--junitxml='+sys.argv[2],*files]))
