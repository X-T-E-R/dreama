package com.limelight.binding.video;

import android.content.SharedPreferences;

import com.limelight.headset.DeviceIdentity;
import com.limelight.headset.HeadsetProfile;
import com.limelight.headset.Headsets;
import com.limelight.headset.QuestPlatform;
import com.limelight.preferences.PreferenceConfiguration;

import org.junit.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public class QuestPlatformTest {

    @Test
    public void quest3SDetectedByDeviceProductOrModel() {
        DeviceIdentity byDevice = new DeviceIdentity("Meta", "meta", "Quest 3S", "panther");
        DeviceIdentity byProduct = new DeviceIdentity("Meta", "meta", "Unknown", "unknown", "panther");
        DeviceIdentity byModel = new DeviceIdentity("Oculus", "oculus", "Meta Quest 3S", "other");
        DeviceIdentity quest3 = new DeviceIdentity("Oculus", "oculus", "Quest 3", "eureka");

        assertTrue(QuestPlatform.isQuest3S(byDevice));
        assertTrue(QuestPlatform.isQuest3S(byProduct));
        assertTrue(QuestPlatform.isQuest3S(byModel));
        assertFalse(QuestPlatform.isQuest3S(quest3));
        assertTrue(QuestPlatform.isQuest3(quest3));
        assertFalse(QuestPlatform.isQuest3(byDevice));

        // Existing Headsets.detect contract remains intact (Quest 3S -> QuestPlatform.other / STANDARD)
        assertSame(QuestPlatform.INSTANCE.other, Headsets.detect(byDevice));
        assertSame(HeadsetProfile.STANDARD, Headsets.detect(byDevice).profile);
    }

    @Test
    public void quest3SOpticalDefaultsSeedCleanlyWithoutOverwritingUserPrefs() {
        FakePrefs prefs = new FakePrefs();
        DeviceIdentity q3s = new DeviceIdentity("Meta", "meta", "Quest 3S", "panther");
        List<String> log = PreferenceConfiguration.seedQuest3SOpticalDefaults(prefs, q3s);
        assertEquals(1, log.size());
        assertEquals(30, prefs.values.get(PreferenceConfiguration.VR_AMBILIGHT_LEVEL_PREF_STRING));
        assertEquals("quality", prefs.values.get(PreferenceConfiguration.VR_SHARPENING_PREF_STRING));
        assertEquals("quality", prefs.values.get(PreferenceConfiguration.VR_SUPERSAMPLING_PREF_STRING));
        assertEquals(PreferenceConfiguration.VR_ENV_GRAND_CINEMA,
                prefs.values.get(PreferenceConfiguration.VR_ENVIRONMENT_ID_PREF_STRING));

        // Existing user choice is preserved
        FakePrefs customized = new FakePrefs();
        customized.values.put(PreferenceConfiguration.VR_AMBILIGHT_LEVEL_PREF_STRING, 75);
        customized.values.put(PreferenceConfiguration.VR_SHARPENING_PREF_STRING, "normal");
        customized.values.put(PreferenceConfiguration.VR_SUPERSAMPLING_PREF_STRING, "off");
        customized.values.put(PreferenceConfiguration.VR_ENVIRONMENT_ID_PREF_STRING,
                PreferenceConfiguration.VR_ENV_MOONLIT_LAKE);
        List<String> log2 = PreferenceConfiguration.seedQuest3SOpticalDefaults(customized, q3s);
        assertTrue(log2.isEmpty());
        assertEquals(75, customized.values.get(PreferenceConfiguration.VR_AMBILIGHT_LEVEL_PREF_STRING));
        assertEquals(PreferenceConfiguration.VR_ENV_MOONLIT_LAKE,
                customized.values.get(PreferenceConfiguration.VR_ENVIRONMENT_ID_PREF_STRING));

        // Non-Quest3S devices are untouched
        FakePrefs q3Prefs = new FakePrefs();
        DeviceIdentity q3 = new DeviceIdentity("Oculus", "oculus", "Quest 3", "eureka");
        assertTrue(PreferenceConfiguration.seedQuest3SOpticalDefaults(q3Prefs, q3).isEmpty());
        assertTrue(q3Prefs.values.isEmpty());
    }

    private static final class FakePrefs implements SharedPreferences, SharedPreferences.Editor {
        final Map<String, Object> values = new HashMap<>();

        @Override public Map<String, ?> getAll() { return values; }
        @Override public String getString(String key, String def) {
            return values.containsKey(key) ? (String) values.get(key) : def;
        }
        @Override public Set<String> getStringSet(String key, Set<String> def) { return def; }
        @Override public int getInt(String key, int def) {
            return values.containsKey(key) ? (Integer) values.get(key) : def;
        }
        @Override public long getLong(String key, long def) { return def; }
        @Override public float getFloat(String key, float def) { return def; }
        @Override public boolean getBoolean(String key, boolean def) {
            return values.containsKey(key) ? (Boolean) values.get(key) : def;
        }
        @Override public boolean contains(String key) { return values.containsKey(key); }
        @Override public Editor edit() { return this; }
        @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { }
        @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { }
        @Override public Editor putString(String key, String value) { values.put(key, value); return this; }
        @Override public Editor putStringSet(String key, Set<String> value) { return this; }
        @Override public Editor putInt(String key, int value) { values.put(key, value); return this; }
        @Override public Editor putLong(String key, long value) { return this; }
        @Override public Editor putFloat(String key, float value) { return this; }
        @Override public Editor putBoolean(String key, boolean value) { values.put(key, value); return this; }
        @Override public Editor remove(String key) { values.remove(key); return this; }
        @Override public Editor clear() { values.clear(); return this; }
        @Override public boolean commit() { return true; }
        @Override public void apply() { }
    }
}
