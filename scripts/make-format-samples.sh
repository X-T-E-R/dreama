#!/bin/sh
# Generates small audio and container test files for checking playback
# formats on a headset (see README.md「能放的格式」).
#
#   sh scripts/make-format-samples.sh OUT_DIR          audio and containers
#   sh scripts/make-format-samples.sh OUT_DIR audio    audio only
#
# Needs ffmpeg with libx264, libsvtav1, libopus and libmp3lame, and bc.
#
# Each audio file is 16 s of a test picture over:
#   - channel k (in the file's own order) beeping at 300+100k Hz for 0.8 s
#     from t = 1.2k s, so each channel can be told apart after the downmix;
#   - 10.5 to 12.5 s: every channel near full scale at once (the limiter
#     must hold it without clipping);
#   - 13 to 16 s: a warbling 1 kHz centre "dialogue" tone over loud
#     surrounds (dialogue must stay in the middle and audible).
set -u
OUT=${1:?usage: $0 OUT_DIR [audio]}
mkdir -p "$OUT/audio" "$OUT/containers"
cd "$OUT"
ident() { # $1 = channel count
  n=$1; e=""
  k=0
  while [ $k -lt $n ]; do
    f=$((300 + 100 * k))
    s=$(echo "$k * 1.2" | bc)
    x="0.5*sin(2*PI*$f*t)*between(t,$s,$s+0.8)+0.95*sin(2*PI*(200+37*$k)*t)*between(t,10.5,12.5)"
    [ $k -eq 2 ] && x="$x+0.5*sin(2*PI*1000*t)*sin(2*PI*3*t)*between(t,13,16)"
    [ $k -ge 4 ] && x="$x+0.7*sin(2*PI*(150+11*$k)*t)*between(t,13,16)"
    if [ -z "$e" ]; then e="$x"; else e="$e|$x"; fi
    k=$((k + 1))
  done
  echo "$e"
}
V="-f lavfi -i testsrc2=size=1280x720:rate=24:duration=16"
venc="-c:v libx264 -preset veryfast -pix_fmt yuv420p -b:v 1500k"
mk() { # name layout channels codec-args container-args
  name=$1; layout=$2; n=$3; shift 3
  ffmpeg -nostdin -loglevel error -y $V -f lavfi -i "aevalsrc='$(ident $n)':c=$layout:s=48000:d=16" \
    $venc "$@" -shortest "$name" && echo "ok $name" || echo "FAIL $name"
}
mk audio/ac3_5.1.mkv 5.1 6 -c:a ac3 -b:a 448k
mk audio/ac3_4.0.mkv 4.0 4 -c:a ac3 -b:a 384k
mk audio/ac3_2.1.mkv 2.1 3 -c:a ac3 -b:a 256k
mk audio/eac3_5.1.mkv 5.1 6 -c:a eac3 -b:a 640k
mk audio/eac3_7.1.mkv 7.1 8 -c:a eac3 -b:a 1024k
mk audio/dts_5.1.mkv 5.1 6 -c:a dca -strict -2 -b:a 1509k
mk audio/dts_5.1.ts 5.1 6 -c:a dca -strict -2 -b:a 1509k
mk audio/truehd_5.1.mkv 5.1 6 -c:a truehd -strict -2
mk audio/truehd_7.1.mkv 7.1 8 -c:a truehd -strict -2
mk audio/mlp_5.1.mkv 5.1 6 -c:a mlp -strict -2
mk audio/flac_5.1.mkv 5.1 6 -c:a flac
mk audio/flac_7.1.mkv 7.1 8 -c:a flac
mk audio/opus_5.1.mkv 5.1 6 -c:a libopus -b:a 384k
# No vorbis_5.1.webm: FFmpeg's native Vorbis encoder refuses 5.1 and this build has no libvorbis
mk audio/aac_5.1.mp4 5.1 6 -c:a aac -b:a 384k
mk audio/alac_stereo.mp4 stereo 2 -c:a alac
mk audio/pcm_s24_5.1.mkv 5.1 6 -c:a pcm_s24le
mk audio/mp3_stereo.mp4 stereo 2 -c:a libmp3lame -b:a 192k
mk audio/ac3_5.1.ts 5.1 6 -c:a ac3 -b:a 448k
# Three audio tracks: AAC stereo (Chinese, default), AC-3 5.1 and DTS 5.1 (English)
ffmpeg -nostdin -loglevel error -y $V -f lavfi -i "aevalsrc='$(ident 2)':c=stereo:s=48000:d=16" \
  -f lavfi -i "aevalsrc='$(ident 6)':c=5.1:s=48000:d=16" -f lavfi -i "aevalsrc='$(ident 6)':c=5.1:s=48000:d=16" \
  -map 0:v -map 1:a -map 2:a -map 3:a $venc -c:a:0 aac -b:a:0 192k -c:a:1 ac3 -b:a:1 448k -c:a:2 dca -strict -2 \
  -metadata:s:a:0 language=chi -metadata:s:a:1 language=eng -metadata:s:a:2 language=eng \
  -disposition:a:0 default -disposition:a:1 0 -disposition:a:2 0 -shortest audio/multitrack_aac_ac3_dts.mkv && echo "ok multitrack"
