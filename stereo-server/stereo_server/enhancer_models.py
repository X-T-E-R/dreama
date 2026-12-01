# SPDX-License-Identifier: GPL-3.0-or-later
"""Pure PyTorch model architectures for headless VSR (SPAN / SRVGGNetCompact) and Practical-RIFE VFI.

Third-party model architectures & licenses (code derived from public specifications;
weights are downloaded separately by the user and never bundled in-repo):
- SPAN (Swift Parameter-free Attention Network): Apache-2.0 (hongyuanyu/SPAN; neosr/spandrel no_norm).
- SRVGGNetCompact (Compact / UltraCompact): BSD-3-Clause (xinntao/Real-ESRGAN).
- Practical-RIFE IFNet (v4.22-lite / v4.25 / v4.22): MIT (hzwer/Practical-RIFE).
"""

from __future__ import annotations

import logging
import math
from pathlib import Path
from typing import Any

import torch
import torch.nn as nn
import torch.nn.functional as F
from safetensors.torch import load_file as load_safetensors

LOGGER = logging.getLogger("stereo_server.enhancer_models")


# ---------------------------------------------------------------------------
# Checkpoint Loading Helpers
# ---------------------------------------------------------------------------


def extract_state_dict(raw: Any, path: Path) -> dict[str, torch.Tensor]:
    if isinstance(raw, dict):
        for key in ("params_ema", "params", "state_dict", "model", "net_g"):
            sub = raw.get(key)
            if isinstance(sub, dict) and sub:
                raw = sub
                break
    if not isinstance(raw, dict):
        raise ValueError(f"Unsupported checkpoint container in {path.name}")
    cleaned: dict[str, torch.Tensor] = {}
    for k, v in raw.items():
        if isinstance(v, torch.Tensor):
            cleaned[str(k)] = v
    if not cleaned:
        raise ValueError(f"No tensors found in checkpoint {path.name}")
    return cleaned


def load_checkpoint_dict(path: Path) -> dict[str, torch.Tensor]:
    if path.suffix.lower() == ".safetensors":
        return load_safetensors(str(path))
    try:
        raw = torch.load(str(path), map_location="cpu", weights_only=True)
    except Exception as exc:
        LOGGER.warning(
            "Checkpoint %s required legacy pickle fallback (weights_only=False: %s); load only trusted local weights",
            path.name,
            type(exc).__name__,
        )
        raw = torch.load(str(path), map_location="cpu", weights_only=False)
    return extract_state_dict(raw, path)


# ---------------------------------------------------------------------------
# Architecture 1: SPAN (Swift Parameter-free Attention Network, Apache-2.0)
# ---------------------------------------------------------------------------


