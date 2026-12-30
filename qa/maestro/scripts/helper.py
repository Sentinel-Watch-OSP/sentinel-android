#!/usr/bin/env python3
"""Tiny localhost helper for the Maestro suite (Maestro's setClipboard only feeds pasteText,
it does not set the Android clipboard the app reads). Uses the emulator's gRPC controller.
Endpoints (127.0.0.1 only):
  POST /clip/set      body = text      -> sets the device clipboard
  POST /clip/equals   body = expected  -> {"equal": bool, "len": n}
  GET  /clip/info                       -> {"len": n, "prefix": first 10 chars}
  GET  /stamp/set?NAME   /stamp/age?NAME     -> remember a time / seconds since it (-1 = never)
  GET  /qr/screen                       -> {"texts": [...]} QR codes on screen (public prefixes only)
  GET  /health
  POST /field/clear                 -> MOVE_END + DEL on the focused EditText (no text is logged)
  POST /pin/enter                   -> tap digits on the visible, top-most PIN pad only
  GET  /logcat/mark                 -> remember a logcat cursor
  POST /toast/wait                  -> {"text", "timeout_s"} -> {"seen": bool}
  POST /wait/any                    -> {"toast", "text", "timeout_s"} -> {"ok", "which": toast|text}
  POST /ui/bounds                   -> {"ids": ["feeSlider", ...]} -> bounds and centers
  POST /swipe/along                 -> swipe along an element's own bounds; logs vs other ids
  POST /sleep                       -> {"seconds"} (max 1200, for SENDMAX-EXPIRED)
  POST /compose/safe-double-tap     -> double-tap composeBtn without ever tapping Broadcast
  POST /rob11/try                   -> one ROB-11-REPEAT try (screenshots + filtered logcat)
  POST /screencap                   -> {"path"} save a png
  POST /logcat/save                 -> filtered slice since /logcat/mark
Never returns the full clipboard, so nothing sensitive lands in Maestro's logs.
/pin/enter may echo the suite fixture / throwaway PIN in the JSON (tapped digits)
so the flow can assert what was entered; it does not log a user PIN.
Env: GRPC_ADDR (default 127.0.0.1:8554), HELPER_PORT (default 8977)."""
import os, sys, json, grpc, time, subprocess, tempfile, re, xml.etree.ElementTree as ET
STAMPS = {}
LOG_MARK = {'lines': []}
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
sys.path.insert(0, os.environ.get('GRPC_STUB_DIR', os.path.expanduser('~/.sentinel-qa/grpcstub')))
import emulator_controller_pb2 as pb, emulator_controller_pb2_grpc as g
from google.protobuf import empty_pb2
stub = g.EmulatorControllerStub(grpc.insecure_channel(os.environ.get('GRPC_ADDR', '127.0.0.1:8554'), options=[('grpc.max_receive_message_length', 64 << 20)]))

UIDUMP = '/data/local/tmp/sentinel-pin-uidump.xml'
KEY_IDS = set('ta tb tc td te tf tg th ti tj'.split())


def _adb():
    android_home = os.environ.get('ANDROID_HOME') or os.environ.get('ANDROID_SDK_ROOT') or ''
    adb = os.environ.get('ADB') or (os.path.join(android_home, 'platform-tools', 'adb') if android_home else 'adb')
    dev = os.environ.get('DEVICE', 'emulator-5556')
    return [adb, '-s', dev]


def field_clear(n=240, passes=2):
    # Tapping a multiline EditText often leaves the cursor at the start, so Maestro
    # eraseText (KEYCODE_DEL) is a no-op. MOVE_END then backspace actually clears it.
    # Do two passes: a single adb keyevent burst can drop events, and a first pass
    # of this helper left a short digit suffix (then inputText prepended the new name).
    cmd = _adb()
    for _ in range(int(passes)):
        r = subprocess.run(cmd + ['shell', 'input', 'keyevent', '123'], capture_output=True, timeout=10)
        if r.returncode != 0:
            return False
        time.sleep(0.15)
        # KEYCODE_DEL=67; smaller batches + a short pause so events are not dropped
        left = int(n)
        while left > 0:
            batch = min(left, 40)
            r = subprocess.run(cmd + ['shell', 'input', 'keyevent'] + ['67'] * batch, capture_output=True, timeout=30)
            if r.returncode != 0:
                return False
            time.sleep(0.15)
            left -= batch
    return True


