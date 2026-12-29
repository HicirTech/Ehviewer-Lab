import contextlib
import http.client
import io
import json
import threading
import unittest
from pathlib import Path

import numpy as np
from PIL import Image

from app.server import LARGE, MAX_BODY_BYTES, MIN_PASS_LENGTH, SHADERS_DIR, SMALL, Server, read_password
from app.small import open_small
from app.upscale import MODEL, Upscaler, pick_gpu

MODELS = Path(__file__).resolve().parent.parent / "models"
PASSWORD = "test-pass-0123"


def png(width, height):
    buf = io.BytesIO()
    Image.new("RGB", (width, height), (200, 120, 40)).save(buf, "PNG")
    return buf.getvalue()


class GatedUpscaler:
    """Holds the device until released, so a test can fill the queue on purpose."""

    model, scales, device = "gated", (2,), "gated"

    def __init__(self):
        self.entered = threading.Event()
        self.release = threading.Event()

    def upscale(self, rgb, scale):
        self.entered.set()
        self.release.wait(timeout=30)
        h, w, _ = rgb.shape
        return np.zeros((h * scale, w * scale, 3), np.uint8)


class ReadPasswordTest(unittest.TestCase):
    def test_the_password_needs_the_minimum_length(self):
        shortest = "p" * MIN_PASS_LENGTH

        self.assertEqual(shortest, read_password({"HOMELAB_PASS": shortest}))
        for environ in ({}, {"HOMELAB_PASS": shortest[1:]}):
            with self.subTest(environ=environ), self.assertRaises(SystemExit):
                read_password(environ)


class HangUpTest(unittest.TestCase):
    def setUp(self):
        self.server = Server(("127.0.0.1", 0), {LARGE: GatedUpscaler()}, PASSWORD)
        self.addCleanup(self.server.server_close)

    def handle(self, error):
        """Handles `error` the way the server does and returns what that wrote to stderr."""
        stderr = io.StringIO()
        with contextlib.redirect_stderr(stderr):
            try:
                raise error
            except type(error):
                self.server.handle_error(None, ("172.16.0.9", 50000))
        return stderr.getvalue()

    def test_a_client_hanging_up_leaves_one_log_line(self):
        with self.assertLogs("sr", "INFO") as logs:
            stderr = self.handle(BrokenPipeError(32, "Broken pipe"))

        self.assertEqual("", stderr)
        self.assertEqual(["INFO:sr:172.16.0.9 hung up before the response"], logs.output)

    def test_other_errors_still_print_their_traceback(self):
        self.assertIn("Traceback", self.handle(ValueError("a real fault")))


class ServerTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.upscalers = {LARGE: Upscaler(MODELS, pick_gpu()), SMALL: open_small(SHADERS_DIR, MODELS)}

    def start(self, upscalers=None, **limits):
        server = Server(("127.0.0.1", 0), upscalers or self.upscalers, PASSWORD, **limits)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        return server.server_address[1]

    @staticmethod
    def call(port, method, path, body=None, password=PASSWORD):
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=60)
        headers = {"Authorization": f"Bearer {password}"} if password else {}
        conn.request(method, path, body=body, headers=headers)
        response = conn.getresponse()
        return response.status, response.getheader("Content-Type"), response.read()

    @staticmethod
    def call_with_headers_only(port, headers):
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=60)
        conn.putrequest("POST", "/v1/upscale?scale=2")
        conn.putheader("Authorization", f"Bearer {PASSWORD}")
        for name, value in headers.items():
            conn.putheader(name, value)
        conn.endheaders()
        return conn.getresponse().status

    def test_info_describes_both_models_and_the_large_one_as_before(self):
        port = self.start()

        status, content_type, body = self.call(port, "GET", "/v1/info")

        self.assertEqual(200, status)
        self.assertEqual("application/json", content_type)
        large = {"model": MODEL, "scales": [2, 3, 4], "device": self.upscalers[LARGE].device}
        small = {"model": "artcnn-c4f16", "scales": [2], "device": self.upscalers[SMALL].device}
        self.assertEqual(large | {"models": {"large": large, "small": small}}, json.loads(body))

    def test_requests_without_the_right_password_are_refused(self):
        port = self.start()

        for password in (None, "wrong-pass-0123"):
            with self.subTest(password=password):
                self.assertEqual(401, self.call(port, "GET", "/v1/info", password=password)[0])
                self.assertEqual(401, self.call(port, "POST", "/v1/upscale?scale=2", png(4, 4), password=password)[0])

    def test_upscale_returns_a_jpeg_scaled_by_the_factor(self):
        port = self.start()

        status, content_type, body = self.call(port, "POST", "/v1/upscale?scale=3", png(20, 30))

        self.assertEqual(200, status)
        self.assertEqual("image/jpeg", content_type)
        self.assertEqual((60, 90), Image.open(io.BytesIO(body)).size)

    def test_the_small_model_answers_when_it_is_asked_for(self):
        port = self.start()
        page = png(20, 30)

        large, named, small = (self.call(port, "POST", f"/v1/upscale?scale=2{model}", page)
                               for model in ("", "&model=large", "&model=small"))

        self.assertEqual([200, 200, 200], [large[0], named[0], small[0]])
        self.assertEqual((40, 60), Image.open(io.BytesIO(small[2])).size)
        self.assertEqual(large[2], named[2])
        self.assertNotEqual(large[2], small[2])

    def test_model_and_scale_must_fit_together(self):
        port = self.start()

        for query in ("", "?scale=1", "?scale=5", "?scale=x", "?scale=2&scale=3", "?scale=2&model=tiny",
                      "?scale=2&model=small&model=large", "?scale=3&model=small"):
            with self.subTest(query=query):
                self.assertEqual(400, self.call(port, "POST", f"/v1/upscale{query}", png(4, 4))[0])

    def test_a_body_that_is_not_an_image_is_refused(self):
        port = self.start()

        self.assertEqual(400, self.call(port, "POST", "/v1/upscale?scale=2", b"not an image")[0])

    def test_size_limits_count_the_scale(self):
        port = self.start(max_input_pixels=600, max_output_pixels=2400)

        cases = [  # (width, height, scale, expected status)
            (20, 30, 2, 200),  # 600 in, 2400 out: both at the limit
            (20, 31, 2, 413),  # 620 in
            (20, 30, 3, 413),  # 5400 out
        ]
        for width, height, scale, expected in cases:
            with self.subTest(size=(width, height), scale=scale):
                status = self.call(port, "POST", f"/v1/upscale?scale={scale}", png(width, height))[0]
                self.assertEqual(expected, status)

    def test_body_needs_a_length_within_the_limit(self):
        port = self.start()

        self.assertEqual(411, self.call_with_headers_only(port, {}))
        self.assertEqual(413, self.call_with_headers_only(port, {"Content-Length": str(MAX_BODY_BYTES + 1)}))

    def test_busy_when_the_queue_is_full(self):
        gated = GatedUpscaler()
        port = self.start({LARGE: gated, SMALL: self.upscalers[SMALL]}, max_queued=1)
        first = {}
        holder = threading.Thread(
            target=lambda: first.update(status=self.call(port, "POST", "/v1/upscale?scale=2", png(4, 4))[0]))
        holder.start()
        self.assertTrue(gated.entered.wait(timeout=30))

        second = self.call(port, "POST", "/v1/upscale?scale=2", png(4, 4))[0]
        small = self.call(port, "POST", "/v1/upscale?scale=2&model=small", png(4, 4))[0]
        gated.release.set()
        holder.join(timeout=30)

        self.assertEqual(503, second)
        self.assertEqual(200, small, "the small model has a queue of its own")
        self.assertEqual(200, first["status"])


if __name__ == "__main__":
    unittest.main()
