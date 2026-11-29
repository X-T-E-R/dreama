package com.limelight.headset;

import com.limelight.binding.video.XrShared;

/**
 * The numbers a headset model starts on. Read straight off its fields, once a
 * session or once a screen, never looked up per frame. A model with numbers
 * measured on it gets a profile of its own; a model nobody here has measured
 * shares STANDARD rather than borrowing a guess.
 *
 * What is not here on purpose: refresh rates, layer counts, view sizes and
 * decoder quirks are all asked of the runtime or the decoder as the session
 * starts, so they follow the device without a model entry.
 */
public final class HeadsetProfile {

    /** Short name for the log and a report. */
    public final String id;
    /** What the perf profile log line calls a headset on it. */
    public final String label;
    /** The stream's resolution and fps with nothing stored, as the settings lists spell them. */
    public final String defaultResolution;
    public final String defaultFps;
    /**
     * 3D depth maps a second with nothing stored. The standard 20 is what a
     * cadence of 3 gave a 60 fps stream, the XR2 Gen 1 12 every sixth of 72.
     */
    public final int defaultDepthRate;
    /**
     * Whether the defaults above are written on a fresh install, ahead of the
     * xml defaults, which would otherwise land the standard ones first.
     */
    public final boolean seedsDefaults;
    /** The room size tier written while none is stored, or null to leave the standard one. */
    public final String seedEnvRes;
    /** Which set of room atlases loads: "" the 4096 one, "_lo" the 2048 one. */
    public final String roomAtlasSet;
    /**
     * Whether the depth model takes its XR2 Gen 1 routes, CPU for a stream and
     * fp16 CPU for local media, with MiDaS not offered at all. False is the
     * GPU route everywhere.
     */
    public final boolean xr2Gen1Depth;

    /**
     * What every headset ran before there were profiles, other than the XR2
     * Gen 1 ones: 1440p at 90 fps, 20 maps a second, the standard room. 1440p
     * everywhere: 4K looks better on a headset panel but costs decode latency
     * and host bitrate, and it is one list entry away for anyone who wants it.
     */
    public static final HeadsetProfile STANDARD = new HeadsetProfile(
            "standard", "standard headset",
            "2560x1440", "90", XrShared.DEPTH_RATE_DEFAULT,
            false, null, "", false);

    /**
     * The XR2 Gen 1 headsets (PICO 4, Quest 2, Quest Pro), which have a lot
     * less GPU headroom than the Gen 2 devices the stream was tuned on. The
     * PICO Neo 3 has the same chip: it is not among them only because it is
     * untested, so it runs on STANDARD until it has been tried. The depth
     * model is most of the cost of a 3D frame, so its rate is the big
     * lever, and 72 is what these panels run at natively. They have neither
     * the memory nor the fill rate for a full size room, so they start on the
     * smallest tier and the 2048 atlases.
     */
    public static final HeadsetProfile XR2_GEN1 = new HeadsetProfile(
            "xr2-gen1", "XR2 Gen 1 headset",
            "2560x1440", "72", XrShared.DEPTH_RATE_GEN1,
            true, "low", "_lo", true);

    HeadsetProfile(String id, String label, String defaultResolution, String defaultFps,
                   int defaultDepthRate, boolean seedsDefaults, String seedEnvRes,
                   String roomAtlasSet, boolean xr2Gen1Depth) {
        this.id = id;
        this.label = label;
        this.defaultResolution = defaultResolution;
        this.defaultFps = defaultFps;
        this.defaultDepthRate = defaultDepthRate;
        this.seedsDefaults = seedsDefaults;
        this.seedEnvRes = seedEnvRes;
        this.roomAtlasSet = roomAtlasSet;
        this.xr2Gen1Depth = xr2Gen1Depth;
    }

    @Override
    public String toString() {
        return id;
    }
}