class Conv3XC(nn.Module):
    """Reparameterizable 3x3 block that fuses once into a single 3x3 conv for inference."""

    def __init__(self, c_in: int, c_out: int, gain1: int = 2, s: int = 1, bias: bool = True, relu: bool = False) -> None:
        super().__init__()
        self.stride = s
        self.has_relu = relu
        self._fused = False
        self.sk = nn.Conv2d(c_in, c_out, kernel_size=1, padding=0, stride=s, bias=bias)
        self.conv = nn.Sequential(
            nn.Conv2d(c_in, c_in * gain1, kernel_size=1, padding=0, bias=bias),
            nn.Conv2d(c_in * gain1, c_out * gain1, kernel_size=3, stride=s, padding=0, bias=bias),
            nn.Conv2d(c_out * gain1, c_out, kernel_size=1, padding=0, bias=bias),
        )
        self.eval_conv = nn.Conv2d(c_in, c_out, kernel_size=3, padding=1, stride=s, bias=bias)
        self.eval_conv.weight.requires_grad_(False)
        if self.eval_conv.bias is not None:
            self.eval_conv.bias.requires_grad_(False)

    @torch.no_grad()
    def fuse_for_inference(self) -> None:
        """Fuse training branches (conv + sk) into `eval_conv` once after loading weights."""
        w1 = self.conv[0].weight.detach().float()
        b1 = self.conv[0].bias.detach().float()
        w2 = self.conv[1].weight.detach().float()
        b2 = self.conv[1].bias.detach().float()
        w3 = self.conv[2].weight.detach().float()
        b3 = self.conv[2].bias.detach().float()

        w = F.conv2d(w1.flip(2, 3).permute(1, 0, 2, 3), w2, padding=2, stride=1).flip(2, 3).permute(1, 0, 2, 3)
        b = (w2 * b1.reshape(1, -1, 1, 1)).sum((1, 2, 3)) + b2

        w_cat = F.conv2d(w.flip(2, 3).permute(1, 0, 2, 3), w3, padding=0, stride=1).flip(2, 3).permute(1, 0, 2, 3)
        b_cat = (w3 * b.reshape(1, -1, 1, 1)).sum((1, 2, 3)) + b3

        sk_w = F.pad(self.sk.weight.detach().float(), [1, 1, 1, 1])
        sk_b = self.sk.bias.detach().float()

        self.eval_conv.weight.copy_((w_cat + sk_w).to(self.eval_conv.weight.dtype).contiguous())
        if self.eval_conv.bias is not None:
            self.eval_conv.bias.copy_((b_cat + sk_b).to(self.eval_conv.bias.dtype).contiguous())
        self._fused = True

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        if self.training:
            out = self.conv(F.pad(x, (1, 1, 1, 1), mode="constant", value=0.0)) + self.sk(x)
        else:
            if not self._fused:
                self.fuse_for_inference()
            out = self.eval_conv(x)
        if self.has_relu:
            out = F.leaky_relu(out, negative_slope=0.05)
        return out


class SPAB(nn.Module):
    """Swift Parameter-free Attention Block."""

    def __init__(self, channels: int) -> None:
        super().__init__()
        self.c1_r = Conv3XC(channels, channels, gain1=2, s=1)
        self.c2_r = Conv3XC(channels, channels, gain1=2, s=1)
        self.c3_r = Conv3XC(channels, channels, gain1=2, s=1)
        self.act1 = nn.SiLU(inplace=True)

    def fuse_for_inference(self) -> None:
        self.c1_r.fuse_for_inference()
        self.c2_r.fuse_for_inference()
        self.c3_r.fuse_for_inference()

    def forward(self, x: torch.Tensor) -> tuple[torch.Tensor, torch.Tensor]:
        out1 = self.c1_r(x)
        out2 = self.c2_r(self.act1(out1))
        out3 = self.c3_r(self.act1(out2))
        sim_att = torch.sigmoid(out3) - 0.5
        out = (out3 + x) * sim_att
        return out, out1


