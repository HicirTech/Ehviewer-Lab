"""Just enough OpenGL ES 3.1 for compute shaders without a screen, through EGL and ctypes."""
import ctypes
from ctypes import POINTER, byref, c_char_p, c_int, c_ubyte, c_uint, c_void_p

EGL_PLATFORM_SURFACELESS_MESA = 0x31DD
EGL_OPENGL_ES_API = 0x30A0
EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT = 0x3040, 0x40
EGL_CONTEXT_MAJOR_VERSION, EGL_CONTEXT_MINOR_VERSION = 0x3098, 0x30FB
EGL_NONE = 0x3038

RENDERER = 0x1F01
MAX_TEXTURE_SIZE = 0x0D33
TEXTURE_2D, TEXTURE0 = 0x0DE1, 0x84C0
TEXTURE_MAG_FILTER, TEXTURE_MIN_FILTER, TEXTURE_WRAP_S, TEXTURE_WRAP_T = 0x2800, 0x2801, 0x2802, 0x2803
LINEAR, CLAMP_TO_EDGE = 0x2601, 0x812F
RGBA, UNSIGNED_BYTE, RGBA8, RGBA16F = 0x1908, 0x1401, 0x8058, 0x881A
COMPUTE_SHADER, LINK_STATUS = 0x91B9, 0x8B82
FRAMEBUFFER, COLOR_ATTACHMENT0 = 0x8D40, 0x8CE0
WRITE_ONLY = 0x88B9
FETCH_AND_FRAMEBUFFER_BARRIERS = 0x8 | 0x400

FUNCTIONS = {  # name: (result, *arguments)
    "glActiveTexture": (None, c_uint),
    "glAttachShader": (None, c_uint, c_uint),
    "glBindFramebuffer": (None, c_uint, c_uint),
    "glBindImageTexture": (None, c_uint, c_uint, c_int, c_ubyte, c_int, c_uint, c_uint),
    "glBindTexture": (None, c_uint, c_uint),
    "glCompileShader": (None, c_uint),
    "glCreateProgram": (c_uint,),
    "glCreateShader": (c_uint, c_uint),
    "glDeleteTextures": (None, c_int, POINTER(c_uint)),
    "glDispatchCompute": (None, c_uint, c_uint, c_uint),
    "glFramebufferTexture2D": (None, c_uint, c_uint, c_uint, c_uint, c_int),
    "glGenFramebuffers": (None, c_int, POINTER(c_uint)),
    "glGenTextures": (None, c_int, POINTER(c_uint)),
    "glGetError": (c_uint,),
    "glGetIntegerv": (None, c_uint, POINTER(c_int)),
    "glGetProgramInfoLog": (None, c_uint, c_int, c_void_p, c_void_p),
    "glGetProgramiv": (None, c_uint, c_uint, POINTER(c_int)),
    "glGetString": (c_char_p, c_uint),
    "glLinkProgram": (None, c_uint),
    "glMemoryBarrier": (None, c_uint),
    "glReadPixels": (None, c_int, c_int, c_int, c_int, c_uint, c_uint, c_void_p),
    "glShaderSource": (None, c_uint, c_int, POINTER(c_char_p), c_void_p),
    "glTexParameteri": (None, c_uint, c_uint, c_int),
    "glTexStorage2D": (None, c_uint, c_int, c_uint, c_int, c_int),
    "glTexSubImage2D": (None, c_uint, c_int, c_int, c_int, c_int, c_int, c_uint, c_uint, c_void_p),
    "glUseProgram": (None, c_uint),
}


class GlesError(RuntimeError):
    pass


class Gles:
    """A context that is current on the thread that makes it; the functions are attributes without their gl prefix."""

    def __init__(self):
        try:
            egl = ctypes.CDLL("libEGL.so.1")
        except OSError as e:
            raise GlesError(f"no EGL: {e}") from e
        egl.eglGetPlatformDisplay.restype = egl.eglCreateContext.restype = egl.eglGetProcAddress.restype = c_void_p
        egl.eglGetPlatformDisplay.argtypes = [c_uint, c_void_p, c_void_p]
        display = c_void_p(egl.eglGetPlatformDisplay(EGL_PLATFORM_SURFACELESS_MESA, None, None))
        if not display or not egl.eglInitialize(display, None, None) or not egl.eglBindAPI(EGL_OPENGL_ES_API):
            raise GlesError("no EGL display without a screen")
        config, count = c_void_p(), c_int()
        egl.eglChooseConfig(display, (c_int * 3)(EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT, EGL_NONE), byref(config), 1,
                            byref(count))
        version = (c_int * 5)(EGL_CONTEXT_MAJOR_VERSION, 3, EGL_CONTEXT_MINOR_VERSION, 1, EGL_NONE)
        context = c_void_p(egl.eglCreateContext(display, config, None, version))
        if not context or not egl.eglMakeCurrent(display, None, None, context):
            raise GlesError("no OpenGL ES 3.1")
        for name, (result, *arguments) in FUNCTIONS.items():
            address = egl.eglGetProcAddress(name.encode())
            if not address:
                raise GlesError(f"no {name}")
            setattr(self, name[2].lower() + name[3:], ctypes.CFUNCTYPE(result, *arguments)(address))
        self.renderer = self.getString(RENDERER).decode()

    def integer(self, name):
        value = c_int()
        self.getIntegerv(name, byref(value))
        return value.value

    def framebuffer(self):
        made = c_uint()
        self.genFramebuffers(1, byref(made))
        return made.value

    def texture(self, texel_format, width, height):
        made = c_uint()
        self.genTextures(1, byref(made))
        self.bindTexture(TEXTURE_2D, made.value)
        self.texStorage2D(TEXTURE_2D, 1, texel_format, width, height)
        for name in (TEXTURE_MIN_FILTER, TEXTURE_MAG_FILTER):
            self.texParameteri(TEXTURE_2D, name, LINEAR)
        for name in (TEXTURE_WRAP_S, TEXTURE_WRAP_T):
            self.texParameteri(TEXTURE_2D, name, CLAMP_TO_EDGE)
        return made.value

    def delete_texture(self, texture):
        self.deleteTextures(1, byref(c_uint(texture)))

    def program(self, name, source):
        shader = self.createShader(COMPUTE_SHADER)
        self.shaderSource(shader, 1, byref(c_char_p(source.encode())), None)
        self.compileShader(shader)
        program = self.createProgram()
        self.attachShader(program, shader)
        self.linkProgram(program)
        linked = c_int()
        self.getProgramiv(program, LINK_STATUS, byref(linked))
        if not linked.value:
            log = ctypes.create_string_buffer(1000)
            self.getProgramInfoLog(program, len(log), None, log)
            raise GlesError(f"{name} does not compile: {log.value.decode(errors='replace')}")
        return program

    def check(self, what):
        error = self.getError()
        if error:
            raise GlesError(f"OpenGL error {error:#x} at {what}")
