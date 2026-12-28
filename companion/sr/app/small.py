"""The small model, ArtCNN C4F16: doubles a page in a fraction of the big model's time (#223)."""
import logging
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import ncnn
import numpy as np
from PIL import Image

from app import gles
from app.gles import Gles, GlesError

MODEL = "artcnn-c4f16"
SCALE = 2
# The app cuts pages the same way: rows computed at once, and rows next to a cut that come out wrong.
BAND = 512
MARGIN = 8
# The shaders compute in half precision; a correct GPU stays within a few levels of the stored answer.
MAX_LEVELS_OFF = 8
SOFTWARE_RENDERERS = ("llvmpipe", "softpipe", "swrast")
GROUP = 8

log = logging.getLogger("sr")


def open_small(shaders_dir: Path, models_dir: Path):
    """On the GPU when it computes the right picture, else on the CPU."""
    try:
        return GpuDoubler(shaders_dir)
    except GlesError as e:
        log.warning("the small model runs on the CPU: %s", e)
        return CpuDoubler(models_dir)


def bands(height):
    """(top, first, end): the band starts at row `top`; its rows from `first` up to `end` count."""
    rows = min(BAND, height)
    first = 0
    while first < height:
        top = max(0, min(first - MARGIN, height - rows))
        end = height if top + rows == height else top + rows - MARGIN
        yield top, first, end
        first = end


