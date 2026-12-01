"""공식 Cubism Core 로 moc3 일관성을 검사한다. live2d-py 의 _live2d.so 안에 Core 가 들어 있다."""
import ctypes, sys, os
SO="/usr/local/lib/python3.11/site-packages/live2d/_live2d.so"
_lib=None
def lib():
    global _lib
    if _lib is None:
        _lib=ctypes.CDLL(SO)
        _lib.csmHasMocConsistency.argtypes=[ctypes.c_void_p, ctypes.c_uint]; _lib.csmHasMocConsistency.restype=ctypes.c_int
        _lib.csmGetMocVersion.argtypes=[ctypes.c_void_p, ctypes.c_uint]; _lib.csmGetMocVersion.restype=ctypes.c_uint
    return _lib
def check(data: bytes):
    """반환: (일관성 통과 여부, moc 버전). Core 는 64바이트 정렬된 메모리를 요구한다."""
    n=len(data); buf=ctypes.create_string_buffer(n+64)
    addr=ctypes.addressof(buf); off=(-addr)%64; p=addr+off
    ctypes.memmove(p,data,n)
    L=lib()
    return bool(L.csmHasMocConsistency(p,n)), int(L.csmGetMocVersion(p,n))
if __name__=="__main__":
    d=open(sys.argv[1],"rb").read(); print(check(d))