def _short_id(elem):
    rid = elem.get('resource-id') or ''
    return rid.rsplit('/', 1)[-1] if rid else ''


def _bounds(elem):
    m = re.match(r'\[(\d+),(\d+)\]\[(\d+),(\d+)\]', elem.get('bounds') or '')
    if not m:
        return None
    x1, y1, x2, y2 = map(int, m.groups())
    return (x1, y1, x2, y2)


def _center(b):
    return ((b[0] + b[2]) // 2, (b[1] + b[3]) // 2)


def ui_dump():
    last = None
    for _ in range(6):
        r = subprocess.run(_adb() + ['shell', 'uiautomator', 'dump', UIDUMP],
                           capture_output=True, timeout=25)
        last = r
        if r.returncode == 0:
            r2 = subprocess.run(_adb() + ['shell', 'cat', UIDUMP],
                                capture_output=True, timeout=15)
            if r2.returncode == 0 and r2.stdout:
                return r2.stdout
        time.sleep(0.4)
    err = (last.stderr if last is not None else b'')[:200]
    raise RuntimeError('uidump failed: ' + err.decode('utf-8', 'replace'))


def _pads_from_xml(raw):
    """Each LockScreenDialog is one pad: lockScreenText + pinEntryView + mask.

    PURPOSE_CONFIRM is added on top of PURPOSE_SET without dismissing it
    (MainSettingsFragment.showPinDialog / onPinEntered), so two full pads
    stay in the tree with the same on-screen bounds. Always pick the last
    matching pad (the top-most / most recently added one), optionally
    filtered by the prompt text.
    """
    if isinstance(raw, bytes):
        raw = raw.decode('utf-8', 'replace')
    # uiautomator sometimes prefixes "UI hierchary dumped to: ..."
    start = raw.find('<')
    if start < 0:
        return []
    root = ET.fromstring(raw[start:])
    pads = []

    def walk(elem):
        children = list(elem)
        shorts = [_short_id(c) for c in children]
        if 'pinEntryView' in shorts:
            pad = {
                'prompt': '',
                'keys': {},
                'mask_children': 0,
                'confirm': None,
                'back': None,
            }
            for c in children:
                s = _short_id(c)
                if s == 'lockScreenText':
                    pad['prompt'] = c.get('text') or ''
                elif s == 'pinEntryMaskLayout':
                    pad['mask_children'] = sum(
                        1 for m in c.iter() if (m.get('class') or '').endswith('ImageView'))
                elif s == 'pinEntryView':
                    for k in c.iter():
                        ks = _short_id(k)
                        text = k.get('text') or ''
                        b = _bounds(k)
                        cls = k.get('class') or ''
                        if b and text in '0123456789' and (
                                ks in KEY_IDS or cls.endswith('Button')):
                            pad['keys'][text] = b
                        if b and ks == 'tconfirm':
                            pad['confirm'] = b
                        if b and ks == 'tback':
                            pad['back'] = b
            pads.append(pad)
        for c in children:
            walk(c)

    walk(root)
    return pads


def choose_pad(pads, prompt=''):
    if not pads:
        return None
    if prompt:
        matches = [p for p in pads if p.get('prompt') == prompt or prompt in (p.get('prompt') or '')]
        if matches:
            return matches[-1]
        return None
    return pads[-1]


def _tap_bounds(b):
    x, y = _center(b)
    r = subprocess.run(_adb() + ['shell', 'input', 'tap', str(x), str(y)],
                       capture_output=True, timeout=10)
    return r.returncode == 0


def _long_press_bounds(b, ms=800):
    x, y = _center(b)
    r = subprocess.run(_adb() + ['shell', 'input', 'swipe',
                                 str(x), str(y), str(x), str(y), str(int(ms))],
                       capture_output=True, timeout=15)
    return r.returncode == 0


def logcat_lines(n=500):
    r = subprocess.run(_adb() + ['logcat', '-d', '-t', str(n)],
                       capture_output=True, text=True, errors='replace', timeout=20)
    return r.stdout.splitlines() if r.returncode == 0 else []


def mark_logcat():
    LOG_MARK['lines'] = logcat_lines()
    LOG_MARK['t'] = time.time()


def logcat_new():
    now = logcat_lines()
    old = LOG_MARK.get('lines') or []
    if old:
        last = old[-1]
        # last line may appear more than once; use the last occurrence
        try:
            idx = len(now) - 1 - now[::-1].index(last)
            return now[idx + 1:]
        except ValueError:
            olds = set(old)
            return [ln for ln in now if ln not in olds]
    return now


def wait_toast(text, timeout_s=8):
    deadline = time.time() + float(timeout_s)
    while True:
        if any(text in ln for ln in logcat_new()):
            return True
        if time.time() >= deadline:
            return False
        time.sleep(0.25)



def _ui_root(raw=None):
    if raw is None:
        raw = ui_dump()
    if isinstance(raw, bytes):
        raw = raw.decode('utf-8', 'replace')
    start = raw.find('<')
    if start < 0:
        return None, raw
    try:
        return ET.fromstring(raw[start:]), raw
    except ET.ParseError:
        return None, raw


def ui_has_text(needle, exact=False):
    if not needle:
        return False
    try:
        root, raw = _ui_root()
    except Exception:
        return False
    if root is None:
        return (not exact) and needle in raw
    for elem in root.iter():
        text = elem.get('text') or ''
        if exact and text == needle:
            return True
        if not exact and needle in text:
            return True
    return False


def ui_has_id(short_id):
    if not short_id:
        return False
    try:
        root, raw = _ui_root()
    except Exception:
        return False
    if root is None:
        return short_id in raw
    for elem in root.iter():
        rid = elem.get('resource-id') or ''
        if rid == short_id or rid.endswith('/' + short_id):
            return True
    return False


def _as_str_list(value):
    if value is None or value == '':
        return []
    if isinstance(value, (list, tuple)):
        return [str(x) for x in value if x]
    return [str(value)]


def wait_any(toast='', text='', element_id='', timeout_s=40, exact_text=True, texts=None, ids=None):
    """Wait for a logcat toast, an exact UI text, and/or a resource-id.

    text is matched as a whole node (not a substring) so 'PayNym' does not
    hit the still-showing 'View on PayNym' button on the pre-pair dialog.
    texts / ids accept several candidates; the first match wins.
    """
    toast_needles = _as_str_list(toast)
    text_needles = _as_str_list(texts) + _as_str_list(text)
    id_needles = _as_str_list(ids) + _as_str_list(element_id)
    mark_logcat()
    deadline = time.time() + float(timeout_s)
    while True:
        if toast_needles:
            lines = logcat_new()
            for needle in toast_needles:
                if any(needle in ln for ln in lines):
                    return {'ok': True, 'which': 'toast', 'seen': True}
        for eid in id_needles:
            if ui_has_id(eid):
                return {'ok': True, 'which': 'id', 'seen': True, 'matched': eid}
        for needle in text_needles:
            if ui_has_text(needle, exact=exact_text):
                return {'ok': True, 'which': 'text', 'seen': True, 'matched': needle}
        if time.time() >= deadline:
            return {'ok': False, 'which': None, 'seen': False}
        time.sleep(0.35)

def wait_pads(prompt='', timeout_s=10):
    deadline = time.time() + float(timeout_s)
    last = []
    while True:
        last = _pads_from_xml(ui_dump())
        pad = choose_pad(last, prompt)
        if pad and pad['keys']:
            return last, pad
        if time.time() >= deadline:
            return last, pad
        time.sleep(0.3)


def pin_enter(pin, confirm=True, prompt='', clear_first=False, expect_toast=''):
    if not re.fullmatch(r'\d{5,8}', pin or ''):
        return {'ok': False, 'error': 'pin must be 5-8 digits', 'dots': 0, 'tapped': [], 'pads': 0}
    pads, pad = wait_pads(prompt, timeout_s=10)
    if pad is None or not pad['keys']:
        prompts = [p.get('prompt') for p in pads]
        return {'ok': False, 'error': 'no visible PIN pad' + (f' matching {prompt!r}' if prompt else '') + f' (pads={prompts})',
                'dots': 0, 'tapped': [], 'pads': len(pads), 'prompt': ''}
    if clear_first and pad.get('back'):
        _long_press_bounds(pad['back'])
        time.sleep(0.35)
        pads, pad = wait_pads(prompt, timeout_s=5)
        if pad is None:
            return {'ok': False, 'error': 'pad gone after clear', 'dots': 0, 'tapped': [], 'pads': len(pads), 'prompt': ''}
    tapped = []
    for d in pin:
        if d not in pad['keys']:
            return {'ok': False,
                    'error': f'digit not on chosen pad (keys={sorted(pad["keys"])}, prompt={pad["prompt"]!r})',
                    'dots': pad.get('mask_children') or 0, 'tapped': tapped,
                    'pads': len(pads), 'prompt': pad['prompt']}
        if not _tap_bounds(pad['keys'][d]):
            return {'ok': False, 'error': 'tap failed', 'dots': 0, 'tapped': tapped,
                    'pads': len(pads), 'prompt': pad['prompt']}
        tapped.append(d)
        time.sleep(0.18)
    time.sleep(0.25)
    pads, pad = wait_pads(prompt, timeout_s=4)
    dots = (pad or {}).get('mask_children') or 0
    if pad is None or dots != len(pin) or tapped != list(pin):
        return {'ok': False,
                'error': f'dot/entry mismatch: dots={dots} tapped={len(tapped)} expected={len(pin)}',
                'dots': dots, 'tapped': tapped, 'pads': len(pads),
                'prompt': (pad or {}).get('prompt') or ''}
    toast_seen = False
    if confirm:
        if expect_toast:
            mark_logcat()
        if not pad.get('confirm'):
            return {'ok': False, 'error': 'confirm key not on chosen pad (need 5+ digits)',
                    'dots': dots, 'tapped': tapped, 'pads': len(pads), 'prompt': pad['prompt']}
        if not _tap_bounds(pad['confirm']):
            return {'ok': False, 'error': 'confirm tap failed', 'dots': dots, 'tapped': tapped,
                    'pads': len(pads), 'prompt': pad['prompt']}
        if expect_toast:
            toast_seen = wait_toast(expect_toast, timeout_s=8)
    return {'ok': True, 'dots': dots, 'tapped': tapped, 'pads': len(pads),
            'prompt': pad['prompt'], 'confirmed': bool(confirm), 'toast_seen': toast_seen}


class H(BaseHTTPRequestHandler):

    def log_message(self, *a):  # no request logging (bodies never logged either)
        pass
    def _send(self, obj, code=200):
        b = json.dumps(obj).encode()
        self.send_response(code); self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(b))); self.end_headers(); self.wfile.write(b)
    def _body(self):
        n = int(self.headers.get('Content-Length') or 0)
        return self.rfile.read(n).decode('utf-8') if n else ''


    def do_GET(self):
        try:
            if self.path == '/health':
                return self._send({'ok': True})
            if self.path.startswith('/stamp/set?'):
                STAMPS[self.path.split('?', 1)[1]] = time.time(); return self._send({'ok': True})
            if self.path.startswith('/stamp/age?'):
                t = STAMPS.get(self.path.split('?', 1)[1]); return self._send({'age': -1 if t is None else int(time.time() - t)})
            if self.path == '/logcat/mark':
                mark_logcat(); return self._send({'ok': True})
            if self.path == '/qr/screen':
                r = stub.getScreenshot(pb.ImageFormat(format=pb.ImageFormat.PNG))
                with tempfile.NamedTemporaryFile(suffix='.png', delete=True) as f:
                    f.write(r.image); f.flush()
                    qr_py = os.environ.get('QR_PY') or sys.executable
                    res = subprocess.run([qr_py,
                                          os.path.join(os.path.dirname(os.path.abspath(__file__)), 'qr_decode.py'), f.name],
                                         capture_output=True, text=True, timeout=60)
                if res.returncode != 0:
                    return self._send({'error': 'qr_decode', 'texts': [], 'count': 0}, 500)
                texts = json.loads(res.stdout or '[]')
                pub = re.compile(r'^(bitcoin:|tb1|bc1|[mn2][1-9A-HJ-NP-Za-km-z]{25,}|[vtuxyz]pub)', re.I)
                return self._send({'texts': [t for t in texts if pub.match(t)], 'count': len(texts)})
            if self.path == '/clip/info':
                t = stub.getClipboard(empty_pb2.Empty()).text
                return self._send({'len': len(t), 'prefix': t[:10]})
            self._send({'error': 'not found'}, 404)
        except Exception as e:
            self._send({'error': type(e).__name__}, 500)
    def do_POST(self):
        try:
            body = self._body()
            if self.path == '/clip/set':
                stub.setClipboard(pb.ClipData(text=body)); return self._send({'ok': True, 'len': len(body)})
            if self.path == '/clip/equals':
                t = stub.getClipboard(empty_pb2.Empty()).text
                return self._send({'equal': t == body, 'len': len(t)})
            if self.path == '/field/clear':
                ok = field_clear()
                return self._send({'ok': ok}, 200 if ok else 500)
            if self.path == '/wait/any':
                try:
                    req = json.loads(body or '{}')
                except json.JSONDecodeError:
                    return self._send({'error': 'bad json'}, 400)
                result = wait_any(
                    toast=str(req.get('toast') or ''),
                    text=str(req.get('text') or ''),
                    element_id=str(req.get('id') or ''),
                    timeout_s=float(req.get('timeout_s') or 40),
                    exact_text=bool(req.get('exact_text', True)),
                    texts=req.get('texts') or [],
                    ids=req.get('ids') or [],
                )
                return self._send(result)
            if self.path == '/toast/wait':
                try:
                    req = json.loads(body or '{}')
                except json.JSONDecodeError:
                    return self._send({'error': 'bad json'}, 400)
                text = req.get('text') or ''
                if not text:
                    return self._send({'error': 'text required'}, 400)
                seen = wait_toast(text, timeout_s=float(req.get('timeout_s') or 8))
                return self._send({'seen': seen, 'ok': seen}, 200 if seen else 200)
            if self.path == '/pin/enter':
                try:
                    req = json.loads(body or '{}')
                except json.JSONDecodeError:
                    return self._send({'error': 'bad json'}, 400)
                result = pin_enter(
                    pin=str(req.get('pin') or ''),
                    confirm=bool(req.get('confirm', True)),
                    prompt=str(req.get('prompt') or ''),
                    clear_first=bool(req.get('clear_first')),
                    expect_toast=str(req.get('expect_toast') or ''),
                )
                return self._send(result, 200 if result.get('ok') else 400)
            if self.path == '/ui/bounds':
                try:
                    req = json.loads(body or '{}')
                except json.JSONDecodeError:
                    return self._send({'error': 'bad json'}, 400)
                ids = req.get('ids') or []
                if req.get('id'):
                    ids = list(ids) + [req.get('id')]
                return self._send({'ok': True, 'elements': _elem_bounds_map(ids)})
            if self.path == '/swipe/along':
                try:
                    req = json.loads(body or '{}')
                except json.JSONDecodeError:
                    return self._send({'error': 'bad json'}, 400)
                eid = str(req.get('id') or '')
                if not eid:
                    return self._send({'error': 'id required'}, 400)
                result = swipe_along(
                    eid,
                    start_frac=float(req.get('start_frac', 0.85)),
                    end_frac=float(req.get('end_frac', 0.15)),
                    duration_ms=int(req.get('duration_ms') or 1500),
                    log_ids=req.get('log_ids') or ['coinControlBtn', 'coinControlRow'],
                )
                return self._send(result, 200 if result.get('ok') else 400)
            if self.path == '/sleep':
                try:
                    req = json.loads(body or '{}')
                except json.JSONDecodeError:
                    return self._send({'error': 'bad json'}, 400)
                seconds = min(max(0.0, float(req.get('seconds') or 0)), 1200.0)
                end = time.time() + seconds
                while time.time() < end:
                    time.sleep(min(1.0, end - time.time()))
                return self._send({'ok': True, 'slept': seconds})
            if self.path == '/screencap':
                try:
                    req = json.loads(body or '{}')
                except json.JSONDecodeError:
                    return self._send({'error': 'bad json'}, 400)
                path = str(req.get('path') or '')
                if not path:
                    return self._send({'error': 'path required'}, 400)
                ok = _screencap(path)
                return self._send({'ok': ok, 'path': path}, 200 if ok else 500)
            if self.path == '/logcat/save':
                try:
                    req = json.loads(body or '{}')
                except json.JSONDecodeError:
                    return self._send({'error': 'bad json'}, 400)
                lines = _filter_logcat(logcat_new())
                path = str(req.get('path') or '')
                if path:
                    os.makedirs(os.path.dirname(os.path.abspath(path)) or '.', exist_ok=True)
                    open(path, "w").write("\n".join(lines) + ("\n" if lines else ""))
                return self._send({'ok': True, 'lines': len(lines), 'path': path or None})
            if self.path == '/compose/safe-double-tap':
                try:
                    req = json.loads(body or '{}')
                except json.JSONDecodeError:
                    return self._send({'error': 'bad json'}, 400)
                result = safe_compose_double_tap(gap_ms=float(req.get('gap_ms') or 80))
                return self._send(result, 200 if result.get('ok') else 400)
            if self.path == '/rob11/try':
                try:
                    req = json.loads(body or '{}')
                except json.JSONDecodeError:
                    return self._send({'error': 'bad json'}, 400)
                ev = str(req.get('evidence_dir') or os.environ.get('ROB11_EVIDENCE_DIR') or '/tmp/rob11-repeat')
                result = rob11_try(
                    variant=str(req.get('variant') or 'immediate'),
                    index=int(req.get('index') or 1),
                    evidence_dir=ev,
                    back_delay_s=float(req.get('back_delay_s') if req.get('back_delay_s') is not None else (0.1 if str(req.get('variant') or '') != 'delayed' else 1.0)),
                )
                report = os.path.join(ev, 'ROB-11-REPEAT-report.jsonl')
                with open(report, 'a') as f:
                    rec = {k: v for k, v in result.items() if k != 'logcat'}
                    rec['logcat_lines'] = len(result.get('logcat') or [])
                    f.write(json.dumps(rec) + chr(10))
                log_path = os.path.join(ev, 'ROB-11-REPEAT-%s-%02d.logcat.txt' % (result['variant'], result['index']))
                open(log_path, 'w').write(chr(10).join(result.get('logcat') or []) + chr(10))
                result['logcat_path'] = log_path
                result['report_path'] = report
                return self._send(result)
            self._send({'error': 'not found'}, 404)
        except Exception as e:
            self._send({'error': type(e).__name__}, 500)

