package com.limelight.local;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.view.WindowManager;
import android.widget.Toast;

import androidx.annotation.OptIn;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.common.Timeline;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.Tracks;
import androidx.media3.common.VideoSize;
import androidx.media3.common.text.CueGroup;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;

import com.limelight.LimeLog;
import com.limelight.R;
import com.limelight.binding.video.DepthPlaybackSignals;
import com.limelight.binding.video.ScreenReadout;
import com.limelight.binding.video.XrLeakDiagnostics;
import com.limelight.binding.video.XrRenderer;
import com.limelight.binding.video.XrShared;
import com.limelight.binding.video.XrStartFailure;
import com.limelight.local.audio.BluetoothLatencyStore;
import com.limelight.local.danmaku.DanmakuPreviewStrings;
import com.limelight.local.danmaku.DanmakuSessionManager;
import com.limelight.local.danmaku.DanmakuXmlParser;
import com.limelight.local.danmaku.LocalDanmakuPlaybackBridge;
import com.limelight.local.dlna.CastReceiver;
import com.limelight.local.dlna.PlayerLink;
import com.limelight.local.dlna.PlayerState;
import com.limelight.local.library.LibraryScanner;
import com.limelight.local.media.QualityOption;
import com.limelight.local.media.SourceKind;
import com.limelight.local.media.SourceUnsupportedException;
import com.limelight.local.media.StereoHint;
import com.limelight.local.media.WatchHistory;
import com.limelight.local.playback.EpisodeQueueController;
import com.limelight.local.playback.HdrFormatDetector;
import com.limelight.local.playback.IntroSkipEvent;
import com.limelight.local.playback.PlaybackQueueItem;
import com.limelight.local.playback.PlaybackSpeedController;
import com.limelight.local.playback.SessionKeepAliveController;
import com.limelight.local.playback.VrLaunchHelper;
import com.limelight.local.remote.ActiveOffloadSession;
import com.limelight.local.remote.OffloadParamConflater;
import com.limelight.local.remote.OffloadParamSnapshot;
import com.limelight.local.remote.OffloadSessionTracker;
import com.limelight.local.remote.OffloadStartResult;
import com.limelight.local.remote.RemoteSettingsSyncPayload;
import com.limelight.local.remote.RemoteStereoClient;
import com.limelight.local.plugin.PluginHostGuards;
import com.limelight.local.privacy.PrivacyLaunchGate;
import com.limelight.local.remote.PhonePushPayload;
import com.limelight.local.remote.PhoneRemoteBridge;
import com.limelight.local.remote.PhoneRemoteCommand;
import com.limelight.local.remote.PhoneRemoteHandler;
import com.limelight.local.remote.RemoteActionResult;
import com.limelight.local.remote.RemoteEpisodeOption;
import com.limelight.local.remote.RemoteOffloadReconnectPolicy;
import com.limelight.local.remote.RemotePlaybackState;
import com.limelight.local.remote.RemoteQualityOption;
import com.limelight.local.remote.RemoteTrackOption;
import com.limelight.local.smb.SmbClientPool;
import com.limelight.local.smb.SmbDataSource;
import com.limelight.local.smb.SmbFs;
import com.limelight.local.smb.SmbMediaDataSource;
import com.limelight.local.smb.SmbRoutingDataSource;
import com.limelight.local.smb.SmbSidecars;
import com.limelight.local.smb.SmbStore;
import com.limelight.local.stream.DepthStrength;
import com.limelight.local.stream.PrefsStore;
import com.limelight.local.subtitle.CancelableSidecarSubtitleStreamOpener;
import com.limelight.local.subtitle.ExternalSubtitleDescriptor;
import com.limelight.local.subtitle.LocalSubtitlePlaybackBridge;
import com.limelight.local.subtitle.SubtitleDefaultLang;
import com.limelight.local.subtitle.SubtitleSessionManager;
import com.limelight.local.subtitle.XunleiCidSubtitleFetcher;
import com.limelight.preferences.PreferenceConfiguration;

import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocketFactory;

/**
 * Plays a video on MoonlightXR's virtual screen. The renderer hands out the
 * Surface its SurfaceTexture is fed from; here ExoPlayer decodes into it
 * instead of the stream decoder, and everything after that — the depth model,
 * the warp per eye, the screen, the pointer — is the renderer's own.
 *
 * The video is a local file, one on the WebDAV share, or what a phone casts
 * over DLNA (MP4, FLV, HLS, DASH). A cast is driven from the phone as well,
 * through PlayerLink, and a new cast while this is up replaces what plays.
 *
 * Controls: trigger on the screen plays and pauses, the thumbstick seeks ten
 * seconds a click, and the bar's exit button leaves.
 */
