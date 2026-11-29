package com.limelight.headset;

/**
 * One headset under a platform: how to know it from its Build identity, and
 * the profile it runs. Each platform also has a default model, which matches
 * nothing by itself and is what a device the platform claims runs when none
 * of its named models fit.
 */
public final class HeadsetModel {

    /** Whether a Build identity is this model. */
    interface Match {
        boolean test(DeviceIdentity id);
    }

    public final HeadsetPlatform platform;
    /** Short name for the log and a report. */
    public final String id;
    public final String name;
    /** Whether this model has been run and checked here, on the headset itself. */
    public final boolean tested;
    public final HeadsetProfile profile;
    private final Match match;

    HeadsetModel(HeadsetPlatform platform, String id, String name, boolean tested,
                 HeadsetProfile profile, Match match) {
        this.platform = platform;
        this.id = id;
        this.name = name;
        this.tested = tested;
        this.profile = profile;
        this.match = match;
    }

    boolean matches(DeviceIdentity identity) {
        return match != null && match.test(identity);
    }

    /** The platform, the model and its profile in one line, for the log and a report. */
    public String describe() {
        return platform.name + " / " + name + ", profile " + profile.id
                + (tested ? ", tested" : ", untested");
    }

    @Override
    public String toString() {
        return describe();
    }
}
