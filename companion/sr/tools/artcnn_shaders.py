"""Writes ArtCNN C4F16_DS as OpenGL ES 3.1 compute shaders into ../shaders/artcnn, and for ncnn into ../models.

    python artcnn_shaders.py ArtCNN_C4F16_DS.onnx

The model is ONNX/ArtCNN_C4F16_DS.onnx of https://github.com/Artoriuz/ArtCNN (MIT). Needs numpy and Pillow. The app
(#208) and the companion (#223) run the same shaders; the companion needs ncnn only without a GPU. check-page.png and check-result.png are a small page and what the
network makes of it, computed here without a graphics card: whoever runs the shaders compares with them first.
"""
import struct
import sys
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw

SR = Path(__file__).resolve().parent.parent
OUT = SR / "shaders" / "artcnn"
LUMA = "vec3(0.299, 0.587, 0.114)"
FLOAT, INT64 = 1, 7

HEADER = """#version 310 es
precision mediump float;
precision highp int;
layout(local_size_x = 8, local_size_y = 8) in;
"""


def varint(data, i):
    result = shift = 0
    while True:
        byte = data[i]
        i += 1
        result |= (byte & 127) << shift
        shift += 7
        if byte < 128:
            return result, i


def fields(data):
    """(field number, value) pairs of a protobuf message."""
    i = 0
    while i < len(data):
        key, i = varint(data, i)
        kind = key & 7
        if kind == 0:
            value, i = varint(data, i)
        else:
            size = {1: 8, 5: 4}.get(kind)
            if size is None:
                size, i = varint(data, i)
            value = data[i:i + size]
            i += size
        yield key >> 3, value


def tensor(data):
    dims, name, raw = [], "", b""
    for number, value in fields(data):
        if number == 1:
            if isinstance(value, int):
                dims.append(value)
            else:
                i = 0
                while i < len(value):
                    dim, i = varint(value, i)
                    dims.append(dim)
        elif number == 2 and value not in (FLOAT, INT64):
            raise ValueError(f"unexpected tensor type {value}")
        elif number == 8:
            name = value.decode()
        elif number == 9:
            raw = value
    return name, dims, raw


def convolutions(path):
    """The (weights, bias) pairs in graph order: weights are out x in x 3 x 3."""
    graph = next(value for number, value in fields(Path(path).read_bytes()) if number == 7)
    tensors, nodes = {}, []
    for number, value in fields(graph):
        if number == 5:
            name, dims, raw = tensor(value)
            tensors[name] = (dims, raw)
        elif number == 1:
            node = list(fields(value))
            if next(v for n, v in node if n == 4) == b"Conv":
                nodes.append([v.decode() for n, v in node if n == 1])
    load = lambda name: np.frombuffer(tensors[name][1], np.float32).reshape(tensors[name][0])
    return [(load(weights), load(bias)) for _, weights, bias in nodes]


def number(value):
    text = "%.8g" % value
    return text if "." in text or "e" in text else text + ".0"


def vec4(values):
    return "vec4(" + ", ".join(map(number, values)) + ")"


def mat4(rows):
    """GLSL takes a matrix column by column."""
    return "mat4(" + ", ".join(number(v) for v in rows.T.reshape(-1)) + ")"


