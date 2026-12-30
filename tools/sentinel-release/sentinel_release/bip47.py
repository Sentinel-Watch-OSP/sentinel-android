"""BIP47 payment codes (version 1) and their notification addresses."""

import hashlib
import hmac

from . import base58, secp256k1

PAYMENT_CODE_PREFIX = 0x47
MAINNET_P2PKH = 0x00
TESTNET_P2PKH = 0x6F


def hash160(data):
    return hashlib.new("ripemd160", hashlib.sha256(data).digest()).digest()


def p2pkh_address(pubkey_sec, version=MAINNET_P2PKH):
    return base58.encode_check(bytes([version]) + hash160(pubkey_sec))


def parse_payment_code(code):
    """Return (pubkey_sec, chain_code) for a version 1 payment code."""
    try:
        raw = base58.decode_check(code)
    except ValueError as exc:
        raise ValueError("payment code: %s" % exc)
    if len(raw) != 81 or raw[0] != PAYMENT_CODE_PREFIX:
        raise ValueError("payment code: wrong length or prefix")
    payload = raw[1:]
    if payload[0] != 0x01:
        raise ValueError("payment code: only version 1 is supported")
    pubkey = payload[2:35]
    chain_code = payload[35:67]
    secp256k1.deserialize(pubkey)  # raises if not a valid point
    return pubkey, chain_code


def ckd_pub(pubkey_sec, chain_code, index):
    """BIP32 public child derivation (non-hardened)."""
    if index >= 0x80000000:
        raise ValueError("hardened derivation needs a private key")
    digest = hmac.new(chain_code, pubkey_sec + index.to_bytes(4, "big"), hashlib.sha512).digest()
    il = int.from_bytes(digest[:32], "big")
    if il >= secp256k1.N:
        raise ValueError("invalid child")
    child = secp256k1.point_add(secp256k1.point_mul(il), secp256k1.deserialize(pubkey_sec))
    if child is None:
        raise ValueError("invalid child")
    return secp256k1.serialize(child), digest[32:]


def notification_pubkey(code):
    pubkey, chain_code = parse_payment_code(code)
    return ckd_pub(pubkey, chain_code, 0)[0]


def notification_address(code, version=MAINNET_P2PKH):
    """The code's notification address: child 0 of its key, as P2PKH."""
    return p2pkh_address(notification_pubkey(code), version)


# Private derivation, used only to build throwaway test signers.

def master_from_seed(seed):
    digest = hmac.new(b"Bitcoin seed", seed, hashlib.sha512).digest()
    return int.from_bytes(digest[:32], "big"), digest[32:]


def ckd_priv(secret, chain_code, index):
    if index >= 0x80000000:
        data = b"\x00" + secret.to_bytes(32, "big")
    else:
        data = secp256k1.serialize(secp256k1.point_mul(secret))
    digest = hmac.new(chain_code, data + index.to_bytes(4, "big"), hashlib.sha512).digest()
    child = (int.from_bytes(digest[:32], "big") + secret) % secp256k1.N
    return child, digest[32:]


def account_from_seed(seed, account=0):
    """m/47'/0'/account' as (secret, chain_code)."""
    secret, chain = master_from_seed(seed)
    for index in (47 | 0x80000000, 0x80000000, account | 0x80000000):
        secret, chain = ckd_priv(secret, chain, index)
    return secret, chain


def payment_code_from_seed(seed, account=0):
    secret, chain = account_from_seed(seed, account)
    pub = secp256k1.serialize(secp256k1.point_mul(secret))
    payload = bytes([0x01, 0x00]) + pub + chain + b"\x00" * 13
    return base58.encode_check(bytes([PAYMENT_CODE_PREFIX]) + payload)


def child_secret_from_seed(seed, index, account=0):
    secret, chain = account_from_seed(seed, account)
    return ckd_priv(secret, chain, index)[0]
