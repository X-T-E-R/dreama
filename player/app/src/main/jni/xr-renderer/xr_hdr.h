// Ingestion-stage BT.2020 PQ (ST.2084) & HLG (ARIB STD-B67) -> sRGB tone mapping.
// Pure-C reference matching HDR_TONEMAP_GLSL in xr_shaders.c bit-for-bit in math
// so host unit tests verify BT.2100 PQ/HLG transfer curves, gamut conversion,
// highlight roll-off, and SDR passthrough deterministically.

#ifndef XR_HDR_H
#define XR_HDR_H

#define XR_VIDEO_TRANSFER_SDR 0
#define XR_VIDEO_TRANSFER_PQ  1
#define XR_VIDEO_TRANSFER_HLG 2

// Converts one RGB pixel [0..1] using the requested transfer mode into sRGB [0..1].
// Mode 0 (SDR) is an exact passthrough.
void xrHdrTonemapPixel(const float inRgb[3], int transferMode, float outSrgb[3]);

#endif
