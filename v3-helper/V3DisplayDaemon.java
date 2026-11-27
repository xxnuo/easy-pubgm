import android.content.Context;
import android.graphics.PixelFormat;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Display;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.MotionEvent;
import android.view.Surface;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Random;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Easy-PUBGM V3 Virtual Display & Touch Helper Daemon.
 *
 * Run via root app_process:
 *   CLASSPATH=/path/to/v3_daemon.dex app_process /system/bin V3DisplayDaemon \
 *     <socketName> <width> <height> <dpi> <fps> <displayName> <uniqueId> \
 *     <mountUinput:0|1> <uinputBinPath> <touchPort> [touchDeviceName]
 */
public class V3DisplayDaemon {
    // Verified Android 16 (SDK 36) flags:
    // PUBLIC(1) | OWN_CONTENT_ONLY(8) | SUPPORTS_TOUCH(64) | ROTATES_WITH_CONTENT(128) |
    // DESTROY_CONTENT_ON_REMOVAL(256) | TRUSTED(1024) | OWN_DISPLAY_GROUP(2048) |
    // ALWAYS_UNLOCKED(4096) | TOUCH_FEEDBACK_DISABLED(8192) | OWN_FOCUS(16384) |
    // STEAL_TOP_FOCUS_DISABLED(65536) | NO_ANIMATION(131072) |
    // DISABLE_FOLLOW_SENSOR_ROTATION(262144)
    private static final int VD_FLAGS = 0x77dc9;

    private static final int STATUS_OK = 0;
    private static final int STATUS_ERR = 1;
    private static final int MAX_CMD_BYTES = 65536;
    private static final int MAX_SLOTS = 10;
    private static final int INJECT_ASYNC = 0;
    private static final int SWIPE_FRAME_MS = 14;

    private static String socketName = "easy_pubgm_v3";
    private static int width = 1600;
    private static int height = 720;
    private static int dpi = 320;
    private static float fps = 30.0f;
    private static String displayName = "HDMI-Display";
    private static String uniqueId = "ext-hdmi-0";
    private static boolean mountUinput = false;
    private static String uinputBinPath = "";
    private static String touchPort = "ext-hdmi-ts0";
    private static String touchDeviceName = "HDMI-Touchscreen";

    private static Object iInputManager;
    private static Method mInjectInputEvent;
    private static Method mAddAssocByPort;
    private static Method mRemoveAssocByPort;
    private static Method mSetDisplayId;

    private static HandlerThread readerThread;
    private static ImageReader imageReader;
    private static VirtualDisplay virtualDisplay;
    private static volatile int displayId = -1;

    private static volatile LocalServerSocket serverSocket;
    private static final AtomicBoolean stopping = new AtomicBoolean(false);
    private static final AtomicBoolean cleaned = new AtomicBoolean(false);

    // uinput child process state
    private static final Object uinputLock = new Object();
    private static Process uinputProc;
    private static BufferedWriter uinputWriter;
    private static BufferedReader uinputReader;
    private static volatile boolean uinputReady = false;
    private static volatile boolean assocAdded = false;

    // Frame holding & packing (split locks so ImageReader callback never blocks on socket I/O)
    private static final Object pendingLock = new Object();
    private static Image pendingImage = null;
    private static final Object packLock = new Object();
    private static byte[] cachedFrame;
    private static volatile boolean hasFrame = false;

    // Multi-touch fallback state for IInputManager.injectInputEvent
    private static final Object injectLock = new Object();
    private static final boolean[] injActive = new boolean[MAX_SLOTS];
    private static final float[] injX = new float[MAX_SLOTS];
    private static final float[] injY = new float[MAX_SLOTS];
    private static long injDownTime = 0L;
    private static final Random rng = new Random();

    private static void logErr(String msg) {
        System.err.println("[V3Daemon] " + msg);
        System.err.flush();
    }

