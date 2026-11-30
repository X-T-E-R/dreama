package com.limelight.local.media

import java.util.Locale

/**
 * Which video files the player can open, by name. Media3 1.11.1 has an
 * extractor for each of [PLAYABLE]; for each of [UNSUPPORTED] it has none,
 * so those are listed (a library that hides them looks like it lost files)
 * but marked 「暂不支持」 and never handed to the player.
 *
 * M2TS and MTS are Blu-ray / AVCHD streams: MPEG-TS with 192-byte packets,
 * which Media3's TsExtractor (188-byte packets only) does not take; local
 * playback reads them with M2tsExtractor (see LocalExtractorsFactory).
 */
object ContainerSupport {

    private val PLAYABLE = setOf(
        "mp4", "m4v", "mov", "3gp", "3g2", "f4v", // MP4
        "mkv", "webm", // Matroska
        "ts", "tp", "trp", // MPEG-TS
        "m2ts", "mts", // MPEG-TS, 192-byte packets (M2tsExtractor)
        "avi", "divx", // AVI
        "flv",
        "mpg", "mpeg", "vob", // MPEG-PS
    )

    /** Extension to the name the message gives it. */
    private val UNSUPPORTED = linkedMapOf(
        "rmvb" to "RMVB",
        "rm" to "RealMedia",
        "wmv" to "WMV",
        "asf" to "ASF",
        "iso" to "ISO 光盘镜像",
        "ogv" to "OGV",
        "ogm" to "OGM",
    )

    /** The lowercase extension of a file name, path or URL (query and fragment ignored). */
    @JvmStatic
    fun extensionOf(nameOrUrl: String?): String? {
        if (nameOrUrl.isNullOrEmpty()) return null
        var s: String = nameOrUrl
        val cut = s.indexOfAny(charArrayOf('?', '#'))
        if (cut >= 0) s = s.substring(0, cut)
        s = s.substringAfterLast('/')
        val dot = s.lastIndexOf('.')
        if (dot < 0 || dot == s.length - 1) return null
        return s.substring(dot + 1).lowercase(Locale.ROOT)
    }

    /**
     * MPEG-TS by extension only: a TypeScript source is a .ts too, and a code
     * repository on a share holds thousands of them. These names are looked
     * into on opening ([requirePlayable]) and listed only from a size up
     * ([isVideoFile]).
     */
    private val TS_NAMES = setOf("ts", "tp", "trp")

    /**
     * The size from which a .ts/.tp/.trp is listed as a video whatever its
     * exact length. A transport stream of even a couple of seconds is larger
     * (2 s at 2 Mbit/s is 500 KB); a TypeScript source almost never is. A
     * smaller one is listed when it is a whole number of 188- or 192-byte
     * packets, as a short clip cut by a recorder or an editor is; about one
     * TypeScript source in a hundred is too, and gets 「这不是视频文件」 on
     * opening rather than a container error.
     */
    const val MIN_TS_BYTES = 512L * 1024

    /** What opening a file that is a video only by its name says. */
    const val NOT_A_VIDEO = "这不是视频文件"

    /** Whether a file is listed as a video: one the player opens, or one it says it cannot. */
    @JvmStatic
    fun isVideoName(name: String?): Boolean {
        val ext = extensionOf(name) ?: return false
        return ext in PLAYABLE || ext in UNSUPPORTED
    }

    /**
     * As [isVideoName], for a listing that knows the file's size: a
     * .ts/.tp/.trp under [MIN_TS_BYTES] that is not a whole number of
     * packets, an empty one, or a TypeScript declaration file (.d.ts), is not
     * listed. [sizeBytes] below 0 is a size the listing did not give, and the
     * name alone decides.
     */
    @JvmStatic
    fun isVideoFile(name: String?, sizeBytes: Long): Boolean {
        if (!isVideoName(name)) return false
        if (extensionOf(name) !in TS_NAMES) return true
        if (name!!.substringAfterLast('/').lowercase(Locale.ROOT).endsWith(".d.ts")) return false
        if (sizeBytes < 0 || sizeBytes >= MIN_TS_BYTES) return true
        return sizeBytes > 0 && (sizeBytes % TS_PACKET == 0L || sizeBytes % M2TS_PACKET == 0L)
    }

    private const val TS_PACKET = 188L
    private const val M2TS_PACKET = 192L