def _elem_bounds_map(ids):
    """Last on-screen bounds for each short resource-id."""
    wanted = [i for i in (ids or []) if i]
    out = {i: None for i in wanted}
    try:
        root, raw = _ui_root()
    except Exception:
        return out
    if root is None:
        return out
    for elem in root.iter():
        sid = _short_id(elem)
        if sid in out:
            b = _bounds(elem)
            if b:
                out[sid] = {
                    'left': b[0], 'top': b[1], 'right': b[2], 'bottom': b[3],
                    'cx': (b[0] + b[2]) // 2, 'cy': (b[1] + b[3]) // 2,
                    'w': b[2] - b[0], 'h': b[3] - b[1],
                    'bounds': list(b),
                }
    return out


def _point_in(b, x, y):
    if not b:
        return False
    return b['left'] <= x <= b['right'] and b['top'] <= y <= b['bottom']


def _boxes_overlap(a, b, margin=0):
    if not a or not b:
        return False
    return not (a['right'] + margin < b['left'] or b['right'] + margin < a['left']
                or a['bottom'] + margin < b['top'] or b['bottom'] + margin < a['top'])


def _adb_swipe(x1, y1, x2, y2, duration_ms=1500):
    r = subprocess.run(
        _adb() + ['shell', 'input', 'swipe',
                  str(int(x1)), str(int(y1)), str(int(x2)), str(int(y2)),
                  str(int(duration_ms))],
        capture_output=True, timeout=20,
    )
    return r.returncode == 0


