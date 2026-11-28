
// The GLSL the renderer compiles at startup. Kept as C strings so they ship
// inside the library and need no asset loading.

#ifndef XR_SHADERS_H
#define XR_SHADERS_H

extern const char* const VERTEX_SRC;
extern const char* const FRAGMENT_SRC;
extern const char* const UPSAMPLE_FRAGMENT_SRC;
extern const char* const OFFSET_FRAGMENT_SRC;
extern const char* const DOWNSCALE_FRAGMENT_SRC;
extern const char* const COPY_OES_FRAGMENT_SRC;
extern const char* const DEPTH_BLEND_FRAGMENT_SRC;
extern const char* const DEPTH_EMA_NORM_FRAGMENT_SRC;
extern const char* const DEPTH_BLUR_FRAGMENT_SRC;
extern const char* const DEPTH_REMAP_ONLY_FRAGMENT_SRC;
extern const char* const DEPTH_REMAP_PACK_FRAGMENT_SRC;
extern const char* const AMBI_FRAGMENT_SRC;
extern const char* const GLOW_EDGE_FRAGMENT_SRC;
extern const char* const GLOW_FRAGMENT_SRC;
extern const char* const ROOM_VERTEX_SRC;
extern const char* const ROOM_FRAGMENT_SRC;
extern const char* const MODEL_VERTEX_SRC;
extern const char* const MODEL_FRAGMENT_SRC;
extern const char* const DANMAKU_VERTEX_SRC;
extern const char* const DANMAKU_FRAGMENT_SRC;
extern const char* const DANMAKU_BG_VERTEX_SRC;
extern const char* const DANMAKU_BG_FRAGMENT_SRC;
extern const char* const DANMAKU_SHADOW_VERTEX_SRC;
extern const char* const DANMAKU_SHADOW_FRAGMENT_SRC;
extern const char* const DANMAKU_SURROUND_FALLBACK_VERTEX_SRC;
extern const char* const DANMAKU_SURROUND_FALLBACK_FRAGMENT_SRC;

#endif
