# SPDX-License-Identifier: MIT
#
# Self-contained stereo synthesis kernels & models adapted from nunif/iw3.
#
# The MIT License
#
# Copyright (C) 2019-2023 nagadomi <https://github.com/nagadomi/>
#
# Permission is hereby granted, free of charge, to any person obtaining a copy
# of this software and associated documentation files (the "Software"), to deal
# in the Software without restriction, including without limitation the rights
# to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
# copies of the Software, and to permit persons to whom the Software is
# furnished to do so, subject to the following conditions:
#
# The above copyright notice and this permission notice shall be included in
# all copies or substantial portions of the Software.
#
# THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
# IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
# FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
# AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
# LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
# OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
# THE SOFTWARE.

from __future__ import annotations

import sys
from pathlib import Path
from typing import Any

import torch
import torch.nn as nn
import torch.nn.functional as F

# ---------------------------------------------------------------------------
# Dilation primitives (from nunif/iw3/dilation.py)
# ---------------------------------------------------------------------------

_GAUSSIAN_KERNEL: dict[tuple[torch.device, torch.dtype], torch.Tensor] = {}


def edge_dilation_parse(edge_dilation: int | tuple[int, int] | list[int] | None) -> tuple[int, int]:
    if isinstance(edge_dilation, (list, tuple)):
        if len(edge_dilation) == 0:
            return 0, 0
        if len(edge_dilation) == 1:
            return int(edge_dilation[0]), int(edge_dilation[0])
        return int(edge_dilation[0]), int(edge_dilation[1])
    if isinstance(edge_dilation, int):
        return edge_dilation, edge_dilation
    if edge_dilation is None:
        return 0, 0
    raise ValueError(f"Unsupported edge_dilation type: {type(edge_dilation)}")


def _get_gaussian_kernel(device: torch.device, dtype: torch.dtype) -> torch.Tensor:
    key = (device, dtype)
    kernel = _GAUSSIAN_KERNEL.get(key)
    if kernel is None:
        kernel = (
            torch.tensor([[21, 31, 21], [31, 48, 31], [21, 31, 21]], dtype=dtype, device=device).reshape(1, 1, 3, 3)
            / 256.0
        )
        if len(_GAUSSIAN_KERNEL) >= 8:
            _GAUSSIAN_KERNEL.clear()
        _GAUSSIAN_KERNEL[key] = kernel
    return kernel


def _gaussian_blur(x: torch.Tensor) -> torch.Tensor:
    kernel = _get_gaussian_kernel(x.device, x.dtype)
    x = replication_pad2d(x, (1, 1, 1, 1))
    return F.conv2d(x, weight=kernel, bias=None, stride=1, padding=0, groups=1)