    /** The format's name if the player cannot open this file ("RMVB"), else null. */
    @JvmStatic
    fun unsupportedFormat(nameOrUrl: String?): String? = extensionOf(nameOrUrl)?.let { UNSUPPORTED[it] }

    /** The tag an unsupported file is listed with: 「暂不支持 RMVB」. */
    @JvmStatic
    fun badge(formatName: String): String = "暂不支持 $formatName"

    /** What opening one says. */
    @JvmStatic
    fun message(formatName: String): String = "暂不支持 $formatName 格式，可转成 MKV 或 MP4 后再播放"

    /** Throws [UnsupportedFormatException] for a file the player cannot open. */
    @JvmStatic
    fun requirePlayable(nameOrUrl: String?) {
        unsupportedFormat(nameOrUrl)?.let { throw UnsupportedFormatException(it, message(it)) }
    }

    /**
     * As [requirePlayable], but a file whose name says it cannot be opened is
     * looked at first: [head] reads its first [ContainerSniffer.HEAD_BYTES]
     * (null when the source has no way to look inside a file), and one that
     * turns out to be a container the player opens plays. Only called on
     * opening a file.
     *
     * Only a head that was read and is not recognised, or no head at all,
     * makes the file unsupported. A read that fails (the source is down, it
     * timed out, it wants signing in again) is not a verdict on the format: it
     * is thrown on as it came, for the source to report as its own failure.
     *
     * A .ts/.tp/.trp is looked at too, since a TypeScript source has the same
     * name: a head that was read and is no container the player opens (an
     * empty one included) is [NOT_A_VIDEO]. No head at all plays, as the name
     * says.
     */
    @JvmStatic
    fun requirePlayable(nameOrUrl: String?, head: () -> ByteArray?) {
        val ext = extensionOf(nameOrUrl) ?: return
        UNSUPPORTED[ext]?.let { return requireSniffed(it, head) }
        if (ext in TS_NAMES) {
            val b = head() ?: return
            if (ContainerSniffer.playable(b) == null) {
                throw UnsupportedFormatException("MPEG-TS", NOT_A_VIDEO, notAVideo = true)
            }
        }
    }

    /** The second half of [requirePlayable], for a file already known to be named as [formatName]. */
    @JvmStatic
    fun requireSniffed(formatName: String, head: () -> ByteArray?) {
        if (ContainerSniffer.playable(head()) == null) {
            throw UnsupportedFormatException(formatName, message(formatName))
        }
    }

    /** Extensions listed but not playable, for docs and tests. */
    val unsupportedExtensions: Set<String> get() = UNSUPPORTED.keys

    /** Extensions listed and playable, for docs and tests. */
    val playableExtensions: Set<String> get() = PLAYABLE
}

/**
 * The file can be listed but not played (see [ContainerSupport]). The message
 * is what the user is shown: 「暂不支持 RMVB 格式」, or 「这不是视频文件」
 * ([notAVideo]) for one that is a video only by its name.
 */
class UnsupportedFormatException(
    val formatName: String,
    message: String,
    val notAVideo: Boolean = false,
) : Exception(message)

/** Short names for codecs, as track labels and error messages show them. */
object CodecNames {

    /** "DTS-HD", "E-AC3 Atmos", …; null when the type is unknown. */
    @JvmStatic
    fun audio(mime: String?): String? {
        val m = mime?.lowercase(Locale.ROOT) ?: return null
        return when {
            m == "audio/mp4a-latm" -> "AAC"
            m == "audio/ac3" -> "AC3"
            m == "audio/eac3" -> "E-AC3"
            m == "audio/eac3-joc" -> "E-AC3 Atmos"
            m == "audio/ac4" -> "AC-4"
            m == "audio/true-hd" -> "TrueHD"
            m == "audio/vnd.dts" -> "DTS"
            m == "audio/vnd.dts.hd;profile=lbr" -> "DTS Express"
            m == "audio/vnd.dts.hd" -> "DTS-HD"
            m.startsWith("audio/vnd.dts.uhd") -> "DTS:X"
            m == "audio/flac" -> "FLAC"
            m == "audio/alac" -> "ALAC"
            m == "audio/opus" -> "Opus"
            m == "audio/vorbis" -> "Vorbis"
            m == "audio/mpeg" -> "MP3"
            m == "audio/mpeg-l2" -> "MP2"
            m == "audio/mpeg-l1" -> "MP1"
            m == "audio/raw" -> "PCM"
            m == "audio/g711-mlaw" || m == "audio/g711-alaw" -> "G.711"
            m == "audio/3gpp" -> "AMR-NB"
            m == "audio/amr-wb" -> "AMR-WB"
            m == "audio/mha1" || m == "audio/mhm1" -> "MPEG-H"
            m == "audio/iamf" -> "IAMF"
            m == "audio/dsd" -> "DSD"
            m == "audio/x-mlp" -> "MLP" // MatroskaAllAudioExtractor's placeholder
            m == "audio/x-hdmv-lpcm" -> "LPCM" // HdmvPayloadReaderFactory's placeholder
            else -> null
        }
    }