def swipe_along(element_id, start_frac=0.85, end_frac=0.15, duration_ms=1500, log_ids=None):
    """Swipe horizontally along the vertical center of element_id's own bounds."""
    ids = [element_id] + list(log_ids or [])
    before = _elem_bounds_map(ids)
    target = before.get(element_id)
    if not target or target['w'] < 8 or target['h'] < 4:
        return {'ok': False, 'error': 'target not on screen', 'id': element_id, 'bounds': before}
    y = target['cy']
    x1 = int(target['left'] + start_frac * target['w'])
    x2 = int(target['left'] + end_frac * target['w'])
    # Keep the stroke inside the slider, not past its ends.
    x1 = min(max(x1, target['left'] + 2), target['right'] - 2)
    x2 = min(max(x2, target['left'] + 2), target['right'] - 2)
    hits = {}
    for sid, b in before.items():
        if sid == element_id:
            continue
        hits[sid] = {
            'start_inside': _point_in(b, x1, y),
            'end_inside': _point_in(b, x2, y),
            'y_overlaps': bool(b and b['top'] <= y <= b['bottom']),
            'bounds': b,
        }
    ok = _adb_swipe(x1, y, x2, y, duration_ms)
    after = _elem_bounds_map(ids + ['coinPickerRow'])
    sheet = bool(after.get('coinPickerRow')) or False
    # also detect the sheet by walking later in the caller
    return {
        'ok': ok,
        'id': element_id,
        'start': [x1, y],
        'end': [x2, y],
        'duration_ms': int(duration_ms),
        'target': target,
        'others_before': {k: v for k, v in before.items() if k != element_id},
        'hits': hits,
        'would_hit_other': any(h['start_inside'] or h['end_inside'] for h in hits.values()),
        'after': after,
    }


