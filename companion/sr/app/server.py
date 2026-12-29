"""HTTP front of the upscalers. Each model has one worker thread; nothing is written to disk."""
import hmac
import io
import json
import logging
import os
import sys
import threading
import time
from concurrent.futures import ThreadPoolExecutor
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

import numpy as np
from PIL import Image, UnidentifiedImageError

from app.small import open_small
from app.upscale import Upscaler, pick_gpu

PORT = 8790
SR_DIR = Path(__file__).resolve().parent.parent
MODELS_DIR = SR_DIR / "models"
SHADERS_DIR = SR_DIR / "shaders" / "artcnn"
LARGE, SMALL = "large", "small"
MIN_PASS_LENGTH = 8
MAX_BODY_BYTES = 32 * 1024 * 1024
MAX_INPUT_PIXELS = 25_000_000
# Long strips would explode: an 800 x 12000 page at x4 is 154 million pixels.
MAX_OUTPUT_PIXELS = 40_000_000
# Requests of one model decoding, waiting for or holding the device; more get 503 so memory stays bounded.
MAX_QUEUED = 4
JPEG_QUALITY = 95

log = logging.getLogger("sr")


class Lane:
    """One model with its worker thread and its queue."""

    def __init__(self, size, upscaler, max_queued):
        self.size = size
        self.upscaler = upscaler
        self.slots = threading.BoundedSemaphore(max_queued)
        self.worker = ThreadPoolExecutor(max_workers=1, thread_name_prefix=f"upscale-{size}")

    def describe(self):
        return {"model": self.upscaler.model, "scales": list(self.upscaler.scales), "device": self.upscaler.device}


class Server(ThreadingHTTPServer):
    daemon_threads = True

    def __init__(self, address, upscalers, password, max_input_pixels=MAX_INPUT_PIXELS,
                 max_output_pixels=MAX_OUTPUT_PIXELS, max_queued=MAX_QUEUED):
        super().__init__(address, Handler)
        self.expected_auth = f"Bearer {password}".encode()
        self.max_input_pixels = max_input_pixels
        self.max_output_pixels = max_output_pixels
        # A worker for each: a page of the small model does not wait for one of the large model.
        self.lanes = {size: Lane(size, upscaler, max_queued) for size, upscaler in upscalers.items()}

    def server_close(self):
        super().server_close()
        for lane in self.lanes.values():
            lane.worker.shutdown(cancel_futures=True)

    def handle_error(self, request, client_address):
        # The app hangs up on pages the reader no longer needs; that is not a server fault.
        if isinstance(sys.exception(), ConnectionError):
            log.info("%s hung up before the response", client_address[0])
            return
        super().handle_error(request, client_address)


