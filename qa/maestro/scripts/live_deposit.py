#!/usr/bin/env python3
"""Testnet4 live deposit from a throwaway WIF to a watched address.

Default is a dry run. Broadcast only when LIVE_DEPOSIT_ENABLED=1 and
--broadcast is passed. Testnet4 only. Change returns to the same source
address so the key can be reused within the per-run caps.

A ledger of sends (no secrets) records time, purpose, amount and txid of
every broadcast, plus dest/fee/status for evidence. The one-shot lock is
intentionally not used: the key's address may already have several
unspents and may be reused for a retry or another plan deposit.

Never prints or logs the WIF (env TESTNET4_LIVE_WIF or the file at
TESTNET4_LIVE_WIF_FILE). Caps: MAX_LIVE_SENDS (default 5) and
MAX_LIVE_SEND_SATS (default 2,000,000), both overridable by env.
"""
from __future__ import annotations

import argparse
import json
import os
import re
import sys
import urllib.error
import urllib.request
from datetime import datetime
from pathlib import Path
from zoneinfo import ZoneInfo

SGT = ZoneInfo("Asia/Singapore")
API_DEFAULT = "https://mempool.space/testnet4/api"
DEFAULT_LEDGER = Path(
    os.environ.get("LIVE_DEPOSIT_LEDGER")
    or str(Path(os.environ.get("SENTINEL_QA_HOME", str(Path.home() / ".sentinel-qa"))) / "live-deposit-ledger.jsonl")
)
DEFAULT_AMOUNT = 1_000_000
DEFAULT_PURPOSE = "SENDMAX-ARRIVING"
DEFAULT_MAX_SENDS = 5
DEFAULT_MAX_SATS = 2_000_000
FEE_RATE_DEFAULT = 2.0
FEE_CAP_SATS = 50_000
P2WPKH_IN_VB = 68.0
P2WPKH_OUT_VB = 31.0
OVERHEAD_VB = 10.5
DUST_P2WPKH = 294
# Testnet compressed WIF typically starts with 'c'; uncompressed with '9'.
_WIF_RE = re.compile(r"\b[5KL9c][1-9A-HJ-NP-Za-km-z]{50,52}\b")
LEDGER_FIELDS = (
    "time",
    "purpose",
    "amount_sats",
    "txid",
    "dest",
    "fee_sats",
    "status",
    "dry_run",
    "source",
    "change_sats",
)


def _redact(text: str, extra: str | None = None) -> str:
    out = _WIF_RE.sub("[WIF-REDACTED]", text)
    if extra:
        if extra in out:
            out = out.replace(extra, "[WIF-REDACTED]")
        # also hide short fragments if a traceback sliced the key
        if len(extra) >= 12:
            out = out.replace(extra[:12], "[WIF-REDACTED]")
            out = out.replace(extra[-12:], "[WIF-REDACTED]")
    return out


def log(msg: str, secret: str | None = None) -> None:
    sys.stdout.write(_redact(str(msg), secret) + "\n")
    sys.stdout.flush()


def die(msg: str, code: int = 2, secret: str | None = None) -> None:
    sys.stderr.write(_redact(str(msg), secret) + "\n")
    raise SystemExit(code)


def _ensure_embit() -> None:
    try:
        import embit  # noqa: F401
        return
    except ImportError:
        pass
    root = Path(__file__).resolve().parent
    venv_root = root / ".venv-live"
    venv_py = venv_root / "bin" / "python"
    # bin/python is often a symlink to the system interpreter; detect the
    # venv by sys.prefix, then re-exec so site-packages (embit) load.
    if venv_py.is_file() and Path(sys.prefix).resolve() != venv_root.resolve():
        os.execv(str(venv_py), [str(venv_py), str(Path(__file__).resolve()), *sys.argv[1:]])
    die(
        "embit is missing. Create qa/maestro/scripts/.venv-live "
        "and pip install embit==0.8.0 (testnet signing library)."
    )


def env_int(name: str, default: int) -> int:
    raw = os.environ.get(name)
    if raw is None or raw == "":
        return default
    try:
        return int(raw, 10)
    except ValueError:
        die(f"{name} must be an integer")
    return default


