// Easy-PUBGM: 零手工标定 + 智能航线最短时间飞海潜水全自动掉分脚本
// 适配 AutoJS6 6.8.0 (Rhino) + OpenCV + RapidOCR 单引擎 (plugin.rapidocr.ppocrv6)
'use strict';

// ============================================================================
// 1. 全局配置与运行态
// ============================================================================
var CONFIG = {
    STORAGE_NAME: 'easy_pubgm_v2_calib', // 保留旧 key 以兼容已有在线标定缓存
    CALIB_VERSION: 2,
    PUBGM_PKG: 'com.tencent.tmgp.pubgmhd',
    HUD_SCAN_H: 360,
    MAP_WORK_SIZE: 320,
    REMATCH_TIMEOUT_MS: 35000,
    DETECT_POLL_MS: 1000,
    SPAWN_POLL_MS: 1600,
    MATCH_POLL_MS: 1500,
    PLANE_TRACK_MS: 400,
    PLANE_SPEED_DT_MS: 700,
    EXIT_PLANE_ANIM_WAIT_MS: 1000,
    FLY_POLL_MS: 1500,
    FLY_FAST_POLL_MS: 700,
    DIVE_HOLD_MS: 1850,
    DIVE_EARLY_POLL_MS: 4500,
    DIVE_IDLE_POLL_MS: 2800,
    DIVE_LATE_POLL_MS: 1200,
    SETTLE_POLL_MS: 320,
    OCR_KEEPALIVE_MS: 20000, // 低于 AutoJS6 30s IDLE_UNBIND_MS，防 HyperOS 后台重连卡死
    DETECT_STUCK_RECOVERY_MS: 120000,
    DETECT_STUCK_MIN_ROUNDS: 8,
    PROGRESS_STUCK_TIMEOUT_MS: 360000,
    STUCK_RECOVERY_COOLDOWN_MS: 180000,
    SWIPE_SPEED_PX_PER_MS: 1.2,
    DEFAULT_PX_PER_DEG_RATIO: 0.00144, // 3200 宽约 4.61 px/deg
    SPRINT_CYCLE_MS: 2000,
    INIT_STARTUP_GRACE_MS: 800,
    SPAWN_EMOTE_ENABLED: true,
    SPAWN_EMOTE_NAME: '打歌舞',
    SPAWN_EMOTE_KEYWORDS: '打歌舞|打歌',
    SPAWN_EMOTE_MAX_ATTEMPTS: 4,
    SPAWN_EMOTE_INIT_DELAY_MS: 3000,
    SPAWN_EMOTE_RETRY_INTERVAL_MS: 4000,
    SPAWN_EMOTE_TOP_SLOT_FALLBACK: true,
    SPAWN_EMOTE_FALLBACK_NY: 0.160,
    STARTUP_POPUP_DISMISS_ENABLED: true,
    STARTUP_LOBBY_SETUP_ENABLED: true,
    STARTUP_SET_LOWEST_FPS: true,
    STARTUP_SELECT_CLASSIC_ERANGEL_SOLO_SQUAD: true
};

var STATE = {
    DETECT: 'DETECT',
    LOBBY: 'LOBBY',
    MATCHING: 'MATCHING',
    SPAWN_ISLAND: 'SPAWN_ISLAND',
    ON_PLANE: 'ON_PLANE',
    FLYING: 'FLYING',
    DIVING: 'DIVING',
    SETTLEMENT: 'SETTLEMENT'
};

var SCREEN = { W: 0, H: 0 };
var MAT_IS_RGBA = true; // 启动首帧自检更新
var CV = null;
var OCR_CTX = {
    useRapid: false,
    lastCallAt: 0,
    consecutiveErrors: 0
};

var CALIB_STORE = storages.create(CONFIG.STORAGE_NAME);
var CALIB = null;

var STATS = {
    matchCount: 0,
    totalLostScore: 0,
    currentLevel: ''
};

var RUNTIME = {
    exiting: false,
    window: null,
    lastTipText: '',
    sprintThread: null,
    sprintActive: false,
    activePlan: null,
    pendingWaterButtons: null,
    matchTimer: null,
    scoreRecordedForMatch: false,
    levelRecordedForMatch: false,
    startupGraceDone: false,
    fpsSetupDone: false,
    mapSetupDone: false,
    unknownDetectTicks: 0,
    activityPopupClicks: 0,
    overlayEscapeRound: 0,
    detectStuckSinceMs: 0,
    backTriggeredExitGame: false,
    settlementNoProgressRounds: 0,
    groundStreak: 0,
    hasActiveMatch: false,
    lastProgressMs: 0,
    lastStuckRecoveryAt: 0
};

var BRIDGE_HOST = '127.0.0.1';
var BRIDGE_PORT = 28765;
var VD = {
    active: false,
    displayId: -1,
    width: 0,
    height: 0,
    touchBackend: 'a11y',
    socket: null,
    dis: null,
    dos: null,
    sockLock: new java.util.concurrent.locks.ReentrantLock(),
    frameBuf: null,
    frameBufLen: 0,
    useOfBitmap: true,
    exited: false,
    lastStatusText: '',
    scriptPath: ''
};

// ============================================================================
// 1.5 内建双模虚拟屏桥接（自动探测 127.0.0.1:28765，直跑自动回退普通模式）
// ============================================================================
function vdCloseSocketQuietly() {
    try { if (VD.dos) VD.dos.close(); } catch (e) {}
    try { if (VD.dis) VD.dis.close(); } catch (e2) {}
    try { if (VD.socket) VD.socket.close(); } catch (e3) {}
    VD.dos = null;
    VD.dis = null;
    VD.socket = null;
}

function vdResolveScriptPath() {
    if (VD.scriptPath) return VD.scriptPath;
    try {
        if (typeof engines !== 'undefined' && typeof engines.myEngine === 'function') {
            var src = String(engines.myEngine().getSource() || '');
            if (src) {
                VD.scriptPath = src;
                return src;
            }
        }
    } catch (e) {}
    return '/storage/emulated/0/Documents/脚本/easypubgm.js';
}

function vdDoHandshakeLocked() {
    var scriptPath = vdResolveScriptPath();
    var bytes = new java.lang.String('HELLO ' + scriptPath).getBytes(java.nio.charset.StandardCharsets.UTF_8);
    VD.dos.writeInt(bytes.length);
    VD.dos.write(bytes);
    VD.dos.flush();
    var status = VD.dis.readInt();
    var bodyLen = VD.dis.readInt();
    var bodyBytes = allocJavaArray(java.lang.Byte.TYPE, Math.max(0, bodyLen));
    if (bodyLen > 0) VD.dis.readFully(bodyBytes, 0, bodyLen);
    var body = String(new java.lang.String(bodyBytes, java.nio.charset.StandardCharsets.UTF_8));
    if (status === 3) {
        throw new Error('BRIDGE_STOP');
    }
    if (status !== 0) {
        throw new Error('HELLO failed status=' + status + ' body=' + body);
    }
    var hello = JSON.parse(body);
    if (hello && hello.stopRequested) {
        throw new Error('BRIDGE_STOP');
    }
    VD.displayId = hello.displayId;
    VD.width = hello.width || VD.width || 1600;
    VD.height = hello.height || VD.height || 720;
    VD.touchBackend = String(hello.touchBackend || 'a11y').toLowerCase();
    return hello;
}

function vdEnsureConnectedLocked(connectTimeoutMs, readTimeoutMs) {
    if (VD.socket && VD.dos && VD.dis && !VD.socket.isClosed()) return;
    vdCloseSocketQuietly();
    var s = new java.net.Socket();
    try {
        s.setTcpNoDelay(true);
        s.setSoTimeout(readTimeoutMs || 15000);
        s.connect(new java.net.InetSocketAddress(BRIDGE_HOST, BRIDGE_PORT), connectTimeoutMs || 4000);
        VD.socket = s;
        VD.dis = new java.io.DataInputStream(new java.io.BufferedInputStream(s.getInputStream(), 65536));
        VD.dos = new java.io.DataOutputStream(new java.io.BufferedOutputStream(s.getOutputStream(), 16384));
        vdDoHandshakeLocked();
    } catch (e) {
        vdCloseSocketQuietly();
        try { s.close(); } catch (e2) {}
        throw e;
    }
}

function vdSendTextCmd(cmdStr) {
    for (var attempt = 0; attempt < 2; attempt++) {
        var needRetrySleep = false;
        var bridgeStop = false;
        var respStatus = -1;
        var respBody = '';
        VD.sockLock.lock();
        try {
            vdEnsureConnectedLocked(4000, 15000);
            var bytes = new java.lang.String(cmdStr).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            VD.dos.writeInt(bytes.length);
            VD.dos.write(bytes);
            VD.dos.flush();
            respStatus = VD.dis.readInt();
            var bodyLen = VD.dis.readInt();
            var bodyBytes = allocJavaArray(java.lang.Byte.TYPE, Math.max(0, bodyLen));
            if (bodyLen > 0) VD.dis.readFully(bodyBytes, 0, bodyLen);
            respBody = String(new java.lang.String(bodyBytes, java.nio.charset.StandardCharsets.UTF_8));
        } catch (e) {
            vdCloseSocketQuietly();
            if (String(e).indexOf('BRIDGE_STOP') !== -1) {
                bridgeStop = true;
            } else if (attempt === 1 || VD.exited || RUNTIME.exiting) {
                throw e;
            } else {
                needRetrySleep = true;
            }
        } finally {
            VD.sockLock.unlock();
        }
        if (bridgeStop || (respStatus === 3 && cmdStr !== 'BYE')) {
            vdStopAndExit();
            return { status: 3, body: 'STOP' };
        }
        if (respStatus !== -1) {
            return { status: respStatus, body: respBody };
        }
        if (needRetrySleep) sleep(100);
    }
    return { status: 1, body: 'DISCONNECTED' };
}

function vdSendLog(msg) {
    if (!VD.active || VD.exited) return;
    try {
        vdSendTextCmd('LOG ' + String(msg).replace(/\r?\n/g, ' '));
    } catch (e) {}
}

function vdSendStatus(txt) {
    if (!VD.active || VD.exited) return;
    var s = String(txt == null ? '' : txt).replace(/\r?\n/g, ' ');
    if (s === VD.lastStatusText) return;
    VD.lastStatusText = s;
    try {
        vdSendTextCmd('STATUS ' + s);
    } catch (e) {}
}

function vdStopAndExit() {
    if (VD.exited) return;
    VD.exited = true;
    RUNTIME.exiting = true;
    stopSprintThread();
    vdCloseSocketQuietly();
    try {
        if (typeof engines !== 'undefined' && typeof engines.myEngine === 'function') {
            engines.myEngine().forceStop();
        }
    } catch (e) {}
    exit();
}

function vdWaitIfPausedOrStopped() {
    while (VD.active && !VD.exited && !RUNTIME.exiting) {
        var r = null;
        try {
            r = vdSendTextCmd('STATE');
        } catch (e) {
            sleep(250);
            continue;
        }
        if (r.status === 3) {
            vdStopAndExit();
            return false;
        }
        if (r.status === 2) {
            sleep(250);
            continue;
        }
        return true;
    }
    return !VD.active;
}

function vdWrapRgbaToImage(buf, w, h, pixelLen) {
    if (VD.useOfBitmap) {
        var bmp = null;
        try {
            bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888);
            bmp.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(buf, 0, pixelLen));
            var wrapped = org.autojs.autojs.core.image.ImageWrapper.ofBitmap(bmp);
            if (wrapped) return wrapped;
            bmp.recycle();
            bmp = null;
        } catch (e) {
            if (bmp) {
                try { bmp.recycle(); } catch (e2) {}
            }
            VD.useOfBitmap = false;
            log('[WARN] ImageWrapper.ofBitmap unavailable, switching to Mat fallback: ' + e);
        }
    }
    var mat = new org.opencv.core.Mat(h, w, org.opencv.core.CvType.CV_8UC4);
    try {
        mat.put(0, 0, buf);
        return images.matToImage(mat);
    } finally {
        mat.release();
    }
}

function vdGrabFrame() {
    while (VD.active && !VD.exited && !RUNTIME.exiting) {
        var paused = false;
        var stopped = false;
        var retrySleep = 0;
        var img = null;
        VD.sockLock.lock();
        try {
            vdEnsureConnectedLocked(4000, 15000);
            var cmdBytes = new java.lang.String('FRAME').getBytes(java.nio.charset.StandardCharsets.UTF_8);
            VD.dos.writeInt(cmdBytes.length);
            VD.dos.write(cmdBytes);
            VD.dos.flush();

            var status = VD.dis.readInt();
            var bodyLen = VD.dis.readInt();
            if (status === 3) {
                if (bodyLen > 0) VD.dis.readFully(allocJavaArray(java.lang.Byte.TYPE, bodyLen), 0, bodyLen);
                stopped = true;
            } else if (status === 2) {
                if (bodyLen > 0) VD.dis.readFully(allocJavaArray(java.lang.Byte.TYPE, bodyLen), 0, bodyLen);
                paused = true;
            } else if (status !== 0) {
                if (bodyLen > 0) VD.dis.readFully(allocJavaArray(java.lang.Byte.TYPE, bodyLen), 0, bodyLen);
                retrySleep = 150;
            } else {
                var w = VD.dis.readInt();
                var h = VD.dis.readInt();
                var pixelLen = VD.dis.readInt();
                if (w <= 0 || h <= 0 || pixelLen !== w * h * 4 || bodyLen !== 12 + pixelLen) {
                    throw new Error('Malformed FRAME header w=' + w + ' h=' + h + ' len=' + pixelLen);
                }
                if (!VD.frameBuf || VD.frameBufLen !== pixelLen) {
                    VD.frameBuf = allocJavaArray(java.lang.Byte.TYPE, pixelLen);
                    VD.frameBufLen = pixelLen;
                }
                VD.dis.readFully(VD.frameBuf, 0, pixelLen);
                VD.width = w;
                VD.height = h;
                img = vdWrapRgbaToImage(VD.frameBuf, w, h, pixelLen);
            }
        } catch (e) {
            vdCloseSocketQuietly();
            if (String(e).indexOf('BRIDGE_STOP') !== -1) {
                stopped = true;
            } else if (VD.exited || RUNTIME.exiting) {
                break;
            } else {
                retrySleep = 300;
            }
        } finally {
            VD.sockLock.unlock();
        }

        if (stopped) {
            vdStopAndExit();
            return null;
        }
        if (paused) {
            sleep(250);
            continue;
        }
        if (img) return img;
        if (retrySleep > 0) {
            sleep(retrySleep);
            continue;
        }
        return null;
    }
    return null;
}

function vdA11yDispatchPoints(points, durMs) {
    var svc = auto.service;
    if (!svc) {
        throw new Error('无障碍服务未连接 (auto.service == null)');
    }
    var w = VD.width || SCREEN.W || 1600;
    var h = VD.height || SCREEN.H || 720;
    var GD = android.accessibilityservice.GestureDescription;
    var Path = android.graphics.Path;
    var CountDownLatch = java.util.concurrent.CountDownLatch;
    var TimeUnit = java.util.concurrent.TimeUnit;

    var path = new Path();
    var x0 = clamp(Math.round(points[0][0]), 1, w - 2);
    var y0 = clamp(Math.round(points[0][1]), 1, h - 2);
    path.moveTo(x0, y0);
    if (points.length === 1) {
        path.lineTo(clamp(x0 + 1, 1, w - 2), y0);
    } else {
        for (var i = 1; i < points.length; i++) {
            var px = clamp(Math.round(points[i][0]), 1, w - 2);
            var py = clamp(Math.round(points[i][1]), 1, h - 2);
            path.lineTo(px, py);
        }
    }
    var dMs = clamp(Math.round(durMs || 65), 10, 60000);
    var stroke = new GD.StrokeDescription(path, 0, dMs, false);
    var desc = new GD.Builder().setDisplayId(VD.displayId).addStroke(stroke).build();

    var latch = new CountDownLatch(1);
    var status = 'timeout';
    var cb = new android.accessibilityservice.AccessibilityService.GestureResultCallback({
        onCompleted: function () {
            status = 'completed';
            latch.countDown();
        },
        onCancelled: function () {
            status = 'cancelled';
            latch.countDown();
        }
    });
    var ok = svc.dispatchGesture(desc, cb, null);
    if (!ok) {
        log('[WARN] dispatchGesture rejected on displayId=' + VD.displayId);
        return false;
    }
    latch.await(dMs + 2500, TimeUnit.MILLISECONDS);
    return status === 'completed';
}

function initVdBridge() {
    var connected = false;
    VD.sockLock.lock();
    try {
        vdEnsureConnectedLocked(350, 2000);
        connected = true;
    } catch (e) {
        vdCloseSocketQuietly();
        connected = false;
    } finally {
        VD.sockLock.unlock();
    }

    if (!connected) {
        VD.active = false;
        log('[INIT] mode=standalone');
        return false;
    }

    VD.active = true;
    VD.sockLock.lock();
    try {
        if (VD.socket) VD.socket.setSoTimeout(15000);
    } catch (e0) {} finally {
        VD.sockLock.unlock();
    }

    if (VD.touchBackend === 'a11y') {
        auto.waitFor();
        if (!auto.service) {
            toastLog('请先开启 AutoJS6 无障碍服务');
            throw new Error('无障碍服务未开启');
        }
    }

    events.on('exit', function () {
        if (VD.active && !VD.exited) {
            VD.exited = true;
            try { vdSendTextCmd('BYE'); } catch (e) {}
            vdCloseSocketQuietly();
        }
    });

    log('[INIT] mode=virtual_display id=' + VD.displayId + ' ' + VD.width + 'x' + VD.height + ' touch=' + VD.touchBackend);
    vdSendLog('connected displayId=' + VD.displayId + ' ' + VD.width + 'x' + VD.height + ' touch=' + VD.touchBackend);
    vdSendStatus('[0][-] 虚拟屏直连成功，正在初始化...');
    return true;
}

function doBack() {
    if (!VD.active) {
        try {
            back();
            return true;
        } catch (e) {
            log('[WARN] back() failed: ' + e);
            return false;
        }
    }
    if (!vdWaitIfPausedOrStopped()) return false;
    var r = vdSendTextCmd('KEY 4');
    if (r.status === 3) {
        vdStopAndExit();
        return false;
    }
    return r.status === 0;
}

function markProgress() {
    RUNTIME.lastProgressMs = nowMs();
}

function clearDetectStuckState() {
    RUNTIME.unknownDetectTicks = 0;
    RUNTIME.activityPopupClicks = 0;
    RUNTIME.overlayEscapeRound = 0;
    RUNTIME.detectStuckSinceMs = 0;
    RUNTIME.backTriggeredExitGame = false;
}

function recoverStuckGame(reason) {
    var now = nowMs();
    if (now - RUNTIME.lastStuckRecoveryAt < CONFIG.STUCK_RECOVERY_COOLDOWN_MS) {
        log('[RECOVER] cooldown active, skipping (' + reason + ')');
        return false;
    }
    RUNTIME.lastStuckRecoveryAt = now;
    RUNTIME.lastProgressMs = now;
    RUNTIME.detectStuckSinceMs = 0;
    RUNTIME.overlayEscapeRound = 0;
    RUNTIME.backTriggeredExitGame = false;
    RUNTIME.settlementNoProgressRounds = 0;
    stopSprintThread();
    tip('界面卡死，尝试恢复游戏');
    log('[RECOVER] stuck recovery triggered (' + reason + ')');

    if (VD.active) {
        doBack();
        sleep(350);
        doBack();
        sleep(800);
        return true;
    }

    try {
        if (!RUNTIME.backTriggeredExitGame) {
            doBack();
            sleep(350);
        }
        if (typeof currentPackage === 'function') {
            var curPkg = '';
            try { curPkg = String(currentPackage() || ''); } catch (e0) {}
            if (curPkg && curPkg !== CONFIG.PUBGM_PKG) {
                log('[RECOVER] foreground pkg=' + curPkg + ', relaunching ' + CONFIG.PUBGM_PKG);
                app.launchPackage(CONFIG.PUBGM_PKG);
                sleep(2500);
                return true;
            }
        }
        // 在游戏内仍卡死时退回桌面再切回游戏，常可收起卡死浮层/输入法
        if (typeof home === 'function') {
            home();
            sleep(800);
        }
        app.launchPackage(CONFIG.PUBGM_PKG);
        sleep(2500);
        return true;
    } catch (e) {
        log('[WARN] recoverStuckGame failed: ' + e);
        return false;
    }
}

function doPress(x, y, durMs) {
    if (!VD.active) {
        press(x, y, durMs);
        return true;
    }
    if (!vdWaitIfPausedOrStopped()) return false;
    var w = VD.width || SCREEN.W || 1600;
    var h = VD.height || SCREEN.H || 720;
    var tx = clamp(Math.round(x), 1, w - 2);
    var ty = clamp(Math.round(y), 1, h - 2);
    var d = clamp(Math.round(durMs || 65), 10, 30000);
    if (VD.touchBackend === 'a11y') {
        var a11yOk = false;
        try {
            if (typeof auto !== 'undefined' && auto && auto.service) {
                a11yOk = !!vdA11yDispatchPoints([[tx, ty]], d);
            }
        } catch (eA11y) {
            a11yOk = false;
        }
        if (a11yOk) return true;
        log('[WARN] a11y unavailable/rejected, falling back to daemon inject');
    }
    var r = vdSendTextCmd('TAP ' + tx + ' ' + ty + ' ' + d);
    if (r.status === 3) {
        vdStopAndExit();
        return false;
    }
    return r.status === 0;
}

function doGesture(durMs) {
    if (!VD.active) {
        gesture.apply(null, arguments);
        return true;
    }
    if (!vdWaitIfPausedOrStopped()) return false;
    var w = VD.width || SCREEN.W || 1600;
    var h = VD.height || SCREEN.H || 720;
    var pts = [];
    for (var i = 1; i < arguments.length; i++) {
        var p = arguments[i];
        if (p && p.length >= 2) {
            pts.push([clamp(Math.round(p[0]), 1, w - 2), clamp(Math.round(p[1]), 1, h - 2)]);
        }
    }
    if (pts.length < 2) return false;
    var d = clamp(Math.round(durMs || 300), 15, 30000);
    if (VD.touchBackend === 'a11y') {
        var a11yOk = false;
        try {
            if (typeof auto !== 'undefined' && auto && auto.service) {
                a11yOk = !!vdA11yDispatchPoints(pts, d);
            }
        } catch (eA11y) {
            a11yOk = false;
        }
        if (a11yOk) return true;
        log('[WARN] a11y unavailable/rejected, falling back to daemon inject');
    }
    var parts = ['PATH', d, pts.length];
    for (var j = 0; j < pts.length; j++) {
        parts.push(pts[j][0], pts[j][1]);
    }
    var r = vdSendTextCmd(parts.join(' '));
    if (r.status === 3) {
        vdStopAndExit();
        return false;
    }
    return r.status === 0;
}

// ============================================================================
// 2. 基础工具函数
// ============================================================================
function hypot2(a, b) {
    return Math.sqrt(a * a + b * b);
}

function nowMs() {
    return Date.now();
}

