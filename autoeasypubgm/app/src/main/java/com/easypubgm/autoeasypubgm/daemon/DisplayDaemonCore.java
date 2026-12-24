package com.easypubgm.autoeasypubgm.daemon;

import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.PixelFormat;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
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
import java.util.Collections;
import java.util.HashSet;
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

    // Audio mute tracking for guaranteed restore on cleanup
    private final Set<String> mutedPackages = Collections.synchronizedSet(new HashSet<String>());
    // CPU affinity/nice tracking for guaranteed restore on cleanup (Root only)
    private final Set<String> throttledPackages = Collections.synchronizedSet(new HashSet<String>());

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
        Context vdCtx = resolvePrivilegedContext();
        setupVirtualDisplay(vdCtx);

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
                    logErr("Created VirtualDisplay id=" + displayId + " uid=" + myUid
                            + " tier=" + flagTier + " flags=0x" + Integer.toHexString(actualFlags)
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

    private void injectMotionDirect(int maskedAction, int actionIndex, int[] ids, float[] xs, float[] ys) throws Exception {
        int count = ids.length;
        if (count <= 0) return;

        synchronized (injectLock) {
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
                        ? 0f : (0.55f + rng.nextFloat() * 0.2f);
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

    private void injectSinglePointEvent(int action, long downTime, long eventTime, float x, float y) throws Exception {
        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[1];
        MotionEvent.PointerProperties pp = new MotionEvent.PointerProperties();
        pp.id = 0;
        pp.toolType = MotionEvent.TOOL_TYPE_FINGER;
        props[0] = pp;

        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[1];
        MotionEvent.PointerCoords pc = new MotionEvent.PointerCoords();
        pc.x = clampCoord(x, width);
        pc.y = clampCoord(y, height);
        pc.pressure = (action == MotionEvent.ACTION_UP) ? 0f : (0.50f + rng.nextFloat() * 0.25f);
        pc.size = 0.08f + rng.nextFloat() * 0.08f;
        pc.touchMajor = 10f + rng.nextFloat() * 8f;
        pc.touchMinor = 9f + rng.nextFloat() * 6f;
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
        synchronized (injectLock) {
            long down = SystemClock.uptimeMillis();
            injectSinglePointEvent(MotionEvent.ACTION_DOWN, down, down, x, y);
            Thread.sleep(durMs);
            injectSinglePointEvent(MotionEvent.ACTION_UP, down, SystemClock.uptimeMillis(), x, y);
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
        long totalStart = SystemClock.uptimeMillis();
        synchronized (injectLock) {
            injectSinglePointEvent(MotionEvent.ACTION_DOWN, totalStart, totalStart, xs[0], ys[0]);
            for (int seg = 0; seg < segs && !stopping.get(); seg++) {
                float sx = xs[seg], sy = ys[seg];
                float ex = xs[seg + 1], ey = ys[seg + 1];
                int segDur = Math.max(SWIPE_FRAME_MS, durMs / segs);
                int steps = Math.max(2, (segDur + SWIPE_FRAME_MS / 2) / SWIPE_FRAME_MS);
                long segStart = SystemClock.uptimeMillis();
                for (int i = 1; i <= steps && !stopping.get(); i++) {
                    long target = segStart + ((long) segDur * i) / steps;
                    long wait = target - SystemClock.uptimeMillis();
                    if (wait > 0) Thread.sleep(wait);
                    float f = (float) i / (float) steps;
                    injectSinglePointEvent(
                            MotionEvent.ACTION_MOVE,
                            totalStart,
                            SystemClock.uptimeMillis(),
                            sx + (ex - sx) * f,
                            sy + (ey - sy) * f
                    );
                }
            }
            injectSinglePointEvent(
                    MotionEvent.ACTION_UP,
                    totalStart,
                    SystemClock.uptimeMillis(),
                    xs[n - 1],
                    ys[n - 1]
            );
        }
    }

    // ---- Privileged shell helpers ----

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

    public static String restorePackageAudioStatic(String pkg) throws Exception {
        if (pkg == null || pkg.isEmpty()) return "ERR:EMPTY_PKG";
        String res = runShStatic(
                "cmd appops set " + shQuote(pkg) + " PLAY_AUDIO default" +
                        " && cmd appops set " + shQuote(pkg) + " TAKE_AUDIO_FOCUS default",
                10
        );
        return res.startsWith("ERR:") ? res : "default";
    }

    private String setAudioMuted(String pkg, boolean muted) throws Exception {
        String mode = muted ? "ignore" : "default";
        String res = runSh(
                "cmd appops set " + shQuote(pkg) + " PLAY_AUDIO " + mode +
                        " && cmd appops set " + shQuote(pkg) + " TAKE_AUDIO_FOCUS " + mode,
                10
        );
        if (!res.startsWith("ERR:")) {
            if (muted) mutedPackages.add(pkg);
            else mutedPackages.remove(pkg);
        }
        return res.startsWith("ERR:") ? res : mode;
    }

    private void restoreAllMutedQuietly() {
        String[] pkgs;
        synchronized (mutedPackages) {
            pkgs = mutedPackages.toArray(new String[0]);
            mutedPackages.clear();
        }
        for (String pkg : pkgs) {
            try {
                String res = restorePackageAudioStatic(pkg);
                logErr("Restored audio appops for " + pkg + " -> " + res);
            } catch (Throwable t) {
                logErr("Failed restoring audio appops for " + pkg + ": " + t);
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

    private static String computeAllCpuMaskHex() {
        long[] freqs = readCpuMaxFreqs();
        long allMask = 0L;
        for (int i = 0; i < freqs.length; i++) {
            File cpuDir = new File("/sys/devices/system/cpu/cpu" + i);
            if (freqs[i] > 0L || cpuDir.isDirectory()) {
                allMask |= (1L << i);
            }
        }
        if (allMask == 0L) allMask = 0xFFL;
        return Long.toHexString(allMask);
    }

    private static String computePowerSaveCpuMaskHex() {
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
            return allMask == 0L ? "ff" : Long.toHexString(allMask);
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
        return Long.toHexString(mask);
    }

    private String setCpuThrottled(String pkg, boolean enable) throws Exception {
        if (myUid != 0) return "OK skipped=non_root";
        String mask = enable ? computePowerSaveCpuMaskHex() : computeAllCpuMaskHex();
        int nice = enable ? 10 : 0;
        int fastDelta = enable ? 10 : -10;
        int ioPrio = enable ? 7 : 4;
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
                String res = runSh("am force-stop " + shQuote(p[1]), 10);
                writeTextResp(dos, res.startsWith("ERR:") ? STATUS_ERR : STATUS_OK, res);
                return true;
            }

            case "ALIVE": {
                if (p.length < 2) {
                    writeTextResp(dos, STATUS_ERR, "USAGE: ALIVE pkg");
                    return true;
                }
                String res = runSh(
                        "pids=$(pidof " + shQuote(p[1]) + " 2>/dev/null); " +
                                "if [ -n \"$pids\" ]; then echo \"1 $pids\"; else echo 0; fi",
                        5
                ).trim();
                writeTextResp(dos, STATUS_OK, res.startsWith("1") ? res : "0");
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
                StringBuilder cmd = new StringBuilder();
                for (int i = 1; i < p.length; i++) {
                    String pkg = p[i];
                    if (pkg.isEmpty()) continue;
                    cmd.append("dumpsys deviceidle whitelist +").append(shQuote(pkg)).append(" >/dev/null 2>&1; ")
                            .append("cmd appops set ").append(shQuote(pkg)).append(" RUN_IN_BACKGROUND allow >/dev/null 2>&1; ")
                            .append("cmd appops set ").append(shQuote(pkg)).append(" RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1; ")
                            .append("cmd appops set ").append(shQuote(pkg)).append(" WAKE_LOCK allow >/dev/null 2>&1; ")
                            .append("cmd appops set ").append(shQuote(pkg)).append(" 10008 allow >/dev/null 2>&1; ")
                            .append("cmd appops set ").append(shQuote(pkg)).append(" 10021 allow >/dev/null 2>&1; ")
                            .append("am set-inactive ").append(shQuote(pkg)).append(" false >/dev/null 2>&1; ")
                            .append("am set-standby-bucket ").append(shQuote(pkg)).append(" active >/dev/null 2>&1; ");
                }
                cmd.append("echo OK");
                String res = runSh(cmd.toString(), 12);
                writeTextResp(dos, STATUS_OK, res);
                return true;
            }

            case "UNFREEZE": {
                if (p.length < 2) {
                    writeTextResp(dos, STATUS_ERR, "USAGE: UNFREEZE pkg1 [pkg2 ...]");
                    return true;
                }
                StringBuilder pkgs = new StringBuilder();
                for (int i = 1; i < p.length; i++) {
                    if (p[i].isEmpty()) continue;
                    if (pkgs.length() > 0) pkgs.append(' ');
                    pkgs.append(shQuote(p[i]));
                }
                String cmd = "thawed=0; " +
                        "for pkg in " + pkgs + "; do " +
                        "  for pid in $(pidof \"$pkg\" 2>/dev/null); do " +
                        "    cg=$(sed -n 's/^0:://p' \"/proc/$pid/cgroup\" 2>/dev/null); " +
                        "    uid=$(sed -n 's/^Uid:[[:space:]]*\\([0-9]*\\).*/\\1/p' \"/proc/$pid/status\" 2>/dev/null); " +
                        "    case \"$cg\" in /frozen*) " +
                        "      if [ -n \"$uid\" ] && [ -w \"/sys/fs/cgroup/uid_${uid}/cgroup.procs\" ]; then " +
                        "        echo \"$pid\" > \"/sys/fs/cgroup/uid_${uid}/cgroup.procs\" 2>/dev/null && thawed=$((thawed+1)); " +
                        "      elif [ -w /sys/fs/cgroup/unfrozen/cgroup.procs ]; then " +
                        "        echo \"$pid\" > /sys/fs/cgroup/unfrozen/cgroup.procs 2>/dev/null && thawed=$((thawed+1)); " +
                        "      elif [ -w /sys/fs/cgroup/cgroup.procs ]; then " +
                        "        echo \"$pid\" > /sys/fs/cgroup/cgroup.procs 2>/dev/null && thawed=$((thawed+1)); " +
                        "      fi ;; " +
                        "    *) " +
                        "      if [ -n \"$cg\" ] && [ -f \"/sys/fs/cgroup${cg}/cgroup.freeze\" ] && [ \"$(cat \"/sys/fs/cgroup${cg}/cgroup.freeze\" 2>/dev/null)\" = \"1\" ]; then " +
                        "        echo 0 > \"/sys/fs/cgroup${cg}/cgroup.freeze\" 2>/dev/null && thawed=$((thawed+1)); " +
                        "      fi; " +
                        "      if [ -n \"$uid\" ]; then " +
                        "        for ubase in \"/sys/fs/cgroup/uid_${uid}\" \"/sys/fs/cgroup/apps/uid_${uid}\"; do " +
                        "          if [ -f \"$ubase/cgroup.freeze\" ] && [ \"$(cat \"$ubase/cgroup.freeze\" 2>/dev/null)\" = \"1\" ]; then " +
                        "            echo 0 > \"$ubase/cgroup.freeze\" 2>/dev/null && thawed=$((thawed+1)); " +
                        "          fi; " +
                        "          for pfreeze in \"$ubase\"/pid_*/cgroup.freeze; do " +
                        "            if [ -f \"$pfreeze\" ] && [ \"$(cat \"$pfreeze\" 2>/dev/null)\" = \"1\" ]; then " +
                        "              echo 0 > \"$pfreeze\" 2>/dev/null && thawed=$((thawed+1)); " +
                        "            fi; " +
                        "          done; " +
                        "        done; " +
                        "      fi; " +
                        "      if [ -n \"$cg\" ]; then " +
                        "        parent=\"/sys/fs/cgroup${cg%/*}\"; " +
                        "        case \"$parent\" in */uid_*) " +
                        "          if [ -f \"$parent/cgroup.freeze\" ] && [ \"$(cat \"$parent/cgroup.freeze\" 2>/dev/null)\" = \"1\" ]; then " +
                        "            echo 0 > \"$parent/cgroup.freeze\" 2>/dev/null && thawed=$((thawed+1)); " +
                        "          fi ;; " +
                        "        esac; " +
                        "      fi ;; " +
                        "    esac; " +
                        "    for froot in /sys/fs/cgroup/freezer /dev/freezer; do " +
                        "      if [ -f \"$froot/frozen/cgroup.procs\" ] && grep -qx \"$pid\" \"$froot/frozen/cgroup.procs\" 2>/dev/null; then " +
                        "        if [ -w \"$froot/unfrozen/cgroup.procs\" ]; then " +
                        "          echo \"$pid\" > \"$froot/unfrozen/cgroup.procs\" 2>/dev/null && thawed=$((thawed+1)); " +
                        "        elif [ -w \"$froot/cgroup.procs\" ]; then " +
                        "          echo \"$pid\" > \"$froot/cgroup.procs\" 2>/dev/null && thawed=$((thawed+1)); " +
                        "        fi; " +
                        "      fi; " +
                        "    done; " +
                        "    st=$(sed -n 's/^State:[[:space:]]*\\([^[:space:]]*\\).*/\\1/p' \"/proc/$pid/status\" 2>/dev/null); " +
                        "    case \"$st\" in T*) kill -CONT \"$pid\" 2>/dev/null && thawed=$((thawed+1)) ;; esac; " +
                        "  done; " +
                        "done; echo \"OK thawed=$thawed\"";
                String res = runSh(cmd, 8);
                writeTextResp(dos, STATUS_OK, res);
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
