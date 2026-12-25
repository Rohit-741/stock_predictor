#!/usr/bin/env python3
"""Downloads the published super-resolution / frame-interpolation weights and converts them to the
float16 TFLite models bundled in app/src/main/assets/models.

    pip install tensorflow torch numpy
    python tools/convert_models.py --cache /tmp/weights

Only needed to regenerate the models: the converted files are checked in.
"""
import argparse, os, struct, urllib.request
os.environ.setdefault("TF_CPP_MIN_LOG_LEVEL", "2")
import numpy as np
import tensorflow as tf
import torch

ESRGAN = "https://github.com/xinntao/Real-ESRGAN/releases/download/v0.2.5.0/"
QUICKSR = "https://github.com/quic/aimet-model-zoo/releases/download/phase_2_january_artifacts/"
RIFE = "https://raw.githubusercontent.com/nihui/rife-ncnn-vulkan/master/models/rife-v4.6/flownet."

SR_TILE = 288             # must match SrModel.TILE in the app
FLOW_W, FLOW_H = 512, 288  # must match FlowNet.WIDTH / HEIGHT in the app


def fetch(url, cache, name=None):
    path = os.path.join(cache, name or url.rsplit("/", 1)[1])
    if not os.path.exists(path):
        urllib.request.urlretrieve(url, path)
    return path


def save(fn, specs, out):
    concrete = tf.function(fn).get_concrete_function(*specs)
    conv = tf.lite.TFLiteConverter.from_concrete_functions([concrete])
    conv.optimizations = [tf.lite.Optimize.DEFAULT]
    conv.target_spec.supported_types = [tf.float16]
    with open(out, "wb") as f:
        f.write(conv.convert())
    print(f"{out}: {os.path.getsize(out) / 1e6:.2f} MB")


def run_tflite(path, *inputs):
    it = tf.lite.Interpreter(path, num_threads=os.cpu_count())
    it.allocate_tensors()
    for d, x in zip(it.get_input_details(), inputs):
        it.set_tensor(d["index"], x)
    it.invoke()
    return [it.get_tensor(d["index"]) for d in it.get_output_details()]


# --- super resolution -------------------------------------------------------------------------

def conv(x, w, b):
    return tf.nn.bias_add(tf.nn.conv2d(x, w, 1, "SAME"), b)


def weights_of(sd, key):
    return sd[key + ".weight"].float().numpy().transpose(2, 3, 1, 0), sd[key + ".bias"].float().numpy()


def shuffle_order(w, b, s):
    """PyTorch PixelShuffle is channel-major, TF depth_to_space is block-major."""
    order = np.arange(3 * s * s).reshape(3, s * s).T.reshape(-1)
    return w[..., order], b[order]


def compact(sd, s):
    """SRVGGNetCompact, the network used by Real-ESRGAN's small video models."""
    idx = sorted({int(k.split(".")[1]) for k in sd})
    layers = []
    for i in idx:
        if sd[f"body.{i}.weight"].ndim == 1:
            layers.append(("prelu", sd[f"body.{i}.weight"].float().numpy().reshape(1, 1, -1)))
        else:
            layers.append(("conv", weights_of(sd, f"body.{i}")))
    layers[-1] = ("conv", shuffle_order(*layers[-1][1], s))

    def f(x):
        y = x
        for kind, w in layers:
            # The converter folds this into one PRELU op (only when the slope has rank 3)
            y = conv(y, *w) if kind == "conv" else tf.nn.relu(y) + (-w) * tf.nn.relu(-y)
        n = x.shape[1] * s
        return tf.nn.depth_to_space(y, s) + tf.compat.v1.image.resize_nearest_neighbor(x, (n, n))
    return f


def compact_torch(sd, x, s):
    y = x
    for i in sorted({int(k.split(".")[1]) for k in sd}):
        w = sd[f"body.{i}.weight"]
        y = (torch.nn.functional.prelu(y, w) if w.ndim == 1
             else torch.nn.functional.conv2d(y, w, sd[f"body.{i}.bias"], padding=1))
    return torch.nn.functional.pixel_shuffle(y, s) + torch.nn.functional.interpolate(x, scale_factor=s)


def quicksr(sd, s):
    body = [weights_of(sd, k[:-7]) for k in sd if k.startswith("cnn.") and k.endswith(".weight")]
    last = shuffle_order(*weights_of(sd, "conv_last"), s)

    def f(x):
        for w in body:
            x = tf.minimum(tf.nn.relu(conv(x, *w)), 1.0)
        return tf.nn.depth_to_space(tf.minimum(tf.nn.relu(conv(x, *last)), 1.0), s)
    return f


