package com.limelight.headset;

/**
 * Meta Quest. Carried over from what the code already knew of it, none of it
 * run here: the Quest 2 and Quest Pro detection the XR2 Gen 1 tuning was
 * keyed on, Meta's permission and feature names, its launcher category, and
 * the vendor id its controllers show up under as input devices. Every other
 * Quest, the 3 and 3S among them, runs the standard profile until something is
 * measured on it.
 *
 * Its controllers bind through oculus/touch_controller, which the native side
 * always suggests, and the manifest carries its supportedDevices list and
 * Horizon OS sdk. Neither is decided here.
 */
public final class QuestPlatform extends HeadsetPlatform {

    public static final String EYE_TRACKING_PERMISSION = "com.oculus.permission.EYE_TRACKING";
    static final String EYE_TRACKING_FEATURE = "oculus.software.eye_tracking";
    /** The category Meta marks an immersive activity with, on its intent as in the manifest. */
    public static final String VR_INTENT_CATEGORY = "com.oculus.intent.category.VR";
    /** Meta's USB vendor id, which the Quest's own controllers report as input devices. */
    public static final int INPUT_VENDOR_ID = 0x2833;

    private static final String[] MANUFACTURERS = { "oculus", "meta" };
    private static final String[] EYE_PERMISSIONS = { EYE_TRACKING_PERMISSION };
    private static final String[] EYE_FEATURES = { EYE_TRACKING_FEATURE };
    private static final String[] FEATURE_PREFIXES = { "oculus.", "com.oculus." };
    private static final String[] LAUNCH_CATEGORIES = { VR_INTENT_CATEGORY };
    private static final int[] INPUT_VENDOR_IDS = { INPUT_VENDOR_ID };
    private static final String[] RUNTIME_HINTS = { "oculus", "meta" };

    // After the lists above, which a match reads
    public static final QuestPlatform INSTANCE = new QuestPlatform();

    /**
     * Meta puts the marketing name in the model, but the board name is the
     * more stable of the two, so both are checked, and neither needs the
     * manufacturer to say Meta.
     */
    public final HeadsetModel quest2;
    public final HeadsetModel questPro;
    /** Any other Quest. */
    public final HeadsetModel other;
    private final HeadsetModel[] models;

    private QuestPlatform() {
        super("quest", "Meta Quest");
        quest2 = new HeadsetModel(this, "quest2", "Quest 2", false, HeadsetProfile.XR2_GEN1,
                id -> id.modelIs("Quest 2") || id.deviceIs("hollywood"));
        questPro = new HeadsetModel(this, "questpro", "Quest Pro", false, HeadsetProfile.XR2_GEN1,
                id -> id.modelIs("Quest Pro") || id.deviceIs("seacliff"));
        other = new HeadsetModel(this, "quest", "Quest (other)", false, HeadsetProfile.STANDARD, null);
        models = new HeadsetModel[] { quest2, questPro };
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
    String[] vrLaunchCategories() {
        return LAUNCH_CATEGORIES;
    }

    @Override
    int[] ownInputVendorIds() {
        return INPUT_VENDOR_IDS;
    }

    public static final int QUEST3S_DEFAULT_AMBILIGHT_LEVEL = 30;
    public static final float QUEST3S_DEFAULT_SCREEN_FOV_DEG = 44.0f;
    public static final String QUEST3S_DEFAULT_SHARPENING = "quality";
    public static final String QUEST3S_DEFAULT_SUPERSAMPLING = "quality";
    public static final int QUEST3S_DEFAULT_REFRESH_HZ = 72;

    public static boolean isQuest3S(DeviceIdentity id) {
        if (id == null) {
            return false;
        }
        return id.deviceIs("panther") || id.productIs("panther")
                || id.modelIs("Quest 3S") || id.modelIs("Meta Quest 3S");
    }

    public static boolean isQuest3S() {
        return isQuest3S(DeviceIdentity.ofBuild());
    }

    public static boolean isQuest3(DeviceIdentity id) {
        if (id == null) {
            return false;
        }
        return id.deviceIs("eureka") || id.productIs("eureka")
                || id.modelIs("Quest 3") || id.modelIs("Meta Quest 3");
    }

    @Override
    String[] runtimeNameHints() {
        return RUNTIME_HINTS;
    }
}
