package com.limelight.headset;

import com.limelight.FileLog;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Which headset this is, settled once from the Build identity and kept: the
 * platform, the model under it, and the profile the model runs. Everything
 * that used to ask whether this was a PICO or a Quest asks this instead, and
 * a new platform or model is a new entry here rather than another check.
 *
 * Detection reads Build only. The profile has to be known before the first
 * activity applies the xml defaults, which is long before there is an OpenXR
 * instance to name its runtime, so the runtime name is a cross check made
 * once a session has one (checkRuntime), not an input.
 */
public final class Headsets {

    // The named models of these are matched first, in this order, then their
    // claims. The vendor names below are joined in the same order.
    private static final HeadsetPlatform[] VENDORS = {
            QuestPlatform.INSTANCE, PicoPlatform.INSTANCE
    };
    private static final HeadsetPlatform GENERIC = GenericOpenXrPlatform.INSTANCE;
    private static final HeadsetPlatform[] ALL = {
            QuestPlatform.INSTANCE, PicoPlatform.INSTANCE, GENERIC
    };

    // Joined across every platform, whatever was detected: each is still
    // checked against the device where it is used. Not to be written to.

    /** Every platform's eye tracking permission names: Meta's, PICO's, then Android XR's. */
    public static final String[] EYE_TRACKING_PERMISSIONS = join(HeadsetPlatform::eyeTrackingPermissions);
    /** Every platform's eye tracking feature, in the same order. */
    public static final String[] EYE_TRACKING_FEATURES = join(HeadsetPlatform::eyeTrackingFeatures);
    /** The hand tracking permissions that are runtime ones anywhere, which is only Android XR's. */
    public static final String[] HAND_TRACKING_PERMISSIONS = join(HeadsetPlatform::handTrackingPermissions);
    /** System features whose presence alone says this is a headset. */
    public static final String[] HEADSET_FEATURES = join(HeadsetPlatform::headsetFeatures);
    /** Prefixes of the system features worth a word at the top of the log. */
    public static final String[] FEATURE_PREFIXES = join(HeadsetPlatform::featurePrefixes);
    /** Categories an intent that starts an immersive activity carries. */
    public static final String[] VR_LAUNCH_CATEGORIES = join(HeadsetPlatform::vrLaunchCategories);

    private static volatile HeadsetModel current;

    private Headsets() {
    }

    /** The model a Build identity is, a vendor's default one, or Generic OpenXR. */
    public static HeadsetModel detect(DeviceIdentity id) {
        for (HeadsetPlatform platform : VENDORS) {
            for (HeadsetModel model : platform.models()) {
                if (model.matches(id)) {
                    return model;
                }
            }
        }
        for (HeadsetPlatform platform : VENDORS) {
            if (platform.claims(id)) {
                return platform.defaultModel();
            }
        }
        return GENERIC.defaultModel();
    }

    /** This headset, detected on first use and the same for the rest of the process. */
    public static HeadsetModel current() {
        HeadsetModel model = current;
        if (model == null) {
            model = detect(DeviceIdentity.ofBuild());
            current = model;
        }
        return model;
    }

    /** This headset's profile. */
    public static HeadsetProfile profile() {
        return current().profile;
    }

    /**
     * Whether a Build manufacturer is a headset vendor's, for a firmware that
     * forgets to declare the head tracking feature. Manufacturer only, not
     * brand, as it has always been.
     */
    public static boolean isVendorManufacturer(String manufacturer) {
        if (manufacturer == null) {
            return false;
        }
        for (HeadsetPlatform platform : ALL) {
            for (String maker : platform.manufacturers()) {
                if (maker.equalsIgnoreCase(manufacturer)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Whether an input device's vendor id is a headset's own controllers rather than a pad. */
    public static boolean isOwnInputVendor(int vendorId) {
        for (HeadsetPlatform platform : ALL) {
            for (int id : platform.ownInputVendorIds()) {
                if (id == vendorId) {
                    return true;
                }
            }
        }
        return false;
    }

    /** The platform an OpenXR runtime name points at, or null for one that names none. */
    static HeadsetPlatform platformForRuntime(String runtime) {
        if (runtime == null) {
            return null;
        }
        String name = runtime.toLowerCase(Locale.ROOT);
        for (HeadsetPlatform platform : ALL) {
            for (String hint : platform.runtimeNameHints()) {
                if (name.contains(hint)) {
                    return platform;
                }
            }
        }
        return null;
    }

    /**
     * A line for the log where the runtime names another platform than the
     * one detected, which says the Build identity needs a model or a vendor
     * name added. Null where they agree or the runtime names none.
     */
    static String runtimeMismatch(HeadsetModel model, String runtime) {
        HeadsetPlatform named = platformForRuntime(runtime);
        if (named == null || named == model.platform) {
            return null;
        }
        return "headset: runtime " + runtime + " looks like " + named.name
                + ", but this device was detected as " + model.describe();
    }

    /** Logs a runtime that disagrees with detection, once a session has its name. */
    public static void checkRuntime(String runtime) {
        String line = runtimeMismatch(current(), runtime);
        if (line != null) {
            FileLog.event(line);
        }
    }

    // One of a platform's lists of names
    private interface Names {
        String[] of(HeadsetPlatform platform);
    }

    // Every platform's names in platform order, each once. Built once, at
    // class load, so nothing is joined on the way to a permission request.
    private static String[] join(Names names) {
        List<String> out = new ArrayList<>();
        for (HeadsetPlatform platform : ALL) {
            for (String name : names.of(platform)) {
                if (!out.contains(name)) {
                    out.add(name);
                }
            }
        }
        return out.toArray(new String[0]);
    }
}
