#!/usr/bin/env python3
"""Remove the throwaway PIN (same rule as the PIN flows) and restore the fixture PIN.

Use when pinEnabled is true but the current PIN is the throwaway, not the fixture.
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

def nodes(xml):
    return re.findall(r"<node [^>]*>", xml)

def bounds_of(n):
    m = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', n)
    if not m:
        return None
    return tuple(int(x) for x in m.groups())

def tap_bounds(b):
    x = (b[0] + b[2]) // 2
    y = (b[1] + b[3]) // 2
    adb("shell", "input", "tap", str(x), str(y))
    return True

def tap_id(short):
    xml = ui_xml()
    for n in nodes(xml):
        rid = re.search(r'resource-id="([^"]*)"', n)
        if not rid:
            continue
        if rid.group(1).endswith("/" + short) or rid.group(1) == short:
            b = bounds_of(n)
            if b and b[2] > b[0] and b[3] > b[1]:
                return tap_bounds(b)
    return False

def tap_text(needle, contains=False):
    xml = ui_xml()
    for n in nodes(xml):
        m = re.search(r'text="([^"]*)"', n)
        if not m:
            continue
        t = m.group(1)
        if t == needle or (contains and needle in t):
            b = bounds_of(n)
            if b and b[2] > b[0] and b[3] > b[1]:
                return tap_bounds(b)
    return False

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

def pin_enter(pin, prompt):
    body = json.dumps({"pin": pin, "confirm": True, "prompt": prompt}).encode()
    req = urllib.request.Request(HELPER + "/pin/enter", data=body,
                                 headers={"Content-Type": "application/json"}, method="POST")
    with urllib.request.urlopen(req, timeout=30) as r:
        data = json.loads(r.read().decode())
    return bool(data.get("ok")), data.get("error") or "", data.get("pads"), data.get("prompt") or ""

def dismiss_sheets():
    for i in range(6):
        xml = ui_xml()
        if "Browse community Dojos" in xml or "Connect this Dojo?" in xml or "Connect to your Dojo" in xml:
            # Never PAIR; Back dismisses the sheet
            log("dismiss sheet with Back (%s)" % (i + 1))
            adb("shell", "input", "keyevent", "KEYCODE_BACK")
            time.sleep(1)
            continue
        if "lockScreenText" in xml and "User PIN code" not in xml:
            # launch lock - leave it for the caller
            return xml
        break
    return ui_xml()

def open_settings_unlocked():
    xml = dismiss_sheets()
    if "User PIN code" in xml and "lockScreenText" not in xml:
        log("already on Settings")
        return True
    if not tap_id("toolbarIcon"):
        log("toolbarIcon not tapped; trying text Settings from home menu")
        if not tap_text("Settings", contains=True):
            log("FAIL: could not open Settings")
            return False
    else:
        time.sleep(1)
        if not tap_text("Settings", contains=True):
            log("FAIL: Settings row not tapped")
            return False
    time.sleep(2)
    xml = ui_xml()
    if "Enter pin code" in xml or ("lockScreenText" in xml and "User PIN code" not in xml):
        log("FAIL: unexpected lock after opening Settings (will not guess a PIN here)")
        return False
    return "User PIN code" in xml

def main():
    log("RESTORE_THROWAWAY_TO_FIXTURE start " + sgt())
    adb("root")
    time.sleep(0.3)
    fixture = load_pin()
    if not fixture:
        log("FAIL: SENTINEL_PIN missing")
        return 2
    p2 = throwaway(fixture)
    log("pinEnabled_before=" + pin_enabled())
    if not open_settings_unlocked():
        fixture = p2 = None
        return 2
    if not tap_text("User PIN code"):
        log("FAIL: User PIN code not tapped")
        fixture = p2 = None
        return 2
    time.sleep(1.5)
    if not has_text("Enter current pin code"):
        log("FAIL: remove pad did not open")
        fixture = p2 = None
        return 2
    ok, err, pads, prompt = pin_enter(p2, "Enter current pin code")
    log("remove_throwaway ok=%s pads=%s prompt_match=%s err=%s" % (ok, pads, bool(prompt), "none" if not err else "present"))
    if not ok:
        fixture = p2 = None
        return 2
    time.sleep(2)
    if pin_enabled() != "false":
        log("FAIL: pinEnabled still %s after remove" % pin_enabled())
        fixture = p2 = None
        return 2
    if not tap_text("User PIN code"):
        log("FAIL: User PIN code not tapped for set")
        fixture = p2 = None
        return 2
    time.sleep(1.5)
    if not has_text("Enter new pin code"):
        log("FAIL: set pad did not open")
        fixture = p2 = None
        return 2
    ok, err, pads, prompt = pin_enter(fixture, "Enter new pin code")
    log("set_fixture ok=%s pads=%s prompt_match=%s err=%s" % (ok, pads, bool(prompt), "none" if not err else "present"))
    if not ok:
        fixture = p2 = None
        return 2
    time.sleep(1.5)
    if not has_text("Please Re-Enter Pin Code"):
        log("FAIL: confirm pad did not open")
        fixture = p2 = None
        return 2
    ok, err, pads, prompt = pin_enter(fixture, "Please Re-Enter Pin Code")
    log("confirm_fixture ok=%s pads=%s prompt_match=%s err=%s" % (ok, pads, bool(prompt), "none" if not err else "present"))
    fixture = p2 = None
    if not ok:
        return 2
    time.sleep(2)
    enabled = pin_enabled()
    log("pinEnabled_after=" + enabled)
    log("RESTORE_THROWAWAY_TO_FIXTURE " + ("OK" if enabled == "true" else "FAIL") + " " + sgt())
    return 0 if enabled == "true" else 2

if __name__ == "__main__":
    sys.exit(main())