    private static void initServices() throws Exception {
        Class<?> smCls = Class.forName("android.os.ServiceManager");
        Method mGetService = smCls.getMethod("getService", String.class);
        IBinder imBinder = (IBinder) mGetService.invoke(null, "input");
        if (imBinder == null) {
            throw new IllegalStateException("ServiceManager.getService(\"input\") returned null");
        }
        Class<?> imStub = Class.forName("android.hardware.input.IInputManager$Stub");
        iInputManager = imStub.getMethod("asInterface", IBinder.class).invoke(null, imBinder);
        Class<?> imCls = iInputManager.getClass();
        mInjectInputEvent = imCls.getMethod("injectInputEvent", InputEvent.class, int.class);
        try {
            mAddAssocByPort = imCls.getMethod("addUniqueIdAssociationByPort", String.class, String.class);
            mRemoveAssocByPort = imCls.getMethod("removeUniqueIdAssociationByPort", String.class);
        } catch (NoSuchMethodException e) {
            logErr("addUniqueIdAssociationByPort unavailable: " + e.getMessage());
        }
        mSetDisplayId = MotionEvent.class.getMethod("setDisplayId", int.class);
    }

    private static void setupVirtualDisplay() throws Exception {
        Class<?> atCls = Class.forName("android.app.ActivityThread");
        Object at = atCls.getMethod("systemMain").invoke(null);
        Context sysCtx = (Context) atCls.getMethod("getSystemContext").invoke(at);

        cachedFrame = new byte[width * height * 4];

        readerThread = new HandlerThread("v3-imagereader");
        readerThread.start();
        Handler readerHandler = new Handler(readerThread.getLooper());

        imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3);
        imageReader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
            @Override
            public void onImageAvailable(ImageReader reader) {
                if (stopping.get()) return;
                Image fresh = null;
                try {
                    fresh = reader.acquireLatestImage();
                } catch (IllegalStateException e) {
                    // Release held image if buffer slots were momentarily full, then retry once.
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
                }
            }
        }, readerHandler);

        Class<?> builderCls = Class.forName("android.hardware.display.VirtualDisplayConfig$Builder");
        Constructor<?> ctor = builderCls.getConstructor(String.class, int.class, int.class, int.class);
        Object builder = ctor.newInstance(displayName, width, height, dpi);
        builderCls.getMethod("setSurface", Surface.class).invoke(builder, imageReader.getSurface());
        builderCls.getMethod("setFlags", int.class).invoke(builder, VD_FLAGS);
        builderCls.getMethod("setUniqueId", String.class).invoke(builder, uniqueId);
        try {
            builderCls.getMethod("setIgnoreActivitySizeRestrictions", boolean.class).invoke(builder, true);
        } catch (Throwable t) {
            logErr("WARN setIgnoreActivitySizeRestrictions: " + t);
        }
        if (fps > 0.0f) {
            try {
                builderCls.getMethod("setRequestedRefreshRate", float.class).invoke(builder, fps);
            } catch (Throwable t) {
                logErr("WARN setRequestedRefreshRate: " + t);
            }
        }
        Object config = builderCls.getMethod("build").invoke(builder);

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
        VirtualDisplay.Callback cb = new VirtualDisplay.Callback() {
            @Override public void onPaused() {}
            @Override public void onResumed() {}
            @Override public void onStopped() {
                if (!stopping.get()) {
                    logErr("VirtualDisplay stopped externally; triggering cleanup");
                    cleanup();
                    System.exit(0);
                }
            }
        };
        Executor directExec = new Executor() {
            @Override
            public void execute(Runnable command) {
                command.run();
            }
        };
        virtualDisplay = (VirtualDisplay) mCreate.invoke(dmg, sysCtx, null, config, cb, directExec);
        if (virtualDisplay == null) {
            throw new IllegalStateException("DisplayManagerGlobal.createVirtualDisplay returned null");
        }
        Display disp = virtualDisplay.getDisplay();
        if (disp == null) {
            throw new IllegalStateException("VirtualDisplay.getDisplay returned null");
        }
        displayId = disp.getDisplayId();
    }

    private static void setupUinputIfRequested() {
        if (!mountUinput) return;
        if (uinputBinPath == null || uinputBinPath.isEmpty() || touchPort == null || touchPort.isEmpty()) {
            logErr("mountUinput=1 but uinputBinPath/touchPort missing; falling back to injectInputEvent");
            return;
        }
        if (mAddAssocByPort == null) {
            logErr("addUniqueIdAssociationByPort not available; falling back to injectInputEvent");
            return;
        }
        try {
            if (mRemoveAssocByPort != null) {
                try {
                    mRemoveAssocByPort.invoke(iInputManager, touchPort);
                } catch (Throwable ignored) {}
            }
            String displayUid = "virtual:android:" + uniqueId;
            mAddAssocByPort.invoke(iInputManager, touchPort, displayUid);
            assocAdded = true;

            ProcessBuilder pb = new ProcessBuilder(
                    uinputBinPath,
                    touchPort,
                    String.valueOf(width),
                    String.valueOf(height),
                    touchDeviceName
            );
            pb.redirectError(ProcessBuilder.Redirect.INHERIT);
            Process proc = pb.start();
            BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(proc.getOutputStream(), StandardCharsets.UTF_8));
            BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8));

            final String[] readyLine = new String[1];
            Thread waiter = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        String line;
                        while ((line = br.readLine()) != null) {
                            if (line.startsWith("UINPUT_READY")) {
                                readyLine[0] = line;
                                break;
                            }
                        }
                    } catch (Throwable ignored) {}
                }
            }, "v3-uinput-wait");
            waiter.setDaemon(true);
            waiter.start();
            waiter.join(5000L);

            if (readyLine[0] != null) {
                synchronized (uinputLock) {
                    uinputProc = proc;
                    uinputWriter = bw;
                    uinputReader = br;
                    uinputReady = true;
                }
                // Brief settle so Android InputReader registers & binds the new input device
                // before the client launches the game activity.
                Thread.sleep(150L);
            } else {
                logErr("Timed out waiting for UINPUT_READY; destroying child and falling back");
                try { proc.destroyForcibly(); } catch (Throwable ignored) {}
                removeAssocQuietly();
            }
        } catch (Throwable t) {
            logErr("Failed to initialize uinput (" + t + "); falling back to injectInputEvent");
            stopUinputQuietly();
            removeAssocQuietly();
        }
    }

    private static void stopUinputQuietly() {
        Process p;
        BufferedWriter w;
        synchronized (uinputLock) {
            uinputReady = false;
            p = uinputProc;
            w = uinputWriter;
            uinputProc = null;
            uinputWriter = null;
            uinputReader = null;
        }
        if (w != null) {
            try {
                w.write("QUIT\n");
                w.flush();
                w.close();
            } catch (Throwable ignored) {}
        }
        if (p != null) {
            try {
                if (!p.waitFor(500L, TimeUnit.MILLISECONDS)) {
                    p.destroyForcibly();
                }
            } catch (Throwable ignored) {
                try { p.destroyForcibly(); } catch (Throwable ignored2) {}
            }
        }
    }

    private static void removeAssocQuietly() {
        if (assocAdded && mRemoveAssocByPort != null && iInputManager != null) {
            assocAdded = false;
            try {
                mRemoveAssocByPort.invoke(iInputManager, touchPort);
            } catch (Throwable ignored) {}
        }
    }

    private static void packRgbaTight(Image img, byte[] dst) {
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

    private static int parseIntFlex(String s) {
        return Math.round(Float.parseFloat(s));
    }

    private static boolean sendUinputCommand(String cmdLine) {
        synchronized (uinputLock) {
            if (!uinputReady || uinputWriter == null || uinputReader == null) {
                return false;
            }
            try {
                uinputWriter.write(cmdLine);
                uinputWriter.write('\n');
                uinputWriter.flush();
                String reply = uinputReader.readLine();
                if (reply == null) {
                    logErr("uinput_touch EOF; falling back to injectInputEvent");
                    uinputReady = false;
                    return false;
                }
                return reply.startsWith("OK");
            } catch (Throwable t) {
                logErr("uinput_touch I/O error (" + t + "); falling back to injectInputEvent");
                uinputReady = false;
                return false;
            }
        }
    }

    // ---- Fallback IInputManager.injectInputEvent multi-touch implementation ----

    private static float clampCoord(float v, int maxExclusive) {
        if (v < 0f) return 0f;
        float hi = (float) (maxExclusive - 1);
        return v > hi ? hi : v;
    }

    private static int countInjActive() {
        int c = 0;
        for (int i = 0; i < MAX_SLOTS; i++) {
            if (injActive[i]) c++;
        }
        return c;
    }

    private static int pickFreeInjSlot() {
        for (int i = 0; i < MAX_SLOTS; i++) {
            if (!injActive[i]) return i;
        }
        return MAX_SLOTS - 1;
    }

    private static void dispatchInjMotion(int action, long eventTime) throws Exception {
        int count = countInjActive();
        if (count <= 0) return;

        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[count];
        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[count];
        int idx = 0;
        for (int s = 0; s < MAX_SLOTS; s++) {
            if (!injActive[s]) continue;
            MotionEvent.PointerProperties pp = new MotionEvent.PointerProperties();
            pp.id = s;
            pp.toolType = MotionEvent.TOOL_TYPE_FINGER;
            props[idx] = pp;

            MotionEvent.PointerCoords pc = new MotionEvent.PointerCoords();
            pc.x = injX[s];
            pc.y = injY[s];
            pc.pressure = 0.50f + rng.nextFloat() * 0.28f;
            pc.size = 0.08f + rng.nextFloat() * 0.08f;
            pc.touchMajor = 10.0f + rng.nextFloat() * 8.0f;
            pc.touchMinor = 9.0f + rng.nextFloat() * 6.0f;
            coords[idx] = pc;
            idx++;
        }

        MotionEvent ev = MotionEvent.obtain(
                injDownTime,
                eventTime,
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
            mSetDisplayId.invoke(ev, displayId);
            mInjectInputEvent.invoke(iInputManager, ev, INJECT_ASYNC);
        } finally {
            ev.recycle();
        }
    }

    private static int activeIndexOfSlot(int slot) {
        int idx = 0;
        for (int s = 0; s < MAX_SLOTS; s++) {
            if (injActive[s]) {
                if (s == slot) return idx;
                idx++;
            }
        }
        return -1;
    }

    private static void injSlotDown(int slot, float x, float y) throws Exception {
        synchronized (injectLock) {
            x = clampCoord(x, width);
            y = clampCoord(y, height);
            long now = SystemClock.uptimeMillis();
            boolean already = injActive[slot];
            int prevCount = countInjActive();

            injX[slot] = x;
            injY[slot] = y;
            if (!already) {
                injActive[slot] = true;
                if (prevCount == 0) {
                    injDownTime = now;
                    dispatchInjMotion(MotionEvent.ACTION_DOWN, now);
                } else {
                    int ptrIdx = activeIndexOfSlot(slot);
                    int action = MotionEvent.ACTION_POINTER_DOWN | (ptrIdx << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
                    dispatchInjMotion(action, now);
                }
            } else {
                dispatchInjMotion(MotionEvent.ACTION_MOVE, now);
            }
        }
    }

    private static void injSlotMove(int slot, float x, float y) throws Exception {
        synchronized (injectLock) {
            if (!injActive[slot]) {
                injSlotDown(slot, x, y);
                return;
            }
            injX[slot] = clampCoord(x, width);
            injY[slot] = clampCoord(y, height);
            dispatchInjMotion(MotionEvent.ACTION_MOVE, SystemClock.uptimeMillis());
        }
    }

    private static void injSlotUp(int slot) throws Exception {
        synchronized (injectLock) {
            if (!injActive[slot]) return;
            long now = SystemClock.uptimeMillis();
            int count = countInjActive();
            if (count <= 1) {
                dispatchInjMotion(MotionEvent.ACTION_UP, now);
                injActive[slot] = false;
            } else {
                int ptrIdx = activeIndexOfSlot(slot);
                int action = MotionEvent.ACTION_POINTER_UP | (ptrIdx << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
                dispatchInjMotion(action, now);
                injActive[slot] = false;
            }
        }
    }

    private static void injReleaseAllQuietly() {
        synchronized (injectLock) {
            for (int s = 0; s < MAX_SLOTS; s++) {
                if (injActive[s]) {
                    try {
                        injSlotUp(s);
                    } catch (Throwable ignored) {
                        injActive[s] = false;
                    }
                }
            }
        }
    }

    private static void injTap(float x, float y, int durMs) throws Exception {
        if (durMs < 0) durMs = 0;
        if (durMs > 30000) durMs = 30000;
        int slot;
        synchronized (injectLock) {
            slot = pickFreeInjSlot();
            injSlotDown(slot, x, y);
        }
        if (durMs > 0) Thread.sleep(durMs);
        injSlotUp(slot);
    }

    private static void injSwipe(float x1, float y1, float x2, float y2, int durMs) throws Exception {
        if (durMs < SWIPE_FRAME_MS) durMs = SWIPE_FRAME_MS;
        if (durMs > 30000) durMs = 30000;
        int steps = Math.max(2, (durMs + SWIPE_FRAME_MS / 2) / SWIPE_FRAME_MS);

        int slot;
        synchronized (injectLock) {
            slot = pickFreeInjSlot();
            injSlotDown(slot, x1, y1);
        }
        long start = SystemClock.uptimeMillis();
        for (int i = 1; i <= steps && !stopping.get(); i++) {
            long target = start + ((long) durMs * i) / steps;
            long wait = target - SystemClock.uptimeMillis();
            if (wait > 0) Thread.sleep(wait);
            float frac = (float) i / (float) steps;
            float cx = x1 + (x2 - x1) * frac;
            float cy = y1 + (y2 - y1) * frac;
            injSlotMove(slot, cx, cy);
        }
        injSlotUp(slot);
    }

    // ---- Protocol helpers ----

    private static void writeTextResp(DataOutputStream dos, int status, String text) throws Exception {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        dos.writeInt(status);
        dos.writeInt(bytes.length);
        dos.write(bytes);
        dos.flush();
    }

    private static String escapeJson(String s) {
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

    private static void handleFrame(DataOutputStream dos) throws Exception {
        synchronized (packLock) {
            Image img = null;
            synchronized (pendingLock) {
                if (pendingImage != null) {
                    img = pendingImage;
                    pendingImage = null;
                }
            }
            if (img == null && imageReader != null) {
                try {
                    img = imageReader.acquireLatestImage();
                } catch (Throwable ignored) {}
            }
            if (img != null) {
                try {
                    packRgbaTight(img, cachedFrame);
                    hasFrame = true;
                } finally {
                    try { img.close(); } catch (Throwable ignored) {}
                }
            }
            if (!hasFrame) {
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

    private static boolean handleCommand(String rawCmd, DataOutputStream dos) throws Exception {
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

            case "INFO": {
                String json = "{\"displayId\":" + displayId
                        + ",\"width\":" + width
                        + ",\"height\":" + height
                        + ",\"dpi\":" + dpi
                        + ",\"uniqueId\":\"" + escapeJson(uniqueId) + "\""
                        + ",\"uinputReady\":" + uinputReady
                        + "}";
                writeTextResp(dos, STATUS_OK, json);
                return true;
            }

            case "FRAME":
                handleFrame(dos);
                return true;

            case "TAP": {
                if (p.length < 3) {
                    writeTextResp(dos, STATUS_ERR, "USAGE: TAP x y [durMs]");
                    return true;
                }
                float x = Float.parseFloat(p[1]);
                float y = Float.parseFloat(p[2]);
                int dur = p.length >= 4 ? parseIntFlex(p[3]) : 50;
                if (uinputReady && sendUinputCommand("TAP " + Math.round(x) + " " + Math.round(y) + " " + dur)) {
                    writeTextResp(dos, STATUS_OK, "OK");
                } else {
                    injTap(x, y, dur);
                    writeTextResp(dos, STATUS_OK, "OK");
                }
                return true;
            }

            case "SWIPE": {
                if (p.length < 5) {
                    writeTextResp(dos, STATUS_ERR, "USAGE: SWIPE x1 y1 x2 y2 [durMs]");
                    return true;
                }
                float x1 = Float.parseFloat(p[1]);
                float y1 = Float.parseFloat(p[2]);
                float x2 = Float.parseFloat(p[3]);
                float y2 = Float.parseFloat(p[4]);
                int dur = p.length >= 6 ? parseIntFlex(p[5]) : 300;
                if (uinputReady && sendUinputCommand("SWIPE " + Math.round(x1) + " " + Math.round(y1)
                        + " " + Math.round(x2) + " " + Math.round(y2) + " " + dur)) {
                    writeTextResp(dos, STATUS_OK, "OK");
                } else {
                    injSwipe(x1, y1, x2, y2, dur);
                    writeTextResp(dos, STATUS_OK, "OK");
                }
                return true;
            }

            case "DOWN": {
                if (p.length < 4) {
                    writeTextResp(dos, STATUS_ERR, "USAGE: DOWN slot x y");
                    return true;
                }
                int slot = parseIntFlex(p[1]);
                float x = Float.parseFloat(p[2]);
                float y = Float.parseFloat(p[3]);
                if (slot < 0 || slot >= MAX_SLOTS) {
                    writeTextResp(dos, STATUS_ERR, "BAD_SLOT");
                    return true;
                }
                if (uinputReady && sendUinputCommand("DOWN " + slot + " " + Math.round(x) + " " + Math.round(y))) {
                    writeTextResp(dos, STATUS_OK, "OK");
                } else {
                    injSlotDown(slot, x, y);
                    writeTextResp(dos, STATUS_OK, "OK");
                }
                return true;
            }

            case "MOVE": {
                if (p.length < 4) {
                    writeTextResp(dos, STATUS_ERR, "USAGE: MOVE slot x y");
                    return true;
                }
                int slot = parseIntFlex(p[1]);
                float x = Float.parseFloat(p[2]);
                float y = Float.parseFloat(p[3]);
                if (slot < 0 || slot >= MAX_SLOTS) {
                    writeTextResp(dos, STATUS_ERR, "BAD_SLOT");
                    return true;
                }
                if (uinputReady && sendUinputCommand("MOVE " + slot + " " + Math.round(x) + " " + Math.round(y))) {
                    writeTextResp(dos, STATUS_OK, "OK");
                } else {
                    injSlotMove(slot, x, y);
                    writeTextResp(dos, STATUS_OK, "OK");
                }
                return true;
            }

            case "UP": {
                if (p.length < 2) {
                    writeTextResp(dos, STATUS_ERR, "USAGE: UP slot");
                    return true;
                }
                int slot = parseIntFlex(p[1]);
                if (slot < 0 || slot >= MAX_SLOTS) {
                    writeTextResp(dos, STATUS_ERR, "BAD_SLOT");
                    return true;
                }
                if (uinputReady && sendUinputCommand("UP " + slot)) {
                    writeTextResp(dos, STATUS_OK, "OK");
                } else {
                    injSlotUp(slot);
                    writeTextResp(dos, STATUS_OK, "OK");
                }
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
                        System.exit(0);
                    }
                }, "v3-quit");
                killer.start();
                return false;
            }

            default:
                writeTextResp(dos, STATUS_ERR, "UNKNOWN_CMD: " + op);
                return true;
        }
    }

    private static void serveClient(final LocalSocket client) {
        try {
            DataInputStream dis = new DataInputStream(new BufferedInputStream(client.getInputStream(), 8192));
            DataOutputStream dos = new DataOutputStream(new BufferedOutputStream(client.getOutputStream(), 65536));
            while (!stopping.get()) {
                int cmdLen;
                try {
                    cmdLen = dis.readInt();
                } catch (EOFException eof) {
                    break;
                }
                if (cmdLen < 0 || cmdLen > MAX_CMD_BYTES) {
                    writeTextResp(dos, STATUS_ERR, "BAD_CMD_LEN: " + cmdLen);
                    break;
                }
                byte[] cmdBytes = new byte[cmdLen];
                dis.readFully(cmdBytes);
                String cmdStr = new String(cmdBytes, StandardCharsets.UTF_8);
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

    private static void startStdinWatchdog() {
        Thread watchdog = new Thread(new Runnable() {
            @Override
            public void run() {
                byte[] buf = new byte[256];
                try {
                    while (!stopping.get()) {
                        int n = System.in.read(buf);
                        if (n == -1) {
                            break;
                        }
                    }
                } catch (Throwable ignored) {}
                if (!stopping.getAndSet(true)) {
                    cleanup();
                    System.exit(0);
                }
            }
        }, "v3-stdin-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
    }

    public static void cleanup() {
        stopping.set(true);
        if (!cleaned.compareAndSet(false, true)) {
            return;
        }

        // 1. Close server socket
        LocalServerSocket ss = serverSocket;
        serverSocket = null;
        if (ss != null) {
            try { ss.close(); } catch (Throwable ignored) {}
        }

        // 2. Stop uinput_touch child cleanly
        stopUinputQuietly();

        // 3. Remove port-to-display uniqueId association
        removeAssocQuietly();

        // 4. Release any held injected pointers
        injReleaseAllQuietly();

        // 5. Close pending Image & ImageReader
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

        // 6. Release VirtualDisplay
        if (virtualDisplay != null) {
            try { virtualDisplay.release(); } catch (Throwable ignored) {}
            virtualDisplay = null;
        }
    }

    @SuppressWarnings("deprecation")
    public static void main(String[] args) {
        try {
            if (args.length >= 1 && !args[0].isEmpty()) socketName = args[0];
            if (args.length >= 2) width = Integer.parseInt(args[1]);
            if (args.length >= 3) height = Integer.parseInt(args[2]);
            if (args.length >= 4) dpi = Integer.parseInt(args[3]);
            if (args.length >= 5) fps = Float.parseFloat(args[4]);
            if (args.length >= 6 && !args[5].isEmpty()) displayName = args[5];
            if (args.length >= 7 && !args[6].isEmpty()) uniqueId = args[6];
            if (args.length >= 8) mountUinput = "1".equals(args[7]) || "true".equalsIgnoreCase(args[7]);
            if (args.length >= 9) uinputBinPath = args[8];
            if (args.length >= 10 && !args[9].isEmpty()) touchPort = args[9];
            if (args.length >= 11 && !args[10].isEmpty()) touchDeviceName = args[10];

            Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
                @Override
                public void run() {
                    cleanup();
                }
            }, "v3-shutdown"));

            Looper.prepareMainLooper();
            initServices();

            // Strict startup order (#89):
            // 1) Create ImageReader & VirtualDisplay
            setupVirtualDisplay();
            // 2) If mountUinput==1: bind port association & start uinput_touch until UINPUT_READY
            setupUinputIfRequested();
            // 3) Start stdin EOF watchdog & abstract LocalServerSocket
            startStdinWatchdog();

            final LocalServerSocket ss = new LocalServerSocket(socketName);
            serverSocket = ss;

            Thread acceptThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    while (!stopping.get()) {
                        try {
                            final LocalSocket cli = ss.accept();
                            if (cli == null) continue;
                            if (stopping.get()) {
                                try { cli.close(); } catch (Throwable ignored) {}
                                break;
                            }
                            Thread t = new Thread(new Runnable() {
                                @Override
                                public void run() {
                                    serveClient(cli);
                                }
                            }, "v3-client");
                            t.setDaemon(true);
                            t.start();
                        } catch (Throwable t) {
                            if (!stopping.get()) {
                                logErr("accept error: " + t);
                            }
                            break;
                        }
                    }
                }
            }, "v3-server");
            acceptThread.setDaemon(true);
            acceptThread.start();

            System.out.println("DAEMON_READY displayId=" + displayId
                    + " socket=" + socketName
                    + " uinput=" + uinputReady);
            System.out.flush();

            Looper.loop();
        } catch (Throwable t) {
            t.printStackTrace(System.err);
            cleanup();
            System.exit(1);
        }
    }
}