class SPAN(nn.Module):
    """Swift Parameter-free Attention Network (6x SPAB, ~410k params, CUDA Graph safe)."""

    def __init__(
        self,
        num_in_ch: int = 3,
        num_out_ch: int = 3,
        feature_channels: int = 48,
        upscale: int = 2,
        norm: bool = True,
        img_range: float = 255.0,
        rgb_mean: tuple[float, float, float] = (0.4488, 0.4371, 0.4040),
    ) -> None:
        super().__init__()
        self.upscale = upscale
        self.img_range = img_range
        self.use_norm = norm
        self.register_buffer("_rgb_mean", torch.tensor(rgb_mean, dtype=torch.float32).view(1, 3, 1, 1), persistent=False)
        if not norm:
            self.register_buffer("no_norm", torch.zeros(1))

        self.conv_1 = Conv3XC(num_in_ch, feature_channels, gain1=2, s=1)
        self.block_1 = SPAB(feature_channels)
        self.block_2 = SPAB(feature_channels)
        self.block_3 = SPAB(feature_channels)
        self.block_4 = SPAB(feature_channels)
        self.block_5 = SPAB(feature_channels)
        self.block_6 = SPAB(feature_channels)
        self.conv_cat = nn.Conv2d(feature_channels * 4, feature_channels, kernel_size=1, padding=0, bias=True)
        self.conv_2 = Conv3XC(feature_channels, feature_channels, gain1=2, s=1)
        self.upsampler = nn.Sequential(
            nn.Conv2d(feature_channels, num_out_ch * (upscale * upscale), kernel_size=3, padding=1, bias=True),
            nn.PixelShuffle(upscale),
        )

    def fuse_for_inference(self) -> None:
        self.conv_1.fuse_for_inference()
        for blk in (self.block_1, self.block_2, self.block_3, self.block_4, self.block_5, self.block_6):
            blk.fuse_for_inference()
        self.conv_2.fuse_for_inference()

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        if self.use_norm:
            x = (x - self._rgb_mean.to(dtype=x.dtype)) * self.img_range
        out_feature = self.conv_1(x)
        out_b1, _ = self.block_1(out_feature)
        out_b2, _ = self.block_2(out_b1)
        out_b3, _ = self.block_3(out_b2)
        out_b4, _ = self.block_4(out_b3)
        out_b5, _ = self.block_5(out_b4)
        out_b6, out_b5_2 = self.block_6(out_b5)
        out_b6 = self.conv_2(out_b6)
        out = self.conv_cat(torch.cat([out_feature, out_b6, out_b1, out_b5_2], dim=1))
        return self.upsampler(out)


# ---------------------------------------------------------------------------
# Architecture 2: SRVGGNetCompact (Compact / UltraCompact, BSD-3-Clause)
# ---------------------------------------------------------------------------


class SRVGGNetCompact(nn.Module):
    """Compact VGG-style residual upscaler (Compact 16c / UltraCompact 8c)."""

    def __init__(
        self,
        num_in_ch: int = 3,
        num_out_ch: int = 3,
        num_feat: int = 64,
        num_conv: int = 16,
        upscale: int = 2,
        act_type: str = "prelu",
    ) -> None:
        super().__init__()
        self.upscale = upscale
        self.body = nn.ModuleList()

        def _make_act() -> nn.Module:
            if act_type == "prelu":
                return nn.PReLU(num_parameters=num_feat)
            if act_type == "relu":
                return nn.ReLU(inplace=True)
            return nn.LeakyReLU(negative_slope=0.1, inplace=True)

        self.body.append(nn.Conv2d(num_in_ch, num_feat, 3, 1, 1))
        self.body.append(_make_act())
        for _ in range(num_conv):
            self.body.append(nn.Conv2d(num_feat, num_feat, 3, 1, 1))
            self.body.append(_make_act())
        self.body.append(nn.Conv2d(num_feat, num_out_ch * upscale * upscale, 3, 1, 1))
        self.upsampler = nn.PixelShuffle(upscale)

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        out = x
        for layer in self.body:
            out = layer(out)
        out = self.upsampler(out)
        base = F.interpolate(x, scale_factor=self.upscale, mode="nearest")
        return out + base


