"""Inert response and direct connection configuration tests for the fence."""

import io
import ssl
import unittest
import urllib.error
import urllib.request
from unittest.mock import Mock, patch

import kind_smoke_fence_http as fence


class FenceHTTPTest(unittest.TestCase):
    def setUp(self):
        self.request = urllib.request.Request("https://127.0.0.1:6443/example")
        self.context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)

    def test_direct_opener_retains_context_and_timeout(self):
        opener = Mock(spec=["open"])
        opener.open.return_value = io.BytesIO(b'{"status":"ok"}')
        with patch.object(fence.urllib.request, "build_opener", return_value=opener) as build_opener:
            self.assertEqual(fence._read_body(self.request, self.context), b'{"status":"ok"}')
        proxy, https = build_opener.call_args.args
        self.assertIsInstance(proxy, urllib.request.ProxyHandler)
        self.assertEqual(proxy.proxies, {})
        self.assertIsInstance(https, urllib.request.HTTPSHandler)
        self.assertIs(https._context, self.context)
        opener.open.assert_called_once_with(self.request, timeout=fence._FENCE_SECONDS)
        self.assertTrue(opener.open.return_value.closed)

    def test_http_error_bodies_remain_bounded_and_closed(self):
        for body in (b'{"status":"rejected"}', b"x" * (fence._RESULT_LIMIT + 1)):
            with self.subTest(size=len(body)):
                stream = io.BytesIO(body)
                failure = urllib.error.HTTPError(self.request.full_url, 409, "refused", None, stream)
                with patch.object(fence.urllib.request, "build_opener") as build_opener:
                    build_opener.return_value.open.side_effect = failure
                    if len(body) > fence._RESULT_LIMIT:
                        with self.assertRaisesRegex(ValueError, "invalid response size"):
                            fence._read_body(self.request, self.context)
                    else:
                        self.assertEqual(fence._read_body(self.request, self.context), body)
                self.assertTrue(stream.closed)


if __name__ == "__main__":
    unittest.main()
