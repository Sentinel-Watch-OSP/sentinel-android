#!/usr/bin/env python3
"""PIN-18 and PIN-MATRIX with Maestro stopped during pad entry.

Maestro navigates and asserts. When a pad is showing, Maestro exits and
the helper POST /pin/enter (uiautomator) types the PIN, including the
stacked confirm pad. Maestro then resumes for the next asserts.

Never prints the PIN, throwaway PIN, mismatch PIN, or tapped digits.
Logs only ok, pad count, prompt, dots, tapped_count, toast_seen, and a
yes/no that the tapped length matched. Always attempts fixture-PIN
restore and checks pinEnabled=true before exiting.
"""
from __future__ import annotations

import json
import os
import re
import subprocess
import sys
import time
import traceback
import urllib.request
from datetime import datetime
from pathlib import Path
from zoneinfo import ZoneInfo

os.environ.setdefault("ANDROID_SERIAL", "emulator-5556")
os.environ.setdefault("TZ", "Asia/Singapore")

PKG = "com.samourai.sentinel.staging"
PREF = f"/data/data/{PKG}/shared_prefs/{PKG}_preferences.xml"
HELPER = os.environ.get(
    "HELPER", "http://127.0.0.1:%s" % os.environ.get("HELPER_PORT", "8977"))
SERIAL = os.environ["ANDROID_SERIAL"]
# Run root = the folder that holds qa/ (this file is qa/maestro/tools/...).
# FIXES_RUN_ROOT still overrides it.
RUN_ROOT = Path(os.environ.get(
    "FIXES_RUN_ROOT",
    str(Path(__file__).resolve().parents[3]),
))
MAESTRO_DIR = RUN_ROOT / "qa/maestro"
SPLIT_DIR = MAESTRO_DIR / "rc3/pin-split"
SGT = ZoneInfo("Asia/Singapore")


def sgt() -> str:
    return datetime.now(SGT).strftime("%F %T %Z")


def log(msg: str) -> None:
    print(msg, flush=True)


def adb(*args, timeout=60) -> subprocess.CompletedProcess:
    return subprocess.run(
        ["adb", "-s", SERIAL, *args],
        capture_output=True,
        timeout=timeout,
    )


def adb_out(*args, timeout=60) -> str:
    r = adb(*args, timeout=timeout)
    return (r.stdout or b"").decode("utf-8", "replace").replace("\r", "")


def pin_enabled() -> str:
    adb("root")
    time.sleep(0.3)
    xml = adb_out("shell", "cat", PREF)
    m = re.search(r'name="pinEnabled"\s+value="([^"]*)"', xml)
    return m.group(1) if m else "MISSING"


def load_fixture_pin() -> str:
    secrets = Path(os.environ.get(
        "SENTINEL_SECRETS_FILE",
        str(Path.home() / "secret/sentinel.env"),
    ))
    for line in secrets.read_text().splitlines():
        if line.startswith("SENTINEL_PIN="):
            pin = line.split("=", 1)[1].strip()
            if re.fullmatch(r"\d{5,8}", pin):
                return pin
    raise SystemExit("FAIL: SENTINEL_PIN missing or not 5-8 digits")


def throwaway_and_mismatch(fixture: str) -> tuple[str, str]:
    # Same rule as the Maestro flows; never log the values.
    p2 = "24680" if fixture.startswith("13579") else "13579"
    mismatch = "54321" if p2.startswith("12345") else "12345"
    if p2 == fixture or mismatch == fixture or mismatch == p2:
        raise SystemExit("FAIL: throwaway/mismatch collided with the fixture PIN")
    return p2, mismatch


def sanitize_err(err: str) -> str:
    if not err:
        return ""
    err = re.sub(r"keys=\[[^\]]*\]", "keys=REDACTED", err)
    err = re.sub(r"tapped=\[[^\]]*\]", "tapped=REDACTED", err)
    err = re.sub(r"\b\d{5,8}\b", "[digits]", err)
    return err[:200]


