#!/usr/bin/env python3
"""Re-issues the AOSP software attestation certificates (EC and RSA root + signing certificate) with the SAME DER
length, so that they can be swapped in place inside keymaster libraries. The signing certificates keep their public
keys (the libraries hold the private keys); both roots get new keys that are discarded after signing. "Software
Attestation" becomes "Hardware Attestation" in every name, and the EC intermediate that expired on 2026-01-08 is
valid until 2049.
usage: gen_certs.py <libpuresoftkeymasterdevice.so> <outdir>"""
import sys, pathlib
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization as s
from cryptography.hazmat.primitives.asymmetric import ec, rsa, padding

def tlv(b, i):
    n, h = b[i+1], 2
    if n & 0x80:
        c = n & 0x7f; n = int.from_bytes(b[i+2:i+2+c], 'big'); h = 2 + c
    return h, n

def enc(tag, body):
    n = len(body)
    l = bytes([n]) if n < 128 else bytes([0x80 | ((n.bit_length()+7)//8)]) + n.to_bytes((n.bit_length()+7)//8, 'big')
    return bytes([tag]) + l + body

def find(blob):
    """ec_root, ec_inter, rsa_root, rsa_inter (the RSA signing certificate)"""
    out, i = {}, 0
    while (i := blob.find(b'\x30\x82', i)) >= 0:
        der = blob[i:i+4+int.from_bytes(blob[i+2:i+4], 'big')]
        try:
            c = x509.load_der_x509_certificate(der)
            kind = 'ec' if isinstance(c.public_key(), ec.EllipticCurvePublicKey) else 'rsa'
            out[kind + ('_root' if c.subject == c.issuer else '_inter')] = der
        except Exception: pass
        i += 2
    return out

def key_bytes(k):
    if isinstance(k, ec.EllipticCurvePublicKey): return k.public_bytes(s.Encoding.X962, s.PublicFormat.UncompressedPoint)
    return k.public_numbers().n.to_bytes(k.key_size // 8, 'big')

def ski(k): return x509.SubjectKeyIdentifier.from_public_key(k).digest

def sign(key, data):
    if isinstance(key, ec.EllipticCurvePrivateKey): return key.sign(data, ec.ECDSA(hashes.SHA256()))
    return key.sign(data, padding.PKCS1v15(), hashes.SHA256())

def resign(der, key, swaps):
    h, _ = tlv(der, 0); th, tn = tlv(der, h); tbs = der[h:h+th+tn]
    ah, an = tlv(der, h+th+tn); alg = der[h+th+tn:h+th+tn+ah+an]
    c = x509.load_der_x509_certificate(der)
    # validity: keep notBefore, move notAfter out (UTCTime, same length)
    old = c.not_valid_after_utc.strftime('%y%m%d%H%M%SZ').encode()
    assert tbs.count(old) == 1; tbs = tbs.replace(old, b'491231235959Z')
    for a, b in swaps + [(b'Software Attestation', b'Hardware Attestation')]:
        assert len(a) == len(b); tbs = tbs.replace(a, b)
    for _ in range(10000):   # an ECDSA signature varies in length; a PKCS#1 one does not
        new = enc(0x30, tbs + alg + enc(0x03, b'\0' + sign(key, tbs)))
        if len(new) == len(der): return new
    raise SystemExit('no signature of the right length')

blob, out = pathlib.Path(sys.argv[1]).read_bytes(), pathlib.Path(sys.argv[2])
certs = find(blob); assert set(certs) == {'ec_root', 'ec_inter', 'rsa_root', 'rsa_inter'}, certs.keys()
for kind in ('ec', 'rsa'):
    oldk = x509.load_der_x509_certificate(certs[kind + '_root']).public_key()
    newk = ec.generate_private_key(oldk.curve) if kind == 'ec' else rsa.generate_private_key(65537, oldk.key_size)
    swaps = [(key_bytes(oldk), key_bytes(newk.public_key())), (ski(oldk), ski(newk.public_key()))]
    for name in (kind + '_root', kind + '_inter'):
        new = resign(certs[name], newk, swaps)
        (out / f'{name}.orig.der').write_bytes(certs[name]); (out / f'{name}.new.der').write_bytes(new)
    root, inter = (x509.load_der_x509_certificate((out / f'{kind}_{n}.new.der').read_bytes()) for n in ('root', 'inter'))
    for c in (root, inter):
        args = (ec.ECDSA(hashes.SHA256()),) if kind == 'ec' else (padding.PKCS1v15(), hashes.SHA256())
        root.public_key().verify(c.signature, c.tbs_certificate_bytes, *args)
        assert 'Software Attestation' not in c.subject.rfc4514_string() + c.issuer.rfc4514_string()
        print(c.subject.rfc4514_string()[:60], c.not_valid_after_utc.date(), len(c.public_bytes(s.Encoding.DER)))
    assert inter.public_key().public_numbers() == x509.load_der_x509_certificate(certs[kind + '_inter']).public_key().public_numbers()