def quicksr_torch(sd, x, s):
    F = torch.nn.functional
    for k in [k[:-7] for k in sd if k.endswith(".weight")]:
        x = F.conv2d(x, sd[k + ".weight"], sd[k + ".bias"], padding=1).clamp(0, 1)
    return F.pixel_shuffle(x, s)


def check(path, reference):
    x = np.random.default_rng(0).random((1, SR_TILE, SR_TILE, 3), np.float32)
    want = reference(torch.from_numpy(x.transpose(0, 3, 1, 2))).detach().numpy().transpose(0, 2, 3, 1)
    err = np.abs(run_tflite(path, x)[0] - want).max()
    print(f"  max abs difference from PyTorch: {err:.5f}")
    assert err < 0.02


# --- frame interpolation ----------------------------------------------------------------------

def warp(img, flow):
    """Backward warp with bilinear sampling and border clamping, from ops TFLite has built in."""
    _, h, w, c = img.shape
    gx, gy = np.meshgrid(np.arange(w, dtype=np.float32), np.arange(h, dtype=np.float32))
    x = tf.clip_by_value(flow[0, :, :, 0] + gx, 0.0, w - 1.0)
    y = tf.clip_by_value(flow[0, :, :, 1] + gy, 0.0, h - 1.0)
    x0, y0 = tf.floor(x), tf.floor(y)
    fx, fy = (x - x0)[..., None], (y - y0)[..., None]
    x0, y0 = tf.cast(x0, tf.int32), tf.cast(y0, tf.int32)
    x1, y1 = tf.minimum(x0 + 1, w - 1), tf.minimum(y0 + 1, h - 1)
    flat = tf.reshape(img, (h * w, c))
    g = lambda yy, xx: tf.gather(flat, yy * w + xx)
    top = g(y0, x0) * (1 - fx) + g(y0, x1) * fx
    bot = g(y1, x0) * (1 - fx) + g(y1, x1) * fx
    return (top * (1 - fy) + bot * fy)[None]


