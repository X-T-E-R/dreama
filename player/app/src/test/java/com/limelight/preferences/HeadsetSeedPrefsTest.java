package com.limelight.preferences;

import android.content.SharedPreferences;

import com.limelight.headset.HeadsetProfile;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * What a headset's profile writes on the first start, against what the XR2
 * Gen 1 seed wrote before there were profiles: the same keys, the same
 * values, the same marker and the same lines in the log, and nothing at all
 * on the standard profile.
 */
public class HeadsetSeedPrefsTest {

    private static final String DEVICE = "Pico A8110/PICOA8110";

    @Test
    public void aFreshPico4IsSeededOntoItsProfile() {
        FakePrefs prefs = new FakePrefs();
        List<String> log = PreferenceConfiguration.seedHeadsetProfile(prefs, HeadsetProfile.XR2_GEN1, DEVICE);
        assertEquals("low", prefs.values.get(PreferenceConfiguration.VR_ENV_RES_PREF_STRING));
        assertEquals("2560x1440", prefs.values.get(PreferenceConfiguration.RESOLUTION_PREF_STRING));
        assertEquals("72", prefs.values.get(PreferenceConfiguration.FPS_PREF_STRING));
        assertEquals(12, prefs.values.get(PreferenceConfiguration.VR_DEPTH_RATE_PREF_STRING));
        assertEquals(true, prefs.values.get(PreferenceConfiguration.GEN1_PROFILE_PREF_STRING));
        assertEquals(5, prefs.values.size());
        assertEquals(Arrays.asList(
                "perf profile: XR2 Gen 1 headset, environment res low",
                "perf profile: XR2 Gen 1 headset (Pico A8110/PICOA8110), "
                        + "applied 2560x1440 72 fps depth 12 maps/s"), log);
    }

    @Test
    public void aSecondStartChangesNothing() {
        FakePrefs prefs = new FakePrefs();
        PreferenceConfiguration.seedHeadsetProfile(prefs, HeadsetProfile.XR2_GEN1, DEVICE);
        Map<String, Object> before = new HashMap<>(prefs.values);
        List<String> log = PreferenceConfiguration.seedHeadsetProfile(prefs, HeadsetProfile.XR2_GEN1, DEVICE);
        assertEquals(before, prefs.values);
        assertTrue(log.isEmpty());
    }

    @Test
    public void choicesAlreadyMadeAreLeftAlone() {
        FakePrefs prefs = new FakePrefs();
        prefs.values.put(PreferenceConfiguration.RESOLUTION_PREF_STRING, "3840x2160");
        prefs.values.put(PreferenceConfiguration.FPS_PREF_STRING, "90");
        prefs.values.put(PreferenceConfiguration.VR_DEPTH_RATE_PREF_STRING, 30);
        prefs.values.put(PreferenceConfiguration.VR_ENV_RES_PREF_STRING, "standard");
        List<String> log = PreferenceConfiguration.seedHeadsetProfile(prefs, HeadsetProfile.XR2_GEN1, DEVICE);
        assertEquals("3840x2160", prefs.values.get(PreferenceConfiguration.RESOLUTION_PREF_STRING));
        assertEquals("90", prefs.values.get(PreferenceConfiguration.FPS_PREF_STRING));
        assertEquals(30, prefs.values.get(PreferenceConfiguration.VR_DEPTH_RATE_PREF_STRING));
        assertEquals("standard", prefs.values.get(PreferenceConfiguration.VR_ENV_RES_PREF_STRING));
        assertEquals(false, prefs.values.get(PreferenceConfiguration.GEN1_PROFILE_PREF_STRING));
        assertEquals(Collections.singletonList(
                "perf profile: XR2 Gen 1 headset (Pico A8110/PICOA8110), existing settings left alone"), log);
    }

