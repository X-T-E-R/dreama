/*
 * depth3d: how ffmpeg_jni.cc hands swresample the channel placement matrix
 * (com.limelight.local.audio.ChannelPlacement). Kept apart from the Media3
 * glue so the host tests (app/src/test/cpp/test_swr_matrix.c) run it against
 * a real libswresample.
 *
 * swresample mixes in the format it picks for the conversion, and for 16-bit
 * input and output that is 16-bit integers: each output is
 * (sum of coefficient * sample + 16384) >> 15 with no clipping, so a slot
 * whose weights add up past full scale wraps around (two loud channels
 * folded into one turn into a loud click of the opposite sign) instead of
 * clipping. Mixing in float clips when the sum is converted back to 16 bits.
 *
 * A matrix that only moves channels (every weight 0 or 1, at most one per
 * output) is left in swresample's own choice: a 16-bit copy is bit exact,
 * and the common layouts are all of that kind. Anything else (a fold, a
 * weight scaled down to keep a fold within full scale) is mixed in float.
 *
 * Include after the FFmpeg headers (libavutil/opt.h, libswresample).
 */
#ifndef DEPTH3D_CHANNEL_MATRIX_H
#define DEPTH3D_CHANNEL_MATRIX_H

/* Whether the out * in weights (out channel by out channel) only move channels. */
static inline int channelMatrixOnlyMoves(const double* matrix, int in, int out) {
  for (int o = 0; o < out; o++) {
    int ones = 0;
    for (int i = 0; i < in; i++) {
      double w = matrix[o * in + i];
      if (w == 1.0) {
        ones++;
      } else if (w != 0.0) {
        return 0;
      }
    }
    if (ones > 1) {
      return 0;
    }
  }
  return 1;
}

/*
 * swr_set_matrix() for an allocated, not yet initialised context, choosing
 * float mixing for a matrix that does more than move channels. Returns
 * swresample's error, or 0.
 */
static inline int setChannelMatrix(SwrContext* swr, const double* matrix, int in, int out) {
  int result = swr_set_matrix(swr, matrix, in);
  if (result < 0 || channelMatrixOnlyMoves(matrix, in, out)) {
    return result;
  }
  return av_opt_set_sample_fmt(swr, "internal_sample_fmt", AV_SAMPLE_FMT_FLTP, 0);
}

#endif /* DEPTH3D_CHANNEL_MATRIX_H */
