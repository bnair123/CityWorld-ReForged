"""Minimal MessagePack reader (decode only), enough for MTR 4 save files. Standard library only."""
import struct
def unpack(b):
    v,i=_u(b,0); return v
def _u(b,i):
    t=b[i]; i+=1
    if t<=0x7f: return t,i
    if t>=0xe0: return t-256,i
    if 0x80<=t<=0x8f: return _map(b,i,t&15)
    if 0x90<=t<=0x9f: return _arr(b,i,t&15)
    if 0xa0<=t<=0xbf: n=t&31; return b[i:i+n].decode('utf8','replace'),i+n
    if t==0xc0: return None,i
    if t==0xc2: return False,i
    if t==0xc3: return True,i
    if t in (0xc4,0xc5,0xc6):
        w={0xc4:1,0xc5:2,0xc6:4}[t]; n=int.from_bytes(b[i:i+w],'big'); i+=w; return b[i:i+n],i+n
    if t==0xca: return struct.unpack('>f',b[i:i+4])[0],i+4
    if t==0xcb: return struct.unpack('>d',b[i:i+8])[0],i+8
    if t==0xcc: return b[i],i+1
    if t==0xcd: return struct.unpack('>H',b[i:i+2])[0],i+2
    if t==0xce: return struct.unpack('>I',b[i:i+4])[0],i+4
    if t==0xcf: return struct.unpack('>Q',b[i:i+8])[0],i+8
    if t==0xd0: return struct.unpack('>b',b[i:i+1])[0],i+1
    if t==0xd1: return struct.unpack('>h',b[i:i+2])[0],i+2
    if t==0xd2: return struct.unpack('>i',b[i:i+4])[0],i+4
    if t==0xd3: return struct.unpack('>q',b[i:i+8])[0],i+8
    if t==0xd9: n=b[i]; i+=1; return b[i:i+n].decode('utf8','replace'),i+n
    if t==0xda: n=struct.unpack('>H',b[i:i+2])[0]; i+=2; return b[i:i+n].decode('utf8','replace'),i+n
    if t==0xdb: n=struct.unpack('>I',b[i:i+4])[0]; i+=4; return b[i:i+n].decode('utf8','replace'),i+n
    if t==0xdc: n=struct.unpack('>H',b[i:i+2])[0]; return _arr(b,i+2,n)
    if t==0xdd: n=struct.unpack('>I',b[i:i+4])[0]; return _arr(b,i+4,n)
    if t==0xde: n=struct.unpack('>H',b[i:i+2])[0]; return _map(b,i+2,n)
    if t==0xdf: n=struct.unpack('>I',b[i:i+4])[0]; return _map(b,i+4,n)
    raise ValueError(hex(t))
def _arr(b,i,n):
    out=[]
    for _ in range(n):
        v,i=_u(b,i); out.append(v)
    return out,i
def _map(b,i,n):
    out={}
    for _ in range(n):
        k,i=_u(b,i); v,i=_u(b,i); out[k]=v
    return out,i