def load_ncnn(param, binary):
    data, pos, layers = open(binary, "rb").read(), 0, []

    def read(n, tagged):
        nonlocal pos
        half = False
        if tagged:
            tag = struct.unpack_from("<I", data, pos)[0]
            pos += 4
            assert tag in (0, 0x01306B47), hex(tag)
            half = tag != 0
        a = np.frombuffer(data, np.float16 if half else np.float32, n, pos).astype(np.float32)
        pos += (a.size * (2 if half else 4) + 3) // 4 * 4
        return a

    for line in open(param).read().splitlines()[2:]:
        t = line.split()
        ni, no = int(t[2]), int(t[3])
        ins, outs = t[4:4 + ni], t[4 + ni:4 + ni + no]
        p = {}
        for kv in t[4 + ni + no:]:
            k, v = kv.split("=")
            k = int(k)
            p[k if k >= 0 else -k - 23300] = v if k >= 0 else [float(z) for z in v.split(",")[1:]]
        w = None
        if t[0] in ("Convolution", "Deconvolution"):
            n, k, count = int(p[0]), int(p[1]), int(p[6])
            kern = read(count, True).reshape(n, count // (n * k * k), k, k)
            w = (kern, read(n, False))
        layers.append((t[0], ins, outs, p, w))
    assert pos == len(data), (pos, len(data))
    return layers


def rife(layers):
    def f(img0, img1, t):
        h, w = img0.shape[1:3]
        v = {"in0": img0, "in1": img1, "in2": tf.ones((1, h, w, 1)) * t}
        warps, masks = [], []
        for op, ins, outs, p, wt in layers:
            x = v[ins[0]] if ins else None
            if op == "Input":
                continue
            if op == "Split":
                for o in outs:
                    v[o] = x
                continue
            if op == "Concat":
                y = tf.concat([v[i] for i in ins], -1)
            elif op == "Interp":
                y = tf.compat.v1.image.resize_bilinear(
                    x, (round(x.shape[1] * float(p[1])), round(x.shape[2] * float(p[2]))),
                    half_pixel_centers=True)
            elif op == "Convolution":
                s = int(p.get(3, 1))
                y = tf.pad(x, [[0, 0], [1, 1], [1, 1], [0, 0]]) if s > 1 else x
                y = tf.nn.conv2d(y, wt[0].transpose(2, 3, 1, 0), s, "VALID" if s > 1 else "SAME")
                y = tf.nn.bias_add(y, wt[1])
                if p.get(9) == "2":
                    y = tf.nn.leaky_relu(y, p[10][0])
            elif op == "Deconvolution":
                n = wt[0].shape[0]
                y = tf.nn.conv2d_transpose(x, wt[0].transpose(2, 3, 0, 1),
                                           (1, x.shape[1] * 2, x.shape[2] * 2, n), 2, "SAME")
                y = tf.nn.bias_add(y, wt[1])
            elif op == "PixelShuffle":
                n = x.shape[-1] // 4
                order = np.arange(4 * n).reshape(n, 4).T.reshape(-1)
                y = tf.nn.depth_to_space(tf.gather(x, order, axis=-1), 2)
            elif op == "ReLU":
                y = tf.nn.leaky_relu(x, float(p[0]))
            elif op == "Crop":
                assert p[11] == [0.0]
                y = x[..., int(p[9][0]):int(min(p[10][0], x.shape[-1]))]
            elif op == "BinaryOp":
                b = float(p[2]) if p.get(1) == "1" else v[ins[1]]
                code = int(p.get(0, 0))
                y = {0: lambda: x + b, 1: lambda: x - b, 2: lambda: x * b, 3: lambda: x / b,
                     7: lambda: b - x}[code]()
            elif op == "Eltwise":
                # Elementwise op 1 is a (weighted) sum
                assert int(p.get(0, 0)) == 1, p
                c = p.get(1, [1.0] * len(ins))
                y = tf.add_n([v[i] * k for i, k in zip(ins, c)])
            elif op == "Sigmoid":
                y = tf.sigmoid(x)
                masks.append(y)
            elif op == "rife.Warp":
                y = warp(x, v[ins[1]])
                warps.append((v[ins[1]], y))
            else:
                raise NotImplementedError(op)
            v[outs[0]] = y
        return v["out0"], warps, masks[-1]
    return f


def rife_for_app(layers):
    """Returns only the motion field: the app warps the full-resolution frames on the GPU."""
    net = rife(layers)

    def f(img0, img1, t):
        _, warps, mask = net(img0, img1, t)
        # The last two warps are the final ones; identify which source each belongs to by order.
        (fa, wa), (fb, wb) = warps[-2:]
        return tf.concat([fa, fb, mask, tf.reduce_mean(tf.abs(wa - wb), -1, keepdims=True)], -1)
    return f


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--cache", default="/tmp/weights")
    ap.add_argument("--out", default=os.path.join(os.path.dirname(__file__), "../app/src/main/assets/models"))
    a = ap.parse_args()
    os.makedirs(a.cache, exist_ok=True)
    os.makedirs(a.out, exist_ok=True)
    load = lambda p: torch.load(p, map_location="cpu", weights_only=False)
    tile = [tf.TensorSpec((1, SR_TILE, SR_TILE, 3), tf.float32)]

    # Real-ESRGAN "denoise strength 0.5", its default: the mean of the two published networks.
    g = load(fetch(ESRGAN + "realesr-general-x4v3.pth", a.cache))["params"]
    n = load(fetch(ESRGAN + "realesr-general-wdn-x4v3.pth", a.cache))["params"]
    general = {k: (g[k] + n[k]) / 2 for k in g}
    anime = load(fetch(ESRGAN + "realesr-animevideov3.pth", a.cache))["params"]
    for name, sd in (("detail_x4", general), ("animation_x4", anime)):
        out = os.path.join(a.out, name + ".tflite")
        save(compact(sd, 4), tile, out)
        check(out, lambda x: compact_torch(sd, x, 4))

    for s in (2, 3, 4):
        sd = load(fetch(QUICKSR + f"quicksrnet_medium_{s}x_checkpoint_float32.pth.tar", a.cache))
        sd = sd.get("state_dict", sd)
        out = os.path.join(a.out, f"fast_x{s}.tflite")
        save(quicksr(sd, s), tile, out)
        check(out, lambda x: quicksr_torch(sd, x, s))

    layers = load_ncnn(fetch(RIFE + "param", a.cache, "rife-v4.6.param"),
                       fetch(RIFE + "bin", a.cache, "rife-v4.6.bin"))
    img = tf.TensorSpec((1, FLOW_H, FLOW_W, 3), tf.float32)
    save(rife_for_app(layers), [img, img, tf.TensorSpec((1, 1, 1, 1), tf.float32)],
         os.path.join(a.out, "motion.tflite"))


if __name__ == "__main__":
    main()
