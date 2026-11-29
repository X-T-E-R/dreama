package com.limelight.headset;

import org.junit.Test;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * Which headset a Build identity is, the numbers each profile starts on, and
 * the vendor names joined across the platforms. The PICO 4 numbers are pinned
 * to what the code held before there were profiles, and detection is checked
 * against a copy of the check it replaced, so a PICO 4 starts exactly as it did.
 */
public class HeadsetsTest {

    private static DeviceIdentity id(String manufacturer, String brand, String model, String device) {
        return new DeviceIdentity(manufacturer, brand, model, device);
    }

    // What PreferenceConfiguration.isXr2Gen1Headset() was, word for word, with
    // Build handed in
    private static boolean legacyIsXr2Gen1(String manufacturer, String brand, String modelIn,
                                           String deviceIn) {
        String model = modelIn != null ? modelIn : "";
        if (model.equalsIgnoreCase("Quest 2") || model.equalsIgnoreCase("Quest Pro") ||
                "hollywood".equalsIgnoreCase(deviceIn) || "seacliff".equalsIgnoreCase(deviceIn)) {
            return true;
        }
        boolean isPico = "pico".equalsIgnoreCase(manufacturer) || "pico".equalsIgnoreCase(brand);
        String device = deviceIn != null ? deviceIn : "";
        return isPico && (model.regionMatches(true, 0, "A81", 0, 3)
                || device.regionMatches(true, 0, "PICOA81", 0, 7));
    }

    // What isHeadset() fell back on with no headset feature declared
    private static boolean legacyIsVendorManufacturer(String manufacturer) {
        String maker = manufacturer != null ? manufacturer : "";
        return maker.equalsIgnoreCase("pico") || maker.equalsIgnoreCase("oculus")
                || maker.equalsIgnoreCase("meta");
    }

    @Test
    public void aPico4IsThePico4OnTheXr2Gen1Profile() {
        HeadsetModel m = Headsets.detect(id("Pico", "Pico", "A8110", "PICOA8110"));
        assertSame(PicoPlatform.INSTANCE.pico4, m);
        assertSame(PicoPlatform.INSTANCE, m.platform);
        assertSame(HeadsetProfile.XR2_GEN1, m.profile);
        assertTrue(m.tested);
        assertEquals("PICO / PICO 4, profile xr2-gen1, tested", m.describe());
    }

    @Test
    public void aPico4IsKnownByItsModelOrItsBoardAndByMakerOrBrand() {
        // The model number alone, any case
        assertSame(PicoPlatform.INSTANCE.pico4, Headsets.detect(id("PICO", "", "a8150", "")));
        // The board alone, for a build whose model reads as something else
        assertSame(PicoPlatform.INSTANCE.pico4,
                Headsets.detect(id("pico", "pico", "PICO 4", "PicoA8110")));
        // Only the brand says PICO
        assertSame(PicoPlatform.INSTANCE.pico4, Headsets.detect(id("Qualcomm", "Pico", "A8110", "")));
        // An A81 number from anyone else is not a PICO 4
        assertSame(GenericOpenXrPlatform.INSTANCE.generic,
                Headsets.detect(id("Acme", "Acme", "A8110", "PICOA8110")));
    }

    @Test
    public void thePico4ProfileIsWhatTheCodeHeldBeforeProfiles() {
        HeadsetProfile p = PicoPlatform.INSTANCE.pico4.profile;
        // GEN1_RESOLUTION, GEN1_FPS, GEN1_DEPTH_RATE (XrShared.DEPTH_RATE_GEN1)
        assertEquals("2560x1440", p.defaultResolution);
        assertEquals("72", p.defaultFps);
        assertEquals(12, p.defaultDepthRate);
        // seedGen1PerfProfile ran on it, onto GEN1_ENV_RES
        assertTrue(p.seedsDefaults);
        assertEquals("low", p.seedEnvRes);
        // XrRenderer.roomAtlasFiles took the 2048 set
        assertEquals("_lo", p.roomAtlasSet);
        // The CPU depth routes, MiDaS not offered
        assertTrue(p.xr2Gen1Depth);
        assertEquals("xr2-gen1", p.id);
        assertEquals("XR2 Gen 1 headset", p.label);
    }

    @Test
    public void theStandardProfileIsWhatEveryOtherHeadsetHad() {
        HeadsetProfile p = HeadsetProfile.STANDARD;
        // DEFAULT_RESOLUTION, DEFAULT_FPS, DEFAULT_VR_DEPTH_RATE (XrShared.DEPTH_RATE_DEFAULT)
        assertEquals("2560x1440", p.defaultResolution);
        assertEquals("90", p.defaultFps);
        assertEquals(20, p.defaultDepthRate);
        assertFalse(p.seedsDefaults);
        assertNull(p.seedEnvRes);
        assertEquals("", p.roomAtlasSet);
        assertFalse(p.xr2Gen1Depth);
        assertEquals("standard", p.id);
    }

