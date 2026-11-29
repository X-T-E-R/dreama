package com.limelight.headset;

/**
 * A headset vendor: how its devices name themselves, its models, and the
 * vendor specific names the app has to know, permissions, system features,
 * launcher categories and the like.
 *
 * Those names are declared here and joined across every platform (see
 * Headsets), never picked by detection: each is still checked against the
 * device at runtime (a permission the system defines as dangerous, a feature
 * it declares), so a device that is detected wrong still asks for and finds
 * what it actually has.
 */
public abstract class HeadsetPlatform {

    static final String[] NONE = {};
    static final int[] NO_IDS = {};
    static final HeadsetModel[] NO_MODELS = {};

    /** Short name for the log and a report. */
    public final String id;
    public final String name;

    protected HeadsetPlatform(String id, String name) {
        this.id = id;
        this.name = name;
    }

    /** The named models, matched in this order before any platform's claim is. */
    abstract HeadsetModel[] models();

    /** What a device this platform claims runs when none of its models match. */
    public abstract HeadsetModel defaultModel();

    /** The Build manufacturer names the vendor ships under. Brand is checked against them too. */
    String[] manufacturers() {
        return NONE;
    }

    /** Whether the Build identity names this vendor at all. */
    boolean claims(DeviceIdentity id) {
        for (String maker : manufacturers()) {
            if (id.manufacturerIs(maker) || id.brandIs(maker)) {
                return true;
            }
        }
        return false;
    }

    /** The eye tracking permission names the vendor's store defines. */
    String[] eyeTrackingPermissions() {
        return NONE;
    }

    /** The system features the vendor declares for eye tracking. */
    String[] eyeTrackingFeatures() {
        return NONE;
    }

    /** The hand tracking permission names, where the vendor makes it a runtime one. */
    String[] handTrackingPermissions() {
        return NONE;
    }

    /** System features whose presence alone says this is a headset. */
    String[] headsetFeatures() {
        return NONE;
    }

    /** Prefixes of the vendor's system features, for the top of the log. */
    String[] featurePrefixes() {
        return NONE;
    }

    /** Categories the vendor's launcher wants on an intent that starts an immersive activity. */
    String[] vrLaunchCategories() {
        return NONE;
    }

    /** Input device vendor ids of the headset's own controllers, which are not gamepads. */
    int[] ownInputVendorIds() {
        return NO_IDS;
    }

    /** Lower case words the vendor's OpenXR runtime name carries, to cross check detection. */
    String[] runtimeNameHints() {
        return NONE;
    }
}
