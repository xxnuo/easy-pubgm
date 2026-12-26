package com.easypubgm.autoeasypubgm.daemon;

import android.app.AppOpsManager;
import android.content.AttributionSource;
import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.PixelFormat;
import android.hardware.display.VirtualDisplay;
import android.media.AudioAttributes;
import android.media.AudioPlaybackConfiguration;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.system.Os;
import android.system.OsConstants;
import android.view.Display;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Shared privileged VirtualDisplay + Frame + Input + System-control core.
 * Zero AndroidX dependencies so it runs safely inside both:
 *  - Root app_process (UID 0)
 *  - Shizuku UserService (UID 2000 / com.android.shell)
 */
public class DisplayDaemonCore {
    // Tier 1: full Android 16 realistic external HDMI flags
    private static final int FLAGS_TIER_1 = 0x77dc9;
    // Tier 2: without STEAL_TOP_FOCUS_DISABLED | NO_ANIMATION | DISABLE_FOLLOW_SENSOR_ROTATION
    private static final int FLAGS_TIER_2 = 0x7dc9;
    // Tier 3: minimal trusted unlocked display group flags
    private static final int FLAGS_TIER_3 = 0x1dc9;

    public static final int STATUS_OK = 0;
    public static final int STATUS_ERR = 1;
    public static final int STATUS_UNCHANGED = 2;

    private static final int MAX_CMD_BYTES = 2 * 1024 * 1024;
    private static final int INJECT_ASYNC = 0;
    private static final int SWIPE_FRAME_MS = 14;

    private final boolean exitOnQuit;

    private int width = 2400;
    private int height = 1080;
    private int dpi = 440;
    private float fps = 30.0f;
    private String displayName = "HDMI-Display";
    private String uniqueId = "ext-hdmi-0";
    private String authToken = "";

    private int myUid = -1;
    private int actualFlags = 0;
    private String flagTier = "";
    private String tierError = "";
    private volatile int displayId = -1;
    private volatile int port = -1;

    private Object iInputManager;
    private Method mInjectInputEvent;
    private Method mMotionSetDisplayId;
    private Method mKeySetDisplayId;
    private Method mAddUniqueIdAssoc;
    private Method mRemoveUniqueIdAssoc;

    // Kernel /dev/uinput virtual touchscreen state (Root only)
    private static final String UINPUT_DEV_NAME = "fts_ext_ts";
    private static final String UINPUT_PHYS_PORT = "usb-xhci-hcd.0.auto-1/input0";
    private volatile String actualUniqueId = "";
    private volatile int uinputFd = -1;
    private volatile boolean uinputReady = false;
    private volatile boolean uinputAssocRegistered = false;
    private volatile boolean preferUinput = true;
    private volatile String uinputError = "";
    private final int[] uinputSlotPointerId = new int[]{-1, -1, -1, -1, -1, -1, -1, -1, -1, -1};
    private final int[] uinputSlotTrackingId = new int[]{-1, -1, -1, -1, -1, -1, -1, -1, -1, -1};
    private int uinputNextTrackingId = 1;
    private final int[] uinputTmpSlots = new int[10];
    private final int[] uinputTmpTids = new int[10];
    private final int[] uinputTmpXs = new int[10];
    private final int[] uinputTmpYs = new int[10];
    private final int[] uinputTmpMajors = new int[10];
    private final int[] uinputTmpPressures = new int[10];

    private HandlerThread readerThread;
    private ImageReader imageReader;
    private VirtualDisplay virtualDisplay;
    private volatile ServerSocket serverSocket;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean stopping = new AtomicBoolean(false);
    private final AtomicBoolean cleaned = new AtomicBoolean(false);

    // Frame buffers & sequence tracking
    private final Object pendingLock = new Object();
    private Image pendingImage = null;
    private final AtomicLong frameSeq = new AtomicLong(0L);

    private final Object packLock = new Object();
    private byte[] cachedFrame;
    private long cachedSeq = 0L;
    private volatile boolean hasFrame = false;
    private byte[] previewBuf;
    private int[] previewXMap;
    private int[] previewYMap;
    private int lastPreviewW = 0;
    private int lastPreviewH = 0;

    // Input injection state
    private final Object injectLock = new Object();
    private long manualDownTime = 0L;
    private final Random rng = new Random();

    // Audio mute & saved per-app volume tracking for guaranteed restore on cleanup
    private final Set<String> mutedPackages = Collections.synchronizedSet(new HashSet<String>());
    private final Map<String, Float> savedAppVolumes = Collections.synchronizedMap(new HashMap<String, Float>());
    // CPU affinity/nice tracking for guaranteed restore on cleanup (Root only)
    private final Set<String> throttledPackages = Collections.synchronizedSet(new HashSet<String>());
    // DeviceIdle power-save whitelist tracking for guaranteed restore on cleanup
    private final Set<String> whitelistedPackages = Collections.synchronizedSet(new HashSet<String>());

    // Cached hidden Binder service proxies for zero-fork privileged operations
    private static final Object sBinderLock = new Object();
    private static boolean sServiceManagerChecked = false;
    private static Method sGetServiceMethod;
    private static boolean sPmChecked = false;
    private static Object sPackageManager;
    private static Method sPmGetUidLong;
    private static Method sPmGetUidInt;
    private static boolean sAppOpsChecked = false;
    private static Object sAppOpsService;
    private static Method sAppOpsSetMode;
    private static boolean sAudioChecked = false;
    private static Object sAudioService;
    private static Method sAudioGetPlayerVol;
    private static Method sAudioSetPlayerVol;
    private static Method sAudioGetActivePlaybacks;
    private static boolean sDeviceIdleChecked = false;
    private static Object sDeviceIdleController;
    private static Method sIdleAddWhitelist;
    private static Method sIdleRemoveWhitelist;
    private static boolean sAmChecked = false;
    private static Object sActivityManager;
    private static Method sAmForceStop;
    private static boolean sAtmChecked = false;
    private static Object sActivityTaskManager;
    private static Method sAtmGetRootTasksOnDisplay;
    private static Method sAtmGetAllRootTasks;
    private static boolean sUsageChecked = false;
    private static Object sUsageStatsManager;
    private static Method sUsageSetInactive;
    private static Method sUsageSetBucket;

    private static final int OP_PLAY_AUDIO = resolveAppOpCode("OP_PLAY_AUDIO", "android:play_audio", 28);
    private static final int OP_TAKE_AUDIO_FOCUS = resolveAppOpCode("OP_TAKE_AUDIO_FOCUS", "android:take_audio_focus", 32);
    private static final int OP_WAKE_LOCK = resolveAppOpCode("OP_WAKE_LOCK", "android:wake_lock", 40);
    private static final int OP_RUN_IN_BACKGROUND = resolveAppOpCode("OP_RUN_IN_BACKGROUND", "android:run_in_background", 63);
    private static final int OP_RUN_ANY_IN_BACKGROUND = resolveAppOpCode("OP_RUN_ANY_IN_BACKGROUND", "android:run_any_in_background", 70);
    private static final int STANDBY_BUCKET_ACTIVE = 10;

    // Lightweight pure-Java cgroup.freeze guard (0.8s)
    private volatile int[] watchedFreezeUids = new int[0];
    private final AtomicLong autoThawCount = new AtomicLong(0L);
    private Thread freezeGuardThread = null;

    public DisplayDaemonCore(boolean exitOnQuit) {
        this.exitOnQuit = exitOnQuit;
    }

    private static void logErr(String msg) {
        System.err.println("[AutoEasyDaemon] " + msg);
        System.err.flush();
        try {
            android.util.Log.i("AutoEasyDaemon", msg);
        } catch (Throwable ignored) {}
    }

    public static String escapeJson(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.toString();
    }

    public String getStatusJson() {
        return "{\"displayId\":" + displayId
                + ",\"port\":" + port
                + ",\"uid\":" + myUid
                + ",\"actualFlags\":" + actualFlags
                + ",\"actualFlagsHex\":\"0x" + Integer.toHexString(actualFlags) + "\""
                + ",\"tier\":\"" + escapeJson(flagTier) + "\""
                + ",\"tierError\":\"" + escapeJson(tierError) + "\""
                + ",\"width\":" + width
                + ",\"height\":" + height
                + ",\"dpi\":" + dpi
                + ",\"fps\":" + fps
                + ",\"uniqueId\":\"" + escapeJson(uniqueId) + "\""
                + ",\"actualUniqueId\":\"" + escapeJson(actualUniqueId) + "\""
                + ",\"uinputReady\":" + uinputReady
                + ",\"touchMode\":\"" + (useUinput() ? "uinput" : "inject") + "\""
                + ",\"uinputError\":\"" + escapeJson(uinputError) + "\""
                + ",\"frameSeq\":" + frameSeq.get()
                + ",\"running\":" + running.get()
                + "}";
    }

    public int getDisplayId() {
        return displayId;
    }

    public int getPort() {
        return port;
    }

    public synchronized String start(
            int reqWidth,
            int reqHeight,
            int reqDpi,
            float reqFps,
            String reqDisplayName,
            String reqUniqueId,
            String reqToken
    ) throws Exception {
        if (running.get() && displayId > 0 && port > 0) {
            return getStatusJson();
        }
        this.width = reqWidth > 0 ? reqWidth : 2400;
        this.height = reqHeight > 0 ? reqHeight : 1080;
        this.dpi = reqDpi > 0 ? reqDpi : 440;
        this.fps = reqFps > 0 ? reqFps : 30.0f;
        this.displayName = (reqDisplayName != null && !reqDisplayName.isEmpty()) ? reqDisplayName : "HDMI-Display";
        this.uniqueId = (reqUniqueId != null && !reqUniqueId.isEmpty()) ? reqUniqueId : "ext-hdmi-0";
        this.authToken = reqToken != null ? reqToken : "";
        this.myUid = Process.myUid();
        this.stopping.set(false);
        this.cleaned.set(false);

        if (Looper.myLooper() == null) {
            try {
                Looper.prepareMainLooper();
            } catch (Throwable t) {
                logErr("prepareMainLooper skipped: " + t.getMessage());
            }
        }

        initServices();
        boolean nativeOk = NativeSys.ensureLoaded();
        logErr("NativeSys loaded=" + nativeOk
                + " src=" + NativeSys.getLoadSource()
                + (NativeSys.getLoadError().isEmpty() ? "" : " err=" + NativeSys.getLoadError()));
        Context vdCtx = resolvePrivilegedContext();
        setupVirtualDisplay(vdCtx);
        setupUinputTouch();

        ServerSocket ss = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
        this.serverSocket = ss;
        this.port = ss.getLocalPort();
        this.running.set(true);

        Thread acceptThread = new Thread(new Runnable() {
            @Override
            public void run() {
                while (!stopping.get()) {
                    try {
                        final Socket cli = ss.accept();
                        if (cli == null) continue;
                        if (stopping.get()) {
                            try { cli.close(); } catch (Throwable ignored) {}
                            break;
                        }
                        cli.setTcpNoDelay(true);
                        cli.setSoTimeout(0);
                        Thread worker = new Thread(new Runnable() {
                            @Override
                            public void run() {
                                serveClient(cli);
                            }
                        }, "ae-client-" + cli.getPort());
                        worker.setDaemon(true);
                        worker.start();
                    } catch (Throwable t) {
                        if (!stopping.get()) {
                            logErr("accept error: " + t);
                        }
                        break;
                    }
                }
            }
        }, "ae-server");
        acceptThread.setDaemon(true);
        acceptThread.start();

        return getStatusJson();
    }

    private void initServices() throws Exception {
        Class<?> smCls = Class.forName("android.os.ServiceManager");
        Method mGetService = smCls.getMethod("getService", String.class);
        IBinder imBinder = (IBinder) mGetService.invoke(null, "input");
        if (imBinder == null) {
            throw new IllegalStateException("ServiceManager.getService(\"input\") returned null");
        }
        Class<?> imStub = Class.forName("android.hardware.input.IInputManager$Stub");
        iInputManager = imStub.getMethod("asInterface", IBinder.class).invoke(null, imBinder);
        mInjectInputEvent = iInputManager.getClass().getMethod("injectInputEvent", InputEvent.class, int.class);
        mMotionSetDisplayId = MotionEvent.class.getMethod("setDisplayId", int.class);
        try {
            mKeySetDisplayId = KeyEvent.class.getMethod("setDisplayId", int.class);
        } catch (NoSuchMethodException e) {
            mKeySetDisplayId = null;
        }
        mAddUniqueIdAssoc = null;
        mRemoveUniqueIdAssoc = null;
        Class<?> imCls = iInputManager.getClass();
        String[][] assocPairs = new String[][]{
                {"addUniqueIdAssociationByPort", "removeUniqueIdAssociationByPort"},
                {"addUniqueIdAssociation", "removeUniqueIdAssociation"}
        };
        for (String[] pair : assocPairs) {
            try {
                Method addM = imCls.getMethod(pair[0], String.class, String.class);
                Method remM = null;
                try {
                    remM = imCls.getMethod(pair[1], String.class);
                } catch (NoSuchMethodException ignored) {}
                mAddUniqueIdAssoc = addM;
                mRemoveUniqueIdAssoc = remM;
                break;
            } catch (NoSuchMethodException ignored) {}
        }
    }

