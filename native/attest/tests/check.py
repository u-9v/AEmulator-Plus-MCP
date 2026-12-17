import sys
from cryptography import x509
def tlv(b, i):
    start, tag = i, b[i] & 0x1f; i += 1
    if tag == 0x1f:
        tag = 0
        while True:
            c = b[i]; i += 1; tag = tag << 7 | c & 0x7f
            if not c & 0x80: break
    n = b[i]; i += 1
    if n & 0x80:
        k = n & 0x7f; n = int.from_bytes(b[i:i+k], 'big'); i += k
    return tag, b[i:i+n], i + n
def seq(b):
    i, out = 0, []
    while i < len(b):
        t, v, i = tlv(b, i); out.append((t, v))
    return out
c = x509.load_der_x509_certificate(open(sys.argv[1], 'rb').read())
ext = c.extensions.get_extension_for_oid(x509.ObjectIdentifier('1.3.6.1.4.1.11129.2.1.17')).value.value
f = seq(tlv(ext, 0)[1]); sw, tee = seq(f[6][1]), seq(f[7][1])
assert [t for t, _ in sw] == [701]
if sys.argv[2] == 'stock':
    assert [t for t, _ in tee] == [702, 705]
else:
    assert [t for t, _ in tee] == [702, 704, 705], tee
    key, locked, state, h = seq(tlv(dict(tee)[704], 0)[1])
    l, s = sys.argv[2].split(':')
    assert key[1] == b'\xab'*32 and h[1] == b'\xcd'*32 and locked[1] == (b'\xff' if l == '1' else b'\0') and state[1] == bytes([int(s)])
print('ok', sys.argv[2])