class GpuDoubler:
    """Runs the app's compute shaders. OpenGL wants one thread for all calls, so it keeps one."""

    model, scales = MODEL, (SCALE,)

    def __init__(self, shaders_dir: Path):
        self._thread = ThreadPoolExecutor(max_workers=1, thread_name_prefix="gles")
        try:
            self.device = self._thread.submit(self._open, shaders_dir).result()
        except BaseException:
            self._thread.shutdown()
            raise

    def upscale(self, rgb, scale):
        """H x W x 3 uint8 in, (H * 2) x (W * 2) x 3 uint8 out."""
        if scale != SCALE:
            raise ValueError(f"the small model only doubles, not x{scale}")
        return self._thread.submit(self._run, rgb).result()

    def _open(self, shaders_dir):
        self._gl = Gles()
        if self._gl.renderer.startswith(SOFTWARE_RENDERERS):
            raise GlesError(f"no hardware GPU, only {self._gl.renderer}")
        self._passes = []
        for line in (shaders_dir / "passes.txt").read_text().splitlines():
            if line and not line.startswith("#"):
                shader, inputs, outputs = (part.strip() for part in line.split("|"))
                program = self._gl.program(shader, (shaders_dir / shader).read_text())
                self._passes.append((program, inputs.split(), outputs.split()))
        self._framebuffer = self._gl.framebuffer()
        self._max_side = self._gl.integer(gles.MAX_TEXTURE_SIZE)
        self._size, self._textures = None, {}
        page, expected = (np.asarray(Image.open(shaders_dir / name).convert("RGB"))
                          for name in ("check-page.png", "check-result.png"))
        off = np.abs(self._run(page).astype(int) - expected).max()
        if off > MAX_LEVELS_OFF:
            raise GlesError(f"{self._gl.renderer} computes the wrong picture, {off} levels off")
        return self._gl.renderer

    def _run(self, rgb):
        gl = self._gl
        h, w, _ = rgb.shape
        if w * SCALE > self._max_side:
            raise GlesError(f"a page {w} wide is too large for the GPU")
        rows = min(BAND, h)
        self._allocate(w, rows)
        rgba = np.full((h, w, 4), 255, np.uint8)
        rgba[..., :3] = rgb
        out = np.empty((h * SCALE, w * SCALE, 4), np.uint8)
        for top, first, end in bands(h):
            gl.activeTexture(gles.TEXTURE0)
            gl.bindTexture(gles.TEXTURE_2D, self._textures["page"])
            gl.texSubImage2D(gles.TEXTURE_2D, 0, 0, 0, w, rows, gles.RGBA, gles.UNSIGNED_BYTE, rgba[top:].ctypes.data)
            for shader_pass in self._passes:
                self._dispatch(*shader_pass)
            gl.bindFramebuffer(gles.FRAMEBUFFER, self._framebuffer)
            gl.framebufferTexture2D(gles.FRAMEBUFFER, gles.COLOR_ATTACHMENT0, gles.TEXTURE_2D, self._textures["result"], 0)
            gl.readPixels(0, (first - top) * SCALE, w * SCALE, (end - first) * SCALE, gles.RGBA, gles.UNSIGNED_BYTE,
                          out[first * SCALE:].ctypes.data)
        gl.check("a page")
        return out[..., :3]

    def _dispatch(self, program, inputs, outputs):
        gl = self._gl
        last = "result" in outputs
        gl.useProgram(program)
        for unit, name in enumerate(inputs):
            gl.activeTexture(gles.TEXTURE0 + unit)
            gl.bindTexture(gles.TEXTURE_2D, self._textures[name])
        for unit, name in enumerate(outputs):
            gl.bindImageTexture(unit, self._textures[name], 0, 0, 0, gles.WRITE_ONLY, gles.RGBA8 if last else gles.RGBA16F)
        w, h = (side * (SCALE if last else 1) for side in self._size)
        gl.dispatchCompute(-(-w // GROUP), -(-h // GROUP), 1)
        gl.memoryBarrier(gles.FETCH_AND_FRAMEBUFFER_BARRIERS)

    def _allocate(self, w, h):
        if self._size == (w, h):
            return
        for texture in self._textures.values():
            self._gl.delete_texture(texture)
        self._textures = {"page": self._gl.texture(gles.RGBA8, w, h),
                          "result": self._gl.texture(gles.RGBA8, w * SCALE, h * SCALE)}
        for _, _, outputs in self._passes:
            for name in outputs:
                if name not in self._textures:
                    self._textures[name] = self._gl.texture(gles.RGBA16F, w, h)
        self._size = (w, h)
        self._gl.check(f"textures of {w}x{h}")


class CpuDoubler:
    """The same network with ncnn, for a host without a usable GPU."""

    model, scales, device = MODEL, (SCALE,), "cpu"
    # Small, or ncnn's working memory runs to gigabytes.
    TILE = 256

    def __init__(self, models_dir: Path):
        self._net = ncnn.Net()
        if (self._net.load_param(str(models_dir / f"{MODEL}.param")) != 0
                or self._net.load_model(str(models_dir / f"{MODEL}.bin")) != 0):
            raise RuntimeError(f"cannot load {MODEL} from {models_dir}")

    def upscale(self, rgb, scale):
        if scale != SCALE:
            raise ValueError(f"the small model only doubles, not x{scale}")
        h, w, _ = rgb.shape
        plain = np.asarray(Image.fromarray(rgb).resize((w * SCALE, h * SCALE), Image.BILINEAR)).astype(np.float32)
        luma = np.asarray([0.299, 0.587, 0.114], np.float32)
        page = (rgb @ luma / 255).astype(np.float32)
        for y in range(0, h, self.TILE):
            for x in range(0, w, self.TILE):
                th, tw = min(self.TILE, h - y), min(self.TILE, w - x)
                top, left = max(y - MARGIN, 0), max(x - MARGIN, 0)
                doubled = self._infer(page[top:y + th + MARGIN, left:x + tw + MARGIN])
                doubled = doubled[(y - top) * SCALE:, (x - left) * SCALE:][:th * SCALE, :tw * SCALE]
                part = plain[y * SCALE:(y + th) * SCALE, x * SCALE:(x + tw) * SCALE]
                part += (doubled * 255 - part @ luma)[..., None]
        return (np.clip(plain, 0, 255) + 0.5).astype(np.uint8)

    def _infer(self, luma):
        # The Mat only points at the array, so the array must outlive the extractor.
        values = np.ascontiguousarray(luma)[None]
        extractor = self._net.create_extractor()
        extractor.input("luma", ncnn.Mat(values))
        ret, result = extractor.extract("doubled")
        if ret != 0:
            raise RuntimeError(f"ncnn extract failed with {ret}")
        return np.array(result)[0].clip(0, 1)
