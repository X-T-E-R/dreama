package com.limelight.headset;

/**
 * Any OpenXR headset no other platform claims, and the home of the names
 * Android itself defines rather than a vendor: the head tracking and OpenXR
 * features, and Android XR's eye and hand permissions. It runs the standard
 * profile, the conservative one, and everything it does past that it asks
 * the runtime for.
 */
public final class GenericOpenXrPlatform extends HeadsetPlatform {

    // Android XR's name for gaze as an input, the one XR_EXT_eye_gaze_interaction wants
    public static final String EYE_TRACKING_PERMISSION = "android.permission.EYE_TRACKING_FINE";
    public static final String HAND_TRACKING_PERMISSION = "android.permission.HAND_TRACKING";
    static final String EYE_TRACKING_FEATURE = "android.hardware.xr.input.eye_tracking";

    private static final String[] EYE_PERMISSIONS = { EYE_TRACKING_PERMISSION };
    private static final String[] EYE_FEATURES = { EYE_TRACKING_FEATURE };
    private static final String[] HAND_PERMISSIONS = { HAND_TRACKING_PERMISSION };
    // Meta and PICO both declare the head tracking one, Android XR its OpenXR one
    private static final String[] HEADSET_FEATURES = {
            "android.hardware.vr.headtracking", "android.software.xr.api.openxr"
    };
    private static final String[] FEATURE_PREFIXES = {
            "android.hardware.vr.", "android.hardware.xr.", "android.software.xr."
    };

    // After the lists above
    public static final GenericOpenXrPlatform INSTANCE = new GenericOpenXrPlatform();

    public final HeadsetModel generic;

    private GenericOpenXrPlatform() {
        super("generic", "Generic OpenXR");
        generic = new HeadsetModel(this, "generic", "Generic OpenXR", false,
                HeadsetProfile.STANDARD, null);
    }

    @Override
    HeadsetModel[] models() {
        return NO_MODELS;
    }

    @Override
    public HeadsetModel defaultModel() {
        return generic;
    }

    @Override
    String[] eyeTrackingPermissions() {
        return EYE_PERMISSIONS;
    }

    @Override
    String[] eyeTrackingFeatures() {
        return EYE_FEATURES;
    }

    @Override
    String[] handTrackingPermissions() {
        return HAND_PERMISSIONS;
    }

    @Override
    String[] headsetFeatures() {
        return HEADSET_FEATURES;
    }

    @Override
    String[] featurePrefixes() {
        return FEATURE_PREFIXES;
    }
}