def _screencap(path):
    path = os.path.abspath(path)
    os.makedirs(os.path.dirname(path) or '.', exist_ok=True)
    r = subprocess.run(
        _adb() + ['exec-out', 'screencap', '-p'],
        capture_output=True, timeout=20,
    )
    if r.returncode != 0 or not r.stdout:
        return False
    open(path, 'wb').write(r.stdout)
    return os.path.isfile(path) and os.path.getsize(path) > 100


_LOGCAT_KEEP = re.compile(
    r'SendFragment|FragmentManager|NavController|NavHost|ActivityManager'
    r'|WindowManager|InputDispatcher|KeyEvent|keyCode=4\b|KEYCODE_BACK'
    r'|broadCast|composeBtn|CollectionDetails|onPause|onResume|onDestroy'
    r'|onCreate|onViewCreated|onStop|onStart|FragmentNavigator',
    re.I,
)
# Drop anything that looks like a secret or a long payload.
_LOGCAT_DROP = re.compile(
    r'apikey|pairing|xpub|tpub|vpub|zpub|ypub|upub|xprv|seed|mnemonic|pinHash|\bat=|jwt'
    r'|tb1[0-9a-z]{20,}|bc1[0-9a-z]{20,}|[1-9A-HJ-NP-Za-km-z]{30,}',
    re.I,
)


