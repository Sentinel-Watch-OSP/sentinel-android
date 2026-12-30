#!/usr/bin/env python3
"""Unlock with the throwaway PIN if the lock pad is showing, then restore the fixture PIN.

Maestro must not be running. Never prints either PIN.
"""
import json, os, re, sys, time, subprocess
from pathlib import Path
from datetime import datetime
from zoneinfo import ZoneInfo
import urllib.request

os.environ.setdefault("ANDROID_SERIAL", "emulator-5556")
PKG = "com.samourai.sentinel.staging"
PREF = f"/data/data/{PKG}/shared_prefs/{PKG}_preferences.xml"
HELPER = os.environ.get("HELPER", "http://127.0.0.1:8977")
SERIAL = os.environ["ANDROID_SERIAL"]

def sgt():
    return datetime.now(ZoneInfo("Asia/Singapore")).strftime("%F %T %Z")

def log(m):
    print(m, flush=True)

def adb(*a, timeout=60):
    return subprocess.run(["adb", "-s", SERIAL, *a], capture_output=True, timeout=timeout)

def adb_out(*a, timeout=60):
    r = adb(*a, timeout=timeout)
    return (r.stdout or b"").decode("utf-8", "replace").replace("\r", "")

def ui_xml():
    adb("shell", "uiautomator", "dump", "/data/local/tmp/ui.xml")
    return adb_out("shell", "cat", "/data/local/tmp/ui.xml")

def has_text(needle):
    return needle in ui_xml()

def pin_enabled():
    adb("root")
    time.sleep(0.3)
    xml = adb_out("shell", "cat", PREF)
    m = re.search(r'name="pinEnabled"\s+value="([^"]*)"', xml)
    return m.group(1) if m else "MISSING"

def load_pin():
    secrets = Path(os.environ.get("SENTINEL_SECRETS_FILE", str(Path.home() / "secret/sentinel.env")))
    for line in secrets.read_text().splitlines():
        if line.startswith("SENTINEL_PIN="):
            pin = line.split("=", 1)[1].strip()
            if re.fullmatch(r"\d{5,8}", pin):
                return pin
    return None

def throwaway(fixture):
    p2 = "24680" if fixture.startswith("13579") else "13579"
    if p2 == fixture:
        raise SystemExit("FAIL: throwaway collided with fixture")
    return p2

def pin_enter(pin, prompt=""):
    body = json.dumps({"pin": pin, "confirm": True, "prompt": prompt}).encode()
    req = urllib.request.Request(HELPER + "/pin/enter", data=body,
                                 headers={"Content-Type": "application/json"}, method="POST")
    try:
        with urllib.request.urlopen(req, timeout=45) as r:
            data = json.loads(r.read().decode())
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", "replace")
        try:
            data = json.loads(raw)
        except json.JSONDecodeError:
            data = {"ok": False, "error": "http %s" % e.code}
    tapped = data.get("tapped") or []
    digits_ok = isinstance(tapped, list) and tapped == list(pin)
    err = str(data.get("error") or "")
    err = re.sub(r"keys=\[[^\]]*\]", "keys=REDACTED", err)
    err = re.sub(r"\b\d{5,8}\b", "[digits]", err)
    log("pin_enter ok=%s pads=%s prompt=%r dots=%s tapped_count=%s digits_match=%s err=%s"
        % (bool(data.get("ok")), data.get("pads"), data.get("prompt") or prompt,
           data.get("dots"), len(tapped) if isinstance(tapped, list) else -1,
           "yes" if digits_ok else "no", err[:160]))
    return bool(data.get("ok")) and digits_ok

def main():
    log("UNLOCK_AND_RESTORE start " + sgt())
    adb("root")
    time.sleep(0.3)
    fixture = load_pin()
    if not fixture:
        log("FAIL: SENTINEL_PIN missing")
        return 2
    p2 = throwaway(fixture)
    log("pinEnabled_before=" + pin_enabled())
    xml = ui_xml()
    if "lockScreenText" in xml or "Enter pin code" in xml or "Incorrect PIN" in xml:
        # Visible launch/lock pad. Current PIN should be the throwaway
        # (leftover Maestro likely tried the fixture and set Incorrect PIN).
        prompt = "Incorrect PIN" if "Incorrect PIN" in xml else "Enter pin code"
        log("lock pad visible; unlocking with throwaway, prompt=%r" % prompt)
        if not pin_enter(p2, prompt=""):
            log("FAIL: throwaway unlock did not succeed")
            fixture = p2 = None
            return 2
        time.sleep(2)
    fixture = p2 = None
    # Reuse the existing restore script now that we should be unlocked.
    script = Path(__file__).resolve().parent / "restore_throwaway_to_fixture.py"
    env = os.environ.copy()
    env["HELPER"] = HELPER
    r = subprocess.run([sys.executable, str(script)], env=env, timeout=180)
    log("restore_throwaway_to_fixture rc=%s pinEnabled=%s %s" % (r.returncode, pin_enabled(), sgt()))
    return 0 if pin_enabled() == "true" and r.returncode == 0 else 2

if __name__ == "__main__":
    sys.exit(main())
