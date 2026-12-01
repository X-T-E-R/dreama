# SPDX-License-Identifier: Apache-2.0
#
# Clean self-contained Depth-Anything-V2 Small (ViT-S) inference architecture
# using native PyTorch 2.x scaled_dot_product_attention (no xformers/OpenCV required).
#
# Upstream attributions & licenses:
# - DINOv2 Vision Transformer backbone (facebookresearch/dinov2 @ 7764ea0):
#   Copyright (c) Meta Platforms, Inc. and affiliates. Licensed under Apache-2.0.
# - Depth Anything V2 Small / vits architecture & DPT head (DepthAnything/Depth-Anything-V2 @ a561b84):
#   Copyright (c) Depth Anything V2 Authors. Licensed under Apache-2.0.
#
# Modifications from upstream:
# - Replaced xFormers attention with native PyTorch 2.x SDPA and removed OpenCV
#   preprocessing; restricted to ViT-Small (`vits`) only.
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# Full license text and attribution notice are shipped in:
#   stereo-server/LICENSES/Apache-2.0.txt
#   stereo-server/LICENSES/NOTICE-Depth-Anything-V2-Small.txt

from __future__ import annotations

import math
from functools import partial
from typing import Callable, Sequence

import torch
import torch.nn as nn
import torch.nn.functional as F