def convolution(weights, bias, relu=False, skip=False):
    """One pass: 3 x 3 convolution of up to 16 channels, four in each texture; the first one takes the page's luma."""
    out_channels, in_channels = weights.shape[:2]
    from_page = in_channels == 1
    inputs, outputs = 1 if from_page else in_channels // 4, out_channels // 4
    lines = [HEADER]
    lines += [f"layout(binding = {k}) uniform mediump sampler2D in{k};" for k in range(inputs)]
    if skip:
        lines += [f"layout(binding = {inputs + k}) uniform mediump sampler2D skip{k};" for k in range(outputs)]
    lines += [f"layout(rgba16f, binding = {k}) writeonly uniform highp image2D out{k};" for k in range(outputs)]
    lines += ["void main() {", "    ivec2 p = ivec2(gl_GlobalInvocationID.xy);", "    ivec2 last = textureSize(in0, 0) - 1;",
              "    if (p.x > last.x || p.y > last.y) return;"]
    for k in range(inputs):
        for i in range(9):
            at = f"texelFetch(in{k}, clamp(p + ivec2({i % 3 - 1}, {i // 3 - 1}), ivec2(0), last), 0)"
            lines.append(f"    float y{i} = dot({at}.rgb, {LUMA});" if from_page else f"    vec4 v{k}_{i} = {at};")
    for o in range(outputs):
        rows = slice(o * 4, o * 4 + 4)
        lines.append(f"    vec4 r{o} = {vec4(bias[rows])};")
        for i in range(9):
            if from_page:
                lines.append(f"    r{o} += {vec4(weights[rows, 0, i // 3, i % 3])} * y{i};")
                continue
            for k in range(inputs):
                lines.append(f"    r{o} += {mat4(weights[rows, k * 4:k * 4 + 4, i // 3, i % 3])} * v{k}_{i};")
        if skip:
            lines.append(f"    r{o} += texelFetch(skip{o}, p, 0);")
        lines.append(f"    imageStore(out{o}, p, {f'max(r{o}, 0.0)' if relu else f'r{o}'});")
    return "\n".join(lines) + "\n}\n"


# The network only doubles the luma; the colours are enlarged bilinearly.
JOIN = HEADER + f"""layout(binding = 0) uniform mediump sampler2D page;
layout(binding = 1) uniform mediump sampler2D doubled;
layout(rgba8, binding = 0) writeonly uniform highp image2D result;
void main() {{
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    ivec2 size = textureSize(page, 0) * 2;
    if (p.x >= size.x || p.y >= size.y) return;
    float y = clamp(texelFetch(doubled, p / 2, 0)[(p.y & 1) * 2 + (p.x & 1)], 0.0, 1.0);
    highp vec2 at = (vec2(p) + 0.5) / vec2(size);
    vec4 plain = textureLod(page, at, 0.0);
    imageStore(result, p, vec4(plain.rgb + (y - dot(plain.rgb, {LUMA})), plain.a));
}}
"""

# Texture sets: "first" is needed again by the skip connection, "a" and "b" take turns.
PASSES = """# shader | input textures | output textures. Sets of four 16-bit float textures: first, a, b.
0-first.comp | page | first0 first1 first2 first3
1-body.comp | first0 first1 first2 first3 | a0 a1 a2 a3
2-body.comp | a0 a1 a2 a3 | b0 b1 b2 b3
3-body.comp | b0 b1 b2 b3 | a0 a1 a2 a3
4-body.comp | a0 a1 a2 a3 | b0 b1 b2 b3
5-skip.comp | b0 b1 b2 b3 first0 first1 first2 first3 | a0 a1 a2 a3
6-last.comp | a0 a1 a2 a3 | b0
7-join.comp | page b0 | result
"""