function clamp(v, lo, hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

function wrap180(deg) {
    var d = ((deg + 540.0) % 360.0) - 180.0;
    return d;
}

function wrap360(deg) {
    var d = deg % 360.0;
    return d < 0 ? d + 360.0 : d;
}

function randRange(minVal, maxVal) {
    return minVal + Math.random() * (maxVal - minVal);
}

function containsAny(str, keywords) {
    if (!str) return false;
    for (var i = 0; i < keywords.length; i++) {
        if (str.indexOf(keywords[i]) !== -1) return true;
    }
    return false;
}

function safeRecycle(img) {
    if (!img) return;
    try {
        if (typeof img.isRecycled === 'function') {
            if (!img.isRecycled()) img.recycle();
        } else if (typeof img.recycle === 'function') {
            img.recycle();
        }
    } catch (e) {
        // ignore recycle race
    }
}

function releaseMats(mats) {
    if (!mats) return;
    for (var i = 0; i < mats.length; i++) {
        var m = mats[i];
        if (m) {
            try {
                m.release();
            } catch (e) {
                // ignore
            }
        }
    }
}

function allocJavaArray(javaType, len) {
    return java.lang.reflect.Array.newInstance(javaType, len);
}

function newMatchTimer() {
    var t = nowMs();
    return {
        startAt: t,
        phaseStartAt: t,
        phaseName: 'INIT',
        durations: {}
    };
}

function markPhase(name) {
    if (!RUNTIME.matchTimer) {
        RUNTIME.matchTimer = newMatchTimer();
    }
    var t = nowMs();
    var prev = RUNTIME.matchTimer.phaseName;
    if (prev && prev !== name) {
        var dt = t - RUNTIME.matchTimer.phaseStartAt;
        RUNTIME.matchTimer.durations[prev] = (RUNTIME.matchTimer.durations[prev] || 0) + dt;
    }
    RUNTIME.matchTimer.phaseName = name;
    RUNTIME.matchTimer.phaseStartAt = t;
}

function flushMatchTelemetry() {
    if (!RUNTIME.matchTimer) return;
    markPhase('DONE');
    var totalSec = ((nowMs() - RUNTIME.matchTimer.startAt) / 1000.0).toFixed(1);
    var d = RUNTIME.matchTimer.durations;
    var keys = ['MATCHING', 'SPAWN_ISLAND', 'MAP_PLAN', 'PLANE_WAIT', 'FLYING', 'DIVING', 'SETTLEMENT'];
    var parts = [];
    for (var i = 0; i < keys.length; i++) {
        var k = keys[i];
        if (d[k]) {
            parts.push(k + '=' + (d[k] / 1000.0).toFixed(1) + 's');
        }
    }
    STATS.matchCount++;
    log('[TELEMETRY] Match#' + STATS.matchCount + ' total=' + totalSec + 's | ' + parts.join(' ') +
        ' | score=' + STATS.totalLostScore + ' level=' + (STATS.currentLevel || '-'));
    RUNTIME.matchTimer = null;
}

// ============================================================================
// 3. 悬浮窗与日志（左下角安全窄条，绝不遮挡顶部指南针/开始/摇杆/结算）
// ============================================================================
function initFloaty() {
    if (!VD.active) {
        var xml =
            '<frame w="*" h="auto" gravity="left|center_vertical">' +
            '  <card w="auto" h="auto" cardCornerRadius="8dp" cardBackgroundColor="#99000000" contentPadding="6dp">' +
            '    <text id="statusText" w="auto" text="初始化中..." textSize="11sp" textColor="#FFFFFF" singleLine="true" />' +
            '  </card>' +
            '</frame>';

        try {
            RUNTIME.window = floaty.rawWindow(xml);
            RUNTIME.window.setTouchable(false);
            var fw = Math.round(SCREEN.W * 0.30);
            RUNTIME.window.setSize(fw, -2);
            var fx = Math.round(SCREEN.W * 0.01);
            var fy = Math.round(SCREEN.H * 0.92);
            RUNTIME.window.setPosition(fx, fy);
            log('[INIT] floaty ready at (' + fx + ',' + fy + ') w=' + fw);
        } catch (e) {
            log('[WARN] floaty init failed: ' + e);
            RUNTIME.window = null;
        }
    } else {
        RUNTIME.window = null;
        log('[INIT] virtual display mode: floaty skipped');
    }

    events.on('exit', function () {
        RUNTIME.exiting = true;
        stopSprintThread();
        if (RUNTIME.window) {
            try {
                RUNTIME.window.close();
            } catch (err) {
                // ignore
            }
            RUNTIME.window = null;
        }
    });
}

function tip(msg) {
    var prefix = '[' + STATS.totalLostScore + '][' + (STATS.currentLevel || '-') + '] ';
    var full = prefix + String(msg);
    if (full !== RUNTIME.lastTipText) {
        RUNTIME.lastTipText = full;
        if (RUNTIME.window) {
            ui.run(function () {
                try {
                    if (RUNTIME.window && RUNTIME.window.statusText) {
                        RUNTIME.window.statusText.setText(full);
                    }
                } catch (e) {
                    // ignore
                }
            });
        }
        if (VD.active) {
            vdSendStatus(full);
        }
        log(full);
    }
}

// ============================================================================
// 4. 持久化标定缓存（按真实横屏分辨率 ${W}x${H} 隔离，失败自动重寻）
// ============================================================================
function calibKey() {
    return 'profile_' + SCREEN.W + 'x' + SCREEN.H;
}

function findReferencePxPerDeg(targetW) {
    var refs = [
        { key: 'profile_3200x1440', w: 3200 },
        { key: 'profile_2400x1080', w: 2400 },
        { key: 'profile_1920x864', w: 1920 },
        { key: 'profile_1600x720', w: 1600 }
    ];
    for (var i = 0; i < refs.length; i++) {
        var r = refs[i];
        if (r.w <= targetW) continue;
        var rawRef = CALIB_STORE.get(r.key, null);
        if (rawRef && rawRef.camera && rawRef.camera.samples >= 10 &&
            rawRef.camera.turnSign === 1 && rawRef.camera.pxPerDeg > 0) {
            return {
                pxPerDeg: rawRef.camera.pxPerDeg * (targetW / r.w),
                refW: r.w
            };
        }
    }
    return null;
}

function loadCalib() {
    var raw = CALIB_STORE.get(calibKey(), null);
    if (raw && raw.version === CONFIG.CALIB_VERSION && raw.w === SCREEN.W && raw.h === SCREEN.H) {
        CALIB = raw;
        if (CALIB.camera && (CALIB.camera.turnSign !== 1 || !(CALIB.camera.pxPerDeg > 0))) {
            var oldSign = CALIB.camera.turnSign;
            var oldPx = CALIB.camera.pxPerDeg;
            var ref = findReferencePxPerDeg(SCREEN.W);
            CALIB.camera.turnSign = 1;
            CALIB.camera.samples = 0;
            CALIB.camera.pxPerDeg = ref ? ref.pxPerDeg : (SCREEN.W * CONFIG.DEFAULT_PX_PER_DEG_RATIO);
            saveCalib();
            log('[CALIB] healed poisoned ' + calibKey() + ' turnSign=' + oldSign + ' -> 1 pxPerDeg=' +
                oldPx + ' -> ' + CALIB.camera.pxPerDeg.toFixed(4) +
                (ref ? (' (ref ' + ref.refW + 'w)') : ' (default ratio)'));
        }
        log('[CALIB] loaded ' + calibKey() + ': ' + JSON.stringify({
            minimap: CALIB.minimap ? true : false,
            fullMap: CALIB.fullMap ? true : false,
            joystick: CALIB.joystick ? true : false,
            emoteBtn: CALIB.emoteBtn ? true : false,
            emoteTarget: CALIB.emoteTarget ? CALIB.emoteTarget.name : null,
            leaveBtn: CALIB.leaveBtn ? true : false,
            diveBtn: CALIB.diveBtn ? true : false,
            camera: CALIB.camera ? CALIB.camera : null
        }));
    } else {
        var initRef = findReferencePxPerDeg(SCREEN.W);
        var initPxPerDeg = initRef ? initRef.pxPerDeg : (SCREEN.W * CONFIG.DEFAULT_PX_PER_DEG_RATIO);
        CALIB = {
            version: CONFIG.CALIB_VERSION,
            w: SCREEN.W,
            h: SCREEN.H,
            minimap: null,
            fullMap: null,
            joystick: null,
            emoteBtn: null,
            emoteTarget: null,
            leaveBtn: null,
            diveBtn: null,
            camera: {
                pxPerDeg: initPxPerDeg,
                turnSign: 1,
                samples: 0
            },
            compass: {
                degPerPx: 0
            }
        };
        saveCalib();
        log('[CALIB] initialized fresh profile for ' + calibKey() +
            ' pxPerDeg=' + initPxPerDeg.toFixed(4) +
            (initRef ? (' (ref ' + initRef.refW + 'w)') : ' (default ratio)'));
    }
}

function saveCalib() {
    if (!CALIB) return;
    try {
        CALIB_STORE.put(calibKey(), CALIB);
    } catch (e) {
        log('[WARN] saveCalib failed: ' + e);
    }
}

// ============================================================================
// 5. 截屏、OpenCV 初始化与通道顺序自检 (RGBA vs BGRA)
// ============================================================================
function updateScreenDims(img) {
    if (!img) return;
    if (img.width > 0 && img.height > 0) {
        if (SCREEN.W !== img.width || SCREEN.H !== img.height) {
            SCREEN.W = img.width;
            SCREEN.H = img.height;
        }
    }
}

function safeCapture() {
    if (VD.active) {
        for (var vAttempt = 0; vAttempt < 3; vAttempt++) {
            var vImg = vdGrabFrame();
            if (vImg && vImg.width > 0 && vImg.height > 0) {
                updateScreenDims(vImg);
                return vImg;
            }
            if (VD.exited || RUNTIME.exiting) return null;
            sleep(120);
        }
        return null;
    }
    for (var attempt = 0; attempt < 3; attempt++) {
        try {
            var img = images.captureScreen();
            if (img && img.width > 0 && img.height > 0) {
                updateScreenDims(img);
                return img;
            }
        } catch (e) {
            log('[WARN] captureScreen attempt ' + (attempt + 1) + ' failed: ' + e);
        }
        sleep(120);
    }
    return null;
}

function detectMatChannelOrder(img) {
    var mat = img.mat;
    var ch = mat.channels();
    if (ch < 3) {
        MAT_IS_RGBA = true;
        return;
    }
    var w = img.width;
    var h = img.height;
    var rgbaVotes = 0;
    var bgraVotes = 0;
    for (var gy = 1; gy <= 5; gy++) {
        for (var gx = 1; gx <= 7; gx++) {
            var px = Math.floor((w * gx) / 8);
            var py = Math.floor((h * gy) / 6);
            var c = images.pixel(img, px, py);
            var r = colors.red(c);
            var b = colors.blue(c);
            if (Math.abs(r - b) < 25) continue;
            var arr = mat.get(py, px);
            if (!arr || arr.length < 3) continue;
            var dRgba = Math.abs(arr[0] - r) + Math.abs(arr[2] - b);
            var dBgra = Math.abs(arr[0] - b) + Math.abs(arr[2] - r);
            if (dRgba < dBgra) rgbaVotes++;
            else if (dBgra < dRgba) bgraVotes++;
        }
    }
    MAT_IS_RGBA = (rgbaVotes >= bgraVotes);
    log('[INIT] mat channels=' + ch + ' order=' + (MAT_IS_RGBA ? 'RGBA' : 'BGRA') +
        ' (votes rgba=' + rgbaVotes + ', bgra=' + bgraVotes + ')');
}

function cvtSourceMatToBgr(srcMat, dstBgr) {
    var ch = srcMat.channels();
    if (ch === 4) {
        CV.Imgproc.cvtColor(srcMat, dstBgr, MAT_IS_RGBA ? CV.Imgproc.COLOR_RGBA2BGR : CV.Imgproc.COLOR_BGRA2BGR);
    } else if (ch === 3) {
        if (MAT_IS_RGBA) {
            CV.Imgproc.cvtColor(srcMat, dstBgr, CV.Imgproc.COLOR_RGB2BGR);
        } else {
            srcMat.copyTo(dstBgr);
        }
    } else {
        CV.Imgproc.cvtColor(srcMat, dstBgr, CV.Imgproc.COLOR_GRAY2BGR);
    }
}

function initOpenCvAndCapture() {
    if (!VD.active) {
        auto.waitFor();
        var ok = false;
        try {
            ok = images.requestScreenCapture();
        } catch (e) {
            log('[WARN] requestScreenCapture first try: ' + e);
        }
        if (!ok) {
            sleep(400);
            images.requestScreenCapture();
        }
    } else {
        log('[INIT] virtual display mode: requestScreenCapture skipped');
    }

    var t0 = nowMs();
    if (typeof images.initOpenCvIfNeeded === 'function') {
        images.initOpenCvIfNeeded();
    }
    CV = {
        Mat: org.opencv.core.Mat,
        Core: org.opencv.core.Core,
        Imgproc: org.opencv.imgproc.Imgproc,
        Scalar: org.opencv.core.Scalar,
        Size: org.opencv.core.Size,
        Rect: org.opencv.core.Rect,
        Point: org.opencv.core.Point,
        CvType: org.opencv.core.CvType,
        ArrayList: java.util.ArrayList
    };
    log('[INIT] opencv ready (' + (nowMs() - t0) + 'ms)');
}

function initScreenProfile() {
    // 等待回到游戏横屏 (W > H)
    var deadline = nowMs() + 5000;
    var firstImg = null;
    while (nowMs() < deadline) {
        var cand = safeCapture();
        if (cand) {
            if (cand.width > cand.height) {
                firstImg = cand;
                break;
            }
            safeRecycle(cand);
        }
        sleep(250);
    }
    if (!firstImg) {
        firstImg = safeCapture();
    }
    if (!firstImg) {
        throw new Error('首次截屏失败，请检查录屏权限');
    }
    try {
        detectMatChannelOrder(firstImg);
        log('[INIT] screen=' + SCREEN.W + 'x' + SCREEN.H);
    } finally {
        safeRecycle(firstImg);
    }
    loadCalib();
}

// ============================================================================
// 6. 单引擎 RapidOCR (plugin.rapidocr.ppocrv6 / HyperOS 前台预热 + 20s 保活)
// ============================================================================
function createTinyBlankImage() {
    var m = new CV.Mat(64, 64, CV.CvType.CV_8UC4, new CV.Scalar(255, 255, 255, 255));
    try {
        return images.matToImage(m);
    } finally {
        m.release();
    }
}

function initOcrEngines() {
    // HyperOS + Game Turbo 下：若游戏在前台且 OCR 插件已空闲解绑，后台 bindService 会阻塞 60s。
    // 启动时短暂切至 AutoJS6 前台用 64x64 小图预热 RapidOCR (~0.5s)，随即切回和平精英！
    var selfPkg = '';
    var origPkg = '';
    try {
        selfPkg = String(context.getPackageName() || '');
        origPkg = String(currentPackage() || '');
    } catch (e) {
        // ignore
    }

    var switchedForWarmup = false;
    if (!VD.active && selfPkg && origPkg !== selfPkg) {
        try {
            log('[INIT] foregrounding AutoJS6 briefly for HyperOS RapidOCR warmup (from ' + origPkg + ')');
            app.launchPackage(selfPkg);
            sleep(450);
            switchedForWarmup = true;
        } catch (e2) {
            log('[WARN] foreground AutoJS6 failed: ' + e2);
        }
    }

    var tiny = null;
    try {
        tiny = createTinyBlankImage();
        var t0 = nowMs();
        if (typeof ocr !== 'undefined' && ocr && ocr.rapid && typeof ocr.rapid.detect === 'function') {
            try {
                ocr.rapid.detect(tiny, { maxSideLen: 320 });
                OCR_CTX.useRapid = true;
                OCR_CTX.lastCallAt = nowMs();
                log('[INIT] ocr.rapid ready (' + (nowMs() - t0) + 'ms)');
            } catch (eR) {
                OCR_CTX.useRapid = false;
                log('[WARN] ocr.rapid unavailable, fallback to default ocr: ' + eR);
            }
        }
        if (!OCR_CTX.useRapid && typeof ocr !== 'undefined' && ocr && typeof ocr.detect === 'function') {
            var t1 = nowMs();
            try {
                ocr.detect(tiny);
                OCR_CTX.lastCallAt = nowMs();
                log('[INIT] default ocr ready (' + (nowMs() - t1) + 'ms)');
            } catch (eD) {
                log('[WARN] default ocr warmup error: ' + eD);
            }
        }
    } finally {
        safeRecycle(tiny);
    }

    log('[INIT] ocr engine=' + (OCR_CTX.useRapid ? 'rapid' : 'default'));

    if (!VD.active && (switchedForWarmup || (selfPkg && origPkg === selfPkg))) {
        var targetPkg = (origPkg && origPkg !== selfPkg) ? origPkg : CONFIG.PUBGM_PKG;
        try {
            if (targetPkg === CONFIG.PUBGM_PKG && !app.getAppName(targetPkg)) {
                log('[WARN] PUBGM package not installed: ' + targetPkg);
            } else {
                app.launchPackage(targetPkg);
                var waitUntil = nowMs() + 3000;
                while (nowMs() < waitUntil) {
                    if (currentPackage() === targetPkg) break;
                    sleep(150);
                }
                sleep(450);
            }
        } catch (e3) {
            log('[WARN] return to ' + targetPkg + ' failed: ' + e3);
        }
    }
}

function clampRegion(region, imgW, imgH) {
    if (!region || region.length < 4) {
        return [0, 0, imgW, imgH];
    }
    var x = clamp(Math.floor(region[0]), 0, Math.max(0, imgW - 4));
    var y = clamp(Math.floor(region[1]), 0, Math.max(0, imgH - 4));
    var w = clamp(Math.floor(region[2]), 4, imgW - x);
    var h = clamp(Math.floor(region[3]), 4, imgH - y);
    return [x, y, w, h];
}

function normRegion(nx, ny, nw, nh) {
    return clampRegion([
        Math.round(SCREEN.W * nx),
        Math.round(SCREEN.H * ny),
        Math.round(SCREEN.W * nw),
        Math.round(SCREEN.H * nh)
    ], SCREEN.W, SCREEN.H);
}

function detectText(img, opts) {
    if (!img) return [];
    opts = opts || {};
    var region = opts.region ? clampRegion(opts.region, img.width, img.height) : null;
    var raw = null;
    var reqMaxSide = opts.maxSideLen || 640;
    var useUpscale = !!(opts.upscaleForLowRes && region && SCREEN.H > 0 && SCREEN.H < 1100 &&
        Math.max(region[2], region[3]) < reqMaxSide);
    var clipImg = null;
    var upImg = null;
    var scaleX = 1.0;
    var scaleY = 1.0;

    try {
        if (useUpscale && OCR_CTX.useRapid) {
            try {
                if (typeof images.clip === 'function' && typeof images.scale === 'function') {
                    clipImg = images.clip(img, region[0], region[1], region[2], region[3]);
                    upImg = images.scale(clipImg, 2, 2);
                } else {
                    var subU = img.mat.submat(new CV.Rect(region[0], region[1], region[2], region[3]));
                    var dstU = new CV.Mat();
                    try {
                        CV.Imgproc.resize(subU, dstU, new CV.Size(region[2] * 2, region[3] * 2), 0, 0, CV.Imgproc.INTER_CUBIC);
                        upImg = images.matToImage(dstU);
                    } finally {
                        releaseMats([dstU, subU]);
                    }
                }
                if (upImg && upImg.width > 0 && upImg.height > 0) {
                    scaleX = upImg.width / region[2];
                    scaleY = upImg.height / region[3];
                    var uMaxSide = Math.max(opts.maxSideLen || 960, upImg.width, upImg.height);
                    raw = ocr.rapid.detect(upImg, { maxSideLen: uMaxSide });
                } else {
                    useUpscale = false;
                }
            } catch (eUp) {
                log('[WARN] upscaleForLowRes fallback: ' + eUp);
                useUpscale = false;
            }
        }
        if (!useUpscale || raw === null) {
            if (OCR_CTX.useRapid) {
                var rOpts = { maxSideLen: opts.maxSideLen || 640 };
                if (region) rOpts.region = region;
                raw = ocr.rapid.detect(img, rOpts);
            } else {
                raw = region ? ocr.detect(img, { region: region }) : ocr.detect(img);
            }
        }
        OCR_CTX.lastCallAt = nowMs();
        OCR_CTX.consecutiveErrors = 0;
    } catch (e) {
        OCR_CTX.consecutiveErrors++;
        log('[WARN] detectText error (' + OCR_CTX.consecutiveErrors + '): ' + e);
        if (OCR_CTX.consecutiveErrors >= 3) {
            OCR_CTX.consecutiveErrors = 0;
            log('[WARN] consecutive OCR errors >= 3, requesting wake/warmup');
            if (VD.active) {
                try { vdSendTextCmd('WAKE_OCR'); } catch (eWake) {}
            }
            var wTiny = null;
            try {
                wTiny = createTinyBlankImage();
                if (wTiny) {
                    if (OCR_CTX.useRapid) {
                        ocr.rapid.detect(wTiny, { maxSideLen: 64 });
                    } else if (typeof ocr !== 'undefined' && ocr && typeof ocr.detect === 'function') {
                        ocr.detect(wTiny);
                    }
                    OCR_CTX.lastCallAt = nowMs();
                }
            } catch (eWarm) {
                log('[WARN] OCR recovery warmup failed: ' + eWarm);
            } finally {
                safeRecycle(wTiny);
            }
        }
        return [];
    } finally {
        safeRecycle(upImg);
        safeRecycle(clipImg);
    }

    if (!raw || !raw.length) return [];
    var isFullFrame = (SCREEN.W > 0 && SCREEN.H > 0 && img.width === SCREEN.W && img.height === SCREEN.H);
    var floatyMaxX = SCREEN.W * 0.34;
    var floatyMinY = SCREEN.H * 0.88;
    var out = [];
    for (var i = 0; i < raw.length; i++) {
        var item = raw[i];
        var lbl = String(item.label || item.text || '').trim();
        if (!lbl) continue;
        // 全局过滤脚本自身悬浮窗文本（含 "][" 或坐标落于左下角悬浮窗窄条内），防自点套娃 (#57)
        if (lbl.indexOf('][') !== -1) continue;
        var b = item.bounds || null;
        if (useUpscale && b && region) {
            b = {
                left: region[0] + Math.round(b.left / scaleX),
                top: region[1] + Math.round(b.top / scaleY),
                right: region[0] + Math.round(b.right / scaleX),
                bottom: region[1] + Math.round(b.bottom / scaleY)
            };
        }
        if (isFullFrame && b) {
            var cx = (b.left + b.right) * 0.5;
            var cy = (b.top + b.bottom) * 0.5;
            if (cx < floatyMaxX && cy > floatyMinY) continue;
        }
        out.push({
            label: lbl,
            bounds: b,
            confidence: typeof item.confidence === 'number' ? item.confidence : 1.0
        });
    }
    return out;
}

function maybeKeepOcrAlive(img) {
    if (!img) return;
    if (nowMs() - OCR_CTX.lastCallAt < CONFIG.OCR_KEEPALIVE_MS) return;
    detectText(img, {
        region: [0, 0, Math.min(64, img.width), Math.min(64, img.height)],
        maxSideLen: 160
    });
}

function findMatch(results, pattern, opts) {
    if (!results || !results.length) return null;
    opts = opts || {};
    var exact = !!opts.exact;
    var reverse = !!opts.reverse;
    var isRegex = (pattern instanceof RegExp);
    var terms = null;
    if (!isRegex) {
        var s = String(pattern);
        terms = s.indexOf('|') !== -1 ? s.split('|') : [s];
    }

    var start = reverse ? results.length - 1 : 0;
    var end = reverse ? -1 : results.length;
    var step = reverse ? -1 : 1;

    var best = null;
    for (var i = start; i !== end; i += step) {
        var item = results[i];
        var lbl = item.label;
        var matched = false;
        if (isRegex) {
            matched = pattern.test(lbl);
        } else {
            for (var j = 0; j < terms.length; j++) {
                var t = terms[j];
                if (exact ? (lbl === t) : (lbl.indexOf(t) !== -1)) {
                    matched = true;
                    break;
                }
            }
        }
        if (matched) {
            if (!best ||
                item.confidence > best.confidence ||
                (item.confidence === best.confidence && item.label.length > best.label.length)) {
                best = item;
            }
        }
    }
    return best;
}

function clickPoint(x, y, opts) {
    opts = opts || {};
    var maxOffset = (typeof opts.maxOffset === 'number') ? opts.maxOffset : 6;
    var clickTime = (typeof opts.clickTime === 'number') ? opts.clickTime : 65;
    var cx = clamp(Math.round(x + randRange(-maxOffset, maxOffset)), 2, SCREEN.W - 2);
    var cy = clamp(Math.round(y + randRange(-maxOffset, maxOffset)), 2, SCREEN.H - 2);
    doPress(cx, cy, clickTime);
    return { x: cx, y: cy };
}

function clickMatch(match, opts) {
    if (!match || !match.bounds) return false;
    opts = opts || {};
    var b = match.bounds;
    var cx = (b.left + b.right) * 0.5;
    var cy = (b.top + b.bottom) * 0.5;
    var halfW = Math.max(1, (b.right - b.left) * 0.25);
    var halfH = Math.max(1, (b.bottom - b.top) * 0.25);
    var maxOff = (typeof opts.maxOffset === 'number') ? opts.maxOffset : 6;
    var ox = Math.min(maxOff, halfW);
    var oy = Math.min(maxOff, halfH);
    var tx = clamp(Math.round(cx + randRange(-ox, ox)), 2, SCREEN.W - 2);
    var ty = clamp(Math.round(cy + randRange(-oy, oy)), 2, SCREEN.H - 2);
    var clickTime = (typeof opts.clickTime === 'number') ? opts.clickTime : 65;
    doPress(tx, ty, clickTime);
    return true;
}

function clickNormalized(nx, ny, opts) {
    return clickPoint(SCREEN.W * nx, SCREEN.H * ny, opts);
}

// ============================================================================
// 7. 痛点 1：布局无关小地图自动定位 + 左摇杆自发现 + 指南针闭环转向
// ============================================================================
function detectMinimapCandidates(img) {
    var t0 = nowMs();
    var W = img.width;
    var H = img.height;
    var scale = CONFIG.HUD_SCAN_H / H;
    var sw = Math.round(W * scale);
    var sh = CONFIG.HUD_SCAN_H;
    var searchH = Math.floor(sh * 0.45);

    var small = new CV.Mat();
    var roiMat = null;
    var bgr = new CV.Mat();
    var gray = new CV.Mat();
    var hsv = new CV.Mat();
    var gxMat = new CV.Mat();
    var gyMat = new CV.Mat();

    try {
        CV.Imgproc.resize(img.mat, small, new CV.Size(sw, sh), 0, 0, CV.Imgproc.INTER_AREA);
        roiMat = small.submat(new CV.Rect(0, 0, sw, searchH));
        cvtSourceMatToBgr(roiMat, bgr);
        CV.Imgproc.cvtColor(bgr, gray, CV.Imgproc.COLOR_BGR2GRAY);
        CV.Imgproc.cvtColor(bgr, hsv, CV.Imgproc.COLOR_BGR2HSV);
        CV.Imgproc.Sobel(gray, gxMat, CV.CvType.CV_32F, 1, 0, 3);
        CV.Imgproc.Sobel(gray, gyMat, CV.CvType.CV_32F, 0, 1, 3);

        var nPix = sw * searchH;
        var grayBytes = allocJavaArray(java.lang.Byte.TYPE, nPix);
        var hsvBytes = allocJavaArray(java.lang.Byte.TYPE, nPix * 3);
        var gxFloats = allocJavaArray(java.lang.Float.TYPE, nPix);
        var gyFloats = allocJavaArray(java.lang.Float.TYPE, nPix);
        gray.get(0, 0, grayBytes);
        hsv.get(0, 0, hsvBytes);
        gxMat.get(0, 0, gxFloats);
        gyMat.get(0, 0, gyFloats);

        var stride = sw + 1;
        var iiLen = (searchH + 1) * stride;
        var intMag = allocJavaArray(java.lang.Double.TYPE, iiLen);
        var intGray = allocJavaArray(java.lang.Double.TYPE, iiLen);
        var intGray2 = allocJavaArray(java.lang.Double.TYPE, iiLen);
        var intSv = allocJavaArray(java.lang.Double.TYPE, iiLen);
        var intSh = allocJavaArray(java.lang.Double.TYPE, iiLen);

        for (var y = 0; y < searchH; y++) {
            var rowOff = y * sw;
            var iiRow = (y + 1) * stride;
            var iiPrev = y * stride;
            var sumMag = 0.0;
            var sumG = 0.0;
            var sumG2 = 0.0;
            var sumSv = 0.0;
            var sumSh = 0.0;
            for (var x = 0; x < sw; x++) {
                var idx = rowOff + x;
                var gVal = grayBytes[idx] & 0xFF;
                var gx = gxFloats[idx];
                var gy = gyFloats[idx];
                var ax = gx < 0 ? -gx : gx;
                var ay = gy < 0 ? -gy : gy;
                sumMag += Math.sqrt(gx * gx + gy * gy);
                sumG += gVal;
                sumG2 += gVal * gVal;
                if (ax > 45.0) sumSv += 1.0;
                if (ay > 45.0) sumSh += 1.0;

                var cIdx = iiRow + x + 1;
                var pIdx = iiPrev + x + 1;
                intMag[cIdx] = intMag[pIdx] + sumMag;
                intGray[cIdx] = intGray[pIdx] + sumG;
                intGray2[cIdx] = intGray2[pIdx] + sumG2;
                intSv[cIdx] = intSv[pIdx] + sumSv;
                intSh[cIdx] = intSh[pIdx] + sumSh;
            }
        }

        var boxSum = function (ii, x1, y1, x2, y2) {
            return ii[y2 * stride + x2] - ii[y1 * stride + x2] - ii[y2 * stride + x1] + ii[y1 * stride + x1];
        };

        var candidates = [];
        var minX = Math.floor(sw * 0.02);
        var maxYCap = Math.floor(sh * 0.22);

        for (var s = 54; s < 102; s += 4) {
            var maxY = Math.min(searchH - s - 10, maxYCap);
            var maxX = sw - s - minX;
            var innerArea = (s - 8) * (s - 8);
            var area = s * s;

            for (var cy = 0; cy < maxY; cy += 3) {
                for (var cx = minX; cx < maxX; cx += 4) {
                    var cxNorm = (cx + s * 0.5) / sw;
                    if (cxNorm > 0.32 && cxNorm < 0.68 && cy < sh * 0.25) {
                        continue;
                    }

                    var leftEdge = boxSum(intSv, Math.max(0, cx - 1), cy + 4, Math.min(sw, cx + 2), cy + s - 4) / (3.0 * (s - 8));
                    if (leftEdge < 0.28) continue;
                    var rightEdge = boxSum(intSv, Math.max(0, cx + s - 2), cy + 4, Math.min(sw, cx + s + 1), cy + s - 4) / (3.0 * (s - 8));
                    if (rightEdge < 0.28) continue;
                    var botEdge = boxSum(intSh, cx + 4, Math.max(0, cy + s - 2), cx + s - 4, Math.min(searchH, cy + s + 2)) / (4.0 * (s - 8));
                    if (botEdge < 0.25) continue;

                    var meanMag = boxSum(intMag, cx + 4, cy + 4, cx + s - 4, cy + s - 4) / innerArea;
                    if (meanMag < 30.0) continue;
                    var meanG = boxSum(intGray, cx, cy, cx + s, cy + s) / area;
                    var varG = boxSum(intGray2, cx, cy, cx + s, cy + s) / area - meanG * meanG;
                    var stdG = Math.sqrt(varG > 0 ? varG : 0);
                    if (stdG < 22.0) continue;

                    var borderScore = (Math.min(leftEdge, 0.9) + Math.min(rightEdge, 0.9) + Math.min(botEdge, 0.9)) / 3.0;

                    // 底部信号区深色倒计时横条 + 左侧红/橙警示三角
                    var barY1 = cy + s + 1;
                    var barY2 = Math.min(searchH, cy + s + Math.max(8, Math.floor(s * 0.18)));
                    var barH = barY2 - barY1;
                    var barDarkScore = 0.0;
                    var warnIconScore = 0.0;
                    if (barH >= 6) {
                        var darkCnt = 0;
                        var barTotal = barH * s;
                        var leftW = Math.max(6, Math.floor(s / 4));
                        var redCnt = 0;
                        var leftTotal = barH * leftW;
                        for (var by = barY1; by < barY2; by++) {
                            var bRow = by * sw;
                            for (var bx = cx; bx < cx + s; bx++) {
                                var pIdx2 = bRow + bx;
                                if ((grayBytes[pIdx2] & 0xFF) < 75) darkCnt++;
                                if (bx < cx + leftW) {
                                    var hOff = pIdx2 * 3;
                                    var hVal = hsvBytes[hOff] & 0xFF;
                                    var sVal = hsvBytes[hOff + 1] & 0xFF;
                                    var vVal = hsvBytes[hOff + 2] & 0xFF;
                                    if ((hVal < 18 || hVal > 165) && sVal > 110 && vVal > 100) {
                                        redCnt++;
                                    }
                                }
                            }
                        }
                        barDarkScore = darkCnt / barTotal;
                        if (redCnt / leftTotal > 0.04) warnIconScore = 1.0;
                    }

                    // 左右边界内外亮度跳变
                    var pad = 4;
                    var innerL = boxSum(intGray, cx + 1, cy + 4, cx + 1 + pad, cy + s - 4) / (pad * (s - 8));
                    var outerL = (cx >= pad) ? (boxSum(intGray, cx - pad, cy + 4, cx, cy + s - 4) / (pad * (s - 8))) : innerL;
                    var innerR = boxSum(intGray, cx + s - 1 - pad, cy + 4, cx + s - 1, cy + s - 4) / (pad * (s - 8));
                    var outerR = (cx + s + pad <= sw) ? (boxSum(intGray, cx + s, cy + 4, cx + s + pad, cy + s - 4) / (pad * (s - 8))) : innerR;
                    var jumpScore = Math.min(1.0, (Math.abs(innerL - outerL) + Math.abs(innerR - outerR)) / 80.0);

                    // 底边蓝色缩圈进度细条
                    var eY1 = Math.max(0, cy + s - 4);
                    var eY2 = Math.min(searchH, cy + s + 2);
                    var blueCnt = 0;
                    var edgeTotal = Math.max(1, (eY2 - eY1) * (s - 4));
                    for (var ey = eY1; ey < eY2; ey++) {
                        var eRow = ey * sw;
                        for (var ex = cx + 2; ex < cx + s - 2; ex++) {
                            var ho = (eRow + ex) * 3;
                            var hv = hsvBytes[ho] & 0xFF;
                            var sv = hsvBytes[ho + 1] & 0xFF;
                            if (hv >= 90 && hv <= 130 && sv > 60) blueCnt++;
                        }
                    }
                    var blueBarScore = Math.min(1.0, (blueCnt / edgeTotal) * 3.0);

                    var score =
                        2.6 * borderScore +
                        1.0 * Math.min(1.0, meanMag / 90.0) +
                        0.7 * Math.min(1.0, stdG / 60.0) +
                        1.2 * barDarkScore +
                        0.8 * warnIconScore +
                        0.6 * blueBarScore +
                        0.5 * jumpScore +
                        (cy <= 10 ? 0.35 : 0.0);

                    candidates.push({
                        bbox: [
                            Math.round(cx / scale),
                            Math.round(cy / scale),
                            Math.round(s / scale),
                            Math.round(s / scale)
                        ],
                        score: score
                    });
                }
            }
        }

        candidates.sort(function (a, b) { return b.score - a.score; });

        var kept = [];
        for (var i = 0; i < candidates.length; i++) {
            var c = candidates[i];
            var x1 = c.bbox[0], y1 = c.bbox[1], w1 = c.bbox[2], h1 = c.bbox[3];
            var overlap = false;
            for (var k = 0; k < kept.length; k++) {
                var kb = kept[k].bbox;
                var ix1 = Math.max(x1, kb[0]);
                var iy1 = Math.max(y1, kb[1]);
                var ix2 = Math.min(x1 + w1, kb[0] + kb[2]);
                var iy2 = Math.min(y1 + h1, kb[1] + kb[3]);
                var inter = Math.max(0, ix2 - ix1) * Math.max(0, iy2 - iy1);
                var union = w1 * h1 + kb[2] * kb[3] - inter;
                if (union > 0 && (inter / union) > 0.25) {
                    overlap = true;
                    break;
                }
            }
            if (!overlap) {
                kept.push(c);
                if (kept.length >= 3) break;
            }
        }

        log('[CV] minimap scan ' + (nowMs() - t0) + 'ms, cands=' + kept.length +
            (kept.length ? (' top1=' + JSON.stringify(kept[0].bbox) + ' score=' + kept[0].score.toFixed(2)) : ''));
        return kept;
    } finally {
        releaseMats([gyMat, gxMat, hsv, gray, bgr, roiMat, small]);
    }
}

function detectFullMapMarkers(img) {
    if (!img) return { matched: false, labels: [] };
    var primaryRoi = normRegion(0.42, 0.88, 0.54, 0.12);
    var res = detectText(img, { region: primaryRoi, maxSideLen: 1280 });
    var singleMark = findMatch(res, '单点标记|单点标');
    var delMark = findMatch(res, '删除标记|删除标');
    var selfMark = findMatch(res, '自身标记|自身标');

    if (!singleMark && !delMark && !selfMark) {
        var leftRoi = normRegion(0.14, 0.88, 0.48, 0.12);
        var leftRes = detectText(img, { region: leftRoi, maxSideLen: 1280 });
        for (var li = 0; li < leftRes.length; li++) {
            res.push(leftRes[li]);
        }
        singleMark = findMatch(res, '单点标记|单点标');
        delMark = findMatch(res, '删除标记|删除标');
        selfMark = findMatch(res, '自身标记|自身标');
    }

    var labels = [];
    for (var i = 0; i < res.length; i++) {
        if (res[i] && res[i].label) labels.push(res[i].label);
    }

    var H = img.height || SCREEN.H;
    var minRoiX = 0;
    var maxRoiX = img.width || SCREEN.W;
    var hasBound = false;
    var anchorXs = [];

    if (singleMark && singleMark.bounds) {
        hasBound = true;
        minRoiX = Math.max(minRoiX, singleMark.bounds.left - H * 0.16);
        maxRoiX = Math.min(maxRoiX, singleMark.bounds.left + H * 0.03);
        anchorXs.push((singleMark.bounds.left + singleMark.bounds.right) * 0.5);
    }
    if (delMark && delMark.bounds) {
        hasBound = true;
        minRoiX = Math.max(minRoiX, delMark.bounds.left - H * 0.78);
        maxRoiX = Math.min(maxRoiX, delMark.bounds.left - H * 0.25);
        anchorXs.push((delMark.bounds.left + delMark.bounds.right) * 0.5);
    }
    if (selfMark && selfMark.bounds) {
        hasBound = true;
        minRoiX = Math.max(minRoiX, selfMark.bounds.right - H * 1.02);
        maxRoiX = Math.min(maxRoiX, selfMark.bounds.right - H * 0.65);
        anchorXs.push((selfMark.bounds.left + selfMark.bounds.right) * 0.5);
    }

    var xRange = (hasBound && minRoiX <= maxRoiX) ? [minRoiX, maxRoiX] : null;
    return {
        matched: !!(singleMark || delMark || selfMark),
        singleMark: singleMark,
        delMark: delMark,
        selfMark: selfMark,
        labels: labels,
        xRange: xRange,
        anchorXs: anchorXs
    };
}

function locateFullMapRoi(img, markerHint) {
    var W = img.width;
    var H = img.height;
    var fallbackS = H;
    var fx = Math.floor((W - fallbackS) / 2);
    var defaultCloseX = Math.min(W - 32, fx + fallbackS + Math.round(fallbackS * 0.055));
    var defaultCloseY = Math.round(fallbackS * 0.055);

    var markers = markerHint || detectFullMapMarkers(img);
    if (!markers || !markers.matched) {
        return {
            roi: [fx, 0, fallbackS, fallbackS],
            closePt: [defaultCloseX, defaultCloseY],
            score: 0,
            isFullMap: false,
            markers: markers
        };
    }

    var scale = CONFIG.HUD_SCAN_H / H;
    var sw = Math.round(W * scale);
    var sh = CONFIG.HUD_SCAN_H;

    var small = new CV.Mat();
    var bgr = new CV.Mat();
    var gray = new CV.Mat();
    var hsv = new CV.Mat();
    var gxMat = new CV.Mat();

    try {
        CV.Imgproc.resize(img.mat, small, new CV.Size(sw, sh), 0, 0, CV.Imgproc.INTER_AREA);
        cvtSourceMatToBgr(small, bgr);
        CV.Imgproc.cvtColor(bgr, gray, CV.Imgproc.COLOR_BGR2GRAY);
        CV.Imgproc.cvtColor(bgr, hsv, CV.Imgproc.COLOR_BGR2HSV);
        CV.Imgproc.Sobel(gray, gxMat, CV.CvType.CV_32F, 1, 0, 3);

        var nPix = sw * sh;
        var gxFloats = allocJavaArray(java.lang.Float.TYPE, nPix);
        var hsvBytes = allocJavaArray(java.lang.Byte.TYPE, nPix * 3);
        gxMat.get(0, 0, gxFloats);
        hsv.get(0, 0, hsvBytes);

        var yStart = Math.floor(sh * 0.08);
        var yEnd = Math.floor(sh * 0.92);
        var ySpan = Math.max(1, yEnd - yStart);

        var colVEdge = new Array(sw);
        var colMeanV = new Array(sw);
        var colBlue = new Array(sw);

        for (var x = 0; x < sw; x++) {
            var eCnt = 0;
            var vSum = 0;
            var bCnt = 0;
            for (var y = 0; y < sh; y++) {
                var idx = y * sw + x;
                var ho = idx * 3;
                var hv = hsvBytes[ho] & 0xFF;
                var sv = hsvBytes[ho + 1] & 0xFF;
                var vv = hsvBytes[ho + 2] & 0xFF;
                if (hv >= 80 && hv <= 135 && sv >= 25) bCnt++;
                if (y >= yStart && y < yEnd) {
                    var gxv = gxFloats[idx];
                    if (gxv > 20.0 || gxv < -20.0) eCnt++;
                    vSum += vv;
                }
            }
            colVEdge[x] = eCnt / ySpan;
            colMeanV[x] = vSum / ySpan;
            colBlue[x] = bCnt / sh;
        }

        // 前缀和加速列均值计算
        var pV = new Array(sw + 1);
        var pB = new Array(sw + 1);
        pV[0] = 0;
        pB[0] = 0;
        for (var c = 0; c < sw; c++) {
            pV[c + 1] = pV[c] + colMeanV[c];
            pB[c + 1] = pB[c] + colBlue[c];
        }

        var meanSlice = function (prefix, a, b) {
            var a2 = clamp(a, 0, sw);
            var b2 = clamp(b, a2 + 1, sw);
            return (prefix[b2] - prefix[a2]) / (b2 - a2);
        };

        var maxEdge = function (a, b) {
            var a2 = clamp(a, 0, sw - 1);
            var b2 = clamp(b, a2 + 1, sw);
            var m = 0;
            for (var k = a2; k < b2; k++) {
                if (colVEdge[k] > m) m = colVEdge[k];
            }
            return m;
        };

        var sizes = [sh, Math.floor(sh * 0.96), Math.floor(sh * 0.92)];
        var best = null;
        var baseMinX = Math.floor(sw * 0.04);
        var padR = Math.floor(sw * 0.02);
        var rangeMinX = markers.xRange ? Math.max(baseMinX, Math.floor(markers.xRange[0] * scale)) : baseMinX;
        var rangeMaxX = markers.xRange ? Math.ceil(markers.xRange[1] * scale) : sw;

        for (var si = 0; si < sizes.length; si++) {
            var s = sizes[si];
            var sy = Math.floor((sh - s) / 2);
            var minX = rangeMinX;
            var maxX = Math.min(sw - s - padR, rangeMaxX);
            if (minX > maxX) continue;
            for (var sx = minX; sx <= maxX; sx += 3) {
                var roiLeft = sx / scale;
                var roiRight = (sx + s) / scale;
                if (!markers.xRange && markers.anchorXs && markers.anchorXs.length) {
                    var allInside = true;
                    for (var ai = 0; ai < markers.anchorXs.length; ai++) {
                        if (markers.anchorXs[ai] < roiLeft || markers.anchorXs[ai] > roiRight) {
                            allInside = false;
                            break;
                        }
                    }
                    if (!allInside) continue;
                }

                var seaRatio = meanSlice(pB, sx, sx + s);
                if (seaRatio < 0.05 || seaRatio > 0.92) continue;
                var edgeL = maxEdge(sx - 2, sx + 3);
                var edgeR = maxEdge(sx + s - 2, sx + s + 3);
                var inV = meanSlice(pV, sx + 6, sx + s - 6);
                var outR = meanSlice(pV, Math.min(sw - 1, sx + s + 2), Math.min(sw, sx + s + 25));
                var edgeBonus = (edgeL >= 0.60 && edgeR >= 0.40) ? 1.5 : 0.0;
                var score =
                    2.2 * (edgeL + edgeR) +
                    0.015 * clamp(inV - outR, -20.0, 80.0) +
                    0.8 * Math.min(0.5, seaRatio) +
                    (s === sh ? 0.35 : 0.0) +
                    edgeBonus;

                if (!best || score > best.score) {
                    best = {
                        score: score,
                        edgeL: edgeL,
                        edgeR: edgeR,
                        seaRatio: seaRatio,
                        roi: [
                            Math.round(roiLeft),
                            Math.round(sy / scale),
                            Math.round(s / scale),
                            Math.round(s / scale)
                        ]
                    };
                }
            }
        }

        if (!best) {
            return {
                roi: [fx, 0, fallbackS, fallbackS],
                closePt: [defaultCloseX, defaultCloseY],
                score: 0,
                isFullMap: false,
                markers: markers
            };
        }

        var r = best.roi;
        var closeX = Math.min(W - 32, r[0] + r[2] + Math.round(r[2] * 0.055));
        var closeY = r[1] + Math.round(r[2] * 0.055);
        return {
            roi: r,
            closePt: [closeX, closeY],
            score: best.score,
            seaRatio: best.seaRatio,
            isFullMap: true,
            markers: markers
        };
    } finally {
        releaseMats([gxMat, hsv, gray, bgr, small]);
    }
}

function openFullMapAndVerify() {
    // 1. 先检查当前是否已在大地图界面（独立 try/finally 立即释放，绝不跨 capture 持有）
    var initImg = safeCapture();
    if (!initImg) return null;
    try {
        var already = locateFullMapRoi(initImg);
        if (already.isFullMap) {
            log('[MAP] fullMap verified ROI=[' + already.roi.join(',') + '] score=' + already.score.toFixed(2) +
                ' markers=' + already.markers.labels.join('/'));
            return already;
        }
    } finally {
        safeRecycle(initImg);
    }

    // 2. 尝试缓存的小地图位置（含一次淡入复检，失败后暂存 prevMinimap 防误清空）
    var prevMinimap = CALIB.minimap ? {
        nx: CALIB.minimap.nx,
        ny: CALIB.minimap.ny,
        nw: CALIB.minimap.nw,
        nh: CALIB.minimap.nh
    } : null;

    if (CALIB.minimap) {
        var lastLabels = [];
        clickNormalized(CALIB.minimap.nx, CALIB.minimap.ny, { maxOffset: 8, clickTime: 65 });
        for (var cTry = 0; cTry < 2; cTry++) {
            sleep(cTry === 0 ? 380 : 280);
            var afterCached = safeCapture();
            if (afterCached) {
                try {
                    var cMarkers = detectFullMapMarkers(afterCached);
                    if (cMarkers && cMarkers.labels && cMarkers.labels.length) {
                        lastLabels = cMarkers.labels;
                    }
                    var resCached = locateFullMapRoi(afterCached, cMarkers);
                    if (resCached.isFullMap) {
                        CALIB.fullMap = {
                            nx: resCached.roi[0] / SCREEN.W,
                            ny: resCached.roi[1] / SCREEN.H,
                            ns: resCached.roi[2] / SCREEN.H,
                            closeNx: resCached.closePt[0] / SCREEN.W,
                            closeNy: resCached.closePt[1] / SCREEN.H
                        };
                        saveCalib();
                        log('[MAP] fullMap verified ROI=[' + resCached.roi.join(',') + '] score=' + resCached.score.toFixed(2) +
                            ' markers=' + resCached.markers.labels.join('/'));
                        return resCached;
                    }
                } finally {
                    safeRecycle(afterCached);
                }
            }
        }
        log('[MAP] cached minimap check labels=' + (lastLabels.length ? lastLabels.join('/') : 'none'));
        log('[CALIB] cached minimap missed, invalidating and re-scanning HUD');
        CALIB.minimap = null;
        saveCalib();
    }

    // 3. 重新截一帧做布局无关小地图多特征滑窗检测，立刻释放后再依次验证候选与通用先验点
    var cands = [];
    var scanImg = safeCapture();
    if (scanImg) {
        try {
            cands = detectMinimapCandidates(scanImg);
        } finally {
            safeRecycle(scanImg);
        }
    }

    var candBboxes = [];
    for (var bi = 0; bi < cands.length; bi++) {
        candBboxes.push(cands[bi].bbox);
    }
    log('[MAP] trying minimap cands: ' + JSON.stringify(candBboxes));

    var tryList = [];
    for (var ci = 0; ci < cands.length; ci++) {
        var b = cands[ci].bbox;
        tryList.push({
            cx: b[0] + b[2] * 0.5,
            cy: b[1] + b[3] * 0.5,
            nw: b[2] / SCREEN.W,
            nh: b[3] / SCREEN.H,
            tag: 'cand#' + (ci + 1)
        });
    }

    var priors = [
        { cx: SCREEN.W * 0.756, cy: SCREEN.H * 0.117, nw: 0.083, nh: 0.183, tag: 'prior_mid_right' },
        { cx: SCREEN.W * 0.915, cy: SCREEN.H * 0.115, nw: 0.083, nh: 0.183, tag: 'prior_far_right' }
    ];
    for (var pi = 0; pi < priors.length; pi++) {
        var pr = priors[pi];
        var tooClose = false;
        for (var ti = 0; ti < tryList.length; ti++) {
            if (hypot2(pr.cx - tryList[ti].cx, pr.cy - tryList[ti].cy) <= 0.05 * SCREEN.W) {
                tooClose = true;
                break;
            }
        }
        if (!tooClose) tryList.push(pr);
    }

    for (var i = 0; i < tryList.length; i++) {
        var item = tryList[i];
        clickPoint(item.cx, item.cy, { maxOffset: 6, clickTime: 65 });
        sleep(380);
        var checkImg = safeCapture();
        if (!checkImg) continue;
        var closedSettings = false;
        try {
            var markers = detectFullMapMarkers(checkImg);
            var mapRes = locateFullMapRoi(checkImg, markers);
            if (mapRes.isFullMap) {
                CALIB.minimap = {
                    nx: item.cx / SCREEN.W,
                    ny: item.cy / SCREEN.H,
                    nw: item.nw,
                    nh: item.nh
                };
                CALIB.fullMap = {
                    nx: mapRes.roi[0] / SCREEN.W,
                    ny: mapRes.roi[1] / SCREEN.H,
                    ns: mapRes.roi[2] / SCREEN.H,
                    closeNx: mapRes.closePt[0] / SCREEN.W,
                    closeNy: mapRes.closePt[1] / SCREEN.H
                };
                saveCalib();
                log('[CALIB] auto-located minimap (' + item.tag + ')' +
                    ' norm=(' + CALIB.minimap.nx.toFixed(3) + ',' + CALIB.minimap.ny.toFixed(3) + ')');
                log('[MAP] fullMap verified ROI=[' + mapRes.roi.join(',') + '] score=' + mapRes.score.toFixed(2) +
                    ' markers=' + mapRes.markers.labels.join('/'));
                return mapRes;
            }
            log('[MAP] cand(' + item.tag + ') missed, labels=' + (markers.labels.length ? markers.labels.join('/') : 'none'));
            closedSettings = closeSettingsIfOpened(checkImg);
        } finally {
            safeRecycle(checkImg);
        }
        if (closedSettings) {
            sleep(250);
        }
    }

    if (prevMinimap && !CALIB.minimap) {
        CALIB.minimap = prevMinimap;
        saveCalib();
    }
    return null;
}

function closeFullMapIfOpen(closePt) {
    var img = safeCapture();
    if (!img) return;
    var closedOnce = false;
    try {
        var markers1 = detectFullMapMarkers(img);
        if (!markers1.matched) return;
        var pt = closePt;
        if (!pt) {
            var r1 = locateFullMapRoi(img, markers1);
            pt = r1.closePt;
        }
        clickPoint(pt[0], pt[1], { maxOffset: 5, clickTime: 60 });
        closedOnce = true;
        sleep(220);
    } finally {
        safeRecycle(img);
    }

    if (!closedOnce) return;

    // 二次校验，若仍开着则重新定位关闭按钮点击兜底
    var img2 = safeCapture();
    if (!img2) return;
    try {
        var markers2 = detectFullMapMarkers(img2);
        if (markers2.matched) {
            var check2 = locateFullMapRoi(img2, markers2);
            clickPoint(check2.closePt[0], check2.closePt[1], { maxOffset: 4, clickTime: 65 });
            sleep(200);
        }
    } finally {
        safeRecycle(img2);
    }
}

// ============================================================================
// 7.2 出生岛左摇杆与冲刺锁自发现
// ============================================================================
function detectYellowSprintDisk(img, roi) {
    var r = clampRegion(roi, img.width, img.height);
    var sub = null;
    var bgr = new CV.Mat();
    var hsv = new CV.Mat();
    var mask = new CV.Mat();
    var kernel = null;
    var labels = new CV.Mat();
    var stats = new CV.Mat();
    var cents = new CV.Mat();

    try {
        sub = img.mat.submat(new CV.Rect(r[0], r[1], r[2], r[3]));
        cvtSourceMatToBgr(sub, bgr);
        CV.Imgproc.cvtColor(bgr, hsv, CV.Imgproc.COLOR_BGR2HSV);
        CV.Core.inRange(hsv, new CV.Scalar(18, 90, 150), new CV.Scalar(36, 255, 255), mask);
        kernel = CV.Imgproc.getStructuringElement(CV.Imgproc.MORPH_ELLIPSE, new CV.Size(3, 3));
        CV.Imgproc.morphologyEx(mask, mask, CV.Imgproc.MORPH_OPEN, kernel);

        var numL = CV.Imgproc.connectedComponentsWithStats(mask, labels, stats, cents, 8, CV.CvType.CV_32S);
        if (numL <= 1) return null;

        var statArr = allocJavaArray(java.lang.Integer.TYPE, numL * 5);
        var centArr = allocJavaArray(java.lang.Double.TYPE, numL * 2);
        stats.get(0, 0, statArr);
        cents.get(0, 0, centArr);

        var minArea = Math.max(40, Math.round(SCREEN.W * SCREEN.H * 0.00008));
        var best = null;
        for (var i = 1; i < numL; i++) {
            var bw = statArr[i * 5 + 2];
            var bh = statArr[i * 5 + 3];
            var area = statArr[i * 5 + 4];
            var ratio = bw / Math.max(1, bh);
            if (area >= minArea && ratio >= 0.55 && ratio <= 1.7) {
                if (!best || area > best.area) {
                    best = {
                        x: Math.round(r[0] + centArr[i * 2]),
                        y: Math.round(r[1] + centArr[i * 2 + 1]),
                        area: area
                    };
                }
            }
        }
        return best;
    } finally {
        releaseMats([cents, stats, labels, kernel, mask, hsv, bgr, sub]);
    }
}

function getJoystickCoords() {
    if (CALIB && CALIB.joystick) {
        return {
            joyX: Math.round(SCREEN.W * CALIB.joystick.joyNx),
            joyY: Math.round(SCREEN.H * CALIB.joystick.joyNy),
            sprintX: Math.round(SCREEN.W * CALIB.joystick.sprintNx),
            sprintY: Math.round(SCREEN.H * CALIB.joystick.sprintNy)
        };
    }
    return {
        joyX: Math.round(SCREEN.W * 0.19),
        joyY: Math.round(SCREEN.H * 0.78),
        sprintX: Math.round(SCREEN.W * 0.19),
        sprintY: Math.round(SCREEN.H * 0.38)
    };
}

function calibrateJoystickOnSpawn() {
    if (CALIB.joystick) return true;
    tip('自动标定左摇杆');
    var probes = [
        [0.21, 0.74],
        [0.16, 0.78],
        [0.26, 0.78],
        [0.18, 0.85]
    ];
    var blRoi = normRegion(0.04, 0.35, 0.38, 0.58);

    for (var i = 0; i < probes.length; i++) {
        var jx = Math.round(SCREEN.W * probes[i][0]);
        var jy = Math.round(SCREEN.H * probes[i][1]);
        var sy = Math.round(Math.max(SCREEN.H * 0.18, jy - SCREEN.H * 0.38));

        doGesture(900, [jx, jy], [jx, sy]);
        sleep(180);

        var img = safeCapture();
        if (!img) continue;
        try {
            // 若已上飞机立即终止标定
            var tl = detectText(img, { region: normRegion(0, 0, 0.32, 0.25), tier: 'fast' });
            if (findMatch(tl, '剩余|舱内')) {
                return false;
            }

            var blText = detectText(img, { region: blRoi, tier: 'fast' });
            var sprintMatch = findMatch(blText, '冲刺');
            var yellowDisk = detectYellowSprintDisk(img, blRoi);

            if (sprintMatch || yellowDisk) {
                var sxPx = jx;
                var syPx = sy;
                if (sprintMatch && sprintMatch.bounds) {
                    sxPx = Math.round((sprintMatch.bounds.left + sprintMatch.bounds.right) * 0.5);
                    syPx = Math.round((sprintMatch.bounds.top + sprintMatch.bounds.bottom) * 0.5);
                } else if (yellowDisk) {
                    sxPx = yellowDisk.x;
                    syPx = yellowDisk.y;
                }
                // 短点一次解除冲刺锁定
                clickPoint(jx, jy, { maxOffset: 4, clickTime: 70 });

                CALIB.joystick = {
                    joyNx: clamp(jx / SCREEN.W, 0.08, 0.35),
                    joyNy: clamp(jy / SCREEN.H, 0.55, 0.90),
                    sprintNx: clamp(sxPx / SCREEN.W, 0.08, 0.35),
                    sprintNy: clamp(syPx / SCREEN.H, 0.15, 0.65)
                };
                saveCalib();
                log('[CALIB] joystick calibrated: ' + JSON.stringify(CALIB.joystick));
                return true;
            }
        } finally {
            safeRecycle(img);
        }
    }
    log('[CALIB] joystick probe inconclusive, will use proportional fallback');
    return false;
}

// ============================================================================
// 7.3 顶部指南针白字增强读取 + 灵敏度自标定 + 闭环转向
// ============================================================================
function buildEnhancedCompassImage(img, roi) {
    var r = clampRegion(roi, img.width, img.height);
    var sub = null;
    var bgr = new CV.Mat();
    var hsv = new CV.Mat();
    var channels = new CV.ArrayList();
    var blurV = new CV.Mat();
    var highV = new CV.Mat();
    var binMat = null;
    var closedMat = new CV.Mat();
    var upsampledMat = null;
    var kernel = null;
    var rgbaMat = new CV.Mat();
    var sMat = null;
    var vMat = null;
    var hMat = null;

    try {
        sub = img.mat.submat(new CV.Rect(r[0], r[1], r[2], r[3]));
        cvtSourceMatToBgr(sub, bgr);
        CV.Imgproc.cvtColor(bgr, hsv, CV.Imgproc.COLOR_BGR2HSV);
        CV.Core.split(hsv, channels);
        hMat = channels.get(0);
        sMat = channels.get(1);
        vMat = channels.get(2);

        var blurK = Math.max(9, Math.round(SCREEN.H * 0.015) | 1);
        CV.Imgproc.GaussianBlur(vMat, blurV, new CV.Size(blurK, blurK), 0);
        CV.Core.subtract(vMat, blurV, highV);

        var rows = r[3];
        var cols = r[2];
        var n = rows * cols;
        var sArr = allocJavaArray(java.lang.Byte.TYPE, n);
        var vArr = allocJavaArray(java.lang.Byte.TYPE, n);
        var hvArr = allocJavaArray(java.lang.Byte.TYPE, n);
        var outArr = allocJavaArray(java.lang.Byte.TYPE, n);

        sMat.get(0, 0, sArr);
        vMat.get(0, 0, vArr);
        highV.get(0, 0, hvArr);

        for (var i = 0; i < n; i++) {
            var sv = sArr[i] & 0xFF;
            var vv = vArr[i] & 0xFF;
            var hv = hvArr[i] & 0xFF;
            var isWhite = ((hv > 18 && sv < 90 && vv > 145) || (vv > 235 && sv < 45 && hv > 6));
            // 0 = 黑字, -1 (0xFF) = 白底
            outArr[i] = isWhite ? 0 : -1;
        }

        binMat = new CV.Mat(rows, cols, CV.CvType.CV_8UC1);
        binMat.put(0, 0, outArr);
        if (SCREEN.H < 1000) {
            upsampledMat = new CV.Mat();
            CV.Imgproc.resize(binMat, upsampledMat, new CV.Size(cols * 2, rows * 2), 0, 0, CV.Imgproc.INTER_CUBIC);
            CV.Imgproc.cvtColor(upsampledMat, rgbaMat, CV.Imgproc.COLOR_GRAY2RGBA);
        } else {
            kernel = CV.Imgproc.getStructuringElement(CV.Imgproc.MORPH_RECT, new CV.Size(2, 2));
            CV.Imgproc.morphologyEx(binMat, closedMat, CV.Imgproc.MORPH_CLOSE, kernel);
            CV.Imgproc.cvtColor(closedMat, rgbaMat, CV.Imgproc.COLOR_GRAY2RGBA);
        }

        return images.matToImage(rgbaMat);
    } finally {
        releaseMats([rgbaMat, upsampledMat, kernel, closedMat, binMat, highV, blurV, vMat, sMat, hMat, hsv, bgr, sub]);
    }
}

function parseCompassToken(rawStr) {
    if (!rawStr) return null;
    var s = String(rawStr).replace(/\s+/g, '').toUpperCase();
    var cardinals = [
        ['东北', 45], ['东南', 135], ['西南', 225], ['西北', 315],
        ['NE', 45], ['SE', 135], ['SW', 225], ['NW', 315],
        ['北', 0], ['东', 90], ['南', 180], ['西', 270],
        ['N', 0], ['E', 90], ['S', 180], ['W', 270]
    ];
    for (var i = 0; i < cardinals.length; i++) {
        if (s === cardinals[i][0]) return cardinals[i][1];
    }
    var m = s.match(/(\d{1,3})/);
    if (m) {
        var val = parseInt(m[1], 10);
        if (val >= 0 && val <= 360) {
            return val % 360;
        }
    }
    return null;
}

function readCompassHeading(img) {
    if (!img) return null;

    // 主通道：极窄中心数字 ROI [0.478W, 0.025H, 0.044W, 0.050H] + 局部高通白字反色
    var centerRoi = normRegion(0.478, 0.025, 0.044, 0.050);
    var enhCenter = null;
    try {
        enhCenter = buildEnhancedCompassImage(img, centerRoi);
        var res = detectText(enhCenter, { maxSideLen: Math.max(320, enhCenter.width) });
        for (var i = 0; i < res.length; i++) {
            var deg = parseCompassToken(res[i].label);
            if (deg !== null) return deg;
        }
    } catch (e) {
        log('[WARN] compass center read failed: ' + e);
    } finally {
        safeRecycle(enhCenter);
    }

    // 兜底通道：宽条带 [0.30W, 0.022H, 0.40W, 0.053H] 多刻度几何回归
    var wideRoi = normRegion(0.30, 0.022, 0.40, 0.053);
    var enhWide = null;
    try {
        enhWide = buildEnhancedCompassImage(img, wideRoi);
        var wRes = detectText(enhWide, { maxSideLen: Math.max(640, enhWide.width) });
        var ticks = [];
        var centerXInCrop = wideRoi[2] * 0.5;
        var invScale = wideRoi[2] / Math.max(1, enhWide.width);
        for (var j = 0; j < wRes.length; j++) {
            if (!wRes[j].bounds) continue;
            var ang = parseCompassToken(wRes[j].label);
            if (ang === null) continue;
            var tx = ((wRes[j].bounds.left + wRes[j].bounds.right) * 0.5) * invScale;
            ticks.push({ x: tx, deg: ang });
        }

        var minTickDx = Math.max(12, Math.round(SCREEN.W * 0.008));
        var maxSlope = 0.45 * (3200.0 / Math.max(640, SCREEN.W));

        if (ticks.length >= 2) {
            var slopes = [];
            for (var a = 0; a < ticks.length; a++) {
                for (var b = a + 1; b < ticks.length; b++) {
                    var dx = ticks[b].x - ticks[a].x;
                    if (Math.abs(dx) < minTickDx) continue;
                    var sl = wrap180(ticks[b].deg - ticks[a].deg) / dx;
                    if (sl > 0.03 && sl < maxSlope) {
                        slopes.push(sl);
                    }
                }
            }
            if (slopes.length > 0) {
                slopes.sort(function (u, v) { return u - v; });
                var degPerPx = slopes[Math.floor(slopes.length / 2)];
                CALIB.compass.degPerPx = degPerPx;
                saveCalib();

                var sinSum = 0.0;
                var cosSum = 0.0;
                for (var k = 0; k < ticks.length; k++) {
                    var est = wrap360(ticks[k].deg + (centerXInCrop - ticks[k].x) * degPerPx);
                    var rad = est * Math.PI / 180.0;
                    sinSum += Math.sin(rad);
                    cosSum += Math.cos(rad);
                }
                return Math.round(wrap360(Math.atan2(sinSum, cosSum) * 180.0 / Math.PI));
            }
        } else if (ticks.length === 1 && CALIB.compass && CALIB.compass.degPerPx > 0.03) {
            return Math.round(wrap360(ticks[0].deg + (centerXInCrop - ticks[0].x) * CALIB.compass.degPerPx));
        }
    } catch (e2) {
        log('[WARN] compass wide fallback failed: ' + e2);
    } finally {
        safeRecycle(enhWide);
    }
    return null;
}

function swipeCameraHorizontal(dxPx) {
    // 落在右侧空白带 y≈0.55H, x∈[0.58W..0.92W]，避开开伞按钮与小眼睛
    var y = Math.round(SCREEN.H * 0.55);
    var minX = Math.round(SCREEN.W * 0.58);
    var maxX = Math.round(SCREEN.W * 0.92);
    var maxSpan = maxX - minX;
    var clippedDx = clamp(Math.round(dxPx), -maxSpan, maxSpan);
    var minClippedDx = Math.max(6, Math.round(SCREEN.W * 0.004));
    if (Math.abs(clippedDx) < minClippedDx) return 0;

    var x1, x2;
    if (clippedDx < 0) {
        x1 = Math.round(SCREEN.W * 0.90);
        x2 = clamp(x1 + clippedDx, minX, maxX);
    } else {
        x1 = Math.round(SCREEN.W * 0.58);
        x2 = clamp(x1 + clippedDx, minX, maxX);
    }
    var actualDx = x2 - x1;
    var swipeSpeed = Math.max(0.3, SCREEN.W * 0.000375);
    var dur = clamp(Math.round(Math.abs(actualDx) / swipeSpeed), 180, 520);
    doGesture(dur, [x1, y], [x2, y]);
    return actualDx;
}

function lookUp() {
    // 真机 3 秒对照实测（#41）：右屏手指向上滑 = 抬头看天空（平飞滑翔）；双击上滑兼容低垂直灵敏度
    var x = Math.round(SCREEN.W * 0.82);
    doGesture(320, [x, Math.round(SCREEN.H * 0.84)], [x, Math.round(SCREEN.H * 0.36)]);
    sleep(70);
    doGesture(320, [x, Math.round(SCREEN.H * 0.84)], [x, Math.round(SCREEN.H * 0.36)]);
}

function lookDown() {
    // 真机 3 秒对照实测（#41）：右屏手指向下滑 = 低头看地面（234 km/h 垂直俯冲速降）
    var x = Math.round(SCREEN.W * 0.82);
    doGesture(300, [x, Math.round(SCREEN.H * 0.40)], [x, Math.round(SCREEN.H * 0.84)]);
    sleep(80);
    doGesture(300, [x, Math.round(SCREEN.H * 0.40)], [x, Math.round(SCREEN.H * 0.84)]);
}

function turnToHeading(targetDeg, opts) {
    opts = opts || {};
    var tol = (typeof opts.tol === 'number') ? opts.tol : 8;
    var maxSteps = (typeof opts.maxSteps === 'number') ? opts.maxSteps : 3;
    var cam = CALIB.camera;
    if (!cam || !cam.pxPerDeg || cam.pxPerDeg <= 0) {
        cam = { pxPerDeg: SCREEN.W * CONFIG.DEFAULT_PX_PER_DEG_RATIO, turnSign: 1, samples: 0 };
        CALIB.camera = cam;
    }
    if (cam.turnSign !== 1) {
        cam.turnSign = 1;
        saveCalib();
    }

    var hCur = null;
    var img0 = safeCapture();
    if (img0) {
        try {
            hCur = readCompassHeading(img0);
        } finally {
            safeRecycle(img0);
        }
    }

    // 指南针偶发不可读时，用飞机航向做开环转向兜底
    if (hCur === null) {
        if (typeof opts.fallbackPlaneHeading === 'number') {
            var fbErr = wrap180(targetDeg - opts.fallbackPlaneHeading);
            log('[NAV] compass unreadable, open-loop turn ' + fbErr.toFixed(1) + ' deg');
            var rem = cam.turnSign * fbErr * cam.pxPerDeg;
            var maxStroke = SCREEN.W * 0.28;
            var minOpenRem = Math.max(8, Math.round(SCREEN.W * 0.005));
            while (Math.abs(rem) > minOpenRem) {
                var chunk = clamp(rem, -maxStroke, maxStroke);
                swipeCameraHorizontal(chunk);
                rem -= chunk;
                sleep(100);
            }
        }
        return false;
    }

    if (Math.abs(wrap180(targetDeg - hCur)) > 90) {
        maxSteps = Math.max(maxSteps, 6);
    }

    var minObsDx = Math.max(18, Math.round(SCREEN.W * 0.0125));
    var hCurEstimated = false;
    for (var step = 0; step < maxSteps; step++) {
        var err = wrap180(targetDeg - hCur);
        if (Math.abs(err) <= tol) {
            log('[NAV] heading converged: cur=' + hCur + ' target=' + targetDeg.toFixed(1) +
                ' err=' + err.toFixed(1) + ' (steps=' + step + ', pxPerDeg=' + cam.pxPerDeg.toFixed(3) + ')');
            return true;
        }

        var desiredDx = cam.turnSign * err * cam.pxPerDeg;
        var actualDx = swipeCameraHorizontal(desiredDx);
        if (actualDx === 0) break;
        sleep(160);

        var imgN = safeCapture();
        var hNext = null;
        if (imgN) {
            try {
                hNext = readCompassHeading(imgN);
            } finally {
                safeRecycle(imgN);
            }
        }
        for (var rTry = 0; hNext === null && rTry < 2; rTry++) {
            sleep(200);
            var imgR = safeCapture();
            if (imgR) {
                try {
                    hNext = readCompassHeading(imgR);
                } finally {
                    safeRecycle(imgR);
                }
            }
        }
        if (hNext === null) {
            hNext = wrap360(hCur + actualDx / (cam.turnSign * cam.pxPerDeg));
            log('[NAV] compass unreadable after swipe, estimated heading=' + hNext.toFixed(1));
            hCur = hNext;
            hCurEstimated = true;
            continue;
        }

        var obsDTheta = wrap180(hNext - hCur);
        if (!hCurEstimated && Math.abs(obsDTheta) >= 10 && Math.abs(actualDx) >= minObsDx) {
            var obsSign = (obsDTheta * actualDx >= 0) ? 1 : -1;
            if (obsSign === 1) {
                var obsPxPerDeg = Math.abs(actualDx) / Math.abs(obsDTheta);
                if (obsPxPerDeg >= SCREEN.W * 0.0005 && obsPxPerDeg <= SCREEN.W * 0.004) {
                    if (cam.samples === 0) {
                        cam.pxPerDeg = obsPxPerDeg;
                    } else {
                        var relDiff = Math.abs(obsPxPerDeg - cam.pxPerDeg) / Math.max(0.1, cam.pxPerDeg);
                        var alpha = (relDiff > 0.25) ? 0.50 : 0.35;
                        cam.pxPerDeg = cam.pxPerDeg * (1.0 - alpha) + obsPxPerDeg * alpha;
                    }
                    cam.samples++;
                    saveCalib();
                }
            } else {
                log('[CALIB] ignored negative obsSign sample (actualDx=' + actualDx + ' dTheta=' + obsDTheta.toFixed(1) + ')');
            }
        } else if (!hCurEstimated && Math.abs(obsDTheta) < 3) {
            log('[NAV] swipe produced minimal turn (' + hCur + '->' + hNext + '), waiting 250ms');
            sleep(250);
        }

        hCur = hNext;
        hCurEstimated = false;
    }

    log('[NAV] heading after loop: cur=' + hCur + ' target=' + targetDeg.toFixed(1));
    return Math.abs(wrap180(targetDeg - hCur)) <= tol * 1.8;
}

// ============================================================================
// 7.4 出生岛表情轮盘自动点击跳舞
// ============================================================================
function resolveMinimapLeftX(img) {
    if (CALIB && CALIB.minimap && typeof CALIB.minimap.nx === 'number') {
        var nw = (typeof CALIB.minimap.nw === 'number') ? CALIB.minimap.nw : 0.083;
        return Math.round((CALIB.minimap.nx - nw * 0.5) * img.width);
    }
    var mmCands = detectMinimapCandidates(img);
    if (mmCands && mmCands.length > 0 && mmCands[0].bbox) {
        return mmCands[0].bbox[0];
    }
    return Math.round(img.width * 0.716);
}

function detectEmoteButtonCandidates(img) {
    var W = img.width;
    var H = img.height;
    var scale = CONFIG.HUD_SCAN_H / H;
    var sh = CONFIG.HUD_SCAN_H;
    var minimapLeftX = resolveMinimapLeftX(img);

    var rx0 = (minimapLeftX >= W * 0.48)
        ? Math.max(Math.round(W * 0.42), minimapLeftX - Math.round(W * 0.22))
        : Math.round(W * 0.45);
    var rx1 = (minimapLeftX >= W * 0.48)
        ? Math.max(rx0 + 20, minimapLeftX - Math.round(W * 0.02))
        : Math.round(W * 0.70);
    var ry0 = Math.round(H * 0.02);
    var ry1 = Math.round(H * 0.17);
    var rw = Math.max(16, rx1 - rx0);
    var rh = Math.max(16, ry1 - ry0);

    var srw = Math.max(8, Math.round(rw * scale));
    var srh = Math.max(8, Math.round(rh * scale));

    var sub = null;
    var small = new CV.Mat();
    var bgr = new CV.Mat();
    var gray = new CV.Mat();
    var enh = new CV.Mat();
    var blur = new CV.Mat();
    var circles = new CV.Mat();
    var scored = [];

    try {
        sub = img.mat.submat(new CV.Rect(rx0, ry0, rw, rh));
        CV.Imgproc.resize(sub, small, new CV.Size(srw, srh), 0, 0, CV.Imgproc.INTER_AREA);
        cvtSourceMatToBgr(small, bgr);
        CV.Imgproc.cvtColor(bgr, gray, CV.Imgproc.COLOR_BGR2GRAY);
        var clahe = CV.Imgproc.createCLAHE(2.5, new CV.Size(4, 4));
        clahe.apply(gray, enh);
        CV.Imgproc.GaussianBlur(enh, blur, new CV.Size(3, 3), 0.8);

        var minR = Math.max(6, Math.round(sh * 0.022));
        var maxR = Math.max(minR + 3, Math.round(sh * 0.042));
        var minDist = Math.max(10, Math.round(sh * 0.05));
        CV.Imgproc.HoughCircles(blur, circles, CV.Imgproc.HOUGH_GRADIENT, 1.2, minDist, 50.0, 13.0, minR, maxR);

        var nPix = srw * srh;
        var grayBytes = allocJavaArray(java.lang.Byte.TYPE, nPix);
        gray.get(0, 0, grayBytes);

        var minGapFromMinimap = W * 0.060;
        var numC = circles.cols();
        for (var i = 0; i < numC; i++) {
            var v = circles.get(0, i);
            if (!v || v.length < 3) continue;
            var sx = v[0];
            var sy = v[1];
            var sr = v[2];
            var fx = rx0 + sx / scale;
            var fy = ry0 + sy / scale;
            var fr = sr / scale;
            if (minimapLeftX >= W * 0.48 && (minimapLeftX - fx) < minGapFromMinimap) {
                continue;
            }

            var ix = Math.round(sx);
            var iy = Math.round(sy);
            var ir = Math.max(4, Math.round(sr));
            var xa = Math.max(0, ix - ir);
            var xb = Math.min(srw - 1, ix + ir);
            var ya = Math.max(0, iy - ir);
            var yb = Math.min(srh - 1, iy + ir);
            var pw = xb - xa + 1;
            if (pw < 4 || yb < ya) continue;

            var half = Math.floor(pw / 2);
            var symSum = 0.0;
            var symCnt = 0;
            var innerSum = 0.0;
            var innerCnt = 0;
            var outerSum = 0.0;
            var outerCnt = 0;
            var rInner2 = (0.65 * ir) * (0.65 * ir);
            var rOuter2 = (1.05 * ir) * (1.05 * ir);

            for (var py = ya; py <= yb; py++) {
                var rowOff = py * srw;
                var dy = py - iy;
                for (var dxOff = 0; dxOff < half; dxOff++) {
                    var lv = grayBytes[rowOff + xa + dxOff] & 0xFF;
                    var rv = grayBytes[rowOff + xb - dxOff] & 0xFF;
                    symSum += Math.abs(lv - rv);
                    symCnt++;
                }
                for (var px = xa; px <= xb; px++) {
                    var dx = px - ix;
                    var d2 = dx * dx + dy * dy;
                    var gv = grayBytes[rowOff + px] & 0xFF;
                    if (d2 <= rInner2) {
                        innerSum += gv;
                        innerCnt++;
                    } else if (d2 <= rOuter2) {
                        outerSum += gv;
                        outerCnt++;
                    }
                }
            }

            var symScore = symCnt > 0 ? Math.max(0.0, 1.0 - (symSum / symCnt) / 45.0) : 0.5;
            var innerMean = innerCnt > 0 ? (innerSum / innerCnt) : 0.0;
            var outerMean = outerCnt > 0 ? (outerSum / outerCnt) : 0.0;
            var centerContrast = Math.max(0.0, (innerMean - outerMean) / 25.0);
            var rErr = Math.abs(fr / H - 0.031) / 0.010;
            var yErr = Math.abs(fy / H - 0.085) / 0.045;
            var score = symScore * 2.2 + Math.min(centerContrast, 1.5) - rErr * 0.9 - yErr * 1.2;

            scored.push({
                x: Math.round(fx),
                y: Math.round(fy),
                score: score,
                source: 'cv'
            });
        }
    } finally {
        releaseMats([circles, blur, enh, gray, bgr, small, sub]);
    }

    scored.sort(function (a, b) { return b.score - a.score; });

    var dedup = [];
    var dedupR = W * 0.03;
    var addUnique = function (px, py, src) {
        var rx = clamp(Math.round(px), 10, W - 10);
        var ry = clamp(Math.round(py), 10, H - 10);
        for (var k = 0; k < dedup.length; k++) {
            if (hypot2(rx - dedup[k].x, ry - dedup[k].y) < dedupR) return;
        }
        dedup.push({ x: rx, y: ry, source: src, fromCache: false });
    };

    for (var j = 0; j < Math.min(2, scored.length); j++) {
        addUnique(scored[j].x, scored[j].y, scored[j].source);
    }
    if (minimapLeftX >= W * 0.48) {
        addUnique(minimapLeftX - W * 0.110, H * 0.085, 'minimap_rel');
    }
    addUnique(W * 0.606, H * 0.085, 'default_norm');
    return dedup;
}

function closeSettingsIfOpened(img) {
    if (!img) return false;
    var topRes = detectText(img, { region: normRegion(0.04, 0.02, 0.94, 0.22), maxSideLen: 960 });
    if (!findMatch(topRes, '高频设置|辅助瞄准|云端方案管理|基础设置|操作设置|画面设置|灵敏度设置|效果设置|声音设置|退出登录')) {
        return false;
    }
    log('[HUD] detected settings page accidentally opened, closing via top-right X');
    clickNormalized(0.946, 0.052, { maxOffset: 5, clickTime: 65 });
    sleep(320);
    return true;
}

function closeEmoteWheelIfOpen(emotePt) {
    var pt = emotePt || { x: Math.round(SCREEN.W * 0.606), y: Math.round(SCREEN.H * 0.085) };
    clickPoint(pt.x, pt.y, { maxOffset: 4, clickTime: 65 });
    sleep(280);
}

function sanitizeTopSlotPoint(nx, ny) {
    if (nx >= 0.40 && nx <= 0.60 && ny >= 0.19 && ny <= 0.29) {
        return { nx: nx, ny: CONFIG.SPAWN_EMOTE_FALLBACK_NY };
    }
    return { nx: nx, ny: ny };
}

function verifyWheelClosedAfterClick(tlRoi) {
    var afterImg = safeCapture();
    if (!afterImg) return 'OPEN';
    try {
        var afterTl = detectText(afterImg, { region: tlRoi, tier: 'fast' });
        if (findMatch(afterTl, '剩余|舱内')) {
            return 'ON_PLANE';
        }
        var tabRes = detectText(afterImg, {
            region: normRegion(0.36, 0.02, 0.32, 0.14),
            maxSideLen: 640
        });
        return findMatch(tabRes, '动作|喷漆') ? 'OPEN' : 'CLOSED';
    } finally {
        safeRecycle(afterImg);
    }
}

function triggerSpawnEmoteDance() {
    if (!CONFIG.SPAWN_EMOTE_ENABLED) return 'DISABLED';

    var tlRoi = normRegion(0.0, 0.0, 0.34, 0.30);
    var wheelRoi = normRegion(0.30, 0.03, 0.42, 0.90);
    var cands = [];
    var dedupR = SCREEN.W * 0.025;

    if (CALIB && CALIB.emoteBtn) {
        cands.push({
            x: Math.round(SCREEN.W * CALIB.emoteBtn.nx),
            y: Math.round(SCREEN.H * CALIB.emoteBtn.ny),
            source: 'cache',
            fromCache: true
        });
    }

    var initImg = safeCapture();
    if (!initImg) return 'RETRY';
    try {
        var initTl = detectText(initImg, { region: tlRoi, tier: 'fast' });
        if (findMatch(initTl, '剩余|舱内')) {
            return 'ON_PLANE';
        }
        var detected = detectEmoteButtonCandidates(initImg);
        for (var i = 0; i < detected.length; i++) {
            var d = detected[i];
            var dup = false;
            for (var k = 0; k < cands.length; k++) {
                if (hypot2(d.x - cands[k].x, d.y - cands[k].y) < dedupR) {
                    dup = true;
                    break;
                }
            }
            if (!dup) cands.push(d);
        }
    } finally {
        safeRecycle(initImg);
    }

    var maxTry = Math.min(3, cands.length);
    for (var ci = 0; ci < maxTry; ci++) {
        if (RUNTIME.exiting) return 'RETRY';
        var cand = cands[ci];
        clickPoint(cand.x, cand.y, { maxOffset: 4, clickTime: 65 });
        sleep(420);

        var checkImg = safeCapture();
        if (!checkImg) continue;
        try {
            var tlRes = detectText(checkImg, { region: tlRoi, tier: 'fast' });
            if (findMatch(tlRes, '剩余|舱内')) {
                return 'ON_PLANE';
            }
            if (closeSettingsIfOpened(checkImg)) {
                if (cand.fromCache) {
                    CALIB.emoteBtn = null;
                    saveCalib();
                }
                continue;
            }

            var wheelRes = detectText(checkImg, { region: wheelRoi, maxSideLen: 960 });
            var targetMatch = findMatch(wheelRes, CONFIG.SPAWN_EMOTE_KEYWORDS);
            if (targetMatch && targetMatch.bounds) {
                var tb = targetMatch.bounds;
                var rawNx = clamp(((tb.left + tb.right) * 0.5) / SCREEN.W, 0.25, 0.75);
                var rawNy = clamp(((tb.top + tb.bottom) * 0.5) / SCREEN.H, 0.12, 0.90);
                var safeTarget = sanitizeTopSlotPoint(rawNx, rawNy);
                CALIB.emoteBtn = {
                    nx: clamp(cand.x / SCREEN.W, 0.35, 0.80),
                    ny: clamp(cand.y / SCREEN.H, 0.02, 0.25)
                };
                CALIB.emoteTarget = {
                    name: CONFIG.SPAWN_EMOTE_NAME,
                    nx: safeTarget.nx,
                    ny: safeTarget.ny
                };
                saveCalib();
                clickPoint(Math.round(SCREEN.W * safeTarget.nx), Math.round(SCREEN.H * safeTarget.ny), {
                    maxOffset: 4,
                    clickTime: 65
                });
                sleep(320);
                tip('出生岛跳舞: ' + CONFIG.SPAWN_EMOTE_NAME);
                log('[EMOTE] triggered ' + targetMatch.label + ' via ' + cand.source +
                    ' norm=(' + CALIB.emoteBtn.nx.toFixed(3) + ',' + CALIB.emoteBtn.ny.toFixed(3) +
                    ') target=(' + safeTarget.nx.toFixed(3) + ',' + safeTarget.ny.toFixed(3) + ')');
                return 'DANCING';
            }

            if (findMatch(wheelRes, '拍摄模式|喷漆|动作')) {
                CALIB.emoteBtn = {
                    nx: clamp(cand.x / SCREEN.W, 0.35, 0.80),
                    ny: clamp(cand.y / SCREEN.H, 0.02, 0.25)
                };
                saveCalib();

                var photoMatch = findMatch(wheelRes, '拍摄模式');
                var wheelCx = (photoMatch && photoMatch.bounds)
                    ? Math.round((photoMatch.bounds.left + photoMatch.bounds.right) * 0.5)
                    : Math.round(SCREEN.W * 0.50);
                var tabMatch = findMatch(wheelRes, '喷漆') || findMatch(wheelRes, '动作');
                var tabBottom = (tabMatch && tabMatch.bounds) ? tabMatch.bounds.bottom : 0;

                var fbAttempts = [];
                if (CALIB.emoteTarget && CALIB.emoteTarget.name === CONFIG.SPAWN_EMOTE_NAME) {
                    var safeCached = sanitizeTopSlotPoint(CALIB.emoteTarget.nx, CALIB.emoteTarget.ny);
                    fbAttempts.push({
                        x: Math.round(SCREEN.W * safeCached.nx),
                        y: Math.round(SCREEN.H * safeCached.ny),
                        mode: 'target_cache'
                    });
                } else if (CONFIG.SPAWN_EMOTE_TOP_SLOT_FALLBACK) {
                    var topSafeY = Math.max(
                        tabBottom + Math.round(SCREEN.H * 0.045),
                        Math.round(SCREEN.H * CONFIG.SPAWN_EMOTE_FALLBACK_NY)
                    );
                    fbAttempts.push({ x: wheelCx, y: topSafeY, mode: 'top_slot_geom' });
                }

                if (CONFIG.SPAWN_EMOTE_TOP_SLOT_FALLBACK) {
                    var upperGapY = Math.max(
                        tabBottom + Math.round(SCREEN.H * 0.015),
                        Math.round(SCREEN.H * 0.133)
                    );
                    if (fbAttempts.length === 0 || Math.abs(upperGapY - fbAttempts[0].y) > SCREEN.H * 0.015) {
                        fbAttempts.push({ x: wheelCx, y: upperGapY, mode: 'top_slot_upper' });
                    }
                }

                for (var fi = 0; fi < fbAttempts.length; fi++) {
                    var fb = fbAttempts[fi];
                    clickPoint(fb.x, fb.y, { maxOffset: 4, clickTime: 65 });
                    sleep(350);
                    var closeStatus = verifyWheelClosedAfterClick(tlRoi);
                    if (closeStatus === 'ON_PLANE') {
                        return 'ON_PLANE';
                    }
                    if (closeStatus === 'CLOSED') {
                        tip('出生岛跳舞: ' + CONFIG.SPAWN_EMOTE_NAME);
                        log('[EMOTE] triggered ' + CONFIG.SPAWN_EMOTE_NAME + ' via ' + cand.source +
                            ' fallback(' + fb.mode + ', ny=' + (fb.y / SCREEN.H).toFixed(3) + ')');
                        return 'DANCING';
                    }
                }

                closeEmoteWheelIfOpen(cand);
                log('[EMOTE] wheel opened via ' + cand.source + ' but slots not ready / target missing, will retry');
                return 'EMPTY';
            }

            if (cand.fromCache) {
                log('[EMOTE] cached emoteBtn missed, clearing and trying CV candidates');
                CALIB.emoteBtn = null;
                saveCalib();
            }
        } finally {
            safeRecycle(checkImg);
        }
    }

    log('[EMOTE] emote wheel did not open after ' + maxTry + ' candidates');
    return 'RETRY';
}

// ============================================================================
// 8. 痛点 2：大地图红白航线 + 黄色 1 号飞机 + 深海 distanceTransform 最短入水决策
// ============================================================================
function extractMapMat320(img, roi) {
    var r = clampRegion(roi, img.width, img.height);
    var sub = null;
    var resized = new CV.Mat();
    var bgr = new CV.Mat();
    try {
        sub = img.mat.submat(new CV.Rect(r[0], r[1], r[2], r[3]));
        CV.Imgproc.resize(sub, resized, new CV.Size(CONFIG.MAP_WORK_SIZE, CONFIG.MAP_WORK_SIZE), 0, 0, CV.Imgproc.INTER_AREA);
        cvtSourceMatToBgr(resized, bgr);
        return bgr; // caller releases!
    } catch (e) {
        bgr.release();
        throw e;
    } finally {
        releaseMats([resized, sub]);
    }
}

function medianInt(arr) {
    if (!arr.length) return 0;
    arr.sort(function (a, b) { return a - b; });
    return arr[Math.floor(arr.length / 2)];
}

function maskOutMapUiOverlays(maskMat) {
    // 屏蔽大地图底部标记栏 (y >= 0.88S) 与左下主题图例区 (x < 0.28S, y >= 0.65S，如冰雪主题黄色勾选图标)
    var S = maskMat.rows();
    var botY = Math.floor(S * 0.88);
    var botSub = maskMat.submat(new CV.Rect(0, botY, S, S - botY));
    botSub.setTo(new CV.Scalar(0));
    botSub.release();

    var legW = Math.floor(S * 0.28);
    var legY = Math.floor(S * 0.65);
    var legSub = maskMat.submat(new CV.Rect(0, legY, legW, S - legY));
    legSub.setTo(new CV.Scalar(0));
    legSub.release();
}

function segmentDeepWater(mapBgr320, erodeRadius) {
    var S = mapBgr320.rows();
    var rErode = (typeof erodeRadius === 'number') ? erodeRadius : 5;
    var hsv = new CV.Mat();
    var rawWater = new CV.Mat();
    var water = new CV.Mat();
    var seaMask = new CV.Mat(S, S, CV.CvType.CV_8UC1, new CV.Scalar(0));
    var deepWater = new CV.Mat();
    var kClose = null;
    var kOpen = null;
    var kErode = null;
    var labels = new CV.Mat();
    var stats = new CV.Mat();
    var cents = new CV.Mat();

    try {
        CV.Imgproc.cvtColor(mapBgr320, hsv, CV.Imgproc.COLOR_BGR2HSV);

        var nPix = S * S;
        var hsvBytes = allocJavaArray(java.lang.Byte.TYPE, nPix * 3);
        hsv.get(0, 0, hsvBytes);

        // 采样外圈 5% 边界（四边全采样，覆盖南海与西南海域）
        var bw = Math.max(8, Math.floor(S * 0.05));
        var bH = [], bS = [], bV = [];
        for (var y = 0; y < S; y++) {
            var isTopOrBot = (y < bw) || (y >= S - bw);
            var rowOff = y * S;
            for (var x = 0; x < S; x++) {
                if (!isTopOrBot && x >= bw && x < S - bw) continue;
                var o = (rowOff + x) * 3;
                var hv = hsvBytes[o] & 0xFF;
                var sv = hsvBytes[o + 1] & 0xFF;
                var vv = hsvBytes[o + 2] & 0xFF;
                if (hv >= 80 && hv <= 135 && sv >= 25 && vv >= 25 && vv <= 235) {
                    bH.push(hv);
                    bS.push(sv);
                    bV.push(vv);
                }
            }
        }

        var loH = 82, loS = 35, loV = 30;
        var hiH = 126, hiS = 255, hiV = 180;
        if (bH.length > 80) {
            var hMed = medianInt(bH);
            var sMed = medianInt(bS);
            var vMed = medianInt(bV);
            loH = Math.max(78, hMed - 18);
            loS = Math.max(28, sMed - 80);
            loV = Math.max(25, vMed - 55);
            hiH = Math.min(138, hMed + 18);
            hiV = Math.min(235, Math.max(135, vMed + 80));
        }

        CV.Core.inRange(hsv, new CV.Scalar(loH, loS, loV), new CV.Scalar(hiH, hiS, hiV), rawWater);

        kClose = CV.Imgproc.getStructuringElement(CV.Imgproc.MORPH_ELLIPSE, new CV.Size(7, 7));
        kOpen = CV.Imgproc.getStructuringElement(CV.Imgproc.MORPH_ELLIPSE, new CV.Size(9, 9));
        CV.Imgproc.morphologyEx(rawWater, water, CV.Imgproc.MORPH_CLOSE, kClose);
        CV.Imgproc.morphologyEx(water, water, CV.Imgproc.MORPH_OPEN, kOpen);

        var numL = CV.Imgproc.connectedComponentsWithStats(water, labels, stats, cents, 8, CV.CvType.CV_32S);
        var minArea = Math.floor(S * S * 0.012);

        if (numL > 1) {
            var statArr = allocJavaArray(java.lang.Integer.TYPE, numL * 5);
            var labelArr = allocJavaArray(java.lang.Integer.TYPE, nPix);
            stats.get(0, 0, statArr);
            labels.get(0, 0, labelArr);

            var keepIds = {};
            var outerFound = false;
            var largestId = 1;
            var largestArea = -1;
            for (var i = 1; i < numL; i++) {
                var lx = statArr[i * 5];
                var ly = statArr[i * 5 + 1];
                var lw = statArr[i * 5 + 2];
                var lh = statArr[i * 5 + 3];
                var area = statArr[i * 5 + 4];
                if (area > largestArea) {
                    largestArea = area;
                    largestId = i;
                }
                var touchesBorder = (lx <= 3) || (ly <= 3) || (lx + lw >= S - 3) || (ly + lh >= S - 3);
                if (area >= minArea && touchesBorder) {
                    keepIds[i] = true;
                    outerFound = true;
                }
            }
            if (!outerFound && largestArea >= Math.floor(S * S * 0.005)) {
                keepIds[largestId] = true;
            }

            var seaBytes = allocJavaArray(java.lang.Byte.TYPE, nPix);
            for (var p = 0; p < nPix; p++) {
                seaBytes[p] = keepIds[labelArr[p]] ? -1 : 0;
            }
            seaMask.put(0, 0, seaBytes);
        }

        kErode = CV.Imgproc.getStructuringElement(CV.Imgproc.MORPH_ELLIPSE, new CV.Size(2 * rErode + 1, 2 * rErode + 1));
        CV.Imgproc.erode(seaMask, deepWater, kErode);
        if (CV.Core.countNonZero(deepWater) < 50) {
            seaMask.copyTo(deepWater);
        }

        var ratio = CV.Core.countNonZero(deepWater) / (S * S);
        log('[MAP] sea HSV=[' + loH + ',' + loS + ',' + loV + ']..[' + hiH + ',' + hiS + ',' + hiV + '] deepWater=' + (ratio * 100).toFixed(1) + '%');
        return deepWater; // caller releases!
    } catch (e) {
        deepWater.release();
        throw e;
    } finally {
        releaseMats([cents, stats, labels, kErode, kOpen, kClose, seaMask, water, rawWater, hsv]);
    }
}

function clipInfiniteLine(px0, py0, vx, vy, S) {
    var pts = [];
    var eps = 1e-6;
    if (Math.abs(vx) > eps) {
        var xs = [0.0, S - 1.0];
        for (var i = 0; i < 2; i++) {
            var x = xs[i];
            var y = py0 + ((x - px0) / vx) * vy;
            if (y >= -1.0 && y <= S) {
                pts.push([x, clamp(y, 0.0, S - 1.0)]);
            }
        }
    }
    if (Math.abs(vy) > eps) {
        var ys = [0.0, S - 1.0];
        for (var j = 0; j < 2; j++) {
            var y2 = ys[j];
            var x2 = px0 + ((y2 - py0) / vy) * vx;
            if (x2 >= -1.0 && x2 <= S) {
                pts.push([clamp(x2, 0.0, S - 1.0), y2]);
            }
        }
    }
    if (pts.length < 2) return [[0, 0], [S - 1, S - 1]];
    var bestD = -1;
    var bestPair = [pts[0], pts[1]];
    for (var a = 0; a < pts.length; a++) {
        for (var b = a + 1; b < pts.length; b++) {
            var d = hypot2(pts[a][0] - pts[b][0], pts[a][1] - pts[b][1]);
            if (d > bestD) {
                bestD = d;
                bestPair = [pts[a], pts[b]];
            }
        }
    }
    return bestPair;
}

function extractMaskPoints(maskMat) {
    var rows = maskMat.rows();
    var cols = maskMat.cols();
    var bytes = allocJavaArray(java.lang.Byte.TYPE, rows * cols);
    maskMat.get(0, 0, bytes);
    var xs = [];
    var ys = [];
    for (var y = 0; y < rows; y++) {
        var rowOff = y * cols;
        for (var x = 0; x < cols; x++) {
            if (bytes[rowOff + x] !== 0) {
                xs.push(x);
                ys.push(y);
            }
        }
    }
    return { xs: xs, ys: ys, count: xs.length };
}

function findYellowPlaneInCorridor(hsvMat, edgeA, edgeB, S) {
    var yellowMask = new CV.Mat();
    var corridorMask = new CV.Mat(S, S, CV.CvType.CV_8UC1, new CV.Scalar(0));
    var planeYellow = new CV.Mat();
    var labels = new CV.Mat();
    var stats = new CV.Mat();
    var cents = new CV.Mat();

    try {
        // 提高饱和度/亮度与面积阈值，防止无飞机时误匹配暗黄地形/网格线 (#54)
        CV.Core.inRange(hsvMat, new CV.Scalar(20, 110, 150), new CV.Scalar(40, 255, 255), yellowMask);
        maskOutMapUiOverlays(yellowMask);

        CV.Imgproc.line(
            corridorMask,
            new CV.Point(Math.round(edgeA[0]), Math.round(edgeA[1])),
            new CV.Point(Math.round(edgeB[0]), Math.round(edgeB[1])),
            new CV.Scalar(255),
            28
        );
        CV.Core.bitwise_and(yellowMask, corridorMask, planeYellow);

        var numY = CV.Imgproc.connectedComponentsWithStats(planeYellow, labels, stats, cents, 8, CV.CvType.CV_32S);
        if (numY <= 1) return null;

        var statArr = allocJavaArray(java.lang.Integer.TYPE, numY * 5);
        var centArr = allocJavaArray(java.lang.Double.TYPE, numY * 2);
        stats.get(0, 0, statArr);
        cents.get(0, 0, centArr);

        var bestId = -1;
        var bestArea = 17; // >= 18 px
        for (var i = 1; i < numY; i++) {
            var area = statArr[i * 5 + 4];
            if (area > bestArea) {
                bestArea = area;
                bestId = i;
            }
        }
        if (bestId === -1) return null;
        return [centArr[bestId * 2], centArr[bestId * 2 + 1]];
    } finally {
        releaseMats([cents, stats, labels, planeYellow, corridorMask, yellowMask]);
    }
}

function trackPlaneYellowOnLine(mapBgr320, flGeom) {
    var S = mapBgr320.rows();
    var hsv = new CV.Mat();
    try {
        CV.Imgproc.cvtColor(mapBgr320, hsv, CV.Imgproc.COLOR_BGR2HSV);
        var pt = findYellowPlaneInCorridor(hsv, flGeom.edgeA, flGeom.edgeB, S);
        if (!pt) return null;
        var sCur = (pt[0] - flGeom.pStart[0]) * flGeom.uVec[0] + (pt[1] - flGeom.pStart[1]) * flGeom.uVec[1];
        return { planePt: pt, sCur: sCur };
    } finally {
        releaseMats([hsv]);
    }
}

function detectFlightLineAndPlane(mapBgr320, expectedHeadingDeg) {
    var S = mapBgr320.rows();
    var botY = Math.floor(S * 0.90);
    var hsv = new CV.Mat();
    var red1 = new CV.Mat();
    var red2 = new CV.Mat();
    var redMask = new CV.Mat();
    var redRaw = new CV.Mat();
    var whiteMask = new CV.Mat();
    var rwMask = new CV.Mat();
    var lineWhite = new CV.Mat();
    var allRwMask = new CV.Mat();
    var linesMat = new CV.Mat();

    try {
        CV.Imgproc.cvtColor(mapBgr320, hsv, CV.Imgproc.COLOR_BGR2HSV);

        // 1. 砖红色未飞航段
        CV.Core.inRange(hsv, new CV.Scalar(0, 75, 75), new CV.Scalar(12, 255, 255), red1);
        CV.Core.inRange(hsv, new CV.Scalar(166, 75, 75), new CV.Scalar(179, 255, 255), red2);
        CV.Core.bitwise_or(red1, red2, redMask);
        redMask.copyTo(redRaw);
        maskOutMapUiOverlays(redMask);

        // 2. 纯白航段 + 起点白圆点 + 终点白箭头
        CV.Core.inRange(hsv, new CV.Scalar(0, 0, 200), new CV.Scalar(180, 50, 255), whiteMask);
        maskOutMapUiOverlays(whiteMask);

        CV.Core.bitwise_or(redMask, whiteMask, rwMask);

        var redCount = CV.Core.countNonZero(redMask);
        var seedMask = (redCount >= 35) ? redMask : whiteMask;
        CV.Imgproc.HoughLinesP(seedMask, linesMat, 1.0, Math.PI / 180.0, 16, 8, 45);
        if (Math.floor(linesMat.total()) === 0) {
            CV.Imgproc.HoughLinesP(rwMask, linesMat, 1.0, Math.PI / 180.0, 25, 12, 25);
        }
        var nLines = Math.floor(linesMat.total());
        if (nLines === 0) return null;

        var redPts = extractMaskPoints(redMask);
        var whitePts = extractMaskPoints(whiteMask);

        var lineInts = allocJavaArray(java.lang.Integer.TYPE, nLines * 4);
        linesMat.get(0, 0, lineInts);

        // 按线段长度降序截断前 60 条，若已有飞机罗盘航向则优先筛选与罗盘一致的线段
        var segs = [];
        var hasExpHdg = (typeof expectedHeadingDeg === 'number' && !isNaN(expectedHeadingDeg));
        for (var si = 0; si < nLines; si++) {
            var sx1 = lineInts[si * 4];
            var sy1 = lineInts[si * 4 + 1];
            var sx2 = lineInts[si * 4 + 2];
            var sy2 = lineInts[si * 4 + 3];
            var sLen = hypot2(sx2 - sx1, sy2 - sy1);
            if (sLen >= 8) {
                var axisErr = 0.0;
                if (hasExpHdg) {
                    var segAng = wrap360(Math.atan2(sx2 - sx1, -(sy2 - sy1)) * 180.0 / Math.PI);
                    axisErr = Math.min(
                        Math.abs(wrap180(segAng - expectedHeadingDeg)),
                        Math.abs(wrap180(segAng + 180.0 - expectedHeadingDeg))
                    );
                }
                segs.push({ x1: sx1, y1: sy1, x2: sx2, y2: sy2, len: sLen, axisErr: axisErr });
            }
        }
        if (!segs.length) return null;
        if (hasExpHdg) {
            var alignedSegs = [];
            for (var ai = 0; ai < segs.length; ai++) {
                if (segs[ai].axisErr <= 22.0) alignedSegs.push(segs[ai]);
            }
            if (alignedSegs.length > 0) segs = alignedSegs;
        }
        if (segs.length > 60) {
            segs.sort(function (a, b) { return b.len - a.len; });
            segs = segs.slice(0, 60);
        }
        var wStep = (whitePts.count > 2000) ? Math.ceil(whitePts.count / 1500) : 1;

        var bestScore = -1.0;
        var bestNx = 0, bestNy = 1, bestRho = 0;

        for (var i = 0; i < segs.length; i++) {
            var seg = segs[i];
            var dx = seg.x2 - seg.x1;
            var dy = seg.y2 - seg.y1;
            var nx = -dy / seg.len;
            var ny = dx / seg.len;
            var rho = nx * seg.x1 + ny * seg.y1;

            var rInCnt = 0;
            for (var r = 0; r < redPts.count; r++) {
                if (Math.abs(redPts.xs[r] * nx + redPts.ys[r] * ny - rho) <= 3.5) rInCnt++;
            }
            var wInCnt = 0;
            for (var w = 0; w < whitePts.count; w += wStep) {
                if (Math.abs(whitePts.xs[w] * nx + whitePts.ys[w] * ny - rho) <= 3.5) wInCnt++;
            }
            var estW = wInCnt * wStep;
            var sc = rInCnt * 5.0 + Math.min(estW, 500) * 1.0;
            if (sc > bestScore) {
                bestScore = sc;
                bestNx = nx;
                bestNy = ny;
                bestRho = rho;
            }
        }

        // 收集最优直线内点做 2D 解析 PCA 精修
        var inX = [];
        var inY = [];
        var rOnlyX = [];
        var rOnlyY = [];
        for (var ri = 0; ri < redPts.count; ri++) {
            if (Math.abs(redPts.xs[ri] * bestNx + redPts.ys[ri] * bestNy - bestRho) <= 3.5) {
                rOnlyX.push(redPts.xs[ri]);
                rOnlyY.push(redPts.ys[ri]);
            }
        }
        if (rOnlyX.length >= 35) {
            inX = rOnlyX;
            inY = rOnlyY;
        } else {
            inX = rOnlyX.slice(0);
            inY = rOnlyY.slice(0);
            for (var wi = 0; wi < whitePts.count; wi++) {
                if (Math.abs(whitePts.xs[wi] * bestNx + whitePts.ys[wi] * bestNy - bestRho) <= 3.5) {
                    inX.push(whitePts.xs[wi]);
                    inY.push(whitePts.ys[wi]);
                }
            }
        }
        if (inX.length < 20) return null;

        var meanX = 0.0, meanY = 0.0;
        for (var k = 0; k < inX.length; k++) {
            meanX += inX[k];
            meanY += inY[k];
        }
        meanX /= inX.length;
        meanY /= inY.length;

        var cxx = 0.0, cyy = 0.0, cxy = 0.0;
        for (var k2 = 0; k2 < inX.length; k2++) {
            var vx = inX[k2] - meanX;
            var vy = inY[k2] - meanY;
            cxx += vx * vx;
            cyy += vy * vy;
            cxy += vx * vy;
        }
        // 2x2 对称协方差矩阵最大特征值对应主方向角
        var theta = 0.5 * Math.atan2(2.0 * cxy, cxx - cyy);
        var ux = Math.cos(theta);
        var uy = Math.sin(theta);
        var fnx = -uy;
        var fny = ux;
        var fRho = fnx * meanX + fny * meanY;

        var clipped = clipInfiniteLine(meanX, meanY, ux, uy, S);
        var edgeA = clipped[0];
        var edgeB = clipped[1];

        // 沿航线 ±14px 窄带定位亮黄色 1 号玩家飞机中心
        var planePt = findYellowPlaneInCorridor(hsv, edgeA, edgeB, S);

        // 沿航线 ±4.5px 窄带（宽白 + 红）计算完整航线起止跨度，仅屏蔽最底端按钮文字行 (y >= 0.945S) 保留南部起跳白圆点与西南端点
        CV.Core.inRange(hsv, new CV.Scalar(0, 0, 165), new CV.Scalar(180, 60, 255), lineWhite);
        var endMaskY = Math.floor(S * 0.945);
        var endMaskRect = new CV.Rect(0, endMaskY, S, S - endMaskY);
        var lwBotSub = lineWhite.submat(endMaskRect);
        lwBotSub.setTo(new CV.Scalar(0));
        lwBotSub.release();
        var rrBotSub = redRaw.submat(endMaskRect);
        rrBotSub.setTo(new CV.Scalar(0));
        rrBotSub.release();
        CV.Core.bitwise_or(redRaw, lineWhite, allRwMask);

        var allPts = extractMaskPoints(allRwMask);
        var projs = [];
        var pMin = 1e9, pMax = -1e9;
        for (var ai = 0; ai < allPts.count; ai++) {
            var ax = allPts.xs[ai];
            var ay = allPts.ys[ai];
            if (Math.abs(ax * fnx + ay * fny - fRho) <= 4.5) {
                var pr = (ax - meanX) * ux + (ay - meanY) * uy;
                projs.push(pr);
                if (pr < pMin) pMin = pr;
                if (pr > pMax) pMax = pr;
            }
        }
        if (projs.length < 15 || pMax - pMin < 10) return null;

        var nBins = 80;
        var hist = new Array(nBins);
        for (var bi = 0; bi < nBins; bi++) hist[bi] = 0;
        var span = pMax - pMin;
        for (var pi = 0; pi < projs.length; pi++) {
            var bin = Math.min(nBins - 1, Math.floor(((projs[pi] - pMin) / span) * nBins));
            hist[bin]++;
        }

        var bestRunS = 0, bestRunE = nBins - 1, bestLen = -1;
        var runS = -1, gap = 0;
        for (var b2 = 0; b2 < nBins; b2++) {
            if (hist[b2] >= 4) {
                if (runS === -1) runS = b2;
                gap = 0;
                if (b2 - runS > bestLen) {
                    bestLen = b2 - runS;
                    bestRunS = runS;
                    bestRunE = b2;
                }
            } else {
                gap++;
                if (gap > 4) runS = -1;
            }
        }
        var s0 = pMin + (bestRunS / nBins) * span;
        var s1 = pMin + ((bestRunE + 1) / nBins) * span;
        var pa = [meanX + ux * s0, meanY + uy * s0];
        var pb = [meanX + ux * s1, meanY + uy * s1];

        // 单帧确定航向：比较飞机两侧红色像素数，红多侧为未飞终点 (白箭头)，另一侧为最早跳伞起点 (白圆点)
        var pStart = pa;
        var pEnd = pb;
        if (planePt && redPts.count >= 20) {
            var planeS = (planePt[0] - meanX) * ux + (planePt[1] - meanY) * uy;
            var redAheadB = 0;
            var redAheadA = 0;
            for (var rk = 0; rk < redPts.count; rk++) {
                var rx = redPts.xs[rk];
                var ry = redPts.ys[rk];
                if (Math.abs(rx * fnx + ry * fny - fRho) <= 6.0) {
                    var rp = (rx - meanX) * ux + (ry - meanY) * uy;
                    if (rp > planeS + 4) redAheadB++;
                    else if (rp < planeS - 4) redAheadA++;
                }
            }
            if (redAheadA > redAheadB) {
                pStart = pb;
                pEnd = pa;
            }
        }

        var L = hypot2(pEnd[0] - pStart[0], pEnd[1] - pStart[1]);
        var dux = (pEnd[0] - pStart[0]) / Math.max(1e-6, L);
        var duy = (pEnd[1] - pStart[1]) / Math.max(1e-6, L);
        var headingDeg = wrap360(Math.atan2(dux, -duy) * 180.0 / Math.PI);
        var sNow = planePt ? ((planePt[0] - pStart[0]) * dux + (planePt[1] - pStart[1]) * duy) : 0.0;

        return {
            pStart: pStart,
            pEnd: pEnd,
            uVec: [dux, duy],
            L: L,
            headingDeg: headingDeg,
            planePt: planePt,
            sNow: sNow,
            edgeA: edgeA,
            edgeB: edgeB,
            redPx: redCount
        };
    } finally {
        releaseMats([linesMat, allRwMask, lineWhite, rwMask, whiteMask, redRaw, redMask, red2, red1, hsv]);
    }
}

var OPEN_SEA_RAY_COUNT = 72;
var OPEN_SEA_RAY_DX = [];
var OPEN_SEA_RAY_DY = [];
(function initOpenSeaRayTable() {
    for (var i = 0; i < OPEN_SEA_RAY_COUNT; i++) {
        var rad = (i * 5.0) * Math.PI / 180.0;
        OPEN_SEA_RAY_DX.push(Math.sin(rad));
        OPEN_SEA_RAY_DY.push(-Math.cos(rad));
    }
})();

function findBestOpenSeaRay(waterBytes, S, x0, y0) {
    // 72 方向穿透开阔外海射线（deg=0,5..355，步长 1.5px）：
    // 仅认可终点到达有效边界且末端连续纯深海 openSeaSpan >= 10px 的直通外海射线；
    // 叠加 ±5° 扇区安全校验防止擦碰半岛悬崖（如 Z城），彻底淘汰会被滑翔飞越的狭小内湾（如 G港海湾）。
    var step = 1.5;
    var valid = new Array(OPEN_SEA_RAY_COUNT);
    var clearD = new Array(OPEN_SEA_RAY_COUNT);
    var spanD = new Array(OPEN_SEA_RAY_COUNT);
    var endD = new Array(OPEN_SEA_RAY_COUNT);
    var anyValid = false;

    for (var i = 0; i < OPEN_SEA_RAY_COUNT; i++) {
        valid[i] = false;
        clearD[i] = 1e9;
        spanD[i] = 0.0;
        endD[i] = 0.0;

        var dx = OPEN_SEA_RAY_DX[i];
        var dy = OPEN_SEA_RAY_DY[i];
        var d = 0.0;
        var dEnd = 0.0;
        var dLastLand = -1.0;
        var lastWater = false;

        for (var st = 0; st < 400; st++) {
            var ix = Math.round(x0 + dx * d);
            var iy = Math.round(y0 + dy * d);
            if (ix < 0 || ix >= S || iy < 0 || iy >= S) break;
            var isWater = (waterBytes[iy * S + ix] !== 0);
            dEnd = d;
            lastWater = isWater;
            if (!isWater) dLastLand = d;
            d += step;
        }

        if (lastWater) {
            var clr = (dLastLand < 0.0) ? 0.0 : dLastLand;
            var sp = dEnd - clr;
            if (sp >= 4.0) {
                valid[i] = true;
                clearD[i] = clr;
                spanD[i] = sp;
                endD[i] = dEnd;
                anyValid = true;
            }
        }
    }

    if (!anyValid) return null;

    // 二次校验：优先要求 ±5° 邻近射线均直通外海，防止转向 ±5° 误差刮擦半岛角
    var coneValid = new Array(OPEN_SEA_RAY_COUNT);
    var coneClear = new Array(OPEN_SEA_RAY_COUNT);
    var anyCone = false;
    for (var j = 0; j < OPEN_SEA_RAY_COUNT; j++) {
        var jm1 = (j + OPEN_SEA_RAY_COUNT - 1) % OPEN_SEA_RAY_COUNT;
        var jp1 = (j + 1) % OPEN_SEA_RAY_COUNT;
        if (valid[jm1] && valid[j] && valid[jp1]) {
            coneValid[j] = true;
            coneClear[j] = Math.max(clearD[jm1], clearD[j], clearD[jp1]);
            anyCone = true;
        } else {
            coneValid[j] = false;
            coneClear[j] = 1e9;
        }
    }

    var useValid = anyCone ? coneValid : valid;
    var useClear = anyCone ? coneClear : clearD;

    // 严格求全局最小 dLastLand（避免顺序比较引发链式漂移）
    var minClr = 1e9;
    for (var k = 0; k < OPEN_SEA_RAY_COUNT; k++) {
        if (useValid[k] && useClear[k] < minClr) {
            minClr = useClear[k];
        }
    }

    // 在距全局最小 <= 2px 的并列候选里，优先 ±10° 走廊更宽阔且 openSeaSpan 更大的方向
    var bestI = -1;
    var bestWideOk = -1;
    var bestWideBucket = -1e9;
    var bestCapSpan = -1.0;
    var bestNegClear = -1e9;
    var bestRawSpan = -1.0;

    for (var m = 0; m < OPEN_SEA_RAY_COUNT; m++) {
        if (!useValid[m] || useClear[m] > minClr + 2.0) continue;
        var mm2 = (m + OPEN_SEA_RAY_COUNT - 2) % OPEN_SEA_RAY_COUNT;
        var mp2 = (m + 2) % OPEN_SEA_RAY_COUNT;
        var wideOk = (valid[mm2] && valid[mp2]) ? 1 : 0;
        var wideClr = wideOk ? Math.max(useClear[m], clearD[mm2], clearD[mp2]) : 1e9;
        var wideBucket = -Math.round(Math.min(wideClr, minClr + 12.0) / 3.0);
        var capSpan = Math.min(spanD[m], 45.0);
        var negClear = -clearD[m];
        var rawSpan = spanD[m];

        var better = false;
        if (bestI === -1) {
            better = true;
        } else if (wideOk !== bestWideOk) {
            better = (wideOk > bestWideOk);
        } else if (wideBucket !== bestWideBucket) {
            better = (wideBucket > bestWideBucket);
        } else if (Math.abs(capSpan - bestCapSpan) > 1e-6) {
            better = (capSpan > bestCapSpan);
        } else if (Math.abs(negClear - bestNegClear) > 1e-6) {
            better = (negClear > bestNegClear);
        } else if (rawSpan > bestRawSpan) {
            better = true;
        }

        if (better) {
            bestI = m;
            bestWideOk = wideOk;
            bestWideBucket = wideBucket;
            bestCapSpan = capSpan;
            bestNegClear = negClear;
            bestRawSpan = rawSpan;
        }
    }

    if (bestI === -1) return null;
    var bClr = clearD[bestI];
    var bSpan = spanD[bestI];
    var bEnd = endD[bestI];
    var bDeg = bestI * 5.0;
    var dPt = Math.min(bEnd, bClr + Math.min(bSpan * 0.5, 12.0));
    var wx = clamp(Math.round(x0 + OPEN_SEA_RAY_DX[bestI] * dPt), 0, S - 1);
    var wy = clamp(Math.round(y0 + OPEN_SEA_RAY_DY[bestI] * dPt), 0, S - 1);
    return {
        thetaDeg: bDeg,
        dLastLand: bClr,
        coneClear: useClear[bestI],
        openSeaSpan: bSpan,
        dEnd: bEnd,
        waterPt: [wx, wy]
    };
}

var MAP_PROFILES = {
    ERANGEL: { name: 'ERANGEL', vPlane: 4.6, driftPx: 14.0, maxGlidePx: 48.0, vertAirTime: 24.0, glideBaseTime: 42.0, maxDiveGlidePx: 26.0 },
    NUSA:    { name: 'NUSA',    vPlane: 10.5, driftPx: 30.0, maxGlidePx: 140.0, vertAirTime: 17.0, glideBaseTime: 24.0, maxDiveGlidePx: 45.0 },
    LIVIK:   { name: 'LIVIK',   vPlane: 8.5, driftPx: 24.0, maxGlidePx: 100.0, vertAirTime: 20.0, glideBaseTime: 28.0, maxDiveGlidePx: 36.0 },
    SANHOK:  { name: 'SANHOK',  vPlane: 6.5, driftPx: 18.0, maxGlidePx: 80.0, vertAirTime: 22.0, glideBaseTime: 30.0, maxDiveGlidePx: 32.0 },
    KARAKIN: { name: 'KARAKIN', vPlane: 8.5, driftPx: 24.0, maxGlidePx: 100.0, vertAirTime: 20.0, glideBaseTime: 28.0, maxDiveGlidePx: 36.0 },
    VIKENDI: { name: 'VIKENDI', vPlane: 5.5, driftPx: 16.0, maxGlidePx: 70.0, vertAirTime: 23.0, glideBaseTime: 34.0, maxDiveGlidePx: 28.0 }
};

var GLIDE_THEN_DIVE_MIN_OPEN_SEA_PX = 18.0;
var GLIDE_THEN_DIVE_SPEED_PX_PER_SEC = 1.35;
var GLIDE_THEN_DIVE_SAFETY_PX = 7.0;
var GLIDE_THEN_DIVE_MAX_WAIT_SEC = 10.0;

function calcGlideThenDiveSec(dGlide) {
    return clamp((dGlide + GLIDE_THEN_DIVE_SAFETY_PX) / GLIDE_THEN_DIVE_SPEED_PX_PER_SEC, 4.0, 22.0);
}

function calcGlideThenDiveAirTime(dGlide, profile) {
    var glideSec = calcGlideThenDiveSec(dGlide);
    var vertAirTime = (profile && profile.vertAirTime > 0) ? profile.vertAirTime : 24.0;
    return vertAirTime + 0.55 * glideSec;
}

function estimateEarliestLeaveS(flightLength, rawSNow, hadLeaveBeforeMap) {
    var safeRaw = Math.max(0.0, rawSNow || 0.0);
    if (hadLeaveBeforeMap) return safeRaw;
    var minLeaveFloor = Math.min(flightLength * 0.08, 22.0);
    return Math.min(flightLength * 0.85, Math.max(safeRaw, minLeaveFloor));
}

function landCheckThresholdMs(planMode) {
    if (planMode === 'A_VERTICAL_DIVE') return 38000;
    if (planMode === 'B_GLIDE_THEN_DIVE') return 52000;
    return 62000;
}

function computeWaitAfterLeaveMs(plan, hadLeaveBeforeMap, elapsedSinceMapMs) {
    if (!plan) return 0;
    var vPlane = (plan.vPlane > 0) ? plan.vPlane : 4.6;
    var rawWaitDist = Math.max(0.0, plan.sStar - (plan.sNow || 0.0));
    var compensatedDist = (hadLeaveBeforeMap && elapsedSinceMapMs > 0)
        ? Math.max(0.0, rawWaitDist - (elapsedSinceMapMs / 1000.0) * vPlane)
        : rawWaitDist;
    if (compensatedDist > 6.0) {
        return Math.min(62000, Math.round((compensatedDist / vPlane) * 1000.0));
    }
    return 0;
}

function detectMapProfile(img, mapRoi) {
    var def = MAP_PROFILES.ERANGEL;
    if (!img || !mapRoi) return def;
    var innerRoi = clampRegion([
        Math.round(mapRoi[0] + mapRoi[2] * 0.05),
        Math.round(mapRoi[1] + mapRoi[3] * 0.05),
        Math.round(mapRoi[2] * 0.90),
        Math.round(mapRoi[3] * 0.82)
    ], img.width, img.height);
    var res = detectText(img, { region: innerRoi, maxSideLen: 960 });
    var allText = '';
    for (var i = 0; i < res.length; i++) {
        if (res[i] && res[i].label) allText += ' ' + res[i].label;
    }

    var prof = def;
    // 优先匹配海岛，防止冰雪主题海岛的“滑雪场”误判为雪地
    if (/军事基地|核电站|战地医院|天文台|G港|P城|R城|Y城|Z城|S城|M城|N港|G镇|渔村|矿场|洋房|研究所|废墟|靶场|船坞|监狱|防空洞|农场/.test(allText)) {
        prof = MAP_PROFILES.ERANGEL;
    } else if (/火焰村|海角镇|蓝海湾|芭蕉路|粉红沙滩|科学馆|爱心岛|溶洞/.test(allText) || (/船厂/.test(allText) && /新城/.test(allText))) {
        prof = MAP_PROFILES.NUSA;
    } else if (/冰港|石心城|布鲁姆斯特|物流中心|东港|温泉|伐木场|格罗努斯|米德斯坦|瀑布|螃蟹村/.test(allText)) {
        prof = MAP_PROFILES.LIVIK;
    } else if (/天堂度假村|训练基地|派南|祭坛|采石场|一号营地|二号营地|三号营地|椰树林|塔姆帮/.test(allText)) {
        prof = MAP_PROFILES.SANHOK;
    } else if (/旧矿区|绿洲|黑岩镇|风车山/.test(allText)) {
        prof = MAP_PROFILES.KARAKIN;
    } else if (/恐龙乐园|航天基地|城堡|水泥厂|双桥镇|凛冬城/.test(allText)) {
        prof = MAP_PROFILES.VIKENDI;
    }
    log('[MAP] profile=' + prof.name + ' vPlane=' + prof.vPlane + ' driftPx=' + prof.driftPx + ' maxGlidePx=' + prof.maxGlidePx);
    return prof;
}

function calcGlideAirTime(dGlide, profile) {
    var maxGlide = (profile && profile.maxGlidePx > 0) ? profile.maxGlidePx : 60.0;
    var base = (profile && profile.glideBaseTime > 0) ? profile.glideBaseTime : 32.0;
    if (dGlide <= maxGlide) {
        return base + 0.25 * Math.max(0.0, dGlide - 10.0);
    }
    return base + 0.25 * Math.max(0.0, maxGlide - 10.0) + 4.0 * (dGlide - maxGlide);
}

function planMinTimeWaterJump(deepWaterMask, flInfo, mapProfile) {
    var S = deepWaterMask.rows();
    var nonWater = new CV.Mat();
    var distMap = new CV.Mat();
    var profile = (mapProfile && typeof mapProfile === 'object')
        ? mapProfile
        : {
            name: 'CUSTOM',
            vPlane: Math.max(2.5, (typeof mapProfile === 'number' && mapProfile > 0) ? mapProfile : 4.6),
            driftPx: 14.0,
            maxGlidePx: 60.0,
            vertAirTime: 24.0,
            glideBaseTime: 42.0,
            maxDiveGlidePx: 26.0
        };

    try {
        CV.Core.bitwise_not(deepWaterMask, nonWater);
        CV.Imgproc.distanceTransform(nonWater, distMap, CV.Imgproc.DIST_L2, 5);

        var nPix = S * S;
        var distFloats = allocJavaArray(java.lang.Float.TYPE, nPix);
        var waterBytes = allocJavaArray(java.lang.Byte.TYPE, nPix);
        distMap.get(0, 0, distFloats);
        deepWaterMask.get(0, 0, waterBytes);

        var pStart = flInfo.pStart;
        var dux = flInfo.uVec[0];
        var duy = flInfo.uVec[1];
        var L = flInfo.L;
        var sNow = Math.max(0.0, flInfo.sNow || 0.0);
        var vPlane = Math.max(2.5, profile.vPlane || 4.5);

        // 「离开」首次出现即精确位于白圆起点 s=0，直接从 sNow 开始评估
        var sBegin = sNow;
        var sEnd = L * 0.96;
        if (sBegin >= sEnd) {
            sBegin = Math.max(0.0, sEnd - 4.0);
        }

        var DRIFT_PX = profile.driftPx || 14.0;
        var vertAirTime = profile.vertAirTime || 24.0;
        var best = null;
        for (var s = sBegin; s <= sEnd; s += 3.0) {
            var px = clamp(Math.round(pStart[0] + s * dux), 0, S - 1);
            var py = clamp(Math.round(pStart[1] + s * duy), 0, S - 1);
            var D = distFloats[py * S + px];

            var sEff = Math.min(L, s + DRIFT_PX);
            var ex = clamp(Math.round(pStart[0] + sEff * dux), 0, S - 1);
            var ey = clamp(Math.round(pStart[1] + sEff * duy), 0, S - 1);
            var dEff = distFloats[ey * S + ex];

            var sEffExtra = Math.min(L, s + DRIFT_PX * 1.35);
            var ex2 = clamp(Math.round(pStart[0] + sEffExtra * dux), 0, S - 1);
            var ey2 = clamp(Math.round(pStart[1] + sEffExtra * duy), 0, S - 1);
            var dEffExtra = distFloats[ey2 * S + ex2];

            var tWait = Math.max(0.0, (s - sNow) / vPlane);
            var isVert = (D === 0 && dEff === 0 && dEffExtra === 0);

            // 精确分支限界剪枝：任一外海射线越岸距离 dLastLand 必 >= max(0, dEff - 2.0)
            if (best) {
                var lbDist = Math.max(D, Math.max(0.0, dEff - 2.0));
                var lbAir;
                if (isVert) {
                    lbAir = vertAirTime;
                } else if (tWait <= GLIDE_THEN_DIVE_MAX_WAIT_SEC && lbDist <= (profile.maxDiveGlidePx || 26.0)) {
                    lbAir = Math.min(calcGlideThenDiveAirTime(lbDist, profile), calcGlideAirTime(lbDist, profile));
                } else {
                    lbAir = calcGlideAirTime(lbDist, profile);
                }
                if (tWait + lbAir >= best.tTotal) continue;
            }

            // 以 72 方向直通开阔外海射线的 dLastLand 替代会被狭小内湾欺骗的最近单点距离
            var effRay = findBestOpenSeaRay(waterBytes, S, ex, ey);
            var effClearDist = effRay ? effRay.dLastLand : dEff;
            var openSeaSpan = effRay ? effRay.openSeaSpan : 0.0;

            var mode, tAir, diveAfterSec;
            if (isVert) {
                mode = 'A_VERTICAL_DIVE';
                tAir = vertAirTime;
                diveAfterSec = 0.0;
            } else {
                var extraTurnDrift = effRay ? (Math.abs(wrap180(effRay.thetaDeg - flInfo.headingDeg)) / 180.0) * 6.0 : 0.0;
                var dGlide = Math.max(D, effClearDist + extraTurnDrift);
                var fullAir = calcGlideAirTime(dGlide, profile);
                if (effRay &&
                    tWait <= GLIDE_THEN_DIVE_MAX_WAIT_SEC &&
                    dGlide <= (profile.maxDiveGlidePx || 26.0) &&
                    openSeaSpan >= GLIDE_THEN_DIVE_MIN_OPEN_SEA_PX) {
                    var diveSec = calcGlideThenDiveSec(dGlide);
                    var hybridAir = calcGlideThenDiveAirTime(dGlide, profile);
                    if (hybridAir < fullAir) {
                        mode = 'B_GLIDE_THEN_DIVE';
                        tAir = hybridAir;
                        diveAfterSec = diveSec;
                    } else {
                        mode = 'C_FULL_GLIDE';
                        tAir = fullAir;
                        diveAfterSec = -1.0;
                    }
                } else {
                    mode = 'C_FULL_GLIDE';
                    tAir = fullAir;
                    diveAfterSec = -1.0;
                }
            }

            var tTotal = tWait + tAir;
            if (!best || tTotal < best.tTotal) {
                best = {
                    sNow: sNow,
                    sStar: s,
                    sEff: sEff,
                    jumpPt: [px, py],
                    effPt: [ex, ey],
                    distPx: D,
                    effDistPx: dEff,
                    clearDistPx: effClearDist,
                    openSeaSpan: openSeaSpan,
                    effRay: effRay,
                    uEquivS: D / vPlane,
                    tWait: tWait,
                    tAir: tAir,
                    tTotal: tTotal,
                    mode: mode,
                    diveAfterSec: diveAfterSec
                };
            }
        }

        // 优先使用开阔外海射线方向；仅极端情况下无有效外海射线时回退到最近深海像素
        var thetaTarget;
        if (best.effRay) {
            best.waterPt = best.effRay.waterPt;
            thetaTarget = best.effRay.thetaDeg;
        } else {
            var refPt = (best.effDistPx > 0) ? best.effPt : best.jumpPt;
            var jx = refPt[0];
            var jy = refPt[1];
            var bestD2 = 1e18;
            var qx = jx;
            var qy = jy;
            if (best.distPx > 0 || best.effDistPx > 0) {
                for (var wy = 0; wy < S; wy++) {
                    var rowOff = wy * S;
                    var dy = wy - jy;
                    var dy2 = dy * dy;
                    for (var wx = 0; wx < S; wx++) {
                        if (waterBytes[rowOff + wx] !== 0) {
                            var dx = wx - jx;
                            var d2 = dx * dx + dy2;
                            if (d2 < bestD2) {
                                bestD2 = d2;
                                qx = wx;
                                qy = wy;
                            }
                        }
                    }
                }
            }
            best.waterPt = [qx, qy];
            thetaTarget = (qx === jx && qy === jy)
                ? flInfo.headingDeg
                : wrap360(Math.atan2(qx - jx, -(qy - jy)) * 180.0 / Math.PI);
        }

        delete best.effRay;
        best.targetHeadingDeg = thetaTarget;
        best.planeHeadingDeg = flInfo.headingDeg;
        best.relTurnDeg = wrap180(thetaTarget - flInfo.headingDeg);
        best.vPlane = vPlane;
        return best;
    } finally {
        releaseMats([distMap, nonWater]);
    }
}

// ============================================================================
// 9. 短周期满速前飞冲刺线程（0.3s 推满、随时可中断，取代 60s 慢滑）
// ============================================================================
function stopSprintThread() {
    RUNTIME.sprintActive = false;
    if (RUNTIME.sprintThread) {
        try {
            RUNTIME.sprintThread.interrupt();
        } catch (e) {
            // ignore
        }
        RUNTIME.sprintThread = null;
    }
}

function startSprintThread() {
    stopSprintThread();
    RUNTIME.sprintActive = true;
    var jc = getJoystickCoords();
    var jx = jc.joyX;
    var jy = jc.joyY;
    var rawTopY = Math.round(Math.max(SCREEN.H * 0.14, jc.sprintY - SCREEN.H * 0.12));
    var topY = Math.max(10, Math.min(rawTopY, Math.round(jy - SCREEN.H * 0.22)));
    var midY = Math.max(topY, Math.round(Math.min(jy - SCREEN.H * 0.34, topY + SCREEN.H * 0.22)));

    RUNTIME.sprintThread = threads.start(function () {
        while (RUNTIME.sprintActive && !RUNTIME.exiting) {
            try {
                // 垂直折返高位多点路径：前 ~0.3s 冲过满速阈值，剩余 90% 时长全程保持 100% 正前满速且零侧偏
                var rx = clamp(Math.round(jx + randRange(-5, 5)), 10, SCREEN.W - 10);
                var ry = clamp(Math.round(jy + randRange(-5, 5)), 10, SCREEN.H - 10);
                doGesture(
                    CONFIG.SPRINT_CYCLE_MS,
                    [rx, ry],
                    [rx, topY], [rx, midY],
                    [rx, topY], [rx, midY],
                    [rx, topY], [rx, midY],
                    [rx, topY], [rx, midY],
                    [rx, topY], [rx, midY],
                    [rx, topY]
                );
            } catch (e) {
                if (!RUNTIME.sprintActive || RUNTIME.exiting) break;
                sleep(150);
            }
        }
    });
}

// ============================================================================
// 10. 结算总积分与段位提取（支持诱饵分过滤、双行/跨框拼接、全半角与误字归一化）
// ============================================================================
var SCORE_SINGLE_TOTAL_DELTA_RE = /总积分\s*[:：]?\s*\d{3,5}\s*[(（]\s*([+\-–—−一－])\s*(\d{1,3})\s*[)）]/;
var SCORE_SINGLE_DIRECT_RE = /总积分\s*[:：]?\s*[(（]?\s*([+\-–—−一－])\s*(\d{1,3})\s*[)）]?/;
var SCORE_DELTA_RE = /^[(（]?\s*([+\-–—−一－])\s*(\d{1,3})\s*[)）]?$/;
var SCORE_TOTAL_DELTA_RE = /^\d{3,5}\s*[(（]\s*([+\-–—−一－])\s*(\d{1,3})\s*[)）]$/;
var DECOY_SCORE_RE = /排名分|淘汰分|击败分|表现分|活跃分|基础分|加分|生存分|支援分|物资分/;
var RANK_FULL_RE = /(热血青铜|不屈白银|英勇黄金|坚韧铂金|不朽星钻|荣耀皇冠|超级王牌|卓越王牌|传奇王牌|绝世王牌|无敌战神)\s*(\d+星|[IVXⅠⅡⅢⅣⅤ1-5lL|]{1,3})?/;
var RANK_SHORT_RE = /(青铜|白银|黄金|铂金|星钻|皇冠|王牌|战神)\s*(\d+星|[IVXⅠⅡⅢⅣⅤ1-5lL|]{1,3})/;
var RANK_SUFFIX_RE = /^(\d+星|[IVXⅠⅡⅢⅣⅤ1-5lL|]{1,3})$/;
var VALID_ROMAN_TIERS = { I: true, II: true, III: true, IV: true, V: true };
var SHORT_TIER_NAMES = ['青铜', '白银', '黄金', '铂金', '星钻', '皇冠', '王牌', '战神'];
var SETTLE_LOG_RE = /总积分|排名|淘汰|击败|分|青铜|白银|黄金|铂金|星钻|皇冠|王牌|战神|段位|^[+\-–—−一－(（]?\d/;

function logSettleOcr(results, tag) {
    var t = tag || 'SETTLE_OCR';
    if (!results || !results.length) {
        log('[' + t + '] (empty)');
        return;
    }
    var parts = [];
    for (var i = 0; i < results.length && parts.length < 14; i++) {
        var b = results[i];
        if (!b || !b.label || !SETTLE_LOG_RE.test(b.label)) continue;
        var pos = '';
        if (b.bounds && SCREEN.W > 0 && SCREEN.H > 0) {
            var nx = (((b.bounds.left + b.bounds.right) * 0.5) / SCREEN.W).toFixed(2);
            var ny = (((b.bounds.top + b.bounds.bottom) * 0.5) / SCREEN.H).toFixed(2);
            pos = '@(' + nx + ',' + ny + ')';
        }
        parts.push(b.label + pos);
    }
    log('[' + t + '] ' + (parts.length ? parts.join(' | ') : ('(no matching boxes, total=' + results.length + ')')));
}

function extractMatchScore(results) {
    if (!results || !results.length) return null;

    for (var i = 0; i < results.length; i++) {
        var lbl = results[i].label;
        var m = lbl.match(SCORE_SINGLE_TOTAL_DELTA_RE) || lbl.match(SCORE_SINGLE_DIRECT_RE);
        if (m) {
            var sign = (m[1] === '+') ? 1 : -1;
            return sign * parseInt(m[2], 10);
        }
    }

    var anchor = findMatch(results, '总积分');
    if (anchor && anchor.bounds) {
        var ab = anchor.bounds;
        var ax = (ab.left + ab.right) * 0.5;
        var ay = (ab.top + ab.bottom) * 0.5;
        var aw = Math.max(1, ab.right - ab.left);
        var maxDx = Math.max(aw * 1.4, SCREEN.W * 0.11);
        var decoys = [];
        for (var di = 0; di < results.length; di++) {
            var db = results[di];
            if (db !== anchor && db.bounds && DECOY_SCORE_RE.test(db.label)) {
                decoys.push(db);
            }
        }
        var bestVal = null;
        var bestDist = 1e9;
        for (var j = 0; j < results.length; j++) {
            var box = results[j];
            if (box === anchor || !box.bounds) continue;
            var m2 = box.label.match(SCORE_TOTAL_DELTA_RE) || box.label.match(SCORE_DELTA_RE);
            if (!m2) continue;
            var rb = box.bounds;
            var rx = (rb.left + rb.right) * 0.5;
            var ry = (rb.top + rb.bottom) * 0.5;
            var dx = Math.abs(rx - ax);
            var dy = ry - ay;
            if (dx < maxDx && dy >= -SCREEN.H * 0.05 && dy < SCREEN.H * 0.16) {
                var anchorDist = dx + 0.5 * Math.abs(dy);
                var closerToDecoy = false;
                for (var dk = 0; dk < decoys.length; dk++) {
                    var dbb = decoys[dk].bounds;
                    var dcx = (dbb.left + dbb.right) * 0.5;
                    var dcy = (dbb.top + dbb.bottom) * 0.5;
                    if (Math.abs(rx - dcx) + 0.5 * Math.abs(ry - dcy) < anchorDist) {
                        closerToDecoy = true;
                        break;
                    }
                }
                if (closerToDecoy) continue;
                if (anchorDist < bestDist) {
                    bestDist = anchorDist;
                    bestVal = ((m2[1] === '+') ? 1 : -1) * parseInt(m2[2], 10);
                }
            }
        }
        if (bestVal !== null) return bestVal;
    }
    return null;
}

function normalizeRankTierSuffix(raw) {
    if (!raw) return '';
    var s = String(raw).replace(/\s+/g, '');
    if (!s) return '';
    if (s.charAt(s.length - 1) === '星') return s;
    var out = '';
    for (var i = 0; i < s.length; i++) {
        var ch = s.charAt(i);
        if (ch === 'Ⅰ' || ch === '1' || ch === 'l' || ch === 'L' || ch === '|') out += 'I';
        else if (ch === 'Ⅱ' || ch === '2') out += 'II';
        else if (ch === 'Ⅲ' || ch === '3') out += 'III';
        else if (ch === 'Ⅳ' || ch === '4') out += 'IV';
        else if (ch === 'Ⅴ' || ch === '5') out += 'V';
        else out += ch.toUpperCase();
    }
    return VALID_ROMAN_TIERS[out] ? out : '';
}

function findAdjacentRankSuffix(results, anchor) {
    if (!anchor || !anchor.bounds) return '';
    var ab = anchor.bounds;
    var ax = (ab.left + ab.right) * 0.5;
    var ay = (ab.top + ab.bottom) * 0.5;
    var bestSuffix = '';
    var bestDist = 1e9;
    for (var i = 0; i < results.length; i++) {
        var other = results[i];
        if (other === anchor || !other.bounds) continue;
        var m = String(other.label || '').trim().match(RANK_SUFFIX_RE);
        if (!m) continue;
        var ob = other.bounds;
        var ox = (ob.left + ob.right) * 0.5;
        var oy = (ob.top + ob.bottom) * 0.5;
        var dx = Math.abs(ox - ax);
        var dy = oy - ay;
        if (dx < SCREEN.W * 0.14 && dy >= -SCREEN.H * 0.04 && dy < SCREEN.H * 0.10) {
            var norm = normalizeRankTierSuffix(m[1]);
            if (!norm) continue;
            var d = dx + Math.abs(dy);
            if (d < bestDist) {
                bestDist = d;
                bestSuffix = norm;
            }
        }
    }
    return bestSuffix;
}

function extractRankLevel(results) {
    if (!results || !results.length) return null;
    for (var i = 0; i < results.length; i++) {
        var m = results[i].label.match(RANK_FULL_RE);
        if (!m) continue;
        var full = m[1];
        var tierShort = full.length >= 4 ? full.substring(2) : full;
        var inlineSuffix = normalizeRankTierSuffix(m[2] || '');
        if (inlineSuffix || full === '无敌战神') {
            return tierShort + inlineSuffix;
        }
        return tierShort + findAdjacentRankSuffix(results, results[i]);
    }
    for (var j = 0; j < results.length; j++) {
        var m2 = results[j].label.match(RANK_SHORT_RE);
        if (!m2) continue;
        var suffix2 = normalizeRankTierSuffix(m2[2] || '');
        if (suffix2) return m2[1] + suffix2;
    }
    for (var k = 0; k < results.length; k++) {
        var trimmed = String(results[k].label || '').trim();
        var tier = null;
        for (var ti = 0; ti < SHORT_TIER_NAMES.length; ti++) {
            if (trimmed === SHORT_TIER_NAMES[ti]) {
                tier = SHORT_TIER_NAMES[ti];
                break;
            }
        }
        if (!tier) continue;
        if (tier === '战神') return tier;
        var adj = findAdjacentRankSuffix(results, results[k]);
        if (adj) return tier + adj;
    }
    return null;
}

function findCancelFollowButton(img) {
    if (!img) return null;
    var lHit = findMatch(detectText(img, { region: normRegion(0.0, 0.35, 0.38, 0.55), maxSideLen: 640, upscaleForLowRes: true }), '取消跟随');
    if (lHit) return lHit;
    return findMatch(detectText(img, { region: normRegion(0.62, 0.35, 0.38, 0.55), maxSideLen: 640, upscaleForLowRes: true }), '取消跟随');
}

function quitMatchToLobby() {
    stopSprintThread();
    tip('落陆地，退出本局重开');
    log('[GROUND] confirmed on land, quitting match to lobby');
    var returnRoi = normRegion(0.02, 0.85, 0.26, 0.14);
    var confirmRoi = normRegion(0.25, 0.30, 0.50, 0.50);

    for (var attempt = 0; attempt < 2; attempt++) {
        if (RUNTIME.exiting) return false;
        var frame = safeCapture();
        if (!frame) return false;
        var retBtn = null;
        var gearX = 0;
        var gearY = Math.round(SCREEN.H * 0.062);
        try {
            retBtn = findMatch(detectText(frame, { region: returnRoi, maxSideLen: 640, upscaleForLowRes: true }), '返回大厅');
            if (!retBtn) {
                if (attempt === 0) {
                    var mmLeft = resolveMinimapLeftX(frame);
                    gearX = Math.round(clamp(mmLeft - SCREEN.W * 0.032, SCREEN.W * 0.62, SCREEN.W * 0.76));
                } else {
                    gearX = Math.round(SCREEN.W * 0.690);
                }
            }
        } finally {
            safeRecycle(frame);
        }

        if (!retBtn) {
            log('[GROUND] opening in-game settings gear at (' + gearX + ',' + gearY + ') attempt=' + (attempt + 1));
            clickPoint(gearX, gearY, { maxOffset: 4, clickTime: 70 });
            sleep(650);
            var sFrame = safeCapture();
            if (!sFrame) continue;
            var openedSettings = false;
            try {
                retBtn = findMatch(detectText(sFrame, { region: returnRoi, maxSideLen: 640, upscaleForLowRes: true }), '返回大厅');
                if (!retBtn) {
                    var topRes = detectText(sFrame, { region: normRegion(0.04, 0.02, 0.94, 0.22), maxSideLen: 960 });
                    openedSettings = !!findMatch(topRes, '高频设置|基础设置|云端方案管理|辅助瞄准');
                }
            } finally {
                safeRecycle(sFrame);
            }
            if (retBtn) {
                clickMatch(retBtn, { maxOffset: 6, clickTime: 70 });
            } else if (openedSettings) {
                clickNormalized(0.110, 0.935, { maxOffset: 4, clickTime: 70 });
            } else {
                continue;
            }
        } else {
            clickMatch(retBtn, { maxOffset: 6, clickTime: 70 });
        }

        sleep(650);
        var cFrame = safeCapture();
        if (!cFrame) continue;
        var confirmed = false;
        try {
            var cRes = detectText(cFrame, { region: confirmRoi, maxSideLen: 640, upscaleForLowRes: true });
            var isExitApp = !!findMatch(cRes, '退出游戏|离开游戏');
            var okBtn = findMatch(cRes, '确定');
            if (!isExitApp && okBtn) {
                log('[GROUND] confirming quit match dialog');
                clickMatch(okBtn, { maxOffset: 6, clickTime: 70 });
                confirmed = true;
            } else if (!isExitApp && findMatch(cRes, '退出本局|逃跑|返回大厅')) {
                log('[GROUND] confirming quit match dialog via fallback coord');
                clickNormalized(0.572, 0.708, { maxOffset: 5, clickTime: 70 });
                confirmed = true;
            }
        } finally {
            safeRecycle(cFrame);
        }
        if (confirmed) {
            RUNTIME.hasActiveMatch = false;
            RUNTIME.groundStreak = 0;
            RUNTIME.activePlan = null;
            sleep(1500);
            return true;
        }
    }
    log('[WARN] quitMatchToLobby did not see confirmation dialog');
    return false;
}

// ============================================================================
// 11. 辅助按钮查找：离开按钮（开图可见直跳 + 缓存 + 双侧宽搜）
// ============================================================================
function findLeaveButton(img, preferLeftOnly) {
    if (!img) return null;

    // 1. 优先查缓存窄 ROI（若 preferLeftOnly 且缓存位于右侧被地图遮挡则跳过）
    if (CALIB.leaveBtn && (!preferLeftOnly || CALIB.leaveBtn.nx < 0.42)) {
        var cRoi = normRegion(
            clamp(CALIB.leaveBtn.nx - 0.10, 0, 0.85),
            clamp(CALIB.leaveBtn.ny - 0.12, 0, 0.80),
            0.20,
            0.24
        );
        var cRes = detectText(img, { region: cRoi, maxSideLen: 640, upscaleForLowRes: true });
        var cHit = findMatch(cRes, '离开');
        if (cHit) return cHit;
    }

    // 2. 左侧可见区（开大地图时依然全程可见）
    var lRes = detectText(img, { region: normRegion(0.0, 0.38, 0.38, 0.56), maxSideLen: 640, upscaleForLowRes: true });
    var lHit = findMatch(lRes, '离开');
    if (lHit && lHit.bounds) {
        CALIB.leaveBtn = {
            nx: ((lHit.bounds.left + lHit.bounds.right) * 0.5) / SCREEN.W,
            ny: ((lHit.bounds.top + lHit.bounds.bottom) * 0.5) / SCREEN.H
        };
        saveCalib();
        return lHit;
    }

    if (preferLeftOnly) return null;

    // 3. 右侧区（兼容默认右侧跳伞按钮布局）
    var rRes = detectText(img, { region: normRegion(0.55, 0.38, 0.45, 0.56), tier: 'fast' });
    var rHit = findMatch(rRes, '离开');
    if (rHit && rHit.bounds) {
        CALIB.leaveBtn = {
            nx: ((rHit.bounds.left + rHit.bounds.right) * 0.5) / SCREEN.W,
            ny: ((rHit.bounds.top + rHit.bounds.bottom) * 0.5) / SCREEN.H
        };
        saveCalib();
        return rHit;
    }

    return null;
}

function isRegionBright(img, rect, vThresh) {
    if (!img || !img.mat || !rect || rect.length < 4) return 0;
    var r = clampRegion(rect, img.width, img.height);
    var thresh = (typeof vThresh === 'number') ? vThresh : 160;
    var sub = null;
    try {
        sub = img.mat.submat(new CV.Rect(r[0], r[1], r[2], r[3]));
        var ch = sub.channels();
        var rows = r[3];
        var cols = r[2];
        var arr = allocJavaArray(java.lang.Byte.TYPE, rows * cols * ch);
        sub.get(0, 0, arr);
        var bright = 0;
        var total = 0;
        for (var y = 0; y < rows; y += 2) {
            var rowOff = y * cols * ch;
            for (var x = 0; x < cols; x += 2) {
                var o = rowOff + x * ch;
                var c0 = arr[o] & 0xFF;
                var c1 = (ch >= 3) ? (arr[o + 1] & 0xFF) : c0;
                var c2 = (ch >= 3) ? (arr[o + 2] & 0xFF) : c0;
                var mx = c0 > c1 ? c0 : c1;
                if (c2 > mx) mx = c2;
                if (mx > thresh) bright++;
                total++;
            }
        }
        return total > 0 ? (bright / total) : 0;
    } catch (e) {
        return 0;
    } finally {
        releaseMats([sub]);
    }
}

function countYellowRatioInRect(img, rect) {
    if (!img || !img.mat || !rect || rect.length < 4) return 0;
    var r = clampRegion(rect, img.width, img.height);
    var sub = null;
    try {
        sub = img.mat.submat(new CV.Rect(r[0], r[1], r[2], r[3]));
        var ch = sub.channels();
        var rows = r[3];
        var cols = r[2];
        var arr = allocJavaArray(java.lang.Byte.TYPE, rows * cols * ch);
        sub.get(0, 0, arr);
        var yel = 0;
        var total = rows * cols;
        for (var i = 0; i < total; i++) {
            var o = i * ch;
            var rv = (ch >= 3) ? ((MAT_IS_RGBA ? arr[o] : arr[o + 2]) & 0xFF) : (arr[o] & 0xFF);
            var gv = (ch >= 3) ? (arr[o + 1] & 0xFF) : rv;
            var bv = (ch >= 3) ? ((MAT_IS_RGBA ? arr[o + 2] : arr[o]) & 0xFF) : rv;
            if (rv > 180 && gv > 130 && bv < 95) yel++;
        }
        return total > 0 ? (yel / total) : 0;
    } catch (e) {
        return 0;
    } finally {
        releaseMats([sub]);
    }
}

function findBrightCloseX(img, roi) {
    if (!img || !img.mat || !roi) return null;
    var r = clampRegion(roi, img.width, img.height);
    var sub = null;
    var bgr = new CV.Mat();
    var hsv = new CV.Mat();
    var mask = new CV.Mat();
    var labels = new CV.Mat();
    var stats = new CV.Mat();
    var cents = new CV.Mat();
    try {
        sub = img.mat.submat(new CV.Rect(r[0], r[1], r[2], r[3]));
        cvtSourceMatToBgr(sub, bgr);
        CV.Imgproc.cvtColor(bgr, hsv, CV.Imgproc.COLOR_BGR2HSV);
        CV.Core.inRange(hsv, new CV.Scalar(0, 0, 205), new CV.Scalar(180, 45, 255), mask);

        var numL = CV.Imgproc.connectedComponentsWithStats(mask, labels, stats, cents, 8, CV.CvType.CV_32S);
        if (numL <= 1) return null;

        var statArr = allocJavaArray(java.lang.Integer.TYPE, numL * 5);
        var centArr = allocJavaArray(java.lang.Double.TYPE, numL * 2);
        stats.get(0, 0, statArr);
        cents.get(0, 0, centArr);

        var minSide = Math.max(10, Math.round(img.height * 0.018));
        var maxSide = Math.max(minSide + 4, Math.round(img.height * 0.090));
        var best = null;
        for (var i = 1; i < numL; i++) {
            var bw = statArr[i * 5 + 2];
            var bh = statArr[i * 5 + 3];
            var area = statArr[i * 5 + 4];
            if (bw < minSide || bw > maxSide || bh < minSide || bh > maxSide) continue;
            var ar = bw / Math.max(1, bh);
            if (ar < 0.65 || ar > 1.50) continue;
            var fill = area / Math.max(1, bw * bh);
            if (fill < 0.08 || fill > 0.60) continue;
            if (!best || area > best.area) {
                best = {
                    x: Math.round(r[0] + centArr[i * 2]),
                    y: Math.round(r[1] + centArr[i * 2 + 1]),
                    area: area
                };
            }
        }
        return best ? { x: best.x, y: best.y } : null;
    } catch (e) {
        return null;
    } finally {
        releaseMats([cents, stats, labels, mask, hsv, bgr, sub]);
    }
}

function isLobbyScreen(topLeftResults, img) {
    // 极简高确定性大厅锚点：左上出现「开始游戏」且无「匹配中」；传入 img 时再校验按钮亮度过滤活动弹窗黑幕
    var startBtn = findMatch(topLeftResults, '开始游戏');
    if (!startBtn || !!findMatch(topLeftResults, '匹配中')) return false;
    if (img) {
        var checkRect;
        if (startBtn.bounds) {
            checkRect = [
                Math.floor(startBtn.bounds.left),
                Math.floor(startBtn.bounds.top),
                Math.max(8, Math.ceil(startBtn.bounds.right - startBtn.bounds.left)),
                Math.max(8, Math.ceil(startBtn.bounds.bottom - startBtn.bounds.top))
            ];
        } else {
            checkRect = normRegion(0.04, 0.01, 0.14, 0.10);
        }
        if (isRegionBright(img, checkRect, 160) < 0.35) return false;
    }
    return true;
}

function dismissShareRankingOverlay(img) {
    var shareX = findBrightCloseX(img, normRegion(0.83, 0.01, 0.14, 0.12)) || {
        x: Math.round(SCREEN.W * 0.862),
        y: Math.round(SCREEN.H * 0.056)
    };
    tip('关闭分享名次页');
    clickPoint(shareX.x, shareX.y, { maxOffset: 4, clickTime: 70 });
    log('[STARTUP] closed share ranking overlay at (' + shareX.x + ',' + shareX.y + ')');
    return shareX;
}

var SHARE_KEYWORDS = '保存至手机|和平营地|QQ空间|朋友圈|分享战绩';
var SPAWN_BANNER_RE = /军事竞赛|距离.*开始|即将登机/;
var BLACK_ROOM_INFO_RE = /小黑屋说明|已被移入小黑屋|因多次违规|匹配的玩家均为小黑屋|不计算积分和战绩|不触发晋级赛|可对队友造成伤害/;
var CHAT_STRONG_RE = /吉事通|智能助手|AI助手|和平小助手|问问吉莉|随便聊聊|清空对话|开启新对话|新对话|快捷提问|输入消息|输入聊天内容|输入.*问题|按住说话|语音转文字|智能客服|人工客服|猜你想问/;
var CHAT_SOFT_TOKENS = ['吉莉', '光子鸡', '机器人', '发送', '聊天', '回复', '提问', '对话', '助手', '说点什么', '语音输入', '换一换'];

function isTopLeftHudBox(box) {
    if (!box || !box.bounds || SCREEN.W <= 0 || SCREEN.H <= 0) return false;
    var cx = (box.bounds.left + box.bounds.right) * 0.5;
    var cy = (box.bounds.top + box.bounds.bottom) * 0.5;
    return cx < SCREEN.W * 0.22 && cy < SCREEN.H * 0.14;
}

function findTopLeftHudMatch(boxes, pattern) {
    if (!boxes || !boxes.length) return null;
    var re = (pattern instanceof RegExp) ? pattern : new RegExp(pattern);
    for (var i = 0; i < boxes.length; i++) {
        if (isTopLeftHudBox(boxes[i]) && re.test(boxes[i].label)) {
            return boxes[i];
        }
    }
    return null;
}

function hasBottomWhiteYellowModal(img) {
    if (!img) return false;
    var leftBright = isRegionBright(img, normRegion(0.32, 0.82, 0.12, 0.16), 190);
    var rightYellow = countYellowRatioInRect(img, normRegion(0.57, 0.82, 0.12, 0.16));
    return leftBright >= 0.20 && rightYellow >= 0.15;
}

function hasCenterWhiteYellowOkModal(img) {
    if (!img) return false;
    var bodyBright = isRegionBright(img, normRegion(0.32, 0.26, 0.36, 0.38), 175);
    var okYellow = countYellowRatioInRect(img, normRegion(0.45, 0.66, 0.10, 0.09));
    return bodyBright >= 0.35 && okYellow >= 0.12;
}

function isBlackRoomInfoModal(boxes) {
    if (!boxes || !boxes.length) return false;
    var parts = [];
    for (var i = 0; i < boxes.length; i++) {
        if (boxes[i] && boxes[i].label) parts.push(boxes[i].label);
    }
    return BLACK_ROOM_INFO_RE.test(parts.join(' '));
}

function dismissBlackRoomInfoModalIfAny(img) {
    if (!img || !hasCenterWhiteYellowOkModal(img)) return false;
    var modalRes = detectText(img, { region: normRegion(0.28, 0.21, 0.44, 0.58), maxSideLen: 640, upscaleForLowRes: true });
    if (!isBlackRoomInfoModal(modalRes)) return false;
    var okBtn = findMatch(modalRes, '确定');
    tip('关闭小黑屋说明弹窗');
    if (okBtn) clickMatch(okBtn, { maxOffset: 6, clickTime: 70 });
    else clickNormalized(0.500, 0.705, { maxOffset: 6, clickTime: 70 });
    RUNTIME.activityPopupClicks = 0;
    log('[STARTUP] dismissed black-room info modal');
    sleep(450);
    return true;
}

function isChatOrAssistantScreen(boxes) {
    if (!boxes || !boxes.length) return false;
    var parts = [];
    for (var i = 0; i < boxes.length; i++) {
        if (boxes[i] && boxes[i].label) parts.push(boxes[i].label);
    }
    var joined = parts.join(' ');
    if (CHAT_STRONG_RE.test(joined)) return true;
    var softHits = 0;
    for (var j = 0; j < CHAT_SOFT_TOKENS.length; j++) {
        if (joined.indexOf(CHAT_SOFT_TOKENS[j]) !== -1) {
            softHits++;
            if (softHits >= 2) return true;
        }
    }
    return false;
}

function selectEscapeAction(round, backTriggeredExitGame) {
    var m = round % 6;
    var base;
    if (m === 0) base = 'TOP_RIGHT_CLOSE_X';
    else if (m === 1) base = 'SEND_BACK';
    else if (m === 2) base = 'TOP_LEFT_BACK';
    else if (m === 3) base = 'BOTTOM_CANCEL_OR_EDGE';
    else if (m === 4) base = 'DOUBLE_BACK_OR_CORNER_X';
    else base = 'STANDARD_CLOSE_X';
    if (backTriggeredExitGame && base === 'SEND_BACK') return 'TOP_LEFT_BACK';
    return base;
}

function logStuckScreenSummary(img, tag) {
    if (!img) return;
    var top = detectText(img, { region: normRegion(0.0, 0.0, 1.0, 0.18), maxSideLen: 640, upscaleForLowRes: true });
    var mid = detectText(img, { region: normRegion(0.15, 0.25, 0.70, 0.50), maxSideLen: 640, upscaleForLowRes: true });
    var bot = detectText(img, { region: normRegion(0.0, 0.78, 1.0, 0.22), maxSideLen: 640, upscaleForLowRes: true });
    var all = top.concat(mid, bot);
    var seen = {};
    var out = [];
    for (var i = 0; i < all.length && out.length < 16; i++) {
        var lbl = String(all[i].label || '').trim();
        if (!lbl || seen[lbl]) continue;
        seen[lbl] = true;
        out.push(lbl);
    }
    log('[' + tag + '] round=' + RUNTIME.overlayEscapeRound +
        ' backExit=' + RUNTIME.backTriggeredExitGame +
        ' texts=' + (out.length ? out.join(' | ') : '(none)'));
}

function requestStuckRecoveryIfExpired(img, reason) {
    var now = nowMs();
    if (RUNTIME.detectStuckSinceMs === 0) {
        RUNTIME.detectStuckSinceMs = now;
        return false;
    }
    var stuckMs = now - RUNTIME.detectStuckSinceMs;
    if (stuckMs >= CONFIG.DETECT_STUCK_RECOVERY_MS && RUNTIME.overlayEscapeRound >= CONFIG.DETECT_STUCK_MIN_ROUNDS) {
        logStuckScreenSummary(img, 'STUCK_RECOVER');
        recoverStuckGame(reason + ' (' + Math.round(stuckMs / 1000) + 's)');
        return true;
    }
    return false;
}

function runProgressiveEscapeStep(img, reason) {
    if (RUNTIME.detectStuckSinceMs === 0) RUNTIME.detectStuckSinceMs = nowMs();
    if (requestStuckRecoveryIfExpired(img, reason)) return;

    var round = RUNTIME.overlayEscapeRound++;
    if (round === 0 || (round % 3) === 0) {
        logStuckScreenSummary(img, 'STUCK_DIAG');
    }
    var action = selectEscapeAction(round, RUNTIME.backTriggeredExitGame);
    if (action === 'TOP_RIGHT_CLOSE_X') {
        var fbClose = findBrightCloseX(img, normRegion(0.75, 0.01, 0.24, 0.18));
        if (fbClose) {
            tip('尝试关闭未知覆盖页');
            clickPoint(fbClose.x, fbClose.y, { maxOffset: 4, clickTime: 70 });
            log('[ESCAPE] ' + reason + ' round=' + round + ' action=TOP_RIGHT_CLOSE_X at (' + fbClose.x + ',' + fbClose.y + ')');
        } else {
            var tlBackFb = findBrightCloseX(img, normRegion(0.01, 0.01, 0.13, 0.14)) || {
                x: Math.round(SCREEN.W * 0.045),
                y: Math.round(SCREEN.H * 0.055)
            };
            tip('尝试左上返回关闭页面');
            clickPoint(tlBackFb.x, tlBackFb.y, { maxOffset: 4, clickTime: 70 });
            log('[ESCAPE] ' + reason + ' round=' + round + ' action=TOP_LEFT_BACK_FALLBACK at (' + tlBackFb.x + ',' + tlBackFb.y + ')');
        }
    } else if (action === 'SEND_BACK') {
        doBack();
        tip('尝试返回关闭未知页');
        log('[ESCAPE] ' + reason + ' round=' + round + ' action=SEND_BACK');
    } else if (action === 'TOP_LEFT_BACK') {
        var tlBack = findBrightCloseX(img, normRegion(0.01, 0.01, 0.13, 0.14)) || {
            x: Math.round(SCREEN.W * 0.045),
            y: Math.round(SCREEN.H * 0.055)
        };
        tip('尝试左上返回关闭页面');
        clickPoint(tlBack.x, tlBack.y, { maxOffset: 4, clickTime: 70 });
        log('[ESCAPE] ' + reason + ' round=' + round + ' action=TOP_LEFT_BACK at (' + tlBack.x + ',' + tlBack.y + ')');
    } else if (action === 'BOTTOM_CANCEL_OR_EDGE') {
        if (hasBottomWhiteYellowModal(img)) {
            tip('尝试关闭未知弹窗');
            clickNormalized(0.370, 0.905, { maxOffset: 4, clickTime: 70 });
            log('[ESCAPE] ' + reason + ' round=' + round + ' action=BOTTOM_LEFT_CANCEL');
        } else {
            var nx = (Math.floor(round / 6) % 2 === 0) ? 0.965 : 0.035;
            tip('点击边缘关闭浮窗');
            clickNormalized(nx, 0.500, { maxOffset: 4, clickTime: 70 });
            log('[ESCAPE] ' + reason + ' round=' + round + ' action=EDGE_TAP nx=' + nx);
        }
    } else if (action === 'DOUBLE_BACK_OR_CORNER_X') {
        if (!RUNTIME.backTriggeredExitGame) {
            doBack();
            sleep(320);
            doBack();
            tip('连续返回退出覆盖页');
            log('[ESCAPE] ' + reason + ' round=' + round + ' action=DOUBLE_BACK');
        } else {
            tip('尝试右上角关闭页面');
            clickNormalized(0.946, 0.052, { maxOffset: 4, clickTime: 70 });
            log('[ESCAPE] ' + reason + ' round=' + round + ' action=CORNER_X_FALLBACK');
        }
    } else {
        var useOuter = (Math.floor(round / 6) % 2 === 0);
        var sx = useOuter ? 0.946 : 0.851;
        var sy = useOuter ? 0.045 : 0.100;
        tip('尝试关闭覆盖页');
        clickNormalized(sx, sy, { maxOffset: 4, clickTime: 70 });
        log('[ESCAPE] ' + reason + ' round=' + round + ' action=STANDARD_CLOSE_X (' + sx + ',' + sy + ')');
    }
}

function dismissChatOrAssistantIfAny(img, tlRes, bannerRes, popRes) {
    var chatBotRes = detectText(img, { region: normRegion(0.05, 0.78, 0.90, 0.22), maxSideLen: 640, upscaleForLowRes: true });
    var combined = (tlRes || []).concat(bannerRes || [], popRes || [], chatBotRes || []);
    if (!isChatOrAssistantScreen(combined)) return false;

    if (RUNTIME.detectStuckSinceMs === 0) RUNTIME.detectStuckSinceMs = nowMs();
    if (requestStuckRecoveryIfExpired(img, 'chat_assistant_overlay')) return true;

    var topBarRes = detectText(img, { region: normRegion(0.0, 0.0, 1.0, 0.16), maxSideLen: 640, upscaleForLowRes: true });
    var closeTextBtn = findMatch(topBarRes, '返回大厅|退出对话|结束对话|关闭|退出|返回');
    if (closeTextBtn && RUNTIME.overlayEscapeRound < 2) {
        RUNTIME.overlayEscapeRound++;
        tip('关闭聊天助手: ' + closeTextBtn.label);
        clickMatch(closeTextBtn, { maxOffset: 4, clickTime: 70 });
        log('[CHAT] dismissed via top button ' + closeTextBtn.label + ' round=' + RUNTIME.overlayEscapeRound);
        return true;
    }

    var round = RUNTIME.overlayEscapeRound++;
    if (round === 0 || (round % 3) === 0) {
        logStuckScreenSummary(img, 'CHAT_OVERLAY');
    }
    var m = round % 5;
    if (m === 0) {
        if (!RUNTIME.backTriggeredExitGame) {
            doBack();
            tip('返回关闭聊天助手');
            log('[CHAT] sent BACK to dismiss chat/assistant round=' + round);
        } else {
            var tl0 = findBrightCloseX(img, normRegion(0.01, 0.01, 0.13, 0.14)) || {
                x: Math.round(SCREEN.W * 0.045),
                y: Math.round(SCREEN.H * 0.055)
            };
            tip('点击左上返回关闭聊天');
            clickPoint(tl0.x, tl0.y, { maxOffset: 4, clickTime: 70 });
            log('[CHAT] clicked top-left back at (' + tl0.x + ',' + tl0.y + ') round=' + round);
        }
    } else if (m === 1) {
        var tl1 = findBrightCloseX(img, normRegion(0.01, 0.01, 0.13, 0.14)) || {
            x: Math.round(SCREEN.W * 0.045),
            y: Math.round(SCREEN.H * 0.055)
        };
        tip('点击左上返回关闭聊天');
        clickPoint(tl1.x, tl1.y, { maxOffset: 4, clickTime: 70 });
        log('[CHAT] clicked top-left back at (' + tl1.x + ',' + tl1.y + ') round=' + round);
    } else if (m === 2) {
        var tr2 = findBrightCloseX(img, normRegion(0.84, 0.01, 0.15, 0.14)) || {
            x: Math.round(SCREEN.W * 0.946),
            y: Math.round(SCREEN.H * 0.052)
        };
        tip('点击右上关闭聊天');
        clickPoint(tr2.x, tr2.y, { maxOffset: 4, clickTime: 70 });
        log('[CHAT] clicked top-right close at (' + tr2.x + ',' + tr2.y + ') round=' + round);
    } else if (m === 3) {
        if (!RUNTIME.backTriggeredExitGame) {
            doBack();
            sleep(320);
            doBack();
            tip('连续返回关闭聊天与键盘');
            log('[CHAT] sent double BACK to dismiss IME + chat round=' + round);
        } else {
            tip('点击右侧空白关闭聊天');
            clickNormalized(0.965, 0.500, { maxOffset: 4, clickTime: 70 });
            log('[CHAT] clicked right edge fallback round=' + round);
        }
    } else {
        tip('点击边缘收起聊天窗口');
        clickNormalized(0.965, 0.500, { maxOffset: 4, clickTime: 70 });
        log('[CHAT] clicked right edge to close chat drawer round=' + round);
    }
    return true;
}

function dismissStartupOverlayIfAny(img, tlRes, bannerRes) {
    if (!CONFIG.STARTUP_POPUP_DISMISS_ENABLED || !img) return null;
    if (RUNTIME.detectStuckSinceMs === 0) RUNTIME.detectStuckSinceMs = nowMs();

    // 1. 前景模态弹窗优先（防止背景压暗的「立即前往」吞掉前景确认/取消弹窗）
    var popRes = detectText(img, { region: normRegion(0.22, 0.21, 0.56, 0.62), maxSideLen: 640, upscaleForLowRes: true });
    var confirmBtn = findMatch(popRes, '确定');
    var cancelBtn = findMatch(popRes, '取消');
    if (isBlackRoomInfoModal(popRes)) {
        RUNTIME.activityPopupClicks = 0;
        tip('关闭小黑屋说明弹窗');
        if (confirmBtn) clickMatch(confirmBtn, { maxOffset: 6, clickTime: 70 });
        else clickNormalized(0.500, 0.705, { maxOffset: 6, clickTime: 70 });
        log('[STARTUP] dismissed black-room info modal');
        return 'DETECT';
    }
    var isExitMatchPrompt = !!findMatch(popRes, '退出本局|逃跑');
    var isExitGamePrompt = !isExitMatchPrompt && !!findMatch(popRes, '退出游戏|离开游戏|确认退出');
    if (isExitGamePrompt && cancelBtn) {
        RUNTIME.activityPopupClicks = 0;
        RUNTIME.backTriggeredExitGame = true;
        tip('取消退出游戏弹窗');
        clickMatch(cancelBtn, { maxOffset: 6, clickTime: 70 });
        log('[STARTUP] cancelled exit-game prompt (backTriggeredExitGame=true, escapeRound=' + RUNTIME.overlayEscapeRound + ')');
        return 'DETECT';
    }
    var isReconnectPrompt = !!findMatch(popRes, '重新进入竞赛|重新连接|重连|重新进入');
    if (isReconnectPrompt && cancelBtn) {
        RUNTIME.activityPopupClicks = 0;
        tip('放弃残局重连，直接开新局');
        clickMatch(cancelBtn, { maxOffset: 6, clickTime: 70 });
        log('[STARTUP] declined reconnect modal via 取消 to start fresh match');
        RUNTIME.hasActiveMatch = false;
        return 'DETECT';
    }
    var centerBright = (cancelBtn && confirmBtn) ? isRegionBright(img, normRegion(0.32, 0.30, 0.36, 0.32), 170) : 0.0;
    if (!isExitGamePrompt && confirmBtn && (isReconnectPrompt || isExitMatchPrompt || (cancelBtn && centerBright > 0.4))) {
        RUNTIME.activityPopupClicks = 0;
        RUNTIME.overlayEscapeRound++;
        tip('处理弹窗: ' + confirmBtn.label);
        clickMatch(confirmBtn, { maxOffset: 6, clickTime: 70 });
        log('[STARTUP] dismissed foreground modal: ' + confirmBtn.label + ' centerBright=' + centerBright.toFixed(2));
        return 'DETECT';
    }

    // 1.5 聊天 / AI 助手 / 机器人对话覆盖层
    if (dismissChatOrAssistantIfAny(img, tlRes, bannerRes || [], popRes)) {
        return 'DETECT';
    }

    // 2. 个人排名分享覆盖页左侧栏
    var shareLeftRes = detectText(img, { region: normRegion(0.10, 0.84, 0.28, 0.16), maxSideLen: 640, upscaleForLowRes: true });
    if (findMatch(shareLeftRes, SHARE_KEYWORDS)) {
        RUNTIME.activityPopupClicks = 0;
        dismissShareRankingOverlay(img);
        return 'SETTLEMENT';
    }

    // 3. 登录公告弹窗
    var annRes = detectText(img, { region: normRegion(0.15, 0.08, 0.35, 0.38), maxSideLen: 640, upscaleForLowRes: true });
    if (findMatch(annRes, '更新公告|历史修复公告|公告')) {
        if (RUNTIME.overlayEscapeRound >= 3) {
            runProgressiveEscapeStep(img, 'announcement_stuck');
            return 'DETECT';
        }
        RUNTIME.activityPopupClicks = 0;
        RUNTIME.overlayEscapeRound++;
        var annX = findBrightCloseX(img, normRegion(0.75, 0.11, 0.10, 0.10)) || {
            x: Math.round(SCREEN.W * 0.797),
            y: Math.round(SCREEN.H * 0.157)
        };
        tip('关闭公告弹窗');
        clickPoint(annX.x, annX.y, { maxOffset: 4, clickTime: 70 });
        log('[STARTUP] closed announcement popup at (' + annX.x + ',' + annX.y + ') round=' + RUNTIME.overlayEscapeRound);
        return 'DETECT';
    }

    // 3.5 赛事直播弹窗（无右上 X、底部左白右黄双按钮）
    var isTournamentLive = !!findMatch(bannerRes || [], '总决赛|比赛时间|全国大赛|赛事直播|冠军赛|职业联赛');
    if (isTournamentLive) {
        RUNTIME.activityPopupClicks++;
        if (RUNTIME.overlayEscapeRound >= 3) {
            runProgressiveEscapeStep(img, 'tournament_live_stuck');
            return 'DETECT';
        }
        RUNTIME.overlayEscapeRound++;
        if (hasBottomWhiteYellowModal(img) && (RUNTIME.activityPopupClicks % 2) === 1) {
            tip('关闭赛事弹窗');
            clickNormalized(0.370, 0.905, { maxOffset: 4, clickTime: 70 });
            log('[STARTUP] closed tournament live popup via left button clicks=' + RUNTIME.activityPopupClicks);
        } else {
            var closeX = findBrightCloseX(img, normRegion(0.75, 0.01, 0.24, 0.18));
            if (closeX) {
                tip('关闭赛事弹窗');
                clickPoint(closeX.x, closeX.y, { maxOffset: 4, clickTime: 70 });
                log('[STARTUP] closed tournament live popup at (' + closeX.x + ',' + closeX.y + ') clicks=' + RUNTIME.activityPopupClicks);
            } else {
                doBack();
                tip('返回关闭赛事弹窗');
                log('[STARTUP] sent BACK to close tournament live popup clicks=' + RUNTIME.activityPopupClicks);
            }
        }
        return 'DETECT';
    }

    // 4. 居中提示对话框（连续关活动窗 3 次失败后放行取消/确定）
    var hasPromoBtn = !!findMatch(popRes, '立即前往|立即抢号|立即参与|立即领取|前往查看');
    var ignorePromo = RUNTIME.activityPopupClicks >= 3;
    if (!hasPromoBtn || ignorePromo) {
        var pattern = ignorePromo
            ? '确定|取消|我知道了|知道了|暂不需要|返回大厅|退出观战|继续|同意|跳过|重新连接|重连|重新进入|稍后再说'
            : '暂不需要|返回大厅|退出观战|继续|确定|我知道了|知道了|同意|跳过|重新连接|重连|重新进入|稍后再说';
        var popupBtn = findMatch(popRes, pattern);
        if (popupBtn) {
            RUNTIME.activityPopupClicks = 0;
            RUNTIME.overlayEscapeRound++;
            tip('处理弹窗: ' + popupBtn.label);
            clickMatch(popupBtn, { maxOffset: 6, clickTime: 70 });
            log('[STARTUP] dismissed prompt: ' + popupBtn.label + ' ignorePromo=' + ignorePromo + ' round=' + RUNTIME.overlayEscapeRound);
            var isSettleAction = /返回大厅|退出观战|继续/.test(popupBtn.label);
            return (RUNTIME.hasActiveMatch && !isReconnectPrompt && isSettleAction && RUNTIME.settlementNoProgressRounds < 2)
                ? 'SETTLEMENT'
                : 'DETECT';
        }
    }

    // 5. 压暗大厅活动弹窗
    var isDimmedLobby = !!findMatch(tlRes, '开始游戏') && !isLobbyScreen(tlRes, img);
    var brRes = detectText(img, { region: normRegion(0.62, 0.80, 0.36, 0.18), maxSideLen: 640, upscaleForLowRes: true });
    var hasNoMoreToday = !!findMatch(brRes, '今日内不再弹出|不再提示|点击空白处关闭');
    if (isDimmedLobby || hasNoMoreToday || hasPromoBtn) {
        RUNTIME.activityPopupClicks++;
        if (RUNTIME.activityPopupClicks >= 4 || RUNTIME.overlayEscapeRound >= 3) {
            runProgressiveEscapeStep(img, 'dimmed_lobby_popup');
            return 'DETECT';
        }
        RUNTIME.overlayEscapeRound++;
        var actX = findBrightCloseX(img, normRegion(0.78, 0.04, 0.16, 0.16)) || {
            x: Math.round(SCREEN.W * 0.851),
            y: Math.round(SCREEN.H * 0.100)
        };
        tip('关闭活动弹窗');
        clickPoint(actX.x, actX.y, { maxOffset: 4, clickTime: 70 });
        log('[STARTUP] closed lobby activity popup at (' + actX.x + ',' + actX.y + ')' +
            ' (dimmed=' + isDimmedLobby + ', noMore=' + hasNoMoreToday + ', promo=' + hasPromoBtn + ', clicks=' + RUNTIME.activityPopupClicks + ')');
        return 'DETECT';
    }

    // 6. 全屏活动中心页
    var rightTabRes = detectText(img, { region: normRegion(0.88, 0.08, 0.12, 0.45), maxSideLen: 640, upscaleForLowRes: true });
    var isActCenter = !!findMatch(rightTabRes, '活动|资讯');
    if (!isActCenter) {
        var welfareRes = detectText(img, { region: normRegion(0.80, 0.08, 0.20, 0.55), maxSideLen: 640, upscaleForLowRes: true });
        isActCenter = !!findMatch(welfareRes, '重磅福利|玩法福利');
    }
    if (isActCenter) {
        if (RUNTIME.overlayEscapeRound >= 3) {
            runProgressiveEscapeStep(img, 'activity_center_stuck');
            return 'DETECT';
        }
        RUNTIME.activityPopupClicks = 0;
        RUNTIME.overlayEscapeRound++;
        var fullX = findBrightCloseX(img, normRegion(0.91, 0.01, 0.08, 0.09)) || {
            x: Math.round(SCREEN.W * 0.946),
            y: Math.round(SCREEN.H * 0.042)
        };
        tip('关闭活动中心');
        clickPoint(fullX.x, fullX.y, { maxOffset: 4, clickTime: 70 });
        log('[STARTUP] closed fullscreen activity center at (' + fullX.x + ',' + fullX.y + ') round=' + RUNTIME.overlayEscapeRound);
        return 'DETECT';
    }

    // 7. 误停留在设置页或选图页
    if (closeSettingsIfOpened(img)) {
        RUNTIME.activityPopupClicks = 0;
        RUNTIME.overlayEscapeRound++;
        log('[STARTUP] closed stray settings page round=' + RUNTIME.overlayEscapeRound);
        return 'DETECT';
    }
    var mapLeftRes = detectText(img, { region: normRegion(0.02, 0.12, 0.30, 0.35), maxSideLen: 640, upscaleForLowRes: true });
    if (findMatch(mapLeftRes, '经典吃鸡')) {
        RUNTIME.activityPopupClicks = 0;
        RUNTIME.overlayEscapeRound++;
        clickNormalized(0.946, 0.042, { maxOffset: 4, clickTime: 70 });
        log('[STARTUP] closed stray map selector round=' + RUNTIME.overlayEscapeRound);
        return 'DETECT';
    }

    return null;
}

function waitBackToCleanLobby(maxCloseTries) {
    var tries = maxCloseTries || 2;
    var tlRoi = normRegion(0.0, 0.0, 0.34, 0.36);
    for (var i = 0; i <= tries; i++) {
        var img = safeCapture();
        if (img) {
            try {
                var tlRes = detectText(img, { region: tlRoi, tier: 'fast' });
                if (isLobbyScreen(tlRes, img)) return true;
            } finally {
                safeRecycle(img);
            }
        }
        if (i < tries) {
            clickNormalized(0.946, 0.045, { maxOffset: 4, clickTime: 65 });
            sleep(750);
        }
    }
    return false;
}

function ensureLowestFrameRate() {
    if (!CONFIG.STARTUP_SET_LOWEST_FPS) return;
    tip('自动切换最低帧率');

    // 1. 点击右下角菜单 ^ 打开抽屉并定位「设置」
    var settingsHit = null;
    for (var mt = 0; mt < 2; mt++) {
        clickNormalized(0.940, 0.966, { maxOffset: 4, clickTime: 65 });
        sleep(750);
        var mImg = safeCapture();
        if (mImg) {
            try {
                var drawerRes = detectText(mImg, { region: normRegion(0.70, 0.05, 0.30, 0.45), maxSideLen: 640, upscaleForLowRes: true });
                settingsHit = findMatch(drawerRes, '设置');
                if (settingsHit) break;
            } finally {
                safeRecycle(mImg);
            }
        }
    }
    if (settingsHit && settingsHit.bounds) {
        clickMatch(settingsHit, { maxOffset: 5, clickTime: 65 });
    } else {
        clickNormalized(0.905, 0.145, { maxOffset: 5, clickTime: 65 });
    }
    sleep(900);

    // 2. 确认进入设置页并点击「画面」
    var gfxHit = null;
    var inSettings = false;
    var sImg = safeCapture();
    if (sImg) {
        try {
            var sideRes = detectText(sImg, { region: normRegion(0.87, 0.06, 0.13, 0.70), maxSideLen: 640, upscaleForLowRes: true });
            gfxHit = findMatch(sideRes, '画面');
            inSettings = !!(gfxHit || findMatch(sideRes, '基础'));
        } finally {
            safeRecycle(sImg);
        }
    }
    if (!inSettings) {
        log('[SETUP] settings page did not open, returning to lobby');
        waitBackToCleanLobby(2);
        return;
    }
    if (gfxHit && gfxHit.bounds) {
        clickMatch(gfxHit, { maxOffset: 5, clickTime: 65 });
    } else {
        clickNormalized(0.930, 0.280, { maxOffset: 5, clickTime: 65 });
    }
    sleep(750);

    // 3. 在画面设置「帧数设置」下方寻找并点击「低」
    var via = 'fallback';
    var gImg = safeCapture();
    var inGraphics = false;
    var lowHit = null;
    if (gImg) {
        try {
            var hdrRes = detectText(gImg, { region: normRegion(0.04, 0.12, 0.55, 0.45), maxSideLen: 640, upscaleForLowRes: true });
            var fpsLabel = findMatch(hdrRes, '帧数设置');
            inGraphics = !!(fpsLabel || findMatch(hdrRes, '画面品质'));
            if (inGraphics) {
                var rowY = (fpsLabel && fpsLabel.bounds)
                    ? clamp(fpsLabel.bounds.bottom / SCREEN.H, 0.30, 0.50)
                    : 0.40;
                var lowRes = detectText(gImg, {
                    region: normRegion(0.04, rowY, 0.26, 0.14),
                    maxSideLen: 640,
                    upscaleForLowRes: true
                });
                lowHit = findMatch(lowRes, '低', { exact: true });
            }
        } finally {
            safeRecycle(gImg);
        }
    }
    if (lowHit && lowHit.bounds) {
        clickMatch(lowHit, { maxOffset: 4, clickTime: 65 });
        via = 'ocr';
    } else if (inGraphics) {
        clickNormalized(0.098, 0.470, { maxOffset: 4, clickTime: 65 });
        via = 'fallback';
    } else {
        log('[SETUP] graphics tab not detected, skipping frame rate click');
        waitBackToCleanLobby(2);
        return;
    }
    sleep(550);

    // 4. 若弹出确认框则点「确定」
    var cImg = safeCapture();
    if (cImg) {
        try {
            var cRes = detectText(cImg, { region: normRegion(0.25, 0.35, 0.50, 0.40), maxSideLen: 640, upscaleForLowRes: true });
            var cOk = findMatch(cRes, '确定');
            if (cOk) {
                clickMatch(cOk, { maxOffset: 5, clickTime: 65 });
                sleep(400);
            }
        } finally {
            safeRecycle(cImg);
        }
    }

    log('[SETUP] switched frame rate to 低 (via ' + via + ')');
    clickNormalized(0.946, 0.045, { maxOffset: 4, clickTime: 65 });
    sleep(750);
    waitBackToCleanLobby(1);
}

function ensureClassicErangelSoloSquad() {
    if (!CONFIG.STARTUP_SELECT_CLASSIC_ERANGEL_SOLO_SQUAD) return;
    tip('选择经典海岛四人关匹配');

    // 1. 打开大厅左上角选图卡片
    var entered = false;
    var classicBtn = null;
    for (var ot = 0; ot < 2; ot++) {
        clickNormalized(0.110, 0.190, { maxOffset: 6, clickTime: 65 });
        sleep(950);
        var mImg = safeCapture();
        if (mImg) {
            try {
                var leftRes = detectText(mImg, { region: normRegion(0.02, 0.12, 0.32, 0.35), maxSideLen: 640, upscaleForLowRes: true });
                classicBtn = findMatch(leftRes, '经典吃鸡');
                var topRes = detectText(mImg, { region: normRegion(0.55, 0.00, 0.35, 0.10), maxSideLen: 640, upscaleForLowRes: true });
                if (classicBtn || findMatch(topRes, '自动匹配队友')) {
                    entered = true;
                    break;
                }
                var tabRes = detectText(mImg, { region: normRegion(0.02, 0.00, 0.35, 0.10), maxSideLen: 640, upscaleForLowRes: true });
                var peaceTab = findMatch(tabRes, '和平精英');
                if (peaceTab) {
                    clickMatch(peaceTab, { maxOffset: 5, clickTime: 65 });
                    sleep(600);
                    entered = true;
                    break;
                }
            } finally {
                safeRecycle(mImg);
            }
        }
    }
    if (!entered) {
        log('[SETUP] map selector did not open, returning to lobby');
        waitBackToCleanLobby(1);
        return;
    }

    // 2. 点击「经典吃鸡」
    if (classicBtn && classicBtn.bounds) {
        clickMatch(classicBtn, { maxOffset: 5, clickTime: 65 });
    } else {
        clickNormalized(0.115, 0.255, { maxOffset: 5, clickTime: 65 });
    }
    sleep(650);

    // 3. 确认处于排位（仅当顶栏显示“切换经典排位”时点击切换）
    var rImg = safeCapture();
    if (rImg) {
        try {
            var swRes = detectText(rImg, { region: normRegion(0.50, 0.00, 0.20, 0.10), maxSideLen: 640, upscaleForLowRes: true });
            var swRank = findMatch(swRes, '切换经典排位');
            if (swRank) {
                clickMatch(swRank, { maxOffset: 4, clickTime: 65 });
                sleep(600);
                log('[SETUP] switched to classic ranked mode');
            }
        } finally {
            safeRecycle(rImg);
        }
    }

    // 4. 2x3 地图网格严格单选「经典海岛」（已选不反选，并取消勾选其他地图如主题海岛）
    var mapSlots = [
        { tag: 'r0c0', x0: 0.547, x1: 0.748, y0: 0.080, y1: 0.320 },
        { tag: 'r0c1', x0: 0.753, x1: 0.955, y0: 0.080, y1: 0.320 },
        { tag: 'r1c0', x0: 0.547, x1: 0.748, y0: 0.335, y1: 0.575 },
        { tag: 'r1c1', x0: 0.753, x1: 0.955, y0: 0.335, y1: 0.575 },
        { tag: 'r2c0', x0: 0.547, x1: 0.748, y0: 0.590, y1: 0.830 },
        { tag: 'r2c1', x0: 0.753, x1: 0.955, y0: 0.590, y1: 0.830 }
    ];
    var erangelSlotIdx = 1; // 默认 r0c1
    var erangelHit = null;
    var needSelectErangel = false;
    var erPrevYellow = 0;
    var mapImg = safeCapture();
    if (mapImg) {
        try {
            var mapRes = detectText(mapImg, { region: normRegion(0.52, 0.08, 0.46, 0.80), maxSideLen: 960, upscaleForLowRes: true });
            erangelHit = findMatch(mapRes, '经典海岛', { exact: true }) || findMatch(mapRes, '经典海岛');
            if (erangelHit && erangelHit.bounds) {
                var hnx = ((erangelHit.bounds.left + erangelHit.bounds.right) * 0.5) / SCREEN.W;
                var hny = ((erangelHit.bounds.top + erangelHit.bounds.bottom) * 0.5) / SCREEN.H;
                for (var si = 0; si < mapSlots.length; si++) {
                    var ms = mapSlots[si];
                    if (hnx >= ms.x0 - 0.03 && hnx <= ms.x1 + 0.03 && hny >= ms.y0 - 0.03 && hny <= ms.y1 + 0.03) {
                        erangelSlotIdx = si;
                        break;
                    }
                }
            }
            var erSlot = mapSlots[erangelSlotIdx];
            erPrevYellow = countYellowRatioInRect(mapImg, normRegion(erSlot.x0, erSlot.y0, 0.042, 0.082));
            needSelectErangel = erPrevYellow < 0.10;
        } finally {
            safeRecycle(mapImg);
        }
    }
    if (needSelectErangel) {
        var erS = mapSlots[erangelSlotIdx];
        if (erangelHit && erangelHit.bounds) {
            clickMatch(erangelHit, { maxOffset: 6, clickTime: 65 });
        } else {
            clickNormalized((erS.x0 + erS.x1) * 0.5, (erS.y0 + erS.y1) * 0.5, { maxOffset: 6, clickTime: 65 });
        }
        log('[SETUP] selected 经典海岛 slot=' + erS.tag + ' prevYellow=' + erPrevYellow.toFixed(3));
        sleep(450);
    } else {
        log('[SETUP] 经典海岛 already checked slot=' + mapSlots[erangelSlotIdx].tag + ' yellow=' + erPrevYellow.toFixed(3));
    }

    var uImg = safeCapture();
    if (uImg) {
        var uncheckList = [];
        try {
            for (var ui = 0; ui < mapSlots.length; ui++) {
                if (ui === erangelSlotIdx) continue;
                var sl = mapSlots[ui];
                var yr = countYellowRatioInRect(uImg, normRegion(sl.x0, sl.y0, 0.042, 0.082));
                if (yr >= 0.10) {
                    uncheckList.push({ slot: sl, ratio: yr });
                }
            }
        } finally {
            safeRecycle(uImg);
        }
        for (var uk = 0; uk < uncheckList.length && !RUNTIME.exiting; uk++) {
            var uItem = uncheckList[uk];
            clickNormalized((uItem.slot.x0 + uItem.slot.x1) * 0.5, (uItem.slot.y0 + uItem.slot.y1) * 0.5, { maxOffset: 6, clickTime: 65 });
            log('[SETUP] unchecked other map slot=' + uItem.slot.tag + ' yellow=' + uItem.ratio.toFixed(3));
            sleep(400);
        }
    }

    // 5. 确认顶右为「四人」（不含「四人」则点开下拉选「4」后收起）
    var needSquad4 = false;
    var sqImg = safeCapture();
    if (sqImg) {
        try {
            var sqRes = detectText(sqImg, { region: normRegion(0.76, 0.00, 0.18, 0.10), maxSideLen: 640, upscaleForLowRes: true });
            needSquad4 = !findMatch(sqRes, '四人|4人');
        } finally {
            safeRecycle(sqImg);
        }
    }
    if (needSquad4) {
        clickNormalized(0.862, 0.042, { maxOffset: 4, clickTime: 65 });
        sleep(550);
        clickNormalized(0.869, 0.309, { maxOffset: 4, clickTime: 65 });
        sleep(450);
        clickNormalized(0.862, 0.042, { maxOffset: 4, clickTime: 65 });
        sleep(400);
        log('[SETUP] selected 4-player squad');
    }

    // 6. 检查并关闭「自动匹配队友」（最多 3 次校验，首次精准点勾选框中心）
    var autoMatchOff = false;
    for (var at = 0; at < 3; at++) {
        if (RUNTIME.exiting) return;
        var aImg = safeCapture();
        if (!aImg) break;
        var needToggle = false;
        var clickPt = null;
        var ratio = 0;
        try {
            var amRes = detectText(aImg, { region: normRegion(0.60, 0.00, 0.25, 0.10), maxSideLen: 640, upscaleForLowRes: true });
            var matchHit = findMatch(amRes, '自动匹配队友');
            var boxW = Math.round(SCREEN.W * 0.028);
            var boxRect = (matchHit && matchHit.bounds)
                ? [
                    Math.max(0, Math.floor(matchHit.bounds.left - boxW)),
                    Math.max(0, Math.floor(matchHit.bounds.top - SCREEN.H * 0.012)),
                    Math.max(4, boxW),
                    Math.max(4, Math.round(SCREEN.H * 0.052))
                ]
                : [
                    Math.round(SCREEN.W * 0.680),
                    Math.round(SCREEN.H * 0.015),
                    Math.max(4, Math.round(SCREEN.W * 0.030)),
                    Math.max(4, Math.round(SCREEN.H * 0.052))
                ];
            ratio = countYellowRatioInRect(aImg, boxRect);
            if (ratio >= 0.012) {
                needToggle = true;
                var tx = (at === 0 && matchHit && matchHit.bounds)
                    ? Math.max(4, Math.round(boxRect[0] + boxRect[2] * 0.5))
                    : Math.round(SCREEN.W * 0.695);
                var ty = (at === 0 && matchHit && matchHit.bounds)
                    ? Math.round((matchHit.bounds.top + matchHit.bounds.bottom) * 0.5)
                    : Math.round(SCREEN.H * 0.040);
                clickPt = { x: tx, y: ty };
            } else {
                autoMatchOff = true;
            }
        } finally {
            safeRecycle(aImg);
        }
        if (!needToggle) {
            log('[SETUP] auto-match off confirmed (try=' + (at + 1) + ', yellow=' + ratio.toFixed(3) + ')');
            break;
        }
        clickPoint(clickPt.x, clickPt.y, { maxOffset: 2, clickTime: 65 });
        log('[SETUP] toggled auto-match off (try=' + (at + 1) + ', yellow=' + ratio.toFixed(3) + ', pt=(' + clickPt.x + ',' + clickPt.y + '))');
        sleep(550);
    }

    // 7. 点击右下角黄色「确定」返回大厅
    var cfHit = null;
    var fImg = safeCapture();
    if (fImg) {
        try {
            var cfRes = detectText(fImg, { region: normRegion(0.80, 0.86, 0.19, 0.13), maxSideLen: 640, upscaleForLowRes: true });
            cfHit = findMatch(cfRes, '确定');
        } finally {
            safeRecycle(fImg);
        }
    }
    if (cfHit && cfHit.bounds) {
        clickMatch(cfHit, { maxOffset: 5, clickTime: 65 });
    } else {
        clickNormalized(0.900, 0.938, { maxOffset: 5, clickTime: 65 });
    }
    sleep(850);
    if (!waitBackToCleanLobby(1)) {
        clickNormalized(0.946, 0.042, { maxOffset: 4, clickTime: 65 });
        sleep(600);
    }

    if (autoMatchOff) {
        RUNTIME.mapSetupDone = true;
        log('[SETUP] classic Erangel 4-player + auto-match off confirmed');
    } else {
        log('[WARN] classic Erangel setup finished, auto-match off unconfirmed');
    }
}

function runLobbyStartupSetup() {
    if (!CONFIG.STARTUP_LOBBY_SETUP_ENABLED) return;
    if (!RUNTIME.fpsSetupDone) {
        RUNTIME.fpsSetupDone = true;
        try {
            ensureLowestFrameRate();
        } catch (e1) {
            log('[WARN] ensureLowestFrameRate failed: ' + e1);
            waitBackToCleanLobby(2);
        }
    }
    if (RUNTIME.exiting) return;
    if (!RUNTIME.mapSetupDone) {
        try {
            ensureClassicErangelSoloSquad();
        } catch (e2) {
            log('[WARN] ensureClassicErangelSoloSquad failed: ' + e2);
            waitBackToCleanLobby(2);
        }
    }
}

// ============================================================================
// 12. 统一容错状态机各状态处理器（遵循少而精准核心锚点原则）
// ============================================================================
function handleDetect() {
    var t0 = nowMs();
    var img = safeCapture();
    if (!img) {
        sleep(500);
        return STATE.DETECT;
    }

    try {
        var tlRoi = normRegion(0.0, 0.0, 0.34, 0.36);
        var botRoi = normRegion(0.35, 0.85, 0.65, 0.15);
        var actRoi = normRegion(0.65, 0.50, 0.35, 0.45);
        var bannerRoi = normRegion(0.28, 0.00, 0.44, 0.20);

        if (dismissBlackRoomInfoModalIfAny(img)) {
            RUNTIME.unknownDetectTicks = 0;
            return STATE.DETECT;
        }

        // 1. 先查底部结算/分享条（低分 2x 上采样 + 聊天页排除与无进展乒乓保护）
        var botRes = detectText(img, { region: botRoi, maxSideLen: 640, upscaleForLowRes: true });
        var strongSettleHit = findMatch(botRes, '返回大厅|退出观战');
        var softSettleHit = (!strongSettleHit && RUNTIME.settlementNoProgressRounds < 2)
            ? findMatch(botRes, RUNTIME.hasActiveMatch ? '继续|暂不需要|确定' : '继续|暂不需要')
            : null;
        if ((strongSettleHit || softSettleHit) && !isChatOrAssistantScreen(botRes)) {
            RUNTIME.unknownDetectTicks = 0;
            RUNTIME.activityPopupClicks = 0;
            log('[STATE] DETECT -> SETTLEMENT (' + (nowMs() - t0) + 'ms)');
            return STATE.SETTLEMENT;
        }
        if (findMatch(botRes, SHARE_KEYWORDS)) {
            RUNTIME.unknownDetectTicks = 0;
            RUNTIME.activityPopupClicks = 0;
            dismissShareRankingOverlay(img);
            sleep(500);
            return STATE.SETTLEMENT;
        }

        // 2. 左上角大厅/匹配锚点
        var tlRes = detectText(img, { region: tlRoi, maxSideLen: 640, upscaleForLowRes: true });
        if (findMatch(tlRes, '匹配中')) {
            clearDetectStuckState();
            RUNTIME.settlementNoProgressRounds = 0;
            log('[STATE] DETECT -> MATCHING (' + (nowMs() - t0) + 'ms)');
            return STATE.MATCHING;
        }
        if (isLobbyScreen(tlRes, img)) {
            clearDetectStuckState();
            RUNTIME.settlementNoProgressRounds = 0;
            log('[STATE] DETECT -> LOBBY (' + (nowMs() - t0) + 'ms)');
            tip('已识别大厅');
            if (!RUNTIME.startupGraceDone) {
                RUNTIME.startupGraceDone = true;
                sleep(CONFIG.INIT_STARTUP_GRACE_MS);
            }
            return STATE.LOBBY;
        }

        // 3. 水下按钮锚点
        var wRes = detectWaterButtons(img, actRoi);
        if (wRes.diveHit || wRes.floatHit) {
            clearDetectStuckState();
            RUNTIME.settlementNoProgressRounds = 0;
            markProgress();
            log('[STATE] DETECT -> DIVING (' + (nowMs() - t0) + 'ms)');
            return STATE.DIVING;
        }

        // 4. 机舱 / 跳伞 / 出生岛锚点（限定左上真实 HUD 坐标，防赛事直播内嵌视频误触发）
        if (findTopLeftHudMatch(tlRes, '舱内')) {
            clearDetectStuckState();
            RUNTIME.settlementNoProgressRounds = 0;
            RUNTIME.groundStreak = 0;
            markProgress();
            log('[STATE] DETECT -> ON_PLANE (' + (nowMs() - t0) + 'ms)');
            return STATE.ON_PLANE;
        }
        if (findTopLeftHudMatch(tlRes, '剩余')) {
            clearDetectStuckState();
            RUNTIME.settlementNoProgressRounds = 0;
            var midCabinRes = detectText(img, { region: normRegion(0.15, 0.30, 0.40, 0.25), maxSideLen: 640, upscaleForLowRes: true });
            var followBtn = findCancelFollowButton(img);
            if (findMatch(midCabinRes, '舱内') || findLeaveButton(img, false) || followBtn) {
                RUNTIME.groundStreak = 0;
                markProgress();
                if (followBtn) {
                    clickMatch(followBtn, { maxOffset: 6, clickTime: 70 });
                    log('[STATE] DETECT cancelled teammate follow -> ON_PLANE');
                    sleep(250);
                } else {
                    log('[STATE] DETECT -> ON_PLANE (' + (nowMs() - t0) + 'ms)');
                }
                return STATE.ON_PLANE;
            }
            if (hasPositiveAirborneHud(img)) {
                RUNTIME.groundStreak = 0;
                markProgress();
                log('[STATE] DETECT -> FLYING (' + (nowMs() - t0) + 'ms)');
                return STATE.FLYING;
            }
            RUNTIME.groundStreak = (RUNTIME.groundStreak || 0) + 1;
            log('[STATE] DETECT: on ground streak=' + RUNTIME.groundStreak + ' (剩余 without 舱内/离开/airborne)');
            if (RUNTIME.groundStreak >= 3) {
                safeRecycle(img);
                img = null;
                quitMatchToLobby();
                return STATE.DETECT;
            }
            tip('疑似落陆地，复核后退出重开');
            sleep(1500);
            return STATE.DETECT;
        }
        RUNTIME.groundStreak = 0;
        if (findTopLeftHudMatch(tlRes, '人数')) {
            clearDetectStuckState();
            RUNTIME.settlementNoProgressRounds = 0;
            markProgress();
            log('[STATE] DETECT -> SPAWN_ISLAND (' + (nowMs() - t0) + 'ms)');
            return STATE.SPAWN_ISLAND;
        }

        // 5. 出生岛顶部横幅快速通道
        var bannerRes = detectText(img, { region: bannerRoi, maxSideLen: 640, upscaleForLowRes: true });
        for (var bi = 0; bi < bannerRes.length; bi++) {
            if (SPAWN_BANNER_RE.test(bannerRes[bi].label)) {
                clearDetectStuckState();
                RUNTIME.settlementNoProgressRounds = 0;
                markProgress();
                log('[STATE] DETECT -> SPAWN_ISLAND (banner, ' + (nowMs() - t0) + 'ms)');
                return STATE.SPAWN_ISLAND;
            }
        }

        // 6. 启动公告 / 弹窗 / 聊天 AI 助手 / 赛事直播 / 误停留子页 自动关闭
        if (RUNTIME.detectStuckSinceMs === 0) RUNTIME.detectStuckSinceMs = nowMs();
        var overlayAction = dismissStartupOverlayIfAny(img, tlRes, bannerRes);
        if (overlayAction === 'SETTLEMENT') {
            RUNTIME.unknownDetectTicks = 0;
            sleep(400);
            return STATE.SETTLEMENT;
        }
        if (overlayAction === 'DETECT') {
            RUNTIME.unknownDetectTicks = 0;
            sleep(1200);
            return STATE.DETECT;
        }

        // 7. 未知覆盖页每 6 轮触发多策略渐进逃逸
        RUNTIME.unknownDetectTicks = (RUNTIME.unknownDetectTicks || 0) + 1;
        if (RUNTIME.unknownDetectTicks >= 6) {
            RUNTIME.unknownDetectTicks = 0;
            runProgressiveEscapeStep(img, 'unknown_screen');
            sleep(700);
            return STATE.DETECT;
        }

        tip('等待识别界面...');
        sleep(CONFIG.DETECT_POLL_MS);
        return STATE.DETECT;
    } finally {
        safeRecycle(img);
    }
}

function handleLobby() {
    RUNTIME.groundStreak = 0;
    runLobbyStartupSetup();

    RUNTIME.activePlan = null;
    RUNTIME.pendingWaterButtons = null;
    RUNTIME.scoreRecordedForMatch = false;
    RUNTIME.levelRecordedForMatch = false;
    RUNTIME.matchTimer = newMatchTimer();
    markPhase('MATCHING');
    tip('准备开始游戏');

    var img = safeCapture();
    if (!img) {
        sleep(400);
        return STATE.DETECT;
    }

    try {
        var tlRoi = normRegion(0.0, 0.0, 0.34, 0.36);
        var tlRes = detectText(img, { region: tlRoi, maxSideLen: 640, upscaleForLowRes: true });
        if (findMatch(tlRes, '匹配中')) {
            RUNTIME.hasActiveMatch = true;
            return STATE.MATCHING;
        }
        if (!isLobbyScreen(tlRes, img)) {
            log('[LOBBY] lobby obscured or dimmed before clicking start -> DETECT');
            return STATE.DETECT;
        }
        var startBtn = findMatch(tlRes, '开始游戏');
        if (startBtn) {
            clickMatch(startBtn, { maxOffset: 8, clickTime: 70 });
            sleep(750);
            return STATE.MATCHING;
        }
        return STATE.DETECT;
    } finally {
        safeRecycle(img);
    }
}

function handleMatching() {
    markPhase('MATCHING');
    tip('等待匹配');
    var matchStartAt = nowMs();
    var enterAt = matchStartAt;
    var startClicks = 0;
    var tlRoi = normRegion(0.0, 0.0, 0.34, 0.36);
    var missedFrames = 0;
    var inMatchingQueue = false;

    while (!RUNTIME.exiting) {
        if (nowMs() - enterAt > 180000) {
            log('[MATCH] total timeout 180s -> DETECT');
            return STATE.DETECT;
        }
        var img = safeCapture();
        if (!img) {
            sleep(400);
            continue;
        }

        var nextState = null;
        try {
            var tlRes = detectText(img, { region: tlRoi, maxSideLen: 640, upscaleForLowRes: true });
            if (findMatch(tlRes, '剩余|舱内')) {
                nextState = STATE.ON_PLANE;
            } else if (findMatch(tlRes, '人数')) {
                nextState = STATE.SPAWN_ISLAND;
            } else {
                var startBtn = findMatch(tlRes, '开始游戏');
                var matchingBtn = findMatch(tlRes, '匹配中');

                if (startBtn && !matchingBtn) {
                    inMatchingQueue = false;
                    if (!isLobbyScreen(tlRes, img) || startClicks >= 3) {
                        log('[MATCH] dimmed lobby or startClicks=' + startClicks + ' without matching -> DETECT');
                        nextState = STATE.DETECT;
                    } else {
                        startClicks++;
                        tip('重触开始游戏 (' + startClicks + '/3)');
                        clickMatch(startBtn, { maxOffset: 8, clickTime: 70 });
                        matchStartAt = nowMs();
                        missedFrames = 0;
                        sleep(1200);
                    }
                } else if (matchingBtn) {
                    startClicks = 0;
                    missedFrames = 0;
                    RUNTIME.hasActiveMatch = true;
                    if (!inMatchingQueue) {
                        markProgress();
                    }
                    inMatchingQueue = true;
                    if (nowMs() - matchStartAt > CONFIG.REMATCH_TIMEOUT_MS) {
                        tip('匹配超时重排');
                        clickMatch(matchingBtn, { maxOffset: 6, clickTime: 70 });
                        sleep(500);
                        var img2 = safeCapture();
                        if (img2) {
                            try {
                                var r2 = detectText(img2, { region: tlRoi, maxSideLen: 640, upscaleForLowRes: true });
                                var s2 = findMatch(r2, '开始游戏');
                                if (s2) clickMatch(s2, { maxOffset: 8, clickTime: 70 });
                            } finally {
                                safeRecycle(img2);
                            }
                        }
                        matchStartAt = nowMs();
                        inMatchingQueue = false;
                        sleep(400);
                    }
                } else {
                    inMatchingQueue = false;
                    missedFrames++;
                    if (missedFrames >= 8) {
                        nextState = STATE.DETECT;
                    }
                }
            }
        } finally {
            safeRecycle(img);
        }

        if (nextState) return nextState;
        sleep(CONFIG.MATCH_POLL_MS);
    }
    return STATE.DETECT;
}

function handleSpawnIsland() {
    markPhase('SPAWN_ISLAND');
    RUNTIME.hasActiveMatch = true;
    markProgress();
    RUNTIME.scoreRecordedForMatch = false;
    RUNTIME.levelRecordedForMatch = false;
    tip('出生岛等待登机');
    var enterAt = nowMs();
    var tlRoi = normRegion(0.0, 0.0, 0.34, 0.30);
    var botRoi = normRegion(0.35, 0.85, 0.65, 0.15);

    if (!CALIB.joystick) {
        calibrateJoystickOnSpawn();
    }

    var emoteAttempts = 0;
    var lastEmoteTryAt = 0;
    var emoteDone = !CONFIG.SPAWN_EMOTE_ENABLED;

    while (!RUNTIME.exiting) {
        if (nowMs() - enterAt > 120000) {
            log('[WARN] spawn island timeout -> DETECT');
            return STATE.DETECT;
        }
        var img = safeCapture();
        if (!img) {
            sleep(500);
            continue;
        }
        var nextState = null;
        try {
            var tlRes = detectText(img, { region: tlRoi, maxSideLen: 640, upscaleForLowRes: true });
            if (findMatch(tlRes, '剩余|舱内')) {
                nextState = STATE.ON_PLANE;
            } else if (isLobbyScreen(tlRes, img)) {
                nextState = STATE.LOBBY;
            } else if (!findMatch(tlRes, '人数')) {
                var botRes = detectText(img, { region: botRoi, maxSideLen: 640, upscaleForLowRes: true });
                if (findMatch(botRes, '继续|返回大厅|退出观战')) {
                    nextState = STATE.SETTLEMENT;
                }
            }
        } finally {
            safeRecycle(img);
        }

        if (nextState) return nextState;

        var sinceEnter = nowMs() - enterAt;
        if (!emoteDone &&
            emoteAttempts < CONFIG.SPAWN_EMOTE_MAX_ATTEMPTS &&
            sinceEnter >= CONFIG.SPAWN_EMOTE_INIT_DELAY_MS &&
            sinceEnter < 40000 &&
            (lastEmoteTryAt === 0 || nowMs() - lastEmoteTryAt >= CONFIG.SPAWN_EMOTE_RETRY_INTERVAL_MS)) {
            emoteAttempts++;
            lastEmoteTryAt = nowMs();
            var emoteStatus = triggerSpawnEmoteDance();
            if (emoteStatus === 'ON_PLANE') {
                return STATE.ON_PLANE;
            }
            if (emoteStatus === 'DANCING' || emoteStatus === 'DISABLED') {
                emoteDone = true;
            }
        }

        sleep(CONFIG.SPAWN_POLL_MS);
    }
    return STATE.DETECT;
}

function flipFlightLineDirection(fl) {
    var tmp = fl.pStart;
    fl.pStart = fl.pEnd;
    fl.pEnd = tmp;
    fl.uVec = [-fl.uVec[0], -fl.uVec[1]];
    fl.headingDeg = wrap360(fl.headingDeg + 180.0);
    fl.sNow = fl.planePt
        ? ((fl.planePt[0] - fl.pStart[0]) * fl.uVec[0] + (fl.planePt[1] - fl.pStart[1]) * fl.uVec[1])
        : 0.0;
}

function hasPositiveAirborneHud(img) {
    if (!img) return false;
    var airRoi = normRegion(0.26, 0.20, 0.50, 0.62);
    var airRes = detectText(img, { region: airRoi, maxSideLen: 640, upscaleForLowRes: true });
    if (findMatch(airRes, '海拔|千米|开伞')) return true;
    var actRoi = normRegion(0.65, 0.50, 0.35, 0.45);
    var wRes = detectWaterButtons(img, actRoi);
    if (wRes.diveHit || wRes.floatHit || findMatch(wRes.raw, '开伞')) return true;
    return false;
}

function handleOnPlane() {
    markPhase('MAP_PLAN');
    tip('上飞机，开图规划航线');
    RUNTIME.activePlan = null;
    RUNTIME.pendingWaterButtons = null;
    RUNTIME.scoreRecordedForMatch = false;
    RUNTIME.levelRecordedForMatch = false;
    RUNTIME.hasActiveMatch = true;
    markProgress();

    // 1. 开图前先读飞机 HUD 顶部指南针并检查是否已出现「离开」
    var cpSamples = [];
    var cpStable = false;
    var planeCompassDeg = null;
    var hadLeaveBeforeMap = false;
    var preImg0 = safeCapture();
    if (preImg0) {
        try {
            hadLeaveBeforeMap = !!findLeaveButton(preImg0, false);
            if (hadLeaveBeforeMap) {
                var c0 = readCompassHeading(preImg0);
                if (c0 !== null) cpSamples.push(c0);
            }
        } finally {
            safeRecycle(preImg0);
        }
    }
    if (hadLeaveBeforeMap && cpSamples.length > 0) {
        planeCompassDeg = cpSamples[cpSamples.length - 1];
        cpStable = true;
    } else {
        if (!hadLeaveBeforeMap) {
            sleep(500);
        }
        for (var cpIdx = 0; cpIdx < 3; cpIdx++) {
            if (cpSamples.length >= 2) {
                var lastA = cpSamples[cpSamples.length - 2];
                var lastB = cpSamples[cpSamples.length - 1];
                if (Math.abs(wrap180(lastB - lastA)) <= 15.0) {
                    planeCompassDeg = lastB;
                    cpStable = true;
                    break;
                }
            }
            if (cpIdx > 0) sleep(cpSamples.length >= 2 ? 320 : 280);
            var preImg = safeCapture();
            if (preImg) {
                try {
                    var cVal = readCompassHeading(preImg);
                    if (cVal !== null) cpSamples.push(cVal);
                } finally {
                    safeRecycle(preImg);
                }
            }
        }
        if (!cpStable && cpSamples.length >= 2) {
            var sLast = cpSamples[cpSamples.length - 1];
            for (var si = 0; si < cpSamples.length - 1; si++) {
                if (Math.abs(wrap180(sLast - cpSamples[si])) <= 15.0) {
                    cpStable = true;
                    break;
                }
            }
        }
        if (planeCompassDeg === null && cpSamples.length > 0) {
            planeCompassDeg = cpSamples[cpSamples.length - 1];
        }
    }
    log('[PLANE] pre-map compass heading=' + (planeCompassDeg !== null ? planeCompassDeg + ' deg' : 'null') +
        ' (stable=' + cpStable + ', samples=' + cpSamples.join(',') + ') hadLeave=' + hadLeaveBeforeMap);

    // 2. 开大地图 -> 单帧算完深海 + 航线 + 最优跳伞点 -> 立即关图
    var mapMeta = openFullMapAndVerify();
    var deepWater = null;
    var fl1 = null;
    var plan = null;
    var mapOpened = !!(mapMeta && mapMeta.isFullMap);
    var mapClosed = false;
    var mapCapturedAt = 0;

    if (mapOpened) {
        try {
            var img1 = safeCapture();
            var map1 = null;
            var mapProfile = MAP_PROFILES.ERANGEL;
            if (img1) {
                mapCapturedAt = nowMs();
                try {
                    mapProfile = detectMapProfile(img1, mapMeta.roi);
                    map1 = extractMapMat320(img1, mapMeta.roi);
                    deepWater = segmentDeepWater(map1, 5);
                    var dwRatio = CV.Core.countNonZero(deepWater) / (CONFIG.MAP_WORK_SIZE * CONFIG.MAP_WORK_SIZE);
                    if (dwRatio > 0.65) {
                        log('[WARN] abnormally high deepWater=' + (dwRatio * 100).toFixed(1) + '%');
                    }
                    fl1 = detectFlightLineAndPlane(map1, planeCompassDeg);
                    var needUnbiased = false;
                    if (planeCompassDeg !== null) {
                        if (!fl1) {
                            needUnbiased = true;
                        } else {
                            var rawAxisDiff = Math.abs(wrap180(fl1.headingDeg - planeCompassDeg));
                            if (Math.min(rawAxisDiff, 180.0 - rawAxisDiff) > 25.0) {
                                needUnbiased = true;
                            }
                        }
                    }
                    if (needUnbiased) {
                        var flUnbiased = detectFlightLineAndPlane(map1, null);
                        if (flUnbiased && flUnbiased.redPx >= 35 && (!fl1 || flUnbiased.redPx >= fl1.redPx)) {
                            log('[MAP] using unbiased flight line (hdg=' + flUnbiased.headingDeg.toFixed(1) +
                                ' redPx=' + flUnbiased.redPx + ') over biased prior');
                            fl1 = flUnbiased;
                        }
                    }
                } catch (e) {
                    log('[WARN] map analysis failed: ' + e);
                } finally {
                    releaseMats([map1]);
                    safeRecycle(img1);
                }
            }

            if (deepWater && fl1) {
                if (planeCompassDeg !== null) {
                    var hdgDiff = Math.abs(wrap180(fl1.headingDeg - planeCompassDeg));
                    if (hdgDiff > 90.0) {
                        var oldHdg = fl1.headingDeg;
                        flipFlightLineDirection(fl1);
                        log('[MAP] aligned flight direction by plane compass (' + planeCompassDeg + ' deg): ' +
                            oldHdg.toFixed(1) + ' -> ' + fl1.headingDeg.toFixed(1));
                        hdgDiff = Math.abs(wrap180(fl1.headingDeg - planeCompassDeg));
                    }
                    if (hdgDiff > 25.0) {
                        log('[WARN] flight line heading (' + fl1.headingDeg.toFixed(1) +
                            ') disagrees with pre-map compass (' + planeCompassDeg + '), checking post-map compass');
                        if (!mapClosed) {
                            closeFullMapIfOpen(mapMeta ? mapMeta.closePt : null);
                            mapClosed = true;
                        }
                        sleep(450);
                        var postCompassDeg = null;
                        for (var pcTry = 0; pcTry < 2 && postCompassDeg === null; pcTry++) {
                            var postImg = safeCapture();
                            if (postImg) {
                                try {
                                    postCompassDeg = readCompassHeading(postImg);
                                } finally {
                                    safeRecycle(postImg);
                                }
                            }
                            if (postCompassDeg === null && pcTry === 0) sleep(250);
                        }
                        if (postCompassDeg !== null) {
                            var postDiff = Math.abs(wrap180(fl1.headingDeg - postCompassDeg));
                            if (postDiff > 90.0) {
                                var oldPostHdg = fl1.headingDeg;
                                flipFlightLineDirection(fl1);
                                log('[MAP] aligned flight direction by post-map compass (' + postCompassDeg + ' deg): ' +
                                    oldPostHdg.toFixed(1) + ' -> ' + fl1.headingDeg.toFixed(1));
                                postDiff = Math.abs(wrap180(fl1.headingDeg - postCompassDeg));
                            }
                            if (postDiff <= 25.0) {
                                log('[MAP] recovered flight direction via post-map compass (' + postCompassDeg + ' deg): hdg=' +
                                    fl1.headingDeg.toFixed(1) + ' diff=' + postDiff.toFixed(1));
                            } else {
                                log('[WARN] flight line heading (' + fl1.headingDeg.toFixed(1) +
                                    ') still disagrees with post-map compass (' + postCompassDeg + '), discarding unreliable plan');
                                fl1 = null;
                            }
                        } else {
                            log('[WARN] post-map compass unreadable, discarding conflicting flight plan');
                            fl1 = null;
                        }
                    }
                }
            }

            if (deepWater && fl1) {
                var rawSNow = fl1.sNow || 0.0;
                fl1.sNow = estimateEarliestLeaveS(fl1.L, rawSNow, hadLeaveBeforeMap);
                if (!hadLeaveBeforeMap) {
                    fl1.planePt = null;
                }
                try {
                    plan = planMinTimeWaterJump(deepWater, fl1, mapProfile);
                    RUNTIME.activePlan = plan;
                    log('[MAP] plan: mode=' + plan.mode + ' planeHdg=' + fl1.headingDeg.toFixed(1) +
                        ' L=' + fl1.L.toFixed(1) +
                        ' pStart=(' + fl1.pStart[0].toFixed(0) + ',' + fl1.pStart[1].toFixed(0) + ')->pEnd=(' +
                        fl1.pEnd[0].toFixed(0) + ',' + fl1.pEnd[1].toFixed(0) + ')' +
                        ' rawSNow=' + rawSNow.toFixed(1) + ' sNow=' + (plan.sNow || 0).toFixed(1) + ' sStar=' + plan.sStar.toFixed(1) +
                        ' dist=' + plan.distPx.toFixed(1) + 'px effDist=' + (plan.effDistPx || 0).toFixed(1) +
                        'px clearDist=' + (plan.clearDistPx || 0).toFixed(1) + 'px openSeaSpan=' + (plan.openSeaSpan || 0).toFixed(1) +
                        'px tWait=' + plan.tWait.toFixed(1) + 's tAir=' + plan.tAir.toFixed(1) + 's' +
                        ' tTotal=' + plan.tTotal.toFixed(1) + 's diveAfter=' + (plan.diveAfterSec !== undefined ? plan.diveAfterSec.toFixed(1) : '-1.0') + 's' +
                        ' targetHdg=' + plan.targetHeadingDeg.toFixed(1) + ' (rel=' + plan.relTurnDeg.toFixed(1) + ')');
                } catch (e2) {
                    log('[WARN] planMinTimeWaterJump failed: ' + e2);
                }
            }
        } finally {
            releaseMats([deepWater]);
            deepWater = null;
            if (!mapClosed) {
                closeFullMapIfOpen(mapMeta ? mapMeta.closePt : null);
                mapClosed = true;
            }
        }
    } else {
        log('[WARN] full map failed to open, fallback to immediate jump');
    }

    // 3. 关图后紧盯「离开」（支持取消跟随队友与开图耗时扣除）
    markPhase('PLANE_WAIT');
    tip(plan ? ('等待离开 -> ' + Math.round(plan.targetHeadingDeg) + '°') : '等待离开');
    var hardCap = nowMs() + 75000;
    var firstLeaveAt = 0;
    var elapsedSinceMapMs = (hadLeaveBeforeMap && mapCapturedAt > 0) ? Math.max(0, nowMs() - mapCapturedAt) : 0;
    var waitAfterLeaveMs = computeWaitAfterLeaveMs(plan, hadLeaveBeforeMap, elapsedSinceMapMs);
    var airborneStreak = 0;
    var pollIdx = 0;
    var lastWaitTipAt = 0;

    while (!RUNTIME.exiting && nowMs() < hardCap) {
        var jImg = safeCapture();
        if (!jImg) {
            sleep(200);
            continue;
        }

        var done = false;
        try {
            var leaveHit = findLeaveButton(jImg, false);
            if (leaveHit) {
                airborneStreak = 0;
                if (firstLeaveAt === 0) {
                    firstLeaveAt = nowMs();
                    lastWaitTipAt = firstLeaveAt;
                    hardCap = Math.max(hardCap, firstLeaveAt + waitAfterLeaveMs + 12000);
                    if (waitAfterLeaveMs > 0) {
                        log('[PLANE] LEAVE appeared, waiting ' + (waitAfterLeaveMs / 1000.0).toFixed(1) +
                            's for sStar=' + plan.sStar.toFixed(1) + ' (sNow=' + (plan.sNow || 0).toFixed(1) + ')');
                        tip('等机 ' + (waitAfterLeaveMs / 1000.0).toFixed(1) + 's 后跳伞');
                    }
                } else if (waitAfterLeaveMs > 0 && nowMs() - lastWaitTipAt >= 2000) {
                    var remainMs = Math.max(0, waitAfterLeaveMs - (nowMs() - firstLeaveAt));
                    if (remainMs > 0) {
                        lastWaitTipAt = nowMs();
                        tip('等机 ' + (remainMs / 1000.0).toFixed(1) + 's 后跳伞');
                    }
                }

                if (nowMs() - firstLeaveAt >= waitAfterLeaveMs) {
                    clickMatch(leaveHit, { maxOffset: 8, clickTime: 70 });
                    sleep(200);
                    var confirmImg = safeCapture();
                    var retried = false;
                    if (confirmImg) {
                        try {
                            var again = findLeaveButton(confirmImg, false);
                            if (again) {
                                retried = true;
                                clickMatch(again, { maxOffset: 6, clickTime: 75 });
                            }
                        } finally {
                            safeRecycle(confirmImg);
                        }
                    }
                    log('[PLANE] clicked LEAVE button (afterLeave=' +
                        ((nowMs() - firstLeaveAt) / 1000.0).toFixed(1) + 's' + (retried ? ', retried' : '') + ')');
                    done = true;
                }
            } else if (firstLeaveAt === 0 && (pollIdx % 4) === 2) {
                var followHit = findCancelFollowButton(jImg);
                if (followHit) {
                    tip('取消跟随队友');
                    clickMatch(followHit, { maxOffset: 6, clickTime: 70 });
                    log('[PLANE] cancelled teammate follow');
                    sleep(300);
                }
            } else if ((pollIdx % 2) === 1) {
                if (hasPositiveAirborneHud(jImg)) {
                    airborneStreak++;
                    if (airborneStreak >= 2) {
                        log('[PLANE] positive airborne HUD confirmed (auto-eject), clearing start-based plan');
                        RUNTIME.activePlan = null;
                        done = true;
                    }
                } else {
                    airborneStreak = 0;
                }
            }
        } finally {
            safeRecycle(jImg);
        }

        if (done) break;
        pollIdx++;
        sleep(220);
    }

    return STATE.FLYING;
}

function handleFlying() {
    markPhase('FLYING');
    RUNTIME.scoreRecordedForMatch = false;
    RUNTIME.levelRecordedForMatch = false;
    RUNTIME.pendingWaterButtons = null;
    tip('离机等待动画 1.0s');
    sleep(CONFIG.EXIT_PLANE_ANIM_WAIT_MS);

    var plan = RUNTIME.activePlan;
    var divedToSea = false;
    var diveTriggerMs = -1;

    if (plan) {
        tip('闭环转向 ' + Math.round(plan.targetHeadingDeg) + '°');
        var tol = (plan.mode === 'A_VERTICAL_DIVE') ? 14 : 8;
        turnToHeading(plan.targetHeadingDeg, {
            tol: tol,
            maxSteps: 4,
            fallbackPlaneHeading: plan.planeHeadingDeg
        });

        if (plan.mode === 'A_VERTICAL_DIVE') {
            tip('深海上空垂直俯冲速降');
            lookDown();
            divedToSea = true;
        } else if (plan.mode === 'B_GLIDE_THEN_DIVE' && plan.diveAfterSec > 0) {
            diveTriggerMs = Math.round(plan.diveAfterSec * 1000.0);
            tip('抬头冲海 ' + plan.diveAfterSec.toFixed(1) + 's 后垂直速降');
            lookUp();
        } else {
            tip('全程抬头滑翔飞向深海');
            lookUp();
        }
    } else {
        tip('无航线计划，抬头前飞');
        lookUp();
    }

    startSprintThread();

    var flyStartAt = nowMs();
    var headingChecksDone = 0;
    var nextHeadingCheckAt = 3200;
    var botTick = 0;
    var landCheckTick = 0;
    var landedOnGroundStreak = 0;
    var landCheckAfterMs = landCheckThresholdMs(plan ? plan.mode : null);
    var actRoi = normRegion(0.65, 0.50, 0.35, 0.45);
    var botRoi = normRegion(0.35, 0.85, 0.65, 0.15);
    var tlRoi = normRegion(0.0, 0.0, 0.34, 0.25);

    try {
        while (!RUNTIME.exiting) {
            var flyElapsed = nowMs() - flyStartAt;
            if (flyElapsed > 105000) {
                log('[WARN] flying timeout 105s -> DETECT');
                return STATE.DETECT;
            }

            var img = safeCapture();
            if (!img) {
                sleep(400);
                continue;
            }

            var nextState = null;
            var needQuitLand = false;
            try {
                var wRes = detectWaterButtons(img, actRoi);
                if (wRes.diveHit || wRes.floatHit) {
                    RUNTIME.pendingWaterButtons = wRes;
                    markProgress();
                    log('[FLY] water detected in ' + ((nowMs() - flyStartAt) / 1000.0).toFixed(1) +
                        's (dive=' + (!!wRes.diveHit) + ', float=' + (!!wRes.floatHit) + ') -> DIVING');
                    nextState = STATE.DIVING;
                } else {
                    if (flyElapsed >= 15000 && ((botTick++ % 2) === 0)) {
                        var botRes = detectText(img, { region: botRoi, maxSideLen: 640, upscaleForLowRes: true });
                        if (findMatch(botRes, '继续|分享名次|退出观战|返回大厅')) {
                            log('[FLY] settlement detected -> SETTLEMENT');
                            nextState = STATE.SETTLEMENT;
                        }
                    }
                    if (!nextState && flyElapsed >= landCheckAfterMs && ((landCheckTick++ % 2) === 0)) {
                        if (hasPositiveAirborneHud(img)) {
                            landedOnGroundStreak = 0;
                        } else {
                            var tlRes = detectText(img, { region: tlRoi, maxSideLen: 640, upscaleForLowRes: true });
                            if (findTopLeftHudMatch(tlRes, '剩余')) {
                                landedOnGroundStreak++;
                                log('[FLY] possible land landing streak=' + landedOnGroundStreak +
                                    ' at ' + (flyElapsed / 1000.0).toFixed(1) + 's (thresh=' + (landCheckAfterMs / 1000) + 's)');
                                if (landedOnGroundStreak >= 2) {
                                    needQuitLand = true;
                                }
                            } else {
                                landedOnGroundStreak = 0;
                            }
                        }
                    }
                }
            } finally {
                safeRecycle(img);
            }

            if (nextState) return nextState;
            if (needQuitLand) {
                stopSprintThread();
                quitMatchToLobby();
                return STATE.DETECT;
            }

            if (plan && !divedToSea && headingChecksDone < 2 && flyElapsed >= nextHeadingCheckAt) {
                stopSprintThread();
                sleep(150);
                var cImg = safeCapture();
                var hNow = null;
                if (cImg) {
                    try {
                        hNow = readCompassHeading(cImg);
                    } finally {
                        safeRecycle(cImg);
                    }
                }
                headingChecksDone++;
                nextHeadingCheckAt = 8000;
                if (hNow !== null) {
                    var hErr = wrap180(plan.targetHeadingDeg - hNow);
                    log('[FLY] mid-air check #' + headingChecksDone + ' cur=' + hNow +
                        ' target=' + plan.targetHeadingDeg.toFixed(1) + ' err=' + hErr.toFixed(1));
                    if (Math.abs(hErr) > 18) {
                        tip('空中修正航向 ' + Math.round(plan.targetHeadingDeg) + '°');
                        turnToHeading(plan.targetHeadingDeg, { tol: 10, maxSteps: 3 });
                        if (diveTriggerMs > 0) {
                            diveTriggerMs += 2000;
                        }
                        if (plan.mode !== 'A_VERTICAL_DIVE' && (diveTriggerMs <= 0 || (nowMs() - flyStartAt) < diveTriggerMs - 1000)) {
                            lookUp();
                        }
                    }
                } else {
                    log('[FLY] mid-air check #' + headingChecksDone + ' compass unreadable');
                }
                var afterCheckElapsed = nowMs() - flyStartAt;
                if (!divedToSea && diveTriggerMs > 0 && afterCheckElapsed >= diveTriggerMs - 1000) {
                    tip('已进深海上空，低头垂直速降');
                    lookDown();
                    divedToSea = true;
                    log('[FLY] B_GLIDE_THEN_DIVE switched to vertical dive at ' +
                        (afterCheckElapsed / 1000.0).toFixed(1) + 's (planned=' + (diveTriggerMs / 1000.0).toFixed(1) + 's)');
                }
                startSprintThread();
            }

            if (plan && !divedToSea && diveTriggerMs > 0 && (nowMs() - flyStartAt) >= diveTriggerMs) {
                stopSprintThread();
                sleep(120);
                tip('已进深海上空，低头垂直速降');
                lookDown();
                divedToSea = true;
                log('[FLY] B_GLIDE_THEN_DIVE switched to vertical dive at ' +
                    ((nowMs() - flyStartAt) / 1000.0).toFixed(1) + 's (planned=' + (diveTriggerMs / 1000.0).toFixed(1) + 's)');
                startSprintThread();
            }

            var basePollMs = (flyElapsed >= 16000) ? CONFIG.FLY_FAST_POLL_MS : CONFIG.FLY_POLL_MS;
            var pollMs = basePollMs;
            if (!divedToSea && diveTriggerMs > 0) {
                var remainToDive = diveTriggerMs - (nowMs() - flyStartAt);
                if (remainToDive > 0 && remainToDive < basePollMs) {
                    pollMs = Math.max(200, remainToDive);
                }
            }
            sleep(pollMs);
        }
    } finally {
        stopSprintThread();
    }

    return STATE.DETECT;
}

function detectWaterButtons(img, actRoi) {
    var roi = actRoi || normRegion(0.65, 0.50, 0.35, 0.45);
    var raw = detectText(img, { region: roi, maxSideLen: 960, upscaleForLowRes: true });
    var diveHit = findMatch(raw, '下潜');
    var floatHit = findMatch(raw, '上浮');
    if (diveHit && diveHit.bounds) {
        CALIB.diveBtn = {
            nx: ((diveHit.bounds.left + diveHit.bounds.right) * 0.5) / SCREEN.W,
            ny: ((diveHit.bounds.top + diveHit.bounds.bottom) * 0.5) / SCREEN.H
        };
        saveCalib();
    }
    return { diveHit: diveHit, floatHit: floatHit, raw: raw };
}

function isSprintLocked(img, blRoi, pixelOnly) {
    if (!img) return false;
    var roi = blRoi || normRegion(0.04, 0.35, 0.38, 0.58);
    if (detectYellowSprintDisk(img, roi)) return true;
    if (pixelOnly) return false;
    var blRes = detectText(img, { region: roi, maxSideLen: 640, upscaleForLowRes: true });
    return !!findMatch(blRes, '冲刺');
}

function unlockSprintJoystick(jc, pullRatio) {
    var ratio = pullRatio || 0.13;
    var yEnd = Math.min(SCREEN.H - 16, jc.joyY + Math.round(SCREEN.H * ratio));
    doGesture(200, [jc.joyX, jc.joyY], [jc.joyX, yEnd]);
    sleep(160);
}

function unlockSprintAndVerify(jc, blRoi, fastPixelFirst) {
    stopSprintThread();
    sleep(160);
    for (var i = 0; i < 3; i++) {
        if (RUNTIME.exiting) return false;
        unlockSprintJoystick(jc, i === 0 ? 0.13 : 0.16);
        if (i > 0) {
            doPress(jc.joyX, jc.joyY, 70);
            sleep(140);
        }
        var uImg = safeCapture();
        if (!uImg) continue;
        try {
            if (!isSprintLocked(uImg, blRoi, !!(fastPixelFirst && i === 0))) {
                log('[DIVE] sprint lock cleared (try=' + (i + 1) + ')');
                return true;
            }
            log('[DIVE] sprint lock still active (try=' + (i + 1) + ')');
        } finally {
            safeRecycle(uImg);
        }
    }
    return false;
}

function pressDiveTarget(diveHit, floatHit) {
    if (diveHit && diveHit.bounds) {
        clickMatch(diveHit, { maxOffset: 6, clickTime: CONFIG.DIVE_HOLD_MS });
        return 'ocr';
    }
    if (CALIB.diveBtn) {
        clickNormalized(CALIB.diveBtn.nx, CALIB.diveBtn.ny, { maxOffset: 6, clickTime: CONFIG.DIVE_HOLD_MS });
        return 'calib';
    }
    if (floatHit && floatHit.bounds) {
        var b = floatHit.bounds;
        var fx = (b.left + b.right) * 0.5;
        var fy = clamp((b.top + b.bottom) * 0.5 + SCREEN.H * 0.22, SCREEN.H * 0.60, SCREEN.H * 0.90);
        clickPoint(fx, fy, { maxOffset: 6, clickTime: CONFIG.DIVE_HOLD_MS });
        return 'float_rel';
    }
    clickNormalized(0.835, 0.805, { maxOffset: 6, clickTime: CONFIG.DIVE_HOLD_MS });
    return 'default_norm';
}

function performSubmergeOnce() {
    var jc = getJoystickCoords();
    var actRoi = normRegion(0.65, 0.50, 0.35, 0.45);
    var botRoi = normRegion(0.35, 0.85, 0.65, 0.15);
    var blRoi = normRegion(0.04, 0.35, 0.38, 0.58);
    var initialWater = RUNTIME.pendingWaterButtons;
    RUNTIME.pendingWaterButtons = null;

    for (var attempt = 0; attempt < 3; attempt++) {
        if (RUNTIME.exiting) return;
        unlockSprintAndVerify(jc, blRoi, attempt === 0);

        var diveHit = null;
        var floatHit = null;
        if (attempt === 0 && initialWater) {
            diveHit = initialWater.diveHit;
            floatHit = initialWater.floatHit;
            initialWater = null;
        } else {
            var img = safeCapture();
            if (img) {
                try {
                    var wRes = detectWaterButtons(img, actRoi);
                    diveHit = wRes.diveHit;
                    floatHit = wRes.floatHit;
                } finally {
                    safeRecycle(img);
                }
            }
        }

        tip(attempt === 0 ? '下潜沉入水下' : ('补按下潜确认入水(' + (attempt + 1) + ')'));
        var mode = pressDiveTarget(diveHit, floatHit);
        log('[DIVE] hold dive via ' + mode + ' (attempt=' + (attempt + 1) +
            ', dive=' + (!!diveHit) + ', float=' + (!!floatHit) + ')');
        sleep(200);

        var vImg = safeCapture();
        if (!vImg) return;
        try {
            var vBot = detectText(vImg, { region: botRoi, maxSideLen: 480, upscaleForLowRes: true });
            if (findMatch(vBot, '继续|返回大厅|退出观战|确定')) {
                return;
            }
            var sprintStillOn = isSprintLocked(vImg, blRoi, false);
            var vWater = detectWaterButtons(vImg, actRoi);
            var hasFloat = !!vWater.floatHit;
            var hasDive = !!vWater.diveHit;
            if (!sprintStillOn && (hasFloat || !hasDive)) {
                log('[DIVE] submerge verified (attempt=' + (attempt + 1) + ', hasFloat=' + hasFloat + ', hasDive=' + hasDive + ', sprint=false)');
                return;
            }
            log('[DIVE] attempt ' + (attempt + 1) + ' incomplete (hasFloat=' + hasFloat + ', hasDive=' + hasDive + ', sprint=' + sprintStillOn + '), retrying');
        } finally {
            safeRecycle(vImg);
        }
    }
}

function handleDiving() {
    markPhase('DIVING');
    markProgress();
    performSubmergeOnce();

    tip('水下静止等待成盒');
    var diveStartAt = nowMs();
    var recheckStage = 0;
    var recheckTimes = [50000, 75000];
    var jc = getJoystickCoords();
    var botRoi = normRegion(0.35, 0.85, 0.65, 0.15);
    var actRoi = normRegion(0.65, 0.50, 0.35, 0.45);
    var blRoi = normRegion(0.04, 0.35, 0.38, 0.58);

    while (!RUNTIME.exiting) {
        var elapsed = nowMs() - diveStartAt;
        if (elapsed > 110000) {
            log('[WARN] diving timeout 110s -> DETECT');
            return STATE.DETECT;
        }

        var img = safeCapture();
        if (!img) {
            sleep(600);
            continue;
        }

        var nextState = null;
        var needResubmerge = false;
        var resubDiveHit = null;
        var resubFloatHit = null;
        try {
            var botRes = detectText(img, { region: botRoi, maxSideLen: 640, upscaleForLowRes: true });
            if (findMatch(botRes, '继续|分享名次|退出观战|返回大厅|确定')) {
                log('[DIVE] box reached in ' + (elapsed / 1000.0).toFixed(1) + 's -> SETTLEMENT');
                nextState = STATE.SETTLEMENT;
            } else if (recheckStage < recheckTimes.length && elapsed > recheckTimes[recheckStage]) {
                var isFirstStage = (recheckStage === 0);
                var elapsedS = Math.round(recheckTimes[recheckStage] / 1000);
                recheckStage++;
                var sLocked = isSprintLocked(img, blRoi, false);
                var wRes = detectWaterButtons(img, actRoi);
                // 50s 首次复检仅当浮在水面（看到「下潜」或冲刺未解）才补潜，避免打断正常水下窒息
                var shouldResub = isFirstStage
                    ? (sLocked || !!wRes.diveHit)
                    : (sLocked || !!wRes.diveHit || !!wRes.floatHit);
                if (shouldResub) {
                    log('[DIVE] recheck ' + elapsedS + 's triggered resubmerge (sprint=' + sLocked +
                        ', dive=' + (!!wRes.diveHit) + ', float=' + (!!wRes.floatHit) + ')');
                    needResubmerge = true;
                    resubDiveHit = wRes.diveHit;
                    resubFloatHit = wRes.floatHit;
                }
            }
        } finally {
            safeRecycle(img);
        }

        if (nextState) return nextState;
        if (needResubmerge) {
            unlockSprintAndVerify(jc, blRoi, false);
            var rm = pressDiveTarget(resubDiveHit, resubFloatHit);
            log('[DIVE] resubmerge hold via ' + rm);
        }

        var pollMs = elapsed < 25000
            ? CONFIG.DIVE_EARLY_POLL_MS
            : (elapsed < 45000 ? CONFIG.DIVE_IDLE_POLL_MS : CONFIG.DIVE_LATE_POLL_MS);
        sleep(pollMs);
    }

    return STATE.DETECT;
}

function handleSettlement() {
    markPhase('SETTLEMENT');
    tip('自动结算回大厅');
    var settleStartAt = nowMs();
    var botRoi = normRegion(0.35, 0.85, 0.65, 0.15);
    var tlRoi = normRegion(0.0, 0.0, 0.34, 0.36);
    var scoreRoi = normRegion(0.0, 0.0, 1.0, 0.85);
    var scoreMaxSide = Math.max(1280, SCREEN.W);
    var popupRoi = normRegion(0.22, 0.28, 0.56, 0.52);
    var idleTicks = 0;
    var sawRealSettlement = false;

    while (!RUNTIME.exiting) {
        var settleElapsed = nowMs() - settleStartAt;
        var settleLimit = sawRealSettlement ? 90000 : 35000;
        if (settleElapsed > settleLimit) {
            if (!sawRealSettlement) {
                RUNTIME.settlementNoProgressRounds = (RUNTIME.settlementNoProgressRounds || 0) + 1;
                log('[WARN] settlement timeout (' + (settleLimit / 1000) + 's) without progress rounds=' + RUNTIME.settlementNoProgressRounds + ' -> DETECT');
                if (RUNTIME.settlementNoProgressRounds >= 2) {
                    RUNTIME.settlementNoProgressRounds = 0;
                    recoverStuckGame('settlement loop without progress');
                }
            } else {
                log('[WARN] settlement timeout -> DETECT');
            }
            return STATE.DETECT;
        }

        var img = safeCapture();
        if (!img) {
            sleep(300);
            continue;
        }

        var nextState = null;
        var clickedBtn = false;
        try {
            var botRes = detectText(img, { region: botRoi, maxSideLen: 640, upscaleForLowRes: true });
            var btn =
                findMatch(botRes, '继续') ||
                findMatch(botRes, '返回大厅') ||
                findMatch(botRes, '确定') ||
                findMatch(botRes, '退出观战') ||
                findMatch(botRes, '暂不需要');

            if (btn) {
                idleTicks = 0;
                if (/返回大厅|退出观战/.test(btn.label)) {
                    sawRealSettlement = true;
                    markProgress();
                }
                if (!RUNTIME.scoreRecordedForMatch || !RUNTIME.levelRecordedForMatch) {
                    var infoRes = detectText(img, { region: scoreRoi, maxSideLen: scoreMaxSide, upscaleForLowRes: false });
                    logSettleOcr(infoRes);
                    var updated = false;

                    if (!RUNTIME.levelRecordedForMatch) {
                        var lvl = extractRankLevel(infoRes);
                        if (lvl) {
                            STATS.currentLevel = lvl;
                            RUNTIME.levelRecordedForMatch = true;
                            updated = true;
                            log('[RANK] level=' + STATS.currentLevel);
                        }
                    }

                    if (!RUNTIME.scoreRecordedForMatch) {
                        var bestSc = extractMatchScore(infoRes);
                        var hasScoreAnchor = !!findMatch(infoRes, '总积分');
                        if (bestSc !== null || hasScoreAnchor) {
                            var stable = false;
                            for (var attempt = 1; attempt <= 2 && !RUNTIME.exiting; attempt++) {
                                sleep(380);
                                var f2 = safeCapture();
                                if (!f2) break;
                                try {
                                    var infoRes2 = detectText(f2, { region: scoreRoi, maxSideLen: scoreMaxSide, upscaleForLowRes: false });
                                    if (!RUNTIME.levelRecordedForMatch) {
                                        var lvl2 = extractRankLevel(infoRes2);
                                        if (lvl2) {
                                            STATS.currentLevel = lvl2;
                                            RUNTIME.levelRecordedForMatch = true;
                                            updated = true;
                                            log('[RANK] level=' + STATS.currentLevel);
                                        }
                                    }
                                    var sc2 = extractMatchScore(infoRes2);
                                    if (sc2 !== null) {
                                        if (bestSc !== null && sc2 === bestSc) {
                                            stable = true;
                                            break;
                                        }
                                        bestSc = sc2;
                                    }
                                } finally {
                                    safeRecycle(f2);
                                }
                            }
                            if (bestSc !== null) {
                                STATS.totalLostScore += bestSc;
                                RUNTIME.scoreRecordedForMatch = true;
                                updated = true;
                                log('[SCORE] match=' + bestSc + ' total=' + STATS.totalLostScore + ' stable=' + stable);
                            }
                        }
                    }

                    if (updated) {
                        sawRealSettlement = true;
                        markProgress();
                    }
                }

                tip('结算: ' + btn.label);
                clickMatch(btn, { maxOffset: 8, clickTime: 70 });
                clickedBtn = true;
            } else if (findMatch(botRes, SHARE_KEYWORDS)) {
                idleTicks = 0;
                sawRealSettlement = true;
                dismissShareRankingOverlay(img);
                sleep(280);
            } else {
                var tlRes = detectText(img, { region: tlRoi, maxSideLen: 640, upscaleForLowRes: true });
                if (isLobbyScreen(tlRes, img)) {
                    clearDetectStuckState();
                    RUNTIME.settlementNoProgressRounds = 0;
                    RUNTIME.hasActiveMatch = false;
                    flushMatchTelemetry();
                    tip('已回到大厅');
                    nextState = STATE.LOBBY;
                } else {
                    idleTicks++;
                    if (idleTicks >= 2) {
                        idleTicks = 0;
                        var popRes = detectText(img, { region: popupRoi, maxSideLen: 640, upscaleForLowRes: true });
                        var popBtn =
                            findMatch(popRes, '继续') ||
                            findMatch(popRes, '返回大厅') ||
                            findMatch(popRes, '暂不需要') ||
                            findMatch(popRes, '确定') ||
                            findMatch(popRes, '退出观战');
                        if (popBtn) {
                            tip('结算弹窗: ' + popBtn.label);
                            clickMatch(popBtn, { maxOffset: 8, clickTime: 70 });
                        } else {
                            var tlAcc = detectText(img, { region: tlRoi, maxSideLen: 640, upscaleForLowRes: true });
                            if (isLobbyScreen(tlAcc, img)) {
                                clearDetectStuckState();
                                RUNTIME.settlementNoProgressRounds = 0;
                                RUNTIME.hasActiveMatch = false;
                                flushMatchTelemetry();
                                tip('已回到大厅');
                                nextState = STATE.LOBBY;
                            }
                        }
                    }
                }
            }
        } finally {
            safeRecycle(img);
        }

        if (nextState) return nextState;
        sleep(clickedBtn ? 480 : CONFIG.SETTLE_POLL_MS);
    }

    return STATE.DETECT;
}

// ============================================================================
// 13. 主入口
// ============================================================================
function stopOtherInstances() {
    try {
        var myEng = engines.myEngine();
        var list = engines.all();
        for (var i = 0; i < list.length; i++) {
            var eng = list[i];
            if (!eng || eng == myEng) continue;
            var src = '';
            try { src = String(eng.getSource()); } catch (e0) {}
            if (src.indexOf('easypubgm') !== -1) {
                try {
                    eng.forceStop();
                    log('[INIT] stopped duplicate instance: ' + src);
                } catch (e1) {}
            }
        }
    } catch (e) {
        log('[WARN] stopOtherInstances failed: ' + e);
    }
}

function main() {
    stopOtherInstances();
    initVdBridge();
    initOpenCvAndCapture();
    initOcrEngines();
    initScreenProfile();
    initFloaty();
    markProgress();

    var state = STATE.DETECT;
    while (!RUNTIME.exiting) {
        try {
            if (RUNTIME.lastProgressMs > 0 && (nowMs() - RUNTIME.lastProgressMs) > CONFIG.PROGRESS_STUCK_TIMEOUT_MS) {
                var stuckSec = Math.round((nowMs() - RUNTIME.lastProgressMs) / 1000);
                recoverStuckGame('超过 ' + stuckSec + 's 无对局进展');
                state = STATE.DETECT;
            }
            switch (state) {
                case STATE.DETECT:
                    state = handleDetect();
                    break;
                case STATE.LOBBY:
                    state = handleLobby();
                    break;
                case STATE.MATCHING:
                    state = handleMatching();
                    break;
                case STATE.SPAWN_ISLAND:
                    state = handleSpawnIsland();
                    break;
                case STATE.ON_PLANE:
                    state = handleOnPlane();
                    break;
                case STATE.FLYING:
                    state = handleFlying();
                    break;
                case STATE.DIVING:
                    state = handleDiving();
                    break;
                case STATE.SETTLEMENT:
                    state = handleSettlement();
                    break;
                default:
                    state = STATE.DETECT;
                    break;
            }
        } catch (err) {
            if (RUNTIME.exiting || VD.exited) break;
            log('[ERROR] state=' + state + ' err=' + err + '\n' + (err && err.stack ? err.stack : ''));
            stopSprintThread();
            sleep(1000);
            state = STATE.DETECT;
        }
    }
}

main();