def load_vsr_model(path: Path, device: torch.device) -> tuple[nn.Module, str, int]:
    """Auto-detect SPAN or SRVGGNetCompact from checkpoint keys and return `(model, arch_name, scale)`."""
    sd = load_checkpoint_dict(path)

    if "conv_1.sk.weight" in sd and "upsampler.0.weight" in sd:
        feat_ch, in_ch = int(sd["conv_1.sk.weight"].shape[0]), int(sd["conv_1.sk.weight"].shape[1])
        out_up_ch = int(sd["upsampler.0.weight"].shape[0])
        scale = int(round(math.sqrt(out_up_ch / max(1, in_ch))))
        norm = "no_norm" not in sd
        model = SPAN(
            num_in_ch=in_ch,
            num_out_ch=in_ch,
            feature_channels=feat_ch,
            upscale=scale,
            norm=norm,
        )
        if not norm:
            sd = {**sd, "no_norm": torch.zeros(1)}
        model.load_state_dict(sd, strict=True)
        model.fuse_for_inference()
        arch = f"SPAN({feat_ch}c,x{scale})"
    elif "body.0.weight" in sd:
        feat_ch, in_ch = int(sd["body.0.weight"].shape[0]), int(sd["body.0.weight"].shape[1])
        body_indices = sorted(
            int(k.split(".")[1])
            for k in sd
            if k.startswith("body.") and k.endswith(".weight") and k.split(".")[1].isdigit()
        )
        max_idx = body_indices[-1]
        out_up_ch = int(sd[f"body.{max_idx}.weight"].shape[0])
        scale = int(round(math.sqrt(out_up_ch / max(1, in_ch))))
        num_conv = max(1, (max_idx - 2) // 2)
        act_type = "prelu" if "body.1.weight" in sd else "leakyrelu"
        model = SRVGGNetCompact(
            num_in_ch=in_ch,
            num_out_ch=in_ch,
            num_feat=feat_ch,
            num_conv=num_conv,
            upscale=scale,
            act_type=act_type,
        )
        model.load_state_dict(sd, strict=True)
        tier_name = "UltraCompact" if num_conv <= 8 else "Compact"
        arch = f"SRVGGNet{tier_name}({feat_ch}f,{num_conv}c,x{scale})"
    else:
        raise ValueError(f"Unrecognized VSR checkpoint architecture in {path.name}")

    dtype = torch.float16 if device.type == "cuda" else torch.float32
    model = model.to(device=device, dtype=dtype).eval()
    if device.type == "cuda":
        model = model.to(memory_format=torch.channels_last)
    return model, arch, scale


# ---------------------------------------------------------------------------
# Architecture 3: Practical-RIFE IFNet (v4.22-lite / v4.25 / v4.22, MIT)
# ---------------------------------------------------------------------------


def _rife_conv(in_planes: int, out_planes: int, kernel_size: int = 3, stride: int = 1, padding: int = 1) -> nn.Sequential:
    return nn.Sequential(
        nn.Conv2d(in_planes, out_planes, kernel_size=kernel_size, stride=stride, padding=padding, bias=True),
        nn.LeakyReLU(0.2, inplace=True),
    )


class _RifeHead(nn.Module):
    def __init__(self, hidden_c: int = 16, out_c: int = 4) -> None:
        super().__init__()
        self.cnn0 = nn.Conv2d(3, hidden_c, 3, 2, 1)
        self.cnn1 = nn.Conv2d(hidden_c, hidden_c, 3, 1, 1)
        self.cnn2 = nn.Conv2d(hidden_c, hidden_c, 3, 1, 1)
        self.cnn3 = nn.ConvTranspose2d(hidden_c, out_c, 4, 2, 1)
        self.relu = nn.LeakyReLU(0.2, inplace=True)

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        x = self.relu(self.cnn0(x))
        x = self.relu(self.cnn1(x))
        x = self.relu(self.cnn2(x))
        return self.cnn3(x)


class _RifeResConv(nn.Module):
    def __init__(self, c: int) -> None:
        super().__init__()
        self.conv = nn.Conv2d(c, c, 3, 1, 1)
        self.beta = nn.Parameter(torch.ones((1, c, 1, 1)))
        self.relu = nn.LeakyReLU(0.2, inplace=True)
        self._fused = False

    @torch.no_grad()
    def fuse_for_inference(self) -> None:
        """Algebraically fold `conv(x) * beta + x` into `conv` once for zero-overhead inference."""
        if self._fused:
            return
        w = self.conv.weight.detach().float()
        beta = self.beta.detach().float().view(-1, 1, 1, 1)
        w_fused = w * beta
        c = w_fused.shape[0]
        idx = torch.arange(c, device=w_fused.device)
        w_fused[idx, idx, 1, 1] += 1.0
        self.conv.weight.copy_(w_fused.to(self.conv.weight.dtype))
        if self.conv.bias is not None:
            b_fused = self.conv.bias.detach().float() * beta.view(-1)
            self.conv.bias.copy_(b_fused.to(self.conv.bias.dtype))
        self._fused = True

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        if self._fused:
            return self.relu(self.conv(x))
        return self.relu(self.conv(x) * self.beta + x)


class _RifeIFBlock(nn.Module):
    def __init__(self, in_planes: int, c: int) -> None:
        super().__init__()
        self.conv0 = nn.Sequential(
            _rife_conv(in_planes, c // 2, 3, 2, 1),
            _rife_conv(c // 2, c, 3, 2, 1),
        )
        self.convblock = nn.Sequential(*(_RifeResConv(c) for _ in range(8)))
        self.lastconv = nn.Sequential(
            nn.ConvTranspose2d(c, 4 * 13, 4, 2, 1),
            nn.PixelShuffle(2),
        )

    def forward(self, x: torch.Tensor, flow: torch.Tensor | None, scale: float) -> tuple[torch.Tensor, torch.Tensor, torch.Tensor]:
        if scale != 1.0:
            x = F.interpolate(x, scale_factor=1.0 / scale, mode="bilinear", align_corners=False)
            if flow is not None:
                flow = F.interpolate(flow, scale_factor=1.0 / scale, mode="bilinear", align_corners=False) * (1.0 / scale)
        if flow is not None:
            x = torch.cat((x, flow), dim=1)
        feat = self.convblock(self.conv0(x))
        tmp = self.lastconv(feat)
        if scale != 1.0:
            tmp = F.interpolate(tmp, scale_factor=scale, mode="bilinear", align_corners=False)
        out_flow = tmp[:, :4] * scale
        mask = tmp[:, 4:5]
        out_feat = tmp[:, 5:]
        return out_flow, mask, out_feat


class RifeIFNet(nn.Module):
    """Practical-RIFE v4.22-lite / v4.25 / v4.22 inference-only IFNet (CUDA Graph safe)."""

    def __init__(
        self,
        *,
        head_hidden: int = 16,
        head_out: int = 4,
        block_channels: tuple[int, ...] = (192, 128, 64, 32),
        base_scales: tuple[float, ...] = (8.0, 4.0, 2.0, 1.0),
    ) -> None:
        super().__init__()
        self.encode = _RifeHead(head_hidden, head_out)
        in0 = 7 + 2 * head_out
        in_next = 8 + 4 + 2 * head_out + 8
        self.num_blocks = len(block_channels)
        self.base_scales = base_scales
        for i, c in enumerate(block_channels):
            setattr(self, f"block{i}", _RifeIFBlock(in0 if i == 0 else in_next, c))
        self._grid_cache: dict[tuple[int, int, int, torch.device, torch.dtype], torch.Tensor] = {}

    def fuse_for_inference(self) -> None:
        for i in range(self.num_blocks):
            blk: _RifeIFBlock = getattr(self, f"block{i}")
            for rc in blk.convblock:
                if isinstance(rc, _RifeResConv):
                    rc.fuse_for_inference()

    def _base_grid(self, b: int, h: int, w: int, device: torch.device, dtype: torch.dtype) -> torch.Tensor:
        key = (b, h, w, device, dtype)
        g = self._grid_cache.get(key)
        if g is None:
            tx = torch.linspace(-1.0, 1.0, w, device=device, dtype=dtype).view(1, 1, 1, w).expand(b, 1, h, w)
            ty = torch.linspace(-1.0, 1.0, h, device=device, dtype=dtype).view(1, 1, h, 1).expand(b, 1, h, w)
            g = torch.cat((tx, ty), dim=1).contiguous()
            self._grid_cache[key] = g
        return g

    def _warp(self, img: torch.Tensor, flow: torch.Tensor) -> torch.Tensor:
        b, _, h, w = flow.shape
        base = self._base_grid(b, h, w, flow.device, flow.dtype)
        norm_flow = torch.cat(
            (
                flow[:, 0:1] / ((float(w) - 1.0) * 0.5),
                flow[:, 1:2] / ((float(h) - 1.0) * 0.5),
            ),
            dim=1,
        )
        grid = (base + norm_flow).permute(0, 2, 3, 1)
        pad_mode = "reflection" if img.device.type == "mps" else "border"
        return F.grid_sample(img, grid, mode="bilinear", padding_mode=pad_mode, align_corners=True)

    def forward(
        self,
        img0: torch.Tensor,
        img1: torch.Tensor,
        timestep: float = 0.5,
        flow_scale: float = 1.0,
    ) -> torch.Tensor:
        f0 = self.encode(img0)
        f1 = self.encode(img1)
        ts = torch.full((img0.shape[0], 1, img0.shape[2], img0.shape[3]), float(timestep), device=img0.device, dtype=img0.dtype)
        warped0 = img0
        warped1 = img1
        flow: torch.Tensor | None = None
        mask: torch.Tensor | None = None
        feat: torch.Tensor | None = None

        for i in range(self.num_blocks):
            blk: _RifeIFBlock = getattr(self, f"block{i}")
            sc = self.base_scales[i] / flow_scale
            if flow is None:
                flow, mask, feat = blk(torch.cat((img0, img1, f0, f1, ts), dim=1), None, scale=sc)
            else:
                assert mask is not None and feat is not None
                wf0 = self._warp(f0, flow[:, :2])
                wf1 = self._warp(f1, flow[:, 2:4])
                fd, mask, feat = blk(torch.cat((warped0, warped1, wf0, wf1, ts, mask, feat), dim=1), flow, scale=sc)
                flow = flow + fd
            warped0 = self._warp(img0, flow[:, :2])
            warped1 = self._warp(img1, flow[:, 2:4])

        assert mask is not None
        alpha = torch.sigmoid(mask)
        return (warped0 * alpha + warped1 * (1.0 - alpha)).clamp(0.0, 1.0)


def load_rife_model(path: Path, device: torch.device) -> tuple[RifeIFNet, str]:
    """Auto-detect Practical-RIFE v4.22-lite / v4.25 / v4.22 from checkpoint tensors."""
    raw_sd = load_checkpoint_dict(path)
    sd = {k[7:] if k.startswith("module.") else k: v for k, v in raw_sd.items()}
    infer_sd = {k: v for k, v in sd.items() if k.startswith(("encode.", "block"))}

    head_hidden = int(infer_sd["encode.cnn0.weight"].shape[0])
    head_out = int(infer_sd["encode.cnn3.weight"].shape[1])
    block_chs: list[int] = []
    idx = 0
    while f"block{idx}.conv0.1.0.weight" in infer_sd:
        block_chs.append(int(infer_sd[f"block{idx}.conv0.1.0.weight"].shape[0]))
        idx += 1
    if not block_chs:
        raise ValueError(f"No IFBlock tensors found in RIFE checkpoint {path.name}")

    if len(block_chs) == 5:
        base_scales: tuple[float, ...] = (16.0, 8.0, 4.0, 2.0, 1.0)
        variant = "RIFE-v4.25"
    else:
        base_scales = (8.0, 4.0, 2.0, 1.0)
        variant = "RIFE-v4.22-lite" if head_hidden <= 16 else "RIFE-v4.22"

    model = RifeIFNet(
        head_hidden=head_hidden,
        head_out=head_out,
        block_channels=tuple(block_chs),
        base_scales=base_scales,
    )
    model.load_state_dict(infer_sd, strict=True)
    model.fuse_for_inference()
    dtype = torch.float16 if device.type == "cuda" else torch.float32
    model = model.to(device=device, dtype=dtype).eval()
    if device.type == "cuda":
        model = model.to(memory_format=torch.channels_last)
    return model, f"{variant}({','.join(str(c) for c in block_chs)})"
