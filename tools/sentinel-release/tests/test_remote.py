"""verify --remote: hostile or malformed HTTP framing from the mirror is a
clean remote error, never a traceback."""

import unittest

from sentinel_release import remote
from sentinel_release.errors import ReleaseError

CAP = 64 * 1024


def response(headers, body=b"", status=b"HTTP/1.1 200 OK"):
    return status + b"\r\n" + b"".join(h + b"\r\n" for h in headers) + b"\r\n" + body


class ParseResponseTest(unittest.TestCase):
    def refused(self, data, cap=CAP):
        with self.assertRaises(ReleaseError) as cm:
            remote.parse_response(data, "/releases/v6.1.0/SHA256SUMS", cap)
        self.assertEqual(cm.exception.code, "remote")
        return cm.exception.message

    def test_good_responses(self):
        self.assertEqual(remote.parse_response(response([b"Content-Length: 5"], b"hello"), "/x", CAP), b"hello")
        self.assertEqual(remote.parse_response(response([], b"hello"), "/x", CAP), b"hello")
        chunked = response([b"Transfer-Encoding: chunked"], b"5\r\nhello\r\n6;ext=1\r\n world\r\n0\r\n\r\n")
        self.assertEqual(remote.parse_response(chunked, "/x", CAP), b"hello world")
        self.assertIsNone(remote.parse_response(response([b"Content-Length: 0"], status=b"HTTP/1.1 404 Not Found"), "/x", CAP))

    def test_hostile_content_length(self):
        for value in (b"abc", b"-5", b"+5", b" ", b"", b"0x10", b"1e3", b"5 5", b"9" * 40,
                      "\u0665".encode("utf-8"), b"\xd9\xa5"):
            with self.subTest(value=value):
                msg = self.refused(response([b"Content-Length: " + value], b"hello"))
                self.assertIn("Content-Length", msg)
        self.assertIn("over its size cap", self.refused(response([b"Content-Length: 99999999999"], b"hello")))
        self.assertIn("cut short", self.refused(response([b"Content-Length: 6"], b"hello")))
        self.assertIn("more than one", self.refused(response([b"Content-Length: 5", b"Content-Length: 6"], b"hello")))

    def test_hostile_chunk_sizes(self):
        for chunks in (b"zz\r\nhello\r\n0\r\n\r\n", b"-5\r\nhello\r\n0\r\n\r\n", b"\r\nhello\r\n0\r\n\r\n",
                       b"0x5\r\nhello\r\n0\r\n\r\n", b"f" * 40 + b"\r\nhello\r\n", "\u0665".encode("utf-8") + b"\r\nhello\r\n"):
            with self.subTest(chunks=chunks[:20]):
                msg = self.refused(response([b"Transfer-Encoding: chunked"], chunks))
                self.assertIn("chunk size", msg)
        # Sizes larger than what follows, or missing the CRLF after the data.
        for chunks in (b"ffffff\r\nhello\r\n0\r\n\r\n", b"5\r\nhelloXX0\r\n\r\n", b"5\r\nhello\r\n", b"5"):
            with self.subTest(chunks=chunks[:20]):
                self.assertIn("cut short", self.refused(response([b"Transfer-Encoding: chunked"], chunks), cap=1 << 30))
        self.assertIn("over its size cap", self.refused(response([b"Transfer-Encoding: chunked"], b"ffffff\r\nhello"), cap=16))
        self.assertIn("transfer encoding", self.refused(response([b"Transfer-Encoding: gzip, chunked"], b"5\r\nhello\r\n0\r\n\r\n")))

    def test_malformed_status_and_socks(self):
        self.assertIn("malformed", self.refused(b"garbage"))
        self.assertIn("malformed", self.refused(response([], status=b"ICY 200 OK")))
        self.assertIn("HTTP 302", self.refused(response([b"Location: http://example.com/"], status=b"HTTP/1.1 302 Found")))
        for value in ("127.0.0.1:abc", "127.0.0.1:99999", "127.0.0.1:0", "127.0.0.1:", "127.0.0.1:\u0669\u0660\u0665\u0660"):
            with self.subTest(value=value):
                with self.assertRaises(ReleaseError):
                    remote.parse_socks(value)
        self.assertEqual(remote.parse_socks("127.0.0.1:9050"), ("127.0.0.1", 9050))


if __name__ == "__main__":
    unittest.main()
