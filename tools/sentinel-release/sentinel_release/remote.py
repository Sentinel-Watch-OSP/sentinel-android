"""verify --remote: fetch from the onion mirror over Tor and compare bytes.

Only http://<56-char v3 onion>/ URLs are accepted, and only through a
SOCKS5 proxy on a loopback address with remote name resolution, so the
tool never resolves or contacts a clearnet host.
"""

import ipaddress
import re
import socket
import time
import urllib.parse

from . import errors
from .errors import ReleaseError

ONION_HOST = re.compile(r"[a-z2-7]{56}\.onion")
USER_AGENT = "Mozilla/5.0"
TIMEOUT = 120
DEADLINE = 600  # seconds for one whole download, however slowly the mirror sends


def parse_onion_url(url):
    parts = urllib.parse.urlsplit(url)
    host = (parts.hostname or "").lower()
    if parts.scheme != "http" or not ONION_HOST.fullmatch(host) or parts.username or parts.password or parts.query or parts.fragment:
        raise ReleaseError(errors.REMOTE, "refusing %r: only http://<v3 onion address>/ is allowed" % url)
    port = parts.port or 80
    path = parts.path.rstrip("/")
    return host, port, path


def parse_socks(value):
    host, _, port = value.rpartition(":")
    try:
        if not ipaddress.ip_address(host.strip("[]")).is_loopback:
            raise ValueError
        if not _is_ascii_digits(port, 5) or not 0 < int(port) < 65536:
            raise ValueError
        return host.strip("[]"), int(port)
    except ValueError:
        raise ReleaseError(errors.REMOTE, "the Tor SOCKS proxy must be a loopback host:port")


def _is_ascii_digits(text, max_len):
    return 0 < len(text) <= max_len and all("0" <= c <= "9" for c in text)


def _recv_exact(sock, n):
    buf = b""
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise ReleaseError(errors.REMOTE, "SOCKS proxy closed the connection")
        buf += chunk
    return buf


def _network_error(proxy, exc):
    if isinstance(exc, ConnectionRefusedError):
        return ReleaseError(errors.REMOTE, "nothing is listening on the Tor SOCKS proxy %s:%d; is Tor running?" % proxy)
    if isinstance(exc, (socket.timeout, TimeoutError)):
        return ReleaseError(errors.REMOTE, "the Tor SOCKS proxy or the mirror didn't answer within %d seconds" % TIMEOUT)
    return ReleaseError(errors.REMOTE, "connection through the Tor SOCKS proxy %s:%d failed: %s" % (proxy + (exc,)))


def socks5_connect(proxy, host, port):
    try:
        sock = socket.create_connection(proxy, timeout=TIMEOUT)
    except OSError as exc:
        raise _network_error(proxy, exc)
    try:
        sock.sendall(b"\x05\x01\x00")
        if _recv_exact(sock, 2) != b"\x05\x00":
            raise ReleaseError(errors.REMOTE, "SOCKS proxy refused no-auth")
        name = host.encode("ascii")
        sock.sendall(b"\x05\x01\x00\x03" + bytes([len(name)]) + name + port.to_bytes(2, "big"))
        head = _recv_exact(sock, 4)
        if head[1] != 0:
            raise ReleaseError(errors.REMOTE, "Tor couldn't connect to %s (SOCKS reply %d)" % (host, head[1]))
        atyp = head[3]
        if atyp == 1:
            _recv_exact(sock, 6)
        elif atyp == 4:
            _recv_exact(sock, 18)
        elif atyp == 3:
            _recv_exact(sock, _recv_exact(sock, 1)[0] + 2)
        else:
            raise ReleaseError(errors.REMOTE, "bad SOCKS reply")
        return sock
    except OSError as exc:
        sock.close()
        raise _network_error(proxy, exc)
    except BaseException:
        sock.close()
        raise


def fetch(proxy, host, port, path, cap):
    """GET path; returns bytes, or None on 404. Anything but 200/404 fails."""
    sock = socks5_connect(proxy, host, port)
    deadline = time.monotonic() + DEADLINE
    try:
        req = "GET %s HTTP/1.1\r\nHost: %s\r\nUser-Agent: %s\r\nAccept: */*\r\nConnection: close\r\n\r\n" % (path, host, USER_AGENT)
        sock.sendall(req.encode("ascii"))
        data = b""
        while True:
            left = deadline - time.monotonic()
            if left <= 0:
                raise ReleaseError(errors.REMOTE, "%s took longer than %d seconds" % (path, DEADLINE))
            sock.settimeout(min(TIMEOUT, left))
            chunk = sock.recv(65536)
            if not chunk:
                break
            data += chunk
            if len(data) > cap + 16384:
                raise ReleaseError(errors.REMOTE, "%s is over its size cap" % path)
    except OSError as exc:
        raise _network_error(proxy, exc)
    finally:
        sock.close()
    return parse_response(data, path, cap)


