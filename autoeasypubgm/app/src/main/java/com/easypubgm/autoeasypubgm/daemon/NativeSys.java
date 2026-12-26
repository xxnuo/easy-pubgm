package com.easypubgm.autoeasypubgm.daemon;

import android.os.Build;

import java.io.File;

/**
 * Minimal JNI wrapper around direct Linux syscalls (sched_setaffinity, get/setpriority, ioprio_set).
 * Zero AndroidX dependencies so it runs safely in Root app_process and Shizuku UserService.
 */
public final class NativeSys {
    public static final int IOPRIO_WHO_PROCESS = 1;
    public static final int IOPRIO_CLASS_BE = 2;
    public static final int PRIO_ERR = Integer.MIN_VALUE;
    public static final int LINUX_KEY_BACK = 158;

    private static volatile boolean attempted = false;
    private static volatile boolean loaded = false;
    private static volatile String loadSource = "";
    private static volatile String loadError = "";

    private NativeSys() {
    }

    public static native int nativeSetAffinity(int tid, long cpuMask);

    public static native long nativeGetAffinity(int tid);

    public static native int nativeSetPriority(int tid, int nice);

    public static native int nativeGetPriority(int tid);

    public static native int nativeSetIoPriority(int which, int who, int ioprioClass, int ioprioData);

    public static native int nativeUinputOpen(String name, String phys, int width, int height);

    public static native int nativeUinputSyncFrame(
            int fd,
            int[] slots,
            int[] trackingIds,
            int[] xs,
            int[] ys,
            int[] majors,
            int[] pressures,
            int count,
            int btnTouch
    );

    public static native int nativeUinputSendKey(int fd, int linuxKeyCode, int value);

    public static native void nativeUinputClose(int fd);

    public static boolean isLoaded() {
        return loaded;
    }

    public static String getLoadSource() {
        return loadSource;
    }

    public static String getLoadError() {
        return loadError;
    }

    public static synchronized boolean ensureLoaded() {
        if (attempted) {
            return loaded;
        }
        attempted = true;
        StringBuilder errs = new StringBuilder();
        try {
            System.loadLibrary("ae_native");
            loaded = true;
            loadSource = "loadLibrary";
            loadError = "";
            return true;
        } catch (Throwable t) {
            errs.append("loadLibrary: ").append(t.getMessage());
        }

        String classPath = null;
        try {
            classPath = System.getProperty("java.class.path");
        } catch (Throwable ignored) {}

        if (classPath != null && !classPath.isEmpty()) {
            String[] abis;
            try {
                String[] sysAbis = Build.SUPPORTED_ABIS;
                abis = (sysAbis != null && sysAbis.length > 0) ? sysAbis : new String[]{"arm64-v8a"};
            } catch (Throwable ignored) {
                abis = new String[]{"arm64-v8a"};
            }

            String[] entries = classPath.split(File.pathSeparator);
            for (String entry : entries) {
                if (entry == null || entry.isEmpty()) continue;
                String path = entry.trim();
                if (!path.endsWith(".apk")) continue;

                for (String abi : abis) {
                    if (abi == null || abi.isEmpty()) continue;
                    String zipLib = path + "!/lib/" + abi + "/libae_native.so";
                    try {
                        System.load(zipLib);
                        loaded = true;
                        loadSource = zipLib;
                        loadError = "";
                        return true;
                    } catch (Throwable t) {
                        errs.append("; ").append(zipLib).append(": ").append(t.getMessage());
                    }
                }

                File parent = new File(path).getParentFile();
                if (parent != null) {
                    String[] rels = new String[]{
                            "lib/arm64/libae_native.so",
                            "lib/arm64-v8a/libae_native.so"
                    };
                    for (String rel : rels) {
                        File libFile = new File(parent, rel);
                        if (libFile.isFile()) {
                            try {
                                String abs = libFile.getAbsolutePath();
                                System.load(abs);
                                loaded = true;
                                loadSource = abs;
                                loadError = "";
                                return true;
                            } catch (Throwable t) {
                                errs.append("; ").append(rel).append(": ").append(t.getMessage());
                            }
                        }
                    }
                }
            }
        }

        loaded = false;
        loadSource = "";
        loadError = errs.toString();
        return false;
    }
}