    private Context resolvePrivilegedContext() throws Exception {
        Class<?> atCls = Class.forName("android.app.ActivityThread");
        Object at = null;
        try {
            at = atCls.getMethod("currentActivityThread").invoke(null);
        } catch (Throwable ignored) {}
        if (at == null) {
            at = atCls.getMethod("systemMain").invoke(null);
        }
        final Context sysCtx = (Context) atCls.getMethod("getSystemContext").invoke(at);
        if (sysCtx == null) {
            throw new IllegalStateException("ActivityThread.getSystemContext() returned null");
        }

        if (myUid == 2000) {
            try {
                Context shellCtx = sysCtx.createPackageContext("com.android.shell", Context.CONTEXT_IGNORE_SECURITY);
                if (shellCtx != null) {
                    return shellCtx;
                }
            } catch (Throwable t) {
                logErr("createPackageContext(com.android.shell) failed, using ContextWrapper: " + t);
            }
            return new ContextWrapper(sysCtx) {
                @Override
                public String getPackageName() {
                    return "com.android.shell";
                }

                @Override
                public String getOpPackageName() {
                    return "com.android.shell";
                }

                @Override
                public AttributionSource getAttributionSource() {
                    if (Build.VERSION.SDK_INT >= 31) {
                        return new AttributionSource.Builder(2000)
                                .setPackageName("com.android.shell")
                                .build();
                    }
                    return super.getAttributionSource();
                }
            };
        }
        return sysCtx;
    }

    private Object buildVdConfig(int flags, boolean withUniqueId, boolean withIgnoreSize) throws Exception {
        Class<?> builderCls = Class.forName("android.hardware.display.VirtualDisplayConfig$Builder");
        Constructor<?> ctor = builderCls.getConstructor(String.class, int.class, int.class, int.class);
        Object builder = ctor.newInstance(displayName, width, height, dpi);
        builderCls.getMethod("setSurface", Surface.class).invoke(builder, imageReader.getSurface());
        builderCls.getMethod("setFlags", int.class).invoke(builder, flags);
        if (withUniqueId && uniqueId != null && !uniqueId.isEmpty()) {
            builderCls.getMethod("setUniqueId", String.class).invoke(builder, uniqueId);
        }
        if (withIgnoreSize) {
            try {
                builderCls.getMethod("setIgnoreActivitySizeRestrictions", boolean.class).invoke(builder, true);
            } catch (Throwable ignored) {}
        }
        if (fps > 0.0f) {
            try {
                builderCls.getMethod("setRequestedRefreshRate", float.class).invoke(builder, fps);
            } catch (Throwable ignored) {}
        }
        return builderCls.getMethod("build").invoke(builder);
    }

    private VirtualDisplay tryCreateVd(Object dmg, Method mCreate, Context ctx, int flags, boolean withUniqueId, boolean withIgnoreSize) throws Exception {
        Object config = buildVdConfig(flags, withUniqueId, withIgnoreSize);
        VirtualDisplay.Callback cb = new VirtualDisplay.Callback() {
            @Override public void onPaused() {}
            @Override public void onResumed() {}
            @Override public void onStopped() {
                if (!stopping.get()) {
                    logErr("VirtualDisplay stopped externally; cleaning up");
                    cleanup();
                    if (exitOnQuit) {
                        System.exit(0);
                    }
                }
            }
        };
        Executor directExec = new Executor() {
            @Override
            public void execute(Runnable command) {
                command.run();
            }
        };
        return (VirtualDisplay) mCreate.invoke(dmg, ctx, null, config, cb, directExec);
    }

