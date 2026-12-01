
// The GLSL the renderer compiles at startup. Kept as C strings so they ship
// inside the library and need no asset loading.

#ifndef XR_SHADERS_H
#define XR_SHADERS_H

// The picture grade, the same sums as pictureGradeApply in xr_grade.c, shared
// by the warp and the frame colour sample so the glow and the room's light
// follow the graded picture. u_grade is the offset, the contrast gain, the
// exponent (one over the gamma) and the saturation. Each shader only calls it
// behind u_gradeOn, a branch on a uniform, so a picture left as streamed
// costs nothing. The video's conversion to RGB can land a little under black
// or over white, which the screen shows as black or white, so that is what
// gets graded: lifted, it would come up darker than black does.
#define GRADE_GLSL \
    "uniform float u_gradeOn;\n" \
    "uniform vec4 u_grade;\n" \
    "vec3 grade(vec3 c) {\n" \
    "    c = clamp(c, 0.0, 1.0);\n" \
    "    c = clamp((c - 0.5) * u_grade.y + 0.5 + u_grade.x, 0.0, 1.0);\n" \
    "    c = pow(c, vec3(u_grade.z));\n" \
    "    float l = dot(c, vec3(0.2126, 0.7152, 0.0722));\n" \
    "    return clamp(mix(vec3(l), c, u_grade.w), 0.0, 1.0);\n" \
    "}\n"

// Ingestion-stage BT.2020 PQ (ST.2084) & HLG (ARIB STD-B67) -> sRGB tone mapping.
// u_hdrTransfer: 0 = SDR passthrough, 1 = PQ (ST.2084), 2 = HLG (STD-B67).
#define HDR_TONEMAP_GLSL \
    "uniform int u_hdrTransfer;\n" \
    "vec3 hdrSafePow(vec3 base, float e) {\n" \
    "    return mix(vec3(0.0), pow(max(base, vec3(1e-7)), vec3(e)), step(vec3(1e-7), base));\n" \
    "}\n" \
    "vec3 hdrPqEotf(vec3 v) {\n" \
    "    const float m1 = 0.1593017578125;\n" \
    "    const float m2 = 78.84375;\n" \
    "    const float c1 = 0.8359375;\n" \
    "    const float c2 = 18.8515625;\n" \
    "    const float c3 = 18.6875;\n" \
    "    vec3 vp = hdrSafePow(clamp(v, 0.0, 1.0), 1.0 / m2);\n" \
    "    vec3 num = max(vp - c1, vec3(0.0));\n" \
    "    vec3 den = max(c2 - c3 * vp, vec3(1e-6));\n" \
    "    return hdrSafePow(num / den, 1.0 / m1) * (10000.0 / 203.0);\n" \
    "}\n" \
    "vec3 hdrHlgInvOetf(vec3 v) {\n" \
    "    const float a = 0.17883277;\n" \
    "    const float b = 0.28466892;\n" \
    "    const float c = 0.55991073;\n" \
    "    vec3 x = clamp(v, 0.0, 1.0);\n" \
    "    vec3 lo = (x * x) * (1.0 / 3.0);\n" \
    "    vec3 hi = (exp((x - c) / a) + b) * (1.0 / 12.0);\n" \
    "    return mix(lo, hi, step(vec3(0.5), x));\n" \
    "}\n" \
    "vec3 hdrLinearToSrgb(vec3 l) {\n" \
    "    vec3 x = clamp(l, 0.0, 1.0);\n" \
    "    vec3 lo = 12.92 * x;\n" \
    "    vec3 hi = 1.055 * pow(max(x, vec3(1e-6)), vec3(1.0 / 2.4)) - 0.055;\n" \
    "    return mix(lo, hi, step(vec3(0.0031308), x));\n" \
    "}\n" \
    "vec3 hdrTonemap(vec3 c) {\n" \
    "    if (u_hdrTransfer == 0) {\n" \
    "        return c;\n" \
    "    }\n" \
    "    vec3 lin2020;\n" \
    "    if (u_hdrTransfer == 1) {\n" \
    "        lin2020 = hdrPqEotf(c);\n" \
    "    } else {\n" \
    "        vec3 s = hdrHlgInvOetf(c);\n" \
    "        float ys = dot(s, vec3(0.2627, 0.6780, 0.0593));\n" \
    "        float gain = ys > 1e-6 ? pow(ys, 0.2) * 3.0 : 0.0;\n" \
    "        lin2020 = s * gain;\n" \
    "    }\n" \
    "    vec3 lin709 = vec3(\n" \
    "        dot(lin2020, vec3( 1.660491, -0.587641, -0.072850)),\n" \
    "        dot(lin2020, vec3(-0.124550,  1.132900, -0.008349)),\n" \
    "        dot(lin2020, vec3(-0.018151, -0.100579,  1.118730))\n" \
    "    );\n" \
    "    lin709 = max(lin709, vec3(0.0));\n" \
    "    float y = dot(lin709, vec3(0.2126, 0.7152, 0.0722));\n" \
    "    float scale = 1.0;\n" \
    "    if (y > 0.75) {\n" \
    "        float excess = y - 0.75;\n" \
    "        float yMapped = 0.75 + 0.25 * (excess / (excess + 0.25));\n" \
    "        scale = yMapped / y;\n" \
    "    }\n" \
    "    return hdrLinearToSrgb(lin709 * scale);\n" \
    "}\n"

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
extern const char* const HAND_VERTEX_SRC;
extern const char* const HAND_FRAGMENT_SRC;
extern const char* const POINTER_VERTEX_SRC;
extern const char* const POINTER_FRAGMENT_SRC;
extern const char* const DANMAKU_VERTEX_SRC;
extern const char* const DANMAKU_FRAGMENT_SRC;
extern const char* const DANMAKU_BG_VERTEX_SRC;
extern const char* const DANMAKU_BG_FRAGMENT_SRC;
extern const char* const DANMAKU_SHADOW_VERTEX_SRC;
extern const char* const DANMAKU_SHADOW_FRAGMENT_SRC;
extern const char* const DANMAKU_SURROUND_FALLBACK_VERTEX_SRC;
extern const char* const DANMAKU_SURROUND_FALLBACK_FRAGMENT_SRC;

#endif