[ "${2:-}" = audio ] && exit 0
# Containers
C="-f lavfi -i testsrc2=size=640x360:rate=24:duration=6 -f lavfi -i sine=f=440:d=6:r=48000"
cm() { name=$1; shift; ffmpeg -nostdin -loglevel error -y $C "$@" -shortest "containers/$name" && echo "ok $name" || echo "FAIL $name"; }
cm sample.mp4 -c:v libx264 -pix_fmt yuv420p -c:a aac
cm sample.mov -c:v libx264 -pix_fmt yuv420p -c:a aac
cm sample.m4v -c:v libx264 -pix_fmt yuv420p -c:a aac -f mp4
cm sample.f4v -c:v libx264 -pix_fmt yuv420p -c:a aac -f mp4
cm sample.3gp -c:v libx264 -pix_fmt yuv420p -c:a aac -ac 1 -ar 16000
cm sample.mkv -c:v libx264 -pix_fmt yuv420p -c:a aac
cm sample.webm -c:v libsvtav1 -c:a libopus
cm sample_av1.mkv -c:v libsvtav1 -c:a aac
cm sample.ts -c:v libx264 -pix_fmt yuv420p -c:a aac -f mpegts
cm sample.m2ts -c:v libx264 -pix_fmt yuv420p -c:a ac3 -f mpegts -mpegts_m2ts_mode 1
cm sample.mts -c:v libx264 -pix_fmt yuv420p -c:a ac3 -f mpegts -mpegts_m2ts_mode 1
cm sample.tp -c:v libx264 -pix_fmt yuv420p -c:a ac3 -f mpegts
cm sample.trp -c:v libx264 -pix_fmt yuv420p -c:a ac3 -f mpegts
cm sample.avi -c:v mpeg4 -c:a libmp3lame
cm sample.divx -c:v mpeg4 -vtag DX50 -c:a libmp3lame -f avi
cm sample.flv -c:v libx264 -pix_fmt yuv420p -c:a aac
cm sample.mpg -c:v mpeg2video -c:a mp2 -f vob
cm sample.mpeg -c:v mpeg2video -c:a mp2 -f vob
cm sample.vob -c:v mpeg2video -c:a ac3 -f vob
cm sample_mpeg2.ts -c:v mpeg2video -c:a mp2 -f mpegts
cm sample.wmv -c:v wmv2 -c:a wmav2 -f asf
cm sample.asf -c:v wmv2 -c:a wmav2 -f asf
cm sample.rm -vf scale=640:352 -c:v rv10 -c:a ac3 -f rm  # rv10 needs sizes in multiples of 16
cm sample.rmvb -c:v rv20 -c:a ac3 -f rm
# No sample.ogv: the ogg muxer takes no H.264 and this build has no Theora/Vorbis encoder
cm sample.mxf -c:v mpeg2video -c:a pcm_s16le -ar 48000 -f mxf