    /** "AV1", "VC-1", …; null when the type is unknown. */
    @JvmStatic
    fun video(mime: String?): String? {
        val m = mime?.lowercase(Locale.ROOT) ?: return null
        return when (m) {
            "video/avc" -> "H.264"
            "video/hevc" -> "HEVC"
            "video/mv-hevc" -> "MV-HEVC"
            "video/vvc" -> "H.266"
            "video/av01" -> "AV1"
            "video/x-vnd.on2.vp9" -> "VP9"
            "video/x-vnd.on2.vp8" -> "VP8"
            "video/wvc1", "video/x-hdmv-vc1" -> "VC-1" // the second HdmvPayloadReaderFactory's placeholder
            "video/mpeg2" -> "MPEG-2"
            "video/mpeg" -> "MPEG-1"
            "video/mp4v-es", "video/divx", "video/mp42", "video/mp43" -> "MPEG-4"
            "video/3gpp" -> "H.263"
            "video/dolby-vision" -> "杜比视界"
            "video/mjpeg" -> "Motion JPEG"
            "video/apv" -> "APV"
            else -> null
        }
    }

    /** "2.0", "5.1", "7.1" …; empty for an unknown count. */
    @JvmStatic
    fun channels(count: Int): String = when (count) {
        1 -> "1.0"
        2 -> "2.0"
        3 -> "3.0"
        4 -> "4.0"
        5 -> "5.0"
        6 -> "5.1"
        7 -> "6.1"
        8 -> "7.1"
        else -> if (count > 8) "${count}ch" else ""
    }
}

/**
 * Why a playback error happened, as far as the user can do something about
 * it, from Media3's error code and the format of the renderer that failed.
 * Pure, so the mapping is tested without a player.
 */
object PlaybackFormatErrors {

    enum class Kind {
        /** No extractor recognised the file (3003). */
        CONTAINER_UNSUPPORTED,
        /** No decoder for the video, or none that would start (4001, 4002, 4005). */
        VIDEO_UNSUPPORTED,
        /** The video decoder exists but not for this size or frame rate (4004). */
        VIDEO_EXCEEDS_CAPABILITIES,
        /** The video decoder failed part way (4003). */
        VIDEO_DECODING_FAILED,
        /** Neither the platform nor FFmpeg could decode the audio (4001, 4002, 4004, 4005). */
        AUDIO_UNDECODABLE,
        /** The audio decoder failed part way (4003): a damaged stretch, worth another go. */
        AUDIO_DECODING_FAILED,
        /** The decoded audio could not be played out (5001, 5002). */
        AUDIO_OUTPUT_FAILED,
        /** Anything else: the caller keeps its existing message. */
        OTHER,
    }

    data class Classified(val kind: Kind, val codecName: String? = null)

    // PlaybackException error codes (androidx.media3.common.PlaybackException)
    private const val PARSING_CONTAINER_UNSUPPORTED = 3003
    private const val DECODER_INIT_FAILED = 4001
    private const val DECODER_QUERY_FAILED = 4002
    private const val DECODING_FAILED = 4003
    private const val DECODING_FORMAT_EXCEEDS_CAPABILITIES = 4004
    private const val DECODING_FORMAT_UNSUPPORTED = 4005
    private const val AUDIO_TRACK_INIT_FAILED = 5001
    private const val AUDIO_TRACK_WRITE_FAILED = 5002

