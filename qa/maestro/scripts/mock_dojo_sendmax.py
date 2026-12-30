#!/usr/bin/env python3
"""QA mock Dojo for send-max device checks. Stdlib only.

Serves /v2/wallet, /v2/multiaddr, /v2/unspent and /v2/tx/<txid>/HEX for whatever
keys the app asks about (throwaway watched keys). UTXO counts and totals are
controlled through a small HTTP QA API or control files. POST /v2/pushtx is
always refused (HTTP 403) and recorded; this mock never relays anything.

Control (host-local, default 127.0.0.1:8976; override SENDMAX_MOCK_QA_PORT):
  POST /qa/set_unspents  {"count": 1, "total_sats": 29000000}
  POST /qa/add_unspent   {"sats": 10000}     # arriving unspent
  POST /qa/down          {}                  # Dojo unreachable
  POST /qa/up            {}
  POST /qa/expire        {}                  # next auth looks like an expired token
  GET  /qa/state

Env: SENDMAX_MOCK_PORT (API, default 18080), SENDMAX_MOCK_DIR (state files).
Logs: method, masked path, counts only. Never logs tokens, keys, or addresses.
"""
import json, os, re, time, hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlsplit, parse_qs
from threading import Lock

DIR = os.path.expanduser(os.environ.get('SENDMAX_MOCK_DIR', '/tmp/sendmax-mock'))
os.makedirs(DIR, exist_ok=True)
LOCK = Lock()
STATE = {
    'up': True,
    'expire': False,
    'height': 200000,
    'unspents': [{'sats': 29000000, 'n': 0}],
}


def _mask(s):
    return re.sub(r'([1-9A-HJ-NP-Za-km-z]{4})[1-9A-HJ-NP-Za-km-z]{20,}([1-9A-HJ-NP-Za-km-z]{4})',
                  r'\1…\2', re.sub(r'\b(tb1|bc1)[0-9a-z]{10,}', r'\1…', s or ''))


def _txid(n):
    return hashlib.sha256(('sendmax-mock-%d' % n).encode()).hexdigest()


def _set_unspents(count, total_sats):
    count = max(1, int(count))
    total_sats = int(total_sats)
    base, rem = divmod(total_sats, count)
    STATE['unspents'] = [{'sats': base + (rem if i == 0 else 0), 'n': i} for i in range(count)]


def _add_unspent(sats):
    STATE['unspents'].append({'sats': int(sats), 'n': len(STATE['unspents'])})


def _wallet():
    uns = []
    bal = 0
    for u in STATE['unspents']:
        txid = _txid(u['n'])
        uns.append({
            'tx_hash': txid, 'tx_output_n': 0, 'tx_version': 2, 'tx_locktime': 0,
            'value': u['sats'], 'script': '00', 'confirmations': 12,
        })
        bal += u['sats']
    return {
        'wallet': {'final_balance': bal},
        'info': {'latest_block': {'hash': '00' * 32, 'height': STATE['height'], 'time': int(time.time())},
                 'fees': {'2': 3, '4': 2, '6': 1, '12': 1, '24': 1}},
        'addresses': [], 'txs': [], 'unspent_outputs': uns,
    }


class H(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        pass

    def _send(self, code, obj, ctype='application/json'):
        body = json.dumps(obj).encode() if not isinstance(obj, (bytes, bytearray)) else obj
        self.send_response(code)
        self.send_header('Content-Type', ctype)
        self.send_header('Content-Length', str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _read(self):
        n = int(self.headers.get('Content-Length') or 0)
        return self.rfile.read(min(n, 1 << 20)) if n else b''

    def do_GET(self):
        self._handle('GET')

    def do_POST(self):
        self._handle('POST')

    def _handle(self, method):
        u = urlsplit(self.path)
        body = self._read()
        p = u.path
        rec = {'t': time.time(), 'm': method, 'path': _mask(p), 'up': STATE['up']}
        try:
            if p.startswith('/qa/'):
                return self._qa(method, p, body, rec)
            if not STATE['up']:
                rec['down'] = True
                self.close_connection = True
                return self._send(503, {'status': 'error', 'error': 'QA mock down'})
            if STATE['expire'] and (b'at=' in body or 'at=' in (u.query or '') or self.headers.get('Authorization')):
                rec['expired'] = True
                return self._send(401, {'status': 'error', 'error': 'Invalid JSON Web Token'})
            api = re.search(r'/v2(/.*)?$', p)
            sub = (api.group(1) or '/') if api else None
            if sub and (sub.endswith('/pushtx') or sub.startswith('/pushtx')):
                rec['PUSHTX_ATTEMPT'] = True
                rec['body_len'] = len(body)
                return self._send(403, {'status': 'error', 'error': 'QA mock refuses broadcast'})
            if sub in ('/wallet', '/multiaddr', '/unspent'):
                with LOCK:
                    return self._send(200, _wallet())
            m = re.search(r'/tx/([0-9a-fA-F]{64})/HEX$', p)
            if m:
                # Minimal valid-looking hex so the fetch is not a transport failure.
                # The app still verifies index/value/script against it.
                return self._send(200, '01000000000000000000', ctype='text/plain')
            if p in ('/', '/health'):
                return self._send(200, {'ok': True, 'mock': 'sendmax'})
            return self._send(404, {'status': 'error', 'error': 'not found'})
        finally:
            try:
                with open(os.path.join(DIR, 'access.jsonl'), 'a') as f:
                    f.write(json.dumps(rec) + chr(10))
            except OSError:
                pass

    def _qa(self, method, p, body, rec):
        rec['qa'] = True
        if p == '/qa/state' and method == 'GET':
            with LOCK:
                return self._send(200, {
                    'up': STATE['up'], 'expire': STATE['expire'],
                    'count': len(STATE['unspents']),
                    'total_sats': sum(u['sats'] for u in STATE['unspents']),
                })
        try:
            req = json.loads(body or b'{}')
        except json.JSONDecodeError:
            return self._send(400, {'error': 'bad json'})
        with LOCK:
            if p == '/qa/set_unspents':
                _set_unspents(req.get('count') or 1, req.get('total_sats') or 0)
            elif p == '/qa/add_unspent':
                _add_unspent(req.get('sats') or 10000)
            elif p == '/qa/down':
                STATE['up'] = False
            elif p == '/qa/up':
                STATE['up'] = True
                STATE['expire'] = False
            elif p == '/qa/expire':
                STATE['expire'] = True
            else:
                return self._send(404, {'error': 'not found'})
            rec['count'] = len(STATE['unspents'])
            rec['total_sats'] = sum(u['sats'] for u in STATE['unspents'])
            rec['up'] = STATE['up']
            return self._send(200, {
                'ok': True, 'up': STATE['up'], 'expire': STATE['expire'],
                'count': rec['count'], 'total_sats': rec['total_sats'],
            })


if __name__ == '__main__':
    port = int(os.environ.get('SENDMAX_MOCK_PORT', '18080'))
    ThreadingHTTPServer(('0.0.0.0', port), H).serve_forever()