@OptIn(markerClass = UnstableApi.class)
public class LocalPlayerXR extends Activity
        implements XrRenderer.InputListener, XrRenderer.SessionListener, PlayerLink.CastPlayer {
    /** Library-scan pause token; a plain object so no static set ever holds this Activity. */
    private final Object libraryPlaybackToken = new Object();

    private static final int SEEK_STEP_MS = 10_000;
    // An Authorization header for an http source (the WebDAV share)
    public static final String EXTRA_AUTH = "auth";
    public static final String EXTRA_HEADERS = "headers_bundle";
    public static final String EXTRA_TITLE = "title";
    // Episode queue & chapter/intro markers for seamless binge-play
    public static final String EXTRA_QUEUE_URIS = "queue_uris";
    public static final String EXTRA_QUEUE_TITLES = "queue_titles";
    public static final String EXTRA_QUEUE_IDS = "queue_ids";
    public static final String EXTRA_QUEUE_INDEX = "queue_index";
    public static final String EXTRA_INTRO_START_MS = "intro_start_ms";
    public static final String EXTRA_INTRO_END_MS = "intro_end_ms";
    public static final String EXTRA_OUTRO_START_MS = "outro_start_ms";
    public static final String EXTRA_SLEEP_GRACE_MS = "sleep_grace_ms";
    // Where to start, and what the wall files the watch progress under
    public static final String EXTRA_START_MS = "start_ms";
    public static final String EXTRA_SOURCE_ID = "source_id";
    public static final String EXTRA_ITEM_ID = "item_id";
    public static final String EXTRA_PARENT_ID = "parent_id";
    // What the library or plugin knows of the picture's shape: a StereoHint's name (VR180, SBS ...)
    public static final String EXTRA_STEREO_HINT = "stereo_hint";
    // Plugin playback: opaque instance ID + optional known duration (never raw URL or headers)
    public static final String EXTRA_PLUGIN_INSTANCE_ID = "plugin_instance_id";
    public static final String EXTRA_DURATION_MS = "duration_ms";
    // A DLNA cast: which one, so the phone's commands reach only the player
    // showing it, and the stream type where the url does not say
    public static final String EXTRA_CAST_ID = "cast_id";
    public static final String EXTRA_MIME = "mime";
    // Started again by itself for a picture of another shape, so it does not do so twice
    public static final String EXTRA_RELAUNCHED = "relaunched";

    // How long a cast's own stream gets to say how big its picture is
    private static final long PROBE_WAIT_MS = 8000;
    // The session's screen keeps its shape; a picture further off than this starts it again
    private static final float SHAPE_SLACK = 0.03f;
    // A flat picture this many times the session's pixels starts it again
    private static final float SIZE_GROWTH_SLACK = 1.5f;
    // How long a local file's tracks get to say what the container knows of its shape
    private static final long SHAPE_WAIT_MS = 1500;

    private Map<String, String> headers = Collections.emptyMap();

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Object life = new Object();
    private volatile XrRenderer renderer;
    // Under life
    private boolean destroyed;

    // Main thread
    private ExoPlayer player;
    private AlignedDepthRenderersFactory alignRenderersFactory;
    private boolean depthAlignEligibleUi;
    private DefaultTrackSelector trackSelector;
    private WebDav.OriginScopedHttpDataSourceFactory http;
    private SourceKind sourceKind = SourceKind.LOCAL;
    private PluginPlayerSession pluginSession;
    private final EpisodeQueueController episodeQueue = new EpisodeQueueController();
    private final PlaybackSpeedController speedController = new PlaybackSpeedController();
    private final SessionKeepAliveController keepAliveController = new SessionKeepAliveController();
    private BluetoothLatencyStore bluetoothLatencyStore;
    private Closeable bluetoothMonitorHandle;
    private float savedVolumeBeforeSleep = 1.0f;
    private float passthroughDimAlphaUi = 0.0f;
    private int activeSeatPresetUi = XrRenderer.SEAT_PRESET_CENTER;
    private int lastHdrTransferMode = -1;
    private boolean introOfferToastShown;
    private final Runnable sleepGraceExpireTask = () -> {
        if (keepAliveController.isSleepGraceExpired() && !isDestroyedOrFinishing()) {
            LimeLog.info("depth3d: sleep grace expired; closing LocalPlayerXR cleanly");
            finish();
        }
    };

    // G2 VR Quick Palette state, renderer & stores (confined exclusively to paletteThread;
    // render thread communicates via lock-free zero-allocation paletteMailbox)
    private HandlerThread paletteThread;
    private Handler paletteHandler;
    private volatile boolean paletteWorkerClosed;
    private final PaletteInputMailbox paletteMailbox = new PaletteInputMailbox();
    private final PaletteDrainedInput paletteDrained = new PaletteDrainedInput();
    private final PaletteSaveDebouncer paletteSaveDebouncer = new PaletteSaveDebouncer();
    private final PalettePendingSaveBuffer palettePendingSaves = new PalettePendingSaveBuffer();
    private final Runnable paletteDrainTask = this::drainPaletteOnWorker;
    private final Runnable paletteFlushSaveTask = this::flushPaletteSavesOnWorker;
    private volatile boolean paletteOnRightHandUi;
    private volatile boolean handTrackingModeUi;
    private PaletteController palette;
    private PaletteRenderer paletteRenderer;
    private PrefsStore globalPaletteStore;
    private PrefsStore videoPaletteStore;
    private TrackLabelStrings trackLabelStrings;
    private String currentVideoKey = "anonymous";
    private boolean savedSubOverrideApplied;
    private boolean savedAudOverrideApplied;
    private boolean screenGestureHintQueued;
    private volatile String activeDepthModel;
    // Hardware-agnostic Remote GPU stereo offload session state
    private volatile String activeDirectStreamUrl;
    private volatile Map<String, String> activeDirectStreamHeaders = Collections.emptyMap();
    private volatile long cachedPositionMs;
    private volatile long cachedDurationMs;
    private volatile boolean cachedPlaying;
    private volatile String activeOffloadSessionId;
    private volatile String activeOffloadMediaId;
    private long monotonicOffloadMaxRawMs = 0L;
    private volatile long pendingSeekLatchTargetMs = -1L;
    private volatile long pendingSeekLatchUntilMonoMs = 0L;
    private static final long LOCAL_SEEK_SETTLE_LATCH_MS = 550L;
    private volatile long activeOffloadServerGeneration = 0L;
    private volatile String activeOffloadHost = PreferenceConfiguration.DEFAULT_VR_OFFLOAD_HOST;
    private volatile String activeOffloadToken = PreferenceConfiguration.DEFAULT_VR_OFFLOAD_TOKEN;
    private volatile String activeRenderEngine = PreferenceConfiguration.VR_RENDER_ENGINE_LOCAL;
    private volatile String activeOffloadCodec = RemoteStereoClient.DEFAULT_CODEC;
    private volatile int activeOffloadAudioTrackIndex = 0;
    private volatile boolean offloadHevcFallbackUsed = false;
    private volatile long offloadBaseStartMs = 0L;
    private volatile long offloadSourceDurationMs = 0L;
    private volatile boolean offloadSeekInFlight = false;
    private final OffloadStereoTransitionState offloadStereoState = new OffloadStereoTransitionState();
    private final AtomicLong offloadReqGen = new AtomicLong(0L);
    private final OffloadSessionTracker offloadSessionTracker = new OffloadSessionTracker();
    private final OffloadParamConflater offloadParamConflater = new OffloadParamConflater();
    private final ExecutorService offloadControlExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "dreama-remote-stereo-ctrl");
        t.setDaemon(true);
        return t;
    });
    private final MidPlaybackRecoveryCoordinator recoveryCoordinator = new MidPlaybackRecoveryCoordinator();
    private Runnable pendingRecoveryRunnable;
    private Runnable pendingOffloadWatchdog;
    private static final long BUFFERING_NOTICE_DELAY_MS = 900L;
    private boolean loadingNoticeActive;
    private final Runnable showBufferingNoticeTask = this::onBufferingNoticeDelayExpired;
    private volatile boolean initialStereoLiveForSession = true;
    private volatile boolean initialVideoHasExplicitStereoOn;
    private volatile StereoSourceFormat savedVideoSourceOverride;
    private volatile StereoSourceFormat activeSourceFormatUi = StereoSourceFormat.AUTO;
    // What is known of the picture's shape, for 自动 to pick flat, 左右 / 上下 or round (ImmersiveFormat.kt)
    private final SourceShapeTracker sourceShape = new SourceShapeTracker();
    private volatile ImmersiveLayout savedVideoImmersiveLayout;
    private volatile String shapeFileName;
    private volatile String shapeTitle;
    private volatile boolean immersiveNoticePending;
    private volatile boolean playbackPrivacyBlocked;
    private Closeable privacyWatchHandle;
    private volatile boolean depthModelUnavailableUi;
    private volatile boolean danmakuGlUnavailableUi;
    private volatile boolean subtitleGlUnavailableUi;
    private volatile boolean localSidecarPermissionNeededUi;
    private volatile boolean canOpenAllFilesSettingsUi;
    private boolean awaitingAllFilesSettingsReturn;
    private volatile boolean paletteOpenUi;
    private volatile boolean danmakuSupportedUi;
    private volatile boolean danmakuOnUi = true;
    private volatile boolean danmakuMergeDuplicatesUi = true;
    private DanmakuSessionManager danmakuManager;
    private LocalDanmakuPlaybackBridge danmakuBridge;
    private SubtitleSessionManager subtitleManager;
    private LocalSubtitlePlaybackBridge subtitleBridge;
    private List<ExternalSubtitleDescriptor> latestExternalSubtitles = Collections.emptyList();
    private String activeSubtitleTrackIdOnWorker;
    private boolean activeSubtitleIsExternalOnWorker;
    private boolean activeSubtitleIsUnsupportedOnWorker;
    private final TransportScrubCoordinator scrubCoordinator = new TransportScrubCoordinator();
    private final TransportScrubCoordinator.Listener scrubListener =
            new TransportScrubCoordinator.Listener() {
                @Override
                public void onScrubStart() {
                    if (danmakuBridge != null) {
                        danmakuBridge.onScrubStart();
                    }
                    if (subtitleBridge != null) {
                        subtitleBridge.onScrubStart();
                    }
                }

                @Override
                public void onScrubCommitSeek(long targetMs) {
                    seekPlaybackTo(targetMs, true);
                }

                @Override
                public void onScrubEnd(Long commitTargetMs) {
                    if (commitTargetMs == null) {
                        if (danmakuBridge != null) {
                            danmakuBridge.onScrubEnd(null);
                        }
                        if (subtitleBridge != null) {
                            subtitleBridge.onScrubEnd(null);
                        }
                    }
                }
            };
    // ---- transport dock on the palette's top edge (flat & immersive local playback) ----
    private TransportDock dock;
    private boolean dockPrimed;
    private boolean dockForce;
    private long dockDrawKey;
    private boolean dockLastOpen;
    private boolean dockErrorSummoned;
    private boolean dockLastPlayWhenReady;
    private volatile long dockHover = TransportDock.NO_POINT;
    private float rtDockHoverX = Float.NaN;
    private float rtDockHoverY = Float.NaN;
    private boolean rtDockScrub;
    private float rtDockLastX = Float.NaN;
    private final AtomicBoolean dockRedrawPending = new AtomicBoolean();
    private final Runnable dockRedrawTask = () -> {
        dockRedrawPending.set(false);
        drawDock();
    };
    private int lastPaletteRowMask = -1;
    private int lastPaletteTabOnWorker = -1;
    private Tracks latestTracks = Tracks.EMPTY;
    private long fallbackDurationMs;
    private PluginRefreshCoordinator refreshCoordinator;
    private PluginQualitySwitcher<PreparedQualitySwitch> qualitySwitcher;
    // The error strip's primary pill opens the 清晰度 row instead of retrying the same quality
    private boolean errorSwitchQuality;
    // The next READY lands a quality swap (or its rollback), not a new item
    private boolean qualitySwapPending;
    private boolean held;
    private long castId;
    private long startMs;
    private long lastKnownPositionMs;
    // The current item has been ready once; the session's surface is on the player
    private boolean ready;
    // A headset audio decoder that fails hands its track to FFmpeg, quietly
    private final com.limelight.local.audio.PlatformAudioRetry audioRetry =
            new com.limelight.local.audio.PlatformAudioRetry(androidx.media3.decoder.ffmpeg.FfmpegLibrary::supportsFormat);
    private boolean surfaceSet;
    private boolean wantPlay = true;
    /** A plugin load is running: the player holds only the stopped stream of what it replaces. */
    private boolean pluginLoadPending;
    private boolean errored;
    // The item the 「音频无法解码」 notice was shown for, so it shows once
    private MediaItem undecodableAudioNoticed;
    private String errorReason;
    private boolean errorCanRetry = true;
    private boolean checkShape;
    private int sessionW, sessionH;
    private volatile ScreenAspectMode activeAspectModeUi = ScreenAspectMode.AUTO;
    private volatile boolean singleLoopUi = false;
    private Intent relaunch;
    private String pendingNotice, pendingMore;

    // What a cast's stream says its picture is, for the session's size
    private final CountDownLatch probed = new CountDownLatch(1);
    // The current file's tracks are in, so how its picture goes up is known
    private volatile boolean pictureShapeKnown;
    private volatile int probeW, probeH;
    private volatile float probeFps;

    // The transport strip and where the pointer is on the picture. The
    // pointer fields are written on the frame loop thread.
    private TransportBar bar;
    private volatile float pointerU = -1f, pointerV = -1f;
    private volatile boolean pointerOnScreen;
    private volatile boolean activePalettePinnedUi;
    private volatile boolean lastImmersiveDockUi;
    private final TransportVisibilityController hudVisibility = new TransportVisibilityController();
    private volatile boolean screenAdjusting;
    private volatile boolean dmZoneDragging;
    private volatile float latestContentPhiUi;
    private final com.limelight.local.danmaku.DanmakuLiveScreenGeometry liveScreenGeometry =
            new com.limelight.local.danmaku.DanmakuLiveScreenGeometry();
    // Worker-thread-only scratch buffers for zero-alloc native layout reads
    private final float[] paletteNativeLayoutScratch =
            new float[com.limelight.local.danmaku.NativeDanmakuResolvedLayout.NATIVE_FLOAT_COUNT];
    private final float[] paletteLastNativeLayoutRaw =
            new float[com.limelight.local.danmaku.NativeDanmakuResolvedLayout.NATIVE_FLOAT_COUNT];
    private boolean paletteHasLastNativeLayout;
    private com.limelight.local.danmaku.NativeDanmakuResolvedLayout paletteCachedNativeLayout;
    private boolean lastDmZoneHoverOnWorker;
    private boolean migrationToastChecked;
    private static final long BAR_TICK_MS = 200;
    private final Runnable barTick = this::tickBar;
    private final Runnable hudExpiryTask = this::onHudExpiryTimeout;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        XrLeakDiagnostics.onLocalPlayerCreated();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        // An intent from outside the app that plays a locked source goes to the wall's PIN first
        if (PrivacyLaunchGate.interceptIfLocked(this, getIntent())) {
            finish();
            return;
        }
        privacyWatchHandle = PrivacyLaunchGate.watchStateOnMain(this::onPrivacyStateChangedOnMain);

        final PluginLaunchArgs pluginArgs;
        try {
            pluginArgs = resolvePluginIntentOrThrow(getIntent());
        } catch (UnsupportedOperationException e) {
            LimeLog.warning("depth3d: rejected cast attachment on plugin playback intent");
            Toast.makeText(this, getString(com.limelight.R.string.plugin_cast_unsupported), Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        final Uri uri = getIntent().getData();
        sourceKind = pluginArgs != null
                ? SourceKind.PLUGIN
                : (isHttp(uri) ? SourceKind.WEBDAV : (SmbDataSource.Companion.isSmb(uri) ? SourceKind.SMB : SourceKind.LOCAL));
        final boolean pluginMode = PluginHostGuards.isPluginSource(sourceKind);

        if (!pluginMode && uri == null) {
            finish();
            return;
        }
        final Context appContext = getApplicationContext();
        // The cast receiver stays up while a film plays, for a phone to cast to
        CastReceiver.hold(appContext);
        held = true;
        LibraryScanner.acquirePlaybackHold(libraryPlaybackToken);

        globalPaletteStore = PaletteStore.defaultGlobalStore(appContext);
        videoPaletteStore = PaletteStore.defaultVideoStore(appContext);
        trackLabelStrings = buildTrackLabelStrings();
        paletteThread = new HandlerThread("depth3d-palette");
        paletteThread.start();
        paletteHandler = new Handler(paletteThread.getLooper());
        danmakuManager = new DanmakuSessionManager(
                appContext,
                buildDanmakuPreviewStrings(),
                this::openNonPluginSidecarXml,
                supported -> {
                    danmakuSupportedUi = supported;
                    postToPaletteWorker(() -> {
                        if (palette != null) {
                            palette.setDanmakuSupported(supported);
                            syncDanmakuPreviewOnWorker();
                            XrRenderer xr = renderer;
                            if (xr != null) {
                                redrawPaletteOnWorker(xr);
                            }
                        }
                    });
                    main.post(this::tickBar);
                    return kotlin.Unit.INSTANCE;
                },
                failed -> {
                    postToPaletteWorker(() -> {
                        if (palette != null) {
                            palette.setDanmakuLoadFailed(failed);
                            syncDanmakuPreviewOnWorker();
                            XrRenderer xr = renderer;
                            if (xr != null) {
                                redrawPaletteOnWorker(xr);
                            }
                        }
                    });
                    return kotlin.Unit.INSTANCE;
                },
                empty -> {
                    postToPaletteWorker(() -> {
                        if (palette != null) {
                            palette.setDanmakuWindowEmpty(empty);
                            XrRenderer xr = renderer;
                            if (xr != null) {
                                redrawPaletteOnWorker(xr);
                            }
                        }
                    });
                    return kotlin.Unit.INSTANCE;
                });
        danmakuBridge = new LocalDanmakuPlaybackBridge(danmakuManager);
        subtitleManager = new SubtitleSessionManager(
                (CancelableSidecarSubtitleStreamOpener) this::openNonPluginSidecarSubtitle,
                descriptors -> {
                    main.post(() -> {
                        latestExternalSubtitles = descriptors;
                        updatePaletteTracksFromExo(latestTracks);
                    });
                    return kotlin.Unit.INSTANCE;
                },
                (trackId, failed) -> {
                    postToPaletteWorker(() -> {
                        if (palette != null) {
                            PaletteSubtitleTrack sel = palette.getSelectedSubtitleTrack();
                            boolean matches = !failed || (sel != null && sel.getId().equals(trackId));
                            if (matches) {
                                palette.setSubtitleLoadFailed(failed);
                                XrRenderer xr = renderer;
                                if (xr != null) {
                                    redrawPaletteOnWorker(xr);
                                }
                            }
                        }
                    });
                    return kotlin.Unit.INSTANCE;
                },
                videoUri -> SmbDataSource.Companion.isSmb(videoUri)
                        ? SmbSidecars.discoverSubtitles(SmbStore.Companion.of(appContext), videoUri.toString())
                        : LocalSidecarResolver.discoverSiblingSubtitles(appContext, videoUri),
                kotlinx.coroutines.Dispatchers.getIO(),
                SubtitleSessionManager.DEFAULT_PROBE_CONNECT_DEADLINE_MS,
                SubtitleSessionManager.DEFAULT_BODY_READ_DEADLINE_MS,
                new XunleiCidSubtitleFetcher());
        subtitleBridge = new LocalSubtitlePlaybackBridge(subtitleManager);
        refreshCoordinator = createPluginRefreshCoordinator();
        qualitySwitcher = createQualitySwitcher();
        if (globalPaletteStore != null
                && !globalPaletteStore.contains(PreferenceConfiguration.VR_ENVIRONMENT_ID_PREF_STRING)
                && !globalPaletteStore.contains(PreferenceConfiguration.VR_ENVIRONMENT_PREF_STRING)
                && !globalPaletteStore.contains(PreferenceConfiguration.VR_PASSTHROUGH_PREF_STRING)) {
            globalPaletteStore.putInt(
                    PreferenceConfiguration.VR_ENVIRONMENT_ID_PREF_STRING,
                    PreferenceConfiguration.VR_ENV_GRAND_CINEMA);
            globalPaletteStore.putInt(
                    PaletteStore.KEY_LAST_ROOM_ENV_ID,
                    PreferenceConfiguration.VR_ENV_GRAND_CINEMA);
            globalPaletteStore.putBoolean(
                    PreferenceConfiguration.VR_PASSTHROUGH_PREF_STRING,
                    false);
        }
        initPaletteForIntent(getIntent(), false);

        SubtitleDefaultLang prefSubLang = PaletteStore.readGlobal(
                globalPaletteStore, com.limelight.headset.Headsets.profile()).getSubtitleDefaultLang();
        trackSelector = createTrackSelector(appContext, prefSubLang);

        long requestedSleepGrace = getIntent().getLongExtra(
                EXTRA_SLEEP_GRACE_MS, SessionKeepAliveController.DEFAULT_SLEEP_GRACE_MS);
        keepAliveController.setGraceDurationMs(requestedSleepGrace);

        boolean alignEligibleAtLaunch = AlignedDepthRenderersFactory.isEligibleAtLaunch(
                uri != null ? uri.getScheme() : null,
                PreferenceConfiguration.readPreferences(appContext).vrDepthAligned,
                XrRenderer.readDebugDepthAlignedOverride());
        depthAlignEligibleUi = alignEligibleAtLaunch;
        // Always use AlignedDepthRenderersFactory so Quest 3S Bluetooth A2DP/LE Audio lip-sync
        // offset applies in both 2D and 3D modes while depth-ring lead stays gated by depthAlignEligibleUi.
        alignRenderersFactory = new AlignedDepthRenderersFactory(appContext);
        alignRenderersFactory.setDepthAlignEnabled(alignEligibleAtLaunch);

        bluetoothLatencyStore = BluetoothLatencyStore.create(appContext);
        applyBluetoothAudioLagMs(bluetoothLatencyStore.getCurrent().getLagMs());
        bluetoothLatencyStore.addListener(active -> {
            applyBluetoothAudioLagMs(active.getLagMs());
            return kotlin.Unit.INSTANCE;
        });
        bluetoothMonitorHandle = bluetoothLatencyStore.attachAndroidMonitor(appContext);

        // Either way audio the headset cannot decode falls back to FFmpeg
        ExoPlayer.Builder playerBuilder = new ExoPlayer.Builder(appContext, alignRenderersFactory);
        if (pluginMode) {
            // Plugin sources NEVER use DefaultHttpDataSource: every manifest, segment,
            // backup URL, and subtitle goes strictly through PluginPlayback + NetworkPolicy.
            player = playerBuilder
                    .setTrackSelector(trackSelector)
                    .build();
            pluginSession = PluginPlayerSession.create(appContext);
        } else {
            // Origin-scoped HTTP data source strips Authorization/Cookie on cross-origin 302
            // redirects (OpenList / CloudDrive2 / 115 / Quark / Aliyun / S3 presigned URLs).
            http = new WebDav.OriginScopedHttpDataSourceFactory()
                    .setUserAgent("stagefright/1.2 (Linux;Android " + Build.VERSION.RELEASE + ")");
            player = playerBuilder
                    .setTrackSelector(trackSelector)
                    // smb:// goes to the share's own data source, everything else as before; the
                    // extractors (M2TS, HDMV, MLP) pick by sniffing the bytes, whichever source they came from
                    .setMediaSourceFactory(new DefaultMediaSourceFactory(new SmbRoutingDataSource.Factory(
                            new DefaultDataSource.Factory(appContext, http), new SmbDataSource.Factory(appContext)),
                            com.limelight.local.audio.LocalExtractorsFactory.create()))
                    .build();
        }
        player.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build(), false);
        // The display rate is the session's to pick, from the probe below
        player.setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF);
        player.addListener(events);
        // Buffers while the session starts
        if (pluginMode) {
            loadPlugin(pluginArgs);
        } else {
            load(getIntent());
        }
        guardCastAttachment(sourceKind, castId);
        PlayerLink.attach(this, castId);
        PhoneRemoteBridge.attachPlayer(phoneRemoteHandler);
        PhoneRemoteBridge.ensureStarted(appContext);
        main.post(barTick);

        final boolean cast = castId != 0;
        final String logLabel = pluginMode ? ("plugin:" + pluginArgs.getItemId()) : String.valueOf(uri);
        new Thread(() -> startSession(uri, cast, pluginMode, logLabel), "depth3d-start").start();
    }

    /** Creates the shared track selector preferring Chinese subtitle tracks across all sources. */
    static DefaultTrackSelector createTrackSelector(Context context) {
        return createTrackSelector(context, SubtitleDefaultLang.ZH_HANS);
    }

    /**
     * Creates the shared track selector honoring the user's preferred subtitle language (§3.8),
     * with the app's own rule for the starting audio track (LocalTrackSelector).
     */
    static DefaultTrackSelector createTrackSelector(Context context, SubtitleDefaultLang prefLang) {
        DefaultTrackSelector trackSelector = new com.limelight.local.audio.LocalTrackSelector(context);
        applyPreferredSubtitleLanguage(trackSelector, prefLang);
        return trackSelector;
    }

    private static void applyPreferredSubtitleLanguage(DefaultTrackSelector ts, SubtitleDefaultLang prefLang) {
        DefaultTrackSelector.Parameters.Builder b = ts.buildUponParameters();
        if (prefLang == SubtitleDefaultLang.OFF) {
            b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    .setPreferredTextLanguage(null);
        } else {
            String lang = prefLang != null ? prefLang.resolvedExoLanguage() : "zh";
            b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    .setPreferredTextLanguage(lang)
                    .setSelectUndeterminedTextLanguage(true);
        }
        ts.setParameters(b);
    }

    /**
     * Parses a plugin launch [Intent] and rejects any non-zero [EXTRA_CAST_ID] BEFORE [loadPlugin]
     * clears `castId` (§1.4/§2.4), throwing [UnsupportedOperationException] via [PluginHostGuards].
     */
    static PluginLaunchArgs resolvePluginIntentOrThrow(Intent intent) {
        PluginLaunchArgs args = PluginPlayerLaunch.parseIntent(intent);
        if (args != null && intent != null) {
            long incomingCastId = intent.getLongExtra(EXTRA_CAST_ID, 0L);
            guardCastAttachment(SourceKind.PLUGIN, incomingCastId);
        }
        return args;
    }

    /** Enforces §1.4/§2.4: plugin playback may never attach to an active DLNA cast session. */
    static void guardCastAttachment(SourceKind kind, long activeCastId) {
        if (activeCastId != 0) {
            PluginHostGuards.requireNonPluginCast(kind, null, null);
        }
    }

    private void loadPlugin(PluginLaunchArgs args) {
        loadPlugin(args, null, true);
    }

    /**
     * @param keepQuality the 清晰度 to ask for: the one kept for this item on retry, or the
     *                    one chosen on the error screen; null lets the plugin pick (new
     *                    item, next episode, an item that never loaded)
     */
    private void loadPlugin(PluginLaunchArgs args, String keepQuality) {
        loadPlugin(args, keepQuality, false);
    }

    private void loadPlugin(PluginLaunchArgs args, String keepQuality, boolean resetQueue) {
        if (args == null || pluginSession == null || player == null) {
            finish();
            return;
        }
        if (resetQueue) {
            populatePluginEpisodeQueue(args);
        }
        cancelPendingRecoveryOnMain();
        cancelOffloadWatchdogOnMain();
        String logicalKey = "plugin:" + args.getInstanceId() + ":" + args.getItemId();
        if (!logicalKey.equals(recoveryCoordinator.currentLogicalItemKey())) {
            recoveryCoordinator.onNewLogicalItem(logicalKey);
            hudVisibility.resetForNewItem();
        } else {
            recoveryCoordinator.onNewStreamLoadGeneration();
        }
        teardownOffloadSessionAsync(true);
        main.removeCallbacks(showBufferingNoticeTask);
        if (qualitySwitcher != null) {
            qualitySwitcher.onLoading(args.getItemId());
        }
        audioRetry.startItem(args.getSourceId() + "\n" + args.getItemId());
        qualitySwapPending = false;
        introOfferToastShown = false;
        lastHdrTransferMode = -1;
        castId = 0;
        startMs = args.getStartMs();
        lastKnownPositionMs = startMs;
        fallbackDurationMs = args.getDurationMs() != null ? args.getDurationMs() : 0L;
        ready = false;
        errored = false;
        errorReason = null;
        errorCanRetry = true;
        if (refreshCoordinator != null) {
            refreshCoordinator.resetForNewItem();
        }
        localSidecarPermissionNeededUi = false;
        canOpenAllFilesSettingsUi = false;
        postToPaletteWorker(() -> {
            if (palette != null) {
                palette.setLocalSidecarPermissionNeeded(false);
                palette.setCanOpenAllFilesSettings(false);
            }
        });
        wantPlay = true;
        resetTrackSelectorForNewItem();
        latestExternalSubtitles = Collections.emptyList();
        if (danmakuBridge != null) {
            danmakuBridge.onNewItemLoading();
        }
        if (subtitleBridge != null) {
            subtitleBridge.onNewItemLoading();
        }
        player.setRepeatMode(Player.REPEAT_MODE_OFF);
        player.setWakeMode(C.WAKE_MODE_NETWORK);
        player.setPlayWhenReady(false);
        // The stream being replaced stops here, so a late error of it (an expired URL, say)
        // cannot start a URL refresh or put an error over the item that is loading.
        player.stop();
        pluginLoadPending = true;
        showLoadingNotice(getString(com.limelight.R.string.plugin_player_opening), title());

        pluginSession.loadAsync(
                args.getInstanceId(),
                args.getItemId(),
                startMs,
                args.getDurationMs(),
                keepQuality,
                new PluginPlayerSession.LoadCallback() {
                    @Override
                    public void onLoaded(LoadedPluginMedia media) {
                        pluginLoadPending = false;
                        ExoPlayer p = player;
                        if (p == null || isDestroyedOrFinishing()) {
                            return;
                        }
                        if (media.getDurationMs() != null && media.getDurationMs() > 0L) {
                            fallbackDurationMs = media.getDurationMs();
                        }
                        final com.limelight.local.plugin.LiveDanmakuConfig liveDmCfg = media.getLiveDanmaku();
                        final boolean hasLiveDm = liveDmCfg != null && liveDmCfg.getRoomId() > 0L;
                        final boolean supportsDm = hasLiveDm || (pluginSession != null && pluginSession.getSupportsDanmaku());
                        final StereoHint mediaHint = media.getStereoHint();
                        noteSourceShape(in -> mediaHint != null && mediaHint != StereoHint.MONO
                                ? in.withHint(mediaHint) : in);
                        // Resolve synchronously BEFORE prepare() so onTracksChanged -> startSession
                        // sees the plugin SBS/OU/180/360 hint and skips unnecessary depth-model startup.
                        activeSourceFormatUi = PaletteTrackManager.resolveInitialSourceFormat(
                                savedVideoSourceOverride, sourceShape.current().getFormat());
                        danmakuSupportedUi = supportsDm;
                        DanmakuSessionManager dm = danmakuManager;
                        if (dm != null) {
                            if (hasLiveDm) {
                                dm.bindLiveDanmakuSource(
                                        liveDmCfg,
                                        media.getResumePositionMs(),
                                        args.getSourceId());
                            } else {
                                dm.bindPluginSource(
                                        pluginSession,
                                        supportsDm,
                                        media.getResumePositionMs(),
                                        danmakuMergeDuplicatesUi,
                                        args.getSourceId());
                            }
                        }
                        java.util.List<com.limelight.local.plugin.PlaybackChapter> chList = media.getChapters();
                        if (chList != null && !chList.isEmpty()) {
                            long inStart = androidx.media3.common.C.TIME_UNSET;
                            long inEnd = androidx.media3.common.C.TIME_UNSET;
                            long outStart = androidx.media3.common.C.TIME_UNSET;
                            for (com.limelight.local.plugin.PlaybackChapter ch : chList) {
                                String k = ch.getKind() != null ? ch.getKind().name() : "";
                                if (("INTRO".equalsIgnoreCase(k) || "SPONSOR".equalsIgnoreCase(k))
                                        && inStart == androidx.media3.common.C.TIME_UNSET
                                        && ch.getEndMs() != null && ch.getEndMs() > ch.getStartMs()) {
                                    inStart = ch.getStartMs();
                                    inEnd = ch.getEndMs();
                                } else if ("OUTRO".equalsIgnoreCase(k) && outStart == androidx.media3.common.C.TIME_UNSET) {
                                    outStart = ch.getStartMs();
                                }
                            }
                            if (inStart >= 0L || outStart > 0L) {
                                episodeQueue.applyPluginMarkers(
                                        args.getItemId() != null ? args.getItemId() : "plugin",
                                        media.getSourceName() != null ? media.getSourceName() : "",
                                        inStart,
                                        inEnd,
                                        outStart);
                            }
                        }
                        SubtitleSessionManager sm = subtitleManager;
                        if (sm != null) {
                            sm.bindPluginExternalSubtitles(media.getExternalSubtitles(), false);
                        }
                        postToPaletteWorker(() -> {
                            if (palette != null) {
                                palette.setDanmakuSupported(supportsDm);
                                palette.seedSourceShape(sourceShape.current());
                                activeSourceFormatUi = palette.getEffectiveSourceFormat();
                                updateTransportBarAspect();
                                syncDanmakuContextOnWorker();
                                XrRenderer xr = renderer;
                                if (xr != null) {
                                    applyPaletteStereoOnWorker(xr);
                                    redrawPaletteOnWorker(xr);
                                }
                            }
                        });
                        if (qualitySwitcher != null) {
                            qualitySwitcher.onLoaded(
                                    media.getQualities(), media.getSelectedQualityId(), keepQuality);
                        }
                        startMs = media.getResumePositionMs();
                        offloadBaseStartMs = 0L;
                        offloadSourceDurationMs = media.getDurationMs() != null && media.getDurationMs() > 0L
                                ? media.getDurationMs() : fallbackDurationMs;
                        offloadSeekInFlight = false;
                        activeOffloadSessionId = null;
                        activeOffloadMediaId = null;
                        monotonicOffloadMaxRawMs = 0L;
                        pendingSeekLatchTargetMs = -1L;
                        p.setPlaybackParameters(new PlaybackParameters(speedController.getActiveSpeed()));
                        p.setMediaSource(media.getMediaSource());
                        p.prepare();
                        tickBar();
                        if (shouldHoldStartupForRemote(true)) {
                            offloadStereoState.armStartupHold();
                            syncPictureHold(renderer);
                        }
                        postToPaletteWorker(() -> {
                            if (palette != null && isCurrentSourceEligibleForRemoteOffload()
                                    && RemoteStereoClient.isRemoteEngine(palette.getGlobal().getRenderEngine())) {
                                applyRenderEngineChangeOnWorker(
                                        palette.getGlobal().getRenderEngine(),
                                        palette.getGlobal().getOffloadHost());
                            } else if (offloadStereoState.clearStartupHold()) {
                                syncPictureHold(renderer);
                            }
                        });
                    }

                    @Override
                    public void onFailed(Throwable error) {
                        pluginLoadPending = false;
                        if (isDestroyedOrFinishing()) {
                            return;
                        }
                        LimeLog.warning("depth3d: plugin load failed: " + error.getClass().getSimpleName());
                        if (qualitySwitcher != null) {
                            qualitySwitcher.onLoadFailed();
                        }
                        handlePlaybackFailure(error);
                    }

                    @Override
                    public void onDiscarded() {
                        // A newer load owns the player now (or the player is closing).
                    }
                });
    }

    private boolean isDestroyedOrFinishing() {
        synchronized (life) {
            return destroyed || isFinishing();
        }
    }

    private void load(Intent in) {
        cancelPendingRecoveryOnMain();
        cancelOffloadWatchdogOnMain();
        teardownOffloadSessionAsync(true);
        main.removeCallbacks(showBufferingNoticeTask);
        Uri uri = in.getData();
        String logicalItemId = in.getStringExtra(EXTRA_ITEM_ID);
        recoveryCoordinator.onNewLogicalItem(
                (sourceKind != null ? sourceKind.name() : "LOCAL") + ":"
                        + (logicalItemId != null && !logicalItemId.isEmpty() ? logicalItemId : String.valueOf(uri)));
        hudVisibility.resetForNewItem();
        castId = in.getLongExtra(EXTRA_CAST_ID, 0);
        startMs = in.getLongExtra(EXTRA_START_MS, 0);
        lastKnownPositionMs = startMs;
        fallbackDurationMs = in.getLongExtra(EXTRA_DURATION_MS, 0);
        offloadSourceDurationMs = fallbackDurationMs;
        introOfferToastShown = false;
        lastHdrTransferMode = -1;

        Map<String, String> h = new HashMap<>();
        Bundle headerBundle = in.getBundleExtra(EXTRA_HEADERS);
        if (headerBundle != null) {
            for (String key : headerBundle.keySet()) {
                String val = headerBundle.getString(key);
                if (val != null) {
                    h.put(key, val);
                }
            }
        }
        String auth = in.getStringExtra(EXTRA_AUTH);
        if (auth != null && !h.containsKey("Authorization")) {
            h.put("Authorization", auth);
        }
        headers = h.isEmpty() ? Collections.emptyMap() : h;
        http.setDefaultRequestProperties(headers);

        populateEpisodeQueueFromIntent(in, uri, headers);

        MediaItem.Builder item = new MediaItem.Builder().setUri(uri);
        String mime = in.getStringExtra(EXTRA_MIME);
        if (mime != null) {
            item.setMimeType(mime);
        }
        ready = false;
        errored = false;
        errorReason = null;
        errorCanRetry = true;
        wantPlay = true;
        final boolean needStoragePerm = (castId == 0)
                && LocalSidecarResolver.needsAllFilesAccessForLocalSidecars(this, uri);
        final boolean canOpenAllFiles = LocalSidecarResolver.isManageExternalStorageDeclared(this);
        localSidecarPermissionNeededUi = needStoragePerm;
        canOpenAllFilesSettingsUi = canOpenAllFiles;
        postToPaletteWorker(() -> {
            if (palette != null) {
                palette.setLocalSidecarPermissionNeeded(needStoragePerm);
                palette.setCanOpenAllFilesSettings(canOpenAllFiles);
                XrRenderer xr = renderer;
                if (xr != null) {
                    redrawPaletteOnWorker(xr);
                }
            }
        });
        resetTrackSelectorForNewItem();
        latestExternalSubtitles = Collections.emptyList();
        if (danmakuBridge != null) {
            danmakuBridge.onNewItemLoading();
        }
        if (subtitleBridge != null) {
            subtitleBridge.onNewItemLoading();
        }
        // Never hardcode REPEAT_MODE_ONE: use queue-aware repeat mode for seamless binge-play
        player.setRepeatMode(episodeQueue.recommendedRepeatMode(false));
        player.setPlaybackParameters(new PlaybackParameters(speedController.getActiveSpeed()));
        player.setWakeMode(isHttp(uri) || SmbDataSource.Companion.isSmb(uri) ? C.WAKE_MODE_NETWORK : C.WAKE_MODE_NONE);
        player.setPlayWhenReady(false);
        audioRetry.startItem(uri != null ? uri.toString() : null);
        activeDirectStreamUrl = (uri != null && isHttp(uri)) ? uri.toString() : null;
        activeDirectStreamHeaders = headers != null ? new HashMap<>(headers) : Collections.emptyMap();
        offloadBaseStartMs = 0L;
        offloadSeekInFlight = false;
        player.setMediaItem(item.build());
        player.prepare();
        if (activeDirectStreamUrl != null) {
            if (shouldHoldStartupForRemote(true)) {
                offloadStereoState.armStartupHold();
                syncPictureHold(renderer);
            }
            postToPaletteWorker(() -> {
                if (palette != null && isCurrentSourceEligibleForRemoteOffload()
                        && RemoteStereoClient.isRemoteEngine(palette.getGlobal().getRenderEngine())) {
                    applyRenderEngineChangeOnWorker(
                            palette.getGlobal().getRenderEngine(),
                            palette.getGlobal().getOffloadHost());
                } else if (offloadStereoState.clearStartupHold()) {
                    syncPictureHold(renderer);
                }
            });
        }
        DanmakuSessionManager dm = danmakuManager;
        if (dm != null) {
            if (castId != 0) {
                dm.bindPluginSource(null, false, startMs, danmakuMergeDuplicatesUi, "cast");
            } else {
                String nonPluginSrcId = in.getStringExtra(EXTRA_SOURCE_ID);
                if (nonPluginSrcId == null || nonPluginSrcId.isEmpty()) {
                    nonPluginSrcId = sourceKind != null ? sourceKind.name().toLowerCase(Locale.US) : "local";
                }
                dm.bindSidecarXmlSource(uri, headers, startMs, danmakuMergeDuplicatesUi, nonPluginSrcId);
            }
        }
        SubtitleSessionManager sm = subtitleManager;
        if (sm != null) {
            if (castId != 0) {
                sm.bindPluginExternalSubtitles(Collections.emptyList(), false);
            } else {
                sm.probeNonPluginSidecars(uri, headers);
            }
        }
    }

    private void populateEpisodeQueueFromIntent(Intent in, Uri primaryUri, Map<String, String> reqHeaders) {
        ArrayList<String> uris = in.getStringArrayListExtra(EXTRA_QUEUE_URIS);
        ArrayList<String> titles = in.getStringArrayListExtra(EXTRA_QUEUE_TITLES);
        ArrayList<String> ids = in.getStringArrayListExtra(EXTRA_QUEUE_IDS);
        long introStart = in.getLongExtra(EXTRA_INTRO_START_MS, C.TIME_UNSET);
        long introEnd = in.getLongExtra(EXTRA_INTRO_END_MS, C.TIME_UNSET);
        long outroStart = in.getLongExtra(EXTRA_OUTRO_START_MS, C.TIME_UNSET);
        String srcId = in.getStringExtra(EXTRA_SOURCE_ID);
        String parentId = in.getStringExtra(EXTRA_PARENT_ID);
        String mime = in.getStringExtra(EXTRA_MIME);

        PlaybackQueueValidator.ValidatedDirectQueue validated = PlaybackQueueValidator.validateDirectQueue(
                primaryUri != null ? primaryUri.toString() : null,
                in.getStringExtra(EXTRA_ITEM_ID),
                in.getStringExtra(EXTRA_TITLE),
                uris,
                titles,
                ids,
                in.getIntExtra(EXTRA_QUEUE_INDEX, -1));
        List<PlaybackQueueItem> queue = new ArrayList<>(validated.getItems().size());
        for (int i = 0; i < validated.getItems().size(); i++) {
            PlaybackQueueValidator.DirectQueueEntry e = validated.getItems().get(i);
            long dur = (i == validated.getIndex()) ? fallbackDurationMs : 0L;
            queue.add(new PlaybackQueueItem(
                    e.getId(), e.getTitle(), e.getUri(), reqHeaders, srcId, parentId, mime, dur,
                    introStart, introEnd, outroStart, null));
        }
        if (!queue.isEmpty()) {
            episodeQueue.setQueue(queue, validated.getIndex());
        }
    }

    private void populatePluginEpisodeQueue(PluginLaunchArgs args) {
        PlaybackQueueValidator.ValidatedPluginQueue validated = PlaybackQueueValidator.validatePluginQueue(
                args.getItemId(),
                args.getTitle(),
                args.getSiblingQueue(),
                args.getQueueIndex());
        List<PlaybackQueueItem> queue = new ArrayList<>(validated.getItems().size());
        for (int i = 0; i < validated.getItems().size(); i++) {
            kotlin.Pair<String, String> pair = validated.getItems().get(i);
            String epId = pair.getFirst();
            String epTitle = pair.getSecond();
            long dur = (i == validated.getIndex() && args.getDurationMs() != null) ? args.getDurationMs() : 0L;
            queue.add(new PlaybackQueueItem(
                    epId,
                    epTitle != null && !epTitle.isEmpty() ? epTitle : epId,
                    "",
                    Collections.emptyMap(),
                    args.getSourceId(),
                    args.getParentId(),
                    null,
                    dur,
                    C.TIME_UNSET,
                    C.TIME_UNSET,
                    C.TIME_UNSET,
                    args.getInstanceId()));
        }
        episodeQueue.setQueue(queue, validated.getIndex());
    }

    /** Switches to [ep] inside the existing OpenXR session (zero black-screen relaunch). */
    private void switchToQueueItem(PlaybackQueueItem ep) {
        ExoPlayer p = player;
        if (ep == null || p == null || isDestroyedOrFinishing()) {
            return;
        }
        String checkSrcId = ep.getSourceId() != null && !ep.getSourceId().isEmpty()
                ? ep.getSourceId() : getIntent().getStringExtra(EXTRA_SOURCE_ID);
        if (!PrivacyLaunchGate.isPlaybackAllowedNow(this, null, checkSrcId, ep.getUri())) {
            playbackPrivacyBlocked = true;
            p.setPlayWhenReady(false);
            finish();
            return;
        }
        pictureShapeKnown = false;
        XrRenderer holdXr = renderer;
        if (holdXr != null) {
            holdXr.setPictureHold(true);
        }
        boolean isPluginEp = PluginHostGuards.isPluginSource(sourceKind)
                || (ep.getPluginInstanceId() != null && !ep.getPluginInstanceId().isEmpty());
        if (isPluginEp) {
            if (pluginSession == null) {
                return;
            }
            saveProgress();
            teardownOffloadSessionAsync(true);
            pluginSession.reportStopFireAndForget(effectivePositionMs(), effectiveDurationMs());
            String instId = ep.getPluginInstanceId();
            if (instId == null || instId.isEmpty()) {
                instId = getIntent().getStringExtra(EXTRA_PLUGIN_INSTANCE_ID);
            }
            String srcId = ep.getSourceId() != null && !ep.getSourceId().isEmpty()
                    ? ep.getSourceId()
                    : getIntent().getStringExtra(EXTRA_SOURCE_ID);
            String parentId = ep.getParentId() != null
                    ? ep.getParentId()
                    : getIntent().getStringExtra(EXTRA_PARENT_ID);
            Intent updated = new Intent(getIntent())
                    .putExtra(EXTRA_PLUGIN_INSTANCE_ID, instId)
                    .putExtra(EXTRA_SOURCE_ID, srcId)
                    .putExtra(EXTRA_ITEM_ID, ep.getId())
                    .putExtra(EXTRA_TITLE, ep.getTitle())
                    .putExtra(EXTRA_START_MS, 0L)
                    .putExtra(EXTRA_QUEUE_INDEX, episodeQueue.getCurrentIndex());
            if (parentId != null && !parentId.isEmpty()) {
                updated.putExtra(EXTRA_PARENT_ID, parentId);
            }
            updated.removeExtra(EXTRA_DURATION_MS);
            setIntent(updated);
            initPaletteForIntent(updated, false);
            latestTracks = Tracks.EMPTY;
            PluginLaunchArgs nextArgs = PluginPlayerLaunch.parseIntent(updated);
            if (nextArgs != null) {
                loadPlugin(nextArgs, null, false);
            }
            XrRenderer r = renderer;
            if (r != null) {
                r.notifyNewVideo();
                r.showNotice("正在播放", ep.getTitle());
                postToPaletteWorker(() -> {
                    applyPaletteStereoOnWorker(r);
                    redrawPaletteOnWorker(r);
                });
            }
            tickBar();
            return;
        }
        saveProgress();
        cancelPendingRecoveryOnMain();
        cancelOffloadWatchdogOnMain();
        recoveryCoordinator.onNewLogicalItem((sourceKind != null ? sourceKind.name() : "LOCAL") + ":" + ep.getId());
        hudVisibility.resetForNewItem();
        teardownOffloadSessionAsync(true);
        main.removeCallbacks(showBufferingNoticeTask);
        Uri nextUri = Uri.parse(ep.getUri());
        Intent updated = new Intent(getIntent())
                .setData(nextUri)
                .putExtra(EXTRA_TITLE, ep.getTitle())
                .putExtra(EXTRA_ITEM_ID, ep.getId())
                .putExtra(EXTRA_START_MS, 0L)
                .putExtra(EXTRA_QUEUE_INDEX, episodeQueue.getCurrentIndex());
        setIntent(updated);
        headers = ep.getHeaders();
        if (http != null) {
            http.setDefaultRequestProperties(headers);
        }
        activeDirectStreamUrl = isHttp(nextUri) ? nextUri.toString() : null;
        activeDirectStreamHeaders = headers != null ? new HashMap<>(headers) : Collections.emptyMap();
        fallbackDurationMs = ep.getDurationMs();
        offloadSourceDurationMs = fallbackDurationMs;
        startMs = 0L;
        lastKnownPositionMs = 0L;
        ready = false;
        errored = false;
        wantPlay = true;
        introOfferToastShown = false;
        lastHdrTransferMode = -1;
        resetTrackSelectorForNewItem();
        latestExternalSubtitles = Collections.emptyList();
        if (danmakuBridge != null) danmakuBridge.onNewItemLoading();
        if (subtitleBridge != null) subtitleBridge.onNewItemLoading();
        MediaItem.Builder mb = new MediaItem.Builder().setUri(nextUri);
        if (ep.getMimeType() != null) {
            mb.setMimeType(ep.getMimeType());
        }
        p.setRepeatMode(episodeQueue.recommendedRepeatMode(singleLoopUi));
        p.setPlaybackParameters(new PlaybackParameters(speedController.getActiveSpeed()));
        p.setMediaItem(mb.build());
        p.prepare();
        p.setPlayWhenReady(true);
        XrRenderer r = renderer;
        if (r != null) {
            r.notifyNewVideo();
            r.showNotice("正在播放", ep.getTitle());
        }
        if (subtitleManager != null) {
            subtitleManager.probeNonPluginSidecars(nextUri, headers);
        }
        tickBar();
        if (activeDirectStreamUrl != null) {
            if (shouldHoldStartupForRemote(true)) {
                offloadStereoState.armStartupHold();
                syncPictureHold(renderer);
            }
            postToPaletteWorker(() -> {
                if (palette != null && isCurrentSourceEligibleForRemoteOffload()
                        && RemoteStereoClient.isRemoteEngine(palette.getGlobal().getRenderEngine())) {
                    applyRenderEngineChangeOnWorker(
                            palette.getGlobal().getRenderEngine(),
                            palette.getGlobal().getOffloadHost());
                } else if (offloadStereoState.clearStartupHold()) {
                    syncPictureHold(renderer);
                }
            });
        }
    }

    /**
     * Synchronizes episode queue, intent metadata, subtitles, danmaku, and HDR state when
     * ExoPlayer auto-transitions into a prebuffered MediaItem (zero black screen, no re-prepare).
     */
    private void onAutoTransitionToNextEpisode() {
        ExoPlayer p = player;
        if (p == null || isDestroyedOrFinishing() || !episodeQueue.getHasNext()) {
            return;
        }
        saveProgress();
        PlaybackQueueItem ep = episodeQueue.advanceToNext();
        if (ep == null) {
            return;
        }
        String checkSrcId = ep.getSourceId() != null && !ep.getSourceId().isEmpty()
                ? ep.getSourceId() : getIntent().getStringExtra(EXTRA_SOURCE_ID);
        if (!PrivacyLaunchGate.isPlaybackAllowedNow(this, null, checkSrcId, ep.getUri())) {
            playbackPrivacyBlocked = true;
            p.setPlayWhenReady(false);
            finish();
            return;
        }
        cancelPendingRecoveryOnMain();
        long autoGen = recoveryCoordinator.onNewLogicalItem(
                (sourceKind != null ? sourceKind.name() : "LOCAL") + ":" + ep.getId());
        if (p.getPlaybackState() == Player.STATE_READY && p.isPlaying()) {
            recoveryCoordinator.onRenderedFirstFrameForGen(autoGen);
        }
        Uri nextUri = Uri.parse(ep.getUri());
        Intent updated = new Intent(getIntent())
                .setData(nextUri)
                .putExtra(EXTRA_TITLE, ep.getTitle())
                .putExtra(EXTRA_ITEM_ID, ep.getId())
                .putExtra(EXTRA_START_MS, 0L)
                .putExtra(EXTRA_QUEUE_INDEX, episodeQueue.getCurrentIndex());
        setIntent(updated);
        headers = ep.getHeaders();
        if (http != null) {
            http.setDefaultRequestProperties(headers);
        }
        activeDirectStreamUrl = isHttp(nextUri) ? nextUri.toString() : null;
        activeDirectStreamHeaders = headers != null ? new HashMap<>(headers) : Collections.emptyMap();
        fallbackDurationMs = ep.getDurationMs();
        offloadSourceDurationMs = fallbackDurationMs;
        startMs = 0L;
        lastKnownPositionMs = 0L;
        errored = false;
        introOfferToastShown = false;
        lastHdrTransferMode = -1;
        latestExternalSubtitles = Collections.emptyList();
        float spd = p.getPlaybackParameters().speed;
        boolean actuallyPlaying = p.getPlayWhenReady() && p.getPlaybackState() != Player.STATE_ENDED;
        if (danmakuBridge != null) {
            danmakuBridge.onNewItemLoading();
            danmakuBridge.onPlayerReady(0L, actuallyPlaying, spd);
        }
        if (subtitleBridge != null) {
            subtitleBridge.onNewItemLoading();
            subtitleBridge.onPlayerReady(0L, actuallyPlaying, spd);
        }
        p.setRepeatMode(episodeQueue.recommendedRepeatMode(singleLoopUi));
        XrRenderer r = renderer;
        if (r != null) {
            r.notifyNewVideo();
            r.showNotice("正在播放", ep.getTitle());
        }
        if (subtitleManager != null) {
            subtitleManager.probeNonPluginSidecars(nextUri, headers);
        }
        tickBar();
    }

    private void applyBluetoothAudioLagMs(long lagMs) {
        AlignedDepthRenderersFactory f = alignRenderersFactory;
        if (f != null) {
            f.setBluetoothAudioLagMs(lagMs);
        }
        SubtitleSessionManager sm = subtitleManager;
        if (sm != null) {
            sm.setBluetoothAudioLagMs(lagMs);
        }
        DanmakuSessionManager dm = danmakuManager;
        if (dm != null) {
            dm.setBluetoothAudioLagMs(lagMs);
        }
    }

    private void applyPlaybackSpeed(float newSpeed) {
        ExoPlayer p = player;
        String sid = activeOffloadSessionId;
        boolean remoteLiveTs = sid != null && !sid.isEmpty();
        float effectiveSpeed = newSpeed;
        if (remoteLiveTs && Math.abs(newSpeed - 1.0f) > 0.04f) {
            // Real-time remote GPU MPEG-TS streams encode at 1.0x wall-clock pace; running local
            // ExoPlayer >1.0x drains the live TS buffer and makes the progress bar jump & stutter.
            effectiveSpeed = speedController.setSpeed(1.0f);
            notice("远程实时渲染固定 1.0x 原速", null);
        }
        if (p != null) {
            p.setPlaybackParameters(new PlaybackParameters(effectiveSpeed));
        }
        if (danmakuBridge != null && p != null) {
            danmakuBridge.onPlaybackUpdate(
                    effectivePositionMs(), p.getPlaybackState(), p.getPlayWhenReady(), errored, effectiveSpeed);
        }
        if (subtitleBridge != null && p != null) {
            subtitleBridge.onPlaybackUpdate(
                    effectivePositionMs(), p.getPlaybackState(), p.getPlayWhenReady(), errored, effectiveSpeed);
        }
        final float syncedSpeed = effectiveSpeed;
        postToPaletteWorker(() -> {
            if (palette != null) {
                palette.syncExternalPlaybackSpeed(syncedSpeed);
                redrawPaletteIfAttachedOnWorker();
            }
        });
        tickBar();
    }

    private int readMusicVolumePct() {
        android.media.AudioManager am =
                (android.media.AudioManager) getSystemService(Context.AUDIO_SERVICE);
        if (am == null) {
            return 60;
        }
        int max = Math.max(1, am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC));
        int cur = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC);
        return Math.max(0, Math.min(100, Math.round(cur * 100f / max)));
    }

    private void applyMusicVolumePct(int pct) {
        android.media.AudioManager am =
                (android.media.AudioManager) getSystemService(Context.AUDIO_SERVICE);
        if (am == null) {
            return;
        }
        int clamped = Math.max(0, Math.min(100, pct));
        int max = Math.max(1, am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC));
        int target = Math.max(0, Math.min(max, Math.round(max * clamped / 100f)));
        am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, target, 0);
    }

    private void applySingleLoop(boolean enabled) {
        singleLoopUi = enabled;
        main.post(() -> {
            ExoPlayer p = player;
            if (p != null) {
                p.setRepeatMode(episodeQueue.recommendedRepeatMode(enabled));
            }
        });
        postToPaletteWorker(() -> {
            if (palette != null) {
                palette.syncExternalSingleLoop(enabled);
                redrawPaletteIfAttachedOnWorker();
            }
        });
    }

    private void applyAspectRatioMode(ScreenAspectMode mode) {
        ScreenAspectMode safe = mode != null ? mode : ScreenAspectMode.AUTO;
        activeAspectModeUi = safe;
        XrRenderer r = renderer;
        if (r != null) {
            r.setAspectRatioOverride(safe.getOverrideWOverH());
        }
        updateTransportBarAspect();
        postToPaletteWorker(() -> {
            if (palette != null) {
                palette.syncExternalAspectRatio(safe);
                syncDanmakuContextOnWorker();
                syncSubtitleContextOnWorker();
                redrawPaletteIfAttachedOnWorker();
            }
        });
    }

    private String resolveTransportQualityLabel() {
        PluginQualitySwitcher<PreparedQualitySwitch> qs = qualitySwitcher;
        if (qs != null) {
            if (qs.isBusy()) {
                return "切换中";
            }
            if (qs.hasOtherChoice()) {
                String activeId = qs.getCommittedId();
                if (activeId != null) {
                    for (PaletteQualityOption o : qs.getOptions()) {
                        if (activeId.equals(o.getId())) {
                            return TransportBar.compactQualityLabel(o.getLabel());
                        }
                    }
                    return TransportBar.compactQualityLabel(activeId);
                }
            }
        }
        return TransportBar.formatResolutionBadge(sessionW, sessionH, activeSourceFormatUi);
    }

    private boolean isTransportQualityHighlighted() {
        PluginQualitySwitcher<PreparedQualitySwitch> qs = qualitySwitcher;
        return qs != null && (qs.isBusy() || qs.getTargetId() != null);
    }

    private String resolveQualityLabelById(String qualityId) {
        PluginQualitySwitcher<PreparedQualitySwitch> qs = qualitySwitcher;
        if (qs != null && qualityId != null) {
            for (PaletteQualityOption o : qs.getOptions()) {
                if (qualityId.equals(o.getId())) {
                    return o.getLabel();
                }
            }
        }
        return qualityId != null ? qualityId : "画质";
    }

    private void notifyVideoHdrFormat(Format format) {
        int transfer = HdrFormatDetector.detectTransfer(format);
        if (transfer != lastHdrTransferMode) {
            lastHdrTransferMode = transfer;
            XrRenderer r = renderer;
            if (r != null) {
                r.setVideoHdrTransfer(transfer);
            }
        }
    }

    // Off the main thread: start() waits on the OpenXR session's init
    private void startSession(Uri uri, boolean cast, boolean pluginMode, String logLabel) {
        final int shapeVideo = sourceShape.getVideo();
        int[] size;
        float fps;
        boolean guessed = false;
        if (cast || pluginMode) {
            // A phone's stream or plugin stream may be HLS/DASH/proxied, and plugin URLs
            // must NEVER be probed with MediaMetadataRetriever / MediaExtractor (§1.3).
            try {
                probed.await(PROBE_WAIT_MS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (probeW > 0 && probeH > 0) {
                size = new int[]{probeW, probeH};
            } else {
                size = new int[]{1920, 1080};
                guessed = true;
            }
            fps = probeFps > 0 ? probeFps : 30f;
        } else {
            size = videoSize(uri);
            fps = frameRate(uri);
            if (!pictureShapeKnown) {
                try {
                    probed.await(SHAPE_WAIT_MS, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        if (!guessed) {
            final int fw = size[0], fh = size[1];
            final String displayName = cast || pluginMode ? null : displayNameOf(uri);
            noteSourceShape(shapeVideo, in -> {
                SourceShapeInputs next = in.withFrame(fw, fh);
                return displayName != null ? next.withName(shapeNameClue(displayName)) : next;
            });
        }

        PreferenceConfiguration prefs = PreferenceConfiguration.readPreferences(getApplicationContext());
        prefs.enableVrMode = true;
        prefs.width = size[0];
        prefs.height = size[1];
        // The display rate is picked from the content's rate: 24 and 30 land
        // on 72 and 90 Hz rather than a rate that judders against the video
        prefs.fps = Math.max(1, Math.round(fps));
        // The Gen 1 profile's 12 maps a second is a stream's budget; a film
        // held 20 on a Pico 4 with no missed refreshes
        prefs.vrDepthRate = Math.max(prefs.vrDepthRate, com.limelight.binding.video.XrShared.DEPTH_RATE_DEFAULT);
        // Respect the user's 3D OFF preference at startup (do NOT load the depth model until
        // first enabled in AUTO mode). Only promote DEPTH_MODE_OFF -> MODEL immediately if this
        // specific video already has a saved per-video 3D override != OFF in AUTO mode.
        if (prefs.vrDepthMode == XrShared.DEPTH_MODE_OFF && initialVideoHasExplicitStereoOn
                && activeSourceFormatUi == StereoSourceFormat.AUTO) {
            prefs.vrDepthMode = XrShared.DEPTH_MODE_MODEL;
            prefs.vrDepthModel = PreferenceConfiguration.VR_DEPTH_SOURCE_ZIPDEPTH;
        }
        activeDepthModel = prefs.vrDepthModel;
        boolean startStereoLive = prefs.vrDepthMode != XrShared.DEPTH_MODE_OFF
                && initialStereoLiveForSession
                && activeSourceFormatUi == StereoSourceFormat.AUTO;
        LimeLog.info(String.format(Locale.US, "depth3d: %s %dx%d @ %.2f%s", logLabel, size[0], size[1], fps,
                guessed ? " (guessed)" : ""));

        synchronized (life) {
            if (destroyed) {
                return;
            }
        }

        XrRenderer r = new XrRenderer();
        r.setLocalMedia(true);
        r.setDepthAlignedEligible(depthAlignEligibleUi);
        r.setInitialStereoLive(startStereoLive);
        r.setInitialSourceFormat(activeSourceFormatUi.getFlatNativeCode());
        ImmersiveMode startMode = startImmersiveMode();
        r.setImmersiveMode(startMode.getProjection(), startMode.getLayout().getNativeCode());
        if (startMode.isImmersive()) {
            LimeLog.info("depth3d: starts round the viewer, " + activeSourceFormatUi
                    + " " + startMode.getLayout());
        }
        r.setPictureHold(!pictureShapeKnown || offloadStereoState.isStartupHoldActive());
        r.setInputListener(this);
        r.setSessionListener(this);
        if (!r.start(this, size[0], size[1], prefs)) {
            XrStartFailure failure = r.getStartFailure();
            onVrUnavailable(failure != null ? failure : XrStartFailure.unknown());
            return;
        }
        boolean kept;
        synchronized (life) {
            kept = !destroyed;
            if (kept) {
                renderer = r;
            }
        }
        if (!kept) {
            // Gone while the session started: nothing else would stop it
            r.prepareForStop();
            r.cleanup();
            return;
        }
        final TransportBar b = new TransportBar(size[0], size[1]);
        final int w = size[0], h = size[1];
        final boolean check = guessed || cast || pluginMode;
        main.post(() -> sessionUp(r, b, w, h, check));
    }

    private void sessionUp(XrRenderer r, TransportBar b, int w, int h, boolean check) {
        ExoPlayer p = player;
        if (renderer != r || p == null) {
            b.release();
            return;
        }
        bar = b;
        sessionW = w;
        sessionH = h;
        checkShape = check;
        updateTransportBarAspect();
        final boolean cylOk = r.isCylinderSupported();
        DanmakuSessionManager dm = danmakuManager;
        if (dm != null) {
            dm.attachRenderer(r);
        }
        SubtitleSessionManager sm = subtitleManager;
        if (sm != null) {
            sm.attachRenderer(r);
        }
        postToPaletteWorker(() -> {
            if (paletteRenderer == null) {
                paletteRenderer = new PaletteRenderer();
            } else {
                paletteRenderer.invalidate();
            }
            if (palette != null) {
                palette.setCylinderSupported(cylOk);
            }
            lastPaletteRowMask = -1;
            applyPaletteStereoOnWorker(r);
            syncDanmakuContextOnWorker();
            syncSubtitleContextOnWorker();
            redrawPaletteOnWorker(r);
        });
        p.setVideoSurface(r.getInputSurface());
        DepthPlaybackSignals.dispatchPlayingChanged(r, p.isPlaying());
        r.setHouseLightsPlaying(p.isPlaying());
        if (lastHdrTransferMode >= 0) {
            r.setVideoHdrTransfer(lastHdrTransferMode);
        }
        VideoSize curSize = p.getVideoSize();
        MediaItem curItem = p.getCurrentMediaItem();
        if (offloadStereoState.shouldDispatchVideoSizeNow(
                curSize.width, curSize.height,
                curItem != null ? curItem.mediaId : null,
                p.getPlaybackState())) {
            DepthPlaybackSignals.dispatchVideoSizeChanged(r, curSize.width, curSize.height);
        }
        final AlignedDepthRenderersFactory alignFactory = alignRenderersFactory;
        if (alignFactory != null) {
            p.setVideoFrameMetadataListener((ptsUs, releaseTimeNs, format, mediaFormat) -> {
                r.onVideoFrameMetadata(ptsUs, releaseTimeNs);
                if (format != null) {
                    if (format.frameRate > 0f) {
                        alignFactory.setContentFps(format.frameRate);
                    }
                    notifyVideoHdrFormat(format);
                }
            });
            alignFactory.setLiveStream(p.isCurrentMediaItemLive());
            alignFactory.attachRenderer(r);
        }
        surfaceSet = true;
        if (pendingNotice != null) {
            r.showNotice(pendingNotice, pendingMore);
            pendingNotice = null;
            pendingMore = null;
        } else if (!ready) {
            if (castId != 0) {
                showLoadingNotice(getString(com.limelight.R.string.player_opening_cast), title());
            } else if (PluginHostGuards.isPluginSource(sourceKind)) {
                showLoadingNotice(getString(com.limelight.R.string.plugin_player_opening), title());
            } else if (isHttp(getIntent().getData()) || SmbDataSource.Companion.isSmb(getIntent().getData())) {
                main.removeCallbacks(showBufferingNoticeTask);
                if (wantPlay && !errored) {
                    main.postDelayed(showBufferingNoticeTask, BUFFERING_NOTICE_DELAY_MS);
                }
            }
        }
        if (ready && !errored) {
            cancelAndDismissLoadingNotice();
            r.notifyPalettePlaybackStart();
            tryShowFirstTimeGestureHint(r);
            p.setPlayWhenReady(wantPlay);
            if (wantPlay && PluginHostGuards.isPluginSource(sourceKind) && pluginSession != null) {
                pluginSession.reportStartAsync(effectivePositionMs(), effectiveDurationMs());
            }
            if (danmakuBridge != null) {
                danmakuBridge.onPlaybackUpdate(
                        effectivePositionMs(), p.getPlaybackState(), p.getPlayWhenReady(), errored,
                        p.getPlaybackParameters().speed);
            }
            if (subtitleBridge != null) {
                subtitleBridge.onPlaybackUpdate(
                        effectivePositionMs(), p.getPlaybackState(), p.getPlayWhenReady(), errored,
                        p.getPlaybackParameters().speed);
            }
        }
        tickBar();
    }

    /**
     * Shows the proactive first-time screen gesture hint once playback is actually ready and
     * visible on the VR surface, marking it seen ONLY inside the post-upload callback when the
     * toast is genuinely rendered on screen (G2 follow-up #7).
     */
    private void tryShowFirstTimeGestureHint(XrRenderer r) {
        if (screenGestureHintQueued || r == null || globalPaletteStore == null) {
            return;
        }
        screenGestureHintQueued = true;
        final PrefsStore store = globalPaletteStore;
        if (!PaletteStore.isScreenGestureHintSeen(store)) {
            String[] lines = PaletteTrackManager.splitGestureHintForToast(
                    getString(R.string.vr_hint_screen_gesture));
            // Write SharedPreferences off the XR render thread on the palette worker (G2 residual)
            r.showNotice(lines[0], lines[1],
                    () -> postToPaletteWorker(() -> PaletteStore.markScreenGestureHintSeen(store)));
        }
    }

    /**
     * A file whose video nothing here decodes would otherwise play its sound over a black
     * screen: that is an error, named after the codec. Audio nothing decodes only gets a
     * notice, once per item, since the picture still plays. True when playback was stopped.
     */
    private boolean checkUndecodableTracks(Tracks tracks) {
        if (tracks.isEmpty() || errored) {
            return false;
        }
        List<kotlin.Pair<String, Boolean>> video = new ArrayList<>();
        List<kotlin.Pair<String, Boolean>> audio = new ArrayList<>();
        Format firstVideo = null;
        for (Tracks.Group g : tracks.getGroups()) {
            int type = g.getType();
            if (type != C.TRACK_TYPE_VIDEO && type != C.TRACK_TYPE_AUDIO) {
                continue;
            }
            for (int i = 0; i < g.length; i++) {
                Format f = g.getTrackFormat(i);
                kotlin.Pair<String, Boolean> t = new kotlin.Pair<>(f.sampleMimeType, playable(g, i));
                if (type == C.TRACK_TYPE_VIDEO) {
                    video.add(t);
                    if (firstVideo == null) {
                        firstVideo = f;
                    }
                } else {
                    audio.add(t);
                }
            }
        }
        ExoPlayer p = player;
        if (com.limelight.local.media.PlaybackFormatErrors.undecodableVideo(video) != null && p != null) {
            LimeLog.warning("depth3d: no decoder for the video (" + firstVideo.sampleMimeType + ")");
            p.setPlayWhenReady(false);
            handlePlaybackFailure(androidx.media3.exoplayer.ExoPlaybackException.createForRenderer(
                    new IllegalStateException("no decoder for " + firstVideo.sampleMimeType),
                    "video", 0, firstVideo, C.FORMAT_UNSUPPORTED_SUBTYPE, false,
                    PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED));
            return true;
        }
        String silent = com.limelight.local.media.PlaybackFormatErrors.undecodableAudio(audio);
        MediaItem item = p != null ? p.getCurrentMediaItem() : null;
        if (silent != null && item != null && item != undecodableAudioNoticed) {
            undecodableAudioNoticed = item;
            LimeLog.warning("depth3d: no decoder for any audio track (" + silent + ")");
            notice(silent.isEmpty()
                    ? getString(R.string.player_notice_audio_silent)
                    : getString(R.string.player_notice_audio_silent_named, silent), null);
        }
        return false;
    }

    private void handlePlaybackFailure(Throwable error) {
        cancelPendingRecoveryOnMain();
        cancelOffloadWatchdogOnMain();
        String srcName = pluginSession != null ? pluginSession.getSourceName() : "";
        boolean needsPermReconfirm = pluginSession != null && pluginSession.getNeedsPermissionReconfirm();
        Uri data = getIntent().getData();
        PlayerErrorUi ui = PluginPlayerSession.formatPlayerError(
                this, error, sourceKind, srcName, needsPermReconfirm,
                data != null ? data.toString() : null,
                recoveryCoordinator.hasItemEverRenderedFrame());
        errored = true;
        main.removeCallbacks(showBufferingNoticeTask);
        errorReason = ui.getReason();
        errorCanRetry = ui.getCanRetry();
        // Retrying a quality the source refuses is pointless when another one is on offer
        errorSwitchQuality = ui.getSwitchQuality() && qualitySwitcher != null && qualitySwitcher.hasOtherChoice();
        notice(errorReason, null);
        if (offloadStereoState.isOffloadInProgressOrActive()) {
            resetOffloadStereoImmediate();
        } else {
            offloadStereoState.clearStartupHold();
        }
        releasePictureHold();
        probed.countDown();
        tickBar();
    }

    private void cancelPendingRecoveryOnMain() {
        if (pendingRecoveryRunnable != null) {
            main.removeCallbacks(pendingRecoveryRunnable);
            pendingRecoveryRunnable = null;
        }
    }

    private void cancelOffloadWatchdogOnMain() {
        if (pendingOffloadWatchdog != null) {
            main.removeCallbacks(pendingOffloadWatchdog);
            pendingOffloadWatchdog = null;
        }
    }

    private void armOffloadWatchdogOnMain(final long gen, final long resumePosMs, final boolean hadPreviousSession) {
        cancelOffloadWatchdogOnMain();
        Runnable wd = () -> {
            pendingOffloadWatchdog = null;
            if (gen != offloadReqGen.get() || isDestroyedOrFinishing()) {
                return;
            }
            if (offloadStereoState.isExpectedOffloadGenConfirmed()) {
                return;
            }
            LimeLog.warning("depth3d: remote GPU offload timed out awaiting first frame (gen=" + gen + ")");
            cancelAndDismissLoadingNotice();
            prepareOffloadFallbackToLocalStream(false);
            reloadOriginalStreamForFallback(resumePosMs);
            notice("远程渲染响应超时，已回退本地推理", null);
        };
        pendingOffloadWatchdog = wd;
        main.postDelayed(wd, MidPlaybackRecoveryCoordinator.CHAIN_HARD_DEADLINE_MS);
    }

    /**
     * Prepares a remote MPEG-TS offload stream on ExoPlayer with an isolated HTTP DataSource
     * carrying ONLY the stereo server's auth token (never leaking upstream media cookies/headers).
     */
    private void prepareRemoteOffloadMediaSource(
            ExoPlayer p, String mediaId, String streamUrl, String authToken) {
        recoveryCoordinator.onNewStreamLoadGeneration();
        offloadStereoState.onOffloadMediaPrepared(mediaId);
        activeOffloadMediaId = mediaId;
        monotonicOffloadMaxRawMs = 0L;
        pendingSeekLatchTargetMs = -1L;
        p.setPlaybackParameters(new PlaybackParameters(1.0f));
        WebDav.OriginScopedHttpDataSourceFactory tsHttp = new WebDav.OriginScopedHttpDataSourceFactory()
                .setUserAgent("stagefright/1.2 (Linux;Android " + Build.VERSION.RELEASE + ")");
        Map<String, String> tokenHeaders = RemoteStereoClient.buildStreamAuthHeaders(authToken);
        if (!tokenHeaders.isEmpty()) {
            tsHttp.setDefaultRequestProperties(tokenHeaders);
        }
        MediaItem offloadItem = new MediaItem.Builder()
                .setMediaId(mediaId)
                .setUri(Uri.parse(streamUrl))
                .setMimeType(MimeTypes.VIDEO_MP2T)
                .build();
        DefaultMediaSourceFactory tsFactory = new DefaultMediaSourceFactory(
                tsHttp, com.limelight.local.audio.LocalExtractorsFactory.create());
        p.setMediaSource(tsFactory.createMediaSource(offloadItem));
        p.prepare();
    }

    /**
     * The current file's tracks are in (or it failed): the picture may show. Queued on the
     * palette's worker behind the reseed the tracks asked for, so the session has heard how the
     * picture goes up before it is let go.
     */
    private void syncPictureHold(XrRenderer r) {
        if (r != null) {
            r.setPictureHold(!pictureShapeKnown || offloadStereoState.isStartupHoldActive());
        }
    }

    private boolean shouldHoldStartupForRemote(boolean hasOffloadableStream) {
        if (!hasOffloadableStream || castId != 0 || !isCurrentSourceEligibleForRemoteOffload()) {
            return false;
        }
        PrefsStore store = globalPaletteStore;
        if (store == null) {
            return false;
        }
        GlobalPaletteSettings g = PaletteStore.readGlobal(store, com.limelight.headset.Headsets.profile());
        if (!RemoteStereoClient.isRemoteEngine(g.getRenderEngine())) {
            return false;
        }
        return !PreferenceConfiguration.normalizeOffloadHost(g.getOffloadHost()).isEmpty();
    }

    private void releasePictureHold() {
        pictureShapeKnown = true;
        postToPaletteWorker(() -> syncPictureHold(renderer));
    }

    private boolean isRefreshInFlight() {
        return refreshCoordinator != null && refreshCoordinator.isRefreshInFlight();
    }

    private PluginRefreshCoordinator createPluginRefreshCoordinator() {
        return new PluginRefreshCoordinator(new PluginRefreshCoordinator.Host() {
            @Override
            public boolean isDestroyedOrFinishing() {
                return LocalPlayerXR.this.isDestroyedOrFinishing();
            }

            @Override
            public boolean isReady() {
                return ready;
            }

            @Override
            public boolean isErrored() {
                return errored;
            }

            @Override
            public long currentPositionMs() {
                return effectivePositionMs();
            }

            @Override
            public long computeResumePositionMs() {
                return PluginPlayerLaunch.computeRetryPositionMs(effectivePositionMs(), lastKnownPositionMs, startMs);
            }

            @Override
            public boolean shouldProactiveRefresh() {
                // A quality switch replaces the stream anyway; refresh once it has settled.
                return pluginSession != null && pluginSession.shouldProactiveRefresh()
                        && (qualitySwitcher == null || !qualitySwitcher.isBusy());
            }

            @Override
            public boolean canAttemptReactiveRefresh(Integer httpCode) {
                return pluginSession != null && pluginSession.canAttemptAutoRefresh(httpCode);
            }

            @Override
            public boolean canAttemptForcedRefresh() {
                return pluginSession != null && pluginSession.canAttemptAutoRefresh(null, true);
            }

            @Override
            public void requestRefreshAsync(
                    long resumePosMs, Integer httpCode, PluginPlayerSession.RefreshCallback callback) {
                if (pluginSession != null && isCurrentPlaybackAllowedForRemote()) {
                    pluginSession.refreshAsync(resumePosMs, httpCode, wantPlay, false, callback);
                } else {
                    callback.onNoRefreshNeeded();
                }
            }

            @Override
            public void requestForcedRefreshAsync(
                    long resumePosMs, PluginPlayerSession.RefreshCallback callback) {
                if (pluginSession != null && isCurrentPlaybackAllowedForRemote()) {
                    pluginSession.refreshAsync(resumePosMs, null, wantPlay, true, callback);
                } else {
                    callback.onNoRefreshNeeded();
                }
            }

            @Override
            public void onBridgesRefreshStarted() {
                if (danmakuBridge != null) {
                    danmakuBridge.onPluginRefreshStarted();
                }
                if (subtitleBridge != null) {
                    subtitleBridge.onPluginRefreshStarted();
                }
            }

            @Override
            public void showRefreshingNotice() {
                showLoadingNotice(getString(com.limelight.R.string.plugin_player_refreshing), null);
            }

            @Override
            public void onRefreshedMediaReady(LoadedPluginMedia media, long effectiveStartMs) {
                ExoPlayer p = player;
                if (p == null || LocalPlayerXR.this.isDestroyedOrFinishing()) {
                    return;
                }
                if (media.getDurationMs() != null && media.getDurationMs() > 0L) {
                    fallbackDurationMs = media.getDurationMs();
                }
                errored = false;
                errorReason = null;
                ready = false;
                startMs = effectiveStartMs;
                SubtitleSessionManager sm = subtitleManager;
                if (sm != null) {
                    sm.bindPluginExternalSubtitles(media.getExternalSubtitles(), true);
                }
                if (qualitySwitcher != null) {
                    qualitySwitcher.onRefreshed(media.getQualities(), media.getSelectedQualityId());
                }
                if (isOffloadActiveOrFraming()) {
                    suspendOffloadForPluginSwap();
                }
                recoveryCoordinator.onNewStreamLoadGeneration();
                p.setMediaSource(media.getMediaSource());
                p.prepare();
                tickBar();
                scheduleRemoteReconnectAfterPluginSwap(effectiveStartMs);
            }

            @Override
            public void onReactiveFailure(Throwable error) {
                handlePlaybackFailure(error);
            }
        });
    }

    /** Drives the palette's 清晰度 row during plugin playback; see {@link PluginQualitySwitcher}. */
    private PluginQualitySwitcher<PreparedQualitySwitch> createQualitySwitcher() {
        return new PluginQualitySwitcher<>(new PluginQualitySwitcher.Host<PreparedQualitySwitch>() {
            @Override
            public boolean isGone() {
                return LocalPlayerXR.this.isDestroyedOrFinishing() || pluginSession == null || player == null;
            }

            @Override
            public boolean isPlaybackErrored() {
                return errored;
            }

            @Override
            public boolean canSwapNow() {
                return ready && !errored && !isRefreshInFlight();
            }

            @Override
            public long positionMs() {
                return effectivePositionMs();
            }

            @Override
            public void prepare(String qualityId, long positionMs,
                                PluginQualitySwitcher.Prepared<PreparedQualitySwitch> done) {
                PluginPlayerSession s = pluginSession;
                if (s == null) {
                    done.onResult(null, null);
                    return;
                }
                s.prepareQualitySwitchAsync(qualityId, positionMs, new PluginPlayerSession.QualitySwitchCallback() {
                    @Override
                    public void onPrepared(PreparedQualitySwitch prepared) {
                        done.onResult(prepared, null);
                    }

                    @Override
                    public void onFailed(Throwable error) {
                        done.onResult(null, error);
                    }

                    @Override
                    public void onDiscarded() {
                        // A newer load reset the switcher; the session released the stream.
                    }
                });
            }

            @Override
            public String qualityIdOf(PreparedQualitySwitch prepared) {
                return prepared.getQualityId();
            }

            @Override
            public List<QualityOption> qualitiesOf(PreparedQualitySwitch prepared) {
                return prepared.getMedia().getQualities();
            }

            @Override
            public long swapTo(PreparedQualitySwitch prepared) {
                long pos = effectivePositionMs();
                swapPluginMedia(prepared.getMedia(), pos, true);
                return pos;
            }

            @Override
            public boolean commit(PreparedQualitySwitch prepared) {
                PluginPlayerSession s = pluginSession;
                boolean committed = s != null && s.commitQualitySwitch(prepared, effectivePositionMs(), effectiveDurationMs(), playing());
                if (committed) {
                    scheduleRemoteReconnectAfterPluginSwap(effectivePositionMs());
                }
                return committed;
            }

            @Override
            public void abandon(PreparedQualitySwitch prepared, long positionMs) {
                PluginPlayerSession s = pluginSession;
                if (s != null) {
                    s.abandonQualitySwitch(prepared, positionMs);
                }
                if (offloadStereoState.clearStartupHold()) {
                    syncPictureHold(renderer);
                }
            }

            @Override
            public void reloadWith(String qualityId) {
                reloadPlugin(qualityId);
            }

            @Override
            public void rollBack(long positionMs, PluginQualitySwitcher.RollbackCallback callback) {
                PluginPlayerSession s = pluginSession;
                if (s == null) {
                    callback.onFailed(new SourceUnsupportedException("当前没有正在播放的内容。"));
                    return;
                }
                s.rebuildCommittedAsync(positionMs, wantPlay, new PluginPlayerSession.LoadCallback() {
                    @Override
                    public void onLoaded(LoadedPluginMedia media) {
                        if (callback.isCurrent()) {
                            swapPluginMedia(media, positionMs, true);
                            scheduleRemoteReconnectAfterPluginSwap(positionMs);
                        }
                    }

                    @Override
                    public void onFailed(Throwable error) {
                        if (offloadStereoState.clearStartupHold()) {
                            syncPictureHold(renderer);
                        }
                        callback.onFailed(error);
                    }

                    @Override
                    public void onDiscarded() {
                        // A newer load replaced the item; the rollback is no longer current.
                    }
                });
            }

            @Override
            public void failPlayback(Throwable error) {
                handlePlaybackFailure(error);
            }

            @Override
            public String describeError(Throwable error) {
                String srcName = pluginSession != null ? pluginSession.getSourceName() : "";
                return PluginPlayerSession.formatPlayerError(
                        LocalPlayerXR.this, error, sourceKind, srcName, false).getReason();
            }

            @Override
            public void showNotice(String text, String more) {
                notice(text, more);
            }

            @Override
            public void publishLoading() {
                postToPaletteWorker(() -> {
                    if (palette != null) {
                        palette.clearQualityOptions();
                        redrawPaletteIfAttachedOnWorker();
                    }
                });
            }

            @Override
            public void publishUnavailable() {
                postToPaletteWorker(() -> {
                    if (palette != null) {
                        palette.setQualityUnavailable();
                        redrawPaletteIfAttachedOnWorker();
                    }
                });
            }

            @Override
            public void publishApplying(String qualityId) {
                postToPaletteWorker(() -> {
                    if (palette != null) {
                        palette.onQualityApplying(qualityId);
                        redrawPaletteIfAttachedOnWorker();
                    }
                });
            }

            @Override
            public void publishOptions(List<PaletteQualityOption> options, String activeId, String defaultId) {
                postToPaletteWorker(() -> {
                    if (palette != null) {
                        palette.setQualityOptions(options, activeId, defaultId);
                        redrawPaletteIfAttachedOnWorker();
                    }
                });
            }

            @Override
            public void publishSettled(String requestedId, String activeId, List<PaletteQualityOption> options) {
                postToPaletteWorker(() -> {
                    if (palette != null) {
                        palette.onQualitySettled(requestedId, activeId, options);
                        redrawPaletteIfAttachedOnWorker();
                    }
                });
            }

            @Override
            public void postDelayed(Runnable task, long delayMs) {
                main.postDelayed(task, delayMs);
            }

            @Override
            public void removeCallbacks(Runnable task) {
                main.removeCallbacks(task);
            }
        }, buildPaletteStrings());
    }

    private void redrawPaletteIfAttachedOnWorker() {
        XrRenderer xr = renderer;
        if (xr != null) {
            redrawPaletteOnWorker(xr);
        }
    }

    /**
     * Replaces the playing plugin stream with another quality of the same item (or the
     * previous quality after a failed switch). Position, play/pause, subtitles, danmaku
     * and 3D settings carry over; the saved subtitle/audio choice is applied again once
     * the new stream's tracks are known.
     */
    private void swapPluginMedia(LoadedPluginMedia media, long positionMs) {
        swapPluginMedia(media, positionMs, false);
    }

    private void swapPluginMedia(LoadedPluginMedia media, long positionMs, boolean holdForRemoteReconnect) {
        ExoPlayer p = player;
        if (p == null || isDestroyedOrFinishing()) {
            return;
        }
        if (isOffloadActiveOrFraming()) {
            if (holdForRemoteReconnect) {
                suspendOffloadForPluginSwap();
            } else {
                prepareOffloadFallbackToLocalStream(false);
            }
        }
        if (media.getDurationMs() != null && media.getDurationMs() > 0L) {
            fallbackDurationMs = media.getDurationMs();
        }
        if (danmakuBridge != null) {
            danmakuBridge.onPluginRefreshStarted();
        }
        if (subtitleBridge != null) {
            subtitleBridge.onPluginRefreshStarted();
        }
        errored = false;
        errorReason = null;
        ready = false;
        // Not a new item: READY skips the start-of-playback cues, and the session keeps
        // its shape (a relaunch would lose the in-memory choice)
        qualitySwapPending = true;
        checkShape = false;
        startMs = 0;
        if (positionMs > 0) {
            lastKnownPositionMs = positionMs;
        }
        SubtitleSessionManager sm = subtitleManager;
        if (sm != null) {
            sm.bindPluginExternalSubtitles(media.getExternalSubtitles(), true);
        }
        postToPaletteWorker(() -> {
            savedSubOverrideApplied = false;
            savedAudOverrideApplied = false;
        });
        recoveryCoordinator.onNewStreamLoadGeneration();
        pendingSeekLatchTargetMs = -1L;
        p.setPlaybackParameters(new PlaybackParameters(speedController.getActiveSpeed()));
        if (media.isLive()) {
            p.setMediaSource(media.getMediaSource());
        } else {
            p.setMediaSource(media.getMediaSource(), positionMs);
        }
        p.prepare();
        tickBar();
        if (holdForRemoteReconnect && shouldHoldStartupForRemote(true)) {
            offloadStereoState.armStartupHold();
            syncPictureHold(renderer);
        }
    }

    /**
     * Re-opens the remote GPU stereo offload session on the newly committed plugin stream
     * (carrying current VSR, VFI, and inpaint params) after a quality switch, rollback, or refresh.
     */
    private void scheduleRemoteReconnectAfterPluginSwap(long resumePosMs) {
        final long safePos = Math.max(0L, resumePosMs);
        if (shouldHoldStartupForRemote(true)) {
            offloadStereoState.armStartupHold();
            syncPictureHold(renderer);
        }
        postToPaletteWorker(() -> {
            boolean eligible = isCurrentSourceEligibleForRemoteOffload();
            if (palette != null && RemoteOffloadReconnectPolicy.shouldReconnectAfterPluginSwap(
                    true,
                    eligible,
                    palette.getGlobal().getRenderEngine(),
                    palette.getGlobal().getOffloadHost())) {
                GlobalPaletteSettings g = palette.getGlobal();
                int audioIdx = resolveOffloadAudioTrackIndex(
                        palette.getSelectedAudioTrack(), palette.getAudioTracks());
                startOrRestartOffloadSessionOnWorker(
                        g.getRenderEngine(),
                        g.getOffloadHost(),
                        RemoteStereoClient.DEFAULT_CODEC,
                        audioIdx,
                        safePos,
                        RemoteStereoClient.engineDisplayLabel(g.getRenderEngine()));
            } else if (offloadStereoState.clearStartupHold()) {
                syncPictureHold(renderer);
            }
        });
    }

    private void retryCurrentPlayback() {
        ExoPlayer p = player;
        if (p == null) {
            return;
        }
        cancelPendingRecoveryOnMain();
        cancelOffloadWatchdogOnMain();
        recoveryCoordinator.onUserExplicitRetry();
        long resumePos = PluginPlayerLaunch.computeRetryPositionMs(effectivePositionMs(), lastKnownPositionMs, startMs);
        if (PluginHostGuards.isPluginSource(sourceKind)) {
            // The quality kept for the item being retried: none when that item never loaded
            PluginLaunchArgs parsed = PluginPlayerLaunch.parseIntent(getIntent());
            reloadPlugin(qualitySwitcher != null && parsed != null
                    ? qualitySwitcher.qualityForRetry(parsed.getItemId()) : null);
        } else {
            if (sourceKind == SourceKind.SMB) {
                SmbClientPool.onUserRetry(); // the user asked again: a refused login may be tried once more
            }
            recoveryCoordinator.onNewStreamLoadGeneration();
            startMs = resumePos;
            lastKnownPositionMs = resumePos;
            errored = false;
            errorReason = null;
            wantPlay = true;
            if (resumePos > 0) {
                p.seekTo(resumePos);
            }
            p.prepare();
            if (ready && surfaceSet) {
                p.setPlayWhenReady(true);
            }
        }
        tickBar();
    }

    /** Loads the plugin item of the current intent again at the live position, asking for [quality] (null: the plugin's choice). */
    private void reloadPlugin(String quality) {
        long resumePos = PluginPlayerLaunch.computeRetryPositionMs(effectivePositionMs(), lastKnownPositionMs, startMs);
        PluginLaunchArgs parsed = PluginPlayerLaunch.parseIntent(getIntent());
        loadPlugin(parsed != null ? PluginPlayerLaunch.withResumePosition(parsed, resumePos) : null, quality);
    }

    /** Error strip, source refused this quality: open the palette on the 清晰度 row (a choice there reloads). */
    private void openQualityRow() {
        XrRenderer xr = renderer;
        if (xr == null) {
            // No palette to choose in: load the item again with the next quality on offer.
            String next = qualitySwitcher != null ? qualitySwitcher.nextChoice() : null;
            if (next != null) {
                qualitySwitcher.request(next);
            } else {
                retryCurrentPlayback();
            }
            return;
        }
        postToPaletteWorker(() -> {
            if (palette != null && palette.showQualityRow().getChanged()) {
                redrawPaletteIfAttachedOnWorker();
            }
        });
        hudVisibility.onExplicitPanelOpened();
        if (!paletteOpenUi) {
            // Opens only: the bar's own palette button toggles a palette pinned in front
            xr.openPaletteFromBar();
        }
        xr.playClickSound();
    }

    private final Player.Listener events = new Player.Listener() {
        @Override
        public void onMediaItemTransition(MediaItem mediaItem, int reason) {
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
                    && castId == 0 && episodeQueue.getHasNext()) {
                onAutoTransitionToNextEpisode();
            }
        }

        @Override
        public void onTimelineChanged(Timeline timeline, int reason) {
            ExoPlayer p = player;
            if (p != null && alignRenderersFactory != null) {
                alignRenderersFactory.setLiveStream(p.isCurrentMediaItemLive());
            }
        }

        @Override
        public void onRenderedFirstFrame() {
            cancelAndDismissLoadingNotice();
            commitPendingOffloadStereoTransition();
            if (pluginLoadPending || offloadSeekInFlight) {
                return;
            }
            ExoPlayer p = player;
            MediaItem curItem = p != null ? p.getCurrentMediaItem() : null;
            String curMediaId = curItem != null ? curItem.mediaId : null;
            if (isOffloadActiveOrFraming()) {
                if (offloadStereoState.isExpectedOffloadGenConfirmed()) {
                    cancelOffloadWatchdogOnMain();
                    recoveryCoordinator.onRenderedFirstFrameForGen(recoveryCoordinator.currentStreamGen());
                }
            } else if (!OffloadStereoTransitionState.isOffloadMediaId(curMediaId)) {
                cancelOffloadWatchdogOnMain();
                recoveryCoordinator.onRenderedFirstFrameForGen(recoveryCoordinator.currentStreamGen());
            }
        }

        @Override
        public void onPlaybackStateChanged(int state) {
            ExoPlayer p = player;
            if (p == null) {
                return;
            }
            if (alignRenderersFactory != null) {
                alignRenderersFactory.setLiveStream(p.isCurrentMediaItemLive());
            }
            audioRetry.onPlaybackStateChanged(state);
            if (state == Player.STATE_READY) {
                cancelAndDismissLoadingNotice();
                MediaItem curItem = p.getCurrentMediaItem();
                applyOffloadCommitResult(offloadStereoState.onPlaybackStateChanged(
                        state, curItem != null ? curItem.mediaId : null));
                if (isOffloadActiveOrFraming() && offloadStereoState.isExpectedOffloadGenConfirmed()) {
                    cancelOffloadWatchdogOnMain();
                    recoveryCoordinator.onRenderedFirstFrameForGen(recoveryCoordinator.currentStreamGen());
                }
            }
            if (state == Player.STATE_READY && !ready) {
                ready = true;
                final boolean afterSwap = qualitySwapPending;
                qualitySwapPending = false;
                if (pluginSession != null) {
                    pluginSession.markPlaybackReady();
                }
                if (activeOffloadSessionId == null && duration() > 0L) {
                    offloadSourceDurationMs = duration();
                }
                long d = effectiveDurationMs();
                long resolvedStartMs;
                if (activeOffloadSessionId != null && !activeOffloadSessionId.isEmpty()) {
                    // Remote offload stream already started at offloadBaseStartMs; never seek non-seekable TS.
                    resolvedStartMs = effectivePositionMs();
                } else {
                    // Kazumi resumedNearEnd guard: restart from 0 if resumed in final 5s
                    resolvedStartMs = episodeQueue.resolveStartPositionMs(startMs, d);
                    if (resolvedStartMs > 0L) {
                        p.seekTo(resolvedStartMs);
                    } else {
                        resolvedStartMs = effectivePositionMs();
                    }
                }
                if (surfaceSet) {
                    XrRenderer xrReady = renderer;
                    if (xrReady != null && !afterSwap) {
                        xrReady.notifyPalettePlaybackStart();
                        hudVisibility.onStartupDebut();
                    }
                    if (!afterSwap && !showImmersiveNotice(renderer)) {
                        tryShowFirstTimeGestureHint(renderer);
                    }
                    p.setPlayWhenReady(wantPlay);
                    if (wantPlay && PluginHostGuards.isPluginSource(sourceKind) && pluginSession != null) {
                        pluginSession.reportStartAsync(effectivePositionMs(), effectiveDurationMs());
                    }
                }
                if (danmakuBridge != null) {
                    float spd = p.getPlaybackParameters().speed;
                    boolean actuallyPlaying = surfaceSet && wantPlay && !errored;
                    danmakuBridge.onPlayerReady(resolvedStartMs, actuallyPlaying, spd);
                }
                if (subtitleBridge != null) {
                    float spd = p.getPlaybackParameters().speed;
                    boolean actuallyPlaying = surfaceSet && wantPlay && !errored;
                    subtitleBridge.onPlayerReady(resolvedStartMs, actuallyPlaying, spd);
                }
                if (qualitySwitcher != null) {
                    qualitySwitcher.onPlayerReady();
                }
            } else if (state == Player.STATE_BUFFERING && ready && !audioRetry.isQuiet()
                    && (PluginHostGuards.isPluginSource(sourceKind) || isHttp(getIntent().getData())
                            || SmbDataSource.Companion.isSmb(getIntent().getData()))) {
                main.removeCallbacks(showBufferingNoticeTask);
                if (wantPlay && !errored) {
                    main.postDelayed(showBufferingNoticeTask, BUFFERING_NOTICE_DELAY_MS);
                }
            } else if (state == Player.STATE_ENDED) {
                main.removeCallbacks(showBufferingNoticeTask);
                if (isOffloadActiveOrFraming()) {
                    if (offloadSeekInFlight) {
                        // Stale outgoing TS stream ended during an in-flight seek: retire silently.
                        return;
                    }
                    long curPos = effectivePositionMs();
                    long curDur = effectiveDurationMs();
                    boolean cleanTail = recoveryCoordinator.shouldTreatRemoteEndAsCleanFinish(
                            recoveryCoordinator.currentStreamGen(),
                            true,
                            p.isCurrentMediaItemLive(),
                            false,
                            curPos,
                            curDur,
                            true);
                    if (!cleanTail) {
                        // Premature remote TS termination mid-movie: recover instead of falsely finishing!
                        PlaybackException premature = new PlaybackException(
                                "Remote offload stream ended prematurely",
                                null,
                                PlaybackException.ERROR_CODE_IO_UNSPECIFIED);
                        events.onPlayerError(premature);
                        return;
                    }
                }
                if (completePlaybackIdempotently()) {
                    return;
                }
            }
            if (danmakuBridge != null && ready) {
                danmakuBridge.onPlaybackUpdate(
                        effectivePositionMs(), state, p.getPlayWhenReady(), errored, p.getPlaybackParameters().speed);
            }
            if (subtitleBridge != null && ready) {
                subtitleBridge.onPlaybackUpdate(
                        effectivePositionMs(), state, p.getPlayWhenReady(), errored, p.getPlaybackParameters().speed);
            }
            tickBar();
        }

        @Override
        public void onIsPlayingChanged(boolean isPlaying) {
            ExoPlayer p = player;
            if (isPlaying) {
                cancelAndDismissLoadingNotice();
            }
            // Always forward playback pause state to depth post-processing (static-overlay
            // detector) and cinema house-lights ritual (1.8s dim on play, lift on pause).
            XrRenderer r = renderer;
            DepthPlaybackSignals.dispatchPlayingChanged(r, isPlaying);
            if (r != null) {
                r.setHouseLightsPlaying(isPlaying);
            }
            if (danmakuBridge != null && p != null) {
                danmakuBridge.onPlaybackUpdate(
                        effectivePositionMs(), p.getPlaybackState(), p.getPlayWhenReady(), errored,
                        p.getPlaybackParameters().speed);
            }
            if (subtitleBridge != null && p != null) {
                subtitleBridge.onPlaybackUpdate(
                        effectivePositionMs(), p.getPlaybackState(), p.getPlayWhenReady(), errored,
                        p.getPlaybackParameters().speed);
            }
            if (!PluginHostGuards.isPluginSource(sourceKind) || pluginSession == null || !ready) {
                return;
            }
            if (p == null) {
                return;
            }
            if (isPlaying) {
                pluginSession.reportStartAsync(effectivePositionMs(), effectiveDurationMs());
            } else if (p.getPlaybackState() != Player.STATE_ENDED && !errored && !isRefreshInFlight()) {
                pluginSession.reportPauseAsync(effectivePositionMs(), effectiveDurationMs());
            }
        }

        @Override
        public void onPositionDiscontinuity(Player.PositionInfo oldPosition,
                                            Player.PositionInfo newPosition,
                                            int reason) {
            boolean isSeekOrTransition = reason == Player.DISCONTINUITY_REASON_SEEK
                    || reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT
                    || reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION;
            if (isSeekOrTransition) {
                long latched = pendingSeekLatchTargetMs;
                if (latched >= 0L && Math.abs(newPosition.positionMs - latched) <= 5_000L) {
                    pendingSeekLatchTargetMs = -1L;
                }
            }
            // Always notify depth post-processing of seeks/transitions regardless of
            // whether per-frame depth alignment is enabled.
            DepthPlaybackSignals.dispatchDiscontinuity(renderer, isSeekOrTransition);
        }

        @Override
        public void onCues(CueGroup cueGroup) {
            SubtitleSessionManager sm = subtitleManager;
            if (sm != null) {
                sm.onEmbeddedCues(cueGroup);
            }
        }

        @Override
        public void onTracksChanged(Tracks tracks) {
            latestTracks = tracks;
            updatePaletteTracksFromExo(tracks);
            if (checkUndecodableTracks(tracks)) {
                releasePictureHold();
                return;
            }
            Format vf = videoFormat(tracks);
            if (vf != null) {
                notifyVideoHdrFormat(vf);
                // Never feed remote Full-SBS stream tracks into SourceShapeTracker
                if (!isOffloadActiveOrFraming()) {
                    noteContainerShape(vf);
                }
            }
            if (!tracks.isEmpty()) {
                releasePictureHold();
            }
            if (tracks.isEmpty() || probed.getCount() == 0) {
                return;
            }
            Format f = vf;
            if (f != null && f.width > 0 && f.height > 0) {
                boolean turned = f.rotationDegrees == 90 || f.rotationDegrees == 270;
                probeW = turned ? f.height : f.width;
                probeH = turned ? f.width : f.height;
                probeFps = f.frameRate;
            }
            probed.countDown();
        }

        @Override
        public void onVideoSizeChanged(VideoSize size) {
            if (size.width > 0 && size.height > 0) {
                ExoPlayer p = player;
                MediaItem curItem = p != null ? p.getCurrentMediaItem() : null;
                int pbState = p != null ? p.getPlaybackState() : Player.STATE_IDLE;
                if (offloadStereoState.shouldDispatchVideoSizeNow(
                        size.width, size.height,
                        curItem != null ? curItem.mediaId : null,
                        pbState)) {
                    DepthPlaybackSignals.dispatchVideoSizeChanged(renderer, size.width, size.height);
                }
                if (sessionW <= 0 || sessionH <= 0) {
                    sessionW = size.width;
                    sessionH = size.height;
                }
                final int resolvedW = sessionW;
                final int resolvedH = sessionH;
                updateTransportBarAspect();
                postToPaletteWorker(() -> {
                    if (palette != null) {
                        palette.setDecodedResolution(resolvedW, resolvedH);
                        redrawPaletteIfAttachedOnWorker();
                    }
                    syncSubtitleContextOnWorker();
                });
            }
            if (offloadStereoState.isOffloadInProgressOrActive() || activeOffloadSessionId != null) {
                checkShape = false;
                return;
            }
            if (!checkShape || size.width <= 0 || size.height <= 0 || sessionW <= 0 || sessionH <= 0) {
                return;
            }
            checkShape = false;
            StereoSourceFormat known = PaletteTrackManager.resolveInitialSourceFormat(
                    savedVideoSourceOverride, sourceShape.current().getFormat());
            boolean round = activeSourceFormatUi.isImmersive() || known.isImmersive();
            if (relaunchForSize(size.width, size.height, sessionW, sessionH, round,
                    getIntent().getBooleanExtra(EXTRA_RELAUNCHED, false))) {
                relaunch();
            }
        }

        @Override
        public void onPlayerError(PlaybackException e) {
            if (pluginLoadPending) {
                // The stopped stream of the item being replaced: nothing of it is shown any more.
                LimeLog.info("depth3d: ignored a player error of the stream a plugin load replaces");
                return;
            }
            boolean wasOffload = isOffloadActiveOrFraming();
            if (wasOffload && offloadSeekInFlight) {
                // Stale outgoing remote TS stream errored while seek is already switching streams.
                LimeLog.info("depth3d: retired stale remote offload error during in-flight seek");
                return;
            }
            long curPos = effectivePositionMs();
            if (curPos > 0) {
                lastKnownPositionMs = curPos;
            }
            if (tryFallbackOffloadHevcToH264(e, curPos)) {
                recoveryCoordinator.recordExternalRecoveryAction();
                return;
            }
            if (retryAudioWithFfmpeg(e)) {
                recoveryCoordinator.recordExternalRecoveryAction();
                return;
            }
            boolean isPlugin = PluginHostGuards.isPluginSource(sourceKind) && pluginSession != null;
            if (isPlugin && qualitySwitcher != null && qualitySwitcher.onPlayerError(e)) {
                recoveryCoordinator.recordExternalRecoveryAction();
                return;
            }
            Integer httpCode = PluginPlayerSession.extractHttpStatusCode(e);
            if (isPlugin && (httpCode != null && (httpCode == 401 || httpCode == 403 || httpCode == 410))) {
                if (wasOffload) {
                    prepareOffloadFallbackToLocalStream(false);
                }
                if (refreshCoordinator != null && refreshCoordinator.tryTriggerReactiveRefresh(httpCode, e)) {
                    recoveryCoordinator.recordExternalRecoveryAction();
                    return;
                }
            }

            ExoPlayer p = player;
            boolean isLive = p != null && p.isCurrentMediaItemLive();
            boolean isCleanEof = hasCauseOfType(e, java.io.EOFException.class)
                    && (e.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED
                        || e.errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED);
            boolean isTrueUnsupported = MidPlaybackRecoveryCoordinator.isTrueUnsupportedOrLocalPermissionError(e.errorCode);
            long errorStreamGen = recoveryCoordinator.currentStreamGen();
            if (wasOffload) {
                MediaItem curItem = p != null ? p.getCurrentMediaItem() : null;
                long itemOffloadGen = OffloadStereoTransitionState.parseOffloadMediaGen(
                        curItem != null ? curItem.mediaId : null);
                if (itemOffloadGen > 0L && itemOffloadGen != offloadReqGen.get()) {
                    errorStreamGen = Math.max(0L, errorStreamGen - 1L);
                }
            }
            MidPlaybackRecoveryCoordinator.Decision decision = recoveryCoordinator.evaluateError(
                    new MidPlaybackRecoveryCoordinator.ErrorContext(
                            errorStreamGen,
                            isDestroyedOrFinishing() || playbackPrivacyBlocked,
                            isPlugin,
                            wasOffload,
                            isLive,
                            offloadSeekInFlight,
                            e.errorCode,
                            httpCode,
                            false,
                            isTrueUnsupported,
                            curPos,
                            effectiveDurationMs(),
                            isCleanEof));

            switch (decision.getKind()) {
                case IGNORE:
                case RETIRE_STALE_SEEK:
                    return;
                case CLEAN_TAIL_FINISH:
                    completePlaybackIdempotently();
                    return;
                case RETRY_IN_PLACE: {
                    final long resumePos = decision.getResumePositionMs();
                    final long targetGen = recoveryCoordinator.currentStreamGen();
                    notice(getString(R.string.recovery_reconnecting), null);
                    cancelPendingRecoveryOnMain();
                    Runnable task = () -> {
                        pendingRecoveryRunnable = null;
                        if (isDestroyedOrFinishing() || playbackPrivacyBlocked
                                || targetGen != recoveryCoordinator.currentStreamGen()) {
                            return;
                        }
                        ExoPlayer ep = player;
                        if (ep == null) return;
                        recoveryCoordinator.onNewStreamLoadGeneration();
                        startMs = resumePos;
                        lastKnownPositionMs = resumePos;
                        if (resumePos > 0L && !ep.isCurrentMediaItemLive()) {
                            ep.seekTo(resumePos);
                        }
                        ep.prepare();
                        if (surfaceSet) {
                            ep.setPlayWhenReady(wantPlay);
                        }
                        tickBar();
                    };
                    pendingRecoveryRunnable = task;
                    main.postDelayed(task, decision.getDelayMs());
                    return;
                }
                case PLUGIN_FORCE_REFRESH:
                    if (wasOffload) {
                        prepareOffloadFallbackToLocalStream(false);
                    }
                    if (refreshCoordinator != null && refreshCoordinator.tryTriggerForcedMidPlaybackRefresh(e)) {
                        return;
                    }
                    break;
                case REMOTE_RECONNECT: {
                    final long resumePos = decision.getResumePositionMs();
                    final long targetGen = recoveryCoordinator.currentStreamGen();
                    notice(getString(R.string.recovery_reconnecting), null);
                    cancelPendingRecoveryOnMain();
                    Runnable task = () -> {
                        pendingRecoveryRunnable = null;
                        if (isDestroyedOrFinishing() || playbackPrivacyBlocked
                                || targetGen != recoveryCoordinator.currentStreamGen()) {
                            return;
                        }
                        final String engine = activeRenderEngine;
                        final String host = activeOffloadHost;
                        final String codec = activeOffloadCodec;
                        final int audioIdx = activeOffloadAudioTrackIndex;
                        postToPaletteWorker(() -> startOrRestartOffloadSessionOnWorker(
                                engine, host, codec, audioIdx, resumePos, "重连远程渲染"));
                    };
                    pendingRecoveryRunnable = task;
                    main.postDelayed(task, decision.getDelayMs());
                    return;
                }
                case FALLBACK_TO_ORIGINAL_STREAM:
                    notice(getString(R.string.recovery_fallback_local), null);
                    prepareOffloadFallbackToLocalStream(false);
                    reloadOriginalStreamForFallback(decision.getResumePositionMs());
                    return;
                case FAIL_TO_UI:
                default:
                    break;
            }

            if (isPlugin && refreshCoordinator != null && refreshCoordinator.tryTriggerReactiveRefresh(httpCode, e)) {
                return;
            }
            if (wasOffload) {
                prepareOffloadFallbackToLocalStream(true);
            }
            LimeLog.warning("depth3d: playback error (" + e.getErrorCodeName() + "): " + e);
            handlePlaybackFailure(e);
        }
    };

    private static boolean hasCauseOfType(Throwable t, Class<? extends Throwable> cls) {
        Throwable cur = t;
        int depth = 0;
        while (cur != null && depth < 12) {
            if (cls.isInstance(cur)) return true;
            cur = cur.getCause();
            depth++;
        }
        return false;
    }

    /** Idempotent completion handler: fires reportFinish & next-episode advance at most once per item. */
    private boolean completePlaybackIdempotently() {
        if (!recoveryCoordinator.tryLatchFinish()) {
            return false;
        }
        cancelPendingRecoveryOnMain();
        cancelOffloadWatchdogOnMain();
        saveProgress();
        qualitySwapPending = false;
        if (qualitySwitcher != null) {
            qualitySwitcher.onPlaybackEnded();
        }
        if (PluginHostGuards.isPluginSource(sourceKind) && pluginSession != null) {
            long d = effectiveDurationMs();
            pluginSession.reportFinishAsync(d > 0 ? d : effectivePositionMs(), d);
        }
        if (castId == 0 && episodeQueue.getHasNext()) {
            PlaybackQueueItem nextEp = episodeQueue.advanceToNext();
            if (nextEp != null) {
                switchToQueueItem(nextEp);
                return true;
            }
        }
        return false;
    }

    /**
     * Reloads the real underlying plugin or direct stream at [resumePosMs] after a remote GPU
     * session fails, keeping local playback active and never auto-reconnecting to the broken host.
     */
    private void reloadOriginalStreamForFallback(final long resumePosMs) {
        checkShape = false;
        final long safePos = Math.max(0L, resumePosMs);
        final PluginPlayerSession ps = PluginHostGuards.isPluginSource(sourceKind) ? pluginSession : null;
        if (ps != null) {
            if (!isCurrentPlaybackAllowedForRemote()) {
                resetOffloadStereoImmediate();
                return;
            }
            ps.rebuildCommittedAsync(safePos, wantPlay, new PluginPlayerSession.LoadCallback() {
                @Override
                public void onLoaded(LoadedPluginMedia media) {
                    swapPluginMedia(media, safePos);
                }

                @Override
                public void onFailed(Throwable error) {
                    resetOffloadStereoImmediate();
                    handlePlaybackFailure(error);
                }

                @Override
                public void onDiscarded() {}
            });
            return;
        }
        ExoPlayer p = player;
        String origUrl = activeDirectStreamUrl;
        if (p != null && origUrl != null && !origUrl.isEmpty()) {
            if (http != null) {
                http.setDefaultRequestProperties(activeDirectStreamHeaders);
            }
            recoveryCoordinator.onNewStreamLoadGeneration();
            MediaItem.Builder mb = new MediaItem.Builder().setUri(Uri.parse(origUrl));
            String mime = getIntent().getStringExtra(EXTRA_MIME);
            if (mime != null) {
                mb.setMimeType(mime);
            }
            p.setMediaItem(mb.build(), safePos);
            p.prepare();
            p.setPlayWhenReady(wantPlay);
            tickBar();
        } else {
            resetOffloadStereoImmediate();
            handlePlaybackFailure(new PlaybackException(
                    "No fallback original stream available",
                    null,
                    PlaybackException.ERROR_CODE_IO_UNSPECIFIED));
        }
    }

    private boolean isOffloadActiveOrFraming() {
        return offloadStereoState.isOffloadInProgressOrActive()
                || (activeOffloadSessionId != null && !activeOffloadSessionId.isEmpty());
    }

    private void resetOffloadStereoImmediate() {
        offloadStereoState.resetImmediate();
        activeSourceFormatUi = StereoSourceFormat.AUTO;
        XrRenderer r = renderer;
        if (r != null) {
            r.setStereoSourceFormat(XrShared.STEREO_SRC_AUTO);
            syncPictureHold(r);
        }
    }

    /**
     * Tears down the previous remote GPU offload session before a plugin quality switch,
     * rollback, or URL refresh WITHOUT resetting activeRenderEngine or palette.global.renderEngine
     * to LOCAL, so scheduleRemoteReconnectAfterPluginSwap can cleanly reconnect on the new stream.
     */
    private void suspendOffloadForPluginSwap() {
        teardownOffloadSessionAsync(false);
        offloadStereoState.beginReturningToLocal();
        syncPictureHold(renderer);
    }

    private void prepareOffloadFallbackToLocalStream(boolean resetStereoImmediate) {
        teardownOffloadSessionAsync(resetStereoImmediate);
        activeRenderEngine = PreferenceConfiguration.VR_RENDER_ENGINE_LOCAL;
        if (!resetStereoImmediate) {
            offloadStereoState.beginReturningToLocal();
            syncPictureHold(renderer);
        }
        postToPaletteWorker(() -> {
            if (palette != null) {
                palette.setRenderEngine(PreferenceConfiguration.VR_RENDER_ENGINE_LOCAL);
                XrRenderer xr = renderer;
                if (xr != null) redrawPaletteOnWorker(xr);
            }
        });
    }

    private boolean tryFallbackOffloadHevcToH264(PlaybackException e, long resumePosMs) {
        if (!isCurrentSourceEligibleForRemoteOffload()) {
            return false;
        }
        String sid = activeOffloadSessionId;
        if (sid == null || sid.isEmpty()) {
            return false;
        }
        String rendererMime = null;
        if (e instanceof androidx.media3.exoplayer.ExoPlaybackException) {
            Format rf = ((androidx.media3.exoplayer.ExoPlaybackException) e).rendererFormat;
            if (rf != null) {
                rendererMime = rf.sampleMimeType;
            }
        }
        if (!RemoteStereoClient.shouldFallbackHevcToH264(
                e.errorCode, activeOffloadCodec, offloadHevcFallbackUsed, rendererMime)) {
            return false;
        }
        offloadHevcFallbackUsed = true;
        final String engine = activeRenderEngine;
        final String host = activeOffloadHost;
        final int audioIdx = activeOffloadAudioTrackIndex;
        final long startAtMs = Math.max(0L, resumePosMs);
        LimeLog.warning("depth3d: remote HEVC decode failed (" + e.getErrorCodeName()
                + "), automatically falling back to H.264 at " + startAtMs + "ms");
        notice("HEVC 解码异常，已自动回退 H.264", null);
        postToPaletteWorker(() -> startOrRestartOffloadSessionOnWorker(
                engine, host, RemoteStereoClient.CODEC_H264, audioIdx, startAtMs, "H.264 兼容回退"));
        return true;
    }

    // A headset audio decoder that failed on a format FFmpeg decodes: FFmpeg gets the track, at
    // the same place, with no error shown and no 「缓冲中」 (once per format and item, see
    // PlatformAudioDecoders and PlatformAudioRetry)
    private boolean retryAudioWithFfmpeg(PlaybackException e) {
        ExoPlayer p = player;
        Format format = p != null ? audioRetry.onPlayerError(e) : null;
        if (format == null) {
            return false;
        }
        LimeLog.warning("depth3d: the headset's " + format.sampleMimeType + " decoder failed ("
                + e.getErrorCodeName() + ": " + e.getCause() + "), playing that audio with FFmpeg");
        p.seekTo(position());
        p.prepare();
        return true;
    }

    private static Format videoFormat(Tracks tracks) {
        Format any = null;
        for (Tracks.Group g : tracks.getGroups()) {
            if (g.getType() != C.TRACK_TYPE_VIDEO) {
                continue;
            }
            for (int i = 0; i < g.length; i++) {
                if (g.isTrackSelected(i)) {
                    return g.getTrackFormat(i);
                }
                if (any == null) {
                    any = g.getTrackFormat(i);
                }
            }
        }
        return any;
    }

    // ---- Privacy & remote offload vs immersive circuit-breaker helpers ----

    private boolean isCurrentPlaybackAllowedForRemote() {
        if (playbackPrivacyBlocked) {
            return false;
        }
        return PrivacyLaunchGate.isIntentAllowedNow(this, getIntent());
    }

    private void onPrivacyStateChangedOnMain() {
        if (isDestroyedOrFinishing()) {
            return;
        }
        if (!PrivacyLaunchGate.isIntentAllowedNow(this, getIntent())) {
            playbackPrivacyBlocked = true;
            ExoPlayer p = player;
            if (p != null) {
                p.setPlayWhenReady(false);
            }
            teardownOffloadSessionAsync(true);
            LimeLog.info("depth3d: privacy: active playback source became excluded; closing player");
            finish();
        }
    }

    /**
     * Single canonical guard for every remote stereo offload entrypoint: only flat 2D AUTO sources
     * stream through the remote Full-SBS pipeline; VR180/360 and native SBS/OU never do.
     */
    private boolean isCurrentSourceEligibleForRemoteOffload() {
        PaletteController pc = palette;
        StereoSourceFormat fmt = pc != null ? pc.getEffectiveSourceFormat() : activeSourceFormatUi;
        return fmt == StereoSourceFormat.AUTO;
    }

    /**
     * Immediately invalidates any in-flight remote HTTP start/seek request (via offloadReqGen) even
     * before a sessionId exists, and if an active remote stream is playing, tears it down and reloads
     * the original source at effectivePositionMs() while holding SBS until original first frame.
     * Preserves the user's saved flat renderEngine preference untouched.
     */
    private void circuitBreakRemoteForNonAutoOnWorker() {
        offloadReqGen.incrementAndGet();
        offloadParamConflater.clearPending();
        final ActiveOffloadSession detached = offloadSessionTracker.detachActive();
        final String oldSid = detached != null ? detached.getSessionId() : activeOffloadSessionId;
        final String stopHost = detached != null ? detached.getHost() : activeOffloadHost;
        final String stopToken = detached != null ? detached.getAuthToken() : activeOffloadToken;
        final long stopGen = detached != null ? detached.getGeneration() : activeOffloadServerGeneration;
        final boolean hadStream = isOffloadActiveOrFraming() || (oldSid != null && !oldSid.isEmpty());
        final long resumeMs = effectivePositionMs();
        activeOffloadSessionId = null;
        activeOffloadMediaId = null;
        monotonicOffloadMaxRawMs = 0L;
        activeOffloadServerGeneration = 0L;
        activeOffloadCodec = RemoteStereoClient.DEFAULT_CODEC;
        activeOffloadAudioTrackIndex = 0;
        offloadHevcFallbackUsed = false;
        offloadBaseStartMs = 0L;
        offloadSeekInFlight = false;
        if (oldSid != null && !oldSid.isEmpty()) {
            offloadControlExecutor.execute(() -> RemoteStereoClient.stopSession(stopHost, oldSid, stopToken, stopGen));
        }
        if (!hadStream) {
            int[] flushed = offloadStereoState.abortEnteringOffload();
            main.post(() -> {
                XrRenderer r = renderer;
                if (flushed != null && r != null) {
                    DepthPlaybackSignals.dispatchVideoSizeChanged(r, flushed[0], flushed[1]);
                }
                syncPictureHold(r);
            });
            return;
        }
        final String origUrl = activeDirectStreamUrl;
        final PluginPlayerSession ps = PluginHostGuards.isPluginSource(sourceKind) ? pluginSession : null;
        if (PluginHostGuards.isPluginSource(sourceKind) && ps != null) {
            main.post(() -> {
                checkShape = false;
                offloadStereoState.beginReturningToLocal();
                syncPictureHold(renderer);
                ps.rebuildCommittedAsync(resumeMs, true, new PluginPlayerSession.LoadCallback() {
                    @Override
                    public void onLoaded(LoadedPluginMedia media) {
                        swapPluginMedia(media, resumeMs);
                    }

                    @Override
                    public void onFailed(Throwable error) {
                        offloadStereoState.resetImmediate();
                        postToPaletteWorker(() -> {
                            XrRenderer xr = renderer;
                            if (xr != null) applyPaletteStereoOnWorker(xr);
                        });
                    }

                    @Override
                    public void onDiscarded() {}
                });
            });
        } else {
            main.post(() -> {
                checkShape = false;
                offloadStereoState.beginReturningToLocal();
                syncPictureHold(renderer);
                ExoPlayer p = player;
                if (p != null && origUrl != null && !origUrl.isEmpty()) {
                    p.setMediaItem(new MediaItem.Builder().setUri(Uri.parse(origUrl)).build(), resumeMs);
                    p.prepare();
                    p.setPlayWhenReady(wantPlay);
                } else {
                    commitPendingOffloadStereoTransition();
                }
            });
        }
    }

    // ---- The picture's shape: flat, 左右 / 上下, or round the viewer (ImmersiveFormat.kt) ----

    private void noteSourceShape(kotlin.jvm.functions.Function1<SourceShapeInputs, SourceShapeInputs> change) {
        noteSourceShape(sourceShape.getVideo(), change);
    }

    private void noteSourceShape(int forVideo,
                                 kotlin.jvm.functions.Function1<SourceShapeInputs, SourceShapeInputs> change) {
        SourceShapeDefaults d = sourceShape.update(forVideo, change);
        if (d == null) {
            return;
        }
        if (renderer == null) {
            activeSourceFormatUi = PaletteTrackManager.resolveInitialSourceFormat(
                    savedVideoSourceOverride, d.getFormat());
        }
        postToPaletteWorker(this::reseedSourceShapeOnWorker);
    }

    private void noteContainerShape(Format f) {
        final SourceShapeClue clue = SourceShape.fromContainer(f.projectionData, f.stereoMode);
        boolean turned = f.rotationDegrees == 90 || f.rotationDegrees == 270;
        final int w = turned ? f.height : f.width;
        final int h = turned ? f.width : f.height;
        noteSourceShape(in -> in.withContainer(clue).withFrame(w, h));
    }

    private void reseedSourceShapeOnWorker() {
        if (palette == null) {
            return;
        }
        StereoSourceFormat beforeFormat = palette.getEffectiveSourceFormat();
        ImmersiveMode beforeMode = palette.immersiveMode();
        palette.seedSourceShape(sourceShape.current());
        activeSourceFormatUi = palette.getEffectiveSourceFormat();
        ImmersiveMode mode = palette.immersiveMode();
        boolean changed = beforeFormat != activeSourceFormatUi || !beforeMode.equals(mode);
        if (changed) {
            LimeLog.info("depth3d: the picture's shape is now " + activeSourceFormatUi
                    + (mode.isImmersive() ? " " + mode.getLayout() : ""));
            if (!isCurrentSourceEligibleForRemoteOffload()) {
                circuitBreakRemoteForNonAutoOnWorker();
            }
            updateTransportBarAspect();
            syncDanmakuContextOnWorker();
            syncSubtitleContextOnWorker();
        }
        XrRenderer xr = renderer;
        if (xr != null) {
            if (changed) {
                applyPaletteStereoOnWorker(xr);
            }
            redrawPaletteOnWorker(xr);
        }
    }

    private ImmersiveMode startImmersiveMode() {
        StereoSourceFormat f = activeSourceFormatUi;
        ImmersiveLayout saved = savedVideoImmersiveLayout;
        return ImmersiveMode.of(f, saved != null ? saved : sourceShape.current().layoutFor(f));
    }

    private SourceShapeClue shapeNameClue(String displayName) {
        return SourceShape.fromNames(displayName, shapeFileName, shapeTitle);
    }

    private String displayNameOf(Uri uri) {
        if (uri == null || !ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) {
            return null;
        }
        try (android.database.Cursor c = getContentResolver().query(
                uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                return i >= 0 ? c.getString(i) : null;
            }
        } catch (RuntimeException e) {
            LimeLog.info("depth3d: no display name for the picked file: " + e.getClass().getSimpleName());
        }
        return null;
    }

    private boolean showImmersiveNotice(XrRenderer r) {
        StereoSourceFormat f = activeSourceFormatUi;
        if (!f.isImmersive()) {
            return false;
        }
        if (immersiveNoticePending && savedVideoSourceOverride == null && r != null) {
            immersiveNoticePending = false;
            if (ImmersiveNoticePolicy.PROCESS.take(f)) {
                r.showNotice(getString(f == StereoSourceFormat.VR360
                                ? R.string.imm_notice_title_360 : R.string.imm_notice_title_180),
                        getString(R.string.imm_notice_sub));
            } else {
                LimeLog.info("depth3d: immersive notice already said this run for " + f);
            }
        }
        return true;
    }

    private ImmersiveStrings buildImmersiveStrings() {
        return new ImmersiveStrings(
                getString(R.string.imm_palette_source_180),
                getString(R.string.imm_palette_source_360),
                getString(R.string.imm_palette_row_layout),
                getString(R.string.imm_palette_layout_mono),
                getString(R.string.imm_palette_layout_sbs),
                getString(R.string.imm_palette_layout_ou),
                getString(R.string.imm_palette_strength_reason),
                getString(R.string.imm_palette_row_display),
                getString(R.string.imm_palette_display_standard),
                getString(R.string.imm_palette_display_compat),
                getString(R.string.imm_palette_display_hint),
                getString(R.string.imm_palette_screen_reason),
                getString(R.string.imm_palette_environment_reason),
                getString(R.string.imm_palette_danmaku_hidden),
                getString(R.string.imm_toast_danmaku_hidden),
                buildComfortStrings());
    }

    private ImmersiveComfortStrings buildComfortStrings() {
        return new ImmersiveComfortStrings(
                getString(R.string.imm_comfort_tab),
                getString(R.string.imm_comfort_row_ui_dist),
                getString(R.string.imm_comfort_row_parallax),
                getString(R.string.imm_comfort_row_vertical),
                getString(R.string.imm_comfort_row_pitch),
                getString(R.string.imm_comfort_row_roll),
                getString(R.string.imm_comfort_row_dim),
                getString(R.string.imm_comfort_more),
                getString(R.string.imm_comfort_back),
                getString(R.string.imm_comfort_mono_reason),
                getString(R.string.imm_comfort_none),
                getString(R.string.imm_comfort_parallax_near),
                getString(R.string.imm_comfort_parallax_far),
                getString(R.string.imm_comfort_vertical_up),
                getString(R.string.imm_comfort_vertical_down),
                getString(R.string.imm_comfort_pitch_up),
                getString(R.string.imm_comfort_pitch_down),
                getString(R.string.imm_comfort_roll_cw),
                getString(R.string.imm_comfort_roll_ccw),
                getString(R.string.imm_comfort_dim_off));
    }

    static boolean relaunchForSize(int newW, int newH, int sessW, int sessH,
                                   boolean round, boolean relaunched) {
        if (relaunched || newW <= 0 || newH <= 0 || sessW <= 0 || sessH <= 0) {
            return false;
        }
        float off = (newW / (float) newH) / (sessW / (float) sessH);
        if (Math.abs(off - 1f) > SHAPE_SLACK) {
            return true;
        }
        return !round && (long) newW * newH > SIZE_GROWTH_SLACK * ((long) sessW * sessH);
    }

    // A notice now, or once the session is up to show it
    private void notice(String text, String more) {
        loadingNoticeActive = false;
        XrRenderer r = renderer;
        if (r != null && surfaceSet) {
            r.showNotice(text, more);
        } else {
            pendingNotice = text;
            pendingMore = more;
        }
    }

    private void onBufferingNoticeDelayExpired() {
        ExoPlayer p = player;
        if (p != null && !isDestroyedOrFinishing()
                && p.getPlaybackState() == Player.STATE_BUFFERING
                && wantPlay && !errored) {
            showLoadingNotice(getString(com.limelight.R.string.player_buffering), null);
        }
    }

    private void showLoadingNotice(String text, String more) {
        notice(text, more);
        loadingNoticeActive = true;
    }

    private void cancelAndDismissLoadingNotice() {
        main.removeCallbacks(showBufferingNoticeTask);
        if (loadingNoticeActive) {
            loadingNoticeActive = false;
            pendingNotice = null;
            pendingMore = null;
            XrRenderer r = renderer;
            if (r != null) {
                r.dismissTransientNotice();
            }
        }
    }

    // The session's screen has the shape it started with: a cast or plugin stream of another
    // shape gets a session of its own, at the same place in the video
    private void relaunch() {
        LimeLog.info("depth3d: the picture is another shape, starting the session again");
        Intent nextIntent = new Intent(this, LocalPlayerXR.class)
                .putExtras(getIntent())
                .putExtra(EXTRA_RELAUNCHED, true)
                .putExtra(EXTRA_START_MS, effectivePositionMs());
        VrLaunchHelper.applyVrLaunchFlags(nextIntent);
        if (getIntent().getData() != null) {
            nextIntent.setData(getIntent().getData());
        }
        relaunch = nextIntent;
        finish();
    }

    enum NewIntentAction {
        REJECT,
        RELAUNCH,
        ACCEPT
    }

    // S8: Pure classification for onNewIntent so awaitingAllFilesSettingsReturn is cleared ONLY
    // when the incoming playback item is actually accepted (never on early returns / rejections).
    static NewIntentAction classifyNewIntent(boolean hasPlayer, boolean hasRelaunch,
                                             boolean castRejected, boolean incomingIsPlugin,
                                             boolean hasDataUri, boolean currentIsPlugin) {
        if (!hasPlayer || hasRelaunch || castRejected) {
            return NewIntentAction.REJECT;
        }
        if (!incomingIsPlugin && !hasDataUri) {
            return NewIntentAction.REJECT;
        }
        if (incomingIsPlugin != currentIsPlugin) {
            return NewIntentAction.RELAUNCH;
        }
        return NewIntentAction.ACCEPT;
    }

    static boolean nextAwaitingAllFilesAfterNewIntent(boolean currentAwaiting,
                                                      NewIntentAction action) {
        return action == NewIntentAction.ACCEPT ? false : currentAwaiting;
    }

    // A new film or cast while this is up plays here, in place of the last
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        ExoPlayer p = player;
        if (p == null || relaunch != null) {
            return;
        }
        if (PrivacyLaunchGate.interceptIfLocked(this, intent)) {
            return;
        }
        final PluginLaunchArgs incomingPlugin;
        try {
            incomingPlugin = resolvePluginIntentOrThrow(intent);
        } catch (UnsupportedOperationException e) {
            LimeLog.warning("depth3d: rejected cast attachment on incoming plugin intent");
            notice(getString(com.limelight.R.string.plugin_cast_unsupported), null);
            Toast.makeText(this, getString(com.limelight.R.string.plugin_cast_unsupported), Toast.LENGTH_LONG).show();
            return;
        }
        boolean incomingIsPlugin = incomingPlugin != null;
        boolean currentIsPlugin = PluginHostGuards.isPluginSource(sourceKind);
        NewIntentAction action = classifyNewIntent(
                true, false, false, incomingIsPlugin,
                intent != null && intent.getData() != null, currentIsPlugin);
        if (action == NewIntentAction.REJECT) {
            return;
        }
        saveProgress();
        if (currentIsPlugin && pluginSession != null) {
            pluginSession.reportStopFireAndForget(effectivePositionMs(), effectiveDurationMs());
        }
        // Switching between plugin and non-plugin mode requires rebuilding ExoPlayer's data source
        if (action == NewIntentAction.RELAUNCH) {
            relaunch = VrLaunchHelper.applyVrLaunchFlags(new Intent(intent));
            finish();
            return;
        }
        // S8: Clear All-Files-Access settings return latch ONLY after the new item is accepted.
        awaitingAllFilesSettingsReturn = nextAwaitingAllFilesAfterNewIntent(
                awaitingAllFilesSettingsReturn, action);
        long old = castId;
        long next = intent.getLongExtra(EXTRA_CAST_ID, 0);
        if (old != next) {
            PlayerLink.detach(this, old, effectivePositionMs(), effectiveDurationMs(), true);
        }
        setIntent(intent);
        initPaletteForIntent(intent, false);
        latestTracks = Tracks.EMPTY;
        final Uri pickedUri = intent.getData();
        if (!incomingIsPlugin && next == 0 && pickedUri != null
                && ContentResolver.SCHEME_CONTENT.equals(pickedUri.getScheme())) {
            final int shapeVideo = sourceShape.getVideo();
            postToPaletteWorker(() -> {
                String displayName = displayNameOf(pickedUri);
                if (displayName != null) {
                    noteSourceShape(shapeVideo, in -> in.withName(shapeNameClue(displayName)));
                }
            });
        }
        pictureShapeKnown = false;
        XrRenderer holdXr = renderer;
        if (holdXr != null) {
            holdXr.setPictureHold(true);
        }
        if (incomingIsPlugin) {
            loadPlugin(incomingPlugin);
        } else {
            load(intent);
        }
        XrRenderer curXr = renderer;
        if (curXr != null) {
            // Q4 (§6.3): Apply 1 s raise-to-show startup cooldown on every new item / next episode
            curXr.notifyPalettePlaybackStart();
            curXr.notifyNewVideo();
            postToPaletteWorker(() -> {
                applyPaletteStereoOnWorker(curXr);
                redrawPaletteOnWorker(curXr);
            });
        }
        if (old != next) {
            guardCastAttachment(sourceKind, castId);
            PlayerLink.attach(this, castId);
        }
        checkShape = surfaceSet;
        XrRenderer r = renderer;
        if (r != null && surfaceSet) {
            showLoadingNotice(getString(castId != 0
                    ? com.limelight.R.string.player_opening_cast
                    : com.limelight.R.string.player_opening), title());
        }
        tickBar();
    }

    private int[] videoSize(Uri uri) {
        PluginHostGuards.requireNonPluginFrameProbe(sourceKind, null, null);
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        android.media.MediaDataSource smbProbe = null;
        try {
            if (isHttp(uri)) {
                mmr.setDataSource(uri.toString(), headers);
            } else if (SmbDataSource.Companion.isSmb(uri)) {
                smbProbe = SmbMediaDataSource.Companion.open(getApplicationContext(), uri.toString());
                mmr.setDataSource(smbProbe);
            } else {
                mmr.setDataSource(this, uri);
            }
            int w = parse(mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH), 1920);
            int h = parse(mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT), 1080);
            int rot = parse(mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION), 0);
            return (rot == 90 || rot == 270) ? new int[]{h, w} : new int[]{w, h};
        } catch (RuntimeException | java.io.IOException e) {
            return new int[]{1920, 1080};
        } finally {
            try {
                mmr.release();
            } catch (Exception ignored) {
            }
            closeQuietly(smbProbe);
        }
    }

    private float frameRate(Uri uri) {
        PluginHostGuards.requireNonPluginFrameProbe(sourceKind, null, null);
        MediaExtractor ex = new MediaExtractor();
        android.media.MediaDataSource smbProbe = null;
        try {
            if (SmbDataSource.Companion.isSmb(uri)) {
                smbProbe = SmbMediaDataSource.Companion.open(getApplicationContext(), uri.toString());
                ex.setDataSource(smbProbe);
            } else {
                ex.setDataSource(this, uri, headers);
            }
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/") && f.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                    // Read as float first (MediaFormat may store 29.97 / 23.976 as FLOAT on API 29+,
                    // where getInteger() would throw or truncate 29.97 -> 29).
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        Number n = f.getNumber(MediaFormat.KEY_FRAME_RATE);
                        if (n != null && n.floatValue() > 0f) {
                            return n.floatValue();
                        }
                    }
                    try {
                        float ff = f.getFloat(MediaFormat.KEY_FRAME_RATE);
                        if (ff > 0f) return ff;
                    } catch (ClassCastException ignored) {
                    }
                    return f.getInteger(MediaFormat.KEY_FRAME_RATE);
                }
            }
        } catch (Exception ignored) {
        } finally {
            ex.release();
            closeQuietly(smbProbe);
        }
        return 30f;
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c == null) return;
        try {
            c.close();
        } catch (Exception ignored) {
        }
    }

    private static boolean isHttp(Uri uri) {
        String s = uri != null ? uri.getScheme() : null;
        return "http".equals(s) || "https".equals(s);
    }

    private static int parse(String s, int fallback) {
        try {
            return s != null ? Integer.parseInt(s) : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private String title() {
        return getIntent().getStringExtra(EXTRA_TITLE);
    }

    private long position() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            return Math.max(0L, cachedPositionMs > 0L ? cachedPositionMs : lastKnownPositionMs);
        }
        ExoPlayer p = player;
        long pos = p != null ? Math.max(0L, p.getCurrentPosition()) : 0L;
        cachedPositionMs = pos;
        return pos;
    }

    // 0 while not known, as for a live stream
    private long duration() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            long cd = cachedDurationMs;
            return cd > 0L ? cd : Math.max(0L, fallbackDurationMs);
        }
        ExoPlayer p = player;
        long d = p != null ? p.getDuration() : C.TIME_UNSET;
        if (d != C.TIME_UNSET && d > 0) {
            cachedDurationMs = d;
            return d;
        }
        long fb = Math.max(0L, fallbackDurationMs);
        cachedDurationMs = fb;
        return fb;
    }

    /**
     * Unified logical playback timeline position in ms.
     * During an active remote MPEG-TS offload session, ExoPlayer's raw timeline starts at 0 ms,
     * so subtitles, danmaku, TransportBar, watch history, Jellyfin progress, and `:9978` must
     * all read `offloadBaseStartMs + rawPosition`.
     */
    private long effectivePositionMs() {
        String sid = activeOffloadSessionId;
        if (sid != null && !sid.isEmpty()) {
            long base = Math.max(0L, offloadBaseStartMs);
            if (offloadSeekInFlight) {
                return base;
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                ExoPlayer p = player;
                MediaItem cur = p != null ? p.getCurrentMediaItem() : null;
                String expectedId = activeOffloadMediaId;
                if (p == null || cur == null || expectedId == null
                        || !expectedId.equals(cur.mediaId)
                        || p.getPlaybackState() == Player.STATE_IDLE) {
                    cachedPositionMs = 0L;
                    return base;
                }
                long raw = Math.max(0L, position());
                if (raw + 250L >= monotonicOffloadMaxRawMs) {
                    raw = Math.max(raw, monotonicOffloadMaxRawMs);
                }
                monotonicOffloadMaxRawMs = raw;
                return base + raw;
            }
            return base + Math.max(0L, position());
        }
        long latched = pendingSeekLatchTargetMs;
        if (latched >= 0L) {
            long nowMono = System.nanoTime() / 1_000_000L;
            if (nowMono <= pendingSeekLatchUntilMonoMs) {
                return latched;
            }
            pendingSeekLatchTargetMs = -1L;
        }
        return position();
    }

    /**
     * Unified logical duration in ms, preserving the original film duration while streaming
     * an infinite chunked MPEG-TS offload stream from the remote stereo server.
     */
    private long effectiveDurationMs() {
        String sid = activeOffloadSessionId;
        if (sid != null && !sid.isEmpty()) {
            if (offloadSourceDurationMs > 0L) {
                return offloadSourceDurationMs;
            }
            if (fallbackDurationMs > 0L) {
                return fallbackDurationMs;
            }
        }
        long d = duration();
        return d > 0L ? d : Math.max(offloadSourceDurationMs, Math.max(0L, fallbackDurationMs));
    }

    private boolean isPlaybackSeekable(ExoPlayer p) {
        if (p == null) {
            return false;
        }
        String sid = activeOffloadSessionId;
        if (sid != null && !sid.isEmpty()) {
            return effectiveDurationMs() > 0L;
        }
        return p.isCurrentMediaItemSeekable();
    }

    /**
     * Unified main-thread seek handler covering both local ExoPlayer media and active remote
     * MPEG-TS offload sessions (via `/session/<id>/seek` with automatic `startSession` fallback).
     */
    private void seekPlaybackTo(long rawTargetMs, boolean isScrubEnd) {
        ExoPlayer p = player;
        if (p == null) {
            return;
        }
        cancelPendingRecoveryOnMain();
        recoveryCoordinator.onUserSeek();
        long d = effectiveDurationMs();
        long clamped = Math.max(0L, rawTargetMs);
        if (d > 1000L) {
            clamped = Math.min(d - 500L, clamped);
        }
        lastKnownPositionMs = clamped;
        String sid = activeOffloadSessionId;
        if (sid != null && !sid.isEmpty()) {
            seekOffloadSessionOnMain(clamped, isScrubEnd);
            return;
        }
        if (!ready) {
            startMs = clamped;
        } else {
            pendingSeekLatchTargetMs = clamped;
            pendingSeekLatchUntilMonoMs = (System.nanoTime() / 1_000_000L) + LOCAL_SEEK_SETTLE_LATCH_MS;
            p.seekTo(clamped);
        }
        if (danmakuBridge != null) {
            if (isScrubEnd) danmakuBridge.onScrubEnd(clamped);
            else danmakuBridge.onUserSeek(clamped);
        }
        if (subtitleBridge != null) {
            if (isScrubEnd) subtitleBridge.onScrubEnd(clamped);
            else subtitleBridge.onUserSeek(clamped);
        }
        tickBar();
    }

    private void seekOffloadSessionOnMain(long targetMs, boolean isScrubEnd) {
        final String sid = activeOffloadSessionId;
        if (sid == null || sid.isEmpty()) {
            return;
        }
        final long prevBaseStartMs = offloadBaseStartMs;
        offloadBaseStartMs = targetMs;
        offloadSeekInFlight = true;
        cachedPositionMs = 0L;
        if (danmakuBridge != null) {
            if (isScrubEnd) danmakuBridge.onScrubEnd(targetMs);
            else danmakuBridge.onUserSeek(targetMs);
        }
        if (subtitleBridge != null) {
            if (isScrubEnd) subtitleBridge.onScrubEnd(targetMs);
            else subtitleBridge.onUserSeek(targetMs);
        }
        tickBar();

        final long gen = offloadReqGen.incrementAndGet();
        final String normHost = PreferenceConfiguration.normalizeOffloadHost(activeOffloadHost);
        final String normToken = activeOffloadToken;
        final String normEngine = PreferenceConfiguration.normalizeRenderEngine(activeRenderEngine);
        final String reqCodec = RemoteStereoClient.normalizeCodec(activeOffloadCodec);
        final int reqAudioTrack = Math.max(0, activeOffloadAudioTrackIndex);
        final String srcUrl = activeDirectStreamUrl;
        final Map<String, String> srcHeaders = activeDirectStreamHeaders;
        final PluginPlayerSession ps = PluginHostGuards.isPluginSource(sourceKind) ? pluginSession : null;
        final PaletteController pc = palette;
        final float mult = pc != null ? (pc.getEffectiveDepthMultTenths() / 10f) : 1.0f;
        final float conv = pc != null ? (pc.getGlobal().getPopoutOffsetHundredths() / 100f) : 0.0f;
        final boolean reqInpaint = pc != null && pc.getGlobal().getOffloadInpaint();
        final String reqVsrMode = pc != null
                ? pc.getGlobal().getOffloadVsrMode()
                : PreferenceConfiguration.DEFAULT_VR_REMOTE_VSR_MODE;
        final String reqVfiMode = pc != null
                ? pc.getGlobal().getOffloadVfiMode()
                : PreferenceConfiguration.DEFAULT_VR_REMOTE_VFI_MODE;
        offloadParamConflater.clearPending();
        offloadControlExecutor.execute(() -> {
            if (gen != offloadReqGen.get() || isDestroyedOrFinishing()) {
                return;
            }
            OffloadStartResult res = (ps != null)
                    ? ps.seekRemoteOffloadSession(
                            normHost, sid, targetMs, normEngine, mult, conv,
                            reqCodec, reqAudioTrack, reqInpaint, normToken, reqVsrMode, reqVfiMode)
                    : RemoteStereoClient.seekSession(
                            normHost, sid, targetMs, srcUrl, srcHeaders, normEngine, mult, conv,
                            reqCodec, reqAudioTrack, reqInpaint, normToken, reqVsrMode, reqVfiMode);
            if (!res.getOk() || res.getStreamUrl().isEmpty()) {
                if (gen != offloadReqGen.get() || isDestroyedOrFinishing()) {
                    return;
                }
                if (RemoteStereoClient.ERR_DUAL_STREAM_NOT_SUPPORTED.equals(res.getError())) {
                    main.post(() -> {
                        if (gen != offloadReqGen.get() || isDestroyedOrFinishing()) {
                            return;
                        }
                        prepareOffloadFallbackToLocalStream(false);
                        reloadOriginalStreamForFallback(targetMs);
                        notice("远程渲染端版本过旧暂不支持音画分离流，已回退本地推理", null);
                    });
                    return;
                }
                offloadBaseStartMs = prevBaseStartMs;
                offloadSeekInFlight = false;
                main.post(() -> {
                    long restoredPos = effectivePositionMs();
                    if (danmakuBridge != null) {
                        danmakuBridge.onUserSeek(restoredPos);
                    }
                    if (subtitleBridge != null) {
                        subtitleBridge.onUserSeek(restoredPos);
                    }
                    notice("远程渲染跳转失败，请重试", null);
                    tickBar();
                });
                return;
            }
            final String resolvedSid = res.getSessionId().isEmpty() ? sid : res.getSessionId();
            boolean seekStillValid = (gen == offloadReqGen.get() && !isDestroyedOrFinishing());
            if (!offloadSessionTracker.commitOrStopStale(normHost, resolvedSid, seekStillValid, normToken, res.getGeneration())) {
                return;
            }
            activeOffloadServerGeneration = res.getGeneration();
            activeOffloadCodec = RemoteStereoClient.normalizeCodec(res.getCodec());
            activeOffloadAudioTrackIndex = Math.max(0, res.getAudioTrackIndex());
            if (!res.getEngine().isEmpty()) {
                activeRenderEngine = res.getEngine();
            }
            main.post(() -> {
                if (gen != offloadReqGen.get() || isDestroyedOrFinishing()) {
                    return;
                }
                ExoPlayer p = player;
                XrRenderer r = renderer;
                if (p != null && r != null) {
                    String mediaId = OffloadStereoTransitionState.offloadMediaId(gen);
                    activeOffloadSessionId = resolvedSid;
                    offloadBaseStartMs = targetMs;
                    cachedPositionMs = 0L;
                    prepareRemoteOffloadMediaSource(p, mediaId, res.getStreamUrl(), normToken);
                    offloadSeekInFlight = false;
                    armOffloadWatchdogOnMain(gen, targetMs, true);
                    p.setPlayWhenReady(wantPlay);
                    tickBar();
                } else {
                    offloadSeekInFlight = false;
                }
            });
        });
    }

    /** Cancels any in-flight remote start/seek, stops the active remote session, and resets local clock/format. */
    private void teardownOffloadSessionAsync(boolean resetStereoAuto) {
        offloadReqGen.incrementAndGet();
        offloadParamConflater.clearPending();
        final ActiveOffloadSession detached = offloadSessionTracker.detachActive();
        final String fallbackSid = activeOffloadSessionId;
        final String fallbackHost = activeOffloadHost;
        final String fallbackToken = activeOffloadToken;
        final long fallbackGen = activeOffloadServerGeneration;
        activeOffloadSessionId = null;
        activeOffloadMediaId = null;
        monotonicOffloadMaxRawMs = 0L;
        activeOffloadServerGeneration = 0L;
        activeOffloadCodec = RemoteStereoClient.DEFAULT_CODEC;
        activeOffloadAudioTrackIndex = 0;
        offloadHevcFallbackUsed = false;
        offloadBaseStartMs = 0L;
        offloadSourceDurationMs = 0L;
        offloadSeekInFlight = false;
        final String oldHost = detached != null ? detached.getHost() : fallbackHost;
        final String oldSid = detached != null ? detached.getSessionId() : fallbackSid;
        final String oldToken = detached != null ? detached.getAuthToken() : fallbackToken;
        final long oldGen = detached != null ? detached.getGeneration() : fallbackGen;
        if (oldSid != null && !oldSid.isEmpty()) {
            offloadControlExecutor.execute(() -> RemoteStereoClient.stopSession(oldHost, oldSid, oldToken, oldGen));
        }
        if (resetStereoAuto) {
            offloadStereoState.resetImmediate();
            activeSourceFormatUi = StereoSourceFormat.AUTO;
            XrRenderer r = renderer;
            if (r != null) {
                r.setStereoSourceFormat(XrShared.STEREO_SRC_AUTO);
                syncPictureHold(r);
            }
        }
    }

    private boolean playing() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            return cachedPlaying;
        }
        ExoPlayer p = player;
        boolean on = p != null && p.getPlayWhenReady() && p.getPlaybackState() != Player.STATE_ENDED;
        cachedPlaying = on;
        return on;
    }

    /**
     * The error strip's white pill, also what the play key does while it shows: switch
     * quality, else retry; nothing when the strip offers only 返回.
     */
    private void onErrorPrimary() {
        if (errorSwitchQuality) {
            openQualityRow();
        } else if (errorCanRetry) {
            retryCurrentPlayback();
        }
    }

    private void setPlaying(boolean on) {
        ExoPlayer p = player;
        if (p == null) {
            return;
        }
        wantPlay = on;
        if (on && errored) {
            onErrorPrimary();
            return;
        }
        if (on && p.getPlaybackState() == Player.STATE_ENDED) {
            p.seekTo(0);
            if (danmakuBridge != null) {
                danmakuBridge.onUserSeek(0L);
            }
            if (subtitleBridge != null) {
                subtitleBridge.onUserSeek(0L);
            }
        }
        if (ready && surfaceSet) {
            p.setPlayWhenReady(on);
        }
        if (!on) {
            saveProgress();
        }
    }

    // What the phone sees through GetPositionInfo and its events
    private void report() {
        ExoPlayer p = player;
        if (p == null || castId == 0) {
            return;
        }
        PlayerState st;
        if (errored) {
            st = PlayerState.ERROR;
        } else if (!ready || !surfaceSet) {
            st = PlayerState.LOADING;
        } else if (p.getPlaybackState() == Player.STATE_ENDED) {
            st = PlayerState.ENDED;
        } else {
            st = p.getPlayWhenReady() ? PlayerState.PLAYING : PlayerState.PAUSED;
        }
        PlayerLink.report(castId, st, effectivePositionMs(), effectiveDurationMs());
    }

    // ---- the phone, through PlayerLink, on the main thread ----

    @Override
    public void castPlay() {
        setPlaying(true);
        tickBar();
    }

    @Override
    public void castPause() {
        setPlaying(false);
        tickBar();
    }

    @Override
    public void castSeek(long ms) {
        seekPlaybackTo(ms, false);
    }

    @Override
    public void castClose() {
        finish();
    }

    // ---- input from the session, on the frame loop thread ----

    @Override
    public void onVrButton(int button, boolean down) {
        if (button != 0) {
            return;
        }
        final float u = pointerU, v = pointerV;
        if (down) {
            main.post(() -> {
                ExoPlayer p = player;
                TransportBar b = bar;
                if (p == null || b == null || errored || !isPlaybackSeekable(p)) {
                    return;
                }
                float x = b.texX(u, v);
                boolean showAdj = true;
                boolean showEp = episodeQueue.getAllItems().size() > 1;
                // Keep TransportBar minimal & pure: only [<], Play/Ep, pure track, and [调整];
                // quality, speed, and danmaku controls live inside Palette.
                boolean showDm = false;
                boolean showSpd = false;
                boolean showQual = false;
                if (!Float.isNaN(x)
                        && !TransportBar.onBackButton(x)
                        && !TransportBar.onPlayPauseButton(x, showEp)
                        && !TransportBar.onPrevEpisodeButton(x, showEp)
                        && !TransportBar.onNextEpisodeButton(x, showEp)
                        && !TransportBar.onAdjustButton(x, showAdj)
                        && !TransportBar.onDanmakuButton(x, showAdj, showDm)
                        && !TransportBar.onSpeedButton(x, showAdj, showDm, showSpd)
                        && !TransportBar.onQualityButton(x, showAdj, showDm, showSpd, showQual)) {
                    float f = TransportBar.trackFraction(x, showAdj, showDm, showEp, showSpd, showQual);
                    if (!Float.isNaN(f)) {
                        hudVisibility.onBarScrubStart();
                        scrubCoordinator.startBarScrub(f, scrubListener);
                        tickBar();
                    }
                }
            });
            return;
        }
        main.post(() -> {
            ExoPlayer p = player;
            TransportBar b = bar;
            if (p == null || b == null) {
                scrubCoordinator.releaseBar(Float.NaN, 0L, false, scrubListener);
                return;
            }
            float x = pointerOnScreen ? b.texX(u, v) : Float.NaN;
            boolean stillOnBar = !Float.isNaN(x);
            boolean showAdj = true;
            boolean showEp = episodeQueue.getAllItems().size() > 1;
            boolean showDm = false;
            boolean showSpd = false;
            boolean showQual = false;
            float releaseFrac = stillOnBar
                    ? TransportBar.trackFraction(x, showAdj, showDm, showEp, showSpd, showQual)
                    : Float.NaN;
            TransportScrubCoordinator.ReleaseAction action = scrubCoordinator.releaseBar(
                    releaseFrac, effectiveDurationMs(), !errored && isPlaybackSeekable(p), scrubListener);
            if (action == TransportScrubCoordinator.ReleaseAction.SWALLOW_CANCELLED) {
                hudVisibility.onBarScrubEnd(stillOnBar);
                tickBar();
                return;
            }
            if (action == TransportScrubCoordinator.ReleaseAction.END_SCRUB) {
                hudVisibility.onBarScrubEnd(stillOnBar);
                tickBar();
                return;
            }
            if (errored) {
                if ((errorSwitchQuality || errorCanRetry) && TransportBar.onErrorRetry(x)) {
                    onErrorPrimary();
                } else if (TransportBar.onErrorBack(x)) {
                    finish();
                }
                return;
            }
            XrRenderer xr = renderer;
            if (stillOnBar && TransportBar.onBackButton(x)) {
                hudVisibility.onBarControlClicked(true);
                if (xr != null) xr.playClickSound();
                saveProgress();
                finish();
                return;
            }
            if (stillOnBar && TransportBar.onPrevEpisodeButton(x, showEp)) {
                hudVisibility.onBarControlClicked(true);
                PlaybackQueueItem prev = episodeQueue.stepPrevious();
                if (prev != null) {
                    if (xr != null) xr.playClickSound();
                    switchToQueueItem(prev);
                } else {
                    notice("已经是第一集", null);
                }
                tickBar();
                return;
            }
            if (stillOnBar && TransportBar.onNextEpisodeButton(x, showEp)) {
                hudVisibility.onBarControlClicked(true);
                PlaybackQueueItem next = episodeQueue.advanceToNext();
                if (next != null) {
                    if (xr != null) xr.playClickSound();
                    switchToQueueItem(next);
                } else {
                    notice("已经是最后一集", null);
                }
                tickBar();
                return;
            }
            if (stillOnBar && TransportBar.onQualityButton(x, showAdj, showDm, showSpd, showQual)) {
                hudVisibility.onBarControlClicked(true);
                if (qualitySwitcher != null && qualitySwitcher.hasOtherChoice()) {
                    String next = qualitySwitcher.nextChoice();
                    if (next != null) {
                        String nextLbl = TransportBar.compactQualityLabel(resolveQualityLabelById(next));
                        qualitySwitcher.request(next);
                        if (xr != null) xr.playClickSound();
                        notice("切换清晰度：" + nextLbl, null);
                    }
                } else {
                    openQualityRow();
                }
                tickBar();
                return;
            }
            if (stillOnBar && TransportBar.onSpeedButton(x, showAdj, showDm, showSpd)) {
                hudVisibility.onBarControlClicked(true);
                float nextSpeed = speedController.cycleQuickPreset();
                applyPlaybackSpeed(nextSpeed);
                if (xr != null) xr.playClickSound();
                notice("倍速 " + speedController.formatLabel(), null);
                tickBar();
                return;
            }
            if (stillOnBar && TransportBar.onAdjustButton(x, showAdj)) {
                hudVisibility.onBarControlClicked(true);
                hudVisibility.onExplicitPanelOpened();
                if (xr != null) {
                    xr.openPaletteFromBar();
                    xr.playClickSound();
                }
                tickBar();
                return;
            }
            if (stillOnBar && TransportBar.onDanmakuButton(x, showAdj, showDm)) {
                hudVisibility.onBarControlClicked(true);
                toggleDanmakuFromUi();
                if (xr != null) {
                    xr.playClickSound();
                }
                tickBar();
                return;
            }
            if (stillOnBar && TransportBar.onPlayPauseButton(x, showEp)) {
                boolean nextPlaying = !playing();
                setPlaying(nextPlaying);
                hudVisibility.onPlayPauseChanged(nextPlaying);
                tickBar();
                return;
            }
            float f = stillOnBar
                    ? TransportBar.trackFraction(x, showAdj, showDm, showEp, showSpd, showQual)
                    : Float.NaN;
            if (!Float.isNaN(f)) {
                hudVisibility.onBarControlClicked(true);
                long d = effectiveDurationMs();
                if (d > 0 && isPlaybackSeekable(p)) {
                    long targetMs = (long) (f * d);
                    seekPlaybackTo(targetMs, false);
                }
            }
            // Note: blank-canvas tap wake/dismiss is exclusively owned by native screenInputStep
            // (IN_LOCAL_WAKE_HUD -> onVrLocalWakeHud/onVrLocalDismissHud) with 350ms/deadzone gating.
            // Releasing a bar control press off-bar cleanly cancels the press without toggling HUD.
            tickBar();
        });
    }

    private boolean isUserPausedState(ExoPlayer p) {
        return p != null && ready && !errored && !p.getPlayWhenReady()
                && p.getPlaybackState() != Player.STATE_ENDED;
    }

    private void onHudExpiryTimeout() {
        tickBar();
    }

    private void scheduleExactHudExpiry(boolean isUserPaused, boolean isSuppressed, boolean immersiveDock) {
        main.removeCallbacks(hudExpiryTask);
        long delayMs = hudVisibility.nextExpiryDelayMs(
                System.nanoTime() / 1_000_000L, isUserPaused, errored, isSuppressed, immersiveDock);
        if (delayMs > 0L) {
            main.postDelayed(hudExpiryTask, delayMs);
        }
    }

    // Shown while paused, or for a while after the pointer moves; redrawn a
    // few times a second while it shows. Each round also tells a casting
    // phone where the player is, and ticks plugin expiry refresh / progress reports.
    private void tickBar() {
        if (audioRetry.quietRanOut()) events.onPlaybackStateChanged(Player.STATE_BUFFERING); // a stall after all
        main.removeCallbacks(barTick);
        ExoPlayer p = player;
        if (p == null) {
            return;
        }
        report();
        boolean on = playing();
        if (ready && !errored && !isRefreshInFlight()) {
            long curPos = effectivePositionMs();
            long curDur = effectiveDurationMs();
            if (curPos > 0) {
                lastKnownPositionMs = curPos;
            }
            recoveryCoordinator.onPlaybackProgressTick(curPos, on);
            // Quest 3S 15-second watch-progress heartbeat flush
            if (keepAliveController.shouldFlushWatchHeartbeat(on)) {
                saveProgress();
            }
            // Quest 3S no-proximity-sensor 8s tabletop IMU stillness auto-pause
            XrRenderer xrStill = renderer;
            if (on && xrStill != null && xrStill.pollImuStillnessAutoPause()) {
                setPlaying(false);
                saveProgress();
                xrStill.showNotice("头显静置已自动暂停", "已保存进度");
            }
            // Episode tail pre-buffer trigger for zero-black-screen transition (only when
            // non-plugin, headers match the active http client, and not streaming a chunked offload TS).
            if (on && castId == 0 && !PluginHostGuards.isPluginSource(sourceKind)
                    && curDur > 0L && activeOffloadSessionId == null) {
                PlaybackQueueItem upcoming = episodeQueue.pollPrebufferNext(curPos, curDur);
                if (upcoming != null
                        && upcoming.getUri() != null && !upcoming.getUri().isEmpty()
                        && p.getCurrentMediaItemIndex() == p.getMediaItemCount() - 1
                        && upcoming.getHeaders().equals(headers)) {
                    MediaItem.Builder nextBuilder = new MediaItem.Builder().setUri(Uri.parse(upcoming.getUri()));
                    if (upcoming.getMimeType() != null) {
                        nextBuilder.setMimeType(upcoming.getMimeType());
                    }
                    p.addMediaItem(nextBuilder.build());
                }
            }
            // Chapter / intro marker evaluation (skipOnce semantics)
            if (on) {
                IntroSkipEvent introEv = episodeQueue.evaluateIntroMarker(curPos);
                if (introEv instanceof IntroSkipEvent.AutoSkipped) {
                    long targetMs = ((IntroSkipEvent.AutoSkipped) introEv).getToMs();
                    seekPlaybackTo(targetMs, false);
                    notice("已自动跳过片头", null);
                } else if (introEv instanceof IntroSkipEvent.OfferSkipButton && !introOfferToastShown) {
                    introOfferToastShown = true;
                    notice("正在播放片头", "可在手机遥控一键跳过");
                }
            }
        }
        long barPos = effectivePositionMs();
        long barDur = effectiveDurationMs();
        if (danmakuBridge != null) {
            danmakuBridge.onPlaybackUpdate(
                    barPos, p.getPlaybackState(), p.getPlayWhenReady(), errored,
                    p.getPlaybackParameters().speed);
        }
        if (subtitleBridge != null) {
            subtitleBridge.onPlaybackUpdate(
                    barPos, p.getPlaybackState(), p.getPlayWhenReady(), errored,
                    p.getPlaybackParameters().speed);
        }
        if (PluginHostGuards.isPluginSource(sourceKind) && pluginSession != null && ready && !errored) {
            if (refreshCoordinator != null) {
                refreshCoordinator.maybeTriggerProactiveRefresh();
            }
            if (on) {
                pluginSession.reportPeriodicIfDueAsync(barPos, barDur);
            }
        }
        XrRenderer r = renderer;
        TransportBar b = bar;
        boolean immersiveDock = r != null && r.isImmersiveDock();
        boolean paletteDock = r != null && r.isPaletteDock();
        lastImmersiveDockUi = immersiveDock;
        boolean isUserPaused = isUserPausedState(p);
        boolean suppressed = screenAdjusting || dmZoneDragging;
        long nowMonoMs = System.nanoTime() / 1_000_000L;
        if (r != null && b != null && scrubCoordinator.isBarScrubbing()) {
            boolean showAdj = true;
            boolean showEp = episodeQueue.getAllItems().size() > 1;
            boolean showDm = false;
            boolean showSpd = false;
            boolean showQual = false;
            float sx = pointerOnScreen ? b.texX(pointerU, pointerV) : Float.NaN;
            if (!Float.isNaN(sx)) {
                scrubCoordinator.updateBarScrub(
                        TransportBar.trackFraction(sx, showAdj, showDm, showEp, showSpd, showQual));
            }
        }
        if (r != null) {
            if (immersiveDock && hudVisibility.shouldAutoFoldTempDock(nowMonoMs, errored, activePalettePinnedUi, false)) {
                r.closePalette();
            }
            tickDock(r, p, paletteDock, immersiveDock);
        }
        if (r != null && b != null) {
            boolean showAdj = true;
            boolean showEp = episodeQueue.getAllItems().size() > 1;
            boolean showDm = false;
            boolean showSpd = false;
            boolean showQual = false;
            if (errored) {
                r.setTransportVisible(true);
                if (!immersiveDock) {
                    float x = pointerOnScreen ? b.texX(pointerU, pointerV) : Float.NaN;
                    boolean primary = errorSwitchQuality || errorCanRetry;
                    boolean retryHot = primary && TransportBar.onErrorRetry(x);
                    boolean backHot = TransportBar.onErrorBack(x);
                    r.postTransport(b.drawError(
                            errorMessage(),
                            errorPrimaryLabel(),
                            getString(com.limelight.R.string.player_action_back),
                            primary,
                            retryHot,
                            backHot));
                }
            } else if (suppressed) {
                r.setTransportVisible(false);
            } else {
                boolean show = hudVisibility.isBarVisible(nowMonoMs, isUserPaused, false, false, immersiveDock);
                r.setTransportVisible(show);
                if (show && !immersiveDock) {
                    float x = pointerOnScreen ? b.texX(pointerU, pointerV) : Float.NaN;
                    boolean onBack = !Float.isNaN(x) && TransportBar.onBackButton(x);
                    boolean onBtn = !Float.isNaN(x) && TransportBar.onPlayPauseButton(x, showEp);
                    boolean onPrev = !Float.isNaN(x) && TransportBar.onPrevEpisodeButton(x, showEp);
                    boolean onNext = !Float.isNaN(x) && TransportBar.onNextEpisodeButton(x, showEp);
                    boolean onAdj = !Float.isNaN(x) && TransportBar.onAdjustButton(x, showAdj);
                    boolean onDm = !Float.isNaN(x) && TransportBar.onDanmakuButton(x, showAdj, showDm);
                    boolean onSpd = !Float.isNaN(x) && TransportBar.onSpeedButton(x, showAdj, showDm, showSpd);
                    boolean onQual = !Float.isNaN(x) && TransportBar.onQualityButton(x, showAdj, showDm, showSpd, showQual);
                    float hover = Float.isNaN(x) || onBack || onBtn || onPrev || onNext || onAdj || onDm || onSpd || onQual
                            ? Float.NaN
                            : TransportBar.trackFraction(x, showAdj, showDm, showEp, showSpd, showQual);
                    boolean hasPrev = episodeQueue.getCurrentIndex() > 0;
                    boolean hasNext = episodeQueue.getCurrentIndex() + 1 < episodeQueue.getAllItems().size();
                    float activeSpd = speedController.getActiveSpeed();
                    boolean spdBoosted = Math.abs(activeSpd - 1.0f) > 0.04f;
                    long displayPos = scrubCoordinator.effectivePositionMs(barPos, barDur);
                    r.postTransport(b.draw(
                            on, (int) displayPos, (int) barDur, hover, onBtn, title(),
                            getString(R.string.vr_bar_adjust),
                            getString(R.string.vr_bar_danmaku),
                            showAdj, showDm, danmakuOnUi, paletteOpenUi, onAdj, onDm,
                            showEp, hasPrev, hasNext, onPrev, onNext,
                            showSpd, speedController.formatLabel(), spdBoosted, onSpd, onBack,
                            showQual, resolveTransportQualityLabel(), isTransportQualityHighlighted(), onQual));
                }
            }
        }
        scheduleExactHudExpiry(isUserPaused, suppressed, immersiveDock);
        main.postDelayed(barTick, BAR_TICK_MS);
    }

    private String errorMessage() {
        return errorReason != null
                ? errorReason
                : getString(com.limelight.R.string.plugin_player_error_generic);
    }

    private String errorPrimaryLabel() {
        return getString(errorSwitchQuality
                ? com.limelight.R.string.plugin_action_switch_quality
                : com.limelight.R.string.action_retry);
    }

    private void tickDock(XrRenderer r, ExoPlayer p, boolean paletteDock, boolean immersiveDock) {
        boolean pwr = p.getPlayWhenReady();
        if (!errored) {
            dockErrorSummoned = false;
        }
        if (!paletteDock) {
            dockPrimed = false;
            dockLastPlayWhenReady = pwr;
            if (scrubCoordinator.isDockScrubbing()) {
                endDockScrub(Float.NaN);
            }
            return;
        }
        if (immersiveDock) {
            if (errored && !dockErrorSummoned) {
                dockErrorSummoned = true;
                r.summonPalette();
            }
            if (dockLastPlayWhenReady && !pwr && !errored && ready && !paletteOpenUi
                    && p.getPlaybackState() != Player.STATE_ENDED) {
                r.showNotice(getString(R.string.imm_notice_paused),
                        getString(R.string.imm_notice_paused_sub));
            }
        }
        dockLastPlayWhenReady = pwr;
        drawDock();
    }

    private void drawDock() {
        if (destroyed) {
            return;
        }
        XrRenderer r = renderer;
        ExoPlayer p = player;
        if (r == null || p == null || !r.isPaletteDock()) {
            return;
        }
        boolean open = paletteOpenUi;
        if (open && !dockLastOpen) {
            dockForce = true;
        }
        dockLastOpen = open;
        if (dockPrimed && !open && !scrubCoordinator.isAnyScrubbing() && !dockForce) {
            return;
        }
        TransportDock d = dock;
        if (d == null) {
            d = new TransportDock();
            dock = d;
        }
        long point = dockHover;
        float hx = TransportDock.pointX(point);
        float hy = TransportDock.pointY(point);
        boolean primary = errorSwitchQuality || errorCanRetry;
        int hot = TransportDock.hotAt(hx, hy, errored, primary);
        long dur = effectiveDurationMs();
        boolean seekable = !errored && isPlaybackSeekable(p) && dur > 0;
        if (scrubCoordinator.isDockScrubbing() && !Float.isNaN(hx)) {
            scrubCoordinator.updateDockScrub(TransportDock.scrubFraction(hx));
        }
        float scrub = scrubCoordinator.effectiveFraction();
        float hover = !scrubCoordinator.isAnyScrubbing() && seekable && hot == TransportDock.HOT_TRACK
                ? TransportDock.scrubFraction(hx) : Float.NaN;
        boolean on = playing();
        long pos = effectivePositionMs();
        String t = errored ? null : title();
        long key = errored ? 1 : 2;
        key = key * 31 + (on ? 1 : 0);
        key = key * 31 + pos / 1000;
        key = key * 31 + (dur > 0 ? pos * 896 / dur : 0);
        key = key * 31 + dur / 1000;
        key = key * 31 + (seekable ? 1 : 0);
        key = key * 31 + hot;
        key = key * 31 + (Float.isNaN(hover) ? -1 : Math.round(hover * 2000f));
        key = key * 31 + (Float.isNaN(scrub) ? -1 : Math.round(scrub * 2000f));
        key = key * 31 + (t != null ? t.hashCode() : 0);
        key = key * 31 + (errored && errorReason != null ? errorReason.hashCode() : 0);
        key = key * 31 + (primary ? 1 : 0) + (errorSwitchQuality ? 2 : 0);
        if (dockPrimed && !dockForce && key == dockDrawKey) {
            return;
        }
        ByteBuffer buf = errored
                ? d.drawError(errorMessage(), errorPrimaryLabel(),
                        getString(com.limelight.R.string.player_action_back), primary, hot)
                : d.draw(on, pos, dur, seekable, hot, hover, scrub, t);
        if (buf != null && r.postDock(buf, seekable)) {
            dockPrimed = true;
            dockForce = false;
            dockDrawKey = key;
        }
    }

    private void trackDockOnRenderThread(boolean open, float hoverX, float hoverY, int clickState) {
        XrRenderer rr = renderer;
        boolean on = open && rr != null && rr.isPaletteDock()
                && TransportDock.isPalettePoint(hoverX, hoverY);
        float x = on ? hoverX : Float.NaN;
        float y = on ? TransportDock.dockY(hoverY) : Float.NaN;
        if (rtDockScrub && clickState != 2) {
            rtDockScrub = false;
            final float endX = rtDockLastX;
            main.post(() -> endDockScrub(endX));
        }
        if (clickState == 1 && on) {
            final float px = x;
            final float py = y;
            if (TransportDock.onTrackBand(px, py)) {
                rtDockScrub = true;
                rtDockLastX = px;
            }
            main.post(() -> onDockPress(px, py));
        } else if (rtDockScrub && on) {
            rtDockLastX = x;
        }
        float step = rtDockScrub ? 2f : 6f;
        boolean was = !Float.isNaN(rtDockHoverX);
        if (on != was || (on && (Math.abs(x - rtDockHoverX) >= step
                || Math.abs(y - rtDockHoverY) >= step))) {
            rtDockHoverX = x;
            rtDockHoverY = y;
            dockHover = TransportDock.packPoint(x, y);
            if (dockRedrawPending.compareAndSet(false, true)) {
                main.post(dockRedrawTask);
            }
        }
    }

    private void onDockPress(float x, float y) {
        scrubCoordinator.onDockPressStart();
        ExoPlayer p = player;
        XrRenderer r = renderer;
        if (p == null || r == null || !r.isPaletteDock()) {
            return;
        }
        hudVisibility.onDockButtonPressed();
        if (errored) {
            boolean primary = errorSwitchQuality || errorCanRetry;
            if (primary && TransportDock.onErrorRetry(x, y)) {
                dockFeedback(r, true);
                onErrorPrimary();
            } else if (TransportDock.onErrorBack(x, y, primary)) {
                dockFeedback(r, true);
                saveProgress();
                finish();
                return;
            }
            tickBar();
            return;
        }
        int button = TransportDock.buttonAt(x, y);
        if (button == TransportDock.HOT_EXIT) {
            // Identical exit path to TransportBar.onBackButton so VR180/360 and flat dock both exit cleanly
            dockFeedback(r, true);
            saveProgress();
            finish();
            return;
        }
        if (button == TransportDock.HOT_PLAY) {
            dockFeedback(r, true);
            setPlaying(!playing());
        } else if (button == TransportDock.HOT_BACK || button == TransportDock.HOT_FWD) {
            boolean moved = seekBy(button == TransportDock.HOT_BACK ? -SEEK_STEP_MS : SEEK_STEP_MS);
            dockFeedback(r, moved);
        } else if (TransportDock.onTrackBand(x, y) && isPlaybackSeekable(p) && effectiveDurationMs() > 0) {
            scrubCoordinator.startDockScrub(TransportDock.scrubFraction(x), scrubListener);
            r.triggerPaletteHaptic(XrShared.PALETTE_HAPTIC_TICK);
        }
        tickBar();
    }

    private void endDockScrub(float x) {
        ExoPlayer p = player;
        float releaseFrac = Float.isNaN(x) ? Float.NaN : TransportDock.scrubFraction(x);
        boolean canCommit = p != null && !errored && isPlaybackSeekable(p);
        TransportScrubCoordinator.ReleaseAction action = scrubCoordinator.releaseDock(
                releaseFrac, effectiveDurationMs(), canCommit, scrubListener);
        if (action != TransportScrubCoordinator.ReleaseAction.END_SCRUB) {
            return;
        }
        if (p != null) {
            tickBar();
        }
    }

    private static void dockFeedback(XrRenderer r, boolean done) {
        r.triggerPaletteHaptic(done ? XrShared.PALETTE_HAPTIC_TICK : XrShared.PALETTE_HAPTIC_LIMIT);
        if (done) {
            r.playClickSound();
        }
    }

    private boolean seekBy(long deltaMs) {
        ExoPlayer p = player;
        if (p == null || errored || !isPlaybackSeekable(p)) {
            return false;
        }
        long to = effectivePositionMs() + deltaMs;
        long d = effectiveDurationMs();
        if (d > 1000L) {
            to = Math.min(d - 1000L, to);
        }
        long clamped = Math.max(0L, to);
        seekPlaybackTo(clamped, false);
        return true;
    }

    @Override
    public void onVrScroll(int clicks) {
        main.post(() -> {
            ExoPlayer p = player;
            XrRenderer r = renderer;
            if (p == null || r == null || !isPlaybackSeekable(p)) {
                return;
            }
            long deltaMs = -(long) clicks * SEEK_STEP_MS;
            long to = effectivePositionMs() + deltaMs;
            long d = effectiveDurationMs();
            if (d > 1000L) {
                to = Math.min(d - 1000L, to);
            }
            long clamped = Math.max(0L, to);
            int sec = Math.max(1, (int) (Math.abs(deltaMs) / 1000L));
            notice(getString(deltaMs >= 0 ? R.string.seek_forward_sec : R.string.seek_backward_sec, sec), null);
            seekPlaybackTo(clamped, false);
        });
    }

    @Override
    public void onVrExit() {
        main.post(this::finish);
    }

    @Override
    public void onVrLocalSummonControls() {
        main.post(() -> {
            if (player == null) {
                return;
            }
            XrRenderer r = renderer;
            boolean immDock = r != null && r.isImmersiveDock();
            hudVisibility.onExplicitWake(immDock);
            tickBar();
        });
    }

    @Override
    public void onVrLocalPlayPause() {
        main.post(() -> {
            ExoPlayer p = player;
            if (p == null || errored) {
                return;
            }
            boolean nextPlaying = !playing();
            setPlaying(nextPlaying);
            hudVisibility.onPlayPauseChanged(nextPlaying);
            tickBar();
        });
    }

    @Override
    public void onVrLocalWakeHud() {
        main.post(this::handleBlankCanvasTap);
    }

    @Override
    public void onVrLocalDismissHud() {
        main.post(this::handleBlankCanvasTap);
    }

    private void handleBlankCanvasTap() {
        ExoPlayer p = player;
        if (p == null) {
            return;
        }
        XrRenderer r = renderer;
        boolean immDock = r != null && r.isImmersiveDock();
        TransportVisibilityController.BlankTapOutcome outcome =
                hudVisibility.onBlankCanvasShortTap(immDock, isUserPausedState(p), errored);
        if (outcome == TransportVisibilityController.BlankTapOutcome.FOLD_TEMP_DOCK && r != null) {
            r.closePalette();
        }
        tickBar();
    }

    @Override
    public void onVrLocalTogglePalette() {
        main.post(() -> {
            hudVisibility.onExplicitPanelOpened();
            tickBar();
        });
    }

    @Override
    public void onVrLocalVolumeDelta(int deltaPct) {
        if (deltaPct == 0) {
            return;
        }
        main.post(() -> {
            android.media.AudioManager am =
                    (android.media.AudioManager) getSystemService(Context.AUDIO_SERVICE);
            if (am == null) {
                return;
            }
            int max = Math.max(1, am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC));
            int cur = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC);
            int step = Math.max(1, Math.round(max * Math.abs(deltaPct) / 100f));
            int next = Math.max(0, Math.min(max, cur + (deltaPct > 0 ? step : -step)));
            am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, next, 0);
            int pct = Math.round(next * 100f / max);
            postToPaletteWorker(() -> {
                if (palette != null) {
                    palette.syncExternalVolumePct(pct);
                    redrawPaletteIfAttachedOnWorker();
                }
            });
            notice("音量 " + pct + "%", null);
        });
    }

    @Override
    public void onVrLocalSpeedBoostChanged(boolean active) {
        main.post(() -> {
            float spd = active ? speedController.beginHoldBoost() : speedController.endHoldBoost();
            applyPlaybackSpeed(spd);
            if (active) {
                notice("2.0x 倍速快进", null);
            }
        });
    }

    @Override
    public void onVrLocalRecenter() {
        main.post(() -> {
            notice("已回正视角", null);
            postToPaletteWorker(() -> {
                if (palette != null) palette.resetSurroundToAuto();
            });
        });
    }

    @Override
    public void onVrLocalCycleSeat() {
        main.post(() -> {
            int nextSeat = (activeSeatPresetUi + 1) % 4;
            activeSeatPresetUi = nextSeat;
            XrRenderer r = renderer;
            if (r != null) {
                r.setCinemaSeatPreset(nextSeat);
                r.setCeilingLyingLock(nextSeat == XrRenderer.SEAT_PRESET_RECLINE);
            }
            android.preference.PreferenceManager.getDefaultSharedPreferences(this).edit()
                    .putInt(PreferenceConfiguration.VR_CINEMA_SEAT_PRESET_PREF_STRING, nextSeat)
                    .apply();
            postToPaletteWorker(() -> {
                if (palette != null) {
                    palette.syncExternalSeatPreset(nextSeat);
                    XrRenderer xr = renderer;
                    if (xr != null) redrawPaletteOnWorker(xr);
                }
            });
            // Matches XrRenderer.SEAT_PRESET_CENTER=0, FRONT=1, BACK=2, RECLINE=3
            String[] seatLabels = { "皇帝位", "前排沉浸", "后排全景", "躺平仰视" };
            notice("影院座位：" + seatLabels[nextSeat], null);
        });
    }

    @Override
    public void onVrLocalDepthStep(int deltaTenths) {
        if (deltaTenths == 0) return;
        postToPaletteWorker(() -> {
            if (palette == null) return;
            PaletteActionResult res = palette.stepDepthMultiplier(deltaTenths);
            XrRenderer r = renderer;
            if (r != null) {
                if (res.getStereoChanged()) {
                    applyPaletteStereoOnWorker(r);
                    pushOffloadParamsThrottledOnWorker(false);
                }
                if (res.getHapticKind() > XrShared.PALETTE_HAPTIC_NONE) {
                    r.triggerPaletteHaptic(res.getHapticKind());
                }
                if (res.getToastMessage() != null) {
                    r.showNotice(res.getToastMessage(), null);
                }
                redrawPaletteOnWorker(r);
            }
            if (res.getSaveGlobalSettings() && globalPaletteStore != null) {
                PaletteStore.saveGlobal(globalPaletteStore, palette.getGlobal());
            }
        });
    }

    @Override
    public void onVrLocalEpisodeStep(int delta) {
        if (delta == 0) return;
        main.post(() -> {
            PlaybackQueueItem target = delta > 0 ? episodeQueue.advanceToNext() : episodeQueue.stepPrevious();
            if (target == null) {
                notice(delta > 0 ? "已经是最后一集" : "已经是第一集", null);
                return;
            }
            switchToQueueItem(target);
        });
    }

    private void pushOffloadParamsThrottledOnWorker(boolean force) {
        String sid = activeOffloadSessionId;
        if (sid == null || sid.isEmpty() || palette == null) return;
        final float mult = palette.getEffectiveDepthMultTenths() / 10f;
        final float conv = palette.getGlobal().getPopoutOffsetHundredths() / 100f;
        final String host = PreferenceConfiguration.normalizeOffloadHost(palette.getGlobal().getOffloadHost());
        final String token = palette.getGlobal().getOffloadToken();
        final String eng = palette.getGlobal().getRenderEngine();
        final boolean inpaint = palette.getGlobal().getOffloadInpaint();
        final String vsrMode = palette.getGlobal().getOffloadVsrMode();
        final String vfiMode = palette.getGlobal().getOffloadVfiMode();
        offloadParamConflater.submit(new OffloadParamSnapshot(host, sid, mult, conv, eng, inpaint, token, vsrMode, vfiMode));
    }

    private int resolveOffloadAudioTrackIndex(PaletteAudioTrack selected, List<PaletteAudioTrack> tracks) {
        if (selected == null || tracks == null || tracks.isEmpty()) {
            return Math.max(0, activeOffloadAudioTrackIndex);
        }
        List<String> ids = new ArrayList<>(tracks.size());
        for (PaletteAudioTrack t : tracks) {
            ids.add(t.getId());
        }
        return RemoteStereoClient.resolveContainerAudioIndex(
                selected.getId(), ids, activeOffloadAudioTrackIndex);
    }

    private void ensureSyntheticOffloadAudioTracksOnWorker(int audioTrackCount, int activeIndex) {
        if (palette == null || audioTrackCount <= 1 || palette.getAudioTracks().size() > 1) {
            return;
        }
        List<PaletteAudioTrack> synthetic = new ArrayList<>(audioTrackCount);
        for (int i = 0; i < audioTrackCount; i++) {
            synthetic.add(new PaletteAudioTrack(
                    "offload_aud_" + i,
                    "音轨 " + (i + 1),
                    -1,
                    i,
                    false));
        }
        String defId = synthetic.get(Math.max(0, Math.min(activeIndex, audioTrackCount - 1))).getId();
        palette.setTracks(
                palette.getSubtitleTracks(),
                synthetic,
                palette.getSelectedSubtitleTrack() != null ? palette.getSelectedSubtitleTrack().getId() : null,
                defId,
                false);
        XrRenderer xr = renderer;
        if (xr != null) {
            redrawPaletteOnWorker(xr);
        }
    }

    private void applyRenderEngineChangeOnWorker(String targetEngine, String host) {
        final String normEngine = PreferenceConfiguration.normalizeRenderEngine(targetEngine);
        final String normHost = PreferenceConfiguration.normalizeOffloadHost(host);
        final String normToken = palette != null ? palette.getGlobal().getOffloadToken() : activeOffloadToken;
        activeOffloadHost = normHost;
        activeOffloadToken = normToken != null ? normToken.trim() : "";
        if (!RemoteStereoClient.isRemoteEngine(normEngine)) {
            offloadReqGen.incrementAndGet();
            offloadParamConflater.clearPending();
            final ActiveOffloadSession detached = offloadSessionTracker.detachActive();
            final String oldSid = detached != null ? detached.getSessionId() : activeOffloadSessionId;
            final String stopHost = detached != null ? detached.getHost() : normHost;
            final String stopToken = detached != null ? detached.getAuthToken() : activeOffloadToken;
            final long stopGen = detached != null ? detached.getGeneration() : activeOffloadServerGeneration;
            final long resumeMs = effectivePositionMs();
            activeOffloadSessionId = null;
            activeOffloadServerGeneration = 0L;
            activeOffloadCodec = RemoteStereoClient.DEFAULT_CODEC;
            activeOffloadAudioTrackIndex = 0;
            offloadHevcFallbackUsed = false;
            offloadBaseStartMs = 0L;
            offloadSeekInFlight = false;
            activeRenderEngine = PreferenceConfiguration.VR_RENDER_ENGINE_LOCAL;
            if (oldSid != null && !oldSid.isEmpty()) {
                offloadControlExecutor.execute(() -> RemoteStereoClient.stopSession(stopHost, oldSid, stopToken, stopGen));
                final String origUrl = activeDirectStreamUrl;
                final PluginPlayerSession ps = pluginSession;
                if (PluginHostGuards.isPluginSource(sourceKind) && ps != null) {
                    main.post(() -> {
                        checkShape = false;
                        // Hold STEREO_SRC_SBS while frozen remote Full-SBS frame stays on SurfaceTexture;
                        // flip back to local format on the exact first rendered local frame!
                        offloadStereoState.beginReturningToLocal();
                        syncPictureHold(renderer);
                        ps.rebuildCommittedAsync(resumeMs, true, new PluginPlayerSession.LoadCallback() {
                            @Override
                            public void onLoaded(LoadedPluginMedia media) {
                                swapPluginMedia(media, resumeMs);
                                notice("已切回头显本地 3D 推理", null);
                            }

                            @Override
                            public void onFailed(Throwable error) {
                                offloadStereoState.resetImmediate();
                                XrRenderer r = renderer;
                                if (r != null) {
                                    r.setStereoSourceFormat(XrShared.STEREO_SRC_AUTO);
                                    syncPictureHold(r);
                                }
                                notice("切回本地流失败：" + error.getMessage(), null);
                            }

                            @Override
                            public void onDiscarded() {}
                        });
                    });
                } else {
                    main.post(() -> {
                        checkShape = false;
                        offloadStereoState.beginReturningToLocal();
                        syncPictureHold(renderer);
                        ExoPlayer p = player;
                        if (p != null && origUrl != null && !origUrl.isEmpty()) {
                            if (http != null) {
                                http.setDefaultRequestProperties(activeDirectStreamHeaders);
                            }
                            recoveryCoordinator.onNewStreamLoadGeneration();
                            p.setPlaybackParameters(new PlaybackParameters(speedController.getActiveSpeed()));
                            p.setMediaItem(new MediaItem.Builder().setUri(Uri.parse(origUrl)).build(), resumeMs);
                            p.prepare();
                            p.setPlayWhenReady(true);
                        } else {
                            commitPendingOffloadStereoTransition();
                        }
                        notice("已切回头显本地 3D 推理", null);
                    });
                }
            } else {
                int[] flushed = offloadStereoState.abortEnteringOffload();
                main.post(() -> {
                    XrRenderer r = renderer;
                    if (flushed != null && r != null) {
                        DepthPlaybackSignals.dispatchVideoSizeChanged(r, flushed[0], flushed[1]);
                    }
                    syncPictureHold(r);
                });
            }
            return;
        }

        // Empty host guard: never send a dead HTTP request when no remote server address is configured.
        if (normHost.isEmpty()) {
            offloadReqGen.incrementAndGet();
            int[] flushed = offloadStereoState.abortEnteringOffload();
            activeRenderEngine = PreferenceConfiguration.VR_RENDER_ENGINE_LOCAL;
            if (palette != null) {
                palette.setRenderEngine(PreferenceConfiguration.VR_RENDER_ENGINE_LOCAL);
                XrRenderer xr = renderer;
                if (xr != null) redrawPaletteOnWorker(xr);
            }
            main.post(() -> {
                XrRenderer r = renderer;
                if (flushed != null && r != null) {
                    DepthPlaybackSignals.dispatchVideoSizeChanged(r, flushed[0], flushed[1]);
                }
                syncPictureHold(r);
                notice(getString(R.string.remote_host_unconfigured), null);
            });
            return;
        }

        // If already streaming from remote GPU on the same host, switch model live with ZERO reconnect!
        if (!isCurrentSourceEligibleForRemoteOffload()) {
            offloadReqGen.incrementAndGet();
            if (offloadStereoState.clearStartupHold()) {
                syncPictureHold(renderer);
            }
            return;
        }
        final String existingSid = activeOffloadSessionId;
        if (existingSid != null && !existingSid.isEmpty()) {
            activeRenderEngine = normEngine;
            pushOffloadParamsThrottledOnWorker(true);
            main.post(() -> notice("已热切换渲染模型：" + RemoteStereoClient.engineDisplayLabel(normEngine), null));
            return;
        }

        final int initialAudioTrack = palette != null
                ? resolveOffloadAudioTrackIndex(palette.getSelectedAudioTrack(), palette.getAudioTracks())
                : 0;
        offloadHevcFallbackUsed = false;
        final long curPos = effectivePositionMs();
        final long currentStartMs = Math.max(0L, curPos > 0L ? curPos : startMs);
        startOrRestartOffloadSessionOnWorker(
                normEngine, normHost, RemoteStereoClient.DEFAULT_CODEC, initialAudioTrack,
                currentStartMs, RemoteStereoClient.engineDisplayLabel(normEngine));
    }

    private void startOrRestartOffloadSessionOnWorker(
            String targetEngine,
            String targetHost,
            String requestedCodec,
            int requestedAudioTrackIndex,
            long startAtMs,
            String loadingSubLabel) {
        if (!isCurrentSourceEligibleForRemoteOffload()) {
            offloadReqGen.incrementAndGet();
            return;
        }
        final String normEngine = PreferenceConfiguration.normalizeRenderEngine(targetEngine);
        final String normHost = PreferenceConfiguration.normalizeOffloadHost(targetHost);
        final String normToken = palette != null ? palette.getGlobal().getOffloadToken().trim() : activeOffloadToken;
        if (normHost.isEmpty()) {
            int[] flushed = offloadStereoState.abortEnteringOffload();
            activeRenderEngine = PreferenceConfiguration.VR_RENDER_ENGINE_LOCAL;
            if (palette != null) {
                palette.setRenderEngine(PreferenceConfiguration.VR_RENDER_ENGINE_LOCAL);
                XrRenderer xr = renderer;
                if (xr != null) redrawPaletteOnWorker(xr);
            }
            main.post(() -> {
                XrRenderer r = renderer;
                if (flushed != null && r != null) {
                    DepthPlaybackSignals.dispatchVideoSizeChanged(r, flushed[0], flushed[1]);
                }
                syncPictureHold(r);
                notice(getString(R.string.remote_host_unconfigured), null);
            });
            return;
        }
        final String normCodec = RemoteStereoClient.normalizeCodec(requestedCodec);
        final int normAudioIdx = Math.max(0, requestedAudioTrackIndex);
        final String srcUrl = activeDirectStreamUrl;
        final Map<String, String> srcHeaders = activeDirectStreamHeaders;
        final PluginPlayerSession ps = PluginHostGuards.isPluginSource(sourceKind) ? pluginSession : null;
        final long knownDur = effectiveDurationMs();
        if (knownDur > 0L) {
            offloadSourceDurationMs = knownDur;
        }
        final long currentStartMs = Math.max(0L, startAtMs);
        final float mult = palette != null ? (palette.getEffectiveDepthMultTenths() / 10f) : 1.0f;
        final float conv = palette != null ? (palette.getGlobal().getPopoutOffsetHundredths() / 100f) : 0.0f;
        final boolean reqInpaint = palette != null && palette.getGlobal().getOffloadInpaint();
        final String reqVsrMode = palette != null
                ? palette.getGlobal().getOffloadVsrMode()
                : PreferenceConfiguration.DEFAULT_VR_REMOTE_VSR_MODE;
        final String reqVfiMode = palette != null
                ? palette.getGlobal().getOffloadVfiMode()
                : PreferenceConfiguration.DEFAULT_VR_REMOTE_VFI_MODE;
        if (ps == null && (srcUrl == null || srcUrl.isEmpty())) {
            int[] flushed = offloadStereoState.abortEnteringOffload();
            main.post(() -> {
                XrRenderer r = renderer;
                if (flushed != null && r != null) {
                    DepthPlaybackSignals.dispatchVideoSizeChanged(r, flushed[0], flushed[1]);
                }
                syncPictureHold(r);
                notice("远程渲染端仅支持网络/直链视频，已保持本地推理", null);
            });
            if (palette != null) {
                palette.setRenderEngine(PreferenceConfiguration.VR_RENDER_ENGINE_LOCAL);
            }
            return;
        }
        activeOffloadHost = normHost;
        activeOffloadToken = normToken;
        final long gen = offloadReqGen.incrementAndGet();
        offloadParamConflater.clearPending();
        offloadStereoState.beginConnectingOffload();
        main.post(() -> showLoadingNotice("正在连接远程渲染端…", loadingSubLabel));
        offloadControlExecutor.execute(() -> {
            if (gen != offloadReqGen.get() || isDestroyedOrFinishing()) {
                return;
            }
            final boolean hadPreviousSession = offloadSessionTracker.stopActiveNow();
            if (hadPreviousSession) {
                offloadBaseStartMs = currentStartMs;
                offloadSeekInFlight = true;
            }
            OffloadStartResult res = (ps != null)
                    ? ps.startRemoteOffloadSession(
                            normHost, currentStartMs, normEngine, mult, conv,
                            normCodec, normAudioIdx, reqInpaint, normToken, reqVsrMode, reqVfiMode)
                    : RemoteStereoClient.startSession(
                            normHost, srcUrl, srcHeaders, currentStartMs, normEngine, mult, conv,
                            normCodec, normAudioIdx, reqInpaint, normToken, reqVsrMode, reqVfiMode);
            if (!res.getOk() || res.getStreamUrl().isEmpty()) {
                if (gen != offloadReqGen.get() || isDestroyedOrFinishing()) {
                    return;
                }
                final String errCode = res.getError() != null ? res.getError() : "";
                final String reason;
                if ("non_direct_http_stream".equals(errCode)) {
                    reason = getString(R.string.remote_stereo_non_direct);
                } else if (RemoteStereoClient.ERR_DUAL_STREAM_NOT_SUPPORTED.equals(errCode)) {
                    reason = getString(R.string.remote_stereo_non_direct);
                } else if ("auth_required".equals(errCode)) {
                    reason = getString(R.string.remote_stereo_auth_required);
                } else if ("peer_denied".equals(errCode) || "lan_restricted".equals(errCode)) {
                    reason = getString(R.string.remote_stereo_peer_denied);
                } else if (errCode.startsWith("egress_blocked")) {
                    reason = getString(R.string.remote_stereo_egress_blocked);
                } else {
                    reason = getString(R.string.remote_stereo_unavailable);
                }
                if (hadPreviousSession) {
                    activeOffloadSessionId = null;
                    activeOffloadMediaId = null;
                    monotonicOffloadMaxRawMs = 0L;
                    activeRenderEngine = PreferenceConfiguration.VR_RENDER_ENGINE_LOCAL;
                    offloadBaseStartMs = 0L;
                    offloadSeekInFlight = false;
                }
                main.post(() -> {
                    cancelAndDismissLoadingNotice();
                    notice(reason, normHost);
                    if (hadPreviousSession) {
                        checkShape = false;
                        offloadStereoState.beginReturningToLocal();
                        syncPictureHold(renderer);
                        reloadOriginalStreamForFallback(currentStartMs);
                    } else {
                        int[] flushed = offloadStereoState.abortEnteringOffload();
                        XrRenderer r = renderer;
                        if (flushed != null && r != null) {
                            DepthPlaybackSignals.dispatchVideoSizeChanged(r, flushed[0], flushed[1]);
                        }
                        syncPictureHold(r);
                    }
                    postToPaletteWorker(() -> {
                        if (palette != null) {
                            palette.setRenderEngine(PreferenceConfiguration.VR_RENDER_ENGINE_LOCAL);
                            XrRenderer xr = renderer;
                            if (xr != null) redrawPaletteOnWorker(xr);
                        }
                    });
                });
                return;
            }
            boolean startStillValid = (gen == offloadReqGen.get() && !isDestroyedOrFinishing());
            if (!offloadSessionTracker.commitOrStopStale(normHost, res.getSessionId(), startStillValid, normToken, res.getGeneration())) {
                return;
            }
            final String resolvedEngine = !res.getEngine().isEmpty() ? res.getEngine() : normEngine;
            final String resolvedSid = res.getSessionId();
            activeOffloadServerGeneration = res.getGeneration();
            activeRenderEngine = resolvedEngine;
            activeOffloadCodec = RemoteStereoClient.normalizeCodec(res.getCodec());
            activeOffloadAudioTrackIndex = Math.max(0, res.getAudioTrackIndex());
            if (res.getDurationMs() > 0L && offloadSourceDurationMs <= 0L) {
                offloadSourceDurationMs = res.getDurationMs();
            }
            final int serverAudioTracks = res.getAudioTracks();
            final int resolvedAudioIdx = activeOffloadAudioTrackIndex;
            if (serverAudioTracks > 1) {
                postToPaletteWorker(() -> ensureSyntheticOffloadAudioTracksOnWorker(serverAudioTracks, resolvedAudioIdx));
            }
            main.post(() -> {
                if (gen != offloadReqGen.get() || isDestroyedOrFinishing()) {
                    return;
                }
                ExoPlayer p = player;
                XrRenderer r = renderer;
                if (p != null && r != null && !destroyed) {
                    cancelAndDismissLoadingNotice();
                    checkShape = false;
                    String mediaId = OffloadStereoTransitionState.offloadMediaId(gen);
                    activeOffloadSessionId = resolvedSid;
                    offloadBaseStartMs = currentStartMs;
                    cachedPositionMs = 0L;
                    prepareRemoteOffloadMediaSource(p, mediaId, res.getStreamUrl(), normToken);
                    offloadSeekInFlight = false;
                    armOffloadWatchdogOnMain(gen, currentStartMs, hadPreviousSession);
                    p.setPlayWhenReady(true);
                    notice("已切换远程渲染：" + RemoteStereoClient.engineDisplayLabel(resolvedEngine)
                            + " (" + activeOffloadCodec.toUpperCase(Locale.US) + ")", null);
                    tickBar();
                } else {
                    offloadSeekInFlight = false;
                    offloadStereoState.abortEnteringOffload();
                    syncPictureHold(r);
                }
            });
        });
    }

    @Override
    public void onVrLocalSeek(int deltaSec) {
        if (deltaSec == 0) {
            return;
        }
        main.post(() -> {
            ExoPlayer p = player;
            XrRenderer r = renderer;
            if (p == null || r == null || errored || !isPlaybackSeekable(p)) {
                return;
            }
            long to = effectivePositionMs() + (long) deltaSec * 1000L;
            long d = effectiveDurationMs();
            if (d > 1000L) {
                to = Math.min(d - 1000L, to);
            }
            long clamped = Math.max(0L, to);
            int absSec = Math.abs(deltaSec);
            notice(getString(deltaSec >= 0 ? R.string.seek_forward_sec : R.string.seek_backward_sec, absSec), null);
            seekPlaybackTo(clamped, false);
        });
    }

    @Override
    public void onVrScreenAdjustChanged(boolean active) {
        screenAdjusting = active;
        XrRenderer r = renderer;
        if (active && r != null) {
            r.setTransportVisible(false);
        }
        main.post(this::tickBar);
    }

    @Override
    public void onVrLocalToggleDanmaku() {
        toggleDanmakuFromUi();
    }

    @Override
    public void onVrScreenDimensionsSaved(float fovDeg, float distM, float nominalWidthM) {
        if (paletteWorkerClosed) {
            return;
        }
        if (paletteMailbox.offerSavedScreenDims(fovDeg, distM, nominalWidthM)) {
            Handler h = paletteHandler;
            if (h != null && !paletteWorkerClosed) {
                h.post(paletteDrainTask);
            }
        }
    }

    @Override
    public void onVrDepthModelUnavailable() {
        depthModelUnavailableUi = true;
        final XrRenderer r = renderer;
        if (r != null) {
            r.showNotice(getString(R.string.vr_depth_unavailable_toast), null);
        }
        postToPaletteWorker(() -> {
            if (palette != null) {
                palette.setDepthModelUnavailable(true);
                syncDanmakuContextOnWorker();
                if (r != null) {
                    applyPaletteStereoOnWorker(r);
                    redrawPaletteOnWorker(r);
                }
            }
        });
    }

    @Override
    public void onVrDanmakuUnavailable() {
        danmakuGlUnavailableUi = true;
        DanmakuSessionManager dm = danmakuManager;
        if (dm != null) {
            dm.markGlUnavailable();
        }
        final XrRenderer r = renderer;
        if (r != null) {
            r.showNotice(getString(R.string.vr_danmaku_unavailable_toast), null);
        }
        postToPaletteWorker(() -> {
            if (palette != null) {
                palette.setDanmakuGlUnavailable(true);
                syncDanmakuPreviewOnWorker();
                if (r != null) {
                    redrawPaletteOnWorker(r);
                }
            }
        });
    }

    @Override
    public void onVrSubtitleUnavailable() {
        subtitleGlUnavailableUi = true;
        SubtitleSessionManager sm = subtitleManager;
        if (sm != null) {
            sm.markGlUnavailable();
        }
        final XrRenderer r = renderer;
        if (r != null) {
            r.showNotice(getString(R.string.vr_subtitle_unavailable_toast), null);
        }
        postToPaletteWorker(() -> {
            if (palette != null) {
                palette.setSubtitleGlUnavailable(true);
                if (r != null) {
                    redrawPaletteOnWorker(r);
                }
            }
        });
    }

    @Override
    public void onVrContentDepthPhi(float phiDeg) {
        latestContentPhiUi = phiDeg;
        DanmakuSessionManager dm = danmakuManager;
        if (dm != null) {
            dm.offerContentPhiFromRenderThread(phiDeg);
        }
    }

    @Override
    public void onVrTransportYieldChanged(float yieldVFrac) {
        TransportBar b = bar;
        if (b != null) {
            b.setYieldVFrac(yieldVFrac);
        }
    }

    /**
     * Selects the §6.13 / F3 per-position hover hint string resource:
     * CROSS (or either ABOVE↔BELOW fallback where gap/rows are locked) shows width-only hint;
     * non-fallback ABOVE/BELOW strip shows grip + stick hint.
     */
    public static int selectDanmakuHoverHintRes(int effectivePos, int clampMask) {
        if (effectivePos == XrShared.DANMAKU_POS_SURROUND) {
            return R.string.vr_toast_dmzone_hover_hint_surround;
        }
        boolean fallback = (clampMask & (XrShared.DANMAKU_CLAMP_FALLBACK_ABOVE
                | XrShared.DANMAKU_CLAMP_FALLBACK_BELOW)) != 0;
        if (effectivePos == XrShared.DANMAKU_POS_CROSS || fallback) {
            return R.string.vr_toast_dmzone_hover_hint_cross;
        }
        return R.string.vr_toast_dmzone_hover_hint_strip;
    }

    @Override
    public void onVrDanmakuZoneDrag(boolean active, int axis, float overhangDeg, float gapDeg,
                                    int rows, boolean saved, boolean undone, boolean hover,
                                    int effectivePos, int clampMask) {
        boolean wasDragging = dmZoneDragging;
        dmZoneDragging = active;
        final XrRenderer r = renderer;
        if (active && !wasDragging && r != null) {
            r.setTransportVisible(false);
            main.post(this::tickBar);
        } else if (!active && wasDragging) {
            main.post(this::tickBar);
        }
        postToPaletteWorker(() -> {
            if (palette == null) {
                return;
            }
            if (hover && !lastDmZoneHoverOnWorker && !active
                    && globalPaletteStore != null
                    && PaletteStore.consumeDanmakuHoverHintAllowed(globalPaletteStore)
                    && r != null) {
                r.showNotice(getString(selectDanmakuHoverHintRes(effectivePos, clampMask)), null);
            }
            lastDmZoneHoverOnWorker = hover;
            if (saved) {
                palette.applyDirectZoneResult(overhangDeg, gapDeg, rows, clampMask);
                if (globalPaletteStore != null) {
                    PaletteStore.saveGlobal(globalPaletteStore, palette.getGlobal());
                }
                syncDanmakuContextOnWorker();
                if (r != null) {
                    redrawPaletteOnWorker(r);
                }
            } else if (undone) {
                palette.applyDirectZoneResult(overhangDeg, gapDeg, rows, clampMask);
                syncDanmakuContextOnWorker();
                if (r != null) {
                    r.showNotice(getString(R.string.vr_toast_dmzone_undone), null);
                    redrawPaletteOnWorker(r);
                }
            } else {
                palette.syncDirectZoneDrag(active, axis, overhangDeg, gapDeg, rows, clampMask);
                if (active) {
                    syncDanmakuContextOnWorker();
                }
                if (r != null) {
                    redrawPaletteOnWorker(r);
                }
            }
        });
    }

    @Override
    public void onVrSurroundDanmakuDrag(boolean active, int axis, boolean manual,
                                        float azOffsetDeg, float elevDeg, float radiusM,
                                        boolean saved, boolean undone, boolean hover,
                                        boolean resetToAuto) {
        boolean wasDragging = dmZoneDragging;
        if (active || wasDragging) {
            dmZoneDragging = active;
        }
        final XrRenderer r = renderer;
        if (active && !wasDragging && r != null) {
            r.setTransportVisible(false);
            main.post(this::tickBar);
        } else if (!active && wasDragging) {
            main.post(this::tickBar);
        }
        postToPaletteWorker(() -> {
            if (palette == null) {
                return;
            }
            if (resetToAuto) {
                palette.resetSurroundToAuto();
                if (globalPaletteStore != null) {
                    PaletteStore.saveGlobal(globalPaletteStore, palette.getGlobal());
                }
                syncDanmakuContextOnWorker();
                if (r != null) {
                    redrawPaletteOnWorker(r);
                }
                return;
            }
            if (hover && !lastDmZoneHoverOnWorker && !active
                    && globalPaletteStore != null
                    && PaletteStore.consumeDanmakuHoverHintAllowed(globalPaletteStore)
                    && r != null) {
                r.showNotice(getString(selectDanmakuHoverHintRes(XrShared.DANMAKU_POS_SURROUND, 0)), null);
            }
            lastDmZoneHoverOnWorker = hover;
            if (saved) {
                palette.applySurroundSphereResult(manual, azOffsetDeg, elevDeg, radiusM);
                if (globalPaletteStore != null) {
                    PaletteStore.saveGlobal(globalPaletteStore, palette.getGlobal());
                }
                syncDanmakuContextOnWorker();
                if (r != null) {
                    redrawPaletteOnWorker(r);
                }
            } else if (undone) {
                palette.applySurroundSphereResult(manual, azOffsetDeg, elevDeg, radiusM);
                syncDanmakuContextOnWorker();
                if (r != null) {
                    r.showNotice(getString(R.string.vr_toast_dmzone_undone), null);
                    redrawPaletteOnWorker(r);
                }
            } else {
                palette.syncSurroundSphereDrag(active, axis, manual, azOffsetDeg, elevDeg, radiusM);
                if (active) {
                    syncDanmakuContextOnWorker();
                }
                if (r != null) {
                    redrawPaletteOnWorker(r);
                }
            }
        });
    }

    /**
     * Runs on the XR render thread every frame: strictly lock-free and zero-allocation.
     * Offers raw input into [paletteMailbox] and wakes the dedicated palette worker only when
     * visual/hover state changed or a discrete input event arrived.
     */
    @Override
    public void onVrPaletteFrame(boolean open, boolean pinned, boolean handTrackingMode,
                                 boolean dimFallback, float hoverX, float hoverY,
                                 int clickState, int rowStep, boolean rowReset,
                                 int tabStep, int pageStep) {
        if (handTrackingMode != handTrackingModeUi) {
            handTrackingModeUi = handTrackingMode;
            main.post(this::tickBar);
        }
        activePalettePinnedUi = pinned;
        boolean hoveredOnDockOrPalette = open && hoverX >= 0f && hoverX <= TransportDock.TEX_W
                && hoverY >= -TransportDock.TEX_H;
        boolean dockScrubNow = rtDockScrub || scrubCoordinator.isDockScrubbing();
        if (open) {
            main.post(() -> hudVisibility.onDockPointerState(hoveredOnDockOrPalette, dockScrubNow));
        }
        trackDockOnRenderThread(open, hoverX, hoverY, clickState);
        if (paletteWorkerClosed) {
            return;
        }
        if (paletteMailbox.offerFromRenderThread(
                open, pinned, handTrackingMode, dimFallback,
                hoverX, hoverY, clickState, rowStep, rowReset, tabStep, pageStep)) {
            Handler h = paletteHandler;
            if (h != null && !paletteWorkerClosed) {
                h.post(paletteDrainTask);
            }
        }
    }

    @Override
    public void onVrPaletteRaiseToggled(boolean enabled, boolean showToast) {
        final XrRenderer r = renderer;
        if (showToast && r != null) {
            r.showNotice(getString(enabled ? R.string.vr_toast_raise_on : R.string.vr_toast_raise_off), null);
        }
        postToPaletteWorker(() -> {
            if (globalPaletteStore != null) {
                PaletteStore.setRaiseToShowEnabled(globalPaletteStore, enabled);
            }
        });
    }

    @Override
    public void onVrPaletteUntrackedToast() {
        final XrRenderer r = renderer;
        if (r != null) {
            r.showNotice(getString(paletteOnRightHandUi
                    ? R.string.vr_toast_palette_untracked_right
                    : R.string.vr_toast_palette_untracked_left), null);
        }
    }

    @Override
    public void onVrScreenGeometryChanged(float elevDeg, float pitchDeg,
                                          float belowSubtitleReserveDeg) {
        liveScreenGeometry.updateFromRenderer(elevDeg, pitchDeg, belowSubtitleReserveDeg);
        final XrRenderer r = renderer;
        postToPaletteWorker(() -> {
            if (palette != null) {
                liveScreenGeometry.applyToPalette(palette);
                syncDanmakuContextOnWorker();
                // A9: Only attempt redraw while palette is open; PaletteRenderer.drawIfChanged
                // hashes displayed layout values (not raw elevation) so dragging stays 0-redraw
                // unless displayed fallback/rows/gap/width actually changes.
                if (r != null && palette.isOpen()) {
                    redrawPaletteOnWorker(r);
                }
            }
        });
    }

    @Override
    public void onVrPaletteLeftHandHint() {
        final XrRenderer r = renderer;
        postToPaletteWorker(() -> {
            if (globalPaletteStore != null
                    && PaletteStore.consumeLeftHandDiscoveryHint(globalPaletteStore)
                    && r != null) {
                r.showNotice(getString(paletteOnRightHandUi
                        ? R.string.vr_toast_right_hand_discovery
                        : R.string.vr_toast_left_hand_discovery), null);
            }
        });
    }

    // ---- G2 VR Quick Palette worker (single-thread confined: zero render-thread contention) ----

    private void postToPaletteWorker(Runnable r) {
        Handler h = paletteHandler;
        if (h != null && !paletteWorkerClosed) {
            h.post(r);
        }
    }

    private void drainPaletteOnWorker() {
        if (paletteWorkerClosed || palette == null) {
            return;
        }
        XrRenderer r = renderer;
        if (r == null) {
            return;
        }
        if (!paletteMailbox.drainOnWorker(paletteDrained)) {
            return;
        }
        boolean wasOpen = paletteOpenUi;
        StereoSourceFormat prevSourceFormat = palette.getEffectiveSourceFormat();
        syncControllerLookOnWorker(r);
        PaletteActionResult res = PaletteMailboxKt.applyDrainedPaletteInput(palette, paletteDrained);
        if (paletteDrained.screenDimsSaved) {
            syncDanmakuContextOnWorker();
            syncSubtitleContextOnWorker();
        }
        if (res == null) {
            redrawPaletteOnWorker(r);
            return;
        }

        paletteOpenUi = palette.isOpen();
        danmakuOnUi = palette.getGlobal().getDanmakuOn();
        activeSourceFormatUi = palette.getEffectiveSourceFormat();

        if (res.getHandModeChanged()) {
            applyHandModeOnWorker(r);
        }

        redrawPaletteOnWorker(r);

        boolean editedNow = res.getStereoChanged() || res.getSourceFormatChanged()
                || res.getProxy4kChanged() || res.getRenderEngineChanged()
                || res.getOffloadParamsChanged()
                || res.getScreenChanged() || res.getEnvironmentChanged()
                || res.getSeatPresetChanged() || res.getRecenterRequested()
                || res.getAspectRatioChanged() || res.getVolumeChanged()
                || res.getPlaybackSpeedChanged() || res.getSingleLoopChanged()
                || res.getDanmakuChanged() || res.getSubtitleStyleChanged()
                || res.getSubtitleTrackChanged() || res.getAudioTrackChanged()
                || res.getImmersiveComfortChanged() || res.getHandModeChanged();
        if (editedNow) {
            r.markPaletteEdited();
            main.post(hudVisibility::onPanelSettingsInteracted);
        }
        if (wasOpen && !paletteOpenUi) {
            rtDockHoverX = Float.NaN;
            rtDockHoverY = Float.NaN;
            dockHover = TransportDock.NO_POINT;
            main.post(() -> {
                hudVisibility.onPanelClosed();
                tickBar();
            });
        }
        if (res.getImmersiveComfortChanged()) {
            applyImmersiveComfortOnWorker(r);
        }

        if (res.getSourceFormatChanged()) {
            StereoSourceFormat curFmt = palette.getEffectiveSourceFormat();
            if (curFmt != StereoSourceFormat.AUTO) {
                circuitBreakRemoteForNonAutoOnWorker();
            } else if (prevSourceFormat != StereoSourceFormat.AUTO
                    && RemoteStereoClient.isRemoteEngine(palette.getGlobal().getRenderEngine())) {
                GlobalPaletteSettings g = palette.getGlobal();
                applyRenderEngineChangeOnWorker(g.getRenderEngine(), g.getOffloadHost());
            }
        }
        if (res.getStereoChanged() || res.getSourceFormatChanged()) {
            applyPaletteStereoOnWorker(r);
            if (res.getStereoChanged() && isCurrentSourceEligibleForRemoteOffload()) {
                pushOffloadParamsThrottledOnWorker(false);
            }
            if (res.getSourceFormatChanged()) {
                updateTransportBarAspect();
            }
        }
        if (res.getRenderEngineChanged()) {
            GlobalPaletteSettings g = palette.getGlobal();
            applyRenderEngineChangeOnWorker(g.getRenderEngine(), g.getOffloadHost());
        }
        if (res.getOffloadParamsChanged() && isCurrentSourceEligibleForRemoteOffload()) {
            pushOffloadParamsThrottledOnWorker(true);
        }
        if (res.getScreenGiantChanged()) {
            GlobalPaletteSettings g = palette.getGlobal();
            r.setLocalScreenGiant(g.getScreenGiant(),
                    g.getScreenFovDeg(), g.getScreenDistM(), g.getScreenCurvaturePct() / 100f,
                    palette.getScreenNominalWidthM());
        } else if (res.getScreenChanged()) {
            GlobalPaletteSettings g = palette.getGlobal();
            r.setLocalScreenDimensions(
                    g.getScreenFovDeg(), g.getScreenDistM(), g.getScreenCurvaturePct() / 100f,
                    palette.getScreenNominalWidthM());
        }
        if (res.getEnvironmentChanged() && globalPaletteStore != null) {
            GlobalPaletteSettings g = palette.getGlobal();
            PaletteEnvironment env = g.getEnvironment();
            int envCell = PaletteStore.envCellFor(globalPaletteStore, env, g.getRoomEnvId());
            r.setLocalEnvironment(envCell, env == PaletteEnvironment.DIM);
        }
        if (res.getSeatPresetChanged()) {
            int seat = palette.getGlobal().getSeatPreset();
            activeSeatPresetUi = seat;
            r.setCinemaSeatPreset(seat);
            r.setCeilingLyingLock(seat == XrRenderer.SEAT_PRESET_RECLINE);
        }
        if (res.getRecenterRequested()) {
            r.recenterScreen();
        }
        if (res.getAspectRatioChanged()) {
            ScreenAspectMode aspectMode = palette.getAspectRatioMode();
            activeAspectModeUi = aspectMode;
            r.setAspectRatioOverride(aspectMode.getOverrideWOverH());
            updateTransportBarAspect();
            syncDanmakuContextOnWorker();
            syncSubtitleContextOnWorker();
        }
        if (res.getVolumeChanged()) {
            final int volPct = palette.getVolumePct();
            main.post(() -> applyMusicVolumePct(volPct));
        }
        if (res.getPlaybackSpeedChanged()) {
            final float nextSpd = palette.getPlaybackSpeed();
            main.post(() -> {
                speedController.setSpeed(nextSpd);
                applyPlaybackSpeed(nextSpd);
            });
        }
        if (res.getSingleLoopChanged()) {
            final boolean loopOn = palette.getSingleLoop();
            singleLoopUi = loopOn;
            main.post(() -> {
                ExoPlayer p = player;
                if (p != null) {
                    p.setRepeatMode(episodeQueue.recommendedRepeatMode(loopOn));
                }
            });
        }
        if (res.getDanmakuRetryRequested()) {
            DanmakuSessionManager dm = danmakuManager;
            if (dm != null) {
                dm.retryFetch();
            }
        }
        if (res.getSubtitleRetryRequested()) {
            SubtitleSessionManager sm = subtitleManager;
            if (sm != null) {
                sm.retryActiveExternalTrack();
            }
        }
        final String qualityRequest = res.getQualityRequestId();
        if (qualityRequest != null) {
            main.post(() -> {
                if (qualitySwitcher != null) {
                    qualitySwitcher.request(qualityRequest);
                }
            });
        }
        if (res.getOpenAllFilesSettingsRequested()) {
            main.post(() -> {
                try {
                    awaitingAllFilesSettingsReturn = true;
                    startActivity(LocalSidecarResolver.createAllFilesAccessIntent(this));
                } catch (Exception e) {
                    awaitingAllFilesSettingsReturn = false;
                    LimeLog.warning("depth3d: unable to open all-files access settings: " + e.getClass().getSimpleName());
                }
            });
        }
        int curTab = palette.getActiveTab();
        boolean tabOrOpenChanged = (wasOpen != paletteOpenUi) || (curTab != lastPaletteTabOnWorker);
        lastPaletteTabOnWorker = curTab;
        if (tabOrOpenChanged || res.getDanmakuChanged() || res.getStereoChanged()
                || res.getSourceFormatChanged() || res.getScreenChanged() || res.getEnvironmentChanged()) {
            syncDanmakuContextOnWorker();
        }
        if (res.getFloatOrLayerChanged() && !palette.getDanmakuGlUnavailable()
                && palette.getGlobal().getDanmakuOn()) {
            DanmakuSessionManager dm = danmakuManager;
            if (dm != null) {
                dm.pulseDepthPreview(3000L);
            }
        }
        if (res.getSubtitleTrackChanged()) {
            syncActiveSubtitleSelectionOnWorker();
        }
        if (res.getSubtitleStyleChanged() || res.getStereoChanged()
                || res.getSourceFormatChanged() || res.getScreenChanged() || res.getSubtitleTrackChanged()) {
            syncSubtitleContextOnWorker();
        }
        if (res.getHapticKind() > XrShared.PALETTE_HAPTIC_NONE) {
            r.triggerPaletteHaptic(res.getHapticKind());
        }
        if (res.getClickSound()) {
            r.playClickSound();
        }
        if (res.getToastMessage() != null) {
            r.showNotice(res.getToastMessage(), null);
        }

        int saveFlags = paletteSaveDebouncer.onFrameResult(
                palette.isOpen(),
                paletteDrained.clickState,
                res.getSaveGlobalSettings(),
                res.getSaveVideoOverrides());
        handleSaveDirectiveOnWorker(saveFlags);
        palettePendingSaves.publish(
                paletteSaveDebouncer.getGlobalDirty(),
                palette.getGlobal(),
                paletteSaveDebouncer.getVideoDirty(),
                currentVideoKey,
                palette.getVideo());

        final boolean applySub = res.getSubtitleTrackChanged();
        final boolean applyAud = res.getAudioTrackChanged();
        final boolean barRefresh = (wasOpen != paletteOpenUi) || res.getDanmakuChanged();
        if (applyAud && activeOffloadSessionId != null && !activeOffloadSessionId.isEmpty()) {
            PaletteAudioTrack selAud = palette.getSelectedAudioTrack();
            int nextAudioIdx = resolveOffloadAudioTrackIndex(selAud, palette.getAudioTracks());
            if (nextAudioIdx != activeOffloadAudioTrackIndex) {
                long resumePos = Math.max(0L, effectivePositionMs());
                startOrRestartOffloadSessionOnWorker(
                        activeRenderEngine, activeOffloadHost, activeOffloadCodec, nextAudioIdx,
                        resumePos, selAud != null ? selAud.getLabel() : ("音轨 " + (nextAudioIdx + 1)));
            }
        }
        if (applySub || (applyAud && (activeOffloadSessionId == null || activeOffloadSessionId.isEmpty()))) {
            // Never an unsupported track: the palette steps past those, saying so
            PaletteAudioTrack selAud = palette.getSelectedAudioTrack();
            final TrackSelectorPlan plan = PaletteTrackManager.planSelection(
                    !palette.getSubtitleTracks().isEmpty(),
                    palette.getSelectedSubtitleTrack(),
                    selAud);
            main.post(() -> {
                applyExoTrackSelectionPlan(latestTracks, plan);
                if (barRefresh) {
                    tickBar();
                }
            });
        } else if (barRefresh) {
            main.post(this::tickBar);
        }
    }

    private void handleSaveDirectiveOnWorker(int flags) {
        if (flags == 0 || palette == null) {
            return;
        }
        Handler h = paletteHandler;
        if ((flags & PaletteSaveDebouncer.FLAG_FLUSH_GLOBAL) != 0 && globalPaletteStore != null) {
            if (h != null) {
                h.removeCallbacks(paletteFlushSaveTask);
            }
            PaletteStore.saveGlobal(globalPaletteStore, palette.getGlobal());
        }
        if ((flags & PaletteSaveDebouncer.FLAG_FLUSH_VIDEO) != 0
                && videoPaletteStore != null && currentVideoKey != null) {
            PaletteStore.saveVideoOverrides(videoPaletteStore, currentVideoKey, palette.getVideo());
        }
        if ((flags & PaletteSaveDebouncer.FLAG_SCHEDULE_DEBOUNCE) != 0 && h != null) {
            h.removeCallbacks(paletteFlushSaveTask);
            h.postDelayed(paletteFlushSaveTask, PaletteSaveDebouncer.DEBOUNCE_MS);
        }
    }

    private void flushPaletteSavesOnWorker() {
        int flags = paletteSaveDebouncer.onDebounceTimeout();
        handleSaveDirectiveOnWorker(flags);
        if (palette != null) {
            palettePendingSaves.publish(
                    paletteSaveDebouncer.getGlobalDirty(),
                    palette.getGlobal(),
                    paletteSaveDebouncer.getVideoDirty(),
                    currentVideoKey,
                    palette.getVideo());
        }
    }

    /**
     * Non-blocking (0 ms wait) flush for onDestroy: drains the latest lock-free dirty snapshot
     * and commits via SharedPreferences.Editor.apply() without blocking the main thread.
     */
    private void flushPendingPaletteSavesOnDestroy() {
        PendingPaletteSaveSnapshot snap = palettePendingSaves.drainForDestroy();
        if (snap == null) {
            return;
        }
        if (snap.getGlobal() != null && globalPaletteStore != null) {
            PaletteStore.saveGlobal(globalPaletteStore, snap.getGlobal());
        }
        if (snap.getVideo() != null && snap.getVideoKey() != null && videoPaletteStore != null) {
            PaletteStore.saveVideoOverrides(videoPaletteStore, snap.getVideoKey(), snap.getVideo());
        }
    }

    private void updateTransportBarAspect() {
        TransportBar b = bar;
        int w = sessionW, h = sessionH;
        if (b != null && w > 0 && h > 0) {
            b.setDisplayAspect(PaletteController.effectiveVideoAspect(w, h, activeSourceFormatUi, activeAspectModeUi));
        }
    }

    private PaletteStrings buildPaletteStrings() {
        return new PaletteStrings(
                getString(R.string.vr_palette_tab_3d),
                getString(R.string.vr_palette_tab_screen),
                getString(R.string.vr_palette_tab_danmaku),
                getString(R.string.vr_palette_tab_sub_audio),
                getString(R.string.vr_palette_row_strength),
                getString(R.string.vr_palette_row_source),
                getString(R.string.vr_palette_row_float),
                getString(R.string.vr_palette_row_layer),
                getString(R.string.settings_depth_off),
                getString(R.string.settings_depth_soft),
                getString(R.string.settings_depth_standard),
                getString(R.string.settings_depth_strong),
                getString(R.string.vr_palette_source_auto),
                getString(R.string.vr_palette_source_sbs),
                getString(R.string.vr_palette_source_ou),
                getString(R.string.vr_palette_float_auto),
                getString(R.string.vr_palette_float_flat),
                getString(R.string.vr_palette_layer_off),
                getString(R.string.vr_palette_layer_shallow),
                getString(R.string.vr_palette_layer_medium),
                getString(R.string.vr_palette_layer_deep),
                getString(R.string.vr_palette_row_size),
                getString(R.string.vr_palette_row_dist),
                getString(R.string.vr_palette_row_curve),
                getString(R.string.vr_palette_row_env),
                getString(R.string.vr_screen_preset_small),
                getString(R.string.vr_screen_preset_medium),
                getString(R.string.vr_screen_preset_large),
                getString(R.string.vr_screen_preset_giant),
                getString(R.string.settings_curved_flat_label),
                getString(R.string.vr_curve_disabled_in_room),
                getString(R.string.vr_curve_unsupported_headset),
                getString(R.string.vr_palette_env_passthrough),
                getString(R.string.vr_palette_env_dim),
                getString(R.string.vr_palette_env_theater),
                getString(R.string.vr_palette_env_void),
                getString(R.string.vr_palette_row_danmaku),
                getString(R.string.vr_palette_row_area),
                getString(R.string.vr_palette_row_opacity),
                getString(R.string.vr_palette_danmaku_more),
                getString(R.string.vr_palette_danmaku_back),
                getString(R.string.vr_palette_toggle_on),
                getString(R.string.vr_palette_toggle_off),
                getString(R.string.vr_palette_area_full),
                getString(R.string.vr_palette_area_half),
                getString(R.string.vr_palette_area_quarter),
                getString(R.string.vr_palette_row_font_size),
                getString(R.string.vr_palette_row_speed),
                getString(R.string.vr_palette_row_block),
                getString(R.string.vr_palette_speed_slow),
                getString(R.string.vr_palette_speed_normal),
                getString(R.string.vr_palette_speed_fast),
                getString(R.string.vr_palette_block_scroll),
                getString(R.string.vr_palette_block_top),
                getString(R.string.vr_palette_block_bottom),
                getString(R.string.vr_palette_block_color),
                getString(R.string.vr_palette_danmaku_unsupported_title),
                getString(R.string.vr_palette_danmaku_unsupported_sub),
                getString(R.string.vr_palette_danmaku_failed_title),
                getString(R.string.action_retry),
                getString(R.string.vr_palette_row_subtitle),
                getString(R.string.vr_palette_row_audio),
                getString(R.string.vr_palette_row_font_size),
                getString(R.string.vr_palette_row_sub_scale),
                getString(R.string.vr_palette_row_sub_pos),
                getString(R.string.vr_palette_subtitle_off),
                getString(R.string.vr_palette_subtitle_none),
                getString(R.string.vr_palette_audio_single),
                getString(R.string.vr_toast_video_only),
                getString(R.string.vr_toast_no_danmaku),
                getString(R.string.vr_toast_danmaku_on),
                getString(R.string.vr_toast_danmaku_off),
                getString(R.string.vr_screen_size_disabled_in_room),
                getString(R.string.vr_screen_dist_disabled_in_room),
                getString(R.string.vr_hint_screen_gesture),
                getString(R.string.vr_depth_unavailable_reason),
                getString(R.string.vr_palette_danmaku_gl_unavailable_title),
                getString(R.string.vr_palette_danmaku_gl_unavailable_sub),
                getString(R.string.vr_danmaku_unavailable_toast),
                getString(R.string.vr_palette_sub_more),
                getString(R.string.vr_palette_row_sub_bg),
                getString(R.string.vr_palette_row_sub_offset),
                getString(R.string.vr_palette_row_sub_depth),
                getString(R.string.vr_palette_sub_bg_none),
                getString(R.string.vr_palette_sub_bg_semi),
                getString(R.string.vr_palette_sub_bg_bitmap_disabled),
                getString(R.string.vr_palette_sub_failed_title),
                getString(R.string.vr_palette_sub_unsupported_reason),
                getString(R.string.vr_palette_sub_unsupported_generic_reason),
                getString(R.string.vr_palette_sub_gl_unavailable_reason),
                getString(R.string.vr_subtitle_unavailable_toast),
                getString(R.string.vr_palette_danmaku_empty_notice),
                getString(R.string.vr_palette_sub_storage_perm_hint),
                getString(R.string.vr_palette_danmaku_storage_perm_hint),
                getString(R.string.vr_palette_action_open_storage_perm),
                getString(R.string.vr_palette_row_dm_pos),
                getString(R.string.vr_palette_dm_pos_cross),
                getString(R.string.vr_palette_dm_pos_above),
                getString(R.string.vr_palette_dm_pos_below),
                getString(R.string.vr_palette_dm_pos_surround),
                getString(R.string.vr_palette_dm_pos_inside),
                getString(R.string.vr_palette_danmaku_more_zone),
                getString(R.string.vr_palette_danmaku_more_look),
                getString(R.string.vr_palette_row_dm_width),
                getString(R.string.vr_palette_row_dm_gap),
                getString(R.string.vr_palette_row_dm_rows),
                getString(R.string.vr_palette_row_dm_depth),
                getString(R.string.vr_palette_dm_rows_fmt),
                getString(R.string.vr_palette_dm_gap_overlap_fmt),
                getString(R.string.vr_palette_dm_width_inside_disabled),
                getString(R.string.vr_palette_dm_width_surround_disabled),
                getString(R.string.vr_palette_dm_gap_surround_disabled),
                getString(R.string.vr_palette_dm_depth_cross_hint),
                getString(R.string.vr_palette_dm_depth_inside_hint),
                getString(R.string.vr_palette_dm_unsupported_banner),
                getString(R.string.vr_palette_dm_clamp_no_cyl),
                getString(R.string.vr_palette_dm_clamp_room),
                getString(R.string.vr_palette_dm_clamp_screen_big),
                getString(R.string.vr_palette_dm_below_fallback_banner),
                getString(R.string.vr_palette_dm_above_fallback_banner),
                getString(R.string.vr_palette_sub_depth_decoupled),
                getString(R.string.vr_palette_sub_pos_below),
                getString(R.string.vr_palette_sub_pos_inside),
                getString(R.string.vr_palette_sub_depth_below),
                getString(R.string.vr_toast_float_readout),
                getString(R.string.vr_toast_float_readout_inside),
                getString(R.string.vr_toast_float_readout_close),
                getString(R.string.vr_toast_float_flat),
                getString(R.string.vr_toast_layer_readout),
                getString(R.string.vr_palette_row_sub_height),
                getString(R.string.vr_palette_sub_more_inside),
                getString(R.string.vr_palette_row_quality),
                getString(R.string.vr_palette_quality_single),
                getString(R.string.vr_palette_quality_none),
                getString(R.string.vr_palette_quality_loading),
                getString(R.string.vr_palette_quality_default),
                getString(R.string.vr_palette_quality_switching),
                getString(R.string.vr_palette_quality_locked_fallback),
                getString(R.string.vr_palette_sub_more_style),
                getString(R.string.vr_palette_sub_more_offset_depth),
                getString(R.string.vr_palette_sub_more_offset_height),
                getString(R.string.vr_toast_quality_switching),
                getString(R.string.vr_toast_quality_switched),
                getString(R.string.vr_toast_quality_failed),
                getString(R.string.vr_toast_quality_rolled_back),
                getString(R.string.vr_toast_quality_failed_generic),
                getString(R.string.vr_quality_not_offered_reason),
                getString(R.string.vr_toast_quality_unavailable_now),
                getString(R.string.vr_palette_quality_pending),
                getString(R.string.vr_palette_audio_unsupported_notice),
                getString(R.string.vr_palette_audio_unsupported_skipped),
                getString(R.string.vr_palette_screen_giant),
                getString(R.string.vr_palette_screen_more_hand_mode),
                getString(R.string.vr_palette_row_hand_mode),
                getString(R.string.vr_palette_hand_mode_hint),
                getString(R.string.vr_palette_hand_mode_model_off_hint));
    }

    private void syncControllerLookOnWorker(XrRenderer r) {
        int look = r.getControllerLookState();
        if (look >= 0 && palette != null) {
            palette.syncControllerLook((look & XrRenderer.CONTROLLER_LOOK_MODEL_ON) != 0,
                    (look & XrRenderer.CONTROLLER_LOOK_HANDS) != 0);
        }
    }

    private void applyHandModeOnWorker(XrRenderer r) {
        boolean hands = palette.getControllerHands();
        r.setControllerHandMode(hands);
        if (globalPaletteStore != null) {
            com.limelight.local.stream.StreamSettingsMapper.setControllerHandMode(globalPaletteStore, hands);
        }
        com.limelight.FileLog.event("hand mode " + (hands ? "on" : "off")
                + " saved: controller model on, drawn as " + (hands ? "hands" : "the controller"));
    }

    private void applyImmersiveComfortOnWorker(XrRenderer r) {
        if (palette == null) {
            return;
        }
        ImmersiveComfortSettings k = palette.getGlobal().getImmersiveComfort();
        r.setImmersiveComfort(k.getUiDistM(), k.getParallaxDeg(), k.getVerticalDeg(),
                k.getPitchDeg(), k.getRollDeg(), k.getDimPct());
    }

    private TrackLabelStrings buildTrackLabelStrings() {
        return new TrackLabelStrings(
                getString(R.string.vr_track_subtitle_ordinal),
                getString(R.string.vr_track_audio_ordinal),
                getString(R.string.vr_lang_zh_hant),
                getString(R.string.vr_lang_zh_hans),
                getString(R.string.vr_lang_en),
                getString(R.string.vr_lang_ja),
                getString(R.string.vr_lang_ko),
                getString(R.string.vr_lang_fr),
                getString(R.string.vr_lang_de),
                getString(R.string.vr_lang_es),
                getString(R.string.vr_lang_ru),
                getString(R.string.vr_track_unsupported_suffix));
    }

    private void initPaletteForIntent(Intent intent, boolean danmakuSupported) {
        String srcId = intent != null ? intent.getStringExtra(EXTRA_SOURCE_ID) : null;
        String itemId = intent != null ? intent.getStringExtra(EXTRA_ITEM_ID) : null;
        String uriStr = intent != null && intent.getData() != null ? intent.getData().toString() : null;
        final String key = PaletteStore.videoKey(srcId, itemId, uriStr);
        final GlobalPaletteSettings global = PaletteStore.readGlobal(
                globalPaletteStore, com.limelight.headset.Headsets.profile());
        final VideoPaletteOverrides video = PaletteStore.readVideoOverrides(videoPaletteStore, key);
        final PaletteStrings strings = buildPaletteStrings();
        final boolean qualityRow = PluginHostGuards.isPluginSource(sourceKind);

        DepthStrength effStrength = video.getStrength() != null
                ? video.getStrength() : global.getDefaultStrength();
        savedVideoSourceOverride = video.getSourceFormat();
        savedVideoImmersiveLayout = video.getImmersiveLayout();
        Uri shapeUri = intent != null ? intent.getData() : null;
        shapeFileName = shapeUri != null && !ContentResolver.SCHEME_CONTENT.equals(shapeUri.getScheme())
                ? shapeUri.getLastPathSegment() : null;
        shapeTitle = intent != null ? intent.getStringExtra(EXTRA_TITLE) : null;
        immersiveNoticePending = true;
        final SourceShapeDefaults shapeAtLaunch = sourceShape.reset(SourceShapeInputs.EMPTY
                .withHint(SourceShape.hintFromName(intent != null ? intent.getStringExtra(EXTRA_STEREO_HINT) : null))
                .withName(SourceShape.fromNames(shapeFileName, shapeTitle)));
        final ImmersiveStrings immersiveStrings = buildImmersiveStrings();
        StereoSourceFormat effSource = PaletteTrackManager.resolveInitialSourceFormat(
                savedVideoSourceOverride, shapeAtLaunch.getFormat());
        initialStereoLiveForSession = effStrength != DepthStrength.OFF;
        initialVideoHasExplicitStereoOn = video.getStrength() != null
                && video.getStrength() != DepthStrength.OFF;
        activeSourceFormatUi = effSource;
        activeSeatPresetUi = global.getSeatPreset();
        danmakuSupportedUi = danmakuSupported;
        danmakuOnUi = global.getDanmakuOn();
        paletteOnRightHandUi = global.getPaletteOnRightHand();
        danmakuMergeDuplicatesUi = global.getDanmakuMergeDuplicates();
        DanmakuSessionManager dm = danmakuManager;
        if (dm != null) {
            dm.updateSettings(global);
        }

        postToPaletteWorker(() -> {
            handleSaveDirectiveOnWorker(paletteSaveDebouncer.onForceFlush());
            palettePendingSaves.clear();
            paletteSaveDebouncer.reset();
            paletteMailbox.reset();
            currentVideoKey = key;
            savedSubOverrideApplied = false;
            savedAudOverrideApplied = false;
            activeSubtitleTrackIdOnWorker = null;
            activeSubtitleIsExternalOnWorker = false;
            activeSubtitleIsUnsupportedOnWorker = false;
            boolean cylOk = palette == null || palette.getCylinderSupported();
            palette = new PaletteController(
                    global, video, strings, cylOk, danmakuSupported, false,
                    depthModelUnavailableUi, danmakuGlUnavailableUi);
            palette.setImmersiveStrings(immersiveStrings);
            palette.seedSourceShape(sourceShape.current());
            if (globalPaletteStore != null) {
                android.content.SharedPreferences sp = globalPaletteStore.asSharedPreferences();
                palette.syncControllerLook(PreferenceConfiguration.controllerModelOn(sp),
                        PreferenceConfiguration.controllerHands(sp));
            }
            XrRenderer lookFrom = renderer;
            if (lookFrom != null) {
                syncControllerLookOnWorker(lookFrom);
            }
            activeSourceFormatUi = palette.getEffectiveSourceFormat();
            liveScreenGeometry.applyToPalette(palette);
            paletteHasLastNativeLayout = false;
            paletteCachedNativeLayout = null;
            palette.setSubtitleGlUnavailable(subtitleGlUnavailableUi);
            palette.setLocalSidecarPermissionNeeded(localSidecarPermissionNeededUi);
            palette.setCanOpenAllFilesSettings(canOpenAllFilesSettingsUi);
            palette.setQualityRowEnabled(qualityRow);
            palette.syncExternalVolumePct(readMusicVolumePct());
            palette.syncExternalPlaybackSpeed(speedController.getActiveSpeed());
            palette.syncExternalSingleLoop(singleLoopUi);
            palette.syncExternalAspectRatio(activeAspectModeUi);
            palette.setDecodedResolution(sessionW, sessionH);
            if (paletteRenderer != null) {
                paletteRenderer.invalidate();
            }
            lastPaletteRowMask = -1;
            lastPaletteTabOnWorker = -1;
            updateTransportBarAspect();
            syncDanmakuContextOnWorker();
            syncSubtitleContextOnWorker();
        });
    }

    private DanmakuPreviewStrings buildDanmakuPreviewStrings() {
        return new DanmakuPreviewStrings(
                getString(R.string.vr_danmaku_preview_line1),
                getString(R.string.vr_danmaku_preview_line2),
                getString(R.string.vr_danmaku_preview_line3),
                getString(R.string.vr_danmaku_preview_line4),
                getString(R.string.vr_danmaku_preview_line5),
                getString(R.string.vr_danmaku_preview_top));
    }

    /**
     * Opens a local or WebDAV sidecar `.xml` stream strictly for non-plugin sources
     * (guarded via [PluginHostGuards.isPluginSource] so plugin sources always stay inside
     * [PluginPlayerSession.fetchDanmaku]).
     */
    private static final int SIDECAR_MAX_REDIRECTS = 5;

    private static String httpOriginKey(URL url) {
        if (url == null) return null;
        String scheme = url.getProtocol() != null ? url.getProtocol().toLowerCase(Locale.US) : "";
        if (!"http".equals(scheme) && !"https".equals(scheme)) return null;
        String host = url.getHost() != null ? url.getHost().toLowerCase(Locale.US) : "";
        if (host.isEmpty()) return null;
        int port = url.getPort() > 0 ? url.getPort() : ("https".equals(scheme) ? 443 : 80);
        return scheme + "://" + host + ":" + port;
    }

    private static boolean isSameHostHttpToHttpsUpgrade(URL from, URL to) {
        if (from == null || to == null) return false;
        String s1 = from.getProtocol() != null ? from.getProtocol().toLowerCase(Locale.US) : "";
        String s2 = to.getProtocol() != null ? to.getProtocol().toLowerCase(Locale.US) : "";
        if (!"http".equals(s1) || !"https".equals(s2)) return false;
        String h1 = from.getHost() != null ? from.getHost().toLowerCase(Locale.US) : "";
        String h2 = to.getHost() != null ? to.getHost().toLowerCase(Locale.US) : "";
        return !h1.isEmpty() && h1.equals(h2);
    }

    /**
     * Manual HTTP redirect fetcher strictly for audited non-plugin WebDAV sidecars (S9 / T1 / T2):
     * - Follows up to 5 `http`/`https` redirects.
     * - Preserves request headers on same-origin redirects AND same-host `http -> https` upgrades.
     * - Follows cross-origin redirects (e.g. Alist WebDAV 302 -> cloud direct link) with a fresh
     *   request carrying NONE of the original headers (and never re-attaches them on later hops).
     * - Registers `conn::disconnect` on `cancelToken` so coroutine cancellation or total deadline
     *   immediately tears down blocked connect, header, and body socket reads.
     */
    public static InputStream openSidecarHttpStream(
            String rawUrl,
            Map<String, String> reqHeaders,
            int connectTimeoutMs,
            int readTimeoutMs,
            SidecarCancelToken cancelToken) throws java.io.IOException {
        return openSidecarHttpStream(
                rawUrl, reqHeaders, connectTimeoutMs, readTimeoutMs, cancelToken, null, null);
    }

    public static InputStream openSidecarHttpStream(
            String rawUrl,
            Map<String, String> reqHeaders,
            int connectTimeoutMs,
            int readTimeoutMs,
            SidecarCancelToken cancelToken,
            SSLSocketFactory testSslFactory,
            HostnameVerifier testHostnameVerifier) throws java.io.IOException {
        if (rawUrl == null || rawUrl.isEmpty()) {
            return null;
        }
        URL currentUrl;
        try {
            currentUrl = new URL(rawUrl);
        } catch (Exception e) {
            return null;
        }
        if (httpOriginKey(currentUrl) == null) {
            return null;
        }
        boolean forwardHeaders = reqHeaders != null && !reqHeaders.isEmpty();
        for (int hop = 0; hop <= SIDECAR_MAX_REDIRECTS; hop++) {
            if (cancelToken != null && cancelToken.isCancelled()) {
                throw new InterruptedIOException("Sidecar request cancelled");
            }
            if (httpOriginKey(currentUrl) == null) {
                return null;
            }
            HttpURLConnection conn = (HttpURLConnection) currentUrl.openConnection();
            if (conn instanceof HttpsURLConnection) {
                if (testSslFactory != null) {
                    ((HttpsURLConnection) conn).setSSLSocketFactory(testSslFactory);
                }
                if (testHostnameVerifier != null) {
                    ((HttpsURLConnection) conn).setHostnameVerifier(testHostnameVerifier);
                }
            }
            conn.setConnectTimeout(connectTimeoutMs);
            conn.setReadTimeout(readTimeoutMs);
            conn.setInstanceFollowRedirects(false);
            if (forwardHeaders) {
                for (Map.Entry<String, String> e : reqHeaders.entrySet()) {
                    conn.setRequestProperty(e.getKey(), e.getValue());
                }
            }
            // F4/T1: disable HTTP keep-alive on sidecar fetches so JDK HttpURLConnection never
            // wraps the body in KeepAliveStream (whose close() drains remaining slow-drip bytes
            // during disconnect() instead of immediately closing the socket).
            conn.setRequestProperty("Connection", "close");
            final Closeable disconnectHandle = conn::disconnect;
            if (cancelToken != null) {
                cancelToken.register(disconnectHandle);
            }
            int code;
            try {
                code = conn.getResponseCode();
            } catch (java.io.IOException ioe) {
                if (cancelToken != null) {
                    cancelToken.unregister(disconnectHandle);
                }
                conn.disconnect();
                throw ioe;
            }
            if (code >= 200 && code < 300) {
                final InputStream rawStream;
                try {
                    rawStream = conn.getInputStream();
                } catch (java.io.IOException ioe) {
                    if (cancelToken != null) {
                        cancelToken.unregister(disconnectHandle);
                    }
                    conn.disconnect();
                    throw ioe;
                }
                final class CancelableSidecarInputStream extends java.io.FilterInputStream
                        implements CancelTokenManagedStream {
                    CancelableSidecarInputStream(InputStream in) {
                        super(in);
                    }

                    @Override
                    public int read() throws java.io.IOException {
                        if (cancelToken != null && cancelToken.isCancelled()) {
                            throw new InterruptedIOException("Sidecar stream cancelled");
                        }
                        int b = super.read();
                        if (cancelToken != null && cancelToken.isCancelled()) {
                            throw new InterruptedIOException("Sidecar stream cancelled");
                        }
                        return b;
                    }

                    @Override
                    public int read(byte[] b, int off, int len) throws java.io.IOException {
                        if (cancelToken != null && cancelToken.isCancelled()) {
                            throw new InterruptedIOException("Sidecar stream cancelled");
                        }
                        int n = super.read(b, off, len);
                        if (cancelToken != null && cancelToken.isCancelled()) {
                            throw new InterruptedIOException("Sidecar stream cancelled");
                        }
                        return n;
                    }

                    @Override
                    public void close() throws java.io.IOException {
                        if (cancelToken != null) {
                            cancelToken.unregister(disconnectHandle);
                        }
                        // T1: disconnect BEFORE super.close() so HttpURLConnection's KeepAliveStream
                        // NEVER blocks draining remaining slow-drip/oversized body bytes on abort!
                        conn.disconnect();
                        try {
                            super.close();
                        } catch (java.io.IOException ignored) {
                            // Underlying socket was already disconnected above
                        }
                    }
                }
                return new CancelableSidecarInputStream(rawStream);
            }
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String location = conn.getHeaderField("Location");
                if (cancelToken != null) {
                    cancelToken.unregister(disconnectHandle);
                }
                conn.disconnect();
                if (location == null || location.isEmpty()) {
                    return null;
                }
                URL nextUrl;
                try {
                    nextUrl = new URL(currentUrl, location);
                } catch (Exception e) {
                    return null;
                }
                String nextOrigin = httpOriginKey(nextUrl);
                if (nextOrigin == null) {
                    LimeLog.warning("depth3d: blocked non-http sidecar redirect (HTTP " + code + ")");
                    return null;
                }
                boolean keepHeaders = nextOrigin.equals(httpOriginKey(currentUrl))
                        || isSameHostHttpToHttpsUpgrade(currentUrl, nextUrl);
                if (forwardHeaders && !keepHeaders) {
                    // T2: cross-origin redirect (or HTTPS->HTTP downgrade) continues with a fresh
                    // request carrying NONE of the original headers.
                    forwardHeaders = false;
                }
                currentUrl = nextUrl;
                continue;
            }
            if (cancelToken != null) {
                cancelToken.unregister(disconnectHandle);
            }
            conn.disconnect();
            return null;
        }
        LimeLog.warning("depth3d: sidecar fetch exceeded max redirects (" + SIDECAR_MAX_REDIRECTS + ")");
        return null;
    }

    private InputStream openNonPluginSidecarXml(Uri videoUri, String xmlUrl, Map<String, String> reqHeaders) {
        if (PluginHostGuards.isPluginSource(sourceKind) || videoUri == null || xmlUrl == null) {
            return null;
        }
        try {
            Uri parsed = Uri.parse(xmlUrl);
            String targetScheme = parsed.getScheme() != null ? parsed.getScheme().toLowerCase(Locale.US) : "";
            if ("file".equals(targetScheme)) {
                String path = parsed.getPath();
                if (path == null) return null;
                File xmlFile = new File(path);
                return (xmlFile.isFile() && xmlFile.canRead()) ? new FileInputStream(xmlFile) : null;
            }
            if ("content".equals(targetScheme)) {
                return getContentResolver().openInputStream(parsed);
            }
            if ("http".equals(targetScheme) || "https".equals(targetScheme)) {
                return openSidecarHttpStream(xmlUrl, reqHeaders, 3000, 4000, null);
            }
            if (SmbDataSource.Companion.isSmb(parsed)) {
                return SmbFs.INSTANCE.openStream(SmbStore.Companion.of(getApplicationContext()), xmlUrl,
                        () -> isDestroyedOrFinishing());
            }
        } catch (Exception e) {
            LimeLog.info("depth3d: sidecar danmaku XML unavailable (" + e.getClass().getSimpleName() + ")");
        }
        return null;
    }

    /**
     * Opens a local or WebDAV sidecar subtitle stream strictly for non-plugin sources
     * (guarded via [PluginHostGuards.isPluginSource] so plugin subtitles ALWAYS stay inside
     * [PlaybackMediaSourceFactory.fetchSubtitleBytes] + [NetworkPolicy], and enforcing
     * origin-scoped header stripping + cancelable sockets via [openSidecarHttpStream] per T1/T2).
     */
    private InputStream openNonPluginSidecarSubtitle(
            Uri videoUri, String subUrl, Map<String, String> reqHeaders, SidecarCancelToken cancelToken) {
        if (PluginHostGuards.isPluginSource(sourceKind) || videoUri == null || subUrl == null) {
            return null;
        }
        try {
            Uri parsed = Uri.parse(subUrl);
            String targetScheme = parsed.getScheme() != null ? parsed.getScheme().toLowerCase(Locale.US) : "";
            if ("file".equals(targetScheme)) {
                String path = parsed.getPath();
                if (path == null) return null;
                File subFile = new File(path);
                return (subFile.isFile() && subFile.canRead()) ? new FileInputStream(subFile) : null;
            }
            if ("content".equals(targetScheme)) {
                return getContentResolver().openInputStream(parsed);
            }
            if ("http".equals(targetScheme) || "https".equals(targetScheme)) {
                return openSidecarHttpStream(subUrl, reqHeaders, 3000, 5000, cancelToken);
            }
            if (SmbDataSource.Companion.isSmb(parsed)) {
                InputStream in = SmbFs.INSTANCE.openStream(SmbStore.Companion.of(getApplicationContext()), subUrl,
                        () -> cancelToken != null && cancelToken.isCancelled());
                // The token closes the stream on cancel, which wakes a read blocked on the share
                if (cancelToken != null) cancelToken.register(in);
                return in;
            }
        } catch (Exception e) {
            if (cancelToken == null || !cancelToken.isCancelled()) {
                LimeLog.info("depth3d: sidecar subtitle unavailable (" + e.getClass().getSimpleName() + ")");
            }
        }
        return null;
    }

    private void syncSubtitleContextOnWorker() {
        SubtitleSessionManager sm = subtitleManager;
        if (palette == null) {
            return;
        }
        GlobalPaletteSettings g = palette.getGlobal();
        TransportBar b = bar;
        if (b != null) {
            b.setScreenScaleFor(g.getScreenFovDeg(), g.getScreenDistM());
        }
        if (sm == null) {
            return;
        }
        VideoPaletteOverrides v = palette.getVideo();
        int w = sessionW > 0 ? sessionW : 1920;
        int h = sessionH > 0 ? sessionH : 1080;
        StereoSourceFormat fmt = palette.getEffectiveSourceFormat();
        float aspect = PaletteController.effectiveVideoAspect(w, h, fmt, palette.getAspectRatioMode());
        // C4/R9: Pass both physicalRefFovDeg and actual FOV/distance so below-screen subtitles
        // keep width <= screen width while honoring the >= 0.6x chosen angular size floor beyond ~6 m.
        float subRefFov = ScreenReadout.physicalRefFovDeg(g.getScreenFovDeg(), g.getScreenDistM());
        sm.updateSettings(g, v.getSubtitleOffsetMs(), subRefFov, aspect,
                g.getScreenFovDeg(), g.getScreenDistM());
    }

    private void syncActiveSubtitleSelectionOnWorker() {
        SubtitleSessionManager sm = subtitleManager;
        if (sm == null || palette == null) {
            return;
        }
        PaletteSubtitleTrack sel = palette.getSelectedSubtitleTrack();
        String id = sel != null ? sel.getId() : null;
        boolean ext = sel != null && sel.isExternal();
        boolean unsup = sel != null && sel.isUnsupported();
        boolean changed = (id == null ? activeSubtitleTrackIdOnWorker != null : !id.equals(activeSubtitleTrackIdOnWorker))
                || ext != activeSubtitleIsExternalOnWorker
                || unsup != activeSubtitleIsUnsupportedOnWorker;
        if (changed) {
            activeSubtitleTrackIdOnWorker = id;
            activeSubtitleIsExternalOnWorker = ext;
            activeSubtitleIsUnsupportedOnWorker = unsup;
            sm.selectTrack(id, ext, unsup);
        }
    }

    private com.limelight.local.danmaku.NativeDanmakuResolvedLayout readPaletteNativeLayoutOnWorker(XrRenderer r) {
        if (r == null) {
            return null;
        }
        if (r.readDanmakuResolvedLayout(paletteNativeLayoutScratch)) {
            if (!paletteHasLastNativeLayout
                    || !java.util.Arrays.equals(paletteNativeLayoutScratch, paletteLastNativeLayoutRaw)) {
                System.arraycopy(paletteNativeLayoutScratch, 0,
                        paletteLastNativeLayoutRaw, 0, paletteNativeLayoutScratch.length);
                paletteHasLastNativeLayout = true;
                paletteCachedNativeLayout = com.limelight.local.danmaku.NativeDanmakuResolvedLayout
                        .fromNativeArray(paletteNativeLayoutScratch);
            }
            return paletteCachedNativeLayout;
        }
        paletteHasLastNativeLayout = false;
        paletteCachedNativeLayout = null;
        return null;
    }

    private void syncDanmakuContextOnWorker() {
        DanmakuSessionManager dm = danmakuManager;
        if (dm == null || palette == null) {
            return;
        }
        GlobalPaletteSettings g = palette.getGlobal();
        danmakuMergeDuplicatesUi = g.getDanmakuMergeDuplicates();
        liveScreenGeometry.syncDanmakuContext(
                palette,
                dm,
                sessionW,
                sessionH,
                latestContentPhiUi,
                readPaletteNativeLayoutOnWorker(renderer));
        syncDanmakuPreviewOnWorker();

        if (!migrationToastChecked && globalPaletteStore != null) {
            XrRenderer xr = renderer;
            if (xr != null && palette.getDanmakuSupported() && g.getDanmakuOn()) {
                migrationToastChecked = true;
                if (PaletteStore.consumeDanmakuMigrationToastPending(globalPaletteStore)) {
                    xr.showNotice(getString(R.string.vr_toast_dmzone_migrated), null);
                }
            }
        }
    }

    private void syncDanmakuPreviewOnWorker() {
        DanmakuSessionManager dm = danmakuManager;
        if (dm == null || palette == null) {
            return;
        }
        boolean onDanmakuTab = palette.isOpen()
                && palette.getActiveTab() == XrShared.PALETTE_TAB_DANMAKU
                && palette.getGlobal().getDanmakuOn()
                && palette.getDanmakuControlsEnabled();
        int outlineMode = onDanmakuTab
                ? XrShared.DANMAKU_OUTLINE_IDLE
                : XrShared.DANMAKU_OUTLINE_NONE;
        dm.setOutlineAndPreview(outlineMode, onDanmakuTab);
    }

    private void commitPendingOffloadStereoTransition() {
        ExoPlayer p = player;
        MediaItem curItem = p != null ? p.getCurrentMediaItem() : null;
        int pbState = p != null ? p.getPlaybackState() : Player.STATE_IDLE;
        applyOffloadCommitResult(offloadStereoState.onRenderedFirstFrame(
                curItem != null ? curItem.mediaId : null, pbState));
    }

    private void applyOffloadCommitResult(OffloadStereoTransitionState.CommitResult res) {
        if (res.getAction() == OffloadStereoTransitionState.CommitAction.NONE) {
            return;
        }
        final int deferredW = res.getDeferredWidth();
        final int deferredH = res.getDeferredHeight();
        XrRenderer r = renderer;
        if (res.getAction() == OffloadStereoTransitionState.CommitAction.COMMITTED_TO_OFFLOAD_SBS) {
            if (r != null) {
                r.setImmersiveMode(XrShared.IMMERSIVE_PROJ_FLAT, XrShared.IMMERSIVE_LAYOUT_MONO);
                r.setStereoSourceFormat(XrShared.STEREO_SRC_SBS);
                r.setStereoStrength(true, 0f, 0.5f, 0f);
                if (deferredW > 0 && deferredH > 0) {
                    DepthPlaybackSignals.dispatchVideoSizeChanged(r, deferredW, deferredH);
                }
                syncPictureHold(r);
            }
        } else if (res.getAction() == OffloadStereoTransitionState.CommitAction.COMMITTED_TO_LOCAL) {
            postToPaletteWorker(() -> {
                XrRenderer xr = renderer;
                if (xr != null) {
                    applyPaletteStereoOnWorker(xr);
                    if (deferredW > 0 && deferredH > 0) {
                        DepthPlaybackSignals.dispatchVideoSizeChanged(xr, deferredW, deferredH);
                    }
                    syncPictureHold(xr);
                }
            });
        }
    }

    private void applyPaletteStereoOnWorker(XrRenderer r) {
        if (palette == null) {
            return;
        }
        // Hold flat 3840x1080 Full-SBS ONLY when a remote stereo frame is actually on the SurfaceTexture
        // (never during session setup before the first remote stereo frame renders!).
        if (offloadStereoState.shouldApplyOffloadSbs()) {
            r.setImmersiveMode(XrShared.IMMERSIVE_PROJ_FLAT, XrShared.IMMERSIVE_LAYOUT_MONO);
            r.setStereoSourceFormat(XrShared.STEREO_SRC_SBS);
            r.setStereoStrength(true, 0f, 0.5f, 0f);
            return;
        }
        StereoRenderParams params = palette.computeStereoParams(activeDepthModel);
        r.setStereoSourceFormat(params.getSourceFormat().getFlatNativeCode());
        r.setStereoStrength(params.getOn(), params.getSeparation(),
                params.getConvergence(), params.getDepthLocal());
        ImmersiveMode mode = palette.immersiveMode();
        r.setImmersiveOwnPass(palette.getGlobal().getImmersiveOwnPass());
        applyImmersiveComfortOnWorker(r);
        r.setImmersiveMode(mode.getProjection(), mode.getLayout().getNativeCode());
        if (pictureShapeKnown && !offloadStereoState.isStartupHoldActive()) {
            r.setPictureHold(false);
        }
        DanmakuSessionManager dm = danmakuManager;
        if (dm != null) {
            dm.setImmersiveSuspended(mode.isImmersive());
        }
    }

    private void redrawPaletteOnWorker(XrRenderer r) {
        if (palette == null || paletteRenderer == null) {
            return;
        }
        palette.setNativeDanmakuLayout(readPaletteNativeLayoutOnWorker(r));
        int mask = palette.nativeRowMask();
        ByteBuffer sheet = paletteRenderer.drawIfChanged(palette);
        if (mask != lastPaletteRowMask) {
            lastPaletteRowMask = mask;
            r.setPaletteRowMask(mask);
        }
        if (sheet != null) {
            r.postPalette(sheet);
        }
    }

    private void toggleDanmakuFromUi() {
        postToPaletteWorker(() -> {
            if (palette == null) {
                return;
            }
            PaletteActionResult res = palette.toggleDanmakuQuick();
            danmakuOnUi = palette.getGlobal().getDanmakuOn();
            syncDanmakuContextOnWorker();
            if (res.getSaveGlobalSettings() && globalPaletteStore != null) {
                PaletteStore.saveGlobal(globalPaletteStore, palette.getGlobal());
            }
            XrRenderer r = renderer;
            if (r != null) {
                if (res.getHapticKind() > XrShared.PALETTE_HAPTIC_NONE) {
                    r.triggerPaletteHaptic(res.getHapticKind());
                }
                if (res.getToastMessage() != null) {
                    r.showNotice(res.getToastMessage(), null);
                }
                redrawPaletteOnWorker(r);
            }
            main.post(this::tickBar);
        });
    }

    private void resetTrackSelectorForNewItem() {
        applyExoTrackSelectionPlan(Tracks.EMPTY, PaletteTrackManager.planNewItemReset());
        DefaultTrackSelector ts = trackSelector;
        if (ts != null && globalPaletteStore != null) {
            SubtitleDefaultLang prefLang = PaletteStore.readGlobal(
                    globalPaletteStore, com.limelight.headset.Headsets.profile()).getSubtitleDefaultLang();
            applyPreferredSubtitleLanguage(ts, prefLang);
        }
    }

    // The one rule for whether a track plays, for the silent-audio check and the palette alike:
    // a track only beyond the decoder's stated limits is still tried (the track selector does)
    static boolean playable(Tracks.Group g, int track) {
        return g.isTrackSupported(track, true);
    }

    private void updatePaletteTracksFromExo(Tracks tracks) {
        List<RawTrackInfo> rawSubs = new ArrayList<>();
        List<RawTrackInfo> rawAuds = new ArrayList<>();
        List<Tracks.Group> groups = tracks.getGroups();
        for (int gIdx = 0; gIdx < groups.size(); gIdx++) {
            Tracks.Group g = groups.get(gIdx);
            int type = g.getType();
            if (type != C.TRACK_TYPE_TEXT && type != C.TRACK_TYPE_AUDIO) {
                continue;
            }
            for (int tIdx = 0; tIdx < g.length; tIdx++) {
                // Unsupported audio is listed too, marked, so the palette says what
                // the file has; PaletteTrackManager never defaults to it
                boolean supported = playable(g, tIdx);
                Format fmt = g.getTrackFormat(tIdx);
                RawTrackInfo info = new RawTrackInfo(
                        gIdx,
                        tIdx,
                        fmt.id,
                        fmt.language,
                        fmt.label,
                        fmt.sampleMimeType,
                        fmt.channelCount,
                        g.isTrackSelected(tIdx),
                        (fmt.selectionFlags & C.SELECTION_FLAG_DEFAULT) != 0,
                        supported);
                if (type == C.TRACK_TYPE_TEXT) {
                    rawSubs.add(info);
                } else {
                    rawAuds.add(info);
                }
            }
        }
        final TrackLabelStrings labels = trackLabelStrings != null ? trackLabelStrings : buildTrackLabelStrings();
        final BuiltTrackSnapshot embeddedSnap = PaletteTrackManager.buildTracks(rawSubs, rawAuds, labels);
        final List<ExternalSubtitleDescriptor> extSnap = new ArrayList<>(latestExternalSubtitles);
        postToPaletteWorker(() -> {
            if (palette == null) {
                return;
            }
            BuiltTrackSnapshot merged = PaletteTrackManager.mergeWithExternalSubtitles(
                    embeddedSnap, extSnap, palette.getGlobal().getSubtitleDefaultLang(), labels);
            List<PaletteAudioTrack> effectiveAudios = merged.getAudios();
            String effectiveDefaultAudId = merged.getNaturalDefaultAudId();
            if (activeOffloadSessionId != null && !activeOffloadSessionId.isEmpty()
                    && palette.getAudioTracks().size() > 1
                    && merged.getAudios().size() <= 1) {
                // Keep multi-audio source track list intact while remote offload streams single-track MPEG-TS.
                effectiveAudios = palette.getAudioTracks();
                PaletteAudioTrack curSel = palette.getSelectedAudioTrack();
                effectiveDefaultAudId = curSel != null ? curSel.getId() : effectiveAudios.get(0).getId();
            }
            palette.setTracks(
                    merged.getSubtitles(),
                    effectiveAudios,
                    merged.getNaturalDefaultSubId(),
                    effectiveDefaultAudId,
                    false);
            VideoPaletteOverrides v = palette.getVideo();
            PaletteSubtitleTrack selSub = palette.getSelectedSubtitleTrack();
            boolean applySubNow = !savedSubOverrideApplied && v.getSubtitleId() != null
                    && !merged.getSubtitles().isEmpty();
            boolean applyAudNow = !savedAudOverrideApplied && v.getAudioId() != null
                    && !merged.getAudios().isEmpty();
            boolean disableExoForExternalOrUnsupported = selSub != null
                    && (selSub.isExternal() || selSub.isUnsupported());
            if (applySubNow || applyAudNow || disableExoForExternalOrUnsupported) {
                if (applySubNow) savedSubOverrideApplied = true;
                if (applyAudNow) savedAudOverrideApplied = true;
                final TrackSelectorPlan plan = PaletteTrackManager.planSelection(
                        !palette.getSubtitleTracks().isEmpty(),
                        selSub,
                        palette.getSelectedAudioTrack());
                main.post(() -> applyExoTrackSelectionPlan(latestTracks, plan));
            }
            syncActiveSubtitleSelectionOnWorker();
            syncSubtitleContextOnWorker();
            XrRenderer r = renderer;
            if (r != null) {
                redrawPaletteOnWorker(r);
            }
        });
    }

    private void applyExoTrackSelectionPlan(Tracks tracks, TrackSelectorPlan plan) {
        DefaultTrackSelector ts = trackSelector;
        if (ts == null || plan == null) {
            return;
        }
        DefaultTrackSelector.Parameters.Builder builder = ts.buildUponParameters();
        if (plan.getResetAll()) {
            builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                    .clearOverridesOfType(C.TRACK_TYPE_AUDIO);
            ts.setParameters(builder);
            return;
        }
        List<Tracks.Group> groups = tracks.getGroups();
        if (plan.getDisableText()) {
            builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    .clearOverridesOfType(C.TRACK_TYPE_TEXT);
        } else if (plan.getTextOverrideGroup() >= 0 && plan.getTextOverrideGroup() < groups.size()) {
            Tracks.Group g = groups.get(plan.getTextOverrideGroup());
            if (plan.getTextOverrideTrack() >= 0 && plan.getTextOverrideTrack() < g.length) {
                builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                        .setOverrideForType(new TrackSelectionOverride(
                                g.getMediaTrackGroup(), plan.getTextOverrideTrack()));
            }
        }
        if (plan.getAudioOverrideGroup() >= 0 && plan.getAudioOverrideGroup() < groups.size()) {
            Tracks.Group g = groups.get(plan.getAudioOverrideGroup());
            if (plan.getAudioOverrideTrack() >= 0 && plan.getAudioOverrideTrack() < g.length) {
                builder.setOverrideForType(new TrackSelectionOverride(
                        g.getMediaTrackGroup(), plan.getAudioOverrideTrack()));
            }
        }
        ts.setParameters(builder);
    }

    private final java.util.concurrent.atomic.AtomicBoolean pointerMovePosted =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private final Runnable pointerMoveTask = () -> {
        pointerMovePosted.set(false);
        if (!pointerOnScreen) {
            return;
        }
        float u = pointerU;
        float v = pointerV;
        TransportBar b = bar;
        boolean onBarHotZone = b != null && !Float.isNaN(b.texX(u, v));
        TransportVisibilityController.BarState prevState = hudVisibility.currentBarState();
        hudVisibility.onFlatPointerMove(u, v, onBarHotZone);
        if (hudVisibility.currentBarState() != prevState) {
            tickBar();
        }
    };

    @Override
    public void onVrPointerMove(float u, float v) {
        pointerU = u;
        pointerV = v;
        pointerOnScreen = true;
        if (pointerMovePosted.compareAndSet(false, true)) {
            main.post(pointerMoveTask);
        }
    }

    @Override
    public void onVrPointerLeave() {
        pointerOnScreen = false;
        pointerU = -1f;
        pointerV = -1f;
        pointerMovePosted.set(false);
        main.post(() -> {
            hudVisibility.onFlatPointerLeave();
            tickBar();
        });
    }

    @Override public void onVrMouseMove(int dx, int dy) { }
    @Override public void onVrGamepadPlugged(boolean plugged) { }
    @Override public void onVrGamepadState(int buttons, int lt, int rt, int lx, int ly, int rx, int ry) { }
    @Override public void onVrKey(int code, int modifiers) { }
    @Override public void onVrModifiers(int modifiers) { }

    // ---- session ----

    @Override
    public void onVrUnavailable(XrStartFailure failure) {
        LimeLog.warning("depth3d: VR unavailable: " + failure);
        final int msgRes = (failure != null && failure.isSessionBusy())
                ? com.limelight.R.string.vr_fail_session_busy
                : com.limelight.R.string.player_vr_unavailable;
        main.post(() -> {
            Toast.makeText(this, getString(msgRes), Toast.LENGTH_LONG).show();
            finish();
        });
    }

    @Override
    public void onVrSessionEnded(String reason) {
        LimeLog.info("depth3d: session ended: " + reason);
        main.post(this::finish);
    }

    @Override
    public void onVrSessionAway() {
        main.post(() -> {
            if (playing()) {
                setPlaying(false);
            }
            saveProgress();
            tickBar();
        });
    }

    // For 继续观看. Only when the wall said which item this is: an adb launch
    // with a bare uri, or a cast, has nothing to file it under.
    private void saveProgress() {
        ExoPlayer p = player;
        Intent in = getIntent();
        String source = in.getStringExtra(EXTRA_SOURCE_ID);
        String item = in.getStringExtra(EXTRA_ITEM_ID);
        if (p == null || !ready || source == null || item == null) {
            return;
        }
        int videoHeight = p.getVideoFormat() != null ? Math.max(0, p.getVideoFormat().height) : 0;
        WatchHistory.save(
                this,
                source,
                item,
                in.getStringExtra(EXTRA_TITLE),
                effectivePositionMs(),
                effectiveDurationMs(),
                in.getStringExtra(EXTRA_PARENT_ID),
                videoHeight);
    }

    // ---- lifecycle ----

    @Override
    protected void onStart() {
        super.onStart();
        main.removeCallbacks(sleepGraceExpireTask);
        if (keepAliveController.onActivityResumed()) {
            ExoPlayer p = player;
            if (p != null) {
                p.setVolume(savedVolumeBeforeSleep > 0f ? savedVolumeBeforeSleep : 1.0f);
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        PhoneRemoteBridge.setPlayerForeground(phoneRemoteHandler, true);
        main.removeCallbacks(sleepGraceExpireTask);
        if (keepAliveController.onActivityResumed()) {
            ExoPlayer p = player;
            if (p != null) {
                p.setVolume(savedVolumeBeforeSleep > 0f ? savedVolumeBeforeSleep : 1.0f);
            }
        }
        if (awaitingAllFilesSettingsReturn) {
            awaitingAllFilesSettingsReturn = false;
            reprobeLocalSidecarsIfAllFilesGranted();
        }
    }

    /**
     * F3: When returning from the system All Files Access grant screen, re-probe local sidecar
     * subtitles and danmaku XML for the current video without restarting ExoPlayer playback.
     */
    private void reprobeLocalSidecarsIfAllFilesGranted() {
        if (PluginHostGuards.isPluginSource(sourceKind) || castId != 0 || !localSidecarPermissionNeededUi) {
            return;
        }
        Intent in = getIntent();
        Uri uri = in != null ? in.getData() : null;
        if (uri == null || LocalSidecarResolver.needsAllFilesAccessForLocalSidecars(this, uri)) {
            return;
        }
        localSidecarPermissionNeededUi = false;
        postToPaletteWorker(() -> {
            if (palette != null) {
                palette.setLocalSidecarPermissionNeeded(false);
                XrRenderer xr = renderer;
                if (xr != null) {
                    redrawPaletteOnWorker(xr);
                }
            }
        });
        SubtitleSessionManager sm = subtitleManager;
        if (sm != null) {
            sm.probeNonPluginSidecars(uri, headers);
        }
        DanmakuSessionManager dm = danmakuManager;
        if (dm != null) {
            String nonPluginSrcId = in.getStringExtra(EXTRA_SOURCE_ID);
            if (nonPluginSrcId == null || nonPluginSrcId.isEmpty()) {
                nonPluginSrcId = sourceKind != null ? sourceKind.name().toLowerCase(Locale.US) : "local";
            }
            dm.bindSidecarXmlSource(uri, headers, effectivePositionMs(), danmakuMergeDuplicatesUi, nonPluginSrcId);
        }
    }

    @Override
    protected void onPause() {
        PhoneRemoteBridge.setPlayerForeground(phoneRemoteHandler, false);
        super.onPause();
    }

    @Override
    protected void onStop() {
        super.onStop();
        // Quest 3S sleep grace: never tear down the XR session immediately on power-button sleep.
        // Hold session alive with muted pause grace (60s-5m) and flush progress + palette immediately.
        saveProgress();
        keepAliveController.markProgressFlushed();
        postToPaletteWorker(() -> handleSaveDirectiveOnWorker(paletteSaveDebouncer.onForceFlush()));
        if (!awaitingAllFilesSettingsReturn) {
            boolean wasPlaying = playing();
            ExoPlayer p = player;
            if (p != null) {
                savedVolumeBeforeSleep = p.getVolume();
                p.setVolume(0f);
                if (wasPlaying) {
                    setPlaying(false);
                }
            }
            long graceMs = keepAliveController.onActivityStopped(wasPlaying);
            main.removeCallbacks(sleepGraceExpireTask);
            main.postDelayed(sleepGraceExpireTask, graceMs);
        }
    }

    private final PhoneRemoteHandler phoneRemoteHandler = new PhoneRemoteHandler() {
        @Override
        public RemotePlaybackState currentState() {
            if (!isCurrentPlaybackAllowedForRemote()) {
                return new RemotePlaybackState();
            }
            List<RemoteTrackOption> aud = new ArrayList<>();
            List<RemoteTrackOption> sub = new ArrayList<>();
            String activeAud = "";
            String activeSub = "";
            String envName = "THEATER";
            String stereoName = activeSourceFormatUi != null ? activeSourceFormatUi.name() : "AUTO";
            PaletteController pc = palette;
            if (pc != null) {
                for (PaletteAudioTrack t : pc.getAudioTracks()) {
                    aud.add(new RemoteTrackOption(t.getId(), t.getLabel()));
                }
                for (PaletteSubtitleTrack t : pc.getSubtitleTracks()) {
                    sub.add(new RemoteTrackOption(t.getId(), t.getLabel()));
                }
                PaletteAudioTrack selA = pc.getSelectedAudioTrack();
                if (selA != null) activeAud = selA.getId();
                PaletteSubtitleTrack selS = pc.getSelectedSubtitleTrack();
                if (selS != null) activeSub = selS.getId();
                envName = pc.getGlobal().getEnvironment().name();
            }
            List<RemoteEpisodeOption> eps = new ArrayList<>();
            List<PlaybackQueueItem> q = episodeQueue.getAllItems();
            for (int i = 0; i < q.size(); i++) {
                eps.add(new RemoteEpisodeOption(i, q.get(i).getTitle()));
            }
            List<RemoteQualityOption> remoteQuals = new ArrayList<>();
            String activeQualId = "";
            PluginQualitySwitcher<PreparedQualitySwitch> qs = qualitySwitcher;
            if (qs != null) {
                for (PaletteQualityOption o : qs.getOptions()) {
                    remoteQuals.add(new RemoteQualityOption(o.getId(), o.getLabel(), o.getLockedReason()));
                }
                if (qs.getCommittedId() != null) {
                    activeQualId = qs.getCommittedId();
                }
            }
            String resBadge = TransportBar.formatResolutionSpec(sessionW, sessionH, activeSourceFormatUi);
            if (resBadge.isEmpty() && !activeQualId.isEmpty()) {
                resBadge = resolveQualityLabelById(activeQualId);
            }
            long btDelay = bluetoothLatencyStore != null ? bluetoothLatencyStore.getCurrent().getLagMs() : 0L;
            return new RemotePlaybackState(
                    title() != null ? title() : "",
                    playing(),
                    effectivePositionMs(),
                    effectiveDurationMs(),
                    speedController.getActiveSpeed(),
                    activeSeatPresetUi,
                    envName,
                    stereoName,
                    btDelay,
                    activeAud,
                    activeSub,
                    aud,
                    sub,
                    eps,
                    episodeQueue.getCurrentIndex(),
                    remoteQuals,
                    activeQualId,
                    resBadge,
                    activeAspectModeUi.getWireId(),
                    singleLoopUi);
        }

        @Override
        public RemoteActionResult onCommand(PhoneRemoteCommand command) {
            if (!isCurrentPlaybackAllowedForRemote()) {
                return new RemoteActionResult(false, "不可用");
            }
            if (command instanceof PhoneRemoteCommand.SeekDelta) {
                int sec = ((PhoneRemoteCommand.SeekDelta) command).getDeltaSec();
                onVrLocalSeek(sec);
                return new RemoteActionResult(true, "seek " + sec + "s");
            }
            if (command instanceof PhoneRemoteCommand.SeekFraction) {
                float frac = ((PhoneRemoteCommand.SeekFraction) command).getFraction();
                main.post(() -> {
                    long d = effectiveDurationMs();
                    if (d > 0L) castSeek((long) (d * frac));
                });
                return new RemoteActionResult(true, "seek");
            }
            if (command instanceof PhoneRemoteCommand.PassthroughDimDelta) {
                int steps = ((PhoneRemoteCommand.PassthroughDimDelta) command).getSteps();
                passthroughDimAlphaUi = Math.max(0f, Math.min(1f, passthroughDimAlphaUi + steps * 0.08f));
                XrRenderer r = renderer;
                if (r != null) {
                    r.setPassthroughDimAlpha(passthroughDimAlphaUi);
                }
                return new RemoteActionResult(true, "dim=" + Math.round(passthroughDimAlphaUi * 100) + "%");
            }
            if (command instanceof PhoneRemoteCommand.VolumeDelta) {
                int steps = ((PhoneRemoteCommand.VolumeDelta) command).getSteps();
                android.media.AudioManager am =
                        (android.media.AudioManager) getSystemService(Context.AUDIO_SERVICE);
                if (am != null) {
                    int max = Math.max(1, am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC));
                    int cur = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC);
                    int next = Math.max(0, Math.min(max, cur + steps));
                    am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, next, 0);
                    final int pct = Math.round(next * 100f / max);
                    postToPaletteWorker(() -> {
                        if (palette != null) {
                            palette.syncExternalVolumePct(pct);
                            redrawPaletteIfAttachedOnWorker();
                        }
                    });
                }
                return new RemoteActionResult(true, "volume");
            }
            if (command instanceof PhoneRemoteCommand.WakeHud) {
                main.post(() -> {
                    XrRenderer r = renderer;
                    boolean immDock = r != null && r.isImmersiveDock();
                    hudVisibility.onExplicitWake(immDock);
                    if (immDock && r != null && !paletteOpenUi) {
                        r.summonPalette();
                    }
                    tickBar();
                });
                return new RemoteActionResult(true, "hud");
            }
            if (command instanceof PhoneRemoteCommand.TogglePlay) {
                onVrLocalPlayPause();
                return new RemoteActionResult(true, "toggle_play");
            }
            if (command instanceof PhoneRemoteCommand.HoldSpeedStart) {
                float spd = speedController.beginHoldBoost();
                main.post(() -> {
                    applyPlaybackSpeed(spd);
                    notice("2.0x 临时倍速", null);
                });
                return new RemoteActionResult(true, "2.0x");
            }
            if (command instanceof PhoneRemoteCommand.HoldSpeedEnd) {
                float spd = speedController.endHoldBoost();
                main.post(() -> applyPlaybackSpeed(spd));
                return new RemoteActionResult(true, speedController.formatLabel());
            }
            if (command instanceof PhoneRemoteCommand.SetSpeed) {
                float spd = speedController.setSpeed(((PhoneRemoteCommand.SetSpeed) command).getSpeed());
                main.post(() -> {
                    applyPlaybackSpeed(spd);
                    notice("倍速 " + speedController.formatLabel(), null);
                });
                return new RemoteActionResult(true, speedController.formatLabel());
            }
            if (command instanceof PhoneRemoteCommand.SetSeat) {
                int seat = ((PhoneRemoteCommand.SetSeat) command).getPreset();
                activeSeatPresetUi = seat;
                XrRenderer r = renderer;
                if (r != null) {
                    r.setCinemaSeatPreset(seat);
                    r.setCeilingLyingLock(seat == XrRenderer.SEAT_PRESET_RECLINE);
                }
                android.preference.PreferenceManager.getDefaultSharedPreferences(LocalPlayerXR.this).edit()
                        .putInt(PreferenceConfiguration.VR_CINEMA_SEAT_PRESET_PREF_STRING, seat)
                        .apply();
                postToPaletteWorker(() -> {
                    if (palette != null) {
                        palette.syncExternalSeatPreset(seat);
                        XrRenderer xr = renderer;
                        if (xr != null) redrawPaletteOnWorker(xr);
                    }
                });
                return new RemoteActionResult(true, "seat=" + seat);
            }
            if (command instanceof PhoneRemoteCommand.SetEnvironment) {
                String env = ((PhoneRemoteCommand.SetEnvironment) command).getEnv();
                postToPaletteWorker(() -> {
                    XrRenderer r = renderer;
                    if (r == null || globalPaletteStore == null) return;
                    int cell;
                    boolean dim = false;
                    PaletteEnvironment palEnv;
                    int roomEnvId = palette != null
                            ? palette.getGlobal().getRoomEnvId()
                            : PreferenceConfiguration.VR_ENV_GRAND_CINEMA;
                    if ("PASSTHROUGH".equals(env)) {
                        cell = XrShared.ENV_CELL_PASSTHROUGH;
                        palEnv = PaletteEnvironment.PASSTHROUGH;
                    } else if ("DIM".equals(env)) {
                        cell = XrShared.ENV_CELL_PASSTHROUGH;
                        dim = true;
                        palEnv = PaletteEnvironment.DIM;
                    } else if ("STARLAKE".equals(env)) {
                        cell = XrShared.ENV_CELL_MOONLIT_LAKE;
                        palEnv = PaletteEnvironment.THEATER;
                        roomEnvId = PreferenceConfiguration.VR_ENV_MOONLIT_LAKE;
                    } else if ("SYNTHWAVE".equals(env)) {
                        cell = XrShared.ENV_CELL_SYNTHWAVE;
                        palEnv = PaletteEnvironment.THEATER;
                        roomEnvId = PreferenceConfiguration.VR_ENV_SYNTHWAVE;
                    } else if ("VOID".equals(env)) {
                        cell = XrShared.ENV_CELL_VOID;
                        palEnv = PaletteEnvironment.VOID;
                    } else if ("GIANT".equals(env)) {
                        cell = XrShared.ENV_CELL_GRAND_CINEMA;
                        palEnv = PaletteEnvironment.THEATER;
                        roomEnvId = PreferenceConfiguration.VR_ENV_GRAND_CINEMA;
                    } else {
                        cell = XrShared.ENV_CELL_HOME_THEATER;
                        palEnv = PaletteEnvironment.THEATER;
                        roomEnvId = PreferenceConfiguration.VR_ENV_HOME_THEATER;
                    }
                    r.setLocalEnvironment(cell, dim);
                    if ("GIANT".equals(env)) {
                        r.setLocalScreenDimensions(72f, 3.5f, 0.35f);
                    }
                    if (palette != null) {
                        palette.applyRemoteEnvironment(palEnv, roomEnvId);
                        PaletteStore.saveGlobal(globalPaletteStore, palette.getGlobal());
                        syncDanmakuContextOnWorker();
                        redrawPaletteOnWorker(r);
                    }
                });
                return new RemoteActionResult(true, "env=" + env);
            }
            if (command instanceof PhoneRemoteCommand.SetStereoMode) {
                String mode = ((PhoneRemoteCommand.SetStereoMode) command).getMode();
                postToPaletteWorker(() -> {
                    XrRenderer r = renderer;
                    if (r == null) return;
                    if (isOffloadActiveOrFraming()) {
                        // Remote GPU streams pre-warped Full-SBS: never clobber to AUTO/OU.
                        applyPaletteStereoOnWorker(r);
                        if ("OFF".equals(mode) || "OU".equals(mode)) {
                            main.post(() -> notice("远程串流固定 SBS 立体", "请先切回本地推理再改 2D/OU"));
                        }
                        return;
                    }
                    if (palette != null && palette.getImmersiveActive()) {
                        applyPaletteStereoOnWorker(r);
                        return;
                    }
                    if ("OFF".equals(mode)) {
                        r.setStereoSourceFormat(XrShared.STEREO_SRC_AUTO);
                        r.setStereoStrength(false, 0f, 0f, 0f);
                    } else if ("SBS".equals(mode)) {
                        activeSourceFormatUi = StereoSourceFormat.SBS;
                        r.setStereoSourceFormat(XrShared.STEREO_SRC_SBS);
                    } else if ("OU".equals(mode)) {
                        activeSourceFormatUi = StereoSourceFormat.OU;
                        r.setStereoSourceFormat(XrShared.STEREO_SRC_OU);
                    } else {
                        activeSourceFormatUi = StereoSourceFormat.AUTO;
                        applyPaletteStereoOnWorker(r);
                    }
                });
                return new RemoteActionResult(true, "stereo=" + mode);
            }
            if (command instanceof PhoneRemoteCommand.AdjustBtDelay) {
                long delta = ((PhoneRemoteCommand.AdjustBtDelay) command).getDeltaMs();
                if (bluetoothLatencyStore != null) {
                    BluetoothLatencyStore.ActiveAudioLatency updated =
                            bluetoothLatencyStore.adjustCurrentLagMs(delta);
                    applyBluetoothAudioLagMs(updated.getLagMs());
                    notice("蓝牙口型延迟 " + updated.getLagMs() + " ms", updated.getDevice().getDisplayName());
                    return new RemoteActionResult(true, updated.getLagMs() + " ms");
                }
                return new RemoteActionResult(false, "audio latency store unavailable");
            }
            if (command instanceof PhoneRemoteCommand.Recenter) {
                XrRenderer r = renderer;
                if (r != null) {
                    activeSeatPresetUi = XrRenderer.SEAT_PRESET_CENTER;
                    r.setCinemaSeatPreset(XrRenderer.SEAT_PRESET_CENTER);
                    r.setCeilingLyingLock(false);
                    r.setLocalScreenDimensions(44f, 3.0f, 0f);
                    r.recenterScreen();
                }
                postToPaletteWorker(() -> {
                    if (palette != null) palette.resetSurroundToAuto();
                });
                return new RemoteActionResult(true, "recentered");
            }
            if (command instanceof PhoneRemoteCommand.SetCeilingLock) {
                boolean locked = ((PhoneRemoteCommand.SetCeilingLock) command).getLocked();
                XrRenderer r = renderer;
                if (r != null) r.setCeilingLyingLock(locked);
                return new RemoteActionResult(true, "ceiling_lock=" + locked);
            }
            if (command instanceof PhoneRemoteCommand.EpisodeNext) {
                PlaybackQueueItem next = episodeQueue.advanceToNext();
                if (next == null) return new RemoteActionResult(false, "已经是最后一集");
                main.post(() -> switchToQueueItem(next));
                return new RemoteActionResult(true, next.getTitle());
            }
            if (command instanceof PhoneRemoteCommand.EpisodePrev) {
                PlaybackQueueItem prev = episodeQueue.stepPrevious();
                if (prev == null) return new RemoteActionResult(false, "已经是第一集");
                main.post(() -> switchToQueueItem(prev));
                return new RemoteActionResult(true, prev.getTitle());
            }
            if (command instanceof PhoneRemoteCommand.EpisodeSelect) {
                PlaybackQueueItem sel = episodeQueue.selectIndex(((PhoneRemoteCommand.EpisodeSelect) command).getIndex());
                if (sel == null) return new RemoteActionResult(false, "无效集数");
                main.post(() -> switchToQueueItem(sel));
                return new RemoteActionResult(true, sel.getTitle());
            }
            if (command instanceof PhoneRemoteCommand.SkipIntro) {
                long cur = effectivePositionMs();
                Long target = episodeQueue.triggerManualIntroSkip(cur);
                long seekToMs = target != null ? target : (cur + 85_000L);
                main.post(() -> {
                    castSeek(seekToMs);
                    notice("已跳过片头", null);
                });
                return new RemoteActionResult(true, "skipped");
            }
            if (command instanceof PhoneRemoteCommand.SelectSubtitleTrack) {
                String tid = ((PhoneRemoteCommand.SelectSubtitleTrack) command).getTrackId();
                SubtitleSessionManager sm = subtitleManager;
                if (sm != null) {
                    boolean isExt = tid != null && (tid.startsWith("sidecar|") || tid.startsWith("xunlei|") || tid.startsWith("remote|"));
                    sm.selectTrack(tid, isExt, false);
                }
                return new RemoteActionResult(true, "subtitle");
            }
            if (command instanceof PhoneRemoteCommand.SelectAudioTrack) {
                String aid = ((PhoneRemoteCommand.SelectAudioTrack) command).getTrackId();
                if (activeOffloadSessionId != null && !activeOffloadSessionId.isEmpty()) {
                    postToPaletteWorker(() -> {
                        PaletteController pc = palette;
                        if (pc == null) return;
                        for (PaletteAudioTrack t : pc.getAudioTracks()) {
                            if (t.getId().equals(aid) && !t.isUnsupported()) {
                                int nextIdx = resolveOffloadAudioTrackIndex(t, pc.getAudioTracks());
                                long resumePos = Math.max(0L, effectivePositionMs());
                                startOrRestartOffloadSessionOnWorker(
                                        activeRenderEngine, activeOffloadHost, activeOffloadCodec, nextIdx,
                                        resumePos, t.getLabel());
                                break;
                            }
                        }
                    });
                    return new RemoteActionResult(true, "audio");
                }
                main.post(() -> {
                    PaletteController pc = palette;
                    if (pc == null) return;
                    for (PaletteAudioTrack t : pc.getAudioTracks()) {
                        if (t.getId().equals(aid) && !t.isUnsupported()) {
                            DefaultTrackSelector ts = trackSelector;
                            if (ts != null && t.getGroupIndex() >= 0 && t.getGroupIndex() < latestTracks.getGroups().size()) {
                                Tracks.Group g = latestTracks.getGroups().get(t.getGroupIndex());
                                if (t.getTrackIndex() >= 0 && t.getTrackIndex() < g.length) {
                                    ts.setParameters(ts.buildUponParameters()
                                            .setOverrideForType(new TrackSelectionOverride(
                                                    g.getMediaTrackGroup(), t.getTrackIndex())));
                                }
                            }
                            break;
                        }
                    }
                });
                return new RemoteActionResult(true, "audio");
            }
            if (command instanceof PhoneRemoteCommand.SelectQuality) {
                final String qid = ((PhoneRemoteCommand.SelectQuality) command).getQualityId();
                PluginQualitySwitcher<PreparedQualitySwitch> qs = qualitySwitcher;
                if (qs == null) {
                    return new RemoteActionResult(false, "当前片源不支持多清晰度切换");
                }
                main.post(() -> {
                    PluginQualitySwitcher<PreparedQualitySwitch> curQs = qualitySwitcher;
                    if (curQs != null) {
                        curQs.request(qid);
                    }
                });
                return new RemoteActionResult(true, "已请求切换清晰度：" + resolveQualityLabelById(qid));
            }
            if (command instanceof PhoneRemoteCommand.SetAspectRatio) {
                ScreenAspectMode mode = ScreenAspectMode.fromWireId(
                        ((PhoneRemoteCommand.SetAspectRatio) command).getMode());
                applyAspectRatioMode(mode);
                String modeLabel = mode == ScreenAspectMode.AUTO ? "自适应" : mode.getWireId();
                notice("画面比例：" + modeLabel, null);
                return new RemoteActionResult(true, "aspect=" + mode.getWireId());
            }
            if (command instanceof PhoneRemoteCommand.SetSingleLoop) {
                boolean enabled = ((PhoneRemoteCommand.SetSingleLoop) command).getEnabled();
                applySingleLoop(enabled);
                notice(enabled ? "已开启单集循环" : "已切回列表连播", null);
                return new RemoteActionResult(true, enabled ? "单集循环" : "列表连播");
            }
            return new RemoteActionResult(false, "unsupported command");
        }

        @Override
        public RemoteActionResult onPush(PhonePushPayload payload) {
            if (payload instanceof PhonePushPayload.DirectStream) {
                PhonePushPayload.DirectStream ds = (PhonePushPayload.DirectStream) payload;
                if (!PrivacyLaunchGate.isPlaybackAllowedNow(
                        LocalPlayerXR.this, null, null, ds.getTarget().getStreamUri())) {
                    return new RemoteActionResult(false, "未找到指定播放源");
                }
                for (com.limelight.local.strm.StrmTarget entry : ds.getPlaylist()) {
                    if (!PrivacyLaunchGate.isPlaybackAllowedNow(
                            LocalPlayerXR.this, null, null, entry.getStreamUri())) {
                        return new RemoteActionResult(false, "未找到指定播放源");
                    }
                }
                Intent pushIntent = new Intent(LocalPlayerXR.this, LocalPlayerXR.class)
                        .setData(Uri.parse(ds.getTarget().getStreamUri()))
                        .putExtra(EXTRA_TITLE, ds.getTarget().getTitle() != null
                                ? ds.getTarget().getTitle()
                                : ds.getTarget().getStreamUri().substring(ds.getTarget().getStreamUri().lastIndexOf('/') + 1));
                if (ds.getTarget().getMimeType() != null) {
                    pushIntent.putExtra(EXTRA_MIME, ds.getTarget().getMimeType());
                }
                if (!ds.getTarget().getRequestHeaders().isEmpty()) {
                    Bundle hb = new Bundle();
                    for (Map.Entry<String, String> e : ds.getTarget().getRequestHeaders().entrySet()) {
                        hb.putString(e.getKey(), e.getValue());
                    }
                    pushIntent.putExtra(EXTRA_HEADERS, hb);
                }
                if (ds.getPlaylist().size() > 1) {
                    ArrayList<String> uris = new ArrayList<>();
                    ArrayList<String> titles = new ArrayList<>();
                    for (com.limelight.local.strm.StrmTarget item : ds.getPlaylist()) {
                        uris.add(item.getStreamUri());
                        titles.add(item.getTitle() != null ? item.getTitle() : item.getStreamUri());
                    }
                    pushIntent.putStringArrayListExtra(EXTRA_QUEUE_URIS, uris);
                    pushIntent.putStringArrayListExtra(EXTRA_QUEUE_TITLES, titles);
                    pushIntent.putExtra(EXTRA_QUEUE_INDEX, 0);
                }
                main.post(() -> onNewIntent(pushIntent));
                return new RemoteActionResult(true, "已在当前影厅切播");
            }
            return new RemoteActionResult(false, "请从片库页推送 B 站 BV 号以自动路由至插件");
        }

        @Override
        public RemoteActionResult onUploadSubtitle(String filename, byte[] content) {
            if (!isCurrentPlaybackAllowedForRemote()) {
                return new RemoteActionResult(false, "不可用");
            }
            SubtitleSessionManager sm = subtitleManager;
            if (sm == null) {
                return new RemoteActionResult(false, "字幕引擎未就绪");
            }
            boolean ok = sm.injectUploadedSubtitle(filename, content);
            if (ok) {
                notice("已加载手机上传字幕", filename);
            }
            return new RemoteActionResult(ok, ok ? "字幕已生效" : "字幕格式解析失败");
        }

        @Override
        public void onLiveSettingsSynced(RemoteSettingsSyncPayload payload) {
            if (!isCurrentPlaybackAllowedForRemote()) {
                return;
            }
            postToPaletteWorker(() -> {
                XrRenderer r = renderer;
                GlobalPaletteSettings g = payload.getGlobal();
                String prevEngine = palette != null ? palette.getGlobal().getRenderEngine() : activeRenderEngine;
                String prevHost = palette != null ? palette.getGlobal().getOffloadHost() : activeOffloadHost;
                if (palette != null) {
                    palette.applyExternalGlobalSettings(g);
                    Long subOffsetMs = payload.getSubtitleOffsetMs();
                    if (subOffsetMs != null) {
                        palette.applyExternalSubtitleOffsetMs(subOffsetMs);
                        if (videoPaletteStore != null && currentVideoKey != null) {
                            PaletteStore.saveVideoOverrides(videoPaletteStore, currentVideoKey, palette.getVideo());
                        }
                    }
                }
                if (r != null) {
                    boolean immersive = palette != null && palette.getImmersiveActive();
                    r.setStereoIpdOffsetMm(payload.getIpdOffsetMm());
                    r.setLocalLighting(payload.getAmbilight(), payload.getAmbilightLevel(), payload.getRoomLight());
                    if (!immersive) {
                        float nominalWidthM = palette != null ? palette.getScreenNominalWidthM() : 0f;
                        r.setLocalScreenDimensions(
                                g.getScreenFovDeg(), g.getScreenDistM(), g.getScreenCurvaturePct() / 100f,
                                nominalWidthM);
                    }
                    int envCell;
                    int eid = payload.getEnvironmentId();
                    if (eid == PreferenceConfiguration.VR_ENV_PASSTHROUGH) {
                        envCell = XrShared.ENV_CELL_PASSTHROUGH;
                    } else if (eid == PreferenceConfiguration.VR_ENV_VOID) {
                        envCell = XrShared.ENV_CELL_VOID;
                    } else if (eid == PreferenceConfiguration.VR_ENV_HOME_THEATER) {
                        envCell = XrShared.ENV_CELL_HOME_THEATER;
                    } else if (eid == PreferenceConfiguration.VR_ENV_MOONLIT_LAKE) {
                        envCell = XrShared.ENV_CELL_MOONLIT_LAKE;
                    } else if (eid == PreferenceConfiguration.VR_ENV_SYNTHWAVE) {
                        envCell = XrShared.ENV_CELL_SYNTHWAVE;
                    } else {
                        envCell = XrShared.ENV_CELL_GRAND_CINEMA;
                    }
                    r.setLocalEnvironment(envCell, payload.getPassthroughDim());
                    activeSeatPresetUi = payload.getSeatPreset();
                    r.setCinemaSeatPreset(payload.getSeatPreset());
                    r.setCeilingLyingLock(payload.getSeatPreset() == XrRenderer.SEAT_PRESET_RECLINE);

                    if (isOffloadActiveOrFraming() || immersive) {
                        // Never overwrite active remote 3840x1080 SBS stream or VR180/360 immersive mode
                        // with flat STEREO_SRC_* overrides.
                        applyPaletteStereoOnWorker(r);
                    } else {
                        String sf = payload.getStereoFormat();
                        if ("OFF".equals(sf)) {
                            r.setStereoSourceFormat(XrShared.STEREO_SRC_AUTO);
                            r.setStereoStrength(false, 0f, 0f, 0f);
                        } else if ("SBS".equals(sf)) {
                            r.setStereoSourceFormat(XrShared.STEREO_SRC_SBS);
                        } else if ("OU".equals(sf)) {
                            r.setStereoSourceFormat(XrShared.STEREO_SRC_OU);
                        } else {
                            applyPaletteStereoOnWorker(r);
                        }
                    }
                    boolean engineChanged = !g.getRenderEngine().equals(prevEngine);
                    boolean hostChanged = !PreferenceConfiguration.normalizeOffloadHost(g.getOffloadHost())
                            .equals(PreferenceConfiguration.normalizeOffloadHost(prevHost));
                    activeOffloadToken = g.getOffloadToken().trim();
                    if (engineChanged) {
                        if (!RemoteStereoClient.isRemoteEngine(g.getRenderEngine())
                                || isCurrentSourceEligibleForRemoteOffload()) {
                            applyRenderEngineChangeOnWorker(g.getRenderEngine(), g.getOffloadHost());
                        }
                    } else if (hostChanged && RemoteStereoClient.isRemoteEngine(g.getRenderEngine())
                            && isCurrentSourceEligibleForRemoteOffload()) {
                        offloadHevcFallbackUsed = false;
                        long resumePos = Math.max(0L, effectivePositionMs());
                        startOrRestartOffloadSessionOnWorker(
                                g.getRenderEngine(), g.getOffloadHost(), RemoteStereoClient.DEFAULT_CODEC,
                                activeOffloadAudioTrackIndex, resumePos, "切换远程主机");
                    } else if (isCurrentSourceEligibleForRemoteOffload()) {
                        pushOffloadParamsThrottledOnWorker(true);
                    }
                    syncDanmakuContextOnWorker();
                    syncSubtitleContextOnWorker();
                    redrawPaletteOnWorker(r);
                }
                Long btDelay = payload.getBtDelayMs();
                if (btDelay != null) {
                    applyBluetoothAudioLagMs(btDelay);
                }
            });
        }
    };

    @Override
    protected void onDestroy() {
        super.onDestroy();
        offloadReqGen.incrementAndGet();
        offloadParamConflater.close();
        final ActiveOffloadSession detached = offloadSessionTracker.detachActive();
        final String stopSid = detached != null ? detached.getSessionId() : activeOffloadSessionId;
        final String stopHost = detached != null ? detached.getHost() : activeOffloadHost;
        final String stopToken = detached != null ? detached.getAuthToken() : activeOffloadToken;
        final long stopGen = detached != null ? detached.getGeneration() : activeOffloadServerGeneration;
        final long finalPos = effectivePositionMs();
        final long finalDur = effectiveDurationMs();
        activeOffloadSessionId = null;
        activeOffloadMediaId = null;
        monotonicOffloadMaxRawMs = 0L;
        activeOffloadServerGeneration = 0L;
        offloadBaseStartMs = 0L;
        offloadSourceDurationMs = 0L;
        offloadSeekInFlight = false;
        if (stopSid != null && !stopSid.isEmpty()) {
            new Thread(() -> RemoteStereoClient.stopSession(stopHost, stopSid, stopToken, stopGen),
                    "dreama-remote-stereo-destroy").start();
        }
        offloadControlExecutor.shutdownNow();
        PhoneRemoteBridge.releasePlayer(phoneRemoteHandler);
        closeQuietly(privacyWatchHandle);
        privacyWatchHandle = null;
        closeQuietly(bluetoothMonitorHandle);
        bluetoothMonitorHandle = null;
        LibraryScanner.releasePlaybackHold(libraryPlaybackToken);
        XrRenderer r;
        synchronized (life) {
            if (destroyed) {
                return;
            }
            destroyed = true;
            r = renderer;
            renderer = null;
        }
        // Non-blocking flush of any deferred palette writes before shutting down the palette worker
        paletteWorkerClosed = true;
        flushPendingPaletteSavesOnDestroy();

        // A start still waiting on the probe goes on, to find it is gone
        probed.countDown();
        final Intent again = relaunch;
        relaunch = null;
        main.removeCallbacksAndMessages(null);

        ExoPlayer p = player;
        long pos = finalPos, dur = finalDur;
        if (qualitySwitcher != null) {
            qualitySwitcher.release();
            qualitySwitcher = null;
        }
        if (pluginSession != null) {
            if (again == null) {
                pluginSession.reportStopFireAndForget(pos, dur);
            }
            pluginSession.close();
            pluginSession = null;
        }
        refreshCoordinator = null;
        AlignedDepthRenderersFactory alignFactory = alignRenderersFactory;
        alignRenderersFactory = null;
        if (p != null) {
            saveProgress();
            // Stop ExoPlayer completely (including its playback thread & frame-metadata
            // callbacks) before detaching alignFactory or releasing the XR surface.
            p.removeListener(events);
            p.setVideoSurface(null);
            p.release();
            player = null;
        }
        if (alignFactory != null) {
            alignFactory.attachRenderer(null);
        }
        trackSelector = null;
        http = null;

        // Started again for the same cast: the phone is not told it ended
        PlayerLink.detach(this, castId, pos, dur, again == null);

        // Stop the render thread before releasing buffers/managers it could signal
        if (r != null) {
            r.prepareForStop();
            r.cleanup();
        }
        main.removeCallbacks(dockRedrawTask);

        // Close and clear danmaku & subtitle managers and their bridges so nothing holds XrRenderer
        DanmakuSessionManager dm = danmakuManager;
        danmakuManager = null;
        danmakuBridge = null;
        if (dm != null) {
            dm.close();
        }
        SubtitleSessionManager sm = subtitleManager;
        subtitleManager = null;
        subtitleBridge = null;
        if (sm != null) {
            sm.close();
        }

        // Release paletteRenderer & palette on the palette worker thread, then join briefly
        HandlerThread pt = paletteThread;
        Handler ph = paletteHandler;
        paletteThread = null;
        paletteHandler = null;
        if (ph != null) {
            ph.removeCallbacksAndMessages(null);
            ph.post(() -> {
                PaletteRenderer pr = paletteRenderer;
                paletteRenderer = null;
                if (pr != null) {
                    pr.release();
                }
                palette = null;
            });
        }
        if (pt != null) {
            pt.quitSafely();
            try {
                pt.join(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (pt == null || !pt.isAlive()) {
            PaletteRenderer pr = paletteRenderer;
            paletteRenderer = null;
            if (pr != null) {
                pr.release();
            }
            palette = null;
        }

        // Now renderThread and paletteThread are stopped; safe to release & drop TransportBar & TransportDock
        TransportBar b = bar;
        bar = null;
        if (b != null) {
            b.release();
        }
        TransportDock dk = dock;
        dock = null;
        if (dk != null) {
            dk.release();
        }

        globalPaletteStore = null;
        videoPaletteStore = null;
        trackLabelStrings = null;
        latestExternalSubtitles = Collections.emptyList();
        latestTracks = Tracks.EMPTY;
        headers = Collections.emptyMap();
        activeSubtitleTrackIdOnWorker = null;
        pendingNotice = null;
        pendingMore = null;
        errorReason = null;
        activeDepthModel = null;

        if (held) {
            held = false;
            CastReceiver.release(getApplicationContext());
        }
        if (again != null) {
            postRelaunch(main, getApplicationContext(), again);
        }
        XrLeakDiagnostics.onLocalPlayerDestroyed(this);
    }

    // Static so the posted Runnable never captures LocalPlayerXR.this
    private static void postRelaunch(Handler handler, final Context app, final Intent again) {
        again.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        handler.post(() -> {
            try {
                app.startActivity(again);
            } catch (RuntimeException e) {
                LimeLog.warning("depth3d: could not start the player again: " + e);
            }
        });
    }
}
