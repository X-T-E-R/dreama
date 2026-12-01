# Third-Party Components & Model Weight License Matrix

`stereo-server` itself is licensed under the **GNU General Public License v3.0 or later (GPL-3.0-or-later)** as part of the Dreama repository. No binary model checkpoints (`.pth`, `.pt`, `.safetensors`, `.onnx`, `.engine`) are distributed in this repository.

## 1. Embedded / Adapted Code Components

| Component | Source & Upstream Revision | License & Full Text | Local Path & Modifications |
| --- | --- | --- | --- |
| `nunif/iw3` stereo edge dilation, backward warp, `MLBW`, and `LightInpaintV1` | [nagadomi/nunif](https://github.com/nagadomi/nunif) `@210578f` (`Copyright (C) 2019-2023 nagadomi`) | **MIT** ([`LICENSES/MIT-nunif-iw3.txt`](./LICENSES/MIT-nunif-iw3.txt)) | `stereo_server/iw3_models.py` (standalone PyTorch port of `iw3/dilation.py`, `iw3/backward_warp.py`, and MLBW/inpaint modules without wxPython/OpenCV dependencies) |
| DINOv2 ViT-Small backbone & Depth-Anything-V2 Small (`vits`) DPT head | [facebookresearch/dinov2](https://github.com/facebookresearch/dinov2) `@7764ea0` (`Meta Platforms, Inc.`) & [DepthAnything/Depth-Anything-V2](https://github.com/DepthAnything/Depth-Anything-V2) `@a561b84` (`Depth Anything V2 Authors`) | **Apache-2.0** ([`LICENSES/Apache-2.0.txt`](./LICENSES/Apache-2.0.txt), [`LICENSES/NOTICE-Depth-Anything-V2-Small.txt`](./LICENSES/NOTICE-Depth-Anything-V2-Small.txt)) | `stereo_server/dav2_vits.py` (ViT-Small only; replaced xFormers with native PyTorch 2.x SDPA and removed OpenCV preprocessing) |
| Headless VSR & VFI architectures (`SPAN`, `SRVGGNetCompact`, `Practical-RIFE IFNet`) | [hongyuanyu/SPAN](https://github.com/hongyuanyu/SPAN), [xinntao/Real-ESRGAN](https://github.com/xinntao/Real-ESRGAN), [hzwer/Practical-RIFE](https://github.com/hzwer/Practical-RIFE) | **Apache-2.0** / **BSD-3-Clause** / **MIT** | `stereo_server/enhancer_models.py` (pure PyTorch inference-only definitions; optional TensorRT/FP16 compilation at runtime, zero weights bundled) |

## 2. Runtime Dependencies

| Package | License | Role |
| --- | --- | --- |
| PyTorch (`torch`) | BSD-3-Clause | Tensor compute, SDPA, CUDA Graphs |
| PyAV (`av`) & bundled/system FFmpeg | BSD-3-Clause (PyAV) / LGPL-2.1+ or GPL-2+/3+ (depends on linked FFmpeg build and enabled codecs such as `libx264` vs hardware NVENC/QSV/AMF/VideoToolbox; verify `ffmpeg -version` / PyAV wheel notice when redistributing binaries) | Single-demux / single-mux MPEG-TS media pipeline & encoder probing |
| FastAPI / Starlette / Pydantic / Uvicorn | MIT / BSD-3-Clause | HTTP control & streaming server |
| HTTPX / HTTPCore | BSD-3-Clause | DNS-pinned controlled outbound HTTP egress |
| Safetensors / NumPy | Apache-2.0 / BSD-3-Clause | Safe weight loading & frame buffers |

## 3. User-Supplied Model Weights (Not Bundled)

| Weight Family | Upstream License | Default Behavior |
| --- | --- | --- |
| `nunif/iw3` MLBW weights (`iw3_mlbw_l2s_d1*.pth`, `iw3_mlbw_l2_d2*.pth`, `iw3_mlbw_l2_d3*.pth`, optional `iw3_mask_mlbw_l2*.pth` + `iw3_light_inpaint_v1*.pth`) | **MIT** (`nagadomi/nunif`) | Auto-discovered from `DREAM_STEREO_WEIGHTS_DIR` |
| Official `Depth-Anything-V2-Small` (`depth_anything_v2_vits.pth` / `.safetensors`) | **Apache-2.0** | Auto-discovered from `DREAM_STEREO_WEIGHTS_DIR` |
| Third-party distilled ViT-S checkpoints (e.g., `ultimate_dav2_vits_rgb_quality.safetensors`) | **Verify checkpoint provenance independently** (not automatically Apache-2.0 solely by architecture name) | Loaded only if placed locally by the operator |
| Depth-Anything-V2 Base / Large / Giant | **CC-BY-NC-4.0** (non-commercial) | Not used by default |
| Apple Depth Pro 2-S (`depthpro2-s-*.pt`) | **Apple Research-Only** (non-commercial research license; not redistributable) | **Disabled by default**; loaded only when `DREAM_STEREO_ENABLE_RESEARCH_MODELS=1` and user provides both local checkpoint and module path |