def enabled() -> bool:
    return os.environ.get("LIVE_DEPOSIT_ENABLED", "").strip() == "1"


def load_wif() -> str:
    path = os.environ.get("TESTNET4_LIVE_WIF_FILE", "").strip()
    if path:
        p = Path(path)
        if not p.is_file():
            die("TESTNET4_LIVE_WIF_FILE does not exist")
        mode = p.stat().st_mode & 0o777
        if mode & 0o077:
            die("TESTNET4_LIVE_WIF_FILE must not be group/world readable")
        wif = p.read_text().strip()
    else:
        wif = os.environ.get("TESTNET4_LIVE_WIF", "").strip()
    if not wif:
        die(
            "No funding key: set TESTNET4_LIVE_WIF or TESTNET4_LIVE_WIF_FILE. "
            "The value is never printed."
        )
    if wif[0] not in "c9":
        die("Refusing WIF: expected a testnet key (not mainnet)")
    return wif


def source_key(wif: str):
    from embit import ec
    from embit.networks import NETWORKS
    from embit import script

    try:
        prv = ec.PrivateKey.from_wif(wif)
    except Exception as exc:
        die(f"WIF could not be parsed: {type(exc).__name__}", secret=wif)
    net = getattr(prv, "network", None)
    if net is not None and net.get("name") == "Mainnet":
        die("Refusing mainnet WIF", secret=wif)
    pub = prv.get_public_key()
    spk = script.p2wpkh(pub)
    addr = spk.address(NETWORKS["test"])
    if not addr.startswith("tb1"):
        die("Derived address is not testnet bech32; aborting", secret=wif)
    return prv, pub, spk, addr


def check_dest(addr: str) -> None:
    from embit import script

    if not addr or not addr.startswith("tb1"):
        die("Destination must be a testnet bech32 address (tb1…); testnet4 only")
    hrp = addr.split("1", 1)[0]
    if hrp != "tb":
        die("Destination HRP must be tb (testnet/testnet4), not mainnet or regtest")
    try:
        script.address_to_scriptpubkey(addr)
    except Exception as exc:
        die(f"Destination address is invalid: {type(exc).__name__}")


def ledger_path(args) -> Path:
    raw = args.ledger or os.environ.get("LIVE_DEPOSIT_LEDGER") or str(DEFAULT_LEDGER)
    return Path(raw)


def read_ledger(path: Path) -> list[dict]:
    if not path.is_file():
        return []
    rows = []
    for line in path.read_text().splitlines():
        line = line.strip()
        if not line:
            continue
        try:
            row = json.loads(line)
        except json.JSONDecodeError:
            die(f"Ledger is not valid JSONL: {path}")
        if not isinstance(row, dict):
            die(f"Ledger row is not an object: {path}")
        # never accept a secret field if one was written by mistake
        for banned in ("wif", "secret", "priv", "private", "key", "seed"):
            if banned in {k.lower() for k in row}:
                die("Ledger contains a forbidden field; refusing to use it")
        rows.append(row)
    return rows


def broadcast_count(rows: list[dict]) -> int:
    return sum(1 for r in rows if r.get("status") in {"broadcast", "confirmed"} and not r.get("dry_run"))


def append_ledger(path: Path, row: dict) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    # rewrite with only allowed fields
    clean = {k: row[k] for k in LEDGER_FIELDS if k in row}
    with path.open("a") as f:
        f.write(json.dumps(clean, separators=(",", ":"), sort_keys=True) + "\n")
        f.flush()
        os.fsync(f.fileno())


def copy_ledger(path: Path, dest_dir: Path) -> Path:
    dest_dir.mkdir(parents=True, exist_ok=True)
    dest = dest_dir / "live-deposit-ledger.jsonl"
    if path.is_file():
        dest.write_bytes(path.read_bytes())
    else:
        dest.write_text("")
    log(f"Copied ledger to {dest} ({broadcast_count(read_ledger(dest))} broadcast rows)")
    return dest


def http_json(url: str):
    req = urllib.request.Request(url, headers={"User-Agent": "sentinel-qa-live-deposit/1"})
    with urllib.request.urlopen(req, timeout=30) as resp:
        body = resp.read().decode()
    return json.loads(body)


