// How the FFmpeg audio decoder hands swresample its channel placement
// (ffmpeg-audio/channel_matrix.h), run against the machine's libswresample.
// A fold of loud channels clips instead of wrapping, a placement that only
// moves channels is copied bit for bit, and the matrices ChannelPlacement
// scales to full scale come out at full scale, for 16-bit, 32-bit and float
// input as the decoders give it, into the 16-bit output the player asks for.
//
// Built only where pkg-config finds libswresample (see the Makefile).
#include "check.h"

#include <libavutil/channel_layout.h>
#include <libavutil/opt.h>
#include <libavutil/samplefmt.h>
#include <libswresample/swresample.h>

#include "channel_matrix.h"

#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#define FRAMES 256
#define MAX_CH 8
#define RATE 48000

// One converter from in channels of fmt to out 16-bit interleaved channels.
// viaChannelMatrix: through setChannelMatrix, else swr_set_matrix as it was.
static SwrContext* makeConverter(int in, int out, enum AVSampleFormat fmt, const double* matrix,
                                 int viaChannelMatrix) {
    AVChannelLayout inLayout, outLayout;
    av_channel_layout_default(&inLayout, in);
    av_channel_layout_default(&outLayout, out);
    SwrContext* swr = NULL;
    int result = swr_alloc_set_opts2(&swr, &outLayout, AV_SAMPLE_FMT_S16, RATE, &inLayout, fmt, RATE, 0,
                                     NULL);
    av_channel_layout_uninit(&inLayout);
    av_channel_layout_uninit(&outLayout);
    CHECK(result >= 0);
    result = viaChannelMatrix ? setChannelMatrix(swr, matrix, in, out) : swr_set_matrix(swr, matrix, in);
    CHECK(result >= 0);
    CHECK(swr_init(swr) >= 0);
    return swr;
}

// Converts planar 16-bit input (one plane per channel) given in fmt, returns frames out.
static int convert(SwrContext* swr, int in, enum AVSampleFormat fmt, int16_t planes[][FRAMES],
                   int16_t* outInterleaved) {
    static float flt[MAX_CH][FRAMES];
    static int32_t s32[MAX_CH][FRAMES];
    const uint8_t* src[MAX_CH];
    for (int c = 0; c < in; c++) {
        for (int i = 0; i < FRAMES; i++) {
            flt[c][i] = planes[c][i] / 32768.0f;
            s32[c][i] = (int32_t) planes[c][i] * 65536;
        }
        src[c] = fmt == AV_SAMPLE_FMT_S16P ? (const uint8_t*) planes[c]
               : fmt == AV_SAMPLE_FMT_S32P ? (const uint8_t*) s32[c]
               : (const uint8_t*) flt[c];
    }
    uint8_t* dst[1] = {(uint8_t*) outInterleaved};
    return swr_convert(swr, dst, FRAMES, src, FRAMES);
}

static const enum AVSampleFormat formats[] = {AV_SAMPLE_FMT_S16P, AV_SAMPLE_FMT_S32P, AV_SAMPLE_FMT_FLTP};
static const char* formatNames[] = {"s16p", "s32p", "fltp"};

static enum AVSampleFormat internalFormat(SwrContext* swr) {
    enum AVSampleFormat fmt = AV_SAMPLE_FMT_NONE;
    av_opt_get_sample_fmt(swr, "internal_sample_fmt", 0, &fmt);
    return fmt;
}

static void testWhatOnlyMoves(void) {
    const double identity[] = {1, 0, 0, 1};
    const double swap[] = {0, 1, 1, 0};
    const double dropped[] = {1, 0, 0, 0}; // an output with nothing in it
    const double fold[] = {1, 1, 0, 1};
    const double half[] = {0.5, 0, 0, 1};
    const double negative[] = {-1, 0, 0, 1};
    CHECK(channelMatrixOnlyMoves(identity, 2, 2));
    CHECK(channelMatrixOnlyMoves(swap, 2, 2));
    CHECK(channelMatrixOnlyMoves(dropped, 2, 2));
    CHECK(!channelMatrixOnlyMoves(fold, 2, 2));
    CHECK(!channelMatrixOnlyMoves(half, 2, 2));
    CHECK(!channelMatrixOnlyMoves(negative, 2, 2));
    // One input in two outputs is still only moving it, at its level
    const double twice[] = {1, 1};
    CHECK(channelMatrixOnlyMoves(twice, 1, 2));
}