    /**
     * @param errorCode the PlaybackException's code
     * @param rendererMime sampleMimeType of the renderer's format when the error is a renderer's
     */
    @JvmStatic
    fun classify(errorCode: Int, rendererMime: String?): Classified {
        val video = rendererMime?.startsWith("video/") == true
        val audio = rendererMime?.startsWith("audio/") == true
        return when (errorCode) {
            PARSING_CONTAINER_UNSUPPORTED -> Classified(Kind.CONTAINER_UNSUPPORTED)
            DECODER_INIT_FAILED, DECODER_QUERY_FAILED, DECODING_FORMAT_UNSUPPORTED -> when {
                video -> Classified(Kind.VIDEO_UNSUPPORTED, CodecNames.video(rendererMime))
                audio -> Classified(Kind.AUDIO_UNDECODABLE, CodecNames.audio(rendererMime))
                else -> Classified(Kind.OTHER)
            }
            DECODING_FORMAT_EXCEEDS_CAPABILITIES -> when {
                video -> Classified(Kind.VIDEO_EXCEEDS_CAPABILITIES, CodecNames.video(rendererMime))
                audio -> Classified(Kind.AUDIO_UNDECODABLE, CodecNames.audio(rendererMime))
                else -> Classified(Kind.OTHER)
            }
            DECODING_FAILED -> when {
                video -> Classified(Kind.VIDEO_DECODING_FAILED, CodecNames.video(rendererMime))
                audio -> Classified(Kind.AUDIO_DECODING_FAILED, CodecNames.audio(rendererMime))
                else -> Classified(Kind.OTHER)
            }
            AUDIO_TRACK_INIT_FAILED, AUDIO_TRACK_WRITE_FAILED -> Classified(Kind.AUDIO_OUTPUT_FAILED)
            else -> Classified(Kind.OTHER)
        }
    }

    // C.FORMAT_* (androidx.media3.common.C): a renderer's support for the format it failed on
    private const val FORMAT_EXCEEDS_CAPABILITIES = 3
    private const val FORMAT_HANDLED = 4
    // A 3840 × 2160 frame: a picture with more pixels than this (an 8K, or a VR film's 5.7K) is
    // past what a phone-class decoder is sure to take
    private const val UHD_PIXELS = 3840L * 2160L

    /**
     * Whether a video error is the picture being too big for the decoder, so the message names
     * its size rather than its codec: the decoder said it is beyond it (4004) for a frame past
     * 4K, or a decoder the renderer took to be beyond itself, or to handle it, would not start
     * (or failed part way, beyond itself) on such a frame. A codec nothing decodes is not this,
     * nor is a 4K that is too fast (the existing "分辨率或帧率" message covers that).
     *
     * @param formatSupport the renderer's C.FORMAT_* for the format (ExoPlaybackException.rendererFormatSupport)
     */
    @JvmStatic
    fun isOversizeVideo(kind: Kind, width: Int, height: Int, formatSupport: Int): Boolean {
        if (width <= 0 || height <= 0 || width.toLong() * height.toLong() <= UHD_PIXELS) return false
        return when (kind) {
            Kind.VIDEO_EXCEEDS_CAPABILITIES -> true
            Kind.VIDEO_UNSUPPORTED ->
                formatSupport == FORMAT_EXCEEDS_CAPABILITIES || formatSupport == FORMAT_HANDLED
            Kind.VIDEO_DECODING_FAILED -> formatSupport == FORMAT_EXCEEDS_CAPABILITIES
            else -> false
        }
    }

    /**
     * The video codec to name when a file has video but the player can decode none of it
     * (it would otherwise play the sound over a black screen); null when there is no video
     * or some of it plays. [videoTracks] holds each video track's mime and whether a
     * renderer can play it.
     */
    @JvmStatic
    fun undecodableVideo(videoTracks: List<Pair<String?, Boolean>>): String? {
        if (videoTracks.isEmpty() || videoTracks.any { it.second }) return null
        return videoTracks.firstNotNullOfOrNull { CodecNames.video(it.first) } ?: ""
    }

    /** As [undecodableVideo], for audio: the file plays, silently, so this is only a notice. */
    @JvmStatic
    fun undecodableAudio(audioTracks: List<Pair<String?, Boolean>>): String? {
        if (audioTracks.isEmpty() || audioTracks.any { it.second }) return null
        return audioTracks.firstNotNullOfOrNull { CodecNames.audio(it.first) } ?: ""
    }
}