def http_text(url: str, data: bytes | None = None, method: str | None = None) -> str:
    req = urllib.request.Request(
        url,
        data=data,
        method=method or ("POST" if data is not None else "GET"),
        headers={"User-Agent": "sentinel-qa-live-deposit/1", "Content-Type": "text/plain"},
    )
    try:
        with urllib.request.urlopen(req, timeout=60) as resp:
            return resp.read().decode().strip()
    except urllib.error.HTTPError as exc:
        err = exc.read().decode(errors="replace")[:300]
        raise RuntimeError(f"HTTP {exc.code}: {err}") from None


def fetch_utxos(api: str, addr: str) -> list[dict]:
    utxos = http_json(f"{api}/address/{addr}/utxo")
    if not isinstance(utxos, list):
        die("Unexpected UTXO response")
    out = []
    for u in utxos:
        if not isinstance(u, dict) or "txid" not in u or "vout" not in u or "value" not in u:
            die("Unexpected UTXO row")
        confirmed = bool((u.get("status") or {}).get("confirmed"))
        out.append({"txid": u["txid"], "vout": int(u["vout"]), "value": int(u["value"]), "confirmed": confirmed})
    return out


def fee_rate(api: str, override: float | None) -> float:
    if override is not None:
        return float(override)
    try:
        rec = http_json(api.replace("/api", "/api/v1/fees/recommended") if api.endswith("/api") else api + "/v1/fees/recommended")
        # economy/hourFee is fine on testnet4; keep a floor
        val = rec.get("hourFee") or rec.get("economyFee") or rec.get("halfHourFee")
        if val:
            return max(1.0, float(val))
    except Exception:
        pass
    return FEE_RATE_DEFAULT


def estimate_vb(n_in: int, n_out: int) -> float:
    return OVERHEAD_VB + P2WPKH_IN_VB * n_in + P2WPKH_OUT_VB * n_out


def select_inputs(utxos: list[dict], amount: int, rate: float) -> tuple[list[dict], int, int]:
    confirmed = [u for u in utxos if u["confirmed"]]
    pool = confirmed if confirmed else []
    if not pool:
        die("No confirmed testnet4 unspents at the funding address")
    # smallest first, so larger coins stay available for later deposits
    pool = sorted(pool, key=lambda u: (u["value"], u["txid"], u["vout"]))
    chosen: list[dict] = []
    total = 0
    for u in pool:
        chosen.append(u)
        total += u["value"]
        for n_out in (2, 1):
            vb = estimate_vb(len(chosen), n_out)
            fee = max(1, int(round(vb * rate)))
            if fee > FEE_CAP_SATS:
                die(f"Fee {fee} sats exceeds the safety cap of {FEE_CAP_SATS}")
            need = amount + fee
            if total < need:
                continue
            change = total - need
            if n_out == 2 and change >= DUST_P2WPKH:
                return chosen, fee, change
            if n_out == 1 and change < DUST_P2WPKH:
                # dust change is added to the fee
                return chosen, fee + change, 0
        # not enough yet
    die(
        f"Funding address has {total} confirmed sats in {len(pool)} unspents; "
        f"not enough for amount {amount} plus fee"
    )
    return chosen, 0, 0


def build_tx(prv, pub, spk, dest: str, chosen: list[dict], amount: int, fee: int, change: int):
    from embit import script
    from embit.transaction import Transaction, TransactionInput, TransactionOutput

    vin = [TransactionInput(bytes.fromhex(u["txid"]), u["vout"]) for u in chosen]
    vout = [TransactionOutput(amount, script.address_to_scriptpubkey(dest))]
    if change > 0:
        vout.append(TransactionOutput(change, spk))
    tx = Transaction(vin=vin, vout=vout)
    script_code = script.p2pkh_from_p2wpkh(spk)
    for i, u in enumerate(chosen):
        digest = tx.sighash_segwit(i, script_code, u["value"])
        sig = prv.sign(digest)
        tx.vin[i].witness = script.witness_p2wpkh(sig, pub)
    raw = tx.serialize()
    # embit Transaction.txid() returns display-order bytes
    return tx, raw, tx.txid().hex(), len(raw)


