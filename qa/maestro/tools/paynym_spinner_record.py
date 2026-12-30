#!/usr/bin/env python3
"""After PAYNYM-SPINNER-NAV leaves the pre-pair dialog open, record the
screen and tap View on PayNym without Maestro holding the UI. Never PAIR.
"""
import os, re, sys, time, subprocess
from datetime import datetime
from pathlib import Path
from zoneinfo import ZoneInfo

os.environ.setdefault("ANDROID_SERIAL", "emulator-5556")
SERIAL = os.environ["ANDROID_SERIAL"]
_qa_home = Path(os.environ.get("SENTINEL_QA_HOME", str(Path.home() / ".sentinel-qa")))
RUN_ROOT = Path(os.environ.get("FIXES_RUN_ROOT", str(_qa_home)))
REMOTE = "/data/local/tmp/paynym-spinner.mp4"
LOCAL = RUN_ROOT / "evidence" / "paynym-spinner.mp4"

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

def tap_id(short):
    xml = ui_xml()
    for n in nodes(xml):
        rid = re.search(r'resource-id="([^"]*)"', n)
        if not rid:
            continue
        if rid.group(1).endswith("/" + short) or rid.group(1) == short:
            b = bounds_of(n)
            if b and b[2] > b[0] and b[3] > b[1]:
                x = (b[0] + b[2]) // 2
                y = (b[1] + b[3]) // 2
                adb("shell", "input", "tap", str(x), str(y))
                return True, (x, y)
    return False, None

def tap_text(needle):
    xml = ui_xml()
    for n in nodes(xml):
        m = re.search(r'text="([^"]*)"', n)
        if not m:
            continue
        if needle.lower() in m.group(1).lower():
            b = bounds_of(n)
            if b and b[2] > b[0] and b[3] > b[1]:
                x = (b[0] + b[2]) // 2
                y = (b[1] + b[3]) // 2
                adb("shell", "input", "tap", str(x), str(y))
                return True
    return False

def has_id(short):
    xml = ui_xml()
    return ("/" + short + '"') in xml or ('resource-id="%s"' % short) in xml

def has_text(needle):
    return needle in ui_xml()

def main():
    log("PAYNYM_SPINNER_RECORD start " + sgt())
    xml = ui_xml()
    if "Connect this Dojo?" not in xml or "View on PayNym" not in xml:
        log("FAIL: pre-pair dialog not visible")
        return 2
    if has_id("dojoPairingSignerLinkProgress"):
        log("NOTE: spinner id already in tree before tap (check visibility later)")
    adb("shell", "rm", "-f", REMOTE)
    rec = subprocess.Popen(
        ["adb", "-s", SERIAL, "shell", "screenrecord", "--time-limit", "10", "--bit-rate", "8000000", REMOTE],
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
    )
    time.sleep(0.4)
    ok, xy = tap_id("dojoPairingSignerLink")
    log("tapped View on PayNym ok=%s at=%s %s" % (ok, xy, sgt()))
    if not ok:
        rec.terminate()
        return 2
    # Also run a fast screencap loop for ~3s as a second channel
    capdir = "/data/local/tmp/paynym-caps"
    adb("shell", "rm", "-rf", capdir)
    adb("shell", "mkdir", "-p", capdir)
    # One `adb shell` argument so adb does not split `sh -c` and leave
    # `$i` empty on the device (`[: 12: unexpected operator` under Android sh).
    # POSIX only: quoted test, `expr` instead of `$((...))` / bash `[[`.
    loop_script = (
        "i=0; while [ \"$i\" -lt 12 ]; do "
        "screencap -p " + capdir + "/cap-$i.png; "
        "i=`expr \"$i\" + 1`; "
        "done"
    )
    loop = subprocess.Popen(["adb", "-s", SERIAL, "shell", loop_script])
    time.sleep(4.0)
    if rec.poll() is None:
        rec.terminate()
        try:
            rec.wait(timeout=6)
        except subprocess.TimeoutExpired:
            rec.kill()
    try:
        loop.wait(timeout=8)
    except subprocess.TimeoutExpired:
        loop.kill()
    time.sleep(0.5)
    LOCAL.parent.mkdir(parents=True, exist_ok=True)
    adb("pull", REMOTE, str(LOCAL), timeout=30)
    log("video size=%s exists=%s" % (LOCAL.stat().st_size if LOCAL.exists() else 0, LOCAL.exists()))
    cap_local = LOCAL.parent / "paynym-spinner-caps"
    cap_local.mkdir(parents=True, exist_ok=True)
    adb("pull", capdir, str(cap_local), timeout=30)
    ncap = len(list(cap_local.rglob("*.png")))
    log("screencaps pulled=%s" % ncap)
    # After lookup: spinner should be gone; inline error or page may be visible
    xml = ui_xml()
    spinner = has_id("dojoPairingSignerLinkProgress")
    err = "No PayNym page to open" in xml
    log("after_lookup spinner_id_in_tree=%s inline_error=%s" % (spinner, err))
    # Dismiss Don't pair, never PAIR
    if not tap_text("DON'T PAIR") and not tap_text("Don't pair"):
        log("WARN: Don't pair not tapped")
        adb("shell", "input", "keyevent", "KEYCODE_BACK")
    else:
        log("Don't pair tapped")
    time.sleep(1)
    log("PAYNYM_SPINNER_RECORD end " + sgt())
    return 0 if LOCAL.exists() and LOCAL.stat().st_size > 1000 else 2

if __name__ == "__main__":
    sys.exit(main())