    @Test
    public void theLegacyKeyCountsAsResolutionAndFpsChosen() {
        FakePrefs prefs = new FakePrefs();
        prefs.values.put("list_resolution_fps", "1920x1080@60");
        List<String> log = PreferenceConfiguration.seedHeadsetProfile(prefs, HeadsetProfile.XR2_GEN1, DEVICE);
        assertFalse(prefs.values.containsKey(PreferenceConfiguration.RESOLUTION_PREF_STRING));
        assertFalse(prefs.values.containsKey(PreferenceConfiguration.FPS_PREF_STRING));
        assertEquals(12, prefs.values.get(PreferenceConfiguration.VR_DEPTH_RATE_PREF_STRING));
        assertEquals(true, prefs.values.get(PreferenceConfiguration.GEN1_PROFILE_PREF_STRING));
        assertEquals("perf profile: XR2 Gen 1 headset (Pico A8110/PICOA8110), applied depth 12 maps/s",
                log.get(1));
    }

    @Test
    public void anInstallMarkedBeforeTheRoomTierStillGetsTheSmallRoom() {
        FakePrefs prefs = new FakePrefs();
        prefs.values.put(PreferenceConfiguration.GEN1_PROFILE_PREF_STRING, true);
        List<String> log = PreferenceConfiguration.seedHeadsetProfile(prefs, HeadsetProfile.XR2_GEN1, DEVICE);
        assertEquals("low", prefs.values.get(PreferenceConfiguration.VR_ENV_RES_PREF_STRING));
        assertEquals(2, prefs.values.size());
        assertEquals(Collections.singletonList("perf profile: XR2 Gen 1 headset, environment res low"), log);
    }

    @Test
    public void theStandardProfileSeedsNothing() {
        FakePrefs prefs = new FakePrefs();
        List<String> log = PreferenceConfiguration.seedHeadsetProfile(prefs, HeadsetProfile.STANDARD, "Oculus Quest 3/eureka");
        assertTrue(prefs.values.isEmpty());
        assertTrue(log.isEmpty());
    }

    // Just enough of SharedPreferences for the seed, applied as it is edited
    private static final class FakePrefs implements SharedPreferences, SharedPreferences.Editor {
        final Map<String, Object> values = new HashMap<>();

        @Override public Map<String, ?> getAll() { return values; }
        @Override public String getString(String key, String def) {
            return values.containsKey(key) ? (String)values.get(key) : def;
        }
        @Override public Set<String> getStringSet(String key, Set<String> def) { return def; }
        @Override public int getInt(String key, int def) {
            return values.containsKey(key) ? (Integer)values.get(key) : def;
        }
        @Override public long getLong(String key, long def) { return def; }
        @Override public float getFloat(String key, float def) { return def; }
        @Override public boolean getBoolean(String key, boolean def) {
            return values.containsKey(key) ? (Boolean)values.get(key) : def;
        }
        @Override public boolean contains(String key) { return values.containsKey(key); }
        @Override public Editor edit() { return this; }
        @Override public void registerOnSharedPreferenceChangeListener(
                OnSharedPreferenceChangeListener listener) { }
        @Override public void unregisterOnSharedPreferenceChangeListener(
                OnSharedPreferenceChangeListener listener) { }

        @Override public Editor putString(String key, String value) {
            values.put(key, value);
            return this;
        }
        @Override public Editor putStringSet(String key, Set<String> value) { return this; }
        @Override public Editor putInt(String key, int value) {
            values.put(key, value);
            return this;
        }
        @Override public Editor putLong(String key, long value) { return this; }
        @Override public Editor putFloat(String key, float value) { return this; }
        @Override public Editor putBoolean(String key, boolean value) {
            values.put(key, value);
            return this;
        }
        @Override public Editor remove(String key) {
            values.remove(key);
            return this;
        }
        @Override public Editor clear() {
            values.clear();
            return this;
        }
        @Override public boolean commit() { return true; }
        @Override public void apply() { }
    }
}
