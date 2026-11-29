package com.limelight.local.media

import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import com.limelight.local.media.PlaybackFormatErrors.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class FormatSupportTest {

    // Verified against Media3 1.11.1's DefaultExtractorsFactory with a sample of each; m2ts and mts
    // against LocalExtractorsFactory (M2tsExtractorTest)
    private val playable = listOf(
        "mp4", "m4v", "mov", "3gp", "3g2", "f4v", "mkv", "webm", "ts", "tp", "trp", "m2ts", "mts", "avi", "divx",
        "flv", "mpg", "mpeg", "vob",
    )
    private val unsupported = mapOf(
        "rmvb" to "RMVB", "rm" to "RealMedia", "wmv" to "WMV", "asf" to "ASF", "iso" to "ISO 光盘镜像",
        "ogv" to "OGV", "ogm" to "OGM",
    )

    @Test
    fun playableContainersAreListedAndOpened() {
        for (ext in playable) {
            for (name in listOf("Film.$ext", "Film.${ext.uppercase()}")) {
                assertTrue(name, ContainerSupport.isVideoName(name))
                assertNull(name, ContainerSupport.unsupportedFormat(name))
                ContainerSupport.requirePlayable(name)
            }
        }
        assertEquals(playable.toSet(), ContainerSupport.playableExtensions)
    }

    @Test
    fun unsupportedContainersAreListedButNamed() {
        for ((ext, label) in unsupported) {
            val name = "影片.$ext"
            assertTrue(name, ContainerSupport.isVideoName(name))
            assertEquals(label, ContainerSupport.unsupportedFormat(name))
            try {
                ContainerSupport.requirePlayable(name)
                fail("$name opened")
            } catch (e: UnsupportedFormatException) {
                assertEquals(label, e.formatName)
                assertEquals("暂不支持 $label 格式，可转成 MKV 或 MP4 后再播放", e.message)
            }
        }
        assertEquals(unsupported.keys, ContainerSupport.unsupportedExtensions)
        assertEquals("暂不支持 RMVB", ContainerSupport.badge("RMVB"))
    }

    private fun head(name: String): ByteArray =
        javaClass.classLoader!!.getResourceAsStream("test-media/heads/$name.head")!!.use { it.readBytes() }

    @Test
    fun aSmallTsIsATypeScriptSourceNotAVideo() {
        val min = ContainerSupport.MIN_TS_BYTES
        // A transport stream of even a few seconds is well over the threshold; TypeScript sources
        // in a code folder share the extension and are almost always under it
        assertTrue(min in 256L * 1024..1024L * 1024)
        for (ext in listOf("ts", "tp", "trp", "TS")) {
            assertFalse(ext, ContainerSupport.isVideoFile("index.$ext", 3_000))
            assertFalse(ext, ContainerSupport.isVideoFile("index.$ext", min - 1))
            assertTrue(ext, ContainerSupport.isVideoFile("Clip.$ext", min))
            assertTrue(ext, ContainerSupport.isVideoFile("Clip.$ext", 4_000_000_000L))
            // Under it, a whole number of TS or M2TS packets is a short real clip
            assertTrue(ext, ContainerSupport.isVideoFile("Clip.$ext", 188L * 1_000))
            assertTrue(ext, ContainerSupport.isVideoFile("Clip.$ext", 192L * 1_000))
            assertTrue(ext, ContainerSupport.isVideoFile("Clip.$ext", 188L))
            assertFalse(ext, ContainerSupport.isVideoFile("index.$ext", 188L * 1_000 + 1))
            assertFalse(ext, ContainerSupport.isVideoFile("index.$ext", 192L * 1_000 - 4))
            assertFalse("an empty file is no clip", ContainerSupport.isVideoFile("index.$ext", 0))
            // A listing that gives no size keeps the file (the open says what it is)
            assertTrue(ext, ContainerSupport.isVideoFile("Clip.$ext", -1))
        }
        // Type declarations are code whatever their size
        assertFalse(ContainerSupport.isVideoFile("lib.dom.d.ts", 2_000_000))
        assertFalse(ContainerSupport.isVideoFile("lib.dom.d.ts", 188L * 100))
        assertFalse(ContainerSupport.isVideoFile("src/types/Index.D.TS", -1))
        // The size rule is the .ts family's alone
        for (name in listOf("a.mkv", "a.mp4", "a.m2ts", "a.mts", "a.rmvb")) assertTrue(name, ContainerSupport.isVideoFile(name, 10))
        assertFalse(ContainerSupport.isVideoFile("a.srt", 4_000_000))
        assertFalse(ContainerSupport.isVideoFile(null, 4_000_000))
    }

    @Test
    fun aTsThatIsNotAStreamSaysItIsNotAVideo() {
        val code = "export const answer: number = 42;\n".repeat(200).toByteArray()
        for (name in listOf("Clip.ts", "Clip.TP", "Clip.trp")) {
            for (bytes in listOf(code, ByteArray(0), ByteArray(4096) { (it % 7).toByte() })) {
                try {
                    ContainerSupport.requirePlayable(name) { bytes }
                    fail("$name played ${bytes.size} bytes")
                } catch (e: UnsupportedFormatException) {
                    assertTrue(e.notAVideo)
                    assertEquals("这不是视频文件", e.message)
                    assertEquals(ContainerSupport.NOT_A_VIDEO, e.message)
                }
            }
            // A real stream plays, 188- or 192-byte packets alike, and an unreadable head is
            // left to the player
            ContainerSupport.requirePlayable(name) { head("ts") }
            ContainerSupport.requirePlayable(name) { head("m2ts") }
            ContainerSupport.requirePlayable(name) { null }
        }
        // Other playable names are not looked into
        for (name in listOf("Film.mkv", "Film.m2ts", "Film.mp4")) {
            ContainerSupport.requirePlayable(name) { throw AssertionError("$name was read") }
        }
        // An unsupported container keeps its own message
        try {
            ContainerSupport.requirePlayable("Film.rmvb") { code }
            fail()
        } catch (e: UnsupportedFormatException) {
            assertFalse(e.notAVideo)
            assertEquals("RMVB", e.formatName)
        }
    }

    @Test
    fun otherFilesAreNotVideos() {
        for (name in listOf("Film.srt", "Film.nfo", "poster.jpg", "Film.strm", "README", "Film.", ".mkv.part", "")) {
            assertFalse(name, ContainerSupport.isVideoName(name))
            assertNull(name, ContainerSupport.unsupportedFormat(name))
        }
        assertFalse(ContainerSupport.isVideoName(null))
    }

    @Test
    fun extensionIgnoresQueryFragmentAndFolders() {
        assertEquals("rmvb", ContainerSupport.extensionOf("http://nas:5005/dav/电影/Film.RMVB?token=x#t=10"))
        assertEquals("mkv", ContainerSupport.extensionOf("/dav/a%20b.mkv"))
        assertNull(ContainerSupport.extensionOf("/dav/season.1/Film"))
        assertNull(ContainerSupport.extensionOf("content://media/external/video/media/42"))
        assertEquals("RMVB", ContainerSupport.unsupportedFormat("http://h/x.rmvb?a=b"))
    }

    @Test
    fun codecNames() {
        val audio = mapOf(
            MimeTypes.AUDIO_AAC to "AAC", MimeTypes.AUDIO_AC3 to "AC3", MimeTypes.AUDIO_E_AC3 to "E-AC3",
            MimeTypes.AUDIO_E_AC3_JOC to "E-AC3 Atmos", MimeTypes.AUDIO_AC4 to "AC-4",
            MimeTypes.AUDIO_TRUEHD to "TrueHD", MimeTypes.AUDIO_DTS to "DTS", MimeTypes.AUDIO_DTS_HD to "DTS-HD",
            MimeTypes.AUDIO_DTS_EXPRESS to "DTS Express", MimeTypes.AUDIO_DTS_X to "DTS:X",
            MimeTypes.AUDIO_FLAC to "FLAC", MimeTypes.AUDIO_ALAC to "ALAC", MimeTypes.AUDIO_OPUS to "Opus",
            MimeTypes.AUDIO_VORBIS to "Vorbis", MimeTypes.AUDIO_MPEG to "MP3", MimeTypes.AUDIO_MPEG_L2 to "MP2",
            MimeTypes.AUDIO_MPEG_L1 to "MP1", MimeTypes.AUDIO_RAW to "PCM", MimeTypes.AUDIO_ALAW to "G.711",
            MimeTypes.AUDIO_MLAW to "G.711", MimeTypes.AUDIO_AMR_NB to "AMR-NB", MimeTypes.AUDIO_AMR_WB to "AMR-WB",
            MimeTypes.AUDIO_MPEGH_MHA1 to "MPEG-H", MimeTypes.AUDIO_MPEGH_MHM1 to "MPEG-H",
            MimeTypes.AUDIO_IAMF to "IAMF",
        )
        for ((mime, name) in audio) assertEquals(mime, name, CodecNames.audio(mime))
        val video = mapOf(
            MimeTypes.VIDEO_H264 to "H.264", MimeTypes.VIDEO_H265 to "HEVC", MimeTypes.VIDEO_AV1 to "AV1",
            MimeTypes.VIDEO_VP9 to "VP9", MimeTypes.VIDEO_VP8 to "VP8", MimeTypes.VIDEO_VC1 to "VC-1",
            MimeTypes.VIDEO_MPEG2 to "MPEG-2", MimeTypes.VIDEO_MPEG to "MPEG-1", MimeTypes.VIDEO_MP4V to "MPEG-4",
            MimeTypes.VIDEO_DIVX to "MPEG-4", MimeTypes.VIDEO_H263 to "H.263", MimeTypes.VIDEO_H266 to "H.266",
            MimeTypes.VIDEO_DOLBY_VISION to "杜比视界", MimeTypes.VIDEO_MJPEG to "Motion JPEG",
        )
        for ((mime, name) in video) assertEquals(mime, name, CodecNames.video(mime))
        assertNull(CodecNames.audio("audio/x-unknown"))
        assertNull(CodecNames.audio(null))
        assertNull(CodecNames.video("video/x-unknown"))
        assertEquals(listOf("", "1.0", "2.0", "3.0", "4.0", "5.0", "5.1", "6.1", "7.1", "10ch"),
            listOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 10).map(CodecNames::channels))
    }

    @Test
    fun errorsAreClassifiedByCodeAndRendererFormat() {
        val vc1 = MimeTypes.VIDEO_VC1
        val dts = MimeTypes.AUDIO_DTS
        fun c(code: Int, mime: String?) = PlaybackFormatErrors.classify(code, mime)
        assertEquals(Kind.CONTAINER_UNSUPPORTED, c(3003, null).kind)
        for (code in listOf(4001, 4002, 4005)) {
            assertEquals(PlaybackFormatErrors.Classified(Kind.VIDEO_UNSUPPORTED, "VC-1"), c(code, vc1))
            assertEquals(PlaybackFormatErrors.Classified(Kind.AUDIO_UNDECODABLE, "DTS"), c(code, dts))
            assertEquals(Kind.OTHER, c(code, null).kind)
        }
        assertEquals(Kind.VIDEO_EXCEEDS_CAPABILITIES, c(4004, MimeTypes.VIDEO_H265).kind)
        assertEquals(Kind.VIDEO_DECODING_FAILED, c(4003, MimeTypes.VIDEO_H264).kind)
        assertEquals(PlaybackFormatErrors.Classified(Kind.AUDIO_DECODING_FAILED, "DTS"), c(4003, dts))
        assertEquals(Kind.AUDIO_UNDECODABLE, c(4004, dts).kind)
        assertEquals(Kind.AUDIO_OUTPUT_FAILED, c(5001, null).kind)
        assertEquals(Kind.AUDIO_OUTPUT_FAILED, c(5002, dts).kind)
        for (code in listOf(1000, 2001, 3001, 3002, 6001, 7000)) assertEquals("$code", Kind.OTHER, c(code, vc1).kind)
    }

    @Test
    fun undecodableTracks() {
        assertNull(PlaybackFormatErrors.undecodableVideo(emptyList()))
        assertEquals("VC-1", PlaybackFormatErrors.undecodableVideo(listOf(MimeTypes.VIDEO_VC1 to false)))
        assertNull(PlaybackFormatErrors.undecodableVideo(listOf(MimeTypes.VIDEO_VC1 to false, MimeTypes.VIDEO_H264 to true)))
        assertEquals("", PlaybackFormatErrors.undecodableVideo(listOf("video/x-odd" to false)))
        assertNull(PlaybackFormatErrors.undecodableAudio(emptyList()))
        assertEquals("DTS:X", PlaybackFormatErrors.undecodableAudio(listOf(MimeTypes.AUDIO_DTS_X to false)))
        assertNull(PlaybackFormatErrors.undecodableAudio(listOf(MimeTypes.AUDIO_DTS_X to false, MimeTypes.AUDIO_AAC to true)))
    }

    @Test
    fun aPictureTooBigForTheDecoder() {
        val p = PlaybackFormatErrors
        // The decoder said it is beyond it, on a frame past 4K
        assertTrue(p.isOversizeVideo(Kind.VIDEO_EXCEEDS_CAPABILITIES, 7680, 4320, C.FORMAT_HANDLED))
        assertTrue(p.isOversizeVideo(Kind.VIDEO_EXCEEDS_CAPABILITIES, 5760, 2880, C.FORMAT_EXCEEDS_CAPABILITIES))
        // A 4K that is too fast keeps the codec's 分辨率或帧率 message
        assertFalse(p.isOversizeVideo(Kind.VIDEO_EXCEEDS_CAPABILITIES, 3840, 2160, C.FORMAT_EXCEEDS_CAPABILITIES))
        // A decoder that would not start on it, taken to be beyond itself or to handle it
        assertTrue(p.isOversizeVideo(Kind.VIDEO_UNSUPPORTED, 7680, 3840, C.FORMAT_EXCEEDS_CAPABILITIES))
        assertTrue(p.isOversizeVideo(Kind.VIDEO_UNSUPPORTED, 7680, 3840, C.FORMAT_HANDLED))
        // A codec nothing here decodes is named, whatever its size
        assertFalse(p.isOversizeVideo(Kind.VIDEO_UNSUPPORTED, 7680, 3840, C.FORMAT_UNSUPPORTED_SUBTYPE))
        assertFalse(p.isOversizeVideo(Kind.VIDEO_UNSUPPORTED, 7680, 3840, C.FORMAT_UNSUPPORTED_TYPE))
        // Failed part way: only on a decoder the renderer took to be beyond itself
        assertTrue(p.isOversizeVideo(Kind.VIDEO_DECODING_FAILED, 7680, 4320, C.FORMAT_EXCEEDS_CAPABILITIES))
        assertFalse(p.isOversizeVideo(Kind.VIDEO_DECODING_FAILED, 7680, 4320, C.FORMAT_HANDLED))
        // Not a video error, or no size
        assertFalse(p.isOversizeVideo(Kind.AUDIO_UNDECODABLE, 7680, 4320, C.FORMAT_EXCEEDS_CAPABILITIES))
        assertFalse(p.isOversizeVideo(Kind.OTHER, 7680, 4320, C.FORMAT_EXCEEDS_CAPABILITIES))
        assertFalse(p.isOversizeVideo(Kind.VIDEO_EXCEEDS_CAPABILITIES, 0, 4320, C.FORMAT_EXCEEDS_CAPABILITIES))
        assertFalse(p.isOversizeVideo(Kind.VIDEO_EXCEEDS_CAPABILITIES, -1, -1, C.FORMAT_EXCEEDS_CAPABILITIES))
    }
}
