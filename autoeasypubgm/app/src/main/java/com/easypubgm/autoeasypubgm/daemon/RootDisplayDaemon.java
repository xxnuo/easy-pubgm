package com.easypubgm.autoeasypubgm.daemon;

import android.os.Looper;

/**
 * Entry point invoked via `app_process /system/bin` under Root (or standalone UID 2000 test).
 * Args: <width> <height> <dpi> <fps> <displayName> <uniqueId> <authToken>
 */
public class RootDisplayDaemon {
    private static DisplayDaemonCore core;

    private static void startStdinWatchdog() {
        Thread watchdog = new Thread(new Runnable() {
            @Override
            public void run() {
                byte[] buf = new byte[256];
                try {
                    while (true) {
                        int n = System.in.read(buf);
                        if (n == -1) break;
                    }
                } catch (Throwable ignored) {}
                if (core != null) {
                    core.cleanup();
                }
                System.exit(0);
            }
        }, "ae-stdin-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
    }

    public static void main(String[] args) {
        try {
            int width = args.length >= 1 ? Integer.parseInt(args[0]) : 2400;
            int height = args.length >= 2 ? Integer.parseInt(args[1]) : 1080;
            int dpi = args.length >= 3 ? Integer.parseInt(args[2]) : 440;
            float fps = args.length >= 4 ? Float.parseFloat(args[3]) : 30.0f;
            String displayName = (args.length >= 5 && !args[4].isEmpty()) ? args[4] : "HDMI-Display";
            String uniqueId = (args.length >= 6 && !args[5].isEmpty()) ? args[5] : "ext-hdmi-0";
            String token = args.length >= 7 ? args[6] : "";

            core = new DisplayDaemonCore(true);
            Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
                @Override
                public void run() {
                    if (core != null) core.cleanup();
                }
            }, "ae-shutdown"));

            if (Looper.myLooper() == null) {
                Looper.prepareMainLooper();
            }

            String json = core.start(width, height, dpi, fps, displayName, uniqueId, token);
            startStdinWatchdog();

            System.out.println("DAEMON_READY " + json);
            System.out.flush();

            Looper.loop();
        } catch (Throwable t) {
            String msg = t.getMessage() != null ? t.getMessage() : t.toString();
            System.out.println("DAEMON_ERROR {\"error\":\"" + DisplayDaemonCore.escapeJson(msg) + "\"}");
            System.out.flush();
            t.printStackTrace(System.err);
            if (core != null) core.cleanup();
            System.exit(1);
        }
    }
}