def _filter_logcat(lines):
    kept = []
    for ln in lines:
        if _LOGCAT_DROP.search(ln):
            continue
        if _LOGCAT_KEEP.search(ln):
            kept.append(ln.rstrip()[:400])
    return kept


def safe_compose_double_tap(gap_ms=80):
    """Tap composeBtn twice without ever tapping Broadcast.

    Maestro doubleTapOn resolves the button once and sends two taps at the
    same coordinates. Broadcast sits on a later screen and can land in the
    same bottom-of-screen region after a fast compose, so a coordinate
    double-tap can hit Broadcast. This helper refuses to tap if Broadcast is
    already visible, and sends the second tap only after a fresh dump still
    shows composeBtn and not Broadcast.
    """
    first = _elem_bounds_map(['composeBtn', 'broadCastTransactionBtn'])
    if first.get('broadCastTransactionBtn'):
        return {
            'ok': False,
            'tapped': 0,
            'error': 'Broadcast already visible; refused to tap',
            'bounds': first,
        }
    compose = first.get('composeBtn')
    if not compose:
        return {'ok': False, 'tapped': 0, 'error': 'composeBtn not on screen', 'bounds': first}
    if not _tap_bounds(tuple(compose['bounds'])):
        return {'ok': False, 'tapped': 0, 'error': 'first tap failed', 'bounds': first}
    time.sleep(max(0.02, float(gap_ms) / 1000.0))
    second = _elem_bounds_map(['composeBtn', 'broadCastTransactionBtn'])
    if second.get('broadCastTransactionBtn'):
        return {
            'ok': True,
            'tapped': 1,
            'second_skipped': True,
            'reason': 'Broadcast visible after the first tap; second tap not sent',
            'first_bounds': compose,
            'second_bounds': second,
            'method': 'id-resolved',
        }
    compose2 = second.get('composeBtn')
    if not compose2:
        return {
            'ok': True,
            'tapped': 1,
            'second_skipped': True,
            'reason': 'composeBtn gone after the first tap; second tap not sent',
            'first_bounds': compose,
            'second_bounds': second,
            'method': 'id-resolved',
        }
    ok2 = _tap_bounds(tuple(compose2['bounds']))
    return {
        'ok': ok2,
        'tapped': 2 if ok2 else 1,
        'second_skipped': not ok2,
        'first_bounds': compose,
        'second_bounds': second,
        'method': 'id-resolved',
    }