    private void setupVirtualDisplay(Context vdCtx) throws Exception {
        cachedFrame = new byte[width * height * 4];

        readerThread = new HandlerThread("ae-imagereader", Process.THREAD_PRIORITY_BACKGROUND);
        readerThread.start();
        Handler readerHandler = new Handler(readerThread.getLooper());

        imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2);
        imageReader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
            @Override
            public void onImageAvailable(ImageReader reader) {
                if (stopping.get()) return;
                synchronized (pendingLock) {
                    if (pendingImage != null) {
                        try { pendingImage.close(); } catch (Throwable ignored) {}
                        pendingImage = null;
                    }
                }
                Image fresh = null;
                try {
                    fresh = reader.acquireLatestImage();
                } catch (IllegalStateException e) {
                    synchronized (pendingLock) {
                        if (pendingImage != null) {
                            try { pendingImage.close(); } catch (Throwable ignored) {}
                            pendingImage = null;
                        }
                    }
                    try {
                        fresh = reader.acquireLatestImage();
                    } catch (Throwable ignored) {}
                } catch (Throwable ignored) {}
                if (fresh == null) return;

                synchronized (pendingLock) {
                    if (stopping.get()) {
                        try { fresh.close(); } catch (Throwable ignored) {}
                        return;
                    }
                    if (pendingImage != null) {
                        try { pendingImage.close(); } catch (Throwable ignored) {}
                    }
                    pendingImage = fresh;
                    frameSeq.incrementAndGet();
                }
            }
        }, readerHandler);

        Class<?> dmgCls = Class.forName("android.hardware.display.DisplayManagerGlobal");
        Object dmg = dmgCls.getMethod("getInstance").invoke(null);
        Method mCreate = dmgCls.getMethod(
                "createVirtualDisplay",
                Context.class,
                Class.forName("android.media.projection.MediaProjection"),
                Class.forName("android.hardware.display.VirtualDisplayConfig"),
                VirtualDisplay.Callback.class,
                Executor.class
        );

        String[] tierNames = new String[]{"tier1_full", "tier2_uid", "tier2_no_uid", "tier3_minimal"};
        int[] tierFlags = new int[]{FLAGS_TIER_1, FLAGS_TIER_2, FLAGS_TIER_2, FLAGS_TIER_3};
        boolean[] tierUnique = new boolean[]{true, true, false, false};
        boolean[] tierIgnoreSize = new boolean[]{true, true, true, false};

        StringBuilder errLog = new StringBuilder();
        Throwable lastErr = null;
        for (int i = 0; i < tierNames.length; i++) {
            try {
                VirtualDisplay vd = tryCreateVd(dmg, mCreate, vdCtx, tierFlags[i], tierUnique[i], tierIgnoreSize[i]);
                if (vd != null && vd.getDisplay() != null) {
                    virtualDisplay = vd;
                    displayId = vd.getDisplay().getDisplayId();
                    actualFlags = tierFlags[i];
                    flagTier = tierNames[i];
                    tierError = errLog.toString();
                    actualUniqueId = resolveActualDisplayUniqueId(vd);
                    logErr("Created VirtualDisplay id=" + displayId + " uid=" + myUid
                            + " tier=" + flagTier + " flags=0x" + Integer.toHexString(actualFlags)
                            + " actualUniqueId=" + actualUniqueId
                            + (tierError.isEmpty() ? "" : " fallbackFrom=[" + tierError + "]"));
                    return;
                }
            } catch (Throwable t) {
                Throwable cause = t.getCause() != null ? t.getCause() : t;
                lastErr = cause;
                if (errLog.length() > 0) errLog.append(" | ");
                errLog.append(tierNames[i]).append(":").append(cause.getClass().getSimpleName())
                        .append("(").append(cause.getMessage()).append(")");
                logErr("VD attempt " + tierNames[i] + " failed: " + cause);
                // Only fall through gracefully on SecurityException / IllegalArgumentException / NoSuchMethodException
                if (!(cause instanceof SecurityException)
                        && !(cause instanceof IllegalArgumentException)
                        && !(cause instanceof NoSuchMethodException)) {
                    throw new RuntimeException("createVirtualDisplay failed: " + cause, cause);
                }
            }
        }
        throw new RuntimeException("All VirtualDisplay tiers failed (uid=" + myUid + "): " + errLog, lastErr);
    }

    // ---- Frame packing & preview downsampling ----

    private void packRgbaTight(Image img, byte[] dst) {
        Image.Plane plane = img.getPlanes()[0];
        ByteBuffer buf = plane.getBuffer();
        int pixelStride = plane.getPixelStride();
        int rowStride = plane.getRowStride();
        int imgW = Math.min(width, img.getWidth());
        int imgH = Math.min(height, img.getHeight());
        int dstRowBytes = width * 4;
        int copyRowBytes = imgW * 4;
        buf.rewind();
        if (pixelStride == 4 && rowStride == dstRowBytes && imgW == width && imgH == height) {
            buf.get(dst, 0, dstRowBytes * height);
        } else if (pixelStride == 4) {
            for (int y = 0; y < imgH; y++) {
                buf.position(y * rowStride);
                buf.get(dst, y * dstRowBytes, copyRowBytes);
            }
        } else {
            byte[] rowTmp = new byte[rowStride];
            for (int y = 0; y < imgH; y++) {
                buf.position(y * rowStride);
                int toRead = Math.min(rowStride, buf.remaining());
                buf.get(rowTmp, 0, toRead);
                int dstOff = y * dstRowBytes;
                for (int x = 0; x < imgW; x++) {
                    int srcOff = x * pixelStride;
                    dst[dstOff++] = rowTmp[srcOff];
                    dst[dstOff++] = rowTmp[srcOff + 1];
                    dst[dstOff++] = rowTmp[srcOff + 2];
                    dst[dstOff++] = rowTmp[srcOff + 3];
                }
            }
        }
    }

    private boolean refreshLatestLocked() {
        Image img = null;
        long seq = 0L;
        synchronized (pendingLock) {
            if (pendingImage != null) {
                img = pendingImage;
                pendingImage = null;
                seq = frameSeq.get();
            }
        }
        if (img == null && imageReader != null) {
            try {
                img = imageReader.acquireLatestImage();
                if (img != null) {
                    seq = frameSeq.incrementAndGet();
                }
            } catch (Throwable ignored) {}
        }
        if (img != null) {
            try {
                packRgbaTight(img, cachedFrame);
                cachedSeq = seq;
                hasFrame = true;
            } finally {
                try { img.close(); } catch (Throwable ignored) {}
            }
        }
        return hasFrame;
    }

    private void handleFrame(DataOutputStream dos) throws Exception {
        synchronized (packLock) {
            if (!refreshLatestLocked()) {
                writeTextResp(dos, STATUS_ERR, "NO_FRAME");
                return;
            }
            int pixelLen = cachedFrame.length;
            dos.writeInt(STATUS_OK);
            dos.writeInt(12 + pixelLen);
            dos.writeInt(width);
            dos.writeInt(height);
            dos.writeInt(pixelLen);
            dos.write(cachedFrame, 0, pixelLen);
            dos.flush();
        }
    }

    private void handlePreview(DataOutputStream dos, int reqMaxW, long lastSeq) throws Exception {
        synchronized (packLock) {
            int dstW = Math.min(width, Math.max(160, reqMaxW));
            dstW = (dstW / 2) * 2;
            int dstH = Math.max(90, Math.round((float) height * dstW / (float) width));
            dstH = (dstH / 2) * 2;

            boolean sameSize = (lastPreviewW == dstW && lastPreviewH == dstH);
            long currentPending = frameSeq.get();
            if (hasFrame && sameSize && cachedSeq == lastSeq && currentPending == lastSeq) {
                dos.writeInt(STATUS_UNCHANGED);
                dos.writeInt(0);
                dos.flush();
                return;
            }
            if (!refreshLatestLocked()) {
                writeTextResp(dos, STATUS_ERR, "NO_FRAME");
                return;
            }
            if (sameSize && cachedSeq == lastSeq) {
                dos.writeInt(STATUS_UNCHANGED);
                dos.writeInt(0);
                dos.flush();
                return;
            }

            if (previewBuf == null || !sameSize) {
                previewBuf = new byte[dstW * dstH * 2];
                previewXMap = new int[dstW];
                previewYMap = new int[dstH];
                for (int x = 0; x < dstW; x++) {
                    previewXMap[x] = ((x * width) / dstW) * 4;
                }
                for (int y = 0; y < dstH; y++) {
                    previewYMap[y] = ((y * height) / dstH) * width * 4;
                }
                lastPreviewW = dstW;
                lastPreviewH = dstH;
            }

            int outIdx = 0;
            for (int y = 0; y < dstH; y++) {
                int rowOff = previewYMap[y];
                for (int x = 0; x < dstW; x++) {
                    int srcOff = rowOff + previewXMap[x];
                    int r = cachedFrame[srcOff] & 0xFF;
                    int g = cachedFrame[srcOff + 1] & 0xFF;
                    int b = cachedFrame[srcOff + 2] & 0xFF;
                    int rgb565 = ((r & 0xF8) << 8) | ((g & 0xFC) << 3) | (b >> 3);
                    // Little-endian RGB_565 matches Android Bitmap.copyPixelsFromBuffer
                    previewBuf[outIdx++] = (byte) (rgb565 & 0xFF);
                    previewBuf[outIdx++] = (byte) ((rgb565 >> 8) & 0xFF);
                }
            }

            int len = previewBuf.length;
            dos.writeInt(STATUS_OK);
            dos.writeInt(20 + len);
            dos.writeInt(dstW);
            dos.writeInt(dstH);
            dos.writeLong(cachedSeq);
            dos.writeInt(len);
            dos.write(previewBuf, 0, len);
            dos.flush();
        }
    }

    // ---- Input injection ----

    private float clampCoord(float v, int maxExclusive) {
        if (v < 0f) return 0f;
        float hi = (float) (maxExclusive - 1);
        return v > hi ? hi : v;
    }

    private String resolveActualDisplayUniqueId(VirtualDisplay vd) {
        if (vd == null || vd.getDisplay() == null) return "";
        try {
            Method m = vd.getDisplay().getClass().getMethod("getUniqueId");
            Object v = m.invoke(vd.getDisplay());
            if (v instanceof String && !((String) v).isEmpty()) {
                return (String) v;
            }
        } catch (Throwable ignored) {}
        return "";
    }

    private void setupUinputTouch() {
        uinputReady = false;
        uinputError = "";
        uinputFd = -1;
        uinputAssocRegistered = false;
        if (myUid != 0) {
            uinputError = "non_root_uid_" + myUid;
            return;
        }
        if (!NativeSys.isLoaded()) {
            uinputError = "native_not_loaded";
            return;
        }
        if (actualUniqueId == null || actualUniqueId.isEmpty()) {
            uinputError = "missing_display_unique_id";
            return;
        }
        if (mAddUniqueIdAssoc == null) {
            uinputError = "missing_assoc_api";
            return;
        }
        try {
            // Clear any stale association for this port before re-registering
            if (mRemoveUniqueIdAssoc != null) {
                try {
                    mRemoveUniqueIdAssoc.invoke(iInputManager, UINPUT_PHYS_PORT);
                } catch (Throwable ignored) {}
            }
            mAddUniqueIdAssoc.invoke(iInputManager, UINPUT_PHYS_PORT, actualUniqueId);
            uinputAssocRegistered = true;

            int fd = NativeSys.nativeUinputOpen(UINPUT_DEV_NAME, UINPUT_PHYS_PORT, width, height);
            if (fd < 0) {
                uinputError = "uinput_open_err_" + (-fd);
                cleanupUinputTouch();
                logErr("setupUinputTouch failed: " + uinputError);
                return;
            }
            uinputFd = fd;
            // Give EventHub/InputReader a moment to open /dev/input/eventX and bind to Viewport VIRTUAL
            try { Thread.sleep(220); } catch (InterruptedException ignored) {}
            uinputReady = true;
            logErr("uinput ready fd=" + fd + " dev=" + UINPUT_DEV_NAME
                    + " phys=" + UINPUT_PHYS_PORT + " -> " + actualUniqueId
                    + " (" + width + "x" + height + ")");
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            uinputError = cause.getClass().getSimpleName() + ":" + cause.getMessage();
            cleanupUinputTouch();
            logErr("setupUinputTouch exception: " + uinputError);
        }
    }

    private void cleanupUinputTouch() {
        int fd = uinputFd;
        uinputReady = false;
        uinputFd = -1;
        synchronized (injectLock) {
            if (fd >= 0) {
                uinputReleaseAllSlotsLocked(fd);
                try { NativeSys.nativeUinputClose(fd); } catch (Throwable ignored) {}
            }
            for (int i = 0; i < uinputSlotPointerId.length; i++) {
                uinputSlotPointerId[i] = -1;
                uinputSlotTrackingId[i] = -1;
            }
        }
        if (uinputAssocRegistered && mRemoveUniqueIdAssoc != null && iInputManager != null) {
            uinputAssocRegistered = false;
            try {
                mRemoveUniqueIdAssoc.invoke(iInputManager, UINPUT_PHYS_PORT);
            } catch (Throwable ignored) {}
        }
    }

    private boolean useUinput() {
        return preferUinput && uinputReady && uinputFd >= 0;
    }

    private int nextTrackingIdLocked() {
        int id = uinputNextTrackingId++;
        if (uinputNextTrackingId > 60000) uinputNextTrackingId = 1;
        return id;
    }

    private int countActiveUinputSlotsLocked() {
        int c = 0;
        for (int tid : uinputSlotTrackingId) {
            if (tid >= 0) c++;
        }
        return c;
    }

    private void uinputReleaseAllSlotsLocked(int fd) {
        if (fd < 0) return;
        int n = 0;
        for (int s = 0; s < uinputSlotTrackingId.length; s++) {
            if (uinputSlotTrackingId[s] >= 0) {
                uinputTmpSlots[n] = s;
                uinputTmpTids[n] = -1;
                uinputTmpXs[n] = 0;
                uinputTmpYs[n] = 0;
                uinputTmpMajors[n] = 0;
                uinputTmpPressures[n] = 0;
                n++;
                uinputSlotTrackingId[s] = -1;
                uinputSlotPointerId[s] = -1;
            }
        }
        if (n > 0) {
            NativeSys.nativeUinputSyncFrame(
                    fd, uinputTmpSlots, uinputTmpTids, uinputTmpXs, uinputTmpYs,
                    uinputTmpMajors, uinputTmpPressures, n, 0
            );
        }
    }

    private boolean uinputEmitSingleLocked(int slot, int trackingId, float x, float y, float pressure, float major, int btnTouch) {
        int fd = uinputFd;
        if (fd < 0) return false;
        uinputTmpSlots[0] = slot;
        uinputTmpTids[0] = trackingId;
        uinputTmpXs[0] = Math.round(clampCoord(x, width));
        uinputTmpYs[0] = Math.round(clampCoord(y, height));
        uinputTmpMajors[0] = Math.max(1, Math.min(255, Math.round(major)));
        uinputTmpPressures[0] = Math.max(0, Math.min(255, Math.round(pressure * 255f)));
        int rc = NativeSys.nativeUinputSyncFrame(
                fd, uinputTmpSlots, uinputTmpTids, uinputTmpXs, uinputTmpYs,
                uinputTmpMajors, uinputTmpPressures, 1, btnTouch
        );
        return rc == 0;
    }

    private void uinputMotionDirectLocked(int maskedAction, int actionIndex, int[] ids, float[] xs, float[] ys) {
        int fd = uinputFd;
        if (fd < 0) return;
        int count = Math.min(ids.length, 10);
        if (count <= 0) return;

        if (maskedAction == MotionEvent.ACTION_UP || maskedAction == MotionEvent.ACTION_CANCEL) {
            uinputReleaseAllSlotsLocked(fd);
            return;
        }

        if (maskedAction == MotionEvent.ACTION_DOWN) {
            uinputReleaseAllSlotsLocked(fd);
        }

        int leavingPointerId = (maskedAction == MotionEvent.ACTION_POINTER_UP && actionIndex >= 0 && actionIndex < count)
                ? ids[actionIndex] : -1;

        int hadActive = countActiveUinputSlotsLocked();
        int n = 0;

        // Release any active slot no longer present in ids (or explicitly leaving)
        for (int s = 0; s < uinputSlotPointerId.length && n < 10; s++) {
            int pid = uinputSlotPointerId[s];
            if (pid < 0) continue;
            boolean keep = (pid != leavingPointerId);
            if (keep) {
                boolean found = false;
                for (int i = 0; i < count; i++) {
                    if (ids[i] == pid) { found = true; break; }
                }
                keep = found;
            }
            if (!keep) {
                uinputTmpSlots[n] = s;
                uinputTmpTids[n] = -1;
                uinputTmpXs[n] = 0;
                uinputTmpYs[n] = 0;
                uinputTmpMajors[n] = 0;
                uinputTmpPressures[n] = 0;
                n++;
                uinputSlotPointerId[s] = -1;
                uinputSlotTrackingId[s] = -1;
            }
        }

        // Update / allocate slots for active pointers
        for (int i = 0; i < count && n < 10; i++) {
            int pid = ids[i];
            if (pid == leavingPointerId) continue;
            int slot = -1;
            for (int s = 0; s < uinputSlotPointerId.length; s++) {
                if (uinputSlotPointerId[s] == pid) { slot = s; break; }
            }
            if (slot < 0) {
                for (int s = 0; s < uinputSlotPointerId.length; s++) {
                    if (uinputSlotPointerId[s] < 0) { slot = s; break; }
                }
            }
            if (slot < 0) continue;
            if (uinputSlotTrackingId[slot] < 0) {
                uinputSlotPointerId[slot] = pid;
                uinputSlotTrackingId[slot] = nextTrackingIdLocked();
            }
            uinputTmpSlots[n] = slot;
            uinputTmpTids[n] = uinputSlotTrackingId[slot];
            uinputTmpXs[n] = Math.round(clampCoord(xs[i], width));
            uinputTmpYs[n] = Math.round(clampCoord(ys[i], height));
            uinputTmpMajors[n] = 14 + rng.nextInt(5);
            uinputTmpPressures[n] = 140 + rng.nextInt(30);
            n++;
        }

        int nowActive = countActiveUinputSlotsLocked();
        int btnTouch = -1;
        if (hadActive == 0 && nowActive > 0) btnTouch = 1;
        else if (hadActive > 0 && nowActive == 0) btnTouch = 0;

        if (n > 0 || btnTouch >= 0) {
            NativeSys.nativeUinputSyncFrame(
                    fd, uinputTmpSlots, uinputTmpTids, uinputTmpXs, uinputTmpYs,
                    uinputTmpMajors, uinputTmpPressures, n, btnTouch
            );
        }
    }

    private void injectMotionDirect(int maskedAction, int actionIndex, int[] ids, float[] xs, float[] ys) throws Exception {
        int count = ids.length;
        if (count <= 0) return;

        synchronized (injectLock) {
            if (useUinput()) {
                uinputMotionDirectLocked(maskedAction, actionIndex, ids, xs, ys);
                return;
            }
            long now = SystemClock.uptimeMillis();
            if (maskedAction == MotionEvent.ACTION_DOWN || manualDownTime == 0L) {
                manualDownTime = now;
            }
            int action = maskedAction;
            if (maskedAction == MotionEvent.ACTION_POINTER_DOWN || maskedAction == MotionEvent.ACTION_POINTER_UP) {
                action = maskedAction | (actionIndex << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
            }

            MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[count];
            MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[count];
            for (int i = 0; i < count; i++) {
                MotionEvent.PointerProperties pp = new MotionEvent.PointerProperties();
                pp.id = ids[i];
                pp.toolType = MotionEvent.TOOL_TYPE_FINGER;
                props[i] = pp;

                MotionEvent.PointerCoords pc = new MotionEvent.PointerCoords();
                pc.x = clampCoord(xs[i], width);
                pc.y = clampCoord(ys[i], height);
                pc.pressure = (maskedAction == MotionEvent.ACTION_UP || maskedAction == MotionEvent.ACTION_CANCEL)
                        ? 0f : (0.55f + rng.nextFloat() * 0.12f);
                pc.size = 0.1f;
                pc.touchMajor = 12f;
                pc.touchMinor = 10f;
                coords[i] = pc;
            }

            MotionEvent ev = MotionEvent.obtain(
                    manualDownTime,
                    now,
                    action,
                    count,
                    props,
                    coords,
                    0,
                    0,
                    1.0f,
                    1.0f,
                    0,
                    0,
                    InputDevice.SOURCE_TOUCHSCREEN,
                    0
            );
            try {
                mMotionSetDisplayId.invoke(ev, displayId);
                mInjectInputEvent.invoke(iInputManager, ev, INJECT_ASYNC);
            } finally {
                ev.recycle();
            }

            if (maskedAction == MotionEvent.ACTION_UP || maskedAction == MotionEvent.ACTION_CANCEL) {
                manualDownTime = 0L;
            }
        }
    }

    private void injectKey(int keyCode) throws Exception {
        if (keyCode == KeyEvent.KEYCODE_BACK && useUinput()) {
            synchronized (injectLock) {
                int fd = uinputFd;
                if (fd >= 0 && NativeSys.nativeUinputSendKey(fd, NativeSys.LINUX_KEY_BACK, 1) == 0) {
                    Thread.sleep(32 + rng.nextInt(16));
                    NativeSys.nativeUinputSendKey(fd, NativeSys.LINUX_KEY_BACK, 0);
                    return;
                }
            }
        }
        long now = SystemClock.uptimeMillis();
        KeyEvent down = new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, 0, -1, 0, 0, InputDevice.SOURCE_KEYBOARD);
        KeyEvent up = new KeyEvent(now, now + 35, KeyEvent.ACTION_UP, keyCode, 0, 0, -1, 0, 0, InputDevice.SOURCE_KEYBOARD);
        if (mKeySetDisplayId != null) {
            mKeySetDisplayId.invoke(down, displayId);
            mKeySetDisplayId.invoke(up, displayId);
        }
        mInjectInputEvent.invoke(iInputManager, down, INJECT_ASYNC);
        Thread.sleep(35);
        mInjectInputEvent.invoke(iInputManager, up, INJECT_ASYNC);
    }

    private void injectSinglePointEvent(int action, long downTime, long eventTime, float x, float y, float pressure, float major) throws Exception {
        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[1];
        MotionEvent.PointerProperties pp = new MotionEvent.PointerProperties();
        pp.id = 0;
        pp.toolType = MotionEvent.TOOL_TYPE_FINGER;
        props[0] = pp;

        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[1];
        MotionEvent.PointerCoords pc = new MotionEvent.PointerCoords();
        pc.x = clampCoord(x, width);
        pc.y = clampCoord(y, height);
        pc.pressure = (action == MotionEvent.ACTION_UP) ? 0f : pressure;
        pc.size = Math.max(0.05f, Math.min(0.20f, major / 120f));
        pc.touchMajor = major;
        pc.touchMinor = major * 0.86f;
        coords[0] = pc;

        MotionEvent ev = MotionEvent.obtain(
                downTime, eventTime, action, 1, props, coords,
                0, 0, 1.0f, 1.0f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0
        );
        try {
            mMotionSetDisplayId.invoke(ev, displayId);
            mInjectInputEvent.invoke(iInputManager, ev, INJECT_ASYNC);
        } finally {
            ev.recycle();
        }
    }

    private void injectTap(float x, float y, int durMs) throws Exception {
        if (durMs < 10) durMs = 10;
        if (durMs > 30000) durMs = 30000;
        float baseP = 0.50f + rng.nextFloat() * 0.14f;
        float baseMajor = 11f + rng.nextFloat() * 4f;
        float driftX = (rng.nextFloat() - 0.5f) * 2.2f;
        float driftY = (rng.nextFloat() - 0.5f) * 2.2f;
        synchronized (injectLock) {
            if (useUinput()) {
                int tid = nextTrackingIdLocked();
                if (uinputEmitSingleLocked(0, tid, x, y, baseP * 0.78f, baseMajor * 0.88f, 1)) {
                    if (durMs >= 45) {
                        int mid = durMs / 2 + rng.nextInt(Math.max(1, durMs / 5));
                        if (mid >= durMs - 8) mid = durMs / 2;
                        Thread.sleep(mid);
                        uinputEmitSingleLocked(0, tid, x + driftX, y + driftY, baseP, baseMajor, -1);
                        int rem = durMs - mid;
                        if (rem > 0) Thread.sleep(rem);
                    } else {
                        Thread.sleep(durMs);
                    }
                    uinputEmitSingleLocked(0, -1, x + driftX, y + driftY, 0f, 0f, 0);
                    return;
                }
            }
            long down = SystemClock.uptimeMillis();
            injectSinglePointEvent(MotionEvent.ACTION_DOWN, down, down, x, y, baseP * 0.8f, baseMajor * 0.9f);
            if (durMs >= 45) {
                int mid = durMs / 2;
                Thread.sleep(mid);
                injectSinglePointEvent(MotionEvent.ACTION_MOVE, down, SystemClock.uptimeMillis(),
                        x + driftX, y + driftY, baseP, baseMajor);
                Thread.sleep(durMs - mid);
            } else {
                Thread.sleep(durMs);
            }
            injectSinglePointEvent(MotionEvent.ACTION_UP, down, SystemClock.uptimeMillis(),
                    x + driftX, y + driftY, 0f, baseMajor * 0.85f);
        }
    }

    private void injectPath(int durMs, float[] xs, float[] ys) throws Exception {
        int n = xs.length;
        if (n <= 0) return;
        if (n == 1) {
            injectTap(xs[0], ys[0], durMs);
            return;
        }
        if (durMs < SWIPE_FRAME_MS) durMs = SWIPE_FRAME_MS;
        if (durMs > 30000) durMs = 30000;

        int segs = n - 1;
        float curP = 0.46f + rng.nextFloat() * 0.10f;
        float peakP = 0.62f + rng.nextFloat() * 0.12f;
        float curMajor = 11f + rng.nextFloat() * 3f;

        synchronized (injectLock) {
            boolean viaUinput = useUinput();
            int tid = viaUinput ? nextTrackingIdLocked() : -1;
            long totalStart = SystemClock.uptimeMillis();
            if (viaUinput) {
                if (!uinputEmitSingleLocked(0, tid, xs[0], ys[0], curP, curMajor, 1)) {
                    viaUinput = false;
                }
            }
            if (!viaUinput) {
                injectSinglePointEvent(MotionEvent.ACTION_DOWN, totalStart, totalStart, xs[0], ys[0], curP, curMajor);
            }

            for (int seg = 0; seg < segs && !stopping.get(); seg++) {
                float sx = xs[seg], sy = ys[seg];
                float ex = xs[seg + 1], ey = ys[seg + 1];
                float dx = ex - sx;
                float dy = ey - sy;
                float dist = (float) Math.hypot(dx, dy);

                // Subtle lateral quadratic Bezier bow for natural finger arc (keeps start/end exact)
                float bow = (dist > 24f) ? Math.min(5.5f, dist * 0.035f) * (rng.nextBoolean() ? 1f : -1f) : 0f;
                float nx = dist > 1e-3f ? (-dy / dist) : 0f;
                float ny = dist > 1e-3f ? (dx / dist) : 0f;
                float cx = (sx + ex) * 0.5f + nx * bow;
                float cy = (sy + ey) * 0.5f + ny * bow;

                int segDur = Math.max(SWIPE_FRAME_MS, durMs / segs);
                int steps = Math.max(2, (segDur + SWIPE_FRAME_MS / 2) / SWIPE_FRAME_MS);
                long segStart = SystemClock.uptimeMillis();

                for (int i = 1; i <= steps && !stopping.get(); i++) {
                    // Slight timing jitter (+/- 2ms) so intervals aren't locked to exact 14ms
                    int jitter = (i < steps) ? (rng.nextInt(5) - 2) : 0;
                    long target = segStart + ((long) segDur * i) / steps + jitter;
                    long wait = target - SystemClock.uptimeMillis();
                    if (wait > 0) Thread.sleep(wait);

                    float u = (float) i / (float) steps;
                    // Mild ease-in-out for single-segment swipes; linear blend for multi-segment joystick holds
                    float t = (segs == 1) ? (0.35f * u + 0.65f * (u * u * (3f - 2f * u))) : u;
                    float omt = 1f - t;
                    float px = omt * omt * sx + 2f * omt * t * cx + t * t * ex;
                    float py = omt * omt * sy + 2f * omt * t * cy + t * t * ey;
                    if (i < steps) {
                        px += (rng.nextFloat() - 0.5f) * 0.9f;
                        py += (rng.nextFloat() - 0.5f) * 0.9f;
                    }

                    // Continuous smooth pressure & contact size envelope
                    float progress = ((float) seg + u) / (float) segs;
                    float targetP = (progress < 0.15f)
                            ? (curP + (peakP - curP) * (progress / 0.15f))
                            : (progress > 0.85f ? peakP * (1f - (progress - 0.85f) * 1.1f) : peakP);
                    curP = curP * 0.72f + targetP * 0.28f + (rng.nextFloat() - 0.5f) * 0.015f;
                    if (curP < 0.35f) curP = 0.35f;
                    if (curP > 0.82f) curP = 0.82f;
                    curMajor = curMajor * 0.80f + (10f + curP * 9f) * 0.20f;

                    if (viaUinput) {
                        uinputEmitSingleLocked(0, tid, px, py, curP, curMajor, -1);
                    } else {
                        injectSinglePointEvent(MotionEvent.ACTION_MOVE, totalStart, SystemClock.uptimeMillis(), px, py, curP, curMajor);
                    }
                }
            }

            if (viaUinput) {
                uinputEmitSingleLocked(0, -1, xs[n - 1], ys[n - 1], 0f, 0f, 0);
            } else {
                injectSinglePointEvent(MotionEvent.ACTION_UP, totalStart, SystemClock.uptimeMillis(), xs[n - 1], ys[n - 1], 0f, curMajor * 0.85f);
            }
        }
    }

    // ---- Native /proc, sysfs, and hidden Binder helpers ----

    private static int resolveAppOpCode(String fieldName, String opStr, int fallback) {
        try {
            java.lang.reflect.Field f = AppOpsManager.class.getDeclaredField(fieldName);
            f.setAccessible(true);
            return f.getInt(null);
        } catch (Throwable ignored) {}
        try {
            Method m = AppOpsManager.class.getMethod("strOpToOp", String.class);
            Object v = m.invoke(null, opStr);
            if (v instanceof Integer) return (Integer) v;
        } catch (Throwable ignored) {}
        return fallback;
    }

    private static IBinder getServiceBinder(String name) {
        synchronized (sBinderLock) {
            if (!sServiceManagerChecked) {
                sServiceManagerChecked = true;
                try {
                    Class<?> smCls = Class.forName("android.os.ServiceManager");
                    sGetServiceMethod = smCls.getMethod("getService", String.class);
                } catch (Throwable t) {
                    logErr("ServiceManager lookup failed: " + t.getMessage());
                }
            }
            if (sGetServiceMethod == null) return null;
            try {
                return (IBinder) sGetServiceMethod.invoke(null, name);
            } catch (Throwable ignored) {
                return null;
            }
        }
    }

    private static int resolvePackageUidNative(String pkg) {
        if (pkg == null || pkg.isEmpty()) return -1;
        Method mLong;
        Method mInt;
        Object pm;
        synchronized (sBinderLock) {
            if (!sPmChecked) {
                sPmChecked = true;
                try {
                    IBinder b = getServiceBinder("package");
                    if (b != null) {
                        Class<?> stub = Class.forName("android.content.pm.IPackageManager$Stub");
                        sPackageManager = stub.getMethod("asInterface", IBinder.class).invoke(null, b);
                        if (sPackageManager != null) {
                            try {
                                sPmGetUidLong = sPackageManager.getClass().getMethod("getPackageUid", String.class, long.class, int.class);
                            } catch (NoSuchMethodException ignored) {}
                            try {
                                sPmGetUidInt = sPackageManager.getClass().getMethod("getPackageUid", String.class, int.class, int.class);
                            } catch (NoSuchMethodException ignored) {}
                        }
                    }
                } catch (Throwable t) {
                    logErr("IPackageManager init failed: " + t.getMessage());
                }
            }
            pm = sPackageManager;
            mLong = sPmGetUidLong;
            mInt = sPmGetUidInt;
        }
        if (pm == null) return -1;
        try {
            if (mLong != null) {
                Object v = mLong.invoke(pm, pkg, 0L, 0);
                if (v instanceof Integer) return (Integer) v;
            }
            if (mInt != null) {
                Object v = mInt.invoke(pm, pkg, 0, 0);
                if (v instanceof Integer) return (Integer) v;
            }
        } catch (Throwable t) {
            logErr("getPackageUid(" + pkg + ") failed: " + t.getMessage());
        }
        return -1;
    }

    private static boolean setAppOpModeNative(int opCode, int uid, String pkg, int mode) {
        Object svc;
        Method mSetMode;
        synchronized (sBinderLock) {
            if (!sAppOpsChecked) {
                sAppOpsChecked = true;
                try {
                    IBinder b = getServiceBinder("appops");
                    if (b != null) {
                        Class<?> stub = Class.forName("com.android.internal.app.IAppOpsService$Stub");
                        sAppOpsService = stub.getMethod("asInterface", IBinder.class).invoke(null, b);
                        if (sAppOpsService != null) {
                            sAppOpsSetMode = sAppOpsService.getClass().getMethod(
                                    "setMode", int.class, int.class, String.class, int.class
                            );
                        }
                    }
                } catch (Throwable t) {
                    logErr("IAppOpsService init failed: " + t.getMessage());
                }
            }
            svc = sAppOpsService;
            mSetMode = sAppOpsSetMode;
        }
        if (svc == null || mSetMode == null || uid < 0) return false;
        try {
            mSetMode.invoke(svc, opCode, uid, pkg, mode);
            return true;
        } catch (Throwable t) {
            logErr("IAppOpsService.setMode(" + opCode + "," + pkg + "," + mode + ") failed: " + t.getMessage());
            return false;
        }
    }

    private static boolean initDeviceIdleLocked() {
        if (!sDeviceIdleChecked) {
            sDeviceIdleChecked = true;
            try {
                IBinder b = getServiceBinder("deviceidle");
                if (b != null) {
                    Class<?> stub = Class.forName("android.os.IDeviceIdleController$Stub");
                    sDeviceIdleController = stub.getMethod("asInterface", IBinder.class).invoke(null, b);
                    if (sDeviceIdleController != null) {
                        sIdleAddWhitelist = sDeviceIdleController.getClass().getMethod("addPowerSaveWhitelistApp", String.class);
                        sIdleRemoveWhitelist = sDeviceIdleController.getClass().getMethod("removePowerSaveWhitelistApp", String.class);
                    }
                }
            } catch (Throwable t) {
                logErr("IDeviceIdleController init failed: " + t.getMessage());
            }
        }
        return sDeviceIdleController != null;
    }

    private static boolean addDeviceIdleWhitelistNative(String pkg) {
        Object svc;
        Method m;
        synchronized (sBinderLock) {
            if (!initDeviceIdleLocked()) return false;
            svc = sDeviceIdleController;
            m = sIdleAddWhitelist;
        }
        if (m == null) return false;
        try {
            m.invoke(svc, pkg);
            return true;
        } catch (Throwable t) {
            logErr("addPowerSaveWhitelistApp(" + pkg + ") failed: " + t.getMessage());
            return false;
        }
    }

    private static boolean removeDeviceIdleWhitelistNative(String pkg) {
        Object svc;
        Method m;
        synchronized (sBinderLock) {
            if (!initDeviceIdleLocked()) return false;
            svc = sDeviceIdleController;
            m = sIdleRemoveWhitelist;
        }
        if (m == null) return false;
        try {
            m.invoke(svc, pkg);
            return true;
        } catch (Throwable t) {
            logErr("removePowerSaveWhitelistApp(" + pkg + ") failed: " + t.getMessage());
            return false;
        }
    }

    private static java.lang.reflect.Field findFieldInHierarchy(Class<?> cls, String name) {
        Class<?> c = cls;
        while (c != null && c != Object.class) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            }
        }
        return null;
    }

    private static int hasActivityOnDisplayNative(String pkg, int targetDisplayId) {
        if (pkg == null || pkg.isEmpty() || targetDisplayId < 0) return -1;
        Object svc;
        Method mOnDisp;
        Method mAll;
        synchronized (sBinderLock) {
            if (!sAtmChecked) {
                sAtmChecked = true;
                try {
                    IBinder b = getServiceBinder("activity_task");
                    if (b != null) {
                        Class<?> stub = Class.forName("android.app.IActivityTaskManager$Stub");
                        sActivityTaskManager = stub.getMethod("asInterface", IBinder.class).invoke(null, b);
                        if (sActivityTaskManager != null) {
                            try {
                                sAtmGetRootTasksOnDisplay = sActivityTaskManager.getClass()
                                        .getMethod("getAllRootTaskInfosOnDisplay", int.class);
                            } catch (NoSuchMethodException ignored) {}
                            try {
                                sAtmGetAllRootTasks = sActivityTaskManager.getClass()
                                        .getMethod("getAllRootTaskInfos");
                            } catch (NoSuchMethodException ignored) {}
                        }
                    }
                } catch (Throwable t) {
                    logErr("IActivityTaskManager init failed: " + t.getMessage());
                }
            }
            svc = sActivityTaskManager;
            mOnDisp = sAtmGetRootTasksOnDisplay;
            mAll = sAtmGetAllRootTasks;
        }
        if (svc == null || (mOnDisp == null && mAll == null)) return -1;
        try {
            Object listObj;
            boolean needDisplayFilter;
            if (mOnDisp != null) {
                listObj = mOnDisp.invoke(svc, targetDisplayId);
                needDisplayFilter = false;
            } else {
                listObj = mAll.invoke(svc);
                needDisplayFilter = true;
            }
            if (!(listObj instanceof List<?>)) return -1;
            String[] compFields = new String[]{"topActivity", "baseActivity", "origActivity", "realActivity"};
            for (Object info : (List<?>) listObj) {
                if (info == null) continue;
                Class<?> ic = info.getClass();
                if (needDisplayFilter) {
                    java.lang.reflect.Field fDisp = findFieldInHierarchy(ic, "displayId");
                    if (fDisp == null) continue;
                    Object dVal = fDisp.get(info);
                    if (!(dVal instanceof Integer) || ((Integer) dVal) != targetDisplayId) continue;
                }
                for (String fname : compFields) {
                    java.lang.reflect.Field f = findFieldInHierarchy(ic, fname);
                    if (f == null) continue;
                    Object v = f.get(info);
                    if (v instanceof ComponentName && pkg.equals(((ComponentName) v).getPackageName())) {
                        return 1;
                    }
                }
                java.lang.reflect.Field fNames = findFieldInHierarchy(ic, "childTaskNames");
                if (fNames != null) {
                    Object v = fNames.get(info);
                    if (v instanceof String[]) {
                        for (String taskName : (String[]) v) {
                            if (taskName != null && (pkg.equals(taskName) || taskName.startsWith(pkg + "/"))) {
                                return 1;
                            }
                        }
                    }
                }
            }
            return 0;
        } catch (Throwable t) {
            logErr("hasActivityOnDisplayNative(" + pkg + "," + targetDisplayId + ") failed: " + t.getMessage());
            return -1;
        }
    }

    private static boolean forceStopPackageNative(String pkg) {
        Object svc;
        Method m;
        synchronized (sBinderLock) {
            if (!sAmChecked) {
                sAmChecked = true;
                try {
                    IBinder b = getServiceBinder("activity");
                    if (b != null) {
                        Class<?> stub = Class.forName("android.app.IActivityManager$Stub");
                        sActivityManager = stub.getMethod("asInterface", IBinder.class).invoke(null, b);
                        if (sActivityManager != null) {
                            sAmForceStop = sActivityManager.getClass().getMethod("forceStopPackage", String.class, int.class);
                        }
                    }
                } catch (Throwable t) {
                    logErr("IActivityManager init failed: " + t.getMessage());
                }
            }
            svc = sActivityManager;
            m = sAmForceStop;
        }
        if (svc == null || m == null) return false;
        try {
            m.invoke(svc, pkg, 0);
            return true;
        } catch (Throwable t) {
            logErr("forceStopPackage(" + pkg + ") failed: " + t.getMessage());
            return false;
        }
    }

    private static void setAppActiveNative(String pkg) {
        Object svc;
        Method mInactive;
        Method mBucket;
        synchronized (sBinderLock) {
            if (!sUsageChecked) {
                sUsageChecked = true;
                try {
                    IBinder b = getServiceBinder("usagestats");
                    if (b != null) {
                        Class<?> stub = Class.forName("android.app.usage.IUsageStatsManager$Stub");
                        sUsageStatsManager = stub.getMethod("asInterface", IBinder.class).invoke(null, b);
                        if (sUsageStatsManager != null) {
                            try {
                                sUsageSetInactive = sUsageStatsManager.getClass().getMethod(
                                        "setAppInactive", String.class, boolean.class, int.class
                                );
                            } catch (NoSuchMethodException ignored) {}
                            try {
                                sUsageSetBucket = sUsageStatsManager.getClass().getMethod(
                                        "setAppStandbyBucket", String.class, int.class, int.class
                                );
                            } catch (NoSuchMethodException ignored) {}
                        }
                    }
                } catch (Throwable t) {
                    logErr("IUsageStatsManager init failed: " + t.getMessage());
                }
            }
            svc = sUsageStatsManager;
            mInactive = sUsageSetInactive;
            mBucket = sUsageSetBucket;
        }
        if (svc == null) return;
        if (mInactive != null) {
            try {
                mInactive.invoke(svc, pkg, false, 0);
            } catch (Throwable t) {
                logErr("setAppInactive(" + pkg + ") failed: " + t.getMessage());
            }
        }
        if (mBucket != null) {
            try {
                mBucket.invoke(svc, pkg, STANDBY_BUCKET_ACTIVE, 0);
            } catch (Throwable t) {
                logErr("setAppStandbyBucket(" + pkg + ") failed: " + t.getMessage());
            }
        }
    }

    private static boolean isAllDigits(String s) {
        if (s == null || s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    private static List<Integer> findPidsByPackageJava(String pkg) {
        List<Integer> pids = new ArrayList<>();
        if (pkg == null || pkg.isEmpty()) return pids;
        String[] entries = new File("/proc").list();
        if (entries == null) return pids;
        byte[] buf = new byte[256];
        for (String name : entries) {
            if (!isAllDigits(name)) continue;
            File cmdFile = new File("/proc/" + name + "/cmdline");
            try (FileInputStream fis = new FileInputStream(cmdFile)) {
                int n = fis.read(buf);
                if (n <= 0) continue;
                int end = 0;
                while (end < n && buf[end] != 0) end++;
                String cmdline = new String(buf, 0, end, StandardCharsets.UTF_8).trim();
                if (pkg.equals(cmdline)) {
                    pids.add(Integer.parseInt(name));
                }
            } catch (Throwable ignored) {}
        }
        return pids;
    }

    private static boolean writeSysFile(File f, String content) {
        try (FileOutputStream fos = new FileOutputStream(f, false)) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
            fos.flush();
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String readFirstLine(File f) {
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
            String line = br.readLine();
            return line != null ? line.trim() : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static List<String> readAllLines(File f) {
        List<String> lines = new ArrayList<>();
        if (!f.isFile()) return lines;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                String t = line.trim();
                if (!t.isEmpty()) lines.add(t);
            }
        } catch (Throwable ignored) {}
        return lines;
    }

    private static boolean containsLine(File f, String target) {
        if (!f.isFile()) return false;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (target.equals(line.trim())) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static void drainAeGameCgroupJava() {
        File aeDir = new File("/dev/cpuctl/ae_game");
        File aeProcs = new File(aeDir, "cgroup.procs");
        File fgProcs = new File("/dev/cpuctl/foreground/cgroup.procs");
        if (aeProcs.isFile() && fgProcs.exists()) {
            for (String p : readAllLines(aeProcs)) {
                writeSysFile(fgProcs, p + "\n");
            }
        }
        if (aeDir.isDirectory()) {
            aeDir.delete();
        }
    }

    private static int unfreezePackagesJava(List<String> pkgs) {
        int thawed = 0;
        for (String pkg : pkgs) {
            if (pkg == null || pkg.isEmpty()) continue;
            for (int pid : findPidsByPackageJava(pkg)) {
                String pidStr = Integer.toString(pid);
                String cg = null;
                for (String line : readAllLines(new File("/proc/" + pid + "/cgroup"))) {
                    if (line.startsWith("0::")) {
                        cg = line.substring(3).trim();
                        break;
                    }
                }
                int uid = -1;
                String state = null;
                for (String line : readAllLines(new File("/proc/" + pid + "/status"))) {
                    if (line.startsWith("Uid:")) {
                        String[] parts = line.substring(4).trim().split("\\s+");
                        if (parts.length > 0 && isAllDigits(parts[0])) {
                            uid = Integer.parseInt(parts[0]);
                        }
                    } else if (line.startsWith("State:")) {
                        state = line.substring(6).trim();
                    }
                    if (uid >= 0 && state != null) break;
                }

                if (cg != null && cg.startsWith("/frozen")) {
                    File uidProcs = uid >= 0 ? new File("/sys/fs/cgroup/uid_" + uid + "/cgroup.procs") : null;
                    File unfrozenProcs = new File("/sys/fs/cgroup/unfrozen/cgroup.procs");
                    File rootProcs = new File("/sys/fs/cgroup/cgroup.procs");
                    if (uidProcs != null && uidProcs.canWrite() && writeSysFile(uidProcs, pidStr + "\n")) {
                        thawed++;
                    } else if (unfrozenProcs.canWrite() && writeSysFile(unfrozenProcs, pidStr + "\n")) {
                        thawed++;
                    } else if (rootProcs.canWrite() && writeSysFile(rootProcs, pidStr + "\n")) {
                        thawed++;
                    }
                } else {
                    if (cg != null && !cg.isEmpty()) {
                        if (thawFreezeFile(new File("/sys/fs/cgroup" + cg + "/cgroup.freeze"))) thawed++;
                        int slash = cg.lastIndexOf('/');
                        if (slash > 0) {
                            String parent = cg.substring(0, slash);
                            if (parent.contains("/uid_")) {
                                if (thawFreezeFile(new File("/sys/fs/cgroup" + parent + "/cgroup.freeze"))) thawed++;
                            }
                        }
                    }
                    if (uid >= 0) {
                        thawed += unfreezeUidJava(uid);
                    }
                }

                String[] freezerRoots = new String[]{"/sys/fs/cgroup/freezer", "/dev/freezer"};
                for (String froot : freezerRoots) {
                    File frozenProcs = new File(froot + "/frozen/cgroup.procs");
                    if (containsLine(frozenProcs, pidStr)) {
                        File ufProcs = new File(froot + "/unfrozen/cgroup.procs");
                        File rtProcs = new File(froot + "/cgroup.procs");
                        if (ufProcs.canWrite() && writeSysFile(ufProcs, pidStr + "\n")) {
                            thawed++;
                        } else if (rtProcs.canWrite() && writeSysFile(rtProcs, pidStr + "\n")) {
                            thawed++;
                        }
                    }
                }

                if (state != null && state.startsWith("T")) {
                    try {
                        Os.kill(pid, OsConstants.SIGCONT);
                        thawed++;
                    } catch (Throwable ignored) {}
                }
            }
        }
        return thawed;
    }

    private boolean whitelistSinglePackage(String pkg) {
        if (pkg == null || pkg.isEmpty()) return true;
        boolean idleOk = addDeviceIdleWhitelistNative(pkg);
        int uid = resolvePackageUidNative(pkg);
        boolean opsOk = false;
        if (uid >= 0) {
            boolean o1 = setAppOpModeNative(OP_RUN_IN_BACKGROUND, uid, pkg, AppOpsManager.MODE_ALLOWED);
            boolean o2 = setAppOpModeNative(OP_RUN_ANY_IN_BACKGROUND, uid, pkg, AppOpsManager.MODE_ALLOWED);
            boolean o3 = setAppOpModeNative(OP_WAKE_LOCK, uid, pkg, AppOpsManager.MODE_ALLOWED);
            // Best-effort MIUI background/auto-start ops
            try { setAppOpModeNative(10008, uid, pkg, AppOpsManager.MODE_ALLOWED); } catch (Throwable ignored) {}
            try { setAppOpModeNative(10021, uid, pkg, AppOpsManager.MODE_ALLOWED); } catch (Throwable ignored) {}
            opsOk = o1 && o2 && o3;
        }
        setAppActiveNative(pkg);
        if (idleOk && opsOk) {
            whitelistedPackages.add(pkg);
            return true;
        }
        try {
            String q = shQuote(pkg);
            String fallbackCmd = "dumpsys deviceidle whitelist +" + q + " >/dev/null 2>&1; " +
                    "cmd appops set " + q + " RUN_IN_BACKGROUND allow >/dev/null 2>&1; " +
                    "cmd appops set " + q + " RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1; " +
                    "cmd appops set " + q + " WAKE_LOCK allow >/dev/null 2>&1; " +
                    "cmd appops set " + q + " 10008 allow >/dev/null 2>&1; " +
                    "cmd appops set " + q + " 10021 allow >/dev/null 2>&1; " +
                    "am set-inactive " + q + " false >/dev/null 2>&1; " +
                    "am set-standby-bucket " + q + " active >/dev/null 2>&1; echo OK";
            runSh(fallbackCmd, 10);
            whitelistedPackages.add(pkg);
        } catch (Throwable t) {
            logErr("Fallback whitelist failed for " + pkg + ": " + t.getMessage());
        }
        return false;
    }

    private boolean removeDeviceIdleWhitelist(String pkg) {
        if (pkg == null || pkg.isEmpty()) return true;
        boolean nativeOk = removeDeviceIdleWhitelistNative(pkg);
        if (!nativeOk) {
            try {
                runSh("dumpsys deviceidle whitelist -" + shQuote(pkg) + " >/dev/null 2>&1", 5);
            } catch (Throwable t) {
                logErr("Fallback unwhitelist failed for " + pkg + ": " + t.getMessage());
            }
        }
        whitelistedPackages.remove(pkg);
        return nativeOk;
    }

    private void restoreAllWhitelistedQuietly() {
        String[] pkgs;
        synchronized (whitelistedPackages) {
            pkgs = whitelistedPackages.toArray(new String[0]);
            whitelistedPackages.clear();
        }
        for (String pkg : pkgs) {
            try {
                boolean nativeOk = removeDeviceIdleWhitelist(pkg);
                logErr("Removed deviceidle whitelist for " + pkg + " (native=" + (nativeOk ? 1 : 0) + ")");
            } catch (Throwable t) {
                logErr("Failed removing deviceidle whitelist for " + pkg + ": " + t);
            }
        }
    }

    // ---- Privileged shell helpers (fallback & low-frequency ops) ----

    private static String shQuote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    private static String runShStatic(String cmd, int timeoutSec) throws Exception {
        java.lang.Process proc = new ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start();
        StringBuilder out = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (out.length() > 0) out.append('\n');
                out.append(line);
            }
        }
        boolean finished = proc.waitFor(timeoutSec, TimeUnit.SECONDS);
        if (!finished) {
            proc.destroyForcibly();
            return "ERR:TIMEOUT";
        }
        int code = proc.exitValue();
        return code == 0 ? out.toString() : ("ERR:" + code + ":" + out.toString());
    }

    private String runSh(String cmd, int timeoutSec) throws Exception {
        return runShStatic(cmd, timeoutSec);
    }

    private static boolean initAudioServiceLocked() {
        if (!sAudioChecked) {
            sAudioChecked = true;
            try {
                IBinder b = getServiceBinder("audio");
                if (b != null) {
                    Class<?> stub = Class.forName("android.media.IAudioService$Stub");
                    sAudioService = stub.getMethod("asInterface", IBinder.class).invoke(null, b);
                    if (sAudioService != null) {
                        try {
                            sAudioGetPlayerVol = sAudioService.getClass().getMethod("getPlayerVolume", String.class);
                        } catch (NoSuchMethodException ignored) {}
                        try {
                            sAudioSetPlayerVol = sAudioService.getClass().getMethod(
                                    "setPlayerVolume", AudioPlaybackConfiguration.class, float.class
                            );
                        } catch (NoSuchMethodException ignored) {}
                        try {
                            sAudioGetActivePlaybacks = sAudioService.getClass().getMethod("getActivePlaybackConfigurations");
                        } catch (NoSuchMethodException ignored) {}
                    }
                }
            } catch (Throwable t) {
                logErr("IAudioService init failed: " + t.getMessage());
            }
        }
        return sAudioService != null;
    }

    private static float getAppVolumeNative(String pkg) {
        if (pkg == null || pkg.isEmpty()) return -1f;
        Object svc;
        Method mGet;
        synchronized (sBinderLock) {
            if (!initAudioServiceLocked()) return -1f;
            svc = sAudioService;
            mGet = sAudioGetPlayerVol;
        }
        if (mGet == null) return -1f;
        try {
            Object v = mGet.invoke(svc, pkg);
            if (v instanceof Float) return (Float) v;
        } catch (Throwable t) {
            logErr("getPlayerVolume(" + pkg + ") failed: " + t.getMessage());
        }
        return -1f;
    }

    private static AudioPlaybackConfiguration buildApcForUid(int uid) {
        Object svc;
        Method mActive;
        synchronized (sBinderLock) {
            if (!initAudioServiceLocked()) return null;
            svc = sAudioService;
            mActive = sAudioGetActivePlaybacks;
        }
        if (mActive != null) {
            try {
                Object listObj = mActive.invoke(svc);
                if (listObj instanceof List<?>) {
                    Method mGetUid = AudioPlaybackConfiguration.class.getMethod("getClientUid");
                    for (Object item : (List<?>) listObj) {
                        if (!(item instanceof AudioPlaybackConfiguration)) continue;
                        Object cUid = mGetUid.invoke(item);
                        if (cUid instanceof Integer && ((Integer) cUid) == uid) {
                            return (AudioPlaybackConfiguration) item;
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }

        AudioAttributes attr = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_UNKNOWN)
                .build();
        try {
            Class<?> picCls = Class.forName("android.media.PlayerBase$PlayerIdCard");
            Object pic = null;
            for (Constructor<?> ctor : picCls.getDeclaredConstructors()) {
                Class<?>[] pt = ctor.getParameterTypes();
                if (pt.length == 3 && pt[0] == int.class && pt[1] == AudioAttributes.class) {
                    ctor.setAccessible(true);
                    pic = ctor.newInstance(0, attr, null);
                    break;
                } else if (pt.length == 4 && pt[0] == int.class && pt[1] == AudioAttributes.class && pt[3] == int.class) {
                    ctor.setAccessible(true);
                    pic = ctor.newInstance(0, attr, null, 0);
                    break;
                }
            }
            if (pic != null) {
                Constructor<AudioPlaybackConfiguration> apcCtor = AudioPlaybackConfiguration.class
                        .getDeclaredConstructor(picCls, int.class, int.class, int.class);
                apcCtor.setAccessible(true);
                return apcCtor.newInstance(pic, -1, uid, 0);
            }
        } catch (Throwable t) {
            logErr("buildApcForUid(PlayerIdCard) failed: " + t.getMessage());
        }

        try {
            Constructor<AudioPlaybackConfiguration> privCtor = AudioPlaybackConfiguration.class
                    .getDeclaredConstructor(int.class);
            privCtor.setAccessible(true);
            AudioPlaybackConfiguration apc = privCtor.newInstance(-1);
            java.lang.reflect.Field fUid = AudioPlaybackConfiguration.class.getDeclaredField("mClientUid");
            fUid.setAccessible(true);
            fUid.setInt(apc, uid);
            java.lang.reflect.Field fAttr = AudioPlaybackConfiguration.class.getDeclaredField("mPlayerAttr");
            fAttr.setAccessible(true);
            fAttr.set(apc, attr);
            return apc;
        } catch (Throwable t) {
            logErr("buildApcForUid(fallback) failed: " + t.getMessage());
            return null;
        }
    }

    private static boolean setAppVolumeNative(String pkg, int uid, float targetVol) {
        if (pkg == null || pkg.isEmpty() || uid < 0) return false;
        Object svc;
        Method mSet;
        synchronized (sBinderLock) {
            if (!initAudioServiceLocked()) return false;
            svc = sAudioService;
            mSet = sAudioSetPlayerVol;
        }
        if (mSet == null) return false;
        try {
            AudioPlaybackConfiguration apc = buildApcForUid(uid);
            if (apc == null) return false;
            mSet.invoke(svc, apc, targetVol);
            float actual = getAppVolumeNative(pkg);
            return actual >= 0f && Math.abs(actual - targetVol) <= 0.05f;
        } catch (Throwable t) {
            logErr("setPlayerVolume(" + pkg + "," + targetVol + ") failed: " + t.getMessage());
            return false;
        }
    }

    public static String restorePackageAudioStatic(String pkg) throws Exception {
        if (pkg == null || pkg.isEmpty()) return "ERR:EMPTY_PKG";
        int uid = resolvePackageUidNative(pkg);
        boolean volOk = (uid >= 0) && setAppVolumeNative(pkg, uid, 1.0f);
        boolean opOk = false;
        if (uid >= 0) {
            boolean ok1 = setAppOpModeNative(OP_PLAY_AUDIO, uid, pkg, AppOpsManager.MODE_ALLOWED);
            boolean ok2 = setAppOpModeNative(OP_TAKE_AUDIO_FOCUS, uid, pkg, AppOpsManager.MODE_ALLOWED);
            opOk = ok1 && ok2;
        }
        if (!opOk) {
            String res = runShStatic(
                    "cmd appops set " + shQuote(pkg) + " PLAY_AUDIO allow" +
                            " && cmd appops set " + shQuote(pkg) + " TAKE_AUDIO_FOCUS allow",
                    10
            );
            if (res.startsWith("ERR:")) {
                return res;
            }
        }
        logErr("Audio restored(" + pkg + ") -> appVol=1.0(ok=" + volOk + ") op=allow");
        return volOk ? "appvol:1.0+allow" : "allow";
    }

    private String setAudioMuted(String pkg, boolean muted) throws Exception {
        int uid = resolvePackageUidNative(pkg);
        if (muted) {
            float curVol = getAppVolumeNative(pkg);
            if (curVol > 0.05f && !savedAppVolumes.containsKey(pkg)) {
                savedAppVolumes.put(pkg, curVol);
            }
            if (uid >= 0 && setAppVolumeNative(pkg, uid, 0.0f)) {
                // Heal any stuck PLAY_AUDIO ignore/default state so user volume panel always works.
                boolean ok1 = setAppOpModeNative(OP_PLAY_AUDIO, uid, pkg, AppOpsManager.MODE_ALLOWED);
                boolean ok2 = setAppOpModeNative(OP_TAKE_AUDIO_FOCUS, uid, pkg, AppOpsManager.MODE_ALLOWED);
                if (!ok1 || !ok2) {
                    runSh("cmd appops set " + shQuote(pkg) + " PLAY_AUDIO allow" +
                            " && cmd appops set " + shQuote(pkg) + " TAKE_AUDIO_FOCUS allow", 6);
                }
                mutedPackages.add(pkg);
                logErr("Audio appVolume(" + pkg + ") -> 0.0 (prev=" + (curVol >= 0f ? curVol : 1.0f) + ", native)");
                return "appvol:0";
            }
            boolean ok = false;
            if (uid >= 0) {
                boolean ok1 = setAppOpModeNative(OP_PLAY_AUDIO, uid, pkg, AppOpsManager.MODE_IGNORED);
                boolean ok2 = setAppOpModeNative(OP_TAKE_AUDIO_FOCUS, uid, pkg, AppOpsManager.MODE_IGNORED);
                if (ok1 && ok2) {
                    logErr("Audio appops(" + pkg + ") -> ignore (native fallback)");
                    ok = true;
                }
            }
            if (!ok) {
                String res = runSh(
                        "cmd appops set " + shQuote(pkg) + " PLAY_AUDIO ignore" +
                                " && cmd appops set " + shQuote(pkg) + " TAKE_AUDIO_FOCUS ignore",
                        10
                );
                if (res.startsWith("ERR:")) {
                    return res;
                }
            }
            mutedPackages.add(pkg);
            return "ignore";
        } else {
            Float saved = savedAppVolumes.remove(pkg);
            float restoreVol = (saved != null && saved > 0.05f) ? saved : 1.0f;
            boolean volOk = (uid >= 0) && setAppVolumeNative(pkg, uid, restoreVol);
            boolean opOk = false;
            if (uid >= 0) {
                boolean ok1 = setAppOpModeNative(OP_PLAY_AUDIO, uid, pkg, AppOpsManager.MODE_ALLOWED);
                boolean ok2 = setAppOpModeNative(OP_TAKE_AUDIO_FOCUS, uid, pkg, AppOpsManager.MODE_ALLOWED);
                opOk = ok1 && ok2;
            }
            if (!opOk) {
                String res = runSh(
                        "cmd appops set " + shQuote(pkg) + " PLAY_AUDIO allow" +
                                " && cmd appops set " + shQuote(pkg) + " TAKE_AUDIO_FOCUS allow",
                        10
                );
                if (res.startsWith("ERR:")) {
                    return res;
                }
            }
            mutedPackages.remove(pkg);
            logErr("Audio restored(" + pkg + ") -> appVol=" + restoreVol + "(ok=" + volOk + ") op=allow");
            return volOk ? ("appvol:" + restoreVol) : "allow";
        }
    }

    private void restoreAllMutedQuietly() {
        String[] pkgs;
        synchronized (mutedPackages) {
            pkgs = mutedPackages.toArray(new String[0]);
            mutedPackages.clear();
        }
        for (String pkg : pkgs) {
            try {
                String res = setAudioMuted(pkg, false);
                logErr("Restored audio for " + pkg + " -> " + res);
            } catch (Throwable t) {
                logErr("Failed restoring audio for " + pkg + ": " + t);
            }
        }
    }

    private static long[] readCpuMaxFreqs() {
        long[] freqs = new long[16];
        for (int i = 0; i < freqs.length; i++) {
            File f = new File("/sys/devices/system/cpu/cpu" + i + "/cpufreq/cpuinfo_max_freq");
            if (!f.isFile()) {
                freqs[i] = -1L;
                continue;
            }
            try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
                String line = br.readLine();
                if (line != null) {
                    freqs[i] = Long.parseLong(line.trim());
                }
            } catch (Throwable ignored) {
                freqs[i] = -1L;
            }
        }
        return freqs;
    }

    private static long computeAllCpuMaskLong() {
        long[] freqs = readCpuMaxFreqs();
        long allMask = 0L;
        for (int i = 0; i < freqs.length; i++) {
            File cpuDir = new File("/sys/devices/system/cpu/cpu" + i);
            if (freqs[i] > 0L || cpuDir.isDirectory()) {
                allMask |= (1L << i);
            }
        }
        if (allMask == 0L) allMask = 0xFFL;
        return allMask;
    }

    private static String computeAllCpuMaskHex() {
        return Long.toHexString(computeAllCpuMaskLong());
    }

    private static long computePowerSaveCpuMaskLong() {
        long[] freqs = readCpuMaxFreqs();
        int cpuCount = 0;
        long allMask = 0L;
        long minFreq = Long.MAX_VALUE;
        long maxFreq = 0L;
        for (int i = 0; i < freqs.length; i++) {
            if (freqs[i] > 0L) {
                cpuCount++;
                allMask |= (1L << i);
                if (freqs[i] < minFreq) minFreq = freqs[i];
                if (freqs[i] > maxFreq) maxFreq = freqs[i];
            }
        }
        if (cpuCount <= 2 || minFreq == Long.MAX_VALUE || minFreq == maxFreq) {
            return allMask == 0L ? 0xFFL : allMask;
        }
        long littleCap = (long) (minFreq * 1.05);
        long mask = 0L;
        long secondFreq = Long.MAX_VALUE;
        for (int i = 0; i < freqs.length; i++) {
            if (freqs[i] <= 0L) continue;
            if (freqs[i] <= littleCap) {
                mask |= (1L << i);
            } else if (freqs[i] < secondFreq) {
                secondFreq = freqs[i];
            }
        }
        // On 6+ core big.LITTLE SoCs, include 1 mid core alongside LITTLE cores so A510 does not redline at max voltage.
        if (cpuCount >= 6 && secondFreq < Long.MAX_VALUE) {
            long secondCap = (long) (secondFreq * 1.05);
            for (int i = 0; i < freqs.length; i++) {
                if (freqs[i] > littleCap && freqs[i] <= secondCap) {
                    long candidate = mask | (1L << i);
                    if (candidate != allMask && Long.bitCount(candidate) <= cpuCount / 2) {
                        mask = candidate;
                    }
                    break;
                }
            }
        } else if (Long.bitCount(mask) < 2 && secondFreq < Long.MAX_VALUE) {
            long secondCap = (long) (secondFreq * 1.05);
            long combined = 0L;
            for (int i = 0; i < freqs.length; i++) {
                if (freqs[i] > 0L && freqs[i] <= secondCap) {
                    combined |= (1L << i);
                }
            }
            if (combined != 0L && combined != allMask) {
                mask = combined;
            }
        }
        if (mask == 0L || mask == allMask) {
            long nonPrime = 0L;
            for (int i = 0; i < freqs.length; i++) {
                if (freqs[i] > 0L && freqs[i] < maxFreq) {
                    nonPrime |= (1L << i);
                }
            }
            if (nonPrime != 0L) mask = nonPrime;
            else mask = allMask;
        }
        return mask;
    }

    private static String computePowerSaveCpuMaskHex() {
        return Long.toHexString(computePowerSaveCpuMaskLong());
    }

    private String setCpuThrottled(String pkg, boolean enable) throws Exception {
        if (myUid != 0) return "OK skipped=non_root";
        long maskLong = enable ? computePowerSaveCpuMaskLong() : computeAllCpuMaskLong();
        String mask = Long.toHexString(maskLong);
        int nice = enable ? 10 : 0;
        int ioPrio = enable ? 7 : 4;

        if (NativeSys.ensureLoaded()) {
            int cnt = 0;
            String ucl = "na";
            if (enable && new File("/dev/cpuctl").isDirectory()) {
                File cgDir = new File("/dev/cpuctl/ae_game");
                cgDir.mkdirs();
                writeSysFile(new File(cgDir, "cpu.uclamp.min"), "0\n");
                writeSysFile(new File(cgDir, "cpu.uclamp.max"), "20\n");
                writeSysFile(new File(cgDir, "cpu.uclamp.latency_sensitive"), "0\n");
                writeSysFile(new File(cgDir, "cpu.shares"), "256\n");
                String readUcl = readFirstLine(new File(cgDir, "cpu.uclamp.max"));
                if (readUcl != null && !readUcl.isEmpty()) ucl = readUcl;
            }
            List<Integer> pids = findPidsByPackageJava(pkg);
            File targetProcs = new File(enable
                    ? "/dev/cpuctl/ae_game/cgroup.procs"
                    : "/dev/cpuctl/foreground/cgroup.procs");
            for (int pid : pids) {
                writeSysFile(targetProcs, pid + "\n");
                String[] taskNames = new File("/proc/" + pid + "/task").list();
                if (taskNames != null) {
                    for (String tidName : taskNames) {
                        if (!isAllDigits(tidName)) continue;
                        int tid = Integer.parseInt(tidName);
                        if (NativeSys.nativeSetAffinity(tid, maskLong) == 0) {
                            cnt++;
                        }
                        int curNice = NativeSys.nativeGetPriority(tid);
                        if (curNice != NativeSys.PRIO_ERR && curNice != nice) {
                            NativeSys.nativeSetPriority(tid, nice);
                        }
                    }
                }
                NativeSys.nativeSetIoPriority(NativeSys.IOPRIO_WHO_PROCESS, pid, NativeSys.IOPRIO_CLASS_BE, ioPrio);
            }
            if (enable) {
                throttledPackages.add(pkg);
                return "OK applied=" + cnt + " mask=0x" + mask + " uclamp=" + ucl + " nice=" + nice + " native=1";
            } else {
                throttledPackages.remove(pkg);
                if (throttledPackages.isEmpty()) {
                    drainAeGameCgroupJava();
                }
                return "OK applied=" + cnt + " mask=0x" + mask + " nice=" + nice + " native=1";
            }
        }

        int fastDelta = enable ? 10 : -10;
        String threadLoop =
                "  ts_ok=0; taskset -a -p \"$mask\" \"$pid\" >/dev/null 2>&1 && ts_ok=1; " +
                "  bulk=\"\"; " +
                "  for t in /proc/$pid/task/*; do " +
                "    [ -r \"$t/stat\" ] || continue; " +
                "    tid=${t##*/}; " +
                "    cnt=$((cnt+1)); " +
                "    [ \"$ts_ok\" -eq 0 ] && taskset -p \"$mask\" \"$tid\" >/dev/null 2>&1; " +
                "    IFS= read -r st < \"$t/stat\" 2>/dev/null || continue; " +
                "    rest=${st##*') '}; " +
                "    set -- $rest; " +
                "    cur=${17}; " +
                "    case \"$cur\" in ''|-|*[!0-9-]*) continue ;; esac; " +
                "    d=$((target - cur)); " +
                "    if [ \"$d\" -eq \"$fastDelta\" ]; then " +
                "      bulk=\"$bulk $tid\"; " +
                "    elif [ \"$d\" -ne 0 ]; then " +
                "      renice -n \"$d\" -p \"$tid\" >/dev/null 2>&1; " +
                "    fi; " +
                "  done; " +
                "  [ -n \"$bulk\" ] && renice -n \"$fastDelta\" -p $bulk >/dev/null 2>&1; ";
        String cmd;
        if (enable) {
            cmd = "pkg=" + shQuote(pkg) + "; mask=" + shQuote(mask) + "; target=" + nice + "; fastDelta=" + fastDelta + "; cnt=0; ucl=na; " +
                    "if [ -d /dev/cpuctl ]; then " +
                    "  mkdir -p /dev/cpuctl/ae_game 2>/dev/null; " +
                    "  echo 0 > /dev/cpuctl/ae_game/cpu.uclamp.min 2>/dev/null; " +
                    "  echo 20 > /dev/cpuctl/ae_game/cpu.uclamp.max 2>/dev/null; " +
                    "  echo 0 > /dev/cpuctl/ae_game/cpu.uclamp.latency_sensitive 2>/dev/null; " +
                    "  echo 256 > /dev/cpuctl/ae_game/cpu.shares 2>/dev/null; " +
                    "  [ -r /dev/cpuctl/ae_game/cpu.uclamp.max ] && ucl=$(cat /dev/cpuctl/ae_game/cpu.uclamp.max 2>/dev/null); " +
                    "fi; " +
                    "for pid in $(pidof \"$pkg\" 2>/dev/null); do " +
                    "  [ -w /dev/cpuctl/ae_game/cgroup.procs ] && echo \"$pid\" > /dev/cpuctl/ae_game/cgroup.procs 2>/dev/null; " +
                    threadLoop +
                    "  ionice -c 2 -n " + ioPrio + " -p \"$pid\" >/dev/null 2>&1; " +
                    "done; " +
                    "echo \"OK applied=$cnt mask=0x$mask uclamp=$ucl nice=" + nice + "\"";
        } else {
            cmd = "pkg=" + shQuote(pkg) + "; mask=" + shQuote(mask) + "; target=" + nice + "; fastDelta=" + fastDelta + "; cnt=0; " +
                    "for pid in $(pidof \"$pkg\" 2>/dev/null); do " +
                    "  [ -w /dev/cpuctl/foreground/cgroup.procs ] && echo \"$pid\" > /dev/cpuctl/foreground/cgroup.procs 2>/dev/null; " +
                    threadLoop +
                    "  ionice -c 2 -n " + ioPrio + " -p \"$pid\" >/dev/null 2>&1; " +
                    "done; " +
                    "echo \"OK applied=$cnt mask=0x$mask nice=" + nice + "\"";
        }
        String res = runSh(cmd, 8);
        if (!res.startsWith("ERR:")) {
            if (enable) {
                throttledPackages.add(pkg);
            } else {
                throttledPackages.remove(pkg);
                if (throttledPackages.isEmpty()) {
                    try {
                        runSh("if [ -r /dev/cpuctl/ae_game/cgroup.procs ] && [ -w /dev/cpuctl/foreground/cgroup.procs ]; then " +
                                "for p in $(cat /dev/cpuctl/ae_game/cgroup.procs 2>/dev/null); do " +
                                "echo \"$p\" > /dev/cpuctl/foreground/cgroup.procs 2>/dev/null; done; fi; " +
                                "rmdir /dev/cpuctl/ae_game 2>/dev/null || true", 3);
                    } catch (Throwable ignored) {}
                }
            }
        }
        return res;
    }

    private void restoreAllThrottledQuietly() {
        String[] pkgs;
        synchronized (throttledPackages) {
            pkgs = throttledPackages.toArray(new String[0]);
            throttledPackages.clear();
        }
        for (String pkg : pkgs) {
            try {
                String res = setCpuThrottled(pkg, false);
                logErr("Restored CPU affinity/nice for " + pkg + " -> " + res);
            } catch (Throwable t) {
                logErr("Failed restoring CPU affinity/nice for " + pkg + ": " + t);
            }
        }
    }

    // ---- Protocol helpers ----

    private static void writeTextResp(DataOutputStream dos, int status, String text) throws Exception {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        dos.writeInt(status);
        dos.writeInt(bytes.length);
        dos.write(bytes);
        dos.flush();
    }

    private boolean handleCommand(String rawCmd, DataOutputStream dos) throws Exception {
        String trimmed = rawCmd.trim();
        if (trimmed.isEmpty()) {
            writeTextResp(dos, STATUS_ERR, "EMPTY_CMD");
            return true;
        }
        String[] p = trimmed.split("\\s+");
        String op = p[0].toUpperCase();

        switch (op) {
            case "PING":
                writeTextResp(dos, STATUS_OK, "PONG");
                return true;

            case "INFO":
                writeTextResp(dos, STATUS_OK, getStatusJson());
                return true;

            case "FRAME":
                handleFrame(dos);
                return true;

            case "PREVIEW": {
                int maxW = p.length >= 2 ? Integer.parseInt(p[1]) : 960;
                long lastSeq = p.length >= 3 ? Long.parseLong(p[2]) : -1L;
                handlePreview(dos, maxW, lastSeq);
                return true;
            }

            case "TOUCH": {
                if (p.length < 4) {
                    writeTextResp(dos, STATUS_ERR, "BAD_TOUCH_ARGS");
                    return true;
                }
                int maskedAction = Integer.parseInt(p[1]);
                int actionIndex = Integer.parseInt(p[2]);
                int count = Integer.parseInt(p[3]);
                if (count <= 0 || count > 10 || p.length < 4 + count * 3) {
                    writeTextResp(dos, STATUS_ERR, "BAD_TOUCH_COUNT");
                    return true;
                }
                int[] ids = new int[count];
                float[] xs = new float[count];
                float[] ys = new float[count];
                for (int i = 0; i < count; i++) {
                    ids[i] = Integer.parseInt(p[4 + i * 3]);
                    xs[i] = Float.parseFloat(p[5 + i * 3]);
                    ys[i] = Float.parseFloat(p[6 + i * 3]);
                }
                injectMotionDirect(maskedAction, actionIndex, ids, xs, ys);
                writeTextResp(dos, STATUS_OK, "OK");
                return true;
            }

            case "SET_TOUCH_MODE": {
                if (p.length < 2) {
                    writeTextResp(dos, STATUS_ERR, "USAGE: SET_TOUCH_MODE uinput|inject");
                    return true;
                }
                String m = p[1].toLowerCase(java.util.Locale.US);
                if ("inject".equals(m)) {
                    preferUinput = false;
                } else {
                    preferUinput = true;
                }
                writeTextResp(dos, STATUS_OK, "touchMode=" + (useUinput() ? "uinput" : "inject")
                        + " uinputReady=" + uinputReady);
                return true;
            }

            case "KEY": {
                if (p.length < 2) {
                    writeTextResp(dos, STATUS_ERR, "USAGE: KEY keyCode");
                    return true;
                }
                injectKey(Integer.parseInt(p[1]));
                writeTextResp(dos, STATUS_OK, "OK");
                return true;
            }

            case "TAP": {
                if (p.length < 3) {
                    writeTextResp(dos, STATUS_ERR, "USAGE: TAP x y [durMs]");
                    return true;
                }
                float x = Float.parseFloat(p[1]);
                float y = Float.parseFloat(p[2]);
                int dur = p.length >= 4 ? Math.round(Float.parseFloat(p[3])) : 65;
                injectTap(x, y, dur);
                writeTextResp(dos, STATUS_OK, "OK");
                return true;
            }

            case "SWIPE": {
                if (p.length < 5) {
                    writeTextResp(dos, STATUS_ERR, "USAGE: SWIPE x1 y1 x2 y2 [durMs]");
                    return true;
                }
                float[] xs = new float[]{Float.parseFloat(p[1]), Float.parseFloat(p[3])};
                float[] ys = new float[]{Float.parseFloat(p[2]), Float.parseFloat(p[4])};
                int dur = p.length >= 6 ? Math.round(Float.parseFloat(p[5])) : 300;
                injectPath(dur, xs, ys);
                writeTextResp(dos, STATUS_OK, "OK");
                return true;
            }

            case "PATH": {
                if (p.length < 5) {
                    writeTextResp(dos, STATUS_ERR, "USAGE: PATH durMs count x0 y0 ...");
                    return true;
                }
                int dur = Math.round(Float.parseFloat(p[1]));
                int count = Integer.parseInt(p[2]);
                if (count <= 0 || count > 64 || p.length < 3 + count * 2) {
                    writeTextResp(dos, STATUS_ERR, "BAD_PATH");
                    return true;
                }
                float[] xs = new float[count];
                float[] ys = new float[count];
                for (int i = 0; i < count; i++) {
                    xs[i] = Float.parseFloat(p[3 + i * 2]);
                    ys[i] = Float.parseFloat(p[4 + i * 2]);
                }
                injectPath(dur, xs, ys);
                writeTextResp(dos, STATUS_OK, "OK");
                return true;
            }

            case "LAUNCH": {
                if (p.length < 2) {
                    writeTextResp(dos, STATUS_ERR, "USAGE: LAUNCH component");
                    return true;
                }
                String comp = p[1];
                String res = runSh("am start --display " + displayId + " -n " + shQuote(comp), 10);
                writeTextResp(dos, res.startsWith("ERR:") ? STATUS_ERR : STATUS_OK, res);
                return true;
            }

            case "FORCE_STOP": {
                if (p.length < 2) {
                    writeTextResp(dos, STATUS_ERR, "USAGE: FORCE_STOP pkg");
                    return true;
                }
                if (forceStopPackageNative(p[1])) {
                    writeTextResp(dos, STATUS_OK, "OK native=1");
                } else {
                    String res = runSh("am force-stop " + shQuote(p[1]), 10);
                    writeTextResp(dos, res.startsWith("ERR:") ? STATUS_ERR : STATUS_OK, res);
                }
                return true;
            }

            case "ALIVE": {
                if (p.length < 2) {
                    writeTextResp(dos, STATUS_ERR, "USAGE: ALIVE pkg");
                    return true;
                }
                List<Integer> pids = findPidsByPackageJava(p[1]);
                if (pids.isEmpty()) {
                    writeTextResp(dos, STATUS_OK, "0");
                } else {
                    StringBuilder sb = new StringBuilder("1");
                    for (int pid : pids) {
                        sb.append(' ').append(pid);
                    }
                    writeTextResp(dos, STATUS_OK, sb.toString());
                }
                return true;
            }

            case "DISPLAY_HAS_PKG": {
                if (p.length < 2) {
                    writeTextResp(dos, STATUS_ERR, "USAGE: DISPLAY_HAS_PKG pkg");
                    return true;
                }
                int n = hasActivityOnDisplayNative(p[1], displayId);
                if (n >= 0) {
                    writeTextResp(dos, STATUS_OK, n + " native=1");
                } else {
                    String res = runSh(
                            "dumpsys activity activities | awk '/Display #" + displayId + " /,/^ *Display #/' | grep -q " +
                                    shQuote(p[1]) + " && echo '1 native=0' || echo '0 native=0'",
                            6
                    ).trim();
                    writeTextResp(dos, STATUS_OK, res.startsWith("1") ? res : "0 native=0");
                }
                return true;
            }

            case "MUTE": {
                if (p.length < 3) {
                    writeTextResp(dos, STATUS_ERR, "USAGE: MUTE pkg 0|1");
                    return true;
                }
                boolean mute = "1".equals(p[2]) || "true".equalsIgnoreCase(p[2]);
                String res = setAudioMuted(p[1], mute);
                writeTextResp(dos, res.startsWith("ERR:") ? STATUS_ERR : STATUS_OK, res);
                return true;
            }

            case "WHITELIST": {
                if (p.length < 2) {
                    writeTextResp(dos, STATUS_ERR, "USAGE: WHITELIST pkg1 [pkg2 ...]");
                    return true;
                }
                boolean allNative = true;
                for (int i = 1; i < p.length; i++) {
                    String pkg = p[i];
                    if (pkg.isEmpty()) continue;
                    if (!whitelistSinglePackage(pkg)) {
                        allNative = false;
                    }
                }
                writeTextResp(dos, STATUS_OK, "OK native=" + (allNative ? 1 : 0));
                return true;
            }

            case "UNWHITELIST": {
                if (p.length < 2) {
                    writeTextResp(dos, STATUS_ERR, "USAGE: UNWHITELIST pkg1 [pkg2 ...]");
                    return true;
                }
                boolean allNative = true;
                int removed = 0;
                for (int i = 1; i < p.length; i++) {
                    String pkg = p[i];
                    if (pkg.isEmpty()) continue;
                    if (!removeDeviceIdleWhitelist(pkg)) {
                        allNative = false;
                    }
                    removed++;
                }
                writeTextResp(dos, STATUS_OK, "OK removed=" + removed + " native=" + (allNative ? 1 : 0));
                return true;
            }

            case "UNFREEZE": {
                if (p.length < 2) {
                    writeTextResp(dos, STATUS_ERR, "USAGE: UNFREEZE pkg1 [pkg2 ...]");
                    return true;
                }
                List<String> pkgs = new ArrayList<>();
                for (int i = 1; i < p.length; i++) {
                    if (!p[i].isEmpty()) pkgs.add(p[i]);
                }
                int thawed = unfreezePackagesJava(pkgs);
                writeTextResp(dos, STATUS_OK, "OK thawed=" + thawed + " native=1");
                return true;
            }

            case "WATCH_FREEZE": {
                int[] uids = new int[Math.max(0, p.length - 1)];
                int count = 0;
                for (int i = 1; i < p.length; i++) {
                    try {
                        int u = Integer.parseInt(p[i]);
                        if (u > 0) uids[count++] = u;
                    } catch (NumberFormatException ignored) {}
                }
                int[] clean = new int[count];
                System.arraycopy(uids, 0, clean, 0, count);
                watchedFreezeUids = clean;
                int thawed = 0;
                for (int u : clean) {
                    thawed += unfreezeUidJava(u);
                }
                startFreezeGuardIfNeeded();
                writeTextResp(dos, STATUS_OK, "OK uids=" + count + " thawed=" + thawed);
                return true;
            }

            case "THROTTLE": {
                if (p.length < 3) {
                    writeTextResp(dos, STATUS_ERR, "USAGE: THROTTLE pkg 0|1");
                    return true;
                }
                boolean enable = "1".equals(p[2]) || "true".equalsIgnoreCase(p[2]);
                String res = setCpuThrottled(p[1], enable);
                writeTextResp(dos, res.startsWith("ERR:") ? STATUS_ERR : STATUS_OK, res);
                return true;
            }

            case "CLEAR_GB": {
                if (p.length < 2) {
                    writeTextResp(dos, STATUS_ERR, "USAGE: CLEAR_GB pkg");
                    return true;
                }
                String pkg = p[1];
                String cmd = "pkg=" + shQuote(pkg) + "; " +
                        "gb=$(settings get secure gb_boosting 2>/dev/null); " +
                        "gbpkg=$(settings get secure gb_boosting_pkg_name 2>/dev/null); " +
                        "if [ \"$gb\" = \"1\" ] && [ \"$gbpkg\" = \"$pkg\" ]; then " +
                        "  focus=$(dumpsys window displays 2>/dev/null | awk '/Display: mDisplayId=0/,/Display: mDisplayId=[^0]/' | grep -m1 'mCurrentFocus='); " +
                        "  case \"$focus\" in " +
                        "    *\"$pkg\"*) echo \"OK cleared=0\" ;; " +
                        "    *) settings put secure gb_boosting 0 && settings delete secure gb_boosting_pkg_name >/dev/null 2>&1 && echo \"OK cleared=1\" ;; " +
                        "  esac; " +
                        "else echo \"OK cleared=0\"; fi";
                String res = runSh(cmd, 5);
                writeTextResp(dos, res.startsWith("ERR:") ? STATUS_ERR : STATUS_OK, res);
                return true;
            }

            case "QUIT": {
                stopping.set(true);
                writeTextResp(dos, STATUS_OK, "OK");
                Thread killer = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try { Thread.sleep(50L); } catch (InterruptedException ignored) {}
                        cleanup();
                        if (exitOnQuit) {
                            System.exit(0);
                        }
                    }
                }, "ae-quit");
                killer.start();
                return false;
            }

            default:
                writeTextResp(dos, STATUS_ERR, "UNKNOWN_CMD: " + op);
                return true;
        }
    }

    private void serveClient(final Socket client) {
        try {
            DataInputStream dis = new DataInputStream(new BufferedInputStream(client.getInputStream(), 16384));
            DataOutputStream dos = new DataOutputStream(new BufferedOutputStream(client.getOutputStream(), 65536));
            boolean authed = authToken.isEmpty();

            while (!stopping.get()) {
                int cmdLen;
                try {
                    cmdLen = dis.readInt();
                } catch (EOFException eof) {
                    break;
                }
                if (cmdLen < 0 || cmdLen > MAX_CMD_BYTES) {
                    writeTextResp(dos, STATUS_ERR, "BAD_CMD_LEN");
                    break;
                }
                byte[] cmdBytes = new byte[cmdLen];
                dis.readFully(cmdBytes);
                String cmdStr = new String(cmdBytes, StandardCharsets.UTF_8);

                if (!authed) {
                    if (cmdStr.startsWith("AUTH ") && cmdStr.substring(5).trim().equals(authToken)) {
                        authed = true;
                        writeTextResp(dos, STATUS_OK, "OK");
                        continue;
                    } else {
                        writeTextResp(dos, STATUS_ERR, "UNAUTHORIZED");
                        break;
                    }
                }

                try {
                    if (!handleCommand(cmdStr, dos)) {
                        break;
                    }
                } catch (Throwable t) {
                    Throwable cause = t.getCause() != null ? t.getCause() : t;
                    try {
                        writeTextResp(dos, STATUS_ERR, cause.getClass().getSimpleName() + ": " + cause.getMessage());
                    } catch (Throwable ignored) {
                        break;
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            try { client.close(); } catch (Throwable ignored) {}
        }
    }

    private static boolean thawFreezeFile(File f) {
        if (!f.isFile()) return false;
        try {
            int b;
            try (FileInputStream fis = new FileInputStream(f)) {
                b = fis.read();
            }
            if (b != '1') return false;
            try (FileOutputStream fos = new FileOutputStream(f, false)) {
                fos.write('0');
                fos.flush();
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static int unfreezeUidJava(int uid) {
        int thawed = 0;
        File[] bases = new File[]{
                new File("/sys/fs/cgroup/apps/uid_" + uid),
                new File("/sys/fs/cgroup/uid_" + uid)
        };
        for (File base : bases) {
            if (!base.isDirectory()) continue;
            if (thawFreezeFile(new File(base, "cgroup.freeze"))) thawed++;
            File[] kids = base.listFiles();
            if (kids != null) {
                for (File child : kids) {
                    if (child.isDirectory() && child.getName().startsWith("pid_")) {
                        if (thawFreezeFile(new File(child, "cgroup.freeze"))) thawed++;
                    }
                }
            }
        }
        return thawed;
    }

    private synchronized void startFreezeGuardIfNeeded() {
        if (freezeGuardThread != null && freezeGuardThread.isAlive()) return;
        freezeGuardThread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
                } catch (Throwable ignored) {}
                while (!stopping.get()) {
                    try {
                        Thread.sleep(800L);
                    } catch (InterruptedException e) {
                        if (stopping.get()) break;
                    }
                    int[] uids = watchedFreezeUids;
                    int thawed = 0;
                    for (int u : uids) {
                        thawed += unfreezeUidJava(u);
                    }
                    if (thawed > 0) {
                        long total = autoThawCount.addAndGet(thawed);
                        logErr("Auto-thawed " + thawed + " frozen cgroup(s) (total=" + total + ")");
                    }
                }
            }
        }, "ae-freeze-guard");
        freezeGuardThread.setDaemon(true);
        freezeGuardThread.start();
    }

    public void cleanup() {
        stopping.set(true);
        running.set(false);
        if (!cleaned.compareAndSet(false, true)) {
            return;
        }
        Thread fgt = freezeGuardThread;
        freezeGuardThread = null;
        if (fgt != null) {
            fgt.interrupt();
        }

        ServerSocket ss = serverSocket;
        serverSocket = null;
        if (ss != null) {
            try { ss.close(); } catch (Throwable ignored) {}
        }

        restoreAllMutedQuietly();
        restoreAllThrottledQuietly();
        restoreAllWhitelistedQuietly();
        cleanupUinputTouch();

        synchronized (pendingLock) {
            if (pendingImage != null) {
                try { pendingImage.close(); } catch (Throwable ignored) {}
                pendingImage = null;
            }
        }
        if (imageReader != null) {
            try { imageReader.setOnImageAvailableListener(null, null); } catch (Throwable ignored) {}
            try { imageReader.close(); } catch (Throwable ignored) {}
            imageReader = null;
        }
        if (readerThread != null) {
            try { readerThread.quitSafely(); } catch (Throwable ignored) {}
            readerThread = null;
        }
        if (virtualDisplay != null) {
            try { virtualDisplay.release(); } catch (Throwable ignored) {}
            virtualDisplay = null;
        }
        displayId = -1;
        port = -1;
    }
}
