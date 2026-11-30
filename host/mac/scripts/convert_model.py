"""Convert Depth Anything V2 Small (Hugging Face transformers weights) to a fixed-shape Core ML package.

Run by scripts/fetch-model.sh; it can also be run directly:

    python -I convert_model.py --weights-dir <dir> --out <path>.mlpackage \
        [--deployment-target macOS13|macOS15] [--input image|tensor] [--validate-images <dir>]

The package takes an RGB frame at 518x294 (width x height) and returns relative inverse depth
"depth" with shape 1x294x518 (larger = nearer, affine-ambiguous). ImageNet normalisation and the
position-embedding interpolation for this size are baked into the graph.

Input variants:
  image   ImageType "image" (RGB, scale 1/255): Core ML takes a CVPixelBuffer directly.
  tensor  TensorType "x", float32 1x3x294x518, RGB in 0..1.

Only depth-anything/Depth-Anything-V2-Small-hf (Apache-2.0) is supported; the converter refuses
weights whose config does not describe the Small model.
"""

import argparse
import inspect
import json
import os
import sys
import time

import numpy as np

WIDTH, HEIGHT = 518, 294
PATCH = 14
SMALL_HIDDEN_SIZE = 384
MEAN = (0.485, 0.456, 0.406)
STD = (0.229, 0.224, 0.225)


def log(message):
    print(f"convert_model: {message}", flush=True)


def patch_coremltools_cast():
    """coremltools 9.0 fails on `int(tensor)` / `bool(tensor)` of a folded 1-element constant
    (`dtype(x.val)` on a numpy array). Replace the frontend's `_cast` at runtime with a version
    that takes the single element first. The registered `_int` / `_bool` ops look the module
    global up at call time, so swapping the global is enough. Nothing on disk is modified."""
    from coremltools.converters.mil.frontend.torch import ops

    source = inspect.getsource(ops._cast)
    if "np.asarray(x.val).reshape(-1)[0]" in source:
        log("coremltools _cast already handles 1-element constants; no patch needed")
        return
    if "dtype(x.val)" not in source:
        log("coremltools _cast has an unexpected shape; leaving it unpatched")
        return

    mb = ops.mb
    get_inputs = ops._get_inputs

    def _cast(context, node, dtype, dtype_name):
        inputs = get_inputs(context, node, expected=1)
        x = inputs[0]
        if not (len(x.shape) == 0 or np.all([d == 1 for d in x.shape])):
            raise ValueError("input to cast must be either a scalar or a length 1 tensor")
        if x.can_be_folded_to_const():
            if not isinstance(x.val, dtype):
                res = mb.const(val=dtype(np.asarray(x.val).reshape(-1)[0]), name=node.name)
            else:
                res = x
        elif len(x.shape) > 0:
            x = mb.squeeze(x=x, name=node.name + "_item")
            res = mb.cast(x=x, dtype=dtype_name, name=node.name)
        else:
            res = mb.cast(x=x, dtype=dtype_name, name=node.name)
        context.add(res, node.name)

    ops._cast = _cast
    log("patched coremltools _cast in memory (1-element constant fix)")


def check_small(weights_dir):
    with open(os.path.join(weights_dir, "config.json"), encoding="utf-8") as f:
        config = json.load(f)
    hidden = config.get("backbone_config", {}).get("hidden_size")
    if config.get("model_type") != "depth_anything" or hidden != SMALL_HIDDEN_SIZE:
        sys.exit("convert_model: these weights are not Depth Anything V2 Small; refusing "
                 "(Base and Large are CC-BY-NC-4.0 and must not be used)")