def _wait_id(short_id, timeout_s=60, present=True):
    deadline = time.time() + float(timeout_s)
    while True:
        has = ui_has_id(short_id)
        if has == present:
            return True
        if time.time() >= deadline:
            return False
        time.sleep(0.2)


def rob11_try(variant, index, evidence_dir, back_delay_s=0.1):
    """One ROB-11-REPEAT try. Never taps Broadcast. Recovers with Back only."""
    evidence_dir = os.path.abspath(evidence_dir)
    os.makedirs(evidence_dir, exist_ok=True)
    tag = '%s-%02d' % (variant, int(index))
    mark_logcat()
    result = {
        'variant': variant,
        'index': int(index),
        'pass': False,
        'back_delay_s': float(back_delay_s),
    }
    dt = safe_compose_double_tap(gap_ms=80)
    result['double_tap'] = dt
    if not dt.get('ok'):
        result['error'] = dt.get('error') or 'double-tap refused'
        result['logcat'] = _filter_logcat(logcat_new())
        return result
    if not _wait_id('broadCastTransactionBtn', timeout_s=60, present=True):
        result['error'] = 'Broadcast did not become visible (never tapped Broadcast)'
        result['shot_after_double'] = os.path.join(evidence_dir, 'ROB-11-REPEAT-%s-after-double.png' % tag)
        _screencap(result['shot_after_double'])
        result['logcat'] = _filter_logcat(logcat_new())
        return result
    result['shot_after_double'] = os.path.join(evidence_dir, 'ROB-11-REPEAT-%s-after-double.png' % tag)
    _screencap(result['shot_after_double'])
    time.sleep(max(0.0, float(back_delay_s)))
    subprocess.run(_adb() + ['shell', 'input', 'keyevent', '4'],
                   capture_output=True, timeout=10)
    time.sleep(0.4)
    result['shot_after_back'] = os.path.join(evidence_dir, 'ROB-11-REPEAT-%s-after-back.png' % tag)
    _screencap(result['shot_after_back'])
    # Recover with Back only (never Broadcast) if still on the PSBT screen.
    extra_backs = 0
    while ui_has_id('broadCastTransactionBtn') and extra_backs < 3:
        subprocess.run(_adb() + ['shell', 'input', 'keyevent', '4'],
                       capture_output=True, timeout=10)
        time.sleep(0.4)
        extra_backs += 1
    result['extra_backs'] = extra_backs
    on_form = ui_has_id('composeBtn')
    still_psbt = ui_has_id('broadCastTransactionBtn')
    result['compose_visible'] = on_form
    result['broadcast_visible'] = still_psbt
    result['pass'] = bool(on_form and not still_psbt)
    if not result['pass']:
        result['error'] = (
            'one Back did not return to the Send form'
            if still_psbt or not on_form else result.get('error')
        )
    result['logcat'] = _filter_logcat(logcat_new())
    return result

if __name__ == '__main__':
    ThreadingHTTPServer(('127.0.0.1', int(os.environ.get('HELPER_PORT', '8977'))), H).serve_forever()