def self_test() -> int:
    """Sign a dummy testnet tx with a throwaway key. Never uses the real WIF."""
    from embit import ec, script
    from embit.networks import NETWORKS
    from embit.transaction import Transaction

    # compressed testnet WIF prefix 0xEF
    prv = ec.PrivateKey(os.urandom(32), compressed=True, network=NETWORKS["test"])
    wif = prv.wif()
    if not wif.startswith("c"):
        die("self-test: expected compressed testnet WIF", secret=wif)
    # mainnet rejection
    main = ec.PrivateKey(os.urandom(32), compressed=True, network=NETWORKS["main"])
    try:
        if main.wif()[0] in "c9":
            die("self-test: mainnet WIF unexpectedly looked like testnet", secret=main.wif())
    finally:
        pass
    prv, pub, spk, addr = source_key(wif)
    dest = script.p2wpkh(ec.PrivateKey(os.urandom(32), compressed=True).get_public_key()).address(NETWORKS["test"])
    fake = {"txid": "ab" * 32, "vout": 0, "value": 3_000_000, "confirmed": True}
    chosen, fee, change = select_inputs([fake], 1_000_000, 2.0)
    assert chosen == [fake]
    tx, raw, txid, rawlen = build_tx(prv, pub, spk, dest, chosen, 1_000_000, fee, change)
    parsed = Transaction.parse(raw)
    assert len(parsed.vin) == 1 and len(parsed.vout) in (1, 2)
    assert parsed.vout[0].value == 1_000_000
    assert parsed.vout[0].script_pubkey == script.address_to_scriptpubkey(dest)
    if change:
        assert parsed.vout[1].value == change
        assert parsed.vout[1].script_pubkey == spk
    assert len(txid) == 64 and rawlen > 100
    # cap
    try:
        select_inputs([fake], DEFAULT_MAX_SATS + 1, 2.0)
        # select_inputs does not itself apply the cap; the caller does. Just check fee cap path later.
    except SystemExit:
        pass
    # redaction
    hidden = _redact(f"key={wif} ok", wif)
    if wif in hidden or wif[:12] in hidden:
        die("self-test: WIF leaked through redaction", secret=wif)
    log(f"self-test ok: dummy txid={txid} vouts={len(parsed.vout)} fee_est={fee} change={change} bytes={rawlen}")
    log("self-test used a throwaway in-memory key; the funding WIF was not read")
    return 0


def parse_args():
    p = argparse.ArgumentParser(description="Testnet4 live deposit (dry-run default; never prints the WIF)")
    p.add_argument("--amount", type=int, default=DEFAULT_AMOUNT, help=f"sats to send (default {DEFAULT_AMOUNT})")
    p.add_argument("--purpose", default=DEFAULT_PURPOSE, help=f"ledger purpose (default {DEFAULT_PURPOSE})")
    p.add_argument("--to", default="", help="destination testnet4 bech32 address")
    p.add_argument("--broadcast", action="store_true", help="actually push the tx (also requires LIVE_DEPOSIT_ENABLED=1)")
    p.add_argument("--dry-run", action="store_true", help="plan only (default unless --broadcast)")
    p.add_argument("--ledger", default="", help="JSONL ledger path (no secrets)")
    p.add_argument("--copy-ledger", default="", help="copy the ledger into this evidence directory and exit")
    p.add_argument("--self-test", action="store_true", help="sign a dummy tx with a throwaway key and exit")
    p.add_argument("--fee-rate", type=float, default=None, help="sat/vB (default: testnet4 estimate or 2)")
    p.add_argument("--api", default=os.environ.get("LIVE_DEPOSIT_API", API_DEFAULT), help="testnet4 HTTP API base")
    return p.parse_args()