def check_page(size=96):
    """Curves, thin lines, a screentone and colours: every part of the network gets something to do."""
    ys, xs = np.mgrid[0:size, 0:size]
    page = np.stack([255 - xs, 255 - ys // 2, 200 + (xs + ys) // 8], axis=-1).clip(0, 255).astype(np.uint8)
    page[size // 2:, :size // 2] = np.where((xs + ys) % 6 < 3, 90, 245)[size // 2:, :size // 2, None]
    image = Image.fromarray(page)
    draw = ImageDraw.Draw(image)
    draw.ellipse((8, 6, 44, 40), outline=(10, 10, 10), width=3)
    draw.ellipse((56, 52, 88, 90), fill=(190, 40, 60), outline=(0, 0, 0))
    for k in range(6):
        draw.line((50 + k * 7, 4, 94 - k * 3, 46), fill=(20 * k, 20 * k, 20 * k), width=1 + k % 2)
    return np.asarray(image)


def network(layers, page):
    """The shaders' arithmetic in numpy; like them it repeats the edge pixels."""
    def convolve(x, weights, bias):
        padded = np.pad(x, ((0, 0), (1, 1), (1, 1)), mode="edge")
        h, w = x.shape[1:]
        out = sum(np.tensordot(weights[:, :, i, j], padded[:, i:i + h, j:j + w], 1) for i in range(3) for j in range(3))
        return out + bias[:, None, None]

    luma = np.array([0.299, 0.587, 0.114], np.float32)
    x = first = convolve((page / 255.0 @ luma)[None].astype(np.float32), *layers[0])
    for layer in layers[1:5]:
        x = np.maximum(convolve(x, *layer), 0)
    x = convolve(convolve(x, *layers[5]) + first, *layers[6])
    h, w = page.shape[:2]
    doubled = x.reshape(2, 2, h, w).transpose(2, 0, 3, 1).reshape(h * 2, w * 2).clip(0, 1)
    plain = np.stack([np.asarray(Image.fromarray(page[..., c].astype(np.float32)).resize((w * 2, h * 2), Image.BILINEAR))
                      for c in range(3)], axis=-1) / 255
    return ((plain + (doubled - plain @ luma)[..., None]).clip(0, 1) * 255 + 0.5).astype(np.uint8)


def write_ncnn(layers):
    """Luma in, doubled luma out. Every convolution repeats the edge pixels, as the shaders do."""
    names = ["luma", "first", "x1", "x2", "x3", "x4", "x5", "sum", "last"]
    lines = ["Input luma 0 1 luma"]
    for k, (weights, bias) in enumerate(layers):
        source = {0: "luma", 1: "first_a", 6: "sum"}.get(k, names[k])
        target = names[k + 1] if k < 6 else "last"
        lines.append(f"Padding pad{k} 1 1 {source} {source}_padded 0=1 1=1 2=1 3=1 4=1")
        lines.append(f"Convolution conv{k} 1 1 {source}_padded {target} 0={len(bias)} 1=3 5=1 6={weights.size}"
                     + (" 9=1" if 1 <= k <= 4 else ""))
        if k == 0:
            lines.append("Split fork 1 2 first first_a first_b")
        if k == 5:
            lines.append("BinaryOp add 2 1 x5 first_b sum 0=0")
    lines.append("PixelShuffle shuffle 1 1 last doubled 0=2")
    blobs = len({name for line in lines for name in blob_names(line)})
    (SR / "models" / "artcnn-c4f16.param").write_text(
        "\n".join(["7767517", f"{len(lines)} {blobs}", *lines]) + "\n", encoding="utf-8", newline="\n")
    raw = b"".join(struct.pack("<I", 0) + weights.tobytes() + bias.tobytes() for weights, bias in layers)
    (SR / "models" / "artcnn-c4f16.bin").write_bytes(raw)


def blob_names(line):
    _, _, inputs, outputs, *names = line.split()
    return names[:int(inputs) + int(outputs)]


def main():
    layers = convolutions(sys.argv[1])
    if [w.shape[:2] for w, _ in layers] != [(16, 1)] + [(16, 16)] * 5 + [(4, 16)]:
        raise SystemExit("not ArtCNN C4F16")
    OUT.mkdir(parents=True, exist_ok=True)
    files = {"0-first.comp": convolution(*layers[0]), "5-skip.comp": convolution(*layers[5], skip=True),
             "6-last.comp": convolution(*layers[6]), "7-join.comp": JOIN, "passes.txt": PASSES}
    files.update({f"{k}-body.comp": convolution(*layers[k], relu=True) for k in range(1, 5)})
    for name, text in files.items():
        (OUT / name).write_text(text, encoding="utf-8", newline="\n")
    write_ncnn(layers)
    page = check_page()
    Image.fromarray(page).save(OUT / "check-page.png")
    Image.fromarray(network(layers, page)).save(OUT / "check-result.png")


if __name__ == "__main__":
    main()
