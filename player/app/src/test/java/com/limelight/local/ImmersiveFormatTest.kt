package com.limelight.local

import com.limelight.binding.video.XrShared
import com.limelight.local.media.StereoHint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/**
 * What 自动 picks for a video's 片源 and a round picture's eye packing (ImmersiveFormat.kt):
 * the order of the evidence, the container's spatial metadata, file-name tokens and the frame's shape.
 */
class ImmersiveFormatTest {

    // ---- MP4 / Matroska projection data, built as Media3 hands it over ----

    private fun box(type: String, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        val size = 8 + payload.size
        out.write(byteArrayOf((size ushr 24).toByte(), (size ushr 16).toByte(), (size ushr 8).toByte(), size.toByte()))
        out.write(type.toByteArray(Charsets.US_ASCII))
        out.write(payload)
        return out.toByteArray()
    }

    private fun u32(v: Long): ByteArray =
        byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())

    // version/flags, then top, bottom, left, right bounds (0.32 fixed point)
    private fun equiPayload(top: Long = 0, bottom: Long = 0, left: Long = 0, right: Long = 0): ByteArray =
        u32(0) + u32(top) + u32(bottom) + u32(left) + u32(right)

    private val prhd = box("prhd", u32(0) + u32(0) + u32(0) + u32(0))
    private val quarter = 0x40000000L

    private fun projBox(vararg children: ByteArray): ByteArray =
        box("proj", children.fold(ByteArray(0)) { acc, b -> acc + b })

    @Test
    fun mp4ProjBoxGivesTheProjectionFromItsEquirectBounds() {
        assertEquals(StereoSourceFormat.VR360, SourceShape.projectionFromData(projBox(prhd, box("equi", equiPayload()))))
        assertEquals(
            StereoSourceFormat.VR180,
            SourceShape.projectionFromData(projBox(prhd, box("equi", equiPayload(left = quarter, right = quarter)))),
        )
        // Cropped top and bottom does not change what it is across
        assertEquals(
            StereoSourceFormat.VR180,
            SourceShape.projectionFromData(
                projBox(prhd, box("equi", equiPayload(top = quarter / 2, bottom = quarter / 2, left = quarter, right = quarter))),
            ),
        )
        // A 90° strip is neither
        assertNull(SourceShape.projectionFromData(projBox(prhd, box("equi", equiPayload(left = 0x60000000L, right = 0x60000000L)))))
    }

    @Test
    fun cubeMapsMeshesAndBrokenBoxesGiveNoProjection() {
        assertNull(SourceShape.projectionFromData(projBox(prhd, box("cbmp", u32(0) + u32(0) + u32(0)))))
        assertNull(SourceShape.projectionFromData(projBox(prhd, box("mshp", ByteArray(64)))))
        // A child that runs past its parent
        val broken = projBox(prhd, box("equi", equiPayload())).copyOf(30)
        broken[3] = 30
        assertNull(SourceShape.projectionFromData(broken))
        // An equi too short to hold its bounds
        assertNull(SourceShape.projectionFromData(projBox(prhd, box("equi", u32(0) + u32(0)))))
        assertNull(SourceShape.projectionFromData(ByteArray(7)))
        assertNull(SourceShape.projectionFromData(ByteArray(0)))
    }

    @Test
    fun matroskaProjectionPrivateIsTheBarePayload() {
        assertEquals(StereoSourceFormat.VR360, SourceShape.projectionFromData(equiPayload()))
        assertEquals(StereoSourceFormat.VR180, SourceShape.projectionFromData(equiPayload(left = quarter, right = quarter)))
        // A Matroska cube map's 12 bytes
        assertNull(SourceShape.projectionFromData(ByteArray(12)))
    }

    @Test
    fun containerStereoModeIsTheEyesPacking() {
        assertSame(SourceShapeClue.NONE, SourceShape.fromContainer(null, -1))
        assertEquals(SourceShapeClue(null, ImmersiveLayout.SBS), SourceShape.fromContainer(null, 2))
        assertEquals(SourceShapeClue(null, ImmersiveLayout.OU), SourceShape.fromContainer(null, 1))
        assertEquals(
            SourceShapeClue(StereoSourceFormat.VR360, ImmersiveLayout.MONO),
            SourceShape.fromContainer(projBox(prhd, box("equi", equiPayload())), 0),
        )
        // STEREO_MODE_STEREO_MESH says nothing about halves
        assertSame(SourceShapeClue.NONE, SourceShape.fromContainer(null, 3))
    }

    // ---- What 自动 picks: the order of the evidence ----

    private fun names(vararg n: String) = SourceShape.fromNames(*n)

    @Test
    fun containerProjectionGoesOverHintAndName() {
        val inputs = SourceShapeInputs.EMPTY
            .withContainer(SourceShape.fromContainer(projBox(prhd, box("equi", equiPayload())), 1))
            .withHint(StereoHint.VR180)
            .withName(names("Trip_VR180_SBS.mp4"))
        val d = SourceShape.resolve(inputs)
        assertEquals(StereoSourceFormat.VR360, d.format)
        assertEquals(ImmersiveLayout.OU, d.layout360)
    }

    @Test
    fun roundHintGoesOverNameAndFlatContainer() {
        val d = SourceShape.resolve(
            SourceShapeInputs.EMPTY
                .withHint(StereoHint.VR360)
                .withName(names("Concert_VR180.mp4"))
                .withContainer(SourceShape.fromContainer(null, 2)),
        )
        assertEquals(StereoSourceFormat.VR360, d.format)
        assertEquals(ImmersiveLayout.SBS, d.layout360)
    }

    @Test
    fun roundNameGoesOverFlatHint() {
        // A site that tags a VR180 film only as 左右
        val d = SourceShape.resolve(SourceShapeInputs.EMPTY.withHint(StereoHint.SBS).withName(names("Beach VR180.mp4")))
        assertEquals(StereoSourceFormat.VR180, d.format)
        assertEquals(ImmersiveLayout.SBS, d.layout180)
    }

    @Test
    fun bareNumberCountsOnlyWhenTheFrameHasARoundShape() {
        val bare = SourceShapeInputs.EMPTY.withName(names("Trip_360.mp4"))
        assertEquals(StereoSourceFormat.AUTO, SourceShape.resolve(bare).format)
        assertEquals(StereoSourceFormat.AUTO, SourceShape.resolve(bare.withFrame(1920, 1080)).format)
        assertEquals(StereoSourceFormat.VR360, SourceShape.resolve(bare.withFrame(3840, 1920)).format)
        assertEquals(StereoSourceFormat.VR360, SourceShape.resolve(bare.withFrame(4096, 4096)).format)

        val days = SourceShapeInputs.EMPTY.withName(names("My 180 Days (2019).mkv"))
        assertEquals(StereoSourceFormat.AUTO, SourceShape.resolve(days.withFrame(1920, 800)).format)
        // A flat hint goes over a bare number in a flat-shaped frame
        assertEquals(StereoSourceFormat.SBS, SourceShape.resolve(days.withHint(StereoHint.SBS).withFrame(3840, 1080)).format)
    }

    @Test
    fun flatEvidenceInOrder() {
        // The flat hint over the container's stereo mode
        assertEquals(
            StereoSourceFormat.SBS,
            SourceShape.resolve(
                SourceShapeInputs.EMPTY.withHint(StereoHint.SBS).withContainer(SourceShape.fromContainer(null, 1)),
            ).format,
        )
        // The container's stereo mode over the name
        assertEquals(
            StereoSourceFormat.OU,
            SourceShape.resolve(
                SourceShapeInputs.EMPTY.withContainer(SourceShape.fromContainer(null, 1)).withName(names("Film.3D.HSBS.mkv")),
            ).format,
        )
        assertEquals(StereoSourceFormat.SBS, SourceShape.resolve(SourceShapeInputs.EMPTY.withName(names("Film.3D.HSBS.mkv"))).format)
        // A mono stereo mode is no flat 3D
        assertEquals(
            StereoSourceFormat.AUTO,
            SourceShape.resolve(SourceShapeInputs.EMPTY.withContainer(SourceShape.fromContainer(null, 0))).format,
        )
        assertEquals(StereoSourceFormat.AUTO, SourceShape.resolve(SourceShapeInputs.EMPTY).format)
        // MV-HEVC and 2D hints say nothing
        assertEquals(StereoSourceFormat.AUTO, SourceShape.resolve(SourceShapeInputs.EMPTY.withHint(StereoHint.MVHEVC)).format)
        assertEquals(StereoSourceFormat.AUTO, SourceShape.resolve(SourceShapeInputs.EMPTY.withHint(null)).format)
    }

    @Test
    fun packingOfARoundPicture() {
        val vr180 = SourceShapeInputs.EMPTY.withHint(StereoHint.VR180)
        // Nearly every VR180 is stereo side by side; a 360 one eye
        assertEquals(ImmersiveLayout.SBS, SourceShape.resolve(vr180).layout180)
        assertEquals(ImmersiveLayout.MONO, SourceShape.resolve(vr180).layout360)
        // The frame's shape
        assertEquals(ImmersiveLayout.SBS, SourceShape.resolve(vr180.withFrame(5760, 2880)).layout180)
        assertEquals(ImmersiveLayout.MONO, SourceShape.resolve(vr180.withFrame(2880, 2880)).layout180)
        assertEquals(ImmersiveLayout.OU, SourceShape.resolve(vr180.withFrame(2880, 5760)).layout180)
        assertEquals(ImmersiveLayout.OU, SourceShape.resolve(vr180.withFrame(4096, 4096)).layout360)
        assertEquals(ImmersiveLayout.MONO, SourceShape.resolve(vr180.withFrame(4096, 2048)).layout360)
        assertEquals(ImmersiveLayout.SBS, SourceShape.resolve(vr180.withFrame(7680, 1920)).layout360)
        // The name over the frame's shape
        assertEquals(
            ImmersiveLayout.OU,
            SourceShape.resolve(vr180.withName(names("Dive_180_TB.mp4")).withFrame(4096, 2048)).layout180,
        )
        // A flat hint's packing over the name's
        assertEquals(
            ImmersiveLayout.OU,
            SourceShape.resolve(
                SourceShapeInputs.EMPTY.withHint(StereoHint.OU).withName(names("Dive_VR180_LR.mp4")),
            ).layout180,
        )
        // The container's stereo mode over all of it
        assertEquals(
            ImmersiveLayout.MONO,
            SourceShape.resolve(
                vr180.withContainer(SourceShape.fromContainer(null, 0)).withName(names("Dive_180_TB.mp4")).withFrame(4096, 2048),
            ).layout180,
        )
    }

    @Test
    fun withFrameIgnoresUnknownSizes() {
        val a = SourceShapeInputs.EMPTY.withFrame(3840, 1920)
        assertEquals(a, a.withFrame(0, 1080))
        assertEquals(a, a.withFrame(1920, -1))
    }

    // ---- File names ----

    private fun format(name: String) = SourceShape.fromName(name).format
    private fun layout(name: String) = SourceShape.fromName(name).layout

    @Test
    fun namedProjections() {
        assertEquals(StereoSourceFormat.VR180, format("Concert_VR180_SBS.mp4"))
        assertEquals(ImmersiveLayout.SBS, layout("Concert_VR180_SBS.mp4"))
        assertEquals(StereoSourceFormat.VR360, format("Concert 360° 3D TB.mp4"))
        assertEquals(ImmersiveLayout.OU, layout("Concert 360° 3D TB.mp4"))
        assertEquals(StereoSourceFormat.VR180, format("trip_180x180_3dh_LR.mp4"))
        assertEquals(ImmersiveLayout.SBS, layout("trip_180x180_3dh_LR.mp4"))
        assertEquals(StereoSourceFormat.VR360, format("city_360x180.mp4"))
        assertEquals(StereoSourceFormat.VR180, format("sbs180_beach.mp4"))
        assertEquals(ImmersiveLayout.SBS, layout("sbs180_beach.mp4"))
        assertEquals(StereoSourceFormat.VR180, format("vr180lr.mp4"))
        assertEquals(StereoSourceFormat.VR360, format("vr360mono.mp4"))
        assertEquals(ImmersiveLayout.MONO, layout("vr360mono.mp4"))
        assertEquals(StereoSourceFormat.VR360, format("山顶 360度.mp4"))
        assertEquals(StereoSourceFormat.VR360, format("西湖全景 360.mp4"))
        assertEquals(StereoSourceFormat.VR360, format("Alps panorama 360.mp4"))
        assertEquals(StereoSourceFormat.VR180, format("Film_180_LR.mp4"))
        assertEquals(StereoSourceFormat.VR180, format("Film 180 3D.mp4"))
    }

    @Test
    fun bareNumbersAreWeak() {
        val c = SourceShape.fromName("Trip_360.mp4")
        assertNull(c.format)
        assertEquals(StereoSourceFormat.VR360, c.weakFormat)
        assertEquals(StereoSourceFormat.VR180, SourceShape.fromName("My 180 Days.mkv").weakFormat)
        assertNull(SourceShape.fromName("My 180 Days.mkv").format)
    }

    @Test
    fun fisheyeIsNotTakenForAnEquirect() {
        assertNull(format("Canon_RF52_180_3D.mp4"))
        assertNull(format("fisheye190 VR180.mp4"))
        assertNull(SourceShape.fromName("mkx200 180.mp4").weakFormat)
        // A 360 is not fisheye
        assertEquals(StereoSourceFormat.VR360, format("fisheye VR360.mp4"))
    }

    @Test
    fun flatPackings() {
        assertEquals(StereoSourceFormat.SBS, format("Avatar.2009.1080p.3D.HSBS.mkv"))
        assertEquals(StereoSourceFormat.OU, format("Avatar.2009.1080p.3D.HOU.mkv"))
        assertEquals(StereoSourceFormat.OU, format("Gravity (top and bottom).mkv"))
        assertEquals(StereoSourceFormat.SBS, format("Gravity side by side.mkv"))
        assertEquals(StereoSourceFormat.OU, format("Gravity over under.mkv"))
        // Short words are a packing only beside a "3D" or a projection
        assertSame(SourceShapeClue.NONE, SourceShape.fromName("Movie.LR.mkv"))
        assertSame(SourceShapeClue.NONE, SourceShape.fromName("Tab.Hunter.mkv"))
        assertEquals(StereoSourceFormat.SBS, format("Movie.3D.LR.mkv"))
        assertEquals(StereoSourceFormat.OU, format("Movie.3D.TB.mkv"))
        // Mono alone says nothing
        assertSame(SourceShapeClue.NONE, SourceShape.fromName("Movie.MONO.mkv"))
        assertSame(SourceShapeClue.NONE, SourceShape.fromName("Avatar.2009.1080p.BluRay.x264.mkv"))
        assertSame(SourceShapeClue.NONE, SourceShape.fromName(""))
    }

    @Test
    fun severalNamesARoundOneWins() {
        val c = SourceShape.fromNames(null, "Film.3D.HSBS.mkv", "Film VR360")
        assertEquals(StereoSourceFormat.VR360, c.format)
        assertEquals(ImmersiveLayout.SBS, c.layout)
        assertEquals(StereoSourceFormat.SBS, SourceShape.fromNames("Film.3D.HSBS.mkv", "Film").format)
        assertEquals(StereoSourceFormat.VR180, SourceShape.fromNames("", "  ", "Film_180.mp4").weakFormat)
        assertSame(SourceShapeClue.NONE, SourceShape.fromNames(null, ""))
    }

    // ---- Shapes ----

    @Test
    fun frameFitsARoundPicture() {
        assertTrue(SourceShape.frameFits(StereoSourceFormat.VR180, 5760, 2880))
        assertTrue(SourceShape.frameFits(StereoSourceFormat.VR180, 2880, 2880))
        assertTrue(SourceShape.frameFits(StereoSourceFormat.VR180, 2880, 5760))
        assertFalse(SourceShape.frameFits(StereoSourceFormat.VR180, 1920, 1080))
        assertTrue(SourceShape.frameFits(StereoSourceFormat.VR360, 3840, 1920))
        assertTrue(SourceShape.frameFits(StereoSourceFormat.VR360, 4096, 4096))
        assertTrue(SourceShape.frameFits(StereoSourceFormat.VR360, 7680, 1920))
        assertFalse(SourceShape.frameFits(StereoSourceFormat.VR360, 1920, 1080))
        assertFalse(SourceShape.frameFits(StereoSourceFormat.VR360, 0, 1080))
        assertFalse(SourceShape.frameFits(StereoSourceFormat.SBS, 3840, 1920))
    }

    @Test
    fun layoutFromAspectBounds() {
        assertNull(SourceShape.layoutFromAspect(StereoSourceFormat.VR180, 0, 0))
        assertNull(SourceShape.layoutFromAspect(StereoSourceFormat.SBS, 3840, 1080))
        // A VR180 squeezed into 16:9 is still two eyes side by side
        assertEquals(ImmersiveLayout.SBS, SourceShape.layoutFromAspect(StereoSourceFormat.VR180, 3840, 2160))
        assertEquals(ImmersiveLayout.MONO, SourceShape.layoutFromAspect(StereoSourceFormat.VR180, 2160, 2160))
        assertEquals(ImmersiveLayout.OU, SourceShape.layoutFromAspect(StereoSourceFormat.VR180, 2160, 4320))
        assertEquals(ImmersiveLayout.OU, SourceShape.layoutFromAspect(StereoSourceFormat.VR360, 3840, 3840))
        assertEquals(ImmersiveLayout.MONO, SourceShape.layoutFromAspect(StereoSourceFormat.VR360, 3840, 1920))
        assertEquals(ImmersiveLayout.SBS, SourceShape.layoutFromAspect(StereoSourceFormat.VR360, 7680, 1920))
    }

    // ---- Launch extras, the renderer's request, the tracker ----

    @Test
    fun hintTravelsByName() {
        assertEquals(StereoHint.VR180, SourceShape.hintFromName("VR180"))
        assertEquals(StereoHint.VR360, SourceShape.hintFromName(StereoHint.VR360.name))
        assertEquals(StereoHint.MONO, SourceShape.hintFromName("vr180"))
        assertEquals(StereoHint.MONO, SourceShape.hintFromName(null))
    }

    @Test
    fun rendererRequestAndFlatCodes() {
        assertEquals(ImmersiveMode(XrShared.IMMERSIVE_PROJ_180, ImmersiveLayout.SBS), ImmersiveMode.of(StereoSourceFormat.VR180, ImmersiveLayout.SBS))
        assertEquals(ImmersiveMode(XrShared.IMMERSIVE_PROJ_360, ImmersiveLayout.OU), ImmersiveMode.of(StereoSourceFormat.VR360, ImmersiveLayout.OU))
        assertSame(ImmersiveMode.FLAT, ImmersiveMode.of(StereoSourceFormat.SBS, ImmersiveLayout.SBS))
        assertFalse(ImmersiveMode.FLAT.isImmersive)
        // The screen's stereo pass only knows AUTO / SBS / OU
        assertEquals(XrShared.STEREO_SRC_AUTO, StereoSourceFormat.VR180.flatNativeCode)
        assertEquals(XrShared.STEREO_SRC_AUTO, StereoSourceFormat.VR360.flatNativeCode)
        assertEquals(XrShared.STEREO_SRC_SBS, StereoSourceFormat.SBS.flatNativeCode)
        assertEquals(XrShared.STEREO_SRC_VR180, StereoSourceFormat.VR180.nativeCode)
        for (l in ImmersiveLayout.entries) assertEquals(l, ImmersiveLayout.fromCode(l.nativeCode))
        assertNull(ImmersiveLayout.fromCode(99))
    }

    @Test
    fun trackerSaysOnlyWhatChangesAndDropsStaleLookups() {
        val t = SourceShapeTracker()
        val start = t.reset(SourceShapeInputs.EMPTY.withName(SourceShape.fromNames("Trip_360.mp4")))
        assertEquals(StereoSourceFormat.AUTO, start.format)
        val first = t.video
        // A 16:9 frame changes nothing 自动 picks
        assertNull(t.update { it.withFrame(1920, 1080) })
        // A round frame does
        assertEquals(StereoSourceFormat.VR360, t.update { it.withFrame(3840, 1920) }?.format)
        assertNull(t.update { it })
        // A new video: what was looked up for the last is dropped
        t.reset(SourceShapeInputs.EMPTY)
        assertNull(t.update(first) { it.withHint(StereoHint.VR180) })
        assertEquals(StereoSourceFormat.AUTO, t.current().format)
        assertEquals(StereoSourceFormat.VR180, t.update(t.video) { it.withHint(StereoHint.VR180) }?.format)
    }
}