def main() -> int:
    _ensure_embit()
    args = parse_args()
    if args.self_test:
        return self_test()

    path = ledger_path(args)
    if args.copy_ledger:
        copy_ledger(path, Path(args.copy_ledger))
        return 0

    max_sends = env_int("MAX_LIVE_SENDS", DEFAULT_MAX_SENDS)
    max_sats = env_int("MAX_LIVE_SEND_SATS", DEFAULT_MAX_SATS)
    want_broadcast = bool(args.broadcast) and not args.dry_run
    dry = not want_broadcast
    log(
        f"live_deposit: dry_run={dry} LIVE_DEPOSIT_ENABLED={'1' if enabled() else 'unset-or-off'} "
        f"purpose={args.purpose} amount_sats={args.amount} max_sends={max_sends} "
        f"max_sats={max_sats} ledger={path} api={args.api}"
    )
    if not args.api.rstrip("/").endswith("testnet4/api"):
        die("Refusing API base that is not a testnet4 /api endpoint")
    if args.amount <= 0:
        die("--amount must be a positive sat count")
    if args.amount > max_sats:
        die(f"--amount {args.amount} exceeds MAX_LIVE_SEND_SATS={max_sats}")
    if not args.to:
        die("--to is required (watched testnet4 address)")
    check_dest(args.to)

    rows = read_ledger(path)
    used = broadcast_count(rows)
    log(f"ledger broadcasts so far: {used}/{max_sends}")
    if used >= max_sends:
        die(f"Per-run cap reached: {used} broadcasts already in {path} (MAX_LIVE_SENDS={max_sends})")

    if want_broadcast and not enabled():
        die("Refusing to broadcast: LIVE_DEPOSIT_ENABLED is not 1 (dry run only)")

    wif = load_wif()
    try:
        prv, pub, spk, src = source_key(wif)
        if src == args.to:
            die("Destination is the funding address; a deposit must go to the watched wallet", secret=wif)
        log(f"funding address {src} (change stays here)")
        utxos = fetch_utxos(args.api, src)
        confirmed = [u for u in utxos if u["confirmed"]]
        log(
            f"unspents: {len(utxos)} total, {len(confirmed)} confirmed, "
            f"{sum(u['value'] for u in confirmed)} confirmed sats"
        )
        rate = fee_rate(args.api, args.fee_rate)
        chosen, fee, change = select_inputs(utxos, args.amount, rate)
        log(
            f"plan: inputs={len(chosen)} amount_sats={args.amount} fee_sats={fee} "
            f"change_sats={change} fee_rate={rate} dest={args.to}"
        )
        tx, raw, txid, rawlen = build_tx(prv, pub, spk, args.to, chosen, args.amount, fee, change)
        log(f"signed txid={txid} bytes={rawlen} (WIF not logged)")
        row = {
            "time": datetime.now(SGT).isoformat(timespec="seconds"),
            "purpose": args.purpose,
            "amount_sats": args.amount,
            "txid": txid if want_broadcast else "",
            "dest": args.to,
            "fee_sats": fee,
            "status": "planned" if dry else "broadcast",
            "dry_run": dry,
            "source": src,
            "change_sats": change,
        }
        if dry:
            append_ledger(path, row)
            log(f"dry run only: not broadcast. planned txid={txid}. ledger updated at {path}")
            ev = os.environ.get("LIVE_DEPOSIT_EVIDENCE_DIR", "").strip()
            if ev:
                copy_ledger(path, Path(ev))
            return 0
        pushed = http_text(f"{args.api}/tx", data=raw.hex().encode(), method="POST")
        # API may return the txid
        if re.fullmatch(r"[0-9a-fA-F]{64}", pushed):
            txid = pushed.lower()
        row["txid"] = txid
        row["status"] = "broadcast"
        row["dry_run"] = False
        append_ledger(path, row)
        log(f"broadcast txid={txid}")
        ev = os.environ.get("LIVE_DEPOSIT_EVIDENCE_DIR", "").strip()
        if ev:
            copy_ledger(path, Path(ev))
        return 0
    except SystemExit:
        raise
    except Exception as exc:
        die(f"live_deposit failed: {type(exc).__name__}: {exc}", secret=wif)
    return 2


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except SystemExit:
        raise
    except Exception as exc:
        sys.stderr.write(_redact(f"live_deposit crashed: {type(exc).__name__}: {exc}") + "\n")
        raise SystemExit(2)
