import struct
Z32 = [0] * 32
def pack_rec(isa, code, r_in, nz_in, mem_in, r_out, nz_out, mem_out, fp=None, relax=False):
    """fp = (d_in[32], fpscr_in, d_out[32], fpscr_out) or None"""
    assert len(code) <= 64, 'vector code too long (%d bytes): it would be silently truncated' % len(code)
    c = code.ljust(64, b'\x00')
    d_in, f_in, d_out, f_out = fp if fp else (Z32, 0, Z32, 0)
    return (struct.pack('<II64s', isa, len(code), c) + struct.pack('<16II', *(list(r_in) + [0]), nz_in) + mem_in +
            struct.pack('<16II', *(list(r_out) + [0]), nz_out) + mem_out +
            struct.pack('<II', (1 if fp else 0) | (2 if relax == 1 or relax is True else 0) | (4 if relax == 2 else 0), 0) + struct.pack('<32Q', *d_in) + struct.pack('<II', f_in, 0) +
            struct.pack('<32Q', *d_out) + struct.pack('<II', f_out, 0))
