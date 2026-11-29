package com.limelight;

import android.app.Application;
import android.preference.PreferenceManager;

import com.limelight.binding.audio.AudioSelfTest;
import com.limelight.binding.video.DepthSelfTest;
import com.limelight.local.privacy.SourcePrivacy;
import com.limelight.local.wall.PluginHost;
import com.limelight.preferences.PreferenceConfiguration;

/**
 * Runs before anything else does, to start the file log and to settle the
 * headset performance profile. The log setting is read straight out of shared
 * preferences rather than through PreferenceConfiguration, since that pulls in
 * display and codec lookups this early in startup.
 */
public class MoonlightApplication extends Application {
    @Override
    public void onCreate() {
        super.onCreate();

        String setting = PreferenceManager.getDefaultSharedPreferences(this)
                .getString(PreferenceConfiguration.FILE_LOG_PREF_STRING,
                           PreferenceConfiguration.DEFAULT_FILE_LOG);
        FileLog.init(this, FileLog.levelFromName(setting));

        // Has to happen before any activity applies the xml defaults, and the
        // cadence move before the headset profile's seed, which writes a rate
        // to its key
        PreferenceConfiguration.migrateDepthRate(this);
        PreferenceConfiguration.seedHeadsetProfile(this);
        PreferenceConfiguration.migrateDepthSource(this);

        // Process-level plugin runtime holder (Room store, Keystore encryption, built-in plugins)
        PluginHost.initialize(this);

        // Source privacy (隐藏 / 需要密码): read before any activity asks, and locks on background
        SourcePrivacy.initialize(this);

        // Debug builds only, and nothing unless their properties are set
        DepthSelfTest.startIfAsked(this);
        AudioSelfTest.startIfAsked(this);
    }
}
