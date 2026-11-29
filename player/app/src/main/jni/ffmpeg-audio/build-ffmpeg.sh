#!/bin/sh
# depth3d: rebuilds everything under jni/ffmpeg-audio/ that does not come
# from this repository (see README.md next to this script).
#
#   1. Media3's FFmpeg extension at the commit of the Media3 release the app
#      uses: the JNI glue (ffmpeg_jni.cc) and its Java classes, into
#      src/main/java/androidx/media3/decoder/ffmpeg/, then patches/*.patch.
#   2. FFmpeg's libavcodec, libswresample and libavutil, audio decoders only,
#      LGPL, as static libraries for arm64-v8a (arm64-v8a/ and include/).
#
# Every download is checked against the SHA-256 pinned below; the FFmpeg
# tarball is also the one signed by the FFmpeg release key
# (FCF986EA15E6E293A5644F10B4322F04D67658D8, ffmpeg.org/ffmpeg-devel.asc).
#
#   sh build-ffmpeg.sh                 both steps
#   sh build-ffmpeg.sh --sources-only  step 1
#   sh build-ffmpeg.sh --libs-only     step 2
#
# Needs: the NDK named by ndkVersion in app/build.gradle (or ANDROID_NDK_HOME),
# curl, tar with xz, make, patch, shasum or sha256sum. Downloads are cached in
# ${DREAMA_FFMPEG_CACHE:-~/.cache/dreama-ffmpeg}.

set -eu

FFMPEG_VERSION=7.1.5
FFMPEG_SHA256=de668509caf9e35e3cd162473441fdb29538c6d96ed080292b3cf9e6fc5d558f

MEDIA3_VERSION=1.11.1
MEDIA3_COMMIT=8c6678b657ede1e7883fc164ef73ed483c7796c3

ABI=arm64-v8a
API=21

# What Media3's FfmpegLibrary.getCodecName() can ask for, audio only. Raw PCM
# needs no decoder: Media3 hands it to the AudioTrack itself.
DECODERS="aac ac3 eac3 dca truehd mlp flac alac vorbis opus mp3 amrnb amrwb pcm_mulaw pcm_alaw"

HERE=$(cd "$(dirname "$0")" && pwd)
APP=$(cd "$HERE/../../../.." && pwd)
JAVA_DIR="$APP/src/main/java/androidx/media3/decoder/ffmpeg"
CACHE=${DREAMA_FFMPEG_CACHE:-${XDG_CACHE_HOME:-$HOME/.cache}/dreama-ffmpeg}

MODE=all
case "${1:-}" in
    "") ;;
    --sources-only) MODE=sources ;;
    --libs-only) MODE=libs ;;
    *) echo "usage: $0 [--sources-only|--libs-only]" >&2; exit 2 ;;
esac

sha256() {
    if command -v sha256sum >/dev/null 2>&1; then
        sha256sum "$1" | cut -d' ' -f1
    else
        shasum -a 256 "$1" | cut -d' ' -f1
    fi
}

# fetch URL SHA256 DEST: downloads once into the cache, refuses a mismatch
fetch() {
    _dest=$3
    if [ ! -f "$_dest" ] || [ "$(sha256 "$_dest")" != "$2" ]; then
        mkdir -p "$(dirname "$_dest")"
        curl -sSfL --retry 3 -o "$_dest.part" "$1"
        mv "$_dest.part" "$_dest"
    fi
    _got=$(sha256 "$_dest")
    if [ "$_got" != "$2" ]; then
        echo "SHA-256 mismatch for $1" >&2
        echo "  expected $2" >&2
        echo "  got      $_got" >&2
        rm -f "$_dest"
        exit 1
    fi
}

