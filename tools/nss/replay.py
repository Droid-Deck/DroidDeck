"""Arm NSS v1 High 2x static replay. Run from a scratch directory."""

import argparse
import hashlib
import sys
from pathlib import Path
from types import ModuleType

import numpy as np
import torch
from PIL import Image

torch.set_num_threads(6)


def load_model(gym, checkpoint):
    if hashlib.sha256(checkpoint.read_bytes()).hexdigest() != (
        "988530ba6f250f9af3a58c7781f3649733b812b5d59ff4cb259b5cfbb7f03905"
    ):
        raise ValueError("Expected Arm NSS v1.0.1 High FP32")
    # Skip the training package initializer, which imports ExecuTorch.
    sys.path.insert(0, str(gym / "src"))
    for name in ("ng_model_gym.core.model", "ng_model_gym.core.model.layers"):
        module = ModuleType(name)
        module.__path__ = [str(gym / "src" / name.replace(".", "/"))]
        sys.modules[name] = module
    from ng_model_gym.usecases.nss.model.model_blocks_v1 import AutoEncoderV1

    model = AutoEncoderV1()
    weights = torch.load(checkpoint, weights_only=True, map_location="cpu")
    model.load_state_dict(
        {
            k.removeprefix("autoencoder."): v
            for k, v in weights["model_state_dict"].items()
        }
    )
    return model.eval()


def lut(row, col):
    # At 2x each jitter phase occupies one position in a repeating 2x2 tile.
    offsets = [(y, x) for x in range(-2, 4) for y in range(-2, 4)]
    table = torch.zeros(1, 6, 4, 9)
    for i in range(4):
        taps = [
            (y * y + x * x, j, y, x)
            for j, (y, x) in enumerate(offsets)
            if (i // 2 + y) % 2 == row and (i % 2 + x) % 2 == col
        ]
        for t, (_, j, y, x) in enumerate(sorted(taps)):
            table[0, 2:, i, t] = torch.tensor([1, y, x, j])
    return table


def raw(path, channels, height, width):
    data = np.fromfile(path, dtype=np.float32).reshape(1, channels, height, width)
    if not np.isfinite(data).all():
        raise ValueError(f"Invalid output in {path}")
    return torch.from_numpy(data)


def srgb(x):
    return torch.where(
        x <= 0.0031308, 12.92 * x, 1.055 * x.clamp_min(0) ** (1 / 2.4) - 0.055
    ).clamp(0, 1)


def save(x, path):
    Image.fromarray((x[0].permute(1, 2, 0) * 255).round().byte().numpy()).save(path)


@torch.no_grad()
def run(args):
    if (
        min(args.height, args.width) < 8
        or args.height % 2
        or args.width % 2
        or args.frames < 1
    ):
        raise ValueError(
            "Use positive frame count and even input dimensions of at least 8"
        )
    model = load_model(args.gym, args.checkpoint)
    from ng_model_gym.usecases.nss.model.torch_postprocess.pipeline import (
        postprocess_torch,
    )
    from ng_model_gym.usecases.nss.model.torch_preprocess.pipeline import (
        preprocess_torch,
    )

    h, w = args.height, args.width
    ph, pw = (h + 7) // 8 * 8, (w + 7) // 8 * 8
    source = (
        Image.open(args.image)
        .convert("RGB")
        .resize((2 * w, 2 * h), Image.Resampling.LANCZOS)
    )
    ref = torch.from_numpy(np.array(source)).permute(2, 0, 1)[None].float() / 255
    linear = torch.where(ref <= 0.04045, ref / 12.92, ((ref + 0.055) / 1.055) ** 2.4)
    out = args.out
    out.mkdir(exist_ok=True, parents=True)
    save(ref, out / "reference.png")
    shape = (1, 3, h, w)
    state = {
        "history": torch.zeros_like(ref),
        "motion_lr": torch.zeros(1, 2, h, w),
        "depth": torch.full((1, 1, h, w), 0.5),
        "depth_params": torch.tensor([[0.0, 0.0, 1.0, 0.0]]),
        "exposure": torch.ones(1, 1, 1, 1),
        "render_size": torch.tensor([[h, w]]).float(),
        "temporal_params_tm1": torch.zeros(1, 4, ph, pw),
        "derivative_tm1": torch.zeros(1, 4, h, w),
    }
    for frame in range(args.frames):
        y, x = divmod(frame % 4, 2)
        if args.fixed:
            y = x = 0
        state["colour_linear"] = linear[:, :, y::2, x::2].contiguous()
        state["jitter"] = torch.tensor([y - 0.5, x - 0.5]).reshape(1, 2, 1, 1) * 0.5
        features, deriv, _, nearest = preprocess_torch(
            state,
            input_shape=shape,
            process_shape=shape,
            pad_shape=(1, 3, ph, pw),
            depth_shape=(1, 1, h // 2, w // 2),
            preprocess_half_res_input=False,
            depth_scatter_quarter_res_input=False,
            packed_nearest_offset_quad=False,
            nss_v1_luma_derivative=True,
            nss_v1_low_mid_luma_derivative=False,
        )
        if frame == 0 and args.export:
            torch.onnx.export(
                model,
                features,
                args.export,
                dynamo=False,
                opset_version=17,
                input_names=["features"],
                output_names=["kernel", "feedback"],
            )
        features.contiguous().numpy().tofile(out / f"{frame}.raw")
        if args.backend:
            from odin import execute

            folder = execute(args, frame)
            kernel = raw(folder / "kernel.raw", 36, ph // 4, pw // 4)
            feedback = raw(folder / "feedback.raw", 4, ph, pw)
            for name, result, tensor in zip(
                ("kernel", "feedback"), (kernel, feedback), model(features)
            ):
                print(name, "MAE vs FP32", (tensor - result).abs().mean().item())
        else:
            kernel, feedback = model(features)
        history, _ = postprocess_torch(
            in_color=state["colour_linear"],
            in_history=state["history"],
            in_kpn_params=kernel,
            in_temporal_params=feedback,
            in_motion=state["motion_lr"],
            in_nearest_depth_off=nearest,
            in_exposure=state["exposure"],
            in_offset_lut=lut(y, x),
            in_idx_modulo=torch.tensor([2.0, 2.0]).reshape(1, 1, 1, 2),
            in_reset=torch.full((1, 1, 1, 1), float(frame == 0)),
            output_shape=tuple(ref.shape),
            preprocess_half_res_input=False,
            use_sparse_filter_2x2=False,
            use_history_catmull=True,
            packed_nearest_offset_quad=False,
            sharp_theta=True,
            filter_kernel_taps=9,
        )
        state.update(
            history=history, temporal_params_tm1=feedback, derivative_tm1=deriv
        )
        print(
            frame,
            features.shape,
            kernel.shape,
            feedback.shape,
            srgb(history).mean().item(),
            flush=True,
        )
    save(srgb(history), out / "nss.png")
    save(srgb(state["colour_linear"]), out / "input.png")


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("image", type=Path)
    p.add_argument("out", type=Path)
    p.add_argument("--gym", type=Path, default=Path("gym"))
    p.add_argument("--checkpoint", type=Path, default=Path("nss_v1_0_1_high_fp32.pt"))
    p.add_argument("--export", type=Path)
    p.add_argument("--backend", choices=["Htp", "Gpu"])
    p.add_argument("--serial")
    p.add_argument("--adb", default="adb")
    p.add_argument("--frames", type=int, default=4)
    p.add_argument("--fixed", action="store_true")
    p.add_argument("--width", type=int, default=640)
    p.add_argument("--height", type=int, default=360)
    run(p.parse_args())