    @Test
    public void anUnknownPicoIsAPicoOnTheStandardProfile() {
        // A PICO 4 Ultra's model number, and a Neo 3's
        for (DeviceIdentity d : new DeviceIdentity[] {
                id("PICO", "PICO", "A9210", "PICOA9210"),
                id("Pico", "Pico", "Pico Neo 3", "PICONeo3"),
                id("", "pico", "", "")
        }) {
            HeadsetModel m = Headsets.detect(d);
            assertSame(d.toString(), PicoPlatform.INSTANCE.other, m);
            assertSame(PicoPlatform.INSTANCE, m.platform);
            assertSame(HeadsetProfile.STANDARD, m.profile);
            assertFalse(m.tested);
        }
        assertEquals("PICO / PICO (other), profile standard, untested",
                PicoPlatform.INSTANCE.other.describe());
    }

    @Test
    public void aQuest3IsAQuestOnTheStandardProfile() {
        HeadsetModel m = Headsets.detect(id("Oculus", "oculus", "Quest 3", "eureka"));
        assertSame(QuestPlatform.INSTANCE.other, m);
        assertSame(QuestPlatform.INSTANCE, m.platform);
        assertSame(HeadsetProfile.STANDARD, m.profile);
        assertFalse(m.tested);
        // And under Meta's newer manufacturer name
        assertSame(QuestPlatform.INSTANCE.other, Headsets.detect(id("Meta", "meta", "Quest 3S", "panther")));
    }

    @Test
    public void aQuest2OrProIsXr2Gen1ByNameOrBoardWhoeverMadeIt() {
        assertSame(QuestPlatform.INSTANCE.quest2, Headsets.detect(id("Oculus", "oculus", "Quest 2", "hollywood")));
        assertSame(QuestPlatform.INSTANCE.quest2, Headsets.detect(id("", "", "", "Hollywood")));
        assertSame(QuestPlatform.INSTANCE.questPro, Headsets.detect(id("Oculus", "oculus", "Quest Pro", "seacliff")));
        assertSame(QuestPlatform.INSTANCE.questPro, Headsets.detect(id("", "", "quest pro", "")));
        assertSame(HeadsetProfile.XR2_GEN1, QuestPlatform.INSTANCE.quest2.profile);
        assertSame(HeadsetProfile.XR2_GEN1, QuestPlatform.INSTANCE.questPro.profile);
        assertFalse(QuestPlatform.INSTANCE.quest2.tested);
        assertFalse(QuestPlatform.INSTANCE.questPro.tested);
    }

    @Test
    public void anUnknownDeviceIsGenericOpenXrOnTheStandardProfile() {
        for (DeviceIdentity d : new DeviceIdentity[] {
                id("samsung", "samsung", "SM-I610", "xrvst"),
                id("Google", "google", "Pixel 9", "tokay"),
                id(null, null, null, null)
        }) {
            HeadsetModel m = Headsets.detect(d);
            assertSame(d.toString(), GenericOpenXrPlatform.INSTANCE.generic, m);
            assertSame(GenericOpenXrPlatform.INSTANCE, m.platform);
            assertSame(HeadsetProfile.STANDARD, m.profile);
            assertFalse(m.tested);
        }
        assertEquals("Generic OpenXR / Generic OpenXR, profile standard, untested",
                GenericOpenXrPlatform.INSTANCE.generic.describe());
    }

    @Test
    public void detectionGivesXr2Gen1ExactlyWhereTheOldCheckDid() {
        String[] makers = { null, "", "Pico", "PICO", "pico", "Oculus", "oculus", "Meta", "samsung" };
        String[] models = { null, "", "A8110", "a81", "A8", "A9210", "Quest 2", "quest 2", "Quest Pro",
                "Quest 3", "Quest 2 ", "Pico 4" };
        String[] devices = { null, "", "PICOA8110", "picoa81", "PICOA9", "hollywood", "HOLLYWOOD",
                "seacliff", "eureka", "A8110" };
        int checked = 0;
        for (String manufacturer : makers) {
            for (String brand : makers) {
                for (String model : models) {
                    for (String device : devices) {
                        boolean gen1 = Headsets.detect(id(manufacturer, brand, model, device))
                                .profile == HeadsetProfile.XR2_GEN1;
                        assertEquals(manufacturer + "/" + brand + "/" + model + "/" + device,
                                legacyIsXr2Gen1(manufacturer, brand, model, device), gen1);
                        checked++;
                    }
                }
            }
        }
        assertEquals(makers.length * makers.length * models.length * devices.length, checked);
    }