class PatchEmbed(nn.Module):
    def __init__(
        self,
        img_size: int = 518,
        patch_size: int = 14,
        in_chans: int = 3,
        embed_dim: int = 384,
    ) -> None:
        super().__init__()
        self.img_size = (img_size, img_size)
        self.patch_size = (patch_size, patch_size)
        self.num_patches = (img_size // patch_size) * (img_size // patch_size)
        self.proj = nn.Conv2d(in_chans, embed_dim, kernel_size=self.patch_size, stride=self.patch_size)
        self.norm = nn.Identity()

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        x = self.proj(x)
        x = x.flatten(2).transpose(1, 2)
        return self.norm(x)


class SDPAAttention(nn.Module):
    """DINOv2 multi-head self-attention backed by native PyTorch 2.x SDPA."""

    def __init__(self, dim: int, num_heads: int = 6, qkv_bias: bool = True, proj_bias: bool = True) -> None:
        super().__init__()
        self.num_heads = num_heads
        self.qkv = nn.Linear(dim, dim * 3, bias=qkv_bias)
        self.proj = nn.Linear(dim, dim, bias=proj_bias)

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        b, n, c = x.shape
        qkv = self.qkv(x).reshape(b, n, 3, self.num_heads, c // self.num_heads).permute(2, 0, 3, 1, 4)
        q, k, v = qkv[0], qkv[1], qkv[2]
        x = F.scaled_dot_product_attention(q, k, v)
        x = x.transpose(1, 2).reshape(b, n, c)
        return self.proj(x)


class LayerScale(nn.Module):
    def __init__(self, dim: int, init_values: float = 1.0) -> None:
        super().__init__()
        self.gamma = nn.Parameter(init_values * torch.ones(dim))

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        return x * self.gamma


class Mlp(nn.Module):
    def __init__(
        self,
        in_features: int,
        hidden_features: int | None = None,
        out_features: int | None = None,
        act_layer: Callable[..., nn.Module] = nn.GELU,
        bias: bool = True,
    ) -> None:
        super().__init__()
        out_features = out_features or in_features
        hidden_features = hidden_features or in_features
        self.fc1 = nn.Linear(in_features, hidden_features, bias=bias)
        self.act = act_layer()
        self.fc2 = nn.Linear(hidden_features, out_features, bias=bias)

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        return self.fc2(self.act(self.fc1(x)))


class TransformerBlock(nn.Module):
    def __init__(
        self,
        dim: int,
        num_heads: int,
        mlp_ratio: float = 4.0,
        init_values: float = 1.0,
        norm_layer: Callable[..., nn.Module] = partial(nn.LayerNorm, eps=1e-6),
    ) -> None:
        super().__init__()
        self.norm1 = norm_layer(dim)
        self.attn = SDPAAttention(dim, num_heads=num_heads, qkv_bias=True, proj_bias=True)
        self.ls1 = LayerScale(dim, init_values=init_values)
        self.norm2 = norm_layer(dim)
        self.mlp = Mlp(in_features=dim, hidden_features=int(dim * mlp_ratio), act_layer=nn.GELU, bias=True)
        self.ls2 = LayerScale(dim, init_values=init_values)

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        x = x + self.ls1(self.attn(self.norm1(x)))
        x = x + self.ls2(self.mlp(self.norm2(x)))
        return x


class DinoV2Small(nn.Module):
    """DINOv2 ViT-Small (patch 14, embed 384, 12 blocks, 6 heads)."""

    def __init__(
        self,
        img_size: int = 518,
        patch_size: int = 14,
        embed_dim: int = 384,
        depth: int = 12,
        num_heads: int = 6,
        interpolate_offset: float = 0.1,
    ) -> None:
        super().__init__()
        norm_layer = partial(nn.LayerNorm, eps=1e-6)
        self.embed_dim = embed_dim
        self.patch_size = patch_size
        self.interpolate_offset = interpolate_offset

        self.patch_embed = PatchEmbed(img_size=img_size, patch_size=patch_size, in_chans=3, embed_dim=embed_dim)
        self.cls_token = nn.Parameter(torch.zeros(1, 1, embed_dim))
        self.pos_embed = nn.Parameter(torch.zeros(1, self.patch_embed.num_patches + 1, embed_dim))
        self.blocks = nn.ModuleList(
            [TransformerBlock(dim=embed_dim, num_heads=num_heads, norm_layer=norm_layer) for _ in range(depth)]
        )
        self.norm = norm_layer(embed_dim)
        self.mask_token = nn.Parameter(torch.zeros(1, embed_dim))

    def interpolate_pos_encoding(self, x: torch.Tensor, h: int, w: int) -> torch.Tensor:
        prev_dtype = x.dtype
        npatch = x.shape[1] - 1
        n_pos = self.pos_embed.shape[1] - 1
        if npatch == n_pos and h == w:
            return self.pos_embed.to(prev_dtype)

        pos = self.pos_embed.float()
        cls_pos = pos[:, 0]
        patch_pos = pos[:, 1:]
        dim = x.shape[-1]
        h0 = (h // self.patch_size) + self.interpolate_offset
        w0 = (w // self.patch_size) + self.interpolate_offset
        sqrt_n = math.sqrt(n_pos)
        sh, sw = float(h0) / sqrt_n, float(w0) / sqrt_n
        patch_pos = F.interpolate(
            patch_pos.reshape(1, int(sqrt_n), int(sqrt_n), dim).permute(0, 3, 1, 2),
            scale_factor=(sh, sw),
            mode="bicubic",
            antialias=False,
        )
        patch_pos = patch_pos.permute(0, 2, 3, 1).view(1, -1, dim)
        return torch.cat((cls_pos.unsqueeze(0), patch_pos), dim=1).to(prev_dtype)

    def get_intermediate_layers(
        self,
        x: torch.Tensor,
        indices: Sequence[int],
    ) -> tuple[tuple[torch.Tensor, torch.Tensor], ...]:
        _, _, h, w = x.shape
        tokens = self.patch_embed(x)
        cls = self.cls_token.expand(tokens.shape[0], -1, -1).to(tokens.dtype)
        tokens = torch.cat((cls, tokens), dim=1)
        tokens = tokens + self.interpolate_pos_encoding(tokens, h, w)

        target_set = set(indices)
        outputs: list[torch.Tensor] = []
        for idx, blk in enumerate(self.blocks):
            tokens = blk(tokens)
            if idx in target_set:
                outputs.append(self.norm(tokens))

        return tuple((out[:, 1:], out[:, 0]) for out in outputs)


class ResidualConvUnit(nn.Module):
    def __init__(self, features: int) -> None:
        super().__init__()
        self.conv1 = nn.Conv2d(features, features, kernel_size=3, stride=1, padding=1, bias=True)
        self.conv2 = nn.Conv2d(features, features, kernel_size=3, stride=1, padding=1, bias=True)
        self.activation = nn.ReLU(False)

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        out = self.conv1(self.activation(x))
        out = self.conv2(self.activation(out))
        return out + x


class FeatureFusionBlock(nn.Module):
    def __init__(self, features: int) -> None:
        super().__init__()
        self.out_conv = nn.Conv2d(features, features, kernel_size=1, stride=1, padding=0, bias=True)
        self.resConfUnit1 = ResidualConvUnit(features)
        self.resConfUnit2 = ResidualConvUnit(features)

    def forward(self, *xs: torch.Tensor, size: tuple[int, int] | None = None) -> torch.Tensor:
        output = xs[0]
        if len(xs) == 2:
            output = output + self.resConfUnit1(xs[1])
        output = self.resConfUnit2(output)
        if size is None:
            output = F.interpolate(output, scale_factor=2, mode="bilinear", align_corners=True)
        else:
            output = F.interpolate(output, size=size, mode="bilinear", align_corners=True)
        return self.out_conv(output)


def _make_scratch(in_channels: Sequence[int], out_channels: int) -> nn.Module:
    scratch = nn.Module()
    scratch.layer1_rn = nn.Conv2d(in_channels[0], out_channels, kernel_size=3, stride=1, padding=1, bias=False)
    scratch.layer2_rn = nn.Conv2d(in_channels[1], out_channels, kernel_size=3, stride=1, padding=1, bias=False)
    scratch.layer3_rn = nn.Conv2d(in_channels[2], out_channels, kernel_size=3, stride=1, padding=1, bias=False)
    scratch.layer4_rn = nn.Conv2d(in_channels[3], out_channels, kernel_size=3, stride=1, padding=1, bias=False)
    return scratch


class DPTHead(nn.Module):
    def __init__(
        self,
        in_channels: int = 384,
        features: int = 64,
        out_channels: Sequence[int] = (48, 96, 192, 384),
    ) -> None:
        super().__init__()
        self.projects = nn.ModuleList(
            [nn.Conv2d(in_channels, c, kernel_size=1, stride=1, padding=0) for c in out_channels]
        )
        self.resize_layers = nn.ModuleList(
            [
                nn.ConvTranspose2d(out_channels[0], out_channels[0], kernel_size=4, stride=4, padding=0),
                nn.ConvTranspose2d(out_channels[1], out_channels[1], kernel_size=2, stride=2, padding=0),
                nn.Identity(),
                nn.Conv2d(out_channels[3], out_channels[3], kernel_size=3, stride=2, padding=1),
            ]
        )
        self.scratch = _make_scratch(out_channels, features)
        self.scratch.refinenet1 = FeatureFusionBlock(features)
        self.scratch.refinenet2 = FeatureFusionBlock(features)
        self.scratch.refinenet3 = FeatureFusionBlock(features)
        self.scratch.refinenet4 = FeatureFusionBlock(features)
        self.scratch.output_conv1 = nn.Conv2d(features, features // 2, kernel_size=3, stride=1, padding=1)
        self.scratch.output_conv2 = nn.Sequential(
            nn.Conv2d(features // 2, 32, kernel_size=3, stride=1, padding=1),
            nn.ReLU(True),
            nn.Conv2d(32, 1, kernel_size=1, stride=1, padding=0),
            nn.ReLU(True),
            nn.Identity(),
        )

    def forward(
        self,
        out_features: Sequence[tuple[torch.Tensor, torch.Tensor]],
        patch_h: int,
        patch_w: int,
    ) -> torch.Tensor:
        projected: list[torch.Tensor] = []
        for i, feat in enumerate(out_features):
            x = feat[0].permute(0, 2, 1).reshape(feat[0].shape[0], feat[0].shape[-1], patch_h, patch_w)
            x = self.resize_layers[i](self.projects[i](x))
            projected.append(x)

        l1, l2, l3, l4 = projected
        l1_rn = self.scratch.layer1_rn(l1)
        l2_rn = self.scratch.layer2_rn(l2)
        l3_rn = self.scratch.layer3_rn(l3)
        l4_rn = self.scratch.layer4_rn(l4)

        p4 = self.scratch.refinenet4(l4_rn, size=l3_rn.shape[2:])
        p3 = self.scratch.refinenet3(p4, l3_rn, size=l2_rn.shape[2:])
        p2 = self.scratch.refinenet2(p3, l2_rn, size=l1_rn.shape[2:])
        p1 = self.scratch.refinenet1(p2, l1_rn)

        out = self.scratch.output_conv1(p1)
        out = F.interpolate(out, (patch_h * 14, patch_w * 14), mode="bilinear", align_corners=True)
        return self.scratch.output_conv2(out)


class DepthAnythingV2Small(nn.Module):
    """Apache-2.0 Depth-Anything-V2 Small (`vits`) compatible with official & distilled checkpoints."""

    INTERMEDIATE_INDICES = (2, 5, 8, 11)

    def __init__(self, features: int = 64, out_channels: Sequence[int] = (48, 96, 192, 384)) -> None:
        super().__init__()
        self.pretrained = DinoV2Small()
        self.depth_head = DPTHead(
            in_channels=self.pretrained.embed_dim,
            features=features,
            out_channels=out_channels,
        )

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        patch_h, patch_w = x.shape[-2] // 14, x.shape[-1] // 14
        features = self.pretrained.get_intermediate_layers(x, self.INTERMEDIATE_INDICES)
        depth = self.depth_head(features, patch_h, patch_w)
        return F.relu(depth).squeeze(1)
