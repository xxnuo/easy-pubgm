package com.easypubgm.autoeasypubgm.daemon;

interface IDisplayUserService {
    String startVirtualDisplay(int width, int height, int dpi, float fps, String displayName, String uniqueId, String token, IBinder clientToken) = 1;
    String getStatusJson() = 2;
    void stopAndDestroy() = 3;
    String restoreAudioOps(String pkg) = 4;
    void destroy() = 16777114;
}
