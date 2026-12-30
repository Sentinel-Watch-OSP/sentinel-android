#!/usr/bin/env python3
"""Restore the suite fixture PIN while Maestro is not running. Never prints the PIN."""
import json, os, re, sys, time, subprocess
from pathlib import Path
from datetime import datetime
from zoneinfo import ZoneInfo
import urllib.request

os.environ.setdefault('ANDROID_SERIAL', 'emulator-5556')
PKG = 'com.samourai.sentinel.staging'
PREF = f'/data/data/{PKG}/shared_prefs/{PKG}_preferences.xml'
HELPER = os.environ.get('HELPER', 'http://127.0.0.1:8977')

def sgt():
    return datetime.now(ZoneInfo('Asia/Singapore')).strftime('%F %T %Z')

def log(m):
    print(m, flush=True)

def adb(*a, timeout=60):
    return subprocess.run(['adb', '-s', os.environ['ANDROID_SERIAL'], *a],
                          capture_output=True, timeout=timeout)

def adb_out(*a, timeout=60):
    r = adb(*a, timeout=timeout)
    return (r.stdout or b'').decode('utf-8', 'replace').replace('\r', '')

def ui_xml():
    adb('shell', 'uiautomator', 'dump', '/data/local/tmp/ui.xml')
    return adb_out('shell', 'cat', '/data/local/tmp/ui.xml')

def nodes(xml):
    return re.findall(r'<node [^>]*>', xml)

def bounds_of(n):
    m = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', n)
    if not m:
        return None
    return tuple(int(x) for x in m.groups())

def tap_bounds(b):
    x = (b[0] + b[2]) // 2
    y = (b[1] + b[3]) // 2
    adb('shell', 'input', 'tap', str(x), str(y))
    return True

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

def tap_id(short):
    xml = ui_xml()
    for n in nodes(xml):
        rid = re.search(r'resource-id="([^"]*)"', n)
        if not rid:
            continue
        if rid.group(1).endswith('/' + short) or rid.group(1) == short:
            b = bounds_of(n)
            if b and b[2] > b[0] and b[3] > b[1]:
                return tap_bounds(b)
    return False

def has_text(needle):
    xml = ui_xml()
    return needle in xml

def pin_enabled():
    xml = adb_out('shell', 'cat', PREF)
    m = re.search(r'name="pinEnabled"\s+value="([^"]*)"', xml)
    return m.group(1) if m else 'MISSING'

def load_pin():
    secrets = Path(os.environ.get('SENTINEL_SECRETS_FILE', str(Path.home() / 'secret/sentinel.env')))
    for line in secrets.read_text().splitlines():
        if line.startswith('SENTINEL_PIN='):
            return line.split('=', 1)[1]
    return None

def pin_enter(pin, prompt):
    body = json.dumps({'pin': pin, 'confirm': True, 'prompt': prompt}).encode()
    req = urllib.request.Request(HELPER + '/pin/enter', data=body,
                                 headers={'Content-Type': 'application/json'}, method='POST')
    with urllib.request.urlopen(req, timeout=30) as r:
        data = json.loads(r.read().decode())
    # never log tapped digits or the pin
    return bool(data.get('ok')), data.get('error') or '', data.get('pads'), data.get('prompt') or ''

def main():
    log('RESTORE_FIXTURE_PIN start ' + sgt())
    adb('root')
    time.sleep(0.5)
    pin = load_pin()
    if not pin:
        log('FAIL: SENTINEL_PIN missing')
        return 2
    log('pinEnabled_before=' + pin_enabled())
    # Home should already be showing (no lock)
    if has_text('lockScreenText') or has_text('Enter pin code'):
        log('FAIL: lock screen is showing; will not guess a PIN here')
        pin = None
        return 2
    if not tap_id('toolbarIcon'):
        log('FAIL: toolbarIcon not tapped')
        pin = None
        return 2
    time.sleep(1)
    if not tap_text('Settings', contains=True):
        log('FAIL: Settings not tapped')
        pin = None
        return 2
    time.sleep(2)
    if has_text('Enter pin code') or has_text('lockScreenText'):
        log('FAIL: unexpected lock after opening Settings')
        pin = None
        return 2
    if not tap_text('User PIN code'):
        log('FAIL: User PIN code row not tapped')
        pin = None
        return 2
    time.sleep(1.5)
    if not has_text('Enter new pin code'):
        log('FAIL: set pad did not open (prompt not Enter new pin code)')
        pin = None
        return 2
    ok, err, pads, prompt = pin_enter(pin, 'Enter new pin code')
    log('set_pad ok=%s pads=%s prompt_match=%s err=%s' % (ok, pads, bool(prompt), 'none' if not err else 'present'))
    if not ok:
        pin = None
        return 2
    time.sleep(1.5)
    if not has_text('Please Re-Enter Pin Code'):
        log('FAIL: confirm pad did not open')
        pin = None
        return 2
    ok, err, pads, prompt = pin_enter(pin, 'Please Re-Enter Pin Code')
    log('confirm_pad ok=%s pads=%s prompt_match=%s err=%s' % (ok, pads, bool(prompt), 'none' if not err else 'present'))
    pin = None
    if not ok:
        return 2
    time.sleep(2)
    enabled = pin_enabled()
    log('pinEnabled_after=' + enabled)
    log('RESTORE_FIXTURE_PIN ' + ('OK' if enabled == 'true' else 'FAIL') + ' ' + sgt())
    return 0 if enabled == 'true' else 2

if __name__ == '__main__':
    sys.exit(main())