def pin_enter(pin: str, prompt: str = "", clear_first: bool = False,
              expect_toast: str = "", confirm: bool = True) -> dict:
    """Call helper /pin/enter while Maestro is not running. Never log digits."""
    body = json.dumps({
        "pin": pin,
        "confirm": confirm,
        "prompt": prompt,
        "clear_first": clear_first,
        "expect_toast": expect_toast,
    }).encode()
    req = urllib.request.Request(
        HELPER + "/pin/enter",
        data=body,
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    try:
        with urllib.request.urlopen(req, timeout=45) as r:
            data = json.loads(r.read().decode())
            http_ok = True
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", "replace")
        try:
            data = json.loads(raw)
        except json.JSONDecodeError:
            data = {"ok": False, "error": "http %s" % e.code}
        http_ok = False
    tapped = data.get("tapped") or []
    tapped_count = len(tapped) if isinstance(tapped, list) else -1
    digits_ok = isinstance(tapped, list) and tapped == list(pin)
    log(
        "pin_enter ok=%s http_ok=%s pads=%s prompt=%r dots=%s tapped_count=%s "
        "digits_match=%s toast_seen=%s confirmed=%s err=%s"
        % (
            bool(data.get("ok")),
            http_ok,
            data.get("pads"),
            data.get("prompt") or prompt,
            data.get("dots"),
            tapped_count,
            "yes" if digits_ok else "no",
            data.get("toast_seen"),
            data.get("confirmed"),
            sanitize_err(str(data.get("error") or "")),
        )
    )
    # Drop digit lists so a later dump of `data` cannot leak them.
    data = dict(data)
    data["tapped"] = ["*"] * tapped_count if tapped_count >= 0 else []
    data["digits_match"] = digits_ok
    if not data.get("ok") or not digits_ok:
        raise RuntimeError("pin_enter failed (digits_match=%s)" % ("yes" if digits_ok else "no"))
    if confirm and data.get("confirmed") and not expect_toast:
        # A confirmed entry resets the app's 15-min PIN timer, so reset the
        # suite's "pin" stamp too (unlock.yaml does the same). Without it,
        # subflows/home.yaml sees a stale stamp (>540 s) partway through
        # PIN-MATRIX, re-locks the app and types the FIXTURE PIN while the
        # throwaway is set: an "Incorrect PIN" loop that is harness, not app.
        try:
            urllib.request.urlopen(HELPER + "/stamp/set?pin", timeout=10).read()
        except Exception as e:  # noqa: BLE001
            log("WARN: stamp/set?pin failed: %s" % type(e).__name__)
    if expect_toast and not data.get("toast_seen"):
        # App still shows Toast.makeText("Pins are not the same"); logcat wait
        # can miss LENGTH_SHORT. The next Maestro step asserts the confirm
        # pad stayed open and User PIN was not saved — that is the design.
        # Broader logcat search: helper wait_toast only looks at lines after a
        # mark and can miss a LENGTH_SHORT toast. Search the recent buffer too.
        recent = adb_out("logcat", "-d", "-t", "120")
        if expect_toast in recent:
            data["toast_seen"] = True
            log("toast found in recent logcat after helper wait missed it")
        else:
            log("WARN: expected toast %r was not seen in logcat; UI asserts will confirm the mismatch" % expect_toast)
    return data


def screenrecord_start(path, seconds=8):
    """Start a short adb screenrecord. Returns the Popen, or None."""
    adb("shell", "rm", "-f", path)
    proc = subprocess.Popen(
        ["adb", "-s", SERIAL, "shell", "screenrecord", "--time-limit", str(int(seconds)), path],
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )
    time.sleep(0.35)  # let the recorder actually start
    return proc


def screenrecord_stop(proc, remote_path, local_path):
    if proc is None:
        return False
    if proc.poll() is None:
        proc.send_signal(subprocess.signal.SIGINT) if False else proc.terminate()
        try:
            proc.wait(timeout=6)
        except subprocess.TimeoutExpired:
            proc.kill()
    # screenrecord often finishes on SIGINT by writing the file
    time.sleep(0.5)
    dest = Path(local_path)
    dest.parent.mkdir(parents=True, exist_ok=True)
    r = adb("pull", remote_path, str(dest), timeout=30)
    ok = dest.exists() and dest.stat().st_size > 1000
    log("screenrecord pull ok=%s size=%s path=%s" % (ok, dest.stat().st_size if dest.exists() else 0, dest.name))
    return ok

def checkbox(title, checked, wait=False):
    state = "on" if checked else "off"
    checked_s = str(checked).lower()
    if wait:
        return (
            "- extendedWaitUntil:\n"
            "    visible:\n"
            "      containsChild: { id: \"android:id/widget_frame\", containsChild: { id: \"android:id/checkbox\", checked: %s } }\n"
            "      containsDescendants: [ { text: \"%s\" } ]\n"
            "    timeout: 180000\n"
            "    label: \"%s turns %s\"\n" % (checked_s, title, title, state)
        )
    return (
        "- assertVisible:\n"
        "    containsChild: { id: \"android:id/widget_frame\", containsChild: { id: \"android:id/checkbox\", checked: %s } }\n"
        "    containsDescendants: [ { text: \"%s\" } ]\n"
        "    label: \"%s is %s\"\n" % (checked_s, title, title, state)
    )


def ensure_checkbox(title, checked):
    state = "on" if checked else "off"
    checked_s = str(checked).lower()
    other = str(not checked).lower()
    return (
        "- scrollUntilVisible:\n"
        "    element: { text: \"%s\" }\n"
        "    direction: DOWN\n"
        "    timeout: 30000\n"
        "- runFlow:\n"
        "    when:\n"
        "      visible:\n"
        "        containsChild: { id: \"android:id/widget_frame\", containsChild: { id: \"android:id/checkbox\", checked: %s } }\n"
        "        containsDescendants: [ { text: \"%s\" } ]\n"
        "    commands:\n"
        "      - tapOn: \"%s\"\n"
        "- assertVisible:\n"
        "    containsChild: { id: \"android:id/widget_frame\", containsChild: { id: \"android:id/checkbox\", checked: %s } }\n"
        "    containsDescendants: [ { text: \"%s\" } ]\n"
        "    label: \"%s is %s\"\n" % (title, other, title, title, checked_s, title, title, state)
    )


def write_flow(name, body):
    SPLIT_DIR.mkdir(parents=True, exist_ok=True)
    path = SPLIT_DIR / ("%s.yaml" % name)
    text = (
        "appId: ${APP_ID}\n"
        "name: %s\n"
        "tags: [p0, pin, lock, settings, rc3]\n"
        "---\n"
        "%s\n" % (name, body.rstrip())
    )
    path.write_text(text)
    return path


def maestro(name, body):
    rel = write_flow(name, body)
    log("MAESTRO %s start %s" % (name, sgt()))
    env = os.environ.copy()
    env.setdefault("ANDROID_SERIAL", SERIAL)
    env.setdefault("DEVICE", SERIAL)
    env.setdefault("HELPER_PORT", "8977")
    # HELPER_PY / PYTHONPATH come from the environment or run.sh defaults
    # (SENTINEL_QA_HOME/venv and grpcstub). Do not hard-code machine paths.
    cmd = ["./run.sh", "-d", SERIAL, "-n", name, str(rel.relative_to(MAESTRO_DIR))]
    r = subprocess.run(cmd, cwd=str(MAESTRO_DIR), env=env, timeout=420)
    log("MAESTRO %s end rc=%s %s" % (name, r.returncode, sgt()))
    if r.returncode != 0:
        raise RuntimeError("maestro %s failed rc=%s" % (name, r.returncode))


# Unpaired Connect / Community bottom sheet (see 20261123-063240 hierarchy):
# id/connect_dojo, id/browse_community_dojos, id/design_bottom_sheet.
# "Power Sentinel with your Dojo" is also Home body copy — never Back on that text.
CONNECT_SHEET_IDS = ("connect_dojo", "browse_community_dojos")


def connect_community_sheet_covering(raw):
    """True only when the Connect/Community sheet is in a uiautomator dump or Maestro hierarchy."""
    if not raw:
        return False
    return any(":id/%s" % sid in raw for sid in CONNECT_SHEET_IDS)


def restore_fixture():

    log("RESTORE begin pinEnabled=%s %s" % (pin_enabled(), sgt()))
    env = os.environ.copy()
    env["HELPER"] = HELPER
    # If a pad is still up, Back out first (do not type a PIN).
    for i in range(6):
        xml = adb_out("shell", "uiautomator", "dump", "/data/local/tmp/ui.xml")
        raw = adb_out("shell", "cat", "/data/local/tmp/ui.xml")
        if "lockScreenText" not in raw:
            break
        log("RESTORE back %s (pad still showing)" % (i + 1))
        adb("shell", "input", "keyevent", "KEYCODE_BACK")
        time.sleep(1)
    raw = adb_out("shell", "cat", "/data/local/tmp/ui.xml") if False else adb_out("shell", "uiautomator", "dump", "/data/local/tmp/ui.xml") or adb_out("shell", "cat", "/data/local/tmp/ui.xml")
    raw = adb_out("shell", "cat", "/data/local/tmp/ui.xml")
    tools_dir = Path(__file__).resolve().parent
    if "User PIN code" in raw:
        name = "restore_from_settings.py"
    else:
        name = "restore_fixture_pin.py"
    script = RUN_ROOT / "tools" / name
    if not script.is_file():
        script = tools_dir / name
    log("RESTORE using %s" % script)
    r = subprocess.run([sys.executable, str(script)], env=env, timeout=180)
    enabled = pin_enabled()
    log("RESTORE end rc=%s pinEnabled=%s %s" % (r.returncode, enabled, sgt()))
    return enabled == "true"

def run_pin18(fixture, p2):
    maestro("PIN-18-s1-remove-pad", """
- runFlow: ../../subflows/open_settings.yaml
""" + checkbox("User PIN code", True) + """
- tapOn: "User PIN code"
- extendedWaitUntil:
    visible: { id: "lockScreenText", text: "Enter current pin code" }
    timeout: 15000
    label: "Remove the fixture PIN on the visible pad"
- takeScreenshot: PIN-18-remove-fixture-pad
""")
    pin_enter(fixture, prompt="Enter current pin code")
    maestro("PIN-18-s2-set-pad",
            checkbox("User PIN code", False, wait=True) + """
- tapOn: "User PIN code"
- extendedWaitUntil:
    visible: { id: "lockScreenText", text: "Enter new pin code" }
    timeout: 15000
    label: "Set the throwaway PIN on the visible pad"
""")
    pin_enter(p2, prompt="Enter new pin code")
    maestro("PIN-18-s3-confirm-pad", """
- extendedWaitUntil:
    visible: { id: "lockScreenText", text: "Please Re-Enter Pin Code" }
    timeout: 15000
    label: "Confirm pad up (throwaway)"
""")
    pin_enter(p2, prompt="Please Re-Enter Pin Code")
    maestro("PIN-18-s4-remove-throwaway-pad", """
- extendedWaitUntil:
    notVisible: { id: "lockScreenText" }
    timeout: 15000
    label: "Both pads closed after the confirm"
""" + checkbox("User PIN code", True, wait=True) + """
- takeScreenshot: PIN-18-set
- tapOn: "User PIN code"
- extendedWaitUntil:
    visible: { id: "lockScreenText", text: "Enter current pin code" }
    timeout: 15000
    label: "Remove pad opens on the first tap (no ghost record)"
""")
    pin_enter(p2, prompt="Enter current pin code")
    maestro("PIN-18-s5-one-back",
            checkbox("User PIN code", False, wait=True) + """
- takeScreenshot: PIN-18-removed-same-visit
- back
- extendedWaitUntil:
    visible: { id: "fab" }
    timeout: 30000
    label: "ONE Back press left Settings"
""")
    maestro("PIN-18-s6-restore-set-pad", """
- runFlow: ../../subflows/open_settings.yaml
- tapOn: "User PIN code"
- extendedWaitUntil:
    visible: { id: "lockScreenText", text: "Enter new pin code" }
    timeout: 15000
    label: "Set the fixture PIN on the visible pad"
""")
    pin_enter(fixture, prompt="Enter new pin code")
    maestro("PIN-18-s7-restore-confirm-pad", """
- extendedWaitUntil:
    visible: { id: "lockScreenText", text: "Please Re-Enter Pin Code" }
    timeout: 15000
    label: "Confirm pad up (restore)"
""")
    pin_enter(fixture, prompt="Please Re-Enter Pin Code")
    maestro("PIN-18-s8-restored",
            checkbox("User PIN code", True, wait=True) + """
- takeScreenshot: PIN-18-restored
- runFlow: ../../subflows/home_basic.yaml
""")


def run_combo(p2, mismatch, current, scramble, haptic):
    s_lab = "on" if scramble else "off"
    h_lab = "on" if haptic else "off"
    tag = "s%s-h%s" % (s_lab, h_lab)
    maestro("PIN-MATRIX-%s-remove-pad" % tag,
            ensure_checkbox("Scramble PIN entry", scramble)
            + ensure_checkbox("Haptic Feedback", haptic) + """
- tapOn: "User PIN code"
- extendedWaitUntil:
    visible: { id: "lockScreenText", text: "Enter current pin code" }
    timeout: 15000
    label: "Remove pad (scramble %s, haptic %s)"
""" % (s_lab, h_lab))
    pin_enter(current, prompt="Enter current pin code")
    maestro("PIN-MATRIX-%s-mismatch-set-pad" % tag,
            checkbox("User PIN code", False, wait=True) + """
- tapOn: "User PIN code"
- extendedWaitUntil:
    visible: { id: "lockScreenText", text: "Enter new pin code" }
    timeout: 15000
    label: "Set pad for mismatch (scramble %s, haptic %s)"
""" % (s_lab, h_lab))
    pin_enter(p2, prompt="Enter new pin code")
    maestro("PIN-MATRIX-%s-mismatch-confirm-pad" % tag, """
- extendedWaitUntil:
    visible: { id: "lockScreenText", text: "Please Re-Enter Pin Code" }
    timeout: 15000
    label: "Confirm pad up for mismatch"
""")
    rec_remote = "/data/local/tmp/pin-mismatch-%s.mp4" % tag
    rec_local = str(RUN_ROOT / "evidence" / ("pin-mismatch-%s.mp4" % tag))
    rec = screenrecord_start(rec_remote, seconds=10)
    pin_enter(mismatch, prompt="Please Re-Enter Pin Code", expect_toast="Pins are not the same")
    time.sleep(1.2)  # leave the LENGTH_SHORT toast on screen for the recording
    screenrecord_stop(rec, rec_remote, rec_local)
    maestro("PIN-MATRIX-%s-mismatch-still-open" % tag, """
- assertVisible:
    id: "lockScreenText"
    text: "Please Re-Enter Pin Code"
    label: "Confirm pad still open after the mismatch"
""" + checkbox("User PIN code", False) + """
- takeScreenshot: PIN-MATRIX-%s-mismatch
""" % tag)
    pin_enter(p2, prompt="Please Re-Enter Pin Code", clear_first=True)
    maestro("PIN-MATRIX-%s-lock" % tag, """
- extendedWaitUntil:
    notVisible: { id: "lockScreenText" }
    timeout: 15000
    label: "Both pads closed after the matching confirm"
""" + checkbox("User PIN code", True, wait=True) + """
- takeScreenshot: PIN-MATRIX-%s-set
- runFlow: ../../subflows/lock.yaml
- assertVisible: { id: "lockScreenText" }
- takeScreenshot: PIN-MATRIX-%s-locked
""" % (tag, tag))
    pin_enter(p2, prompt="")
    # One Back only when the Connect/Community sheet is actually covering,
    # detected by its own id (connect_dojo / browse_community_dojos). Never
    # Back because Home body copy says "Power Sentinel with your Dojo".
    time.sleep(2)
    adb("shell", "uiautomator", "dump", "/data/local/tmp/ui.xml")
    raw = adb_out("shell", "cat", "/data/local/tmp/ui.xml")
    if connect_community_sheet_covering(raw):
        log("post-unlock: dismissing Connect/Community sheet with one Back (id)")
        adb("shell", "input", "keyevent", "KEYCODE_BACK")
        time.sleep(1.5)
    maestro("PIN-MATRIX-%s-unlocked-settings" % tag, """
- waitForAnimationToEnd: { timeout: 3000 }
- runFlow:
    when:
      visible: { id: "connect_dojo" }
    commands:
      - back
      - waitForAnimationToEnd: { timeout: 3000 }
- extendedWaitUntil:
    visible: { id: "fab" }
    timeout: 60000
    label: "Unlocked after set (scramble %s, haptic %s)"
- runFlow: ../../subflows/open_settings.yaml
""" % (s_lab, h_lab)
            + checkbox("User PIN code", True)
            + checkbox("Scramble PIN entry", scramble)
            + checkbox("Haptic Feedback", haptic) + """
- takeScreenshot: PIN-MATRIX-%s-settings
""" % tag)


def run_matrix(fixture, p2, mismatch):
    maestro("PIN-MATRIX-s0-open", """
- runFlow: ../../subflows/open_settings.yaml
""" + checkbox("User PIN code", True) + """
- takeScreenshot: PIN-MATRIX-start
""")
    current = fixture
    for scramble, haptic in ((False, False), (False, True), (True, False), (True, True)):
        run_combo(p2, mismatch, current, scramble, haptic)
        current = p2
    maestro("PIN-MATRIX-restore-remove-pad", """
- tapOn: "User PIN code"
- extendedWaitUntil:
    visible: { id: "lockScreenText", text: "Enter current pin code" }
    timeout: 15000
    label: "Remove throwaway before fixture restore"
""")
    pin_enter(current, prompt="Enter current pin code")
    maestro("PIN-MATRIX-restore-set-pad",
            checkbox("User PIN code", False, wait=True) + """
- tapOn: "User PIN code"
- extendedWaitUntil:
    visible: { id: "lockScreenText", text: "Enter new pin code" }
    timeout: 15000
    label: "Set the fixture PIN on the visible pad"
""")
    pin_enter(fixture, prompt="Enter new pin code")
    maestro("PIN-MATRIX-restore-confirm-pad", """
- extendedWaitUntil:
    visible: { id: "lockScreenText", text: "Please Re-Enter Pin Code" }
    timeout: 15000
    label: "Confirm pad up (fixture restore)"
""")
    pin_enter(fixture, prompt="Please Re-Enter Pin Code")
    maestro("PIN-MATRIX-restored",
            checkbox("User PIN code", True, wait=True)
            + ensure_checkbox("Scramble PIN entry", True)
            + ensure_checkbox("Haptic Feedback", False) + """
- takeScreenshot: PIN-MATRIX-restored
- runFlow: ../../subflows/home_basic.yaml
""")


def main():
    which = (sys.argv[1] if len(sys.argv) > 1 else "all").lower()
    log("PIN_SPLIT start which=%s pinEnabled=%s %s" % (which, pin_enabled(), sgt()))
    r = subprocess.run(["pgrep", "-af", "maestro.cli.AppKt"], capture_output=True, text=True)
    if r.stdout and "maestro.cli.AppKt" in r.stdout:
        log("FAIL: Maestro is still running; will not call /pin/enter")
        return 2
    fixture = load_fixture_pin()
    p2, mismatch = throwaway_and_mismatch(fixture)
    failed = None
    try:
        if which in ("pin-18", "pin18", "all"):
            log("PIN-18 begin %s" % sgt())
            run_pin18(fixture, p2)
            enabled = pin_enabled()
            log("PIN-18 pinEnabled_after=%s %s" % (enabled, sgt()))
            if enabled != "true":
                raise RuntimeError("PIN-18 ended with pinEnabled=%s" % enabled)
            log("PIN-18 OK %s" % sgt())
        if which in ("son-hon", "son_hon"):
            log("PIN-MATRIX son-hon only begin %s" % sgt())
            maestro("PIN-MATRIX-s0-open", """
- runFlow: ../../subflows/open_settings.yaml
""" + checkbox("User PIN code", True) + """
- takeScreenshot: PIN-MATRIX-start
""")
            run_combo(p2, mismatch, fixture, True, True)
            # restore fixture after the single combo
            maestro("PIN-MATRIX-restore-remove-pad", """
- tapOn: "User PIN code"
- extendedWaitUntil:
    visible: { id: "lockScreenText", text: "Enter current pin code" }
    timeout: 15000
    label: "Remove throwaway before fixture restore"
""")
            pin_enter(p2, prompt="Enter current pin code")
            maestro("PIN-MATRIX-restore-set-pad",
                    checkbox("User PIN code", False, wait=True) + """
- tapOn: "User PIN code"
- extendedWaitUntil:
    visible: { id: "lockScreenText", text: "Enter new pin code" }
    timeout: 15000
    label: "Set the fixture PIN on the visible pad"
""")
            pin_enter(fixture, prompt="Enter new pin code")
            maestro("PIN-MATRIX-restore-confirm-pad", """
- extendedWaitUntil:
    visible: { id: "lockScreenText", text: "Please Re-Enter Pin Code" }
    timeout: 15000
    label: "Confirm pad up (fixture restore)"
""")
            pin_enter(fixture, prompt="Please Re-Enter Pin Code")
            maestro("PIN-MATRIX-restored",
                    checkbox("User PIN code", True, wait=True)
                    + ensure_checkbox("Scramble PIN entry", True)
                    + ensure_checkbox("Haptic Feedback", False) + """
- takeScreenshot: PIN-MATRIX-restored
- runFlow: ../../subflows/home_basic.yaml
""")
            enabled = pin_enabled()
            log("PIN-MATRIX son-hon pinEnabled_after=%s %s" % (enabled, sgt()))
            if enabled != "true":
                raise RuntimeError("PIN-MATRIX son-hon ended with pinEnabled=%s" % enabled)
            log("PIN-MATRIX son-hon OK %s" % sgt())
        if which in ("pin-matrix", "matrix", "all"):
            log("PIN-MATRIX begin %s" % sgt())
            run_matrix(fixture, p2, mismatch)
            enabled = pin_enabled()
            log("PIN-MATRIX pinEnabled_after=%s %s" % (enabled, sgt()))
            if enabled != "true":
                raise RuntimeError("PIN-MATRIX ended with pinEnabled=%s" % enabled)
            log("PIN-MATRIX OK %s" % sgt())
    except Exception as e:
        failed = e
        log("PIN_SPLIT failed: %s" % e)
        traceback.print_exc()
    finally:
        fixture = ""
        p2 = ""
        mismatch = ""
    enabled = pin_enabled()
    if enabled != "true":
        log("pinEnabled is %s; attempting fixture restore" % enabled)
        if not restore_fixture():
            log("PIN_SPLIT FAIL restore did not set pinEnabled=true %s" % sgt())
            return 2
    else:
        # pinEnabled true may still be the throwaway from a mid-MATRIX set.
        # Re-apply the fixture whenever MATRIX ran, so later suite unlocks work.
        if which in ("pin-matrix", "matrix", "all", "son-hon", "son_hon"):
            script = RUN_ROOT / "tools/restore_throwaway_to_fixture.py"
            if script.exists():
                log("pinEnabled=true; running throwaway-to-fixture restore to be safe %s" % sgt())
                env = os.environ.copy()
                env["HELPER"] = HELPER
                r = subprocess.run([sys.executable, str(script)], env=env, timeout=180)
                log("throwaway-to-fixture rc=%s pinEnabled=%s %s" % (r.returncode, pin_enabled(), sgt()))
                if pin_enabled() != "true":
                    log("PIN_SPLIT FAIL fixture restore left pinEnabled unset %s" % sgt())
                    return 2
            else:
                log("pinEnabled=true (throwaway-to-fixture script missing) %s" % sgt())
        else:
            log("pinEnabled=true (no restore needed) %s" % sgt())
    if failed:
        log("PIN_SPLIT FAIL after restore pinEnabled=%s %s" % (pin_enabled(), sgt()))
        return 1
    log("PIN_SPLIT OK pinEnabled=%s %s" % (pin_enabled(), sgt()))
    return 0


if __name__ == "__main__":
    sys.exit(main())