def parse_response(data, path, cap):
    """The body of a raw HTTP/1.x response, or None on 404. Malformed or
    hostile framing (status line, Content-Length, chunk sizes) is a clean
    remote error, never an exception from int()."""
    head, sep, body = data.partition(b"\r\n\r\n")
    if not sep:
        raise ReleaseError(errors.REMOTE, "malformed HTTP response for %s" % path)
    lines = head.decode("latin-1").split("\r\n")
    status = lines[0].split(" ")
    if len(status) < 2 or not status[0].startswith("HTTP/1."):
        raise ReleaseError(errors.REMOTE, "malformed HTTP status for %s" % path)
    headers = {}
    for line in lines[1:]:
        k, _, v = line.partition(":")
        k = k.strip().lower()
        if k in ("content-length", "transfer-encoding") and k in headers:
            raise ReleaseError(errors.REMOTE, "%s has more than one %s header" % (path, k))
        headers[k] = v.strip()
    if status[1] == "404":
        return None
    if status[1] != "200":
        raise ReleaseError(errors.REMOTE, "%s returned HTTP %s (redirects are not followed)" % (path, status[1][:16]))
    if "transfer-encoding" in headers:
        if headers["transfer-encoding"].lower() != "chunked":
            raise ReleaseError(errors.REMOTE, "%s uses an unsupported transfer encoding" % path)
        body = _dechunk(body, path, cap)
    elif "content-length" in headers:
        if not _is_ascii_digits(headers["content-length"], 19):
            raise ReleaseError(errors.REMOTE, "%s has a malformed Content-Length" % path)
        if int(headers["content-length"]) > cap:
            raise ReleaseError(errors.REMOTE, "%s is over its size cap" % path)
        if int(headers["content-length"]) != len(body):
            raise ReleaseError(errors.REMOTE, "%s was cut short" % path)
    if len(body) > cap:
        raise ReleaseError(errors.REMOTE, "%s is over its size cap" % path)
    return body


HEX_DIGITS = frozenset(b"0123456789abcdefABCDEF")


def _dechunk(body, path, cap):
    out = b""
    while True:
        size_line, sep, body = body.partition(b"\r\n")
        if not sep:
            raise ReleaseError(errors.REMOTE, "%s was cut short (chunked encoding)" % path)
        size_hex = size_line.split(b";")[0].strip(b" \t")
        if not size_hex or len(size_hex) > 16 or any(c not in HEX_DIGITS for c in size_hex):
            raise ReleaseError(errors.REMOTE, "%s has a malformed chunk size" % path)
        size = int(size_hex, 16)
        if size == 0:
            return out
        if len(out) + size > cap:
            raise ReleaseError(errors.REMOTE, "%s is over its size cap" % path)
        if len(body) < size + 2 or body[size:size + 2] != b"\r\n":
            raise ReleaseError(errors.REMOTE, "%s was cut short (chunked encoding)" % path)
        out += body[:size]
        body = body[size + 2:]


def compare(base_url, proxy, local_files, tag, notice_files, caps):
    """Compare every local release file with the onion copy.

    local_files: name -> bytes (None for a pinned signature file that
    doesn't exist locally, which must also be absent remotely).
    Returns a list of (remote path, status) pairs.
    """
    host, port, root = parse_onion_url(base_url)
    results = []
    targets = [("%s/releases/%s/%s" % (root, tag, name), name) for name in sorted(local_files)]
    targets += [("%s/updates/stable/%s" % (root, name), name) for name in sorted(notice_files)]
    for remote_path, name in targets:
        local = local_files.get(name)
        remote = fetch(proxy, host, port, remote_path, caps.get(name, 64 * 1024))
        if local is None and remote is None:
            results.append((remote_path, "absent"))
        elif local is None or remote is None or remote != local:
            raise ReleaseError(errors.REMOTE_MISMATCH, "%s differs from the local signed file" % remote_path)
        else:
            results.append((remote_path, "match"))
    return results
