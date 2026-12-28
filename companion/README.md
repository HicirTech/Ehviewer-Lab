# Super-resolution companion

A small HTTP service for the homelab that upscales pages while EhViewer@Lab reads them (#206, part of #173).
The app sends the page it is showing, gets the upscaled page back as a JPEG and shows it. Nothing is kept on
either side.

Two models, and the request picks one:

| | `small` | `large` |
|---|---|---|
| Network | ArtCNN C4F16_DS (MIT, see `sr/shaders/artcnn/LICENSE`) | realesr-animevideov3 from Real-ESRGAN v0.2.5.0 (BSD-3-Clause, see `sr/models/LICENSE`) |
| Enlarges | 2x | 2x, 3x or 4x |
| A 1280 x 1810 page | about 0.2 s | about 1.9 s |
| Good for | flipping through; clean pages look as sharp as with `large` | blurred or heavily compressed pages, which `small` cannot repair |
| Runs with | OpenGL ES 3.1 compute shaders, the same ones as in the app | ncnn 1.0.20261020 through Vulkan |

Both use the GPU through Mesa (AMD and Intel). Without a usable GPU both fall back to the CPU. Each has a worker of
its own, so a page for `small` does not wait for one for `large`.

## Requirements

- Docker Engine with the Compose plugin.
- A Vulkan GPU exposed as `/dev/dri`. Tested with the Radeon 780M of a Ryzen 7 8845HS; NVIDIA cards are not
  covered.
- Without a GPU, delete `devices` and `group_add` from `docker-compose.yml`. A page then takes about 1.3 s with the
  small model and about 7 s with the large one.

## Run

```sh
cp .env.example .env
# HOMELAB_PASS: the password of every homelab service, at least 8 characters
# RENDER_GID: the output of `stat -c %g /dev/dri/renderD128`
docker compose up -d --build
docker compose logs sr   # "large model: ... on <your GPU>", "small model: ... on <your GPU>"
```

In the app's Homelab settings, enter the super-resolution URL and the same password (app side: #207). Two more
settings there decide what the companion gets (#224):

- **Where to upscale.** Automatic uses the companion while `/v1/info` answers and the phone's own small model
  otherwise; it asks again when the phone changes its network. The other choices are the phone only and the
  companion only.
- **Homelab model.** Small or large. With a companion from before the small model the app takes the large one.

The app uses plain http only with a LAN address (10.x, 172.16–31.x, 192.168.x), for example `http://192.168.1.10:8790`.
A domain name needs https: put the service behind an https reverse proxy and enter `https://<domain>`. Keep
port 8790 on the LAN or behind WireGuard; never expose it to the internet.

## API

Every request needs `Authorization: Bearer <HOMELAB_PASS>`.

| Request | Response |
|---|---|
| `GET /v1/info` | `{"model": "realesr-animevideov3", "scales": [2, 3, 4], "device": "<GPU name or cpu>", "models": {"large": {...}, "small": {...}}}`, the same three fields for each model |
| `POST /v1/upscale?scale=N&model=M`, body: the page (JPEG, PNG, WebP; first frame of a GIF) | the page upscaled N times, as a JPEG of quality 95 |

`model` is `small` or `large`; without it the large one answers, as before there were two. An older companion has no
`models` in its info and ignores the parameter.

For the large model the app picks N from its target resolution setting. With "Device resolution" it skips pages whose short side
already reaches the device's long side and otherwise takes the smallest of 2, 3 and 4 that gets there; 2x, 3x
and 4x upscale every page by that factor.

Failures return `{"error": "..."}`:

| Status | When |
|---|---|
| 400 | unknown model, a scale the model does not have, or the body is not an image |
| 401 | missing or wrong password |
| 404 | unknown path |
| 411 | no `Content-Length` |
| 413 | body over 32 MiB, input over 25 million pixels or output over 40 million pixels |
| 500 | the upscale itself failed (the cause is in the log) |
| 503 | four requests for this model already in flight; retry later |

## Nothing is stored

Requests are handled in memory. The container has a read-only root, no volumes and a 64 MB tmpfs that only
holds Mesa's shader cache. The logs carry sizes and timings, never images or the password.

## Measured on the Radeon 780M

A 1280 x 1810 page through the server on an idle host with a 35 W limit (2026-12-28):

| | Whole request | Response |
|---|---|---|
| `small`, x2 | 0.18 s; 0.21 s while the large model is busy | 2.7 MB |
| `large`, x3 | 1.89 s | 5.8 MB |

The large model, before that limit (2026-11-20):

| Pages | Inference | JPEG | Response |
|---|---|---|---|
| Seven pages 1075–1280 px wide, x3 | 1.39–1.76 s | 58–87 ms | 2.6–7.5 MB |
| One 1280 x 960 page, x4 | 1.29 s | 56 ms | 1.7 MB |

The same pages take about 7 s on the 8845HS CPU. ncnn's fp16 arithmetic left pixels up to 250 levels off on
RADV, so the large model computes in fp32: x2 and x3 ran as fast as with fp16, x4 about 0.5 s slower per page. The
small model's shaders use half precision where the GPU offers it; at the start the server checks them against a
stored result and otherwise takes the CPU.

## The small model's files

`sr/shaders/artcnn` goes into the app too. `sr/tools/artcnn_shaders.py` writes it, and the ncnn files for the CPU, from
the ONNX file of the ArtCNN repository.

## Tests

```sh
docker compose run --rm sr python -m unittest discover -s tests -v
```