def dilate(mask: torch.Tensor, kernel_size: int | tuple[int, int] = 3) -> torch.Tensor:
    pad = (kernel_size[0] // 2, kernel_size[1] // 2) if isinstance(kernel_size, (list, tuple)) else kernel_size // 2
    return F.max_pool2d(mask, kernel_size=kernel_size, stride=1, padding=pad)


def erode(mask: torch.Tensor, kernel_size: int | tuple[int, int] = 3) -> torch.Tensor:
    pad = (kernel_size[0] // 2, kernel_size[1] // 2) if isinstance(kernel_size, (list, tuple)) else kernel_size // 2
    return -F.max_pool2d(-mask, kernel_size=kernel_size, stride=1, padding=pad)


def closing(mask: torch.Tensor, kernel_size: int | tuple[int, int] = 3, n_iter: int = 2) -> torch.Tensor:
    mask = mask.float()
    for _ in range(n_iter):
        mask = dilate(mask, kernel_size=kernel_size)
    for _ in range(n_iter):
        mask = erode(mask, kernel_size=kernel_size)
    return mask


def dilate_outer(mask: torch.Tensor, n_iter: int, base_width: int | None = None) -> torch.Tensor:
    if n_iter <= 0:
        return mask
    mask_dtype = mask.dtype
    if base_width is not None:
        n_iter = max(round(mask.shape[-1] / base_width * n_iter), 1)
    padded = F.pad(mask.float(), (n_iter, 0, 0, 0), mode="constant", value=0)
    out = F.max_pool2d(padded, kernel_size=(1, n_iter + 1), stride=1)
    return out.bool() if mask_dtype == torch.bool else out.to(mask_dtype)


def dilate_inner(mask: torch.Tensor, n_iter: int, base_width: int | None = None) -> torch.Tensor:
    if n_iter <= 0:
        return mask
    mask_dtype = mask.dtype
    if base_width is not None:
        n_iter = max(round(mask.shape[-1] / base_width * n_iter), 1)
    padded = F.pad(mask.float(), (0, n_iter, 0, 0), mode="constant", value=0)
    out = F.max_pool2d(padded, kernel_size=(1, n_iter + 1), stride=1)
    return out.bool() if mask_dtype == torch.bool else out.to(mask_dtype)


def edge_weight(x: torch.Tensor) -> torch.Tensor:
    max_v = F.max_pool2d(x, kernel_size=3, stride=1, padding=1)
    min_v = F.max_pool2d(x.neg(), kernel_size=3, stride=1, padding=1).neg()
    range_v = max_v - min_v
    range_c = range_v - range_v.mean(dim=[1, 2, 3], keepdim=True)
    range_s = range_c.pow(2).mean(dim=[1, 2, 3], keepdim=True).sqrt()
    w = (range_c / (range_s + 1e-6)).clamp(-3, 3)
    w_min, w_max = w.amin(dim=[1, 2, 3], keepdim=True), w.amax(dim=[1, 2, 3], keepdim=True)
    return (w - w_min) / ((w_max - w_min) + 1e-6)


@torch.inference_mode()
def dilate_edge(x: torch.Tensor, n: int | tuple[int, int]) -> torch.Tensor:
    x_iter, y_iter = edge_dilation_parse(n)
    xy_iter = min(x_iter, y_iter)
    x_iter -= xy_iter
    y_iter -= xy_iter
    for _ in range(xy_iter):
        w = edge_weight(x)
        x2 = dilate(_gaussian_blur(x), kernel_size=(3, 3))
        x = (x * (1 - w)) + (x2 * w)
    for _ in range(y_iter):
        w = edge_weight(x)
        x2 = dilate(_gaussian_blur(x), kernel_size=(3, 1))
        x = (x * (1 - w)) + (x2 * w)
    for _ in range(x_iter):
        w = edge_weight(x)
        x2 = dilate(_gaussian_blur(x), kernel_size=(1, 3))
        x = (x * (1 - w)) + (x2 * w)
    return x


def mask_closing(mask: torch.Tensor, kernel_size: int = 3, n_iter: int = 2) -> torch.Tensor:
    mask_org = mask.float()
    return (closing(mask_org, kernel_size=kernel_size, n_iter=n_iter) + mask_org).clamp(0, 1)


# ---------------------------------------------------------------------------
# Grid & mask helpers (from nunif/iw3/backward_warp.py)
# ---------------------------------------------------------------------------

_GRID_CACHE: dict[tuple[int, int, torch.device], torch.Tensor] = {}


def make_grid(batch: int, width: int, height: int, device: str | torch.device) -> torch.Tensor:
    dev = torch.device(device)
    key = (width, height, dev)
    base_grid = _GRID_CACHE.get(key)
    if base_grid is None:
        mesh_y, mesh_x = torch.meshgrid(
            torch.linspace(-1, 1, height, device=dev),
            torch.linspace(-1, 1, width, device=dev),
            indexing="ij",
        )
        base_grid = torch.stack((mesh_x, mesh_y), dim=0).unsqueeze(0)
        if len(_GRID_CACHE) >= 8:
            _GRID_CACHE.clear()
        _GRID_CACHE[key] = base_grid
    return base_grid.expand(batch, 2, height, width)


def pad_delta_y(delta_x: torch.Tensor) -> torch.Tensor:
    b, c, h, w = delta_x.shape
    return torch.stack([delta_x, torch.zeros_like(delta_x)], dim=2).reshape(b, c * 2, h, w)


def postprocess_hole_mask(
    mask_logits: torch.Tensor,
    target_size: tuple[int, int],
    threshold: float,
    inner_dilation: int = 0,
    outer_dilation: int = 0,
) -> torch.Tensor:
    base_width = mask_logits.shape[-1]
    mask_logits = closing(mask_logits, n_iter=1)
    if target_size != mask_logits.shape[-2:]:
        mask_logits = F.interpolate(mask_logits, size=target_size, mode="bilinear", align_corners=True, antialias=False)
    mask = torch.sigmoid(mask_logits) > threshold
    mask = dilate_inner(mask, n_iter=inner_dilation, base_width=base_width)
    mask = dilate_outer(mask, n_iter=outer_dilation, base_width=base_width)
    return mask


# ---------------------------------------------------------------------------
# Tensor permute, padding, attention & norm blocks (from nunif/modules)
# ---------------------------------------------------------------------------

def pixel_unshuffle(x: torch.Tensor, window_size: int | tuple[int, int]) -> torch.Tensor:
    b, c, h, w = x.shape
    sh, sw = window_size if isinstance(window_size, (list, tuple)) else (window_size, window_size)
    oh, ow = h // sh, w // sw
    return x.reshape(b, c, oh, sh, ow, sw).permute(0, 1, 3, 5, 2, 4).reshape(b, c * sh * sw, oh, ow)


def pixel_shuffle(x: torch.Tensor, window_size: int | tuple[int, int]) -> torch.Tensor:
    b, c, h, w = x.shape
    sh, sw = window_size if isinstance(window_size, (list, tuple)) else (window_size, window_size)
    oc = c // (sh * sw)
    return x.reshape(b, oc, sh, sw, h, w).permute(0, 1, 4, 2, 5, 3).reshape(b, oc, h * sh, w * sw)


def bchw_to_bnc(x: torch.Tensor, window_size: tuple[int, int]) -> torch.Tensor:
    b, c, h, w = x.shape
    sh, sw = window_size
    oh, ow = h // sh, w // sw
    return x.reshape(b, c, oh, sh, ow, sw).permute(0, 2, 4, 3, 5, 1).reshape(b * oh * ow, sh * sw, c)


def bnc_to_bchw(x: torch.Tensor, out_shape: tuple[int, int, int, int], window_size: tuple[int, int]) -> torch.Tensor:
    ob, _, oh, ow = out_shape
    sh, sw = window_size
    h, w = oh // sh, ow // sw
    c = x.shape[2]
    return x.reshape(ob, h, w, sh, sw, c).permute(0, 5, 1, 3, 2, 4).reshape(ob, c, oh, ow)


def replication_pad2d_naive(x: torch.Tensor, padding: tuple[int, int, int, int], detach: bool = False) -> torch.Tensor:
    left, right, top, bottom = padding
    fn = (lambda t: t.detach()) if detach else (lambda t: t)
    if left > 0 and right > 0:
        x = torch.cat((*(fn(x[:, :, :, :1]),) * left, x, *(fn(x[:, :, :, -1:]),) * right), dim=3)
    else:
        if left > 0:
            x = torch.cat((*(fn(x[:, :, :, :1]),) * left, x), dim=3)
        elif left < 0:
            x = x[:, :, :, -left:]
        if right > 0:
            x = torch.cat((x, *(fn(x[:, :, :, -1:]),) * right), dim=3)
        elif right < 0:
            x = x[:, :, :, :right]
    if top > 0 and bottom > 0:
        x = torch.cat((*(fn(x[:, :, :1, :]),) * top, x, *(fn(x[:, :, -1:, :]),) * bottom), dim=2)
    else:
        if top > 0:
            x = torch.cat((*(fn(x[:, :, :1, :]),) * top, x), dim=2)
        elif top < 0:
            x = x[:, :, -top:, :]
        if bottom > 0:
            x = torch.cat((x, *(fn(x[:, :, -1:, :]),) * bottom), dim=2)
        elif bottom < 0:
            x = x[:, :, :bottom, :]
    return x.contiguous()


def replication_pad2d(x: torch.Tensor, padding: tuple[int, int, int, int]) -> torch.Tensor:
    if sys.platform == "darwin" or x.device.type == "mps":
        return replication_pad2d_naive(x, padding)
    return F.pad(x, padding, mode="replicate")


class ReplicationPad2dNaive(nn.Module):
    def __init__(self, padding: tuple[int, int, int, int], detach: bool = False) -> None:
        super().__init__()
        self.padding = padding
        self.detach = detach

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        return replication_pad2d_naive(x, self.padding, detach=self.detach)


@torch.no_grad()
def _gen_window_score_bias_input(window_size1: list[int], window_size2: list[int], reduction: int) -> tuple[torch.Tensor, torch.Tensor]:
    n1 = window_size1[0] * window_size1[1]
    n2 = window_size2[0] * window_size2[1]
    pos1 = torch.stack(
        torch.meshgrid(torch.arange(0, window_size1[0]), torch.arange(0, window_size1[1]), indexing="ij"), dim=2
    ).reshape(n1, 2)
    pos2 = torch.stack(
        torch.meshgrid(torch.arange(0, window_size2[0]), torch.arange(0, window_size2[1]), indexing="ij"), dim=2
    ).reshape(n2, 2)
    pos2.mul_(reduction)
    delta = torch.zeros((n1, n2, 2), dtype=torch.long)
    for i in range(n1):
        for j in range(n2):
            delta[i][j] = pos1[i] - pos2[j]
    delta_list = [tuple(p) for p in delta.view(n1 * n2, 2).tolist()]
    unique_delta = sorted(set(delta_list))
    index = torch.tensor([unique_delta.index(d) for d in delta_list], dtype=torch.int64)
    unique_t = torch.tensor(unique_delta, dtype=torch.float32)
    unique_t = unique_t / unique_t.abs().max()
    return index, unique_t


class WindowScoreBias(nn.Module):
    def __init__(self, window_size: int | tuple[int, int], hidden_dim: int | None = None, reduction: int = 1, num_heads: int | None = None) -> None:
        super().__init__()
        ws1 = [window_size, window_size] if isinstance(window_size, int) else list(window_size)
        ws2 = [ws1[0] // reduction, ws1[1] // reduction]
        self.window_size1 = ws1
        self.window_size2 = ws2
        self.num_heads = num_heads
        index, unique_delta = _gen_window_score_bias_input(ws1, ws2, reduction)
        self.register_buffer("index", index)
        self.register_buffer("delta", unique_delta)
        if hidden_dim is None:
            hidden_dim = int((ws1[0] * ws1[1]) ** 0.5) * 2
        output_dim = 1 if num_heads is None else num_heads
        self.to_bias = nn.Sequential(
            nn.Linear(2, hidden_dim, bias=True),
            nn.GELU(),
            nn.Linear(hidden_dim, output_dim, bias=True),
        )

    def forward(self) -> torch.Tensor:
        n1 = self.window_size1[0] * self.window_size1[1]
        n2 = self.window_size2[0] * self.window_size2[1]
        bias = self.to_bias(self.delta)[self.index]
        if self.num_heads is None:
            return bias.reshape(n1, n2)
        return bias.permute(1, 0).contiguous().reshape(self.num_heads, n1, n2)


class MHA(nn.Module):
    def __init__(self, embed_dim: int, num_heads: int, qkv_bias: bool = True) -> None:
        super().__init__()
        self.qkv_dim = embed_dim // num_heads
        self.num_heads = num_heads
        self.qkv_proj = nn.Linear(embed_dim, embed_dim * 3, bias=qkv_bias)
        self.head_proj = nn.Linear(embed_dim, embed_dim)

    def forward(self, x: torch.Tensor, attn_mask: torch.Tensor | None = None) -> torch.Tensor:
        b, n, c = x.shape
        q, k, v = self.qkv_proj(x).split(c, dim=-1)
        q = q.view(b, n, self.num_heads, self.qkv_dim).permute(0, 2, 1, 3)
        k = k.view(b, n, self.num_heads, self.qkv_dim).permute(0, 2, 1, 3)
        v = v.view(b, n, self.num_heads, self.qkv_dim).permute(0, 2, 1, 3)
        if b <= 65535:
            out = F.scaled_dot_product_attention(q, k, v, attn_mask=attn_mask)
        else:
            out = torch.cat(
                [F.scaled_dot_product_attention(q[i : i + 65535], k[i : i + 65535], v[i : i + 65535], attn_mask=attn_mask) for i in range(0, b, 65535)],
                dim=0,
            )
        out = out.permute(0, 2, 1, 3).reshape(b, n, c)
        return self.head_proj(out)


class WindowMHA2d(nn.Module):
    def __init__(self, in_channels: int, num_heads: int, window_size: tuple[int, int] = (4, 4), shift: tuple[bool, bool] = (False, False)) -> None:
        super().__init__()
        self.window_size = window_size
        self.shift = shift
        self.pad_h = window_size[0] // 2 if shift[0] else 0
        self.pad_w = window_size[1] // 2 if shift[1] else 0
        self.mha = MHA(in_channels, num_heads=num_heads, qkv_bias=True)

    def forward(self, x: torch.Tensor, attn_mask: torch.Tensor | None = None) -> torch.Tensor:
        if self.shift[0] or self.shift[1]:
            x = F.pad(x, (self.pad_w, self.pad_w, self.pad_h, self.pad_h), mode="constant", value=0)
        out_shape = x.shape
        x = bchw_to_bnc(x, self.window_size)
        x = self.mha(x, attn_mask=attn_mask)
        x = bnc_to_bchw(x, out_shape, self.window_size)
        if self.shift[0] or self.shift[1]:
            x = F.pad(x, (-self.pad_w, -self.pad_w, -self.pad_h, -self.pad_h))
        return x


class WABlock(nn.Module):
    def __init__(self, in_channels: int, window_size: tuple[int, int], shift: tuple[bool, bool], num_heads: int) -> None:
        super().__init__()
        self.mha = WindowMHA2d(in_channels, num_heads=num_heads, window_size=window_size, shift=shift)
        self.conv_mlp = nn.Sequential(
            nn.Conv2d(in_channels, in_channels, kernel_size=1, padding=0),
            nn.GELU(),
            ReplicationPad2dNaive((1, 1, 1, 1), detach=True),
            nn.Conv2d(in_channels, in_channels, kernel_size=3, padding=0),
        )
        self.bias = WindowScoreBias(window_size)

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        x = x + self.mha(x, attn_mask=self.bias())
        return x + self.conv_mlp(x)


class MLBW(nn.Module):
    """Multi-Layer Backward Warping (nunif/iw3 `sbs.mlbw`)."""

    name = "sbs.mlbw"

    def __init__(
        self,
        num_layers: int = 2,
        base_dim: int = 32,
        small: bool = False,
        cycle: bool = False,
        hole_mask: bool = False,
        **_kwargs: Any,
    ) -> None:
        super().__init__()
        self.downscaling_factor = (1, 8)
        self.mod = 4
        pack = self.downscaling_factor[0] * self.downscaling_factor[1]
        self.num_layers = num_layers
        c = base_dim * self.num_layers
        self.lv1_in = nn.Sequential(
            ReplicationPad2dNaive((4, 4, 0, 0), detach=True),
            nn.Conv2d(3, c // pack, kernel_size=(1, 9), stride=1, padding=0),
            nn.LeakyReLU(0.2, inplace=False),
        )
        if small:
            self.lv2 = nn.Sequential(
                WABlock(c, (4, 4), shift=(False, True), num_heads=self.num_layers),
                WABlock(c, (4, 4), shift=(False, False), num_heads=self.num_layers),
            )
        else:
            self.lv2 = nn.Sequential(
                WABlock(c, (4, 4), shift=(True, True), num_heads=self.num_layers),
                WABlock(c, (4, 4), shift=(False, False), num_heads=self.num_layers),
                WABlock(c, (4, 4), shift=(True, True), num_heads=self.num_layers),
                WABlock(c, (4, 4), shift=(False, False), num_heads=self.num_layers),
            )
        self.cycle = cycle
        self.hole_mask = hole_mask
        additional = 1 if self.hole_mask else 0
        self.lv1_out = nn.Sequential(
            ReplicationPad2dNaive((4, 4, 0, 0), detach=True),
            nn.Conv2d(c // pack, self.num_layers * 2 + additional, kernel_size=(1, 9), stride=1, padding=0),
        )
        self.delta_output = True

    def forward(self, x: torch.Tensor) -> tuple[torch.Tensor, ...]:
        in_h, in_w = x.shape[2:]
        pad_w = (self.mod * self.downscaling_factor[1]) - in_w % (self.mod * self.downscaling_factor[1])
        pad_h = (self.mod * self.downscaling_factor[0]) - in_h % (self.mod * self.downscaling_factor[0])
        pw1, pw2 = pad_w // 2, pad_w - pad_w // 2
        ph1, ph2 = pad_h // 2, pad_h - pad_h // 2

        x = replication_pad2d(x, (pw1, pw2, ph1, ph2))
        x = x1 = self.lv1_in(x)
        x = pixel_unshuffle(x, self.downscaling_factor)
        x = self.lv2(x)
        x = pixel_shuffle(x, self.downscaling_factor)
        x = self.lv1_out(x + x1)
        x = F.pad(x, (-pw1, -pw2, -ph1, -ph2), mode="constant")
        if self.hole_mask:
            delta, layer_weight = x[:, : self.num_layers * 2].chunk(2, dim=1)
            hole_mask_logits = x[:, self.num_layers * 2 :].to(torch.float32)
            layer_weight = F.softmax(layer_weight.to(torch.float32), dim=1)
            return delta.to(torch.float32), layer_weight, hole_mask_logits
        delta, layer_weight = x.chunk(2, dim=1)
        layer_weight = F.softmax(layer_weight.to(torch.float32), dim=1)
        return delta.to(torch.float32), layer_weight


# ---------------------------------------------------------------------------
# Optional LightInpaintV1 (from nunif/iw3/models/light_inpaint_v1.py)
# ---------------------------------------------------------------------------

class FastLayerNorm(nn.LayerNorm):
    def forward(self, input: torch.Tensor) -> torch.Tensor:  # noqa: A002
        if torch.is_autocast_enabled(input.device.type):
            dtype = torch.get_autocast_dtype(input.device.type)
            inp = input.to(dtype)
            w = self.weight.to(dtype) if self.weight is not None else None
            b = self.bias.to(dtype) if self.bias is not None else None
            with torch.amp.autocast(device_type=input.device.type, enabled=False):
                return F.layer_norm(inp, self.normalized_shape, w, b, self.eps)
        return super().forward(input)


class GMLP(nn.Module):
    def __init__(self, embed_dim: int, seq_len: int, mlp_ratio: int = 1) -> None:
        super().__init__()
        self.proj_in = nn.Linear(embed_dim, int(embed_dim * mlp_ratio * 2))
        self.proj_spatial = nn.Conv1d(seq_len, seq_len, kernel_size=1, stride=1, bias=True)
        self.proj_out = nn.Linear(int(embed_dim * mlp_ratio * 2) // 2, embed_dim)

    def forward(self, x: torch.Tensor, norm1: nn.Module | None = None, norm2: nn.Module | None = None) -> torch.Tensor:
        shortcut = x
        if norm1 is not None:
            x = norm1(x)
        x = F.gelu(self.proj_in(x))
        u, v = x.chunk(2, dim=-1)
        if norm2 is not None:
            v = norm2(v)
        v = self.proj_spatial(v)
        return self.proj_out(u * v) + shortcut


class WindowGMLP2d(nn.Module):
    def __init__(self, in_channels: int, window_size: int | tuple[int, int] = (4, 4), mlp_ratio: int = 2, shift: bool = False) -> None:
        super().__init__()
        self.window_size = window_size if isinstance(window_size, (tuple, list)) else (window_size, window_size)
        self.shift = shift
        self.pad_h = self.window_size[0] // 2 if shift else 0
        self.pad_w = self.window_size[1] // 2 if shift else 0
        self.gmlp = GMLP(in_channels, seq_len=self.window_size[0] * self.window_size[1], mlp_ratio=mlp_ratio)

    def forward(self, x: torch.Tensor, norm1: nn.Module | None = None, norm2: nn.Module | None = None) -> torch.Tensor:
        if self.shift:
            x = F.pad(x, (self.pad_w, self.pad_w, self.pad_h, self.pad_h), mode="constant", value=0)
        out_shape = x.shape
        x = bchw_to_bnc(x, self.window_size)
        x = self.gmlp(x, norm1, norm2)
        x = bnc_to_bchw(x, out_shape, self.window_size)
        if self.shift:
            x = F.pad(x, (-self.pad_w, -self.pad_w, -self.pad_h, -self.pad_h))
        return x


class GLUConvMLP(nn.Module):
    def __init__(self, in_channels: int, out_channels: int, kernel_size: int = 3, mlp_ratio: int = 2) -> None:
        super().__init__()
        mid = int(out_channels * mlp_ratio)
        self.pad = ReplicationPad2dNaive(((kernel_size - 1) // 2,) * 4, detach=True)
        self.w1 = nn.Conv2d(in_channels, mid, kernel_size=1, stride=1, padding=0)
        self.w2 = nn.Conv2d(mid // 2, out_channels, kernel_size=kernel_size, stride=1, padding=0)

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        x = F.glu(self.w1(x), dim=1)
        return self.w2(self.pad(x))


class GMLPBlock(nn.Module):
    def __init__(self, in_channels: int, window_size: int, mlp_ratio: int = 2, shift: bool = False) -> None:
        super().__init__()
        self.gmlp = WindowGMLP2d(in_channels, window_size=window_size, shift=shift, mlp_ratio=mlp_ratio)
        self.norm1 = FastLayerNorm(in_channels, bias=False)
        self.norm2 = FastLayerNorm(in_channels * mlp_ratio, bias=False)
        self.glu_conv = GLUConvMLP(in_channels, in_channels, mlp_ratio=1, kernel_size=3)

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        x = x + self.gmlp(x, self.norm1, self.norm2)
        return x + self.glu_conv(x)


class SeparableGaussianFilter2d(nn.Module):
    def __init__(self, in_channels: int, kernel_size: int, padding: int) -> None:
        super().__init__()
        sigma = kernel_size * 0.15 + 0.35
        half = (kernel_size - 1) * 0.5
        coords = torch.linspace(-half, half, steps=kernel_size, dtype=torch.float32)
        k1d = torch.exp(-0.5 * (coords / sigma).pow(2))
        k1d = k1d / k1d.sum()
        kh = k1d.view(1, 1, 1, kernel_size).expand(in_channels, 1, 1, kernel_size).contiguous()
        kv = k1d.view(1, 1, kernel_size, 1).expand(in_channels, 1, kernel_size, 1).contiguous()
        self.register_buffer("kernel_h", kh, persistent=False)
        self.register_buffer("kernel_v", kv, persistent=False)
        self.pad = ReplicationPad2dNaive((padding,) * 4, detach=True)

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        x = self.pad(x)
        x = F.conv2d(x, weight=self.kernel_h, bias=None, groups=self.kernel_h.shape[0])
        return F.conv2d(x, weight=self.kernel_v, bias=None, groups=self.kernel_v.shape[0])


class LightInpaintV1(nn.Module):
    """nunif/iw3 `inpaint.light_inpaint_v1` opt-in occlusion inpainter."""

    name = "inpaint.light_inpaint_v1"

    def __init__(self) -> None:
        super().__init__()
        self.i2i_offset = 16
        self.downscaling_factor = 4
        self.mod = 16
        pack = self.downscaling_factor**2
        c, c2 = 96, 192
        self.mask_bias = nn.Parameter(torch.zeros(1, c, 1, 1))
        self.patch = nn.Sequential(
            nn.Conv2d(3 * pack, c, kernel_size=1, stride=1, padding=0),
            nn.LeakyReLU(0.2, inplace=True),
        )
        self.enc1 = GMLPBlock(c, window_size=16, mlp_ratio=2, shift=True)
        self.down = nn.Conv2d(c, c2, kernel_size=2, stride=2, padding=0)
        self.enc2 = nn.Sequential(
            GMLPBlock(c2, window_size=8, mlp_ratio=2, shift=False),
            GMLPBlock(c2, window_size=8, mlp_ratio=2, shift=True),
            GMLPBlock(c2, window_size=8, mlp_ratio=2, shift=False),
            GMLPBlock(c2, window_size=8, mlp_ratio=2, shift=True),
        )
        self.up = nn.Conv2d(c2, c * 4, kernel_size=1, stride=1, padding=0)
        self.dec1 = GMLPBlock(c, window_size=16, mlp_ratio=2, shift=False)
        self.to_image = nn.Sequential(
            ReplicationPad2dNaive((1,) * 4, detach=True),
            nn.Conv2d(c, 3 * pack, kernel_size=3, stride=1, padding=0),
        )
        self.mask_blur = SeparableGaussianFilter2d(1, kernel_size=15, padding=7)

    def preprocess(self, x: torch.Tensor, mask: torch.Tensor) -> tuple[torch.Tensor, torch.Tensor]:
        m = mask.float()
        x = x * (1 - m)
        m = torch.clamp(self.mask_blur(m) + m, 0, 1)
        return x, m

    def forward(self, x: torch.Tensor, mask: torch.Tensor, skip_i2i_offset: bool = False) -> torch.Tensor:
        src = x
        x = (x - 0.5) / 0.5
        in_h, in_w = x.shape[2:]
        pad1 = (self.mod * self.downscaling_factor) - in_w % (self.mod * self.downscaling_factor)
        pad2 = (self.mod * self.downscaling_factor) - in_h % (self.mod * self.downscaling_factor)
        padding = (0, pad1, 0, pad2)
        x = replication_pad2d_naive(x, padding, detach=True)
        mask = replication_pad2d_naive(mask, padding, detach=True)

        x = self.patch(pixel_unshuffle(x, self.downscaling_factor))
        m_hi = pixel_unshuffle(mask, self.downscaling_factor).amax(dim=1, keepdim=True) > 0.99
        x = torch.where(m_hi, self.mask_bias.to(x.dtype), x)
        x1 = self.enc1(x)
        x2 = F.pixel_shuffle(self.up(self.enc2(self.down(x1))), 2)
        x = pixel_shuffle(self.to_image(self.dec1(x1 + x2)), self.downscaling_factor)

        x = F.pad(x, (0, -pad1, 0, -pad2))
        mask = F.pad(mask, (0, -pad1, 0, -pad2))
        if not skip_i2i_offset:
            src = F.pad(src.to(x.dtype), (-self.i2i_offset,) * 4)
            mask = F.pad(mask, (-self.i2i_offset,) * 4)
            x = F.pad(x, (-self.i2i_offset,) * 4)
        out = src * (1 - mask.expand_as(src)) + x * mask.expand_as(src)
        return out.clamp(0, 1)


def load_iw3_checkpoint(weight_path: Path, device: torch.device) -> nn.Module:
    """Safely load a nunif/iw3 `.pth` checkpoint (`weights_only=True`) into its native model class."""
    data = torch.load(str(weight_path), map_location="cpu", weights_only=True)
    if not isinstance(data, dict) or "state_dict" not in data or "name" not in data:
        raise ValueError(f"Unrecognized iw3 checkpoint format: {weight_path.name}")
    model_name = str(data["name"])
    kwargs = dict(data.get("kwargs") or {})
    if model_name == "sbs.mlbw":
        model: nn.Module = MLBW(**kwargs)
        model.delta_output = True
    elif model_name == "inpaint.light_inpaint_v1":
        model = LightInpaintV1()
    else:
        raise ValueError(f"Unsupported iw3 model architecture: {model_name!r}")
    model.load_state_dict(data["state_dict"], strict=True)
    return model.to(device).eval()
