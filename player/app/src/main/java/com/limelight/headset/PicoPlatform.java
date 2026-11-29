package com.limelight.headset;

/**
 * PICO. The one platform the app has been built and checked on, with the
 * PICO 4 its tuned model.
 *
 * Its controllers come through XR_BD_controller_interaction, which the native
 * side enables and binds whenever the runtime offers it, and the launcher reads
 * pvr.app.type off each activity in the manifest. Neither is decided here.
 */
public final class PicoPlatform extends HeadsetPlatform {

    public static final String EYE_TRACKING_PERMISSION = "com.picovr.permission.EYE_TRACKING";
    static final String EYE_TRACKING_FEATURE = "pvr.software.eyetracking";

    private static final String[] MANUFACTURERS = { "pico" };
    private static final String[] EYE_PERMISSIONS = { EYE_TRACKING_PERMISSION };
    private static final String[] EYE_FEATURES = { EYE_TRACKING_FEATURE };
    private static final String[] FEATURE_PREFIXES = { "pvr." };
    private static final String[] RUNTIME_HINTS = { "pico" };

    // After the lists above, which a match reads
    public static final PicoPlatform INSTANCE = new PicoPlatform();

    /**
     * PICO ships a model number rather than a name. The 4 and the 4
     * Enterprise are A81xx, the later headsets are not, and the board name
     * carries the same number for a build whose model reads as something else.
     */
    public final HeadsetModel pico4;
    /** Any other PICO: the Neo 3, the 4 Ultra and whatever follows. Nothing here is measured on them. */
    public final HeadsetModel other;
    private final HeadsetModel[] models;

    private PicoPlatform() {
        super("pico", "PICO");
        pico4 = new HeadsetModel(this, "pico4", "PICO 4", true, HeadsetProfile.XR2_GEN1,
                id -> claims(id) && (id.modelStartsWith("A81") || id.deviceStartsWith("PICOA81")));
        other = new HeadsetModel(this, "pico", "PICO (other)", false, HeadsetProfile.STANDARD, null);
        models = new HeadsetModel[] { pico4 };
    }

    @Override
    HeadsetModel[] models() {
        return models;
    }

    @Override
    public HeadsetModel defaultModel() {
        return other;
    }

    @Override
    String[] manufacturers() {
        return MANUFACTURERS;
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
    String[] featurePrefixes() {
        return FEATURE_PREFIXES;
    }

    @Override
    String[] runtimeNameHints() {
        return RUNTIME_HINTS;
    }
}