media3_sources() {
    base="https://raw.githubusercontent.com/androidx/media/$MEDIA3_COMMIT"
    lib="$base/libraries/decoder_ffmpeg"
    dl="$CACHE/media3-$MEDIA3_COMMIT"
    pkg=src/main/java/androidx/media3/decoder/ffmpeg

    fetch "$base/LICENSE" cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30 "$dl/LICENSE"
    fetch "$lib/src/main/jni/ffmpeg_jni.cc" 68e6919f91cf810a86ee44ca8d045e60df2e45b31a75ed2985b8100043e4ad4b "$dl/ffmpeg_jni.cc"
    fetch "$lib/proguard-rules.txt" 49b9ae90e4409e8cf12ee555ef308c92cb56516bb767e13b34cd051e3c9cd982 "$dl/proguard-rules.txt"
    fetch "$lib/$pkg/FfmpegAudioDecoder.java" 64b5ff45fd9f60b6775d542bda141698e5d32cacdd04ddd96141e86f2c0a51f8 "$dl/FfmpegAudioDecoder.java"
    fetch "$lib/$pkg/FfmpegAudioRenderer.java" 230bcaef26ddd233f7f2ac0cdd7a5896d98e7d8dd8d4c9b2ea1942c483b05c48 "$dl/FfmpegAudioRenderer.java"
    fetch "$lib/$pkg/FfmpegDecoderException.java" 9e73968d0802b2d7f8add911ec4dc5a6e621777e997eca74332e173c5463ad7a "$dl/FfmpegDecoderException.java"
    fetch "$lib/$pkg/FfmpegLibrary.java" a0843232be53210aefe97d8bc0a0268ac781cc7ce72e2d47bf42cd07f8048880 "$dl/FfmpegLibrary.java"
    fetch "$lib/$pkg/package-info.java" 1d75d02151fcec7a1c0036ee4a216e885ae91e1f85e8c9ddfbd72b4def6709be "$dl/package-info.java"

    # The video renderer is left out: the app decodes video with MediaCodec only
    mkdir -p "$JAVA_DIR"
    for f in FfmpegAudioDecoder FfmpegAudioRenderer FfmpegDecoderException FfmpegLibrary package-info; do
        cp "$dl/$f.java" "$JAVA_DIR/$f.java"
    done
    cp "$dl/LICENSE" "$HERE/LICENSE.media3"
    cp "$dl/ffmpeg_jni.cc" "$HERE/ffmpeg_jni.cc"
    # Paths in the patches are relative to app/src/main
    for p in "$HERE"/patches/*.patch; do
        patch -s -f -p1 -d "$APP/src/main" < "$p"
    done
    echo "Media3 $MEDIA3_VERSION ($MEDIA3_COMMIT) FFmpeg extension sources updated"
}

ffmpeg_libs() {
    ndk_version=$(sed -n 's/^ *ndkVersion *"\(.*\)".*/\1/p' "$APP/build.gradle" | head -n 1)
    if [ -n "${ANDROID_NDK_HOME:-}" ]; then
        ndk=$ANDROID_NDK_HOME
    else
        ndk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}/ndk/$ndk_version
    fi
    case "$(uname -s)" in
        Darwin) host=darwin-x86_64 ;;
        Linux) host=linux-x86_64 ;;
        *) echo "unsupported build host $(uname -s)" >&2; exit 1 ;;
    esac
    bin="$ndk/toolchains/llvm/prebuilt/$host/bin"
    if [ ! -x "$bin/aarch64-linux-android$API-clang" ]; then
        echo "No NDK clang at $bin (want NDK $ndk_version, or set ANDROID_NDK_HOME)" >&2
        exit 1
    fi

    tarball="$CACHE/ffmpeg-$FFMPEG_VERSION.tar.xz"
    fetch "https://ffmpeg.org/releases/ffmpeg-$FFMPEG_VERSION.tar.xz" "$FFMPEG_SHA256" "$tarball"

    work=$(mktemp -d "$CACHE/build.XXXXXX")
    trap 'rm -rf "$work"' EXIT INT TERM
    tar -xJf "$tarball" -C "$work"
    src="$work/ffmpeg-$FFMPEG_VERSION"

    enable=""
    for d in $DECODERS; do
        enable="$enable --enable-decoder=$d"
    done

    # Tools are found on PATH and the build runs in the source tree, so no
    # path of this machine ends up in the libraries: FFmpeg keeps its
    # configure line in libavutil, and __FILE__ stays relative.
    (
        cd "$src"
        PATH="$bin:$PATH"
        export PATH
        ./configure \
            --prefix=/dreama-ffmpeg \
            --target-os=android \
            --arch=aarch64 \
            --cpu=armv8-a \
            --cross-prefix=aarch64-linux-android$API- \
            --nm=llvm-nm \
            --ar=llvm-ar \
            --ranlib=llvm-ranlib \
            --strip=llvm-strip \
            --enable-static \
            --disable-shared \
            --enable-pic \
            --disable-debug \
            --disable-doc \
            --disable-programs \
            --disable-autodetect \
            --disable-network \
            --disable-everything \
            --disable-avdevice \
            --disable-avformat \
            --disable-swscale \
            --disable-postproc \
            --disable-avfilter \
            --disable-symver \
            --disable-v4l2-m2m \
            --disable-vulkan \
            --enable-swresample \
            --extra-cflags="-ffunction-sections -fdata-sections -mbranch-protection=standard" \
            $enable > "$work/configure.log"
        if ! grep -q '^License: LGPL version 2.1 or later' "$work/configure.log"; then
            echo "FFmpeg configured with a licence other than LGPL-2.1+:" >&2
            grep '^License:' "$work/configure.log" >&2 || true
            exit 1
        fi
        jobs=$(getconf _NPROCESSORS_ONLN 2>/dev/null || echo 4)
        make -j"$jobs" > "$work/make.log" 2>&1 || { tail -n 40 "$work/make.log" >&2; exit 1; }
        make install-libs install-headers DESTDIR="$work/stage" > /dev/null
    )

    stage="$work/stage/dreama-ffmpeg"
    for lib in libavcodec.a libswresample.a libavutil.a; do
        if grep -q "$HOME" "$stage/lib/$lib"; then
            echo "$lib names a path of this machine; refusing to install it" >&2
            exit 1
        fi
    done
    rm -rf "$HERE/$ABI" "$HERE/include"
    mkdir -p "$HERE/$ABI" "$HERE/include"
    cp "$stage/lib/libavcodec.a" "$stage/lib/libswresample.a" "$stage/lib/libavutil.a" "$HERE/$ABI/"
    cp -R "$stage/include/libavcodec" "$stage/include/libavutil" "$stage/include/libswresample" "$HERE/include/"
    cp "$src/COPYING.LGPLv2.1" "$HERE/COPYING.LGPLv2.1"
    echo "FFmpeg $FFMPEG_VERSION ($ABI, API $API, NDK $ndk_version) installed:"
    ls -l "$HERE/$ABI"
}

case $MODE in
    all) media3_sources; ffmpeg_libs ;;
    sources) media3_sources ;;
    libs) ffmpeg_libs ;;
esac
