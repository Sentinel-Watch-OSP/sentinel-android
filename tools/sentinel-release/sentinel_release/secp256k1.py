"""Minimal pure-Python secp256k1: public key recovery for Bitcoin signed
messages, and RFC 6979 signing used only to generate throwaway test vectors.

This is not constant time. Verification only handles public data. Signing
exists for test vectors made from throwaway seeds and must never be used
with a real key.
"""

import hashlib
import hmac

P = 2**256 - 2**32 - 977
N = 0xFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEBAAEDCE6AF48A03BBFD25E8CD0364141
G = (
    0x79BE667EF9DCBBAC55A06295CE870B07029BFCDB2DCE28D959F2815B16F81798,
    0x483ADA7726A3C4655DA4FBFC0E1108A8FD17B448A68554199C47D08FFB10D4B8,
)


def _add(a, b):
    if a is None:
        return b
    if b is None:
        return a
    if a[0] == b[0]:
        if (a[1] + b[1]) % P == 0:
            return None
        lam = 3 * a[0] * a[0] * pow(2 * a[1], -1, P) % P
    else:
        lam = (b[1] - a[1]) * pow(b[0] - a[0], -1, P) % P
    x = (lam * lam - a[0] - b[0]) % P
    return (x, (lam * (a[0] - x) - a[1]) % P)


def point_mul(k, point=G):
    result = None
    addend = point
    k %= N
    while k:
        if k & 1:
            result = _add(result, addend)
        addend = _add(addend, addend)
        k >>= 1
    return result


def point_add(a, b):
    return _add(a, b)


def is_on_curve(pt):
    return pt is not None and (pt[1] * pt[1] - pt[0] ** 3 - 7) % P == 0


def serialize(pt):
    return (b"\x02" if pt[1] % 2 == 0 else b"\x03") + pt[0].to_bytes(32, "big")


def deserialize(sec):
    if len(sec) != 33 or sec[0] not in (2, 3):
        raise ValueError("expected a 33-byte compressed public key")
    x = int.from_bytes(sec[1:], "big")
    if x >= P:
        raise ValueError("public key x out of range")
    y = pow((x ** 3 + 7) % P, (P + 1) // 4, P)
    if (y * y - x ** 3 - 7) % P:
        raise ValueError("public key not on curve")
    if y % 2 != sec[0] - 2:
        y = P - y
    return (x, y)


def recover(msg_hash, recid, r, s):
    """Return the public key point for (r, s) with recovery id 0-3, or None."""
    if not (1 <= r < N and 1 <= s < N) or not 0 <= recid <= 3:
        return None
    x = r + (recid // 2) * N
    if x >= P:
        return None
    alpha = (x ** 3 + 7) % P
    y = pow(alpha, (P + 1) // 4, P)
    if y * y % P != alpha:
        return None
    if y % 2 != recid % 2:
        y = P - y
    big_r = (x, y)
    e = int.from_bytes(msg_hash, "big") % N
    r_inv = pow(r, -1, N)
    q = _add(point_mul(s * r_inv % N, big_r), point_mul((-e * r_inv) % N, G))
    return q


def _rfc6979_k(secret, msg_hash):
    x = secret.to_bytes(32, "big")
    h1 = (int.from_bytes(msg_hash, "big") % N).to_bytes(32, "big")
    v = b"\x01" * 32
    k = b"\x00" * 32
    k = hmac.new(k, v + b"\x00" + x + h1, hashlib.sha256).digest()
    v = hmac.new(k, v, hashlib.sha256).digest()
    k = hmac.new(k, v + b"\x01" + x + h1, hashlib.sha256).digest()
    v = hmac.new(k, v, hashlib.sha256).digest()
    while True:
        v = hmac.new(k, v, hashlib.sha256).digest()
        cand = int.from_bytes(v, "big")
        if 1 <= cand < N:
            return cand
        k = hmac.new(k, v + b"\x00", hashlib.sha256).digest()
        v = hmac.new(k, v, hashlib.sha256).digest()


def sign_recoverable(secret, msg_hash):
    """Deterministic low-s signature. Returns (recid, r, s). Test vectors only."""
    k = _rfc6979_k(secret, msg_hash)
    big_r = point_mul(k)
    r = big_r[0] % N
    e = int.from_bytes(msg_hash, "big") % N
    s = pow(k, -1, N) * (e + r * secret) % N
    recid = (big_r[1] & 1) | (2 if big_r[0] >= N else 0)
    if s > N // 2:
        s = N - s
        recid ^= 1
    return recid, r, s