// Three loud channels at unity into one slot: 3 * 20000 is past full scale.
// In 16-bit integers swresample wraps it to 60000 - 65536 = -5536; mixed in
// float it clips at 32767.
static void testAFoldPastFullScaleClips(void) {
    const double matrix[] = {1, 1, 1};
    static int16_t planes[3][FRAMES];
    for (int c = 0; c < 3; c++) {
        for (int i = 0; i < FRAMES; i++) {
            planes[c][i] = (i & 16) ? 20000 : -20000;
        }
    }
    for (int f = 0; f < 3; f++) {
        int16_t out[FRAMES];
        SwrContext* swr = makeConverter(3, 1, formats[f], matrix, 1);
        CHECK(internalFormat(swr) == AV_SAMPLE_FMT_FLTP);
        int n = convert(swr, 3, formats[f], planes, out);
        CHECK(n == FRAMES);
        int wrong = 0;
        for (int i = 0; i < n; i++) {
            int16_t expected = (i & 16) ? 32767 : -32768;
            wrong += out[i] != expected;
        }
        if (wrong) {
            fprintf(stderr, "%s: %d of %d samples not clipped\n", formatNames[f], wrong, n);
        }
        CHECK(wrong == 0);
        swr_free(&swr);
    }
    // What the 16-bit path did before, for the record
    int16_t out[FRAMES];
    SwrContext* swr = makeConverter(3, 1, AV_SAMPLE_FMT_S16P, matrix, 0);
    convert(swr, 3, AV_SAMPLE_FMT_S16P, planes, out);
    printf("swr_matrix: 3 x 20000 into one slot mixed in 16 bits gives %d, in float 32767\n", out[16]);
    swr_free(&swr);
}

// 5.1 decoded in its own order and placed in Android's, every weight 1: the
// 16-bit path stays integer and is a copy, the extremes included.
static void testAPlacementIsCopiedExactly(void) {
    // out o takes in order[o]
    const int order[6] = {0, 1, 2, 5, 3, 4};
    double matrix[6 * 6] = {0};
    for (int o = 0; o < 6; o++) {
        matrix[o * 6 + order[o]] = 1;
    }
    static int16_t planes[6][FRAMES];
    srand(7);
    for (int c = 0; c < 6; c++) {
        for (int i = 0; i < FRAMES; i++) {
            planes[c][i] = i == 0 ? 32767 : i == 1 ? -32768 : (int16_t) (rand() % 65536 - 32768);
        }
    }
    int16_t out[FRAMES * 6];
    SwrContext* swr = makeConverter(6, 6, AV_SAMPLE_FMT_S16P, matrix, 1);
    CHECK(internalFormat(swr) == AV_SAMPLE_FMT_NONE);
    int n = convert(swr, 6, AV_SAMPLE_FMT_S16P, planes, out);
    CHECK(n == FRAMES);
    int differ = 0;
    for (int i = 0; i < n; i++) {
        for (int o = 0; o < 6; o++) {
            differ += out[i * 6 + o] != planes[order[o]][i];
        }
    }
    CHECK(differ == 0);
    swr_free(&swr);
}

// 7.1 (wide) as ChannelPlacement places it, scaled by a half so its front
// slots (FL + FLC, FR + FRC) add up to one: full-scale coherent channels come
// out at full scale, and every slot at half of what is in it.
static void testAScaledFoldStaysWithinFullScale(void) {
    // In: FL FR FC LFE BL BR FLC FRC. Out: FL FR FC LFE BL BR (Android 5.1)
    const double h = 0.5;
    const double matrix[6 * 8] = {
        h, 0, 0, 0, 0, 0, h, 0,
        0, h, 0, 0, 0, 0, 0, h,
        0, 0, h, 0, 0, 0, 0, 0,
        0, 0, 0, h, 0, 0, 0, 0,
        0, 0, 0, 0, h, 0, 0, 0,
        0, 0, 0, 0, 0, h, 0, 0,
    };
    static int16_t planes[8][FRAMES];
    for (int c = 0; c < 8; c++) {
        for (int i = 0; i < FRAMES; i++) {
            planes[c][i] = (i & 8) ? 32767 : -32768;
        }
    }
    for (int f = 0; f < 3; f++) {
        int16_t out[FRAMES * 6];
        SwrContext* swr = makeConverter(8, 6, formats[f], matrix, 1);
        int n = convert(swr, 8, formats[f], planes, out);
        CHECK(n == FRAMES);
        int wrong = 0;
        for (int i = 0; i < n; i++) {
            for (int o = 0; o < 6; o++) {
                double expected = (o < 2 ? 2 : 1) * h * planes[0][i];
                wrong += abs(out[i * 6 + o] - (int) expected) > 1;
                wrong += (out[i * 6 + o] < 0) != (planes[0][i] < 0); // no wrap
            }
        }
        if (wrong) {
            fprintf(stderr, "%s: %d samples off\n", formatNames[f], wrong);
        }
        CHECK(wrong == 0);
        swr_free(&swr);
    }
}

int main(void) {
    testWhatOnlyMoves();
    testAFoldPastFullScaleClips();
    testAPlacementIsCopiedExactly();
    testAScaledFoldStaysWithinFullScale();
    return checksDone("swr_matrix");
}
