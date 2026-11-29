/*
 * depth3d: libffmpegJNI for the ABIs FFmpeg is not built for (see
 * jni/ffmpeg-audio/Android.mk). Refusing to load makes System.loadLibrary
 * throw, so FfmpegLibrary.isAvailable() is false and the player keeps to the
 * platform's decoders.
 */
#include <jni.h>

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void) vm;
    (void) reserved;
    return JNI_ERR;
}