    @Test
    public void aVendorManufacturerIsTheSameThreeAsBeforeAndNotTheBrand() {
        for (String maker : new String[] { null, "", "Pico", "PICO", "Oculus", "META", "meta",
                "samsung", "picovr", "Qualcomm" }) {
            assertEquals(String.valueOf(maker), legacyIsVendorManufacturer(maker),
                    Headsets.isVendorManufacturer(maker));
        }
    }

    @Test
    public void theVendorNamesAreJoinedInTheOrderTheyWereListed() {
        assertArrayEquals(new String[] {
                "com.oculus.permission.EYE_TRACKING",
                "com.picovr.permission.EYE_TRACKING",
                "android.permission.EYE_TRACKING_FINE"
        }, Headsets.EYE_TRACKING_PERMISSIONS);
        assertArrayEquals(new String[] {
                "oculus.software.eye_tracking", "pvr.software.eyetracking",
                "android.hardware.xr.input.eye_tracking"
        }, Headsets.EYE_TRACKING_FEATURES);
        assertArrayEquals(new String[] { "android.permission.HAND_TRACKING" },
                Headsets.HAND_TRACKING_PERMISSIONS);
        assertArrayEquals(new String[] {
                "android.hardware.vr.headtracking", "android.software.xr.api.openxr"
        }, Headsets.HEADSET_FEATURES);
        assertArrayEquals(new String[] { "com.oculus.intent.category.VR" },
                Headsets.VR_LAUNCH_CATEGORIES);
        // Matched by any, so only the set matters
        Set<String> prefixes = new HashSet<>(Arrays.asList(Headsets.FEATURE_PREFIXES));
        assertEquals(new HashSet<>(Arrays.asList(
                "android.hardware.vr.", "android.hardware.xr.", "android.software.xr.",
                "oculus.", "com.oculus.", "pvr.")), prefixes);
        assertEquals(6, Headsets.FEATURE_PREFIXES.length);
    }

    @Test
    public void onlyMetasVendorIdIsAHeadsetsOwnInput() {
        assertTrue(Headsets.isOwnInputVendor(0x2833));
        assertFalse(Headsets.isOwnInputVendor(0x045e));
        assertFalse(Headsets.isOwnInputVendor(0));
    }

    @Test
    public void aRuntimeNamingAnotherPlatformIsCalledOut() {
        HeadsetModel pico4 = PicoPlatform.INSTANCE.pico4;
        // The names the runtimes give
        assertNull(Headsets.runtimeMismatch(pico4, "Pico OpenXR Runtime 2.5"));
        assertNull(Headsets.runtimeMismatch(QuestPlatform.INSTANCE.other, "Oculus 1.2.3"));
        assertNull(Headsets.runtimeMismatch(QuestPlatform.INSTANCE.quest2, "Meta Horizon OS"));
        // One that names nothing says nothing
        assertNull(Headsets.runtimeMismatch(GenericOpenXrPlatform.INSTANCE.generic, "Android XR"));
        assertNull(Headsets.runtimeMismatch(pico4, null));
        assertNull(Headsets.runtimeMismatch(pico4, ""));
        // A Quest runtime on what was taken for a generic device, or a PICO one
        String line = Headsets.runtimeMismatch(GenericOpenXrPlatform.INSTANCE.generic, "Oculus 1.2.3");
        assertNotNull(line);
        assertEquals("headset: runtime Oculus 1.2.3 looks like Meta Quest, but this device was "
                + "detected as Generic OpenXR / Generic OpenXR, profile standard, untested", line);
        assertNotNull(Headsets.runtimeMismatch(pico4, "Oculus 1.2.3"));
        assertSame(PicoPlatform.INSTANCE, Headsets.platformForRuntime("PICO OpenXR"));
    }

    @Test
    public void everyModelBelongsToThePlatformThatListsIt() {
        for (HeadsetPlatform platform : new HeadsetPlatform[] {
                QuestPlatform.INSTANCE, PicoPlatform.INSTANCE, GenericOpenXrPlatform.INSTANCE }) {
            for (HeadsetModel m : platform.models()) {
                assertSame(m.id, platform, m.platform);
                assertNotNull(m.profile);
            }
            assertSame(platform, platform.defaultModel().platform);
            // A default model matches nothing by itself
            assertFalse(platform.defaultModel().matches(id("Pico", "Pico", "A8110", "PICOA8110")));
        }
        // Only the PICO 4 has been run here
        assertTrue(PicoPlatform.INSTANCE.pico4.tested);
        assertFalse(PicoPlatform.INSTANCE.other.tested);
    }
}