def build_traced(weights_dir):
    import torch
    from transformers import AutoModelForDepthEstimation

    model = AutoModelForDepthEstimation.from_pretrained(weights_dir, local_files_only=True).eval()

    class Wrap(torch.nn.Module):
        def __init__(self, m):
            super().__init__()
            self.m = m
            self.register_buffer("mean", torch.tensor(MEAN).view(1, 3, 1, 1))
            self.register_buffer("std", torch.tensor(STD).view(1, 3, 1, 1))

        def forward(self, x):
            return self.m(pixel_values=(x - self.mean) / self.std).predicted_depth

    wrapped = Wrap(model).eval()
    example = torch.rand(1, 3, HEIGHT, WIDTH)

    # Bake the bicubic position-embedding interpolation for this one size into a constant so
    # the traced graph is static (no shape-dependent Python in the trace).
    emb = model.backbone.embeddings
    original = emb.interpolate_pos_encoding
    tokens = (HEIGHT // PATCH) * (WIDTH // PATCH) + 1
    with torch.no_grad():
        baked = original(torch.zeros(1, tokens, emb.position_embeddings.shape[-1]), HEIGHT, WIDTH).detach()
    emb.interpolate_pos_encoding = lambda embeddings, height, width: baked

    with torch.no_grad():
        traced = torch.jit.trace(wrapped, example, strict=False)
    return wrapped, traced


def convert(traced, input_kind, target):
    import coremltools as ct

    if input_kind == "image":
        inputs = [ct.ImageType(name="image", shape=(1, 3, HEIGHT, WIDTH), scale=1 / 255.0,
                               bias=[0, 0, 0], color_layout=ct.colorlayout.RGB)]
    else:
        inputs = [ct.TensorType(name="x", shape=(1, 3, HEIGHT, WIDTH), dtype=np.float32)]
    targets = {"macOS13": ct.target.macOS13, "macOS15": ct.target.macOS15}
    model = ct.convert(traced, inputs=inputs, outputs=[ct.TensorType(name="depth")],
                       compute_precision=ct.precision.FLOAT16,
                       minimum_deployment_target=targets[target],
                       convert_to="mlprogram")
    model.short_description = "Depth Anything V2 Small, 518x294, relative inverse depth (Apache-2.0)"
    model.author = "Depth Anything V2 authors; converted by Dreama Host"
    model.license = "Apache-2.0"
    model.version = "v2-small-518x294"
    return model


def load_rgb(path):
    """RGB uint8 HxWx3 stretched to the model size, or None when no image library is present."""
    try:
        from PIL import Image
        with Image.open(path) as im:
            return np.asarray(im.convert("RGB").resize((WIDTH, HEIGHT), Image.BILINEAR))
    except ImportError:
        pass
    try:
        import cv2
        bgr = cv2.imread(path)
        if bgr is None:
            return None
        return cv2.resize(bgr, (WIDTH, HEIGHT), interpolation=cv2.INTER_AREA)[:, :, ::-1].copy()
    except ImportError:
        return None


def synthetic_rgb(seed):
    """Deterministic test picture: a vertical gradient (floor/ceiling cue) with a few blocks."""
    rng = np.random.default_rng(seed)
    y = np.linspace(0, 1, HEIGHT, dtype=np.float32)[:, None, None]
    img = np.broadcast_to(np.concatenate([y * 200, y * 150 + 50, 255 - y * 200], axis=2), (HEIGHT, WIDTH, 3)).copy()
    for _ in range(6):
        x0, y0 = int(rng.integers(0, WIDTH - 80)), int(rng.integers(0, HEIGHT - 60))
        img[y0:y0 + int(rng.integers(30, 120)), x0:x0 + int(rng.integers(40, 160))] = rng.integers(0, 255, 3)
    return img.astype(np.uint8)


def validate(mlpackage, wrapped, input_kind, images_dir):
    import coremltools as ct
    import torch

    pictures = []
    if images_dir:
        for name in sorted(os.listdir(images_dir)):
            if name.lower().endswith((".png", ".jpg", ".jpeg")):
                rgb = load_rgb(os.path.join(images_dir, name))
                if rgb is not None:
                    pictures.append((name, rgb))
            if len(pictures) == 4:
                break
    if not pictures:
        pictures = [(f"synthetic-{i}", synthetic_rgb(i)) for i in range(3)]

    if input_kind == "image":
        try:
            from PIL import Image
        except ImportError:
            log("validation skipped: Pillow is needed to feed an image input from Python")
            return None

    model = ct.models.MLModel(mlpackage, compute_units=ct.ComputeUnit.CPU_AND_NE)
    worst_corr, worst_err = 1.0, 0.0
    for name, rgb in pictures:
        x = (rgb.astype(np.float32) / 255.0).transpose(2, 0, 1)[None].copy()
        with torch.no_grad():
            ref = wrapped(torch.from_numpy(x)).numpy().reshape(HEIGHT, WIDTH)
        if input_kind == "image":
            out = model.predict({"image": Image.fromarray(rgb)})["depth"]
        else:
            out = model.predict({"x": x})["depth"]
        out = np.asarray(out, dtype=np.float32).reshape(HEIGHT, WIDTH)
        corr = float(np.corrcoef(out.ravel(), ref.ravel())[0, 1])
        span = float(np.percentile(ref, 99.5) - np.percentile(ref, 0.5)) or 1e-6
        err = float(np.abs(out - ref).mean() / span)
        worst_corr, worst_err = min(worst_corr, corr), max(worst_err, err)
        log(f"validate {name}: corr {corr:.5f}, mean abs err {err * 100:.3f}% of the p0.5..p99.5 range")
    log(f"validation worst: corr {worst_corr:.5f}, mean abs err {worst_err * 100:.3f}%")
    if worst_corr < 0.99:
        sys.exit("convert_model: Core ML output does not match PyTorch (corr < 0.99)")
    return {"corr": worst_corr, "err": worst_err}


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--weights-dir", required=True)
    parser.add_argument("--out", required=True, help="output .mlpackage path")
    parser.add_argument("--deployment-target", choices=["macOS13", "macOS15"], default="macOS13")
    parser.add_argument("--input", choices=["image", "tensor"], default="image")
    parser.add_argument("--validate-images", help="directory with a few PNG/JPEG frames for the check")
    parser.add_argument("--no-validate", action="store_true")
    args = parser.parse_args()

    check_small(args.weights_dir)
    patch_coremltools_cast()
    t0 = time.perf_counter()
    wrapped, traced = build_traced(args.weights_dir)
    log(f"traced at {WIDTH}x{HEIGHT} in {time.perf_counter() - t0:.1f} s")
    t1 = time.perf_counter()
    model = convert(traced, args.input, args.deployment_target)
    out = os.path.abspath(args.out)
    if not out.endswith(".mlpackage"):
        sys.exit("convert_model: --out must end in .mlpackage")
    model.save(out)
    log(f"converted ({args.input} input, {args.deployment_target}) in {time.perf_counter() - t1:.1f} s -> {out}")
    if not args.no_validate:
        validate(out, wrapped, args.input, args.validate_images)


if __name__ == "__main__":
    main()