class Handler(BaseHTTPRequestHandler):
    server_version = "ehviewer-sr"

    def do_GET(self):
        if not self._authorised():
            return
        if urlsplit(self.path).path != "/v1/info":
            return self._fail(HTTPStatus.NOT_FOUND, "unknown path")
        # The large model at the top level too: that was the whole answer before the small one came (#223).
        lanes = self.server.lanes
        info = lanes[LARGE].describe() | {"models": {size: lane.describe() for size, lane in lanes.items()}}
        self._send(HTTPStatus.OK, "application/json", json.dumps(info).encode())

    def do_POST(self):
        if not self._authorised():
            return
        url = urlsplit(self.path)
        if url.path != "/v1/upscale":
            return self._fail(HTTPStatus.NOT_FOUND, "unknown path")
        query = parse_qs(url.query)
        lane = self.server.lanes.get(_single(query, "model", LARGE))
        if lane is None:
            return self._fail(HTTPStatus.BAD_REQUEST, f"model must be one of {', '.join(self.server.lanes)}")
        scale = {str(s): s for s in lane.upscaler.scales}.get(_single(query, "scale", None))
        if scale is None:
            return self._fail(HTTPStatus.BAD_REQUEST,
                              f"scale of the {lane.size} model must be one of {', '.join(map(str, lane.upscaler.scales))}")
        body = self._read_body()
        if body is None:
            return
        try:
            image = Image.open(io.BytesIO(body))
        except Image.DecompressionBombError:
            return self._fail(HTTPStatus.REQUEST_ENTITY_TOO_LARGE, "image too large")
        except (UnidentifiedImageError, OSError):
            return self._fail(HTTPStatus.BAD_REQUEST, "not an image")
        w, h = image.size
        if w * h > self.server.max_input_pixels or w * h * scale * scale > self.server.max_output_pixels:
            return self._fail(HTTPStatus.REQUEST_ENTITY_TOO_LARGE, "image too large for this scale")
        if not lane.slots.acquire(blocking=False):
            return self._fail(HTTPStatus.SERVICE_UNAVAILABLE, "busy", {"Retry-After": "1"})
        try:
            self._upscale(lane, image, scale)
        finally:
            lane.slots.release()

    def _upscale(self, lane, image, scale):
        try:
            rgb = np.asarray(image.convert("RGB"))
        except OSError:
            return self._fail(HTTPStatus.BAD_REQUEST, "image cannot be decoded")
        started = time.monotonic()
        try:
            result = lane.worker.submit(lane.upscaler.upscale, rgb, scale).result()
        except Exception:
            log.exception("%s x%d upscale of %dx%d failed", lane.size, scale, image.width, image.height)
            return self._fail(HTTPStatus.INTERNAL_SERVER_ERROR, "upscale failed")
        inferred = time.monotonic()
        jpeg = io.BytesIO()
        Image.fromarray(result).save(jpeg, "JPEG", quality=JPEG_QUALITY)
        log.info("%s x%d %dx%d in %d ms, jpeg %d ms, %d bytes", lane.size, scale, image.width, image.height,
                 (inferred - started) * 1000, (time.monotonic() - inferred) * 1000, jpeg.tell())
        self._send(HTTPStatus.OK, "image/jpeg", jpeg.getvalue())

    def _authorised(self):
        given = (self.headers.get("Authorization") or "").encode()
        if hmac.compare_digest(given, self.server.expected_auth):
            return True
        self._fail(HTTPStatus.UNAUTHORIZED, "missing or wrong password", {"WWW-Authenticate": "Bearer"})
        return False

    def _read_body(self):
        length = self.headers.get("Content-Length", "")
        if not length.isdigit():
            self._fail(HTTPStatus.LENGTH_REQUIRED, "Content-Length required")
            return None
        if int(length) > MAX_BODY_BYTES:
            self._fail(HTTPStatus.REQUEST_ENTITY_TOO_LARGE, "body too large")
            return None
        return self.rfile.read(int(length))

    def _fail(self, status, reason, headers=None):
        self._send(status, "application/json", json.dumps({"error": reason}).encode(), headers)

    def _send(self, status, content_type, payload, headers=None):
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(payload)))
        for name, value in (headers or {}).items():
            self.send_header(name, value)
        self.end_headers()
        self.wfile.write(payload)

    def log_message(self, format, *args):
        log.info("%s %s", self.address_string(), format % args)


def _single(query, name, default):
    """The parameter's value, `default` without one, and "" for one given twice: that is never a valid value."""
    values = query.get(name, [default])
    return values[0] if len(values) == 1 else ""


def read_password(environ):
    password = environ.get("HOMELAB_PASS", "")
    if len(password) < MIN_PASS_LENGTH:
        raise SystemExit(f"HOMELAB_PASS must be at least {MIN_PASS_LENGTH} characters")
    return password


def main():
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
    password = read_password(os.environ)
    upscalers = {LARGE: Upscaler(MODELS_DIR, pick_gpu()), SMALL: open_small(SHADERS_DIR, MODELS_DIR)}
    server = Server(("", PORT), upscalers, password)
    for size, upscaler in upscalers.items():
        log.info("%s model: %s on %s", size, upscaler.model, upscaler.device)
    log.info("listening on %d", PORT)
    server.serve_forever()


if __name__ == "__main__":
    main()
