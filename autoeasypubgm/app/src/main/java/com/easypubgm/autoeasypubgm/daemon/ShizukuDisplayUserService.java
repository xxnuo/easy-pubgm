package com.easypubgm.autoeasypubgm.daemon;

import android.content.Context;
import android.os.IBinder;
import android.os.RemoteException;

import androidx.annotation.Keep;

/**
 * Shizuku UserService running under UID 2000 (com.android.shell) or UID 0 if Shizuku was started by root.
 */
@Keep
public class ShizukuDisplayUserService extends IDisplayUserService.Stub {
    private final DisplayDaemonCore core = new DisplayDaemonCore(false);
    private final Object deathLock = new Object();
    private IBinder linkedClientToken;
    private final IBinder.DeathRecipient clientDeathRecipient = new IBinder.DeathRecipient() {
        @Override
        public void binderDied() {
            synchronized (deathLock) {
                linkedClientToken = null;
            }
            core.cleanup();
            System.exit(0);
        }
    };

    @Keep
    public ShizukuDisplayUserService() {
    }

    @Keep
    public ShizukuDisplayUserService(Context context) {
    }

    private void unlinkClientToken() {
        synchronized (deathLock) {
            if (linkedClientToken != null) {
                try {
                    linkedClientToken.unlinkToDeath(clientDeathRecipient, 0);
                } catch (Throwable ignored) {}
                linkedClientToken = null;
            }
        }
    }

    @Override
    public String startVirtualDisplay(
            int width,
            int height,
            int dpi,
            float fps,
            String displayName,
            String uniqueId,
            String token,
            IBinder clientToken
    ) throws RemoteException {
        try {
            unlinkClientToken();
            if (clientToken != null) {
                synchronized (deathLock) {
                    clientToken.linkToDeath(clientDeathRecipient, 0);
                    linkedClientToken = clientToken;
                }
            }
            return core.start(width, height, dpi, fps, displayName, uniqueId, token);
        } catch (Throwable t) {
            unlinkClientToken();
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            String msg = cause.getClass().getSimpleName() + ": " + cause.getMessage();
            return "{\"error\":\"" + DisplayDaemonCore.escapeJson(msg) + "\"}";
        }
    }

    @Override
    public String getStatusJson() {
        return core.getStatusJson();
    }

    @Override
    public String restoreAudioOps(String pkg) {
        try {
            return DisplayDaemonCore.restorePackageAudioStatic(pkg);
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            return "ERR:" + cause.getClass().getSimpleName() + ":" + cause.getMessage();
        }
    }

    @Override
    public void stopAndDestroy() {
        unlinkClientToken();
        core.cleanup();
    }

    @Override
    public void destroy() {
        unlinkClientToken();
        core.cleanup();
        System.exit(0);
    }
}
