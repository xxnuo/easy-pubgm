// Easy-PUBGM v3: Root 虚拟副屏后台静默挂机 + 零手工标定 + 智能航线入海潜水全自动掉分脚本
// 单文件自包含（内嵌 V3DisplayDaemon DEX 与 ARM64 uinput_touch 二进制，100% 脱离电脑独立运行）
// 适配 AutoJS6 6.8.0 (Rhino) + KernelSU/Magisk Root + OpenCV + RapidOCR 单引擎 (plugin.rapidocr.ppocrv6)
'use strict';

// ============================================================================
// 0. 用户配置区（仅需按需修改此区域）
// ============================================================================
var V3_CONFIG = {
    // 跨屏触控后端（一行切换）:
    //   'a11y'   - 默认：AutoJS6 原生无障碍跨屏手势 (setDisplayId)，触控特征与 V2 同级，且绝不创建 /dev/uinput
    //   'uinput' - 内核 /dev/uinput 硬件虚拟触屏，支持真持续按住左摇杆，且可关闭 AutoJS6 无障碍服务
    //   'inject' - IInputManager.injectInputEvent 跨屏注入兜底（无需开启无障碍服务）
    TOUCH_BACKEND: 'a11y',

    // 虚拟副屏规格（默认 1600x720@320dpi，严格等比半缩且拟真外接 HDMI 屏）
    VD_WIDTH: 1600,
    VD_HEIGHT: 720,
    VD_DPI: 320,
    VD_FPS: 30,
    VD_NAME: 'HDMI-Display',
    VD_UNIQUE_ID: 'ext-hdmi-0',
    TOUCH_PORT: 'ext-hdmi-ts0',
    TOUCH_DEVICE_NAME: 'HDMI-Touchscreen',

    // 音频静音隔离（Root 设置和平精英 PLAY_AUDIO / TAKE_AUDIO_FOCUS 为 ignore，退出自动恢复 default）
    MUTE_GAME_AUDIO: true,

    // 虚拟副屏（及 uinput）就绪后自动在副屏拉起和平精英
    LAUNCH_GAME_IN_VD: true,

    // 主屏状态悬浮窗（默认关闭保持主屏零干扰，日志输出至控制台；设为 true 开启左下角窄条）
    SHOW_FLOATY: false
};

// ============================================================================
// 1. 全局配置与运行态
// ============================================================================
var CONFIG = {
    STORAGE_NAME: 'easy_pubgm_v3_calib',
    CALIB_VERSION: 3,
    PUBGM_PKG: 'com.tencent.tmgp.pubgmhd',
    PUBGM_ACTIVITY: 'com.epicgames.ue4.GameActivity',
    RAPIDOCR_PKG: 'io.github.supermonster003.autojs6.plugin.rapidocr.ppocrv6',
    HELPER_DIR: '/data/local/tmp/easy_pubgm_v3',
    DAEMON_DEX_NAME: 'v3_daemon.dex',
    UINPUT_BIN_NAME: 'uinput_touch',
    HUD_SCAN_H: 360,
    MAP_WORK_SIZE: 320,
    REMATCH_TIMEOUT_MS: 20000,
    SPAWN_POLL_MS: 1000,
    MATCH_POLL_MS: 800,
    PLANE_TRACK_MS: 400,
    PLANE_SPEED_DT_MS: 700,
    EXIT_PLANE_ANIM_WAIT_MS: 1500,
    FLY_POLL_MS: 1200,
    DIVE_HOLD_MS: 2300,
    DIVE_IDLE_POLL_MS: 2500,
    SETTLE_POLL_MS: 350,
    OCR_KEEPALIVE_MS: 20000, // 低于 AutoJS6 30s IDLE_UNBIND_MS，防 HyperOS 后台重连卡死
    DEFAULT_PX_PER_DEG_RATIO: 0.00144, // 3200 宽约 4.61 px/deg，1600 宽约 2.30 px/deg
    SPRINT_CYCLE_MS: 3200,
    INIT_STARTUP_GRACE_MS: 800,
    FIRST_FRAME_WAIT_MS: 25000,
    SPAWN_EMOTE_ENABLED: true,
    SPAWN_EMOTE_NAME: '打歌舞',
    SPAWN_EMOTE_KEYWORDS: '打歌舞|打歌',
    SPAWN_EMOTE_MAX_ATTEMPTS: 4,
    SPAWN_EMOTE_INIT_DELAY_MS: 3000,
    SPAWN_EMOTE_RETRY_INTERVAL_MS: 4000,
    SPAWN_EMOTE_TOP_SLOT_FALLBACK: true,
    SPAWN_EMOTE_FALLBACK_NY: 0.160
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

var SCREEN = { W: V3_CONFIG.VD_WIDTH, H: V3_CONFIG.VD_HEIGHT };
var MAT_IS_RGBA = true; // 启动首帧自检更新
var CV = null;
var OCR_CTX = {
    useRapid: false,
    lastCallAt: 0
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
    cleanedUp: false,
    window: null,
    lastTipText: '',
    sprintThread: null,
    sprintActive: false,
    sprintHoldSlot: -1,
    activePlan: null,
    matchTimer: null,
    scoreRecordedForMatch: false,
    startupGraceDone: false
};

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
    return ((deg + 540.0) % 360.0) - 180.0;
}

function wrap360(deg) {
    var d = deg % 360.0;
    return d < 0 ? d + 360.0 : d;
}

function randRange(minVal, maxVal) {
    return minVal + Math.random() * (maxVal - minVal);
}

function shQuote(str) {
    return "'" + String(str).replace(/'/g, "'\\''") + "'";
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

function sha256Hex(javaBytes) {
    var md = java.security.MessageDigest.getInstance('SHA-256');
    var digest = md.digest(javaBytes);
    var hex = [];
    for (var i = 0; i < digest.length; i++) {
        var b = digest[i] & 0xFF;
        hex.push((b < 16 ? '0' : '') + b.toString(16));
    }
    return hex.join('');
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
// 3. V3 Root 守护进程管理、单文件自释放与跨屏 Backend 抽象层
// ============================================================================
var Backend = {
    id: 'vdisplay',
    mode: String(V3_CONFIG.TOUCH_BACKEND || 'a11y').toLowerCase(),
    hasOverlayOnCapture: false,
    displayId: -1,
    uinputReady: false,
    socketName: '',
    rootShell: null,
    daemonProc: null,
    socket: null,
    dis: null,
    dos: null,
    socketLock: new java.util.concurrent.locks.ReentrantLock(),
    frameBuf: null,
    frameBufLen: 0,
    audioMuted: false,
    useOfBitmap: true,

    supportsTrueHold: function () {
        return this.mode === 'uinput' || this.mode === 'inject';
    },

    openRootShell: function () {
        if (this.rootShell) return this.rootShell;
        try {
            if (typeof Shell === 'function') {
                this.rootShell = new Shell({ root: true });
                return this.rootShell;
            }
        } catch (e) {
            log('[WARN] new Shell({ root: true }) failed, fallback to shell(cmd, true): ' + e);
            this.rootShell = null;
        }
        return null;
    },

    rootExec: function (cmd) {
        var sh = this.openRootShell();
        if (sh) {
            try {
                if (typeof sh.execForResult === 'function') {
                    var r = sh.execForResult(cmd);
                    return {
                        code: (r && typeof r.code === 'number') ? r.code : 0,
                        result: (r && r.result != null) ? String(r.result) : '',
                        error: (r && r.error != null) ? String(r.error) : ''
                    };
                }
                if (typeof sh.exec === 'function') {
                    var r2 = sh.exec(cmd);
                    if (r2 && typeof r2 === 'object' && ('result' in r2 || 'code' in r2)) {
                        return {
                            code: (typeof r2.code === 'number') ? r2.code : 0,
                            result: (r2.result != null) ? String(r2.result) : '',
                            error: (r2.error != null) ? String(r2.error) : ''
                        };
                    }
                    return { code: 0, result: r2 != null ? String(r2) : '', error: '' };
                }
            } catch (e) {
                log('[WARN] persistent rootShell exec failed, fallback to shell(): ' + e);
            }
        }
        var fb = shell(cmd, true);
        return {
            code: (fb && typeof fb.code === 'number') ? fb.code : -1,
            result: (fb && fb.result != null) ? String(fb.result) : '',
            error: (fb && fb.error != null) ? String(fb.error) : ''
        };
    },

    ensureHelperFile: function (fileName, b64Lines, expectedSize, expectedSha256) {
        var targetPath = CONFIG.HELPER_DIR + '/' + fileName;
        var checkCmd =
            'if [ -f ' + shQuote(targetPath) + ' ]; then ' +
            'sz=$(stat -c %s ' + shQuote(targetPath) + ' 2>/dev/null || wc -c < ' + shQuote(targetPath) + '); ' +
            'h=$(sha256sum ' + shQuote(targetPath) + ' 2>/dev/null | cut -d" " -f1); ' +
            'echo "$sz $h"; fi';
        var cur = this.rootExec(checkCmd);
        var curLine = String(cur.result || '').trim();
        if (curLine) {
            var parts = curLine.split(/\s+/);
            if (parts.length >= 2 && parseInt(parts[0], 10) === expectedSize && parts[1] === expectedSha256) {
                this.rootExec('chmod 755 ' + shQuote(targetPath));
                log('[V3] verified cached ' + fileName + ' (' + expectedSize + ' bytes)');
                return targetPath;
            }
        }

        var b64Str = b64Lines.join('');
        var bytes = android.util.Base64.decode(b64Str, android.util.Base64.DEFAULT);
        if (bytes.length !== expectedSize) {
            throw new Error('内嵌 ' + fileName + ' 长度校验失败: ' + bytes.length + ' != ' + expectedSize);
        }
        var actualHash = sha256Hex(bytes);
        if (actualHash !== expectedSha256) {
            throw new Error('内嵌 ' + fileName + ' SHA-256 校验失败: ' + actualHash);
        }

        var cacheDir = context.getCacheDir().getAbsolutePath();
        var tmpFile = new java.io.File(cacheDir, 'easy_pubgm_v3_' + fileName);
        var fos = new java.io.FileOutputStream(tmpFile);
        try {
            fos.write(bytes);
            fos.flush();
        } finally {
            fos.close();
        }

        var installCmd =
            'mkdir -p ' + shQuote(CONFIG.HELPER_DIR) + ' && ' +
            'cp ' + shQuote(tmpFile.getAbsolutePath()) + ' ' + shQuote(targetPath) + ' && ' +
            'chmod 755 ' + shQuote(targetPath) + ' && ' +
            'rm -f ' + shQuote(tmpFile.getAbsolutePath());
        var instRes = this.rootExec(installCmd);
        if (instRes.code !== 0) {
            throw new Error('写出 ' + targetPath + ' 失败 (code=' + instRes.code + '): ' + instRes.error);
        }

        var verify = this.rootExec(checkCmd);
        var vParts = String(verify.result || '').trim().split(/\s+/);
        if (vParts.length < 2 || parseInt(vParts[0], 10) !== expectedSize || vParts[1] !== expectedSha256) {
            throw new Error('目标文件 ' + targetPath + ' 落盘后 SHA-256 校验失败: ' + verify.result);
        }
        log('[V3] extracted ' + fileName + ' -> ' + targetPath + ' (' + expectedSize + ' bytes)');
        return targetPath;
    },

    drainJavaStreamAsync: function (stream, tag) {
        if (!stream) return;
        threads.start(function () {
            var br = null;
            try {
                br = new java.io.BufferedReader(
                    new java.io.InputStreamReader(stream, java.nio.charset.StandardCharsets.UTF_8)
                );
                var line;
                while ((line = br.readLine()) !== null) {
                    log(tag + ' ' + String(line));
                }
            } catch (e) {
                // ignore stream close on exit
            } finally {
                if (br) {
                    try { br.close(); } catch (e2) {}
                }
            }
        });
    },

    spawnDaemonProcess: function (cmd) {
        var proc = null;
        if (typeof shell !== 'undefined' && shell && typeof shell.spawn === 'function') {
            try {
                proc = shell.spawn(cmd, { root: true });
                log('[V3] spawned V3DisplayDaemon via shell.spawn({ root: true })');
            } catch (e) {
                log('[WARN] shell.spawn failed, fallback to ProcessBuilder(su): ' + e);
                proc = null;
            }
        }
        if (!proc) {
            var pb = new java.lang.ProcessBuilder(['su', '-c', cmd]);
            proc = pb.start();
            log('[V3] spawned V3DisplayDaemon via ProcessBuilder(su)');
        }

        // 异步排空 stdout/stderr，防止管道缓冲阻塞守护进程
        try {
            if (typeof proc.getInputStream === 'function') {
                this.drainJavaStreamAsync(proc.getInputStream(), '[DAEMON]');
            } else if (proc.inputStream) {
                this.drainJavaStreamAsync(proc.inputStream, '[DAEMON]');
            } else if (typeof proc.on === 'function') {
                proc.on('stdout', function (line) {
                    log('[DAEMON] ' + String(line).trim());
                });
            }
            if (typeof proc.getErrorStream === 'function') {
                this.drainJavaStreamAsync(proc.getErrorStream(), '[DAEMON_ERR]');
            } else if (proc.errorStream) {
                this.drainJavaStreamAsync(proc.errorStream, '[DAEMON_ERR]');
            } else if (typeof proc.on === 'function') {
                proc.on('stderr', function (line) {
                    log('[DAEMON_ERR] ' + String(line).trim());
                });
            }
        } catch (e2) {
            log('[WARN] attach daemon stream listener failed: ' + e2);
        }
        this.daemonProc = proc;
    },

    closeSocketQuietly: function () {
        try { if (this.dos) this.dos.close(); } catch (e) {}
        try { if (this.dis) this.dis.close(); } catch (e2) {}
        try { if (this.socket) this.socket.close(); } catch (e3) {}
        this.dos = null;
        this.dis = null;
        this.socket = null;
    },

    connectSocketOnce: function () {
        this.closeSocketQuietly();
        var sock = new android.net.LocalSocket();
        var addr = new android.net.LocalSocketAddress(
            this.socketName,
            android.net.LocalSocketAddress.Namespace.ABSTRACT
        );
        sock.connect(addr);
        sock.setSoTimeout(10000);
        this.socket = sock;
        this.dis = new java.io.DataInputStream(new java.io.BufferedInputStream(sock.getInputStream(), 65536));
        this.dos = new java.io.DataOutputStream(new java.io.BufferedOutputStream(sock.getOutputStream(), 8192));
    },

    sendTextCmd: function (cmdStr) {
        this.socketLock.lock();
        try {
            for (var attempt = 0; attempt < 2; attempt++) {
                try {
                    if (!this.socket || !this.dos || !this.dis) {
                        this.connectSocketOnce();
                    }
                    var cmdBytes = new java.lang.String(cmdStr).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    this.dos.writeInt(cmdBytes.length);
                    this.dos.write(cmdBytes);
                    this.dos.flush();

                    var status = this.dis.readInt();
                    var bodyLen = this.dis.readInt();
                    var bodyBytes = allocJavaArray(java.lang.Byte.TYPE, Math.max(0, bodyLen));
                    if (bodyLen > 0) {
                        this.dis.readFully(bodyBytes);
                    }
                    var bodyStr = String(new java.lang.String(bodyBytes, java.nio.charset.StandardCharsets.UTF_8));
                    return { status: status, body: bodyStr };
                } catch (e) {
                    this.closeSocketQuietly();
                    if (attempt === 1 || RUNTIME.exiting) {
                        throw e;
                    }
                    sleep(80);
                }
            }
        } finally {
            this.socketLock.unlock();
        }
        return { status: 1, body: 'DISCONNECTED' };
    },

    wrapRgbaBytesToImage: function (buf, w, h, pixelLen) {
        if (this.useOfBitmap) {
            var bmp = null;
            try {
                bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888);
                bmp.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(buf, 0, pixelLen));
                var wrapped = org.autojs.autojs.core.image.ImageWrapper.ofBitmap(bmp);
                if (wrapped) {
                    return wrapped;
                }
                bmp.recycle();
                bmp = null;
            } catch (e) {
                if (bmp) {
                    try { bmp.recycle(); } catch (e2) {}
                }
                this.useOfBitmap = false;
                log('[WARN] ImageWrapper.ofBitmap unavailable, switching to Mat fallback: ' + e);
            }
        }
        var mat = new CV.Mat(h, w, CV.CvType.CV_8UC4);
        try {
            mat.put(0, 0, buf);
            return images.matToImage(mat);
        } finally {
            mat.release();
        }
    },

    captureFrame: function () {
        this.socketLock.lock();
        try {
            if (!this.socket || !this.dos || !this.dis) {
                this.connectSocketOnce();
            }
            var cmdBytes = new java.lang.String('FRAME').getBytes(java.nio.charset.StandardCharsets.UTF_8);
            this.dos.writeInt(cmdBytes.length);
            this.dos.write(cmdBytes);
            this.dos.flush();

            var status = this.dis.readInt();
            var bodyLen = this.dis.readInt();
            if (status !== 0) {
                var errBytes = allocJavaArray(java.lang.Byte.TYPE, Math.max(0, bodyLen));
                if (bodyLen > 0) this.dis.readFully(errBytes);
                return null;
            }
            if (bodyLen < 12) {
                throw new Error('Invalid FRAME bodyLen=' + bodyLen);
            }
            var w = this.dis.readInt();
            var h = this.dis.readInt();
            var pixelLen = this.dis.readInt();
            if (w <= 0 || h <= 0 || pixelLen !== w * h * 4 || bodyLen !== 12 + pixelLen) {
                throw new Error('Malformed FRAME header w=' + w + ' h=' + h + ' pixelLen=' + pixelLen + ' bodyLen=' + bodyLen);
            }
            if (!this.frameBuf || this.frameBufLen !== pixelLen) {
                this.frameBuf = allocJavaArray(java.lang.Byte.TYPE, pixelLen);
                this.frameBufLen = pixelLen;
            }
            this.dis.readFully(this.frameBuf, 0, pixelLen);
            return this.wrapRgbaBytesToImage(this.frameBuf, w, h, pixelLen);
        } catch (e) {
            this.closeSocketQuietly();
            throw e;
        } finally {
            this.socketLock.unlock();
        }
    },

    a11yDispatchPoints: function (points, durMs) {
        var svc = auto.service;
        if (!svc) {
            throw new Error('无障碍服务未连接 (auto.service == null)');
        }
        var GD = android.accessibilityservice.GestureDescription;
        var Path = android.graphics.Path;
        var CountDownLatch = java.util.concurrent.CountDownLatch;
        var TimeUnit = java.util.concurrent.TimeUnit;

        var path = new Path();
        var x0 = clamp(Math.round(points[0][0]), 1, SCREEN.W - 2);
        var y0 = clamp(Math.round(points[0][1]), 1, SCREEN.H - 2);
        path.moveTo(x0, y0);
        if (points.length === 1) {
            path.lineTo(clamp(x0 + 1, 1, SCREEN.W - 2), y0);
        } else {
            for (var i = 1; i < points.length; i++) {
                var px = clamp(Math.round(points[i][0]), 1, SCREEN.W - 2);
                var py = clamp(Math.round(points[i][1]), 1, SCREEN.H - 2);
                path.lineTo(px, py);
            }
        }

        var dMs = clamp(Math.round(durMs || 60), 10, 60000);
        var stroke = new GD.StrokeDescription(path, 0, dMs, false);
        var desc = new GD.Builder().setDisplayId(this.displayId).addStroke(stroke).build();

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
        var accepted = svc.dispatchGesture(desc, cb, null);
        if (!accepted) {
            log('[WARN] a11y dispatchGesture rejected on displayId=' + this.displayId);
            return false;
        }
        latch.await(dMs + 2500, TimeUnit.MILLISECONDS);
        return status === 'completed';
    },

    tap: function (x, y, durMs) {
        var tx = clamp(Math.round(x), 1, SCREEN.W - 2);
        var ty = clamp(Math.round(y), 1, SCREEN.H - 2);
        var dMs = clamp(Math.round(durMs || 65), 10, 30000);
        if (this.mode === 'a11y') {
            return this.a11yDispatchPoints([[tx, ty]], dMs);
        }
        var res = this.sendTextCmd('TAP ' + tx + ' ' + ty + ' ' + dMs);
        return res.status === 0;
    },

    swipe: function (points, durMs) {
        if (!points || points.length < 2) return false;
        var dMs = clamp(Math.round(durMs || 300), 15, 30000);
        if (this.mode === 'a11y') {
            return this.a11yDispatchPoints(points, dMs);
        }
        if (points.length === 2) {
            var x1 = clamp(Math.round(points[0][0]), 1, SCREEN.W - 2);
            var y1 = clamp(Math.round(points[0][1]), 1, SCREEN.H - 2);
            var x2 = clamp(Math.round(points[1][0]), 1, SCREEN.W - 2);
            var y2 = clamp(Math.round(points[1][1]), 1, SCREEN.H - 2);
            var res = this.sendTextCmd('SWIPE ' + x1 + ' ' + y1 + ' ' + x2 + ' ' + y2 + ' ' + dMs);
            return res.status === 0;
        }
        // 多点路径分段平滑移动（槽位 2，避免与槽位 0 冲突）
        var slot = 2;
        var segs = points.length - 1;
        var segDur = Math.max(16, Math.round(dMs / segs));
        this.holdStart(slot, points[0][0], points[0][1]);
        try {
            for (var i = 1; i < points.length && !RUNTIME.exiting; i++) {
                var sx = points[i - 1][0], sy = points[i - 1][1];
                var ex = points[i][0], ey = points[i][1];
                var steps = Math.max(2, Math.round(segDur / 16));
                var stepMs = Math.max(10, Math.round(segDur / steps));
                for (var s = 1; s <= steps && !RUNTIME.exiting; s++) {
                    sleep(stepMs);
                    var f = s / steps;
                    this.holdMove(slot, sx + (ex - sx) * f, sy + (ey - sy) * f);
                }
            }
        } finally {
            this.holdEnd(slot);
        }
        return true;
    },

    holdStart: function (slot, x, y) {
        if (!this.supportsTrueHold()) return false;
        var tx = clamp(Math.round(x), 1, SCREEN.W - 2);
        var ty = clamp(Math.round(y), 1, SCREEN.H - 2);
        var res = this.sendTextCmd('DOWN ' + slot + ' ' + tx + ' ' + ty);
        return res.status === 0;
    },

    holdMove: function (slot, x, y) {
        if (!this.supportsTrueHold()) return false;
        var tx = clamp(Math.round(x), 1, SCREEN.W - 2);
        var ty = clamp(Math.round(y), 1, SCREEN.H - 2);
        var res = this.sendTextCmd('MOVE ' + slot + ' ' + tx + ' ' + ty);
        return res.status === 0;
    },

    holdEnd: function (slot) {
        if (!this.supportsTrueHold()) return false;
        try {
            var res = this.sendTextCmd('UP ' + slot);
            return res.status === 0;
        } catch (e) {
            return false;
        }
    },

    setGameAudioMuted: function (muted) {
        var mode = muted ? 'ignore' : 'default';
        var cmd =
            'appops set ' + CONFIG.PUBGM_PKG + ' PLAY_AUDIO ' + mode + ' && ' +
            'appops set ' + CONFIG.PUBGM_PKG + ' TAKE_AUDIO_FOCUS ' + mode;
        var r = this.rootExec(cmd);
        if (r.code === 0) {
            this.audioMuted = !!muted;
            log('[V3] game audio appops -> ' + mode);
        } else {
            log('[WARN] setGameAudioMuted(' + mode + ') failed: ' + r.error);
        }
    },

    launchGameInVD: function () {
        if (this.displayId <= 0) return;
        var comp = CONFIG.PUBGM_PKG + '/' + CONFIG.PUBGM_ACTIVITY;
        var cmd = 'am start --display ' + this.displayId + ' -n ' + comp;
        var r = this.rootExec(cmd);
        log('[V3] am start --display ' + this.displayId + ' code=' + r.code +
            (r.result ? (' out=' + String(r.result).trim().replace(/\s+/g, ' ')) : ''));
    },

    init: function () {
        if (this.mode !== 'a11y' && this.mode !== 'uinput' && this.mode !== 'inject') {
            log('[WARN] unknown TOUCH_BACKEND=' + this.mode + ', fallback to a11y');
            this.mode = 'a11y';
        }

        // 1. 仅 a11y 模式等待无障碍服务；uinput / inject 模式完全不依赖无障碍
        if (this.mode === 'a11y') {
            auto.waitFor();
            if (!auto.service) {
                throw new Error('TOUCH_BACKEND=a11y 需要开启 AutoJS6 无障碍服务');
            }
            log('[V3] a11y backend ready (zero /dev/uinput footprint)');
        }

        // 2. 校验 Root 权限
        var idCheck = this.rootExec('id -u');
        if (String(idCheck.result || '').trim() !== '0') {
            throw new Error('V3 虚拟副屏需要 Root 权限（当前 id -u=' + String(idCheck.result || '').trim() + '）');
        }

        // 3. 单文件自释放并校验 v3_daemon.dex 与 uinput_touch 的大小和 SHA-256
        var dexPath = this.ensureHelperFile(
            CONFIG.DAEMON_DEX_NAME,
            EMBEDDED_ASSETS.DAEMON_DEX_B64,
            EMBEDDED_ASSETS.DAEMON_DEX_SIZE,
            EMBEDDED_ASSETS.DAEMON_DEX_SHA256
        );
        var uinputPath = this.ensureHelperFile(
            CONFIG.UINPUT_BIN_NAME,
            EMBEDDED_ASSETS.UINPUT_BIN_B64,
            EMBEDDED_ASSETS.UINPUT_BIN_SIZE,
            EMBEDDED_ASSETS.UINPUT_BIN_SHA256
        );

        // 4. 启动 V3DisplayDaemon（严格仅 uinput 模式传 mountUinput=1）
        var mountUinput = (this.mode === 'uinput') ? '1' : '0';
        this.socketName = 'easy_pubgm_v3_' + (nowMs() % 1000000);
        var daemonCmd =
            'CLASSPATH=' + shQuote(dexPath) + ' app_process /system/bin V3DisplayDaemon ' +
            shQuote(this.socketName) + ' ' +
            V3_CONFIG.VD_WIDTH + ' ' +
            V3_CONFIG.VD_HEIGHT + ' ' +
            V3_CONFIG.VD_DPI + ' ' +
            V3_CONFIG.VD_FPS + ' ' +
            shQuote(V3_CONFIG.VD_NAME) + ' ' +
            shQuote(V3_CONFIG.VD_UNIQUE_ID) + ' ' +
            mountUinput + ' ' +
            shQuote(uinputPath) + ' ' +
            shQuote(V3_CONFIG.TOUCH_PORT) + ' ' +
            shQuote(V3_CONFIG.TOUCH_DEVICE_NAME);

        this.spawnDaemonProcess(daemonCmd);

        // 5. 连接 abstract LocalSocket 并拉取 INFO 获取真实 vdDisplayId
        var deadline = nowMs() + 12000;
        var info = null;
        var lastErr = '';
        while (nowMs() < deadline && !RUNTIME.exiting) {
            try {
                var resp = this.sendTextCmd('INFO');
                if (resp.status === 0 && resp.body) {
                    info = JSON.parse(resp.body);
                    break;
                }
                lastErr = resp.body || ('status=' + resp.status);
            } catch (e) {
                lastErr = String(e);
            }
            sleep(150);
        }
        if (!info || typeof info.displayId !== 'number' || info.displayId <= 0) {
            throw new Error('连接 V3DisplayDaemon 失败: ' + lastErr);
        }

        this.displayId = info.displayId;
        this.uinputReady = !!info.uinputReady;
        SCREEN.W = info.width || V3_CONFIG.VD_WIDTH;
        SCREEN.H = info.height || V3_CONFIG.VD_HEIGHT;

        log('[V3] daemon INFO: displayId=' + this.displayId +
            ' size=' + SCREEN.W + 'x' + SCREEN.H +
            ' dpi=' + info.dpi +
            ' uniqueId=' + info.uniqueId +
            ' backend=' + this.mode +
            ' uinputReady=' + this.uinputReady);

        if (this.mode === 'uinput' && !this.uinputReady) {
            log('[WARN] uinput 未就绪，守护进程已自动降级至 IInputManager.injectInputEvent');
        }

        // 6. 音频静音隔离（不干扰主屏播放音频）
        if (V3_CONFIG.MUTE_GAME_AUDIO) {
            this.setGameAudioMuted(true);
        }

        // 7. 仅在虚拟屏与 uinput 完全就绪后再在副屏启动游戏（杜绝 CONFIG_TOUCHSCREEN 触发 UE4 重建）
        if (V3_CONFIG.LAUNCH_GAME_IN_VD) {
            this.launchGameInVD();
        }
    },

    destroy: function () {
        // 1. 释放可能按住的多点槽位
        if (this.supportsTrueHold() && this.socket) {
            try { this.holdEnd(0); } catch (e) {}
            try { this.holdEnd(1); } catch (e2) {}
            try { this.holdEnd(2); } catch (e3) {}
        }

        // 2. 向 V3DisplayDaemon 发送 QUIT 销毁虚拟屏与 uinput
        if (this.socket || this.socketName) {
            try {
                this.sendTextCmd('QUIT');
            } catch (e4) {
                // ignore
            }
            this.closeSocketQuietly();
        }

        // 3. 恢复和平精英音频 appops
        if (this.audioMuted) {
            try {
                this.setGameAudioMuted(false);
            } catch (e5) {
                // ignore
            }
        }

        // 4. 关闭守护进程与常驻 Root Shell
        if (this.daemonProc) {
            try {
                if (typeof this.daemonProc.kill === 'function') this.daemonProc.kill();
                else if (typeof this.daemonProc.destroy === 'function') this.daemonProc.destroy();
            } catch (e6) {
                // ignore
            }
            this.daemonProc = null;
        }
        if (this.rootShell) {
            try {
                if (typeof this.rootShell.exit === 'function') this.rootShell.exit();
            } catch (e7) {
                // ignore
            }
            this.rootShell = null;
        }
    }
};

function cleanupAll() {
    RUNTIME.exiting = true;
    if (RUNTIME.cleanedUp) return;
    RUNTIME.cleanedUp = true;

    try { stopSprintThread(); } catch (e) {}
    try { Backend.destroy(); } catch (e2) {}
    if (RUNTIME.window) {
        try {
            RUNTIME.window.close();
        } catch (e3) {
            // ignore
        }
        RUNTIME.window = null;
    }
    log('[V3] cleanup complete');
}

events.on('exit', function () {
    cleanupAll();
});

// ============================================================================
// 4. 悬浮窗与日志（默认关闭保持主屏零干扰；SHOW_FLOATY=true 时启用左下角窄条）
// ============================================================================
function initFloaty() {
    if (!V3_CONFIG.SHOW_FLOATY) {
        log('[INIT] floaty disabled (V3_CONFIG.SHOW_FLOATY=false)');
        return;
    }
    var xml =
        '<frame w="*" h="auto" gravity="left|center_vertical">' +
        '  <card w="auto" h="auto" cardCornerRadius="8dp" cardBackgroundColor="#99000000" contentPadding="6dp">' +
        '    <text id="statusText" w="auto" text="V3 副屏初始化中..." textSize="11sp" textColor="#FFFFFF" singleLine="true" />' +
        '  </card>' +
        '</frame>';

    try {
        RUNTIME.window = floaty.rawWindow(xml);
        RUNTIME.window.setTouchable(false);
        var mw = (typeof device !== 'undefined' && device.width > 0) ? device.width : 1080;
        var mh = (typeof device !== 'undefined' && device.height > 0) ? device.height : 2400;
        var fw = Math.round(mw * (mw > mh ? 0.30 : 0.62));
        RUNTIME.window.setSize(fw, -2);
        var fx = Math.round(mw * 0.02);
        var fy = Math.round(mh * 0.90);
        RUNTIME.window.setPosition(fx, fy);
        log('[INIT] main-screen floaty ready at (' + fx + ',' + fy + ') w=' + fw);
    } catch (e) {
        log('[WARN] floaty init failed: ' + e);
        RUNTIME.window = null;
    }
}

function tip(msg) {
    var prefix = '[V3][' + STATS.totalLostScore + '][' + (STATS.currentLevel || '-') + '] ';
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
        log(full);
    }
}

// ============================================================================
// 5. 持久化标定缓存（独立存储 easy_pubgm_v3_calib，按后端与分辨率隔离）
// ============================================================================
function calibKey() {
    return 'profile_' + Backend.mode + '_' + SCREEN.W + 'x' + SCREEN.H;
}

function loadCalib() {
    var raw = CALIB_STORE.get(calibKey(), null);
    if (raw && raw.version === CONFIG.CALIB_VERSION && raw.w === SCREEN.W && raw.h === SCREEN.H) {
        CALIB = raw;
        log('[CALIB] loaded ' + calibKey() + ': ' + JSON.stringify({
            minimap: CALIB.minimap ? true : false,
            fullMap: CALIB.fullMap ? true : false,
            joystick: CALIB.joystick ? true : false,
            emoteBtn: CALIB.emoteBtn ? true : false,
            emoteTarget: CALIB.emoteTarget ? CALIB.emoteTarget.name : null,
            leaveBtn: CALIB.leaveBtn ? true : false,
            camera: CALIB.camera ? CALIB.camera : null
        }));
    } else {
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
                pxPerDeg: SCREEN.W * CONFIG.DEFAULT_PX_PER_DEG_RATIO,
                turnSign: 1,
                samples: 0
            },
            compass: {
                degPerPx: 0
            }
        };
        saveCalib();
        log('[CALIB] initialized fresh profile for ' + calibKey());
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
// 6. 零 MediaProjection 副屏抓帧、OpenCV 初始化与通道顺序自检 (RGBA vs BGRA)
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
    for (var attempt = 0; attempt < 3; attempt++) {
        if (RUNTIME.exiting) return null;
        try {
            var img = Backend.captureFrame();
            if (img && img.width > 0 && img.height > 0) {
                updateScreenDims(img);
                return img;
            }
        } catch (e) {
            log('[WARN] virtual-display capture attempt ' + (attempt + 1) + ' failed: ' + e);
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

function initOpenCvOnly() {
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
    log('[INIT] opencv ready (' + (nowMs() - t0) + 'ms, zero MediaProjection)');
}

function initScreenProfile() {
    // 等待虚拟副屏游戏渲染出首帧（不干扰主屏）
    var deadline = nowMs() + CONFIG.FIRST_FRAME_WAIT_MS;
    var firstImg = null;
    while (nowMs() < deadline && !RUNTIME.exiting) {
        var cand = safeCapture();
        if (cand) {
            firstImg = cand;
            break;
        }
        sleep(300);
    }
    if (!firstImg) {
        throw new Error('等待虚拟副屏首帧超时，请确认和平精英已在副屏启动');
    }
    try {
        detectMatChannelOrder(firstImg);
        log('[INIT] vdDisplayId=' + Backend.displayId + ' screen=' + SCREEN.W + 'x' + SCREEN.H +
            ' backend=' + Backend.mode);
    } finally {
        safeRecycle(firstImg);
    }
    loadCalib();
}

// ============================================================================
// 7. 无闪切 Root 预热 RapidOCR (plugin.rapidocr.ppocrv6 + 20s 保活，零主屏抢焦)
// ============================================================================
function createTinyBlankImage() {
    var bmp = android.graphics.Bitmap.createBitmap(64, 64, android.graphics.Bitmap.Config.ARGB_8888);
    bmp.eraseColor(android.graphics.Color.WHITE);
    if (Backend.useOfBitmap) {
        try {
            var w = org.autojs.autojs.core.image.ImageWrapper.ofBitmap(bmp);
            if (w) return w;
        } catch (e) {
            Backend.useOfBitmap = false;
        }
    }
    try { bmp.recycle(); } catch (e2) {}
    var m = new CV.Mat(64, 64, CV.CvType.CV_8UC4, new CV.Scalar(255, 255, 255, 255));
    try {
        return images.matToImage(m);
    } finally {
        m.release();
    }
}

function wakeRapidOcrPluginViaRoot() {
    var selfPkg = '';
    try {
        selfPkg = String(context.getPackageName() || 'org.autojs.autojs6');
    } catch (e) {
        selfPkg = 'org.autojs.autojs6';
    }
    var rapidPkg = CONFIG.RAPIDOCR_PKG;

    var cmds = [
        'dumpsys deviceidle whitelist +' + selfPkg + ' +' + rapidPkg + ' >/dev/null 2>&1',
        'cmd appops set ' + selfPkg + ' RUN_IN_BACKGROUND allow >/dev/null 2>&1',
        'cmd appops set ' + selfPkg + ' RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1',
        'cmd appops set ' + rapidPkg + ' RUN_IN_BACKGROUND allow >/dev/null 2>&1',
        'cmd appops set ' + rapidPkg + ' RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1',
        'am set-inactive ' + rapidPkg + ' false >/dev/null 2>&1',
        'am set-standby-bucket ' + rapidPkg + ' active >/dev/null 2>&1'
    ];

    // 动态发现 RapidOCR 插件 Service，经 Root 无界面 am startservice 拉活进程（全程不抢主屏焦点）
    try {
        var pm = context.getPackageManager();
        var pkgInfo = pm.getPackageInfo(rapidPkg, android.content.pm.PackageManager.GET_SERVICES);
        if (pkgInfo && pkgInfo.services) {
            for (var i = 0; i < pkgInfo.services.length; i++) {
                var si = pkgInfo.services[i];
                if (si && si.name) {
                    cmds.push('am startservice -n ' + rapidPkg + '/' + String(si.name) + ' >/dev/null 2>&1');
                }
            }
        }
    } catch (e2) {
        log('[WARN] query RapidOCR services failed: ' + e2);
    }

    Backend.rootExec(cmds.join('; '));
    log('[INIT] Root background whitelist & headless RapidOCR wake done (zero foreground flash)');
}

function initOcrEngines() {
    wakeRapidOcrPluginViaRoot();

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
    // 严格传入整数像素 [x, y, w, h]（w, h >= 4），防止 AutoJS6 按物理主屏尺寸换算小数比例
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

    try {
        if (OCR_CTX.useRapid) {
            var rOpts = { maxSideLen: opts.maxSideLen || 640 };
            if (region) rOpts.region = region;
            raw = ocr.rapid.detect(img, rOpts);
        } else {
            raw = region ? ocr.detect(img, { region: region }) : ocr.detect(img);
        }
        OCR_CTX.lastCallAt = nowMs();
    } catch (e) {
        log('[WARN] detectText error: ' + e);
        return [];
    }

    if (!raw || !raw.length) return [];
    var filterOverlay = !!Backend.hasOverlayOnCapture;
    var isFullFrame = (SCREEN.W > 0 && SCREEN.H > 0 && img.width === SCREEN.W && img.height === SCREEN.H);
    var floatyMaxX = SCREEN.W * 0.34;
    var floatyMinY = SCREEN.H * 0.88;
    var out = [];
    for (var i = 0; i < raw.length; i++) {
        var item = raw[i];
        var lbl = String(item.label || item.text || '').trim();
        if (!lbl) continue;
        if (lbl.indexOf('][') !== -1) continue;
        var b = item.bounds || null;
        if (filterOverlay && isFullFrame && b) {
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

    for (var i = start; i !== end; i += step) {
        var lbl = results[i].label;
        if (isRegex) {
            if (pattern.test(lbl)) return results[i];
        } else {
            for (var j = 0; j < terms.length; j++) {
                var t = terms[j];
                if (exact ? (lbl === t) : (lbl.indexOf(t) !== -1)) {
                    return results[i];
                }
            }
        }
    }
    return null;
}

function clickPoint(x, y, opts) {
    opts = opts || {};
    var maxOffset = (typeof opts.maxOffset === 'number') ? opts.maxOffset : 6;
    var clickTime = (typeof opts.clickTime === 'number') ? opts.clickTime : 65;
    var cx = clamp(Math.round(x + randRange(-maxOffset, maxOffset)), 2, SCREEN.W - 2);
    var cy = clamp(Math.round(y + randRange(-maxOffset, maxOffset)), 2, SCREEN.H - 2);
    Backend.tap(cx, cy, clickTime);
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
    Backend.tap(tx, ty, clickTime);
    return true;
}

function clickNormalized(nx, ny, opts) {
    return clickPoint(SCREEN.W * nx, SCREEN.H * ny, opts);
}

// ============================================================================
// 8. 布局无关小地图自动定位 + 出生岛左摇杆自发现 + 指南针闭环转向（含 720p 比例化适配）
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

                    var pad = 4;
                    var innerL = boxSum(intGray, cx + 1, cy + 4, cx + 1 + pad, cy + s - 4) / (pad * (s - 8));
                    var outerL = (cx >= pad) ? (boxSum(intGray, cx - pad, cy + 4, cx, cy + s - 4) / (pad * (s - 8))) : innerL;
                    var innerR = boxSum(intGray, cx + s - 1 - pad, cy + 4, cx + s - 1, cy + s - 4) / (pad * (s - 8));
                    var outerR = (cx + s + pad <= sw) ? (boxSum(intGray, cx + s, cy + 4, cx + s + pad, cy + s - 4) / (pad * (s - 8))) : innerR;
                    var jumpScore = Math.min(1.0, (Math.abs(innerL - outerL) + Math.abs(innerR - outerR)) / 80.0);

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

function locateFullMapRoi(img) {
    var W = img.width;
    var H = img.height;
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
        var minX = Math.floor(sw * 0.04);
        var padR = Math.floor(sw * 0.02);

        for (var si = 0; si < sizes.length; si++) {
            var s = sizes[si];
            var sy = Math.floor((sh - s) / 2);
            var maxX = sw - s - padR;
            for (var sx = minX; sx < maxX; sx += 3) {
                var seaRatio = meanSlice(pB, sx, sx + s);
                if (seaRatio < 0.05 || seaRatio > 0.92) continue;
                var edgeL = maxEdge(sx - 2, sx + 3);
                var edgeR = maxEdge(sx + s - 2, sx + s + 3);
                var inV = meanSlice(pV, sx + 6, sx + s - 6);
                var outL = meanSlice(pV, sx - 25, Math.max(1, sx - 2));
                var outR = meanSlice(pV, Math.min(sw - 1, sx + s + 2), Math.min(sw, sx + s + 25));
                var score =
                    2.2 * (edgeL + edgeR) +
                    0.02 * (inV - 0.5 * (outL + outR)) +
                    0.8 * Math.min(0.5, seaRatio) +
                    (s === sh ? 0.35 : 0.0);

                if (!best || score > best.score) {
                    best = {
                        score: score,
                        edgeL: edgeL,
                        edgeR: edgeR,
                        seaRatio: seaRatio,
                        roi: [
                            Math.round(sx / scale),
                            Math.round(sy / scale),
                            Math.round(s / scale),
                            Math.round(s / scale)
                        ]
                    };
                }
            }
        }

        if (!best) {
            var fallbackS = H;
            var fx = Math.floor((W - fallbackS) / 2);
            return {
                roi: [fx, 0, fallbackS, fallbackS],
                closePt: [Math.min(W - 40, fx + fallbackS + Math.round(fallbackS * 0.06)), Math.round(fallbackS * 0.055)],
                score: 0,
                isFullMap: false
            };
        }

        var r = best.roi;
        var closeX = Math.min(W - 40, r[0] + r[2] + Math.round(r[2] * 0.06));
        var closeY = r[1] + Math.round(r[2] * 0.055);
        var isFullMap = (best.score >= 2.2 && (best.edgeL >= 0.35 || best.edgeR >= 0.35));
        return {
            roi: r,
            closePt: [closeX, closeY],
            score: best.score,
            seaRatio: best.seaRatio,
            isFullMap: isFullMap
        };
    } finally {
        releaseMats([gxMat, hsv, gray, bgr, small]);
    }
}

function openFullMapAndVerify() {
    var initImg = safeCapture();
    if (!initImg) return null;
    try {
        var already = locateFullMapRoi(initImg);
        if (already.isFullMap) {
            return already;
        }

        if (CALIB.minimap) {
            clickNormalized(CALIB.minimap.nx, CALIB.minimap.ny, { maxOffset: 8, clickTime: 65 });
            sleep(300);
            var afterCached = safeCapture();
            if (afterCached) {
                try {
                    var resCached = locateFullMapRoi(afterCached);
                    if (resCached.isFullMap) {
                        CALIB.fullMap = {
                            nx: resCached.roi[0] / SCREEN.W,
                            ny: resCached.roi[1] / SCREEN.H,
                            ns: resCached.roi[2] / SCREEN.H,
                            closeNx: resCached.closePt[0] / SCREEN.W,
                            closeNy: resCached.closePt[1] / SCREEN.H
                        };
                        saveCalib();
                        return resCached;
                    }
                } finally {
                    safeRecycle(afterCached);
                }
            }
            log('[CALIB] cached minimap missed, invalidating and re-scanning HUD');
            CALIB.minimap = null;
            saveCalib();
        }

        var cands = detectMinimapCandidates(initImg);
        for (var i = 0; i < cands.length; i++) {
            var b = cands[i].bbox;
            var cx = b[0] + b[2] * 0.5;
            var cy = b[1] + b[3] * 0.5;
            clickPoint(cx, cy, { maxOffset: 6, clickTime: 65 });
            sleep(300);
            var checkImg = safeCapture();
            if (!checkImg) continue;
            try {
                var mapRes = locateFullMapRoi(checkImg);
                if (mapRes.isFullMap) {
                    CALIB.minimap = {
                        nx: cx / SCREEN.W,
                        ny: cy / SCREEN.H,
                        nw: b[2] / SCREEN.W,
                        nh: b[3] / SCREEN.H
                    };
                    CALIB.fullMap = {
                        nx: mapRes.roi[0] / SCREEN.W,
                        ny: mapRes.roi[1] / SCREEN.H,
                        ns: mapRes.roi[2] / SCREEN.H,
                        closeNx: mapRes.closePt[0] / SCREEN.W,
                        closeNy: mapRes.closePt[1] / SCREEN.H
                    };
                    saveCalib();
                    log('[CALIB] auto-located minimap Cand#' + (i + 1) +
                        ' norm=(' + CALIB.minimap.nx.toFixed(3) + ',' + CALIB.minimap.ny.toFixed(3) + ')');
                    return mapRes;
                }
            } finally {
                safeRecycle(checkImg);
            }
        }
        return null;
    } finally {
        safeRecycle(initImg);
    }
}

function closeFullMapIfOpen(closePt) {
    var img = safeCapture();
    if (!img) return;
    try {
        var check = locateFullMapRoi(img);
        if (!check.isFullMap) return;
        var pt = closePt || check.closePt;
        clickPoint(pt[0], pt[1], { maxOffset: 5, clickTime: 60 });
        sleep(220);
    } finally {
        safeRecycle(img);
    }

    var img2 = safeCapture();
    if (!img2) return;
    try {
        var check2 = locateFullMapRoi(img2);
        if (check2.isFullMap) {
            clickPoint(check2.closePt[0], check2.closePt[1], { maxOffset: 4, clickTime: 65 });
            sleep(200);
        }
    } finally {
        safeRecycle(img2);
    }
}

// ============================================================================
// 8.2 出生岛左摇杆与冲刺锁自发现（720p 比例化面积下限）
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

        // 720p 适配：1600x720 下面积缩为 1/4（~92px），下限降为 40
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

        Backend.swipe([[jx, jy], [jx, sy]], 900);
        sleep(180);

        var img = safeCapture();
        if (!img) continue;
        try {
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
// 8.3 顶部指南针白字增强读取 + 灵敏度自标定 + 闭环转向（含 720p 2x 上采样与比例阈值）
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
    var processedMat = new CV.Mat();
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

        // 720p 适配：按画面高度比例选取奇数核（720p -> 11x11，1440p -> 21x21）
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
            var isWhite = ((vv > 180 && sv < 75) || (hv > 22 && sv < 85 && vv > 140));
            // 0 = 黑字, -1 (0xFF) = 白底
            outArr[i] = isWhite ? 0 : -1;
        }

        binMat = new CV.Mat(rows, cols, CV.CvType.CV_8UC1);
        binMat.put(0, 0, outArr);

        if (SCREEN.H < 1000) {
            // 720p 适配：跳过易侵蚀细黑字笔画的 2x2 MORPH_CLOSE，直接 2x 上采样供 RapidOCR 识别
            upsampledMat = new CV.Mat();
            CV.Imgproc.resize(binMat, upsampledMat, new CV.Size(cols * 2, rows * 2), 0, 0, CV.Imgproc.INTER_CUBIC);
            CV.Imgproc.cvtColor(upsampledMat, rgbaMat, CV.Imgproc.COLOR_GRAY2RGBA);
        } else {
            kernel = CV.Imgproc.getStructuringElement(CV.Imgproc.MORPH_RECT, new CV.Size(2, 2));
            CV.Imgproc.morphologyEx(binMat, processedMat, CV.Imgproc.MORPH_CLOSE, kernel);
            CV.Imgproc.cvtColor(processedMat, rgbaMat, CV.Imgproc.COLOR_GRAY2RGBA);
        }

        return images.matToImage(rgbaMat);
    } finally {
        releaseMats([rgbaMat, upsampledMat, kernel, processedMat, binMat, highV, blurV, vMat, sMat, hMat, hsv, bgr, sub]);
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
        // 若经过 2x 上采样，将 OCR 坐标还原至原屏宽像素，保证 degPerPx 与 minTickDx 口径统一
        var invScale = wideRoi[2] / Math.max(1, enhWide.width);
        for (var j = 0; j < wRes.length; j++) {
            if (!wRes[j].bounds) continue;
            var ang = parseCompassToken(wRes[j].label);
            if (ang === null) continue;
            var tx = ((wRes[j].bounds.left + wRes[j].bounds.right) * 0.5) * invScale;
            ticks.push({ x: tx, deg: ang });
        }

        // 720p 比例化阈值：minTickDx 与 maxSlope 均随 SCREEN.W 自适应缩放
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
    // 严格落在右下半屏空旷区 y≈0.66H, x∈[0.62W..0.90W]，完全避开小眼睛与小地图
    var y = Math.round(SCREEN.H * 0.66);
    var minX = Math.round(SCREEN.W * 0.62);
    var maxX = Math.round(SCREEN.W * 0.90);
    var maxSpan = maxX - minX;
    var clippedDx = clamp(Math.round(dxPx), -maxSpan, maxSpan);
    // 720p 比例化最小有效滑动阈值与滑速
    var minClippedDx = Math.max(6, Math.round(SCREEN.W * 0.004));
    if (Math.abs(clippedDx) < minClippedDx) return 0;

    var x1, x2;
    if (clippedDx < 0) {
        x1 = Math.round(SCREEN.W * 0.88);
        x2 = clamp(x1 + clippedDx, minX, maxX);
    } else {
        x1 = Math.round(SCREEN.W * 0.62);
        x2 = clamp(x1 + clippedDx, minX, maxX);
    }
    var actualDx = x2 - x1;
    var swipeSpeed = Math.max(0.3, SCREEN.W * 0.000375);
    var dur = clamp(Math.round(Math.abs(actualDx) / swipeSpeed), 180, 520);
    Backend.swipe([[x1, y], [x2, y]], dur);
    return actualDx;
}

function lookUp() {
    var x = Math.round(SCREEN.W * 0.82);
    Backend.swipe([[x, Math.round(SCREEN.H * 0.82)], [x, Math.round(SCREEN.H * 0.40)]], 320);
}

function lookDown() {
    var x = Math.round(SCREEN.W * 0.82);
    Backend.swipe([[x, Math.round(SCREEN.H * 0.40)], [x, Math.round(SCREEN.H * 0.84)]], 300);
    sleep(80);
    Backend.swipe([[x, Math.round(SCREEN.H * 0.40)], [x, Math.round(SCREEN.H * 0.84)]], 300);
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

    var hCur = null;
    var img0 = safeCapture();
    if (img0) {
        try {
            hCur = readCompassHeading(img0);
        } finally {
            safeRecycle(img0);
        }
    }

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

    var minObsDx = Math.max(18, Math.round(SCREEN.W * 0.0125));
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
        if (hNext === null) break;

        var obsDTheta = wrap180(hNext - hCur);
        if (Math.abs(obsDTheta) >= 10 && Math.abs(actualDx) >= minObsDx) {
            var obsSign = (obsDTheta * actualDx >= 0) ? 1 : -1;
            if (cam.samples === 0 && obsSign !== cam.turnSign) {
                cam.turnSign = obsSign;
                log('[CALIB] updated turnSign=' + cam.turnSign);
            }
            var obsPxPerDeg = Math.abs(actualDx) / Math.abs(obsDTheta);
            if (obsPxPerDeg >= SCREEN.W * 0.0005 && obsPxPerDeg <= SCREEN.W * 0.004) {
                if (cam.samples === 0) {
                    cam.pxPerDeg = obsPxPerDeg;
                } else {
                    cam.pxPerDeg = cam.pxPerDeg * 0.65 + obsPxPerDeg * 0.35;
                }
                cam.samples++;
                saveCalib();
            }
        } else if (Math.abs(obsDTheta) < 3) {
            log('[NAV] swipe produced minimal turn (' + hCur + '->' + hNext + '), waiting 250ms');
            sleep(250);
        }

        hCur = hNext;
    }

    log('[NAV] heading after loop: cur=' + hCur + ' target=' + targetDeg.toFixed(1));
    return Math.abs(wrap180(targetDeg - hCur)) <= tol * 1.8;
}

// ============================================================================
// 8.4 出生岛表情轮盘自动点击跳舞（720p 比例化自适应）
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
    var topRes = detectText(img, { region: normRegion(0.04, 0.02, 0.94, 0.22), maxSideLen: 640 });
    if (!findMatch(topRes, '高频设置|辅助瞄准|云端方案管理|基础设置|操作设置|画面设置|灵敏度设置')) {
        return false;
    }
    log('[EMOTE] detected settings page accidentally opened, closing via top-right X');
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
// 9. 大地图红白航线 + 黄色 1 号飞机 + 深海分割 + 72 方向穿透外海射线最短入水规划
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
        return bgr;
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
    var rErode = (typeof erodeRadius === 'number') ? erodeRadius : 6;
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
            loS = Math.max(28, sMed - 65);
            loV = Math.max(25, vMed - 55);
            hiH = Math.min(138, hMed + 18);
            hiV = Math.min(235, vMed + 65);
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
        return deepWater;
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
        var bestArea = 17;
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

function detectFlightLineAndPlane(mapBgr320) {
    var S = mapBgr320.rows();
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

        CV.Core.inRange(hsv, new CV.Scalar(0, 75, 75), new CV.Scalar(12, 255, 255), red1);
        CV.Core.inRange(hsv, new CV.Scalar(166, 75, 75), new CV.Scalar(179, 255, 255), red2);
        CV.Core.bitwise_or(red1, red2, redMask);
        redMask.copyTo(redRaw);
        maskOutMapUiOverlays(redMask);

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

        var segs = [];
        for (var si = 0; si < nLines; si++) {
            var sx1 = lineInts[si * 4];
            var sy1 = lineInts[si * 4 + 1];
            var sx2 = lineInts[si * 4 + 2];
            var sy2 = lineInts[si * 4 + 3];
            var sLen = hypot2(sx2 - sx1, sy2 - sy1);
            if (sLen >= 8) {
                segs.push({ x1: sx1, y1: sy1, x2: sx2, y2: sy2, len: sLen });
            }
        }
        if (!segs.length) return null;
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
        meanY /= inX.length;

        var cxx = 0.0, cyy = 0.0, cxy = 0.0;
        for (var k2 = 0; k2 < inX.length; k2++) {
            var vx = inX[k2] - meanX;
            var vy = inY[k2] - meanY;
            cxx += vx * vx;
            cyy += vy * vy;
            cxy += vx * vy;
        }
        var theta = 0.5 * Math.atan2(2.0 * cxy, cxx - cyy);
        var ux = Math.cos(theta);
        var uy = Math.sin(theta);
        var fnx = -uy;
        var fny = ux;
        var fRho = fnx * meanX + fny * meanY;

        var clipped = clipInfiniteLine(meanX, meanY, ux, uy, S);
        var edgeA = clipped[0];
        var edgeB = clipped[1];

        var planePt = findYellowPlaneInCorridor(hsv, edgeA, edgeB, S);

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
            if (sp >= 10.0) {
                valid[i] = true;
                clearD[i] = clr;
                spanD[i] = sp;
                endD[i] = dEnd;
                anyValid = true;
            }
        }
    }

    if (!anyValid) return null;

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

    var minClr = 1e9;
    for (var k = 0; k < OPEN_SEA_RAY_COUNT; k++) {
        if (useValid[k] && useClear[k] < minClr) {
            minClr = useClear[k];
        }
    }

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

function calcGlideAirTime(dGlide) {
    if (dGlide <= 60.0) {
        return 32.0 + 0.25 * Math.max(0.0, dGlide - 10.0);
    }
    return 44.5 + 4.0 * (dGlide - 60.0);
}

function planMinTimeWaterJump(deepWaterMask, flInfo, vPlanePxS) {
    var S = deepWaterMask.rows();
    var nonWater = new CV.Mat();
    var distMap = new CV.Mat();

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
        var vPlane = Math.max(2.5, vPlanePxS || 4.5);

        var sBegin = sNow;
        var sEnd = L * 0.96;
        if (sBegin >= sEnd) {
            sBegin = Math.max(0.0, sEnd - 4.0);
        }

        var DRIFT_PX = 14.0;
        var best = null;
        for (var s = sBegin; s <= sEnd; s += 3.0) {
            var px = clamp(Math.round(pStart[0] + s * dux), 0, S - 1);
            var py = clamp(Math.round(pStart[1] + s * duy), 0, S - 1);
            var D = distFloats[py * S + px];

            var sEff = Math.min(L, s + DRIFT_PX);
            var ex = clamp(Math.round(pStart[0] + sEff * dux), 0, S - 1);
            var ey = clamp(Math.round(pStart[1] + sEff * duy), 0, S - 1);
            var dEff = distFloats[ey * S + ex];

            var tWait = Math.max(0.0, (s - sNow) / vPlane);
            var isVert = (D === 0 && dEff <= 2.0);

            if (best) {
                var lbAir = isVert ? 24.0 : calcGlideAirTime(Math.max(D, Math.max(0.0, dEff - 2.0)));
                if (tWait + lbAir >= best.tTotal) continue;
            }

            var effRay = findBestOpenSeaRay(waterBytes, S, ex, ey);
            var effClearDist = effRay ? effRay.dLastLand : dEff;
            var openSeaSpan = effRay ? effRay.openSeaSpan : 0.0;

            var mode, tAir;
            if (isVert) {
                mode = 'A_VERTICAL_DIVE';
                tAir = 24.0;
            } else {
                mode = 'C_FULL_GLIDE';
                var dGlide = Math.max(D, effClearDist);
                tAir = calcGlideAirTime(dGlide);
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
                    mode: mode
                };
            }
        }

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
// 10. 满速前飞冲刺线程（uinput/inject 真持续按住不抬手；a11y 虚拟屏高位折返手势）
// ============================================================================
function stopSprintThread() {
    RUNTIME.sprintActive = false;
    var th = RUNTIME.sprintThread;
    RUNTIME.sprintThread = null;
    if (th) {
        try {
            th.interrupt();
        } catch (e) {
            // ignore
        }
    }
    if (RUNTIME.sprintHoldSlot >= 0) {
        var slot = RUNTIME.sprintHoldSlot;
        RUNTIME.sprintHoldSlot = -1;
        Backend.holdEnd(slot);
    }
}

function startSprintThread() {
    stopSprintThread();
    RUNTIME.sprintActive = true;
    var jc = getJoystickCoords();
    var jx = jc.joyX;
    var jy = jc.joyY;
    var topY = Math.round(Math.max(SCREEN.H * 0.14, jc.sprintY - SCREEN.H * 0.12));
    var midY = Math.round(Math.min(jy - SCREEN.H * 0.34, topY + SCREEN.H * 0.22));

    if (Backend.supportsTrueHold()) {
        // uinput / inject 模式：DOWN 0 jx jy -> 平滑 MOVE 0 推至冲刺锁定位置并保持按住，停止时 UP 0 立即释放
        var holdY = Math.round(Math.max(SCREEN.H * 0.14, jc.sprintY - SCREEN.H * 0.04));
        RUNTIME.sprintThread = threads.start(function () {
            var slot = 0;
            var rx = clamp(Math.round(jx + randRange(-3, 3)), 10, SCREEN.W - 10);
            var ry = clamp(Math.round(jy + randRange(-3, 3)), 10, SCREEN.H - 10);
            try {
                if (Backend.holdStart(slot, rx, ry)) {
                    RUNTIME.sprintHoldSlot = slot;
                    var pushSteps = 10;
                    for (var s = 1; s <= pushSteps && RUNTIME.sprintActive && !RUNTIME.exiting; s++) {
                        sleep(18);
                        var curY = ry + ((holdY - ry) * s) / pushSteps;
                        Backend.holdMove(slot, rx, curY);
                    }
                    // 持续按住保活（每 500ms 叠加 +-1~2px 微抖，绝不抬手）
                    while (RUNTIME.sprintActive && !RUNTIME.exiting) {
                        for (var w = 0; w < 5 && RUNTIME.sprintActive && !RUNTIME.exiting; w++) {
                            sleep(100);
                        }
                        if (!RUNTIME.sprintActive || RUNTIME.exiting) break;
                        var jx2 = clamp(Math.round(rx + randRange(-2, 2)), 10, SCREEN.W - 10);
                        var jy2 = clamp(Math.round(holdY + randRange(-2, 2)), 10, SCREEN.H - 10);
                        Backend.holdMove(slot, jx2, jy2);
                    }
                }
            } catch (e) {
                if (RUNTIME.sprintActive && !RUNTIME.exiting) {
                    log('[WARN] true-hold sprint thread error: ' + e);
                }
            } finally {
                if (RUNTIME.sprintHoldSlot === slot) {
                    RUNTIME.sprintHoldSlot = -1;
                }
                Backend.holdEnd(slot);
            }
        });
        return;
    }

    // a11y 模式：虚拟副屏短周期高位垂直折返手势（全部限定在 vdDisplayId，绝不触碰 Display 0）
    RUNTIME.sprintThread = threads.start(function () {
        while (RUNTIME.sprintActive && !RUNTIME.exiting) {
            try {
                var rx = clamp(Math.round(jx + randRange(-4, 4)), 10, SCREEN.W - 10);
                var ry = clamp(Math.round(jy + randRange(-4, 4)), 10, SCREEN.H - 10);
                Backend.swipe([
                    [rx, ry],
                    [rx, topY], [rx, midY],
                    [rx, topY], [rx, midY],
                    [rx, topY], [rx, midY],
                    [rx, topY], [rx, midY],
                    [rx, topY], [rx, midY],
                    [rx, topY]
                ], CONFIG.SPRINT_CYCLE_MS);
            } catch (e) {
                if (!RUNTIME.sprintActive || RUNTIME.exiting) break;
                sleep(150);
            }
        }
    });
}

// ============================================================================
// 11. 结算总积分与段位提取
// ============================================================================
function extractMatchScore(results) {
    if (!results || !results.length) return null;

    for (var i = 0; i < results.length; i++) {
        var lbl = results[i].label;
        var m = lbl.match(/总积分\s*[:：]?\s*([+\-—一－])\s*(\d+)/);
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
        var bestVal = null;
        var bestDist = 1e9;
        for (var j = 0; j < results.length; j++) {
            if (results[j] === anchor || !results[j].bounds) continue;
            var m2 = results[j].label.match(/^([+\-—一－])\s*(\d{1,3})$/);
            if (!m2) continue;
            var rb = results[j].bounds;
            var rx = (rb.left + rb.right) * 0.5;
            var ry = (rb.top + rb.bottom) * 0.5;
            var dx = Math.abs(rx - ax);
            var dy = ry - ay;
            if (dx < SCREEN.W * 0.14 && dy >= -SCREEN.H * 0.04 && dy < SCREEN.H * 0.14) {
                var d = dx + Math.abs(dy);
                if (d < bestDist) {
                    bestDist = d;
                    bestVal = ((m2[1] === '+') ? 1 : -1) * parseInt(m2[2], 10);
                }
            }
        }
        if (bestVal !== null) return bestVal;
    }
    return null;
}

function extractRankLevel(results) {
    if (!results || !results.length) return null;
    var re = /(热血青铜|不屈白银|英勇黄金|坚韧铂金|不朽星钻|荣耀皇冠|超级王牌|无敌战神)\s*([IVXⅠⅡⅢⅣⅤ1-5]*)/;
    for (var i = 0; i < results.length; i++) {
        var m = results[i].label.match(re);
        if (m) {
            var tierShort = m[1].substring(2);
            return tierShort + (m[2] || '');
        }
    }
    return null;
}

// ============================================================================
// 12. 辅助按钮查找：离开按钮（缓存 + 双侧宽搜）与大厅锚点
// ============================================================================
function findLeaveButton(img, preferLeftOnly) {
    if (!img) return null;

    if (CALIB.leaveBtn && (!preferLeftOnly || CALIB.leaveBtn.nx < 0.42)) {
        var cRoi = normRegion(
            clamp(CALIB.leaveBtn.nx - 0.10, 0, 0.85),
            clamp(CALIB.leaveBtn.ny - 0.12, 0, 0.80),
            0.20,
            0.24
        );
        var cRes = detectText(img, { region: cRoi, tier: 'fast' });
        var cHit = findMatch(cRes, '离开');
        if (cHit) return cHit;
    }

    var lRes = detectText(img, { region: normRegion(0.0, 0.38, 0.38, 0.56), tier: 'fast' });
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

function isLobbyScreen(topLeftResults) {
    return !!findMatch(topLeftResults, '开始游戏') && !findMatch(topLeftResults, '匹配中');
}

// ============================================================================
// 13. 统一容错状态机各状态处理器（100% 复用 V2 全部 9 轮 + 缺陷 #10/#11 打磨成果）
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

        var botRes = detectText(img, { region: botRoi, tier: 'fast' });
        if (findMatch(botRes, '继续|返回大厅|退出观战|确定|暂不需要')) {
            log('[STATE] DETECT -> SETTLEMENT (' + (nowMs() - t0) + 'ms)');
            return STATE.SETTLEMENT;
        }

        var tlRes = detectText(img, { region: tlRoi, tier: 'fast' });
        if (findMatch(tlRes, '匹配中')) {
            log('[STATE] DETECT -> MATCHING (' + (nowMs() - t0) + 'ms)');
            return STATE.MATCHING;
        }
        if (isLobbyScreen(tlRes)) {
            log('[STATE] DETECT -> LOBBY (' + (nowMs() - t0) + 'ms)');
            tip('已识别大厅');
            if (!RUNTIME.startupGraceDone) {
                RUNTIME.startupGraceDone = true;
                sleep(CONFIG.INIT_STARTUP_GRACE_MS);
            }
            return STATE.LOBBY;
        }
        if (findMatch(tlRes, '剩余|舱内')) {
            log('[STATE] DETECT -> ON_PLANE (' + (nowMs() - t0) + 'ms)');
            return STATE.ON_PLANE;
        }
        if (findMatch(tlRes, '人数')) {
            log('[STATE] DETECT -> SPAWN_ISLAND (' + (nowMs() - t0) + 'ms)');
            return STATE.SPAWN_ISLAND;
        }

        var actRes = detectText(img, { region: actRoi, maxSideLen: 480 });
        if (findMatch(actRes, '下潜|上浮')) {
            log('[STATE] DETECT -> DIVING (' + (nowMs() - t0) + 'ms)');
            return STATE.DIVING;
        }

        var popRes = detectText(img, { region: normRegion(0.22, 0.28, 0.56, 0.52), maxSideLen: 640 });
        var popupBtn = findMatch(popRes, '暂不需要|返回大厅|退出观战|继续|确定');
        if (popupBtn) {
            tip('处理弹窗: ' + popupBtn.label);
            clickMatch(popupBtn, { maxOffset: 6, clickTime: 70 });
            sleep(400);
            return STATE.SETTLEMENT;
        }

        tip('等待识别界面...');
        sleep(900);
        return STATE.DETECT;
    } finally {
        safeRecycle(img);
    }
}

function handleLobby() {
    RUNTIME.activePlan = null;
    RUNTIME.scoreRecordedForMatch = false;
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
        var tlRes = detectText(img, { region: tlRoi, maxSideLen: 640 });
        var startBtn = findMatch(tlRes, '开始游戏');
        if (startBtn) {
            clickMatch(startBtn, { maxOffset: 8, clickTime: 70 });
            sleep(1200);
            return STATE.MATCHING;
        }
        if (findMatch(tlRes, '匹配中')) {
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
    var tlRoi = normRegion(0.0, 0.0, 0.34, 0.36);
    var missedFrames = 0;

    while (!RUNTIME.exiting) {
        var img = safeCapture();
        if (!img) {
            sleep(400);
            continue;
        }

        var nextState = null;
        try {
            var tlRes = detectText(img, { region: tlRoi, tier: 'fast' });
            if (findMatch(tlRes, '剩余|舱内')) {
                nextState = STATE.ON_PLANE;
            } else if (findMatch(tlRes, '人数')) {
                nextState = STATE.SPAWN_ISLAND;
            } else {
                var startBtn = findMatch(tlRes, '开始游戏');
                var matchingBtn = findMatch(tlRes, '匹配中');

                if (startBtn && !matchingBtn) {
                    tip('重触开始游戏');
                    clickMatch(startBtn, { maxOffset: 8, clickTime: 70 });
                    matchStartAt = nowMs();
                    missedFrames = 0;
                    sleep(1200);
                } else if (matchingBtn) {
                    missedFrames = 0;
                    if (nowMs() - matchStartAt > CONFIG.REMATCH_TIMEOUT_MS) {
                        tip('匹配超时重排');
                        clickMatch(matchingBtn, { maxOffset: 6, clickTime: 70 });
                        sleep(500);
                        var img2 = safeCapture();
                        if (img2) {
                            try {
                                var r2 = detectText(img2, { region: tlRoi, tier: 'fast' });
                                var s2 = findMatch(r2, '开始游戏');
                                if (s2) clickMatch(s2, { maxOffset: 8, clickTime: 70 });
                            } finally {
                                safeRecycle(img2);
                            }
                        }
                        matchStartAt = nowMs();
                        sleep(400);
                    }
                } else {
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
            var tlRes = detectText(img, { region: tlRoi, tier: 'fast' });
            if (findMatch(tlRes, '剩余|舱内')) {
                nextState = STATE.ON_PLANE;
            } else if (isLobbyScreen(tlRes)) {
                nextState = STATE.LOBBY;
            } else {
                var botRes = detectText(img, { region: botRoi, tier: 'fast' });
                if (findMatch(botRes, '继续|返回大厅|退出观战')) {
                    nextState = STATE.SETTLEMENT;
                }
            }
            maybeKeepOcrAlive(img);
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
    var airRes = detectText(img, { region: airRoi, tier: 'fast' });
    if (findMatch(airRes, '海拔|千米|开伞')) return true;
    var actRoi = normRegion(0.65, 0.50, 0.35, 0.45);
    var actRes = detectText(img, { region: actRoi, tier: 'fast' });
    if (findMatch(actRes, '开伞|下潜|上浮')) return true;
    return false;
}

function handleOnPlane() {
    markPhase('MAP_PLAN');
    tip('上飞机，开图规划航线');
    RUNTIME.activePlan = null;

    var planeCompassDeg = null;
    var hadLeaveBeforeMap = false;
    for (var cpTry = 0; cpTry < 2 && planeCompassDeg === null; cpTry++) {
        var preImg = safeCapture();
        if (preImg) {
            try {
                planeCompassDeg = readCompassHeading(preImg);
                if (cpTry === 0) {
                    hadLeaveBeforeMap = !!findLeaveButton(preImg, false);
                }
            } finally {
                safeRecycle(preImg);
            }
        }
        if (planeCompassDeg === null && cpTry === 0) sleep(120);
    }
    log('[PLANE] pre-map compass heading=' + (planeCompassDeg !== null ? planeCompassDeg + ' deg' : 'null') +
        ' hadLeave=' + hadLeaveBeforeMap);

    var mapMeta = openFullMapAndVerify();
    var deepWater = null;
    var fl1 = null;
    var plan = null;
    var mapOpened = !!(mapMeta && mapMeta.isFullMap);

    if (mapOpened) {
        try {
            var img1 = safeCapture();
            var map1 = null;
            if (img1) {
                try {
                    map1 = extractMapMat320(img1, mapMeta.roi);
                    deepWater = segmentDeepWater(map1, 6);
                    fl1 = detectFlightLineAndPlane(map1);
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
                    }
                }
                if (!hadLeaveBeforeMap) {
                    fl1.sNow = 0.0;
                    fl1.planePt = null;
                }
                try {
                    plan = planMinTimeWaterJump(deepWater, fl1, 4.5);
                    RUNTIME.activePlan = plan;
                    log('[MAP] plan: mode=' + plan.mode + ' planeHdg=' + fl1.headingDeg.toFixed(1) +
                        ' sNow=' + (plan.sNow || 0).toFixed(1) + ' sStar=' + plan.sStar.toFixed(1) +
                        ' dist=' + plan.distPx.toFixed(1) + 'px effDist=' + (plan.effDistPx || 0).toFixed(1) +
                        'px clearDist=' + (plan.clearDistPx || 0).toFixed(1) + 'px openSeaSpan=' + (plan.openSeaSpan || 0).toFixed(1) +
                        'px tWait=' + plan.tWait.toFixed(1) + 's' +
                        ' tTotal=' + plan.tTotal.toFixed(1) + 's targetHdg=' + plan.targetHeadingDeg.toFixed(1) +
                        ' (rel=' + plan.relTurnDeg.toFixed(1) + ')');
                } catch (e2) {
                    log('[WARN] planMinTimeWaterJump failed: ' + e2);
                }
            }
        } finally {
            releaseMats([deepWater]);
            deepWater = null;
            closeFullMapIfOpen(mapMeta ? mapMeta.closePt : null);
        }
    } else {
        log('[WARN] full map failed to open, fallback to immediate jump');
    }

    markPhase('PLANE_WAIT');
    tip(plan ? ('等待离开 -> ' + Math.round(plan.targetHeadingDeg) + '°') : '等待离开');
    var hardCap = nowMs() + 75000;
    var firstLeaveAt = 0;
    var vPlane = (plan && plan.vPlane > 0) ? plan.vPlane : 4.5;
    var waitDist = !hadLeaveBeforeMap ? (plan ? plan.sStar : 0) : (plan ? Math.max(0, plan.sStar - (plan.sNow || 0)) : 0);
    var waitAfterLeaveMs = (plan && waitDist > 6.0)
        ? Math.min(62000, Math.round((waitDist / vPlane) * 1000))
        : 0;
    var airborneStreak = 0;
    var pollIdx = 0;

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
                    hardCap = Math.max(hardCap, firstLeaveAt + waitAfterLeaveMs + 12000);
                    if (waitAfterLeaveMs > 0) {
                        log('[PLANE] LEAVE appeared at pStart, waiting ' + (waitAfterLeaveMs / 1000.0).toFixed(1) +
                            's for sStar=' + plan.sStar.toFixed(1));
                        tip('等机 ' + (waitAfterLeaveMs / 1000.0).toFixed(1) + 's 后跳伞');
                    }
                }

                if (nowMs() - firstLeaveAt >= waitAfterLeaveMs) {
                    clickMatch(leaveHit, { maxOffset: 8, clickTime: 70 });
                    sleep(240);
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
            } else {
                if ((pollIdx % 2) === 1) {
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
            }
        } finally {
            safeRecycle(jImg);
        }

        if (done) break;
        pollIdx++;
        sleep(250);
    }

    return STATE.FLYING;
}

function handleFlying() {
    markPhase('FLYING');
    tip('离机等待动画 1.5s');
    sleep(CONFIG.EXIT_PLANE_ANIM_WAIT_MS);

    var plan = RUNTIME.activePlan;

    if (plan) {
        tip('闭环转向 ' + Math.round(plan.targetHeadingDeg) + '°');
        var tol = (plan.mode === 'A_VERTICAL_DIVE') ? 14 : 8;
        turnToHeading(plan.targetHeadingDeg, {
            tol: tol,
            maxSteps: 3,
            fallbackPlaneHeading: plan.planeHeadingDeg
        });

        if (plan.mode === 'A_VERTICAL_DIVE') {
            tip('深海上空垂直俯冲速降');
            lookDown();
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
    var actRoi = normRegion(0.65, 0.50, 0.35, 0.45);
    var botRoi = normRegion(0.35, 0.85, 0.65, 0.15);

    while (!RUNTIME.exiting) {
        var img = safeCapture();
        if (!img) {
            sleep(500);
            continue;
        }

        var nextState = null;
        try {
            var actRes = detectText(img, { region: actRoi, tier: 'fast' });
            var diveHit = findMatch(actRes, '下潜');
            var floatHit = findMatch(actRes, '上浮');

            if (diveHit || floatHit) {
                if (diveHit && diveHit.bounds) {
                    CALIB.diveBtn = {
                        nx: ((diveHit.bounds.left + diveHit.bounds.right) * 0.5) / SCREEN.W,
                        ny: ((diveHit.bounds.top + diveHit.bounds.bottom) * 0.5) / SCREEN.H
                    };
                    saveCalib();
                }
                log('[FLY] water detected (dive=' + (!!diveHit) + ', float=' + (!!floatHit) + ') -> DIVING');
                nextState = STATE.DIVING;
            } else {
                var botRes = detectText(img, { region: botRoi, tier: 'fast' });
                if (findMatch(botRes, '继续|分享名次|退出观战|返回大厅')) {
                    log('[FLY] settlement detected -> SETTLEMENT');
                    nextState = STATE.SETTLEMENT;
                }
            }
            maybeKeepOcrAlive(img);
        } finally {
            safeRecycle(img);
        }

        if (nextState) {
            stopSprintThread();
            return nextState;
        }

        if (nowMs() - flyStartAt > 240000) {
            stopSprintThread();
            return STATE.DETECT;
        }

        sleep(CONFIG.FLY_POLL_MS);
    }

    stopSprintThread();
    return STATE.DETECT;
}

function unlockSprintJoystick(jc) {
    var yEnd = Math.min(SCREEN.H - 16, jc.joyY + Math.round(SCREEN.H * 0.09));
    Backend.swipe([[jc.joyX, jc.joyY], [jc.joyX, yEnd]], 180);
    sleep(200);
}

function performSubmergeOnce() {
    var jc = getJoystickCoords();
    var actRoi = normRegion(0.65, 0.50, 0.35, 0.45);
    var botRoi = normRegion(0.35, 0.85, 0.65, 0.15);
    var blRoi = normRegion(0.04, 0.35, 0.38, 0.58);

    for (var attempt = 0; attempt < 2; attempt++) {
        stopSprintThread();
        sleep(250);
        unlockSprintJoystick(jc);

        var img = safeCapture();
        var diveHit = null;
        var stillSprinting = false;
        if (img) {
            try {
                var blRes = detectText(img, { region: blRoi, tier: 'fast' });
                stillSprinting = !!findMatch(blRes, '冲刺');
                var actRes = detectText(img, { region: actRoi, tier: 'fast' });
                diveHit = findMatch(actRes, '下潜');
                if (diveHit && diveHit.bounds) {
                    CALIB.diveBtn = {
                        nx: ((diveHit.bounds.left + diveHit.bounds.right) * 0.5) / SCREEN.W,
                        ny: ((diveHit.bounds.top + diveHit.bounds.bottom) * 0.5) / SCREEN.H
                    };
                    saveCalib();
                }
            } finally {
                safeRecycle(img);
            }
        }

        if (stillSprinting) {
            log('[DIVE] 冲刺中 still active, unlocking joystick again');
            unlockSprintJoystick(jc);
        }

        if (diveHit && diveHit.bounds) {
            tip(attempt === 0 ? '下潜沉入水下' : '补按下潜确认入水');
            clickMatch(diveHit, { maxOffset: 6, clickTime: CONFIG.DIVE_HOLD_MS });
        } else if (CALIB.diveBtn) {
            tip('按缓存位置下潜');
            clickNormalized(CALIB.diveBtn.nx, CALIB.diveBtn.ny, { maxOffset: 6, clickTime: CONFIG.DIVE_HOLD_MS });
        } else {
            return;
        }
        sleep(260);

        var vImg = safeCapture();
        if (!vImg) return;
        try {
            var vBot = detectText(vImg, { region: botRoi, maxSideLen: 480 });
            if (findMatch(vBot, '继续|返回大厅|退出观战|确定')) {
                return;
            }
            var vBl = detectText(vImg, { region: blRoi, maxSideLen: 480 });
            var sprintStillOn = !!findMatch(vBl, '冲刺');
            if (sprintStillOn) {
                log('[DIVE] 冲刺中 still active after dive, unlocking joystick');
                unlockSprintJoystick(jc);
            }
            var vAct = detectText(vImg, { region: actRoi, maxSideLen: 480 });
            var hasFloat = !!findMatch(vAct, '上浮');
            if (!sprintStillOn && (hasFloat || !findMatch(vAct, '下潜') || attempt === 0)) {
                log('[DIVE] submerge verified (attempt=' + (attempt + 1) + ', hasFloat=' + hasFloat + ', sprint=false) -> all touches stopped');
                return;
            }
            log('[DIVE] attempt ' + (attempt + 1) + ' verify incomplete (hasFloat=' + hasFloat + ', sprint=' + sprintStillOn + '), retrying once');
        } finally {
            safeRecycle(vImg);
        }
    }
}

function handleDiving() {
    markPhase('DIVING');
    performSubmergeOnce();

    tip('水下静止等待成盒');
    var diveStartAt = nowMs();
    var recheckDone = false;
    var botRoi = normRegion(0.35, 0.85, 0.65, 0.15);
    var actRoi = normRegion(0.65, 0.50, 0.35, 0.45);

    while (!RUNTIME.exiting) {
        var img = safeCapture();
        if (!img) {
            sleep(800);
            continue;
        }

        var nextState = null;
        try {
            var botRes = detectText(img, { region: botRoi, tier: 'fast' });
            if (findMatch(botRes, '继续|分享名次|退出观战|返回大厅|确定')) {
                log('[DIVE] box reached in ' + ((nowMs() - diveStartAt) / 1000.0).toFixed(1) + 's -> SETTLEMENT');
                nextState = STATE.SETTLEMENT;
            } else if (!recheckDone && (nowMs() - diveStartAt) > 55000) {
                recheckDone = true;
                var actRes = detectText(img, { region: actRoi, tier: 'accurate', maxSideLen: 480 });
                var dHit = findMatch(actRes, '下潜');
                var fHit = findMatch(actRes, '上浮');
                if (dHit && !fHit) {
                    log('[DIVE] surfaced unexpectedly at 55s, re-submerging once');
                    clickMatch(dHit, { maxOffset: 6, clickTime: CONFIG.DIVE_HOLD_MS });
                }
            }
            maybeKeepOcrAlive(img);
        } finally {
            safeRecycle(img);
        }

        if (nextState) return nextState;

        if (nowMs() - diveStartAt > 110000) {
            log('[WARN] diving timeout 110s -> DETECT');
            return STATE.DETECT;
        }

        sleep(CONFIG.DIVE_IDLE_POLL_MS);
    }

    return STATE.DETECT;
}

function handleSettlement() {
    markPhase('SETTLEMENT');
    tip('自动结算回大厅');
    var settleStartAt = nowMs();
    var botRoi = normRegion(0.35, 0.85, 0.65, 0.15);
    var tlRoi = normRegion(0.0, 0.0, 0.34, 0.36);
    var scoreRoi = normRegion(0.0, 0.0, 1.0, 0.52);
    var popupRoi = normRegion(0.22, 0.28, 0.56, 0.52);
    var idleTicks = 0;

    while (!RUNTIME.exiting) {
        if (nowMs() - settleStartAt > 90000) {
            log('[WARN] settlement timeout -> DETECT');
            return STATE.DETECT;
        }

        var img = safeCapture();
        if (!img) {
            sleep(300);
            continue;
        }

        var nextState = null;
        try {
            var botRes = detectText(img, { region: botRoi, tier: 'fast' });
            var btn =
                findMatch(botRes, '继续') ||
                findMatch(botRes, '返回大厅') ||
                findMatch(botRes, '确定') ||
                findMatch(botRes, '退出观战') ||
                findMatch(botRes, '暂不需要');

            if (btn) {
                idleTicks = 0;
                if (!RUNTIME.scoreRecordedForMatch || !STATS.currentLevel) {
                    var infoRes = detectText(img, { region: scoreRoi, tier: 'accurate', maxSideLen: 640 });
                    if (!RUNTIME.scoreRecordedForMatch) {
                        var sc = extractMatchScore(infoRes);
                        if (sc !== null) {
                            STATS.totalLostScore += sc;
                            RUNTIME.scoreRecordedForMatch = true;
                            log('[SCORE] match=' + sc + ' total=' + STATS.totalLostScore);
                        }
                    }
                    var lvl = extractRankLevel(infoRes);
                    if (lvl) {
                        STATS.currentLevel = lvl;
                    }
                }

                tip('结算: ' + btn.label);
                clickMatch(btn, { maxOffset: 8, clickTime: 70 });
            } else {
                var tlRes = detectText(img, { region: tlRoi, tier: 'fast' });
                if (isLobbyScreen(tlRes)) {
                    flushMatchTelemetry();
                    tip('已回到大厅');
                    nextState = STATE.LOBBY;
                } else {
                    idleTicks++;
                    if (idleTicks >= 4) {
                        idleTicks = 0;
                        var popRes = detectText(img, { region: popupRoi, tier: 'accurate', maxSideLen: 640 });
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
                            var tlAcc = detectText(img, { region: tlRoi, tier: 'accurate', maxSideLen: 640 });
                            if (isLobbyScreen(tlAcc)) {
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
        sleep(CONFIG.SETTLE_POLL_MS);
    }

    return STATE.DETECT;
}

// ============================================================================
// 14. 主入口
// ============================================================================
function main() {
    try {
        initOpenCvOnly();
        Backend.init();
        initOcrEngines();
        initScreenProfile();
        initFloaty();

        var state = STATE.DETECT;
        while (!RUNTIME.exiting) {
            try {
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
                log('[ERROR] state=' + state + ' err=' + err + '\n' + (err && err.stack ? err.stack : ''));
                stopSprintThread();
                sleep(1000);
                state = STATE.DETECT;
            }
        }
    } finally {
        cleanupAll();
    }
}

// ============================================================================
// 15. 内嵌编译产物（v3_daemon.dex 与 ARM64 uinput_touch，由 v3-helper/build.sh 编译）
// ============================================================================
var EMBEDDED_ASSETS = {
    DAEMON_DEX_SIZE: 24224,
    DAEMON_DEX_SHA256: '4ea0f4bba14322511b8c4942881b658b0789e892c940f5a42140b078cfc23cc8',
    DAEMON_DEX_B64: [
        'ZGV4CjAzOQD85Bn1emTAwPrFY3JywUnfDcOQpBQPjgagXgAAcAAAAHhWNBIAAAAAAAAAANBdAACpAQAAcAAAAF0AAAAUBwAAXQAAAIgIAABFAAAA5AwAALcA',
        'AAAMDwAACgAAAMQUAACcSAAABBYAADI/AAA0PwAANz8AAEE/AABLPwAAXT8AAGI/AACHPwAAkD8AAJw/AACrPwAAtj8AANE/AADrPwAAAkAAAB1AAAAvQAAA',
        'RkAAAElAAABNQAAAV0AAAF9AAABuQAAAeEAAAHtAAAB/QAAAmEAAAJ5AAAClQAAA3kAAAOlAAADsQAAA8UAAAPVAAAD8QAAAG0EAAClBAAA7QQAAPkEAAEJB',
        'AABGQQAAS0EAAE9BAABVQQAAXkEAAGxBAABvQQAAckEAAHZBAAB6QQAAfkEAAIVBAACWQQAAmkEAAKBBAAClQQAAukEAAM9BAADkQQAA+UEAAA5CAAAjQgAA',
        'OEIAAE9CAABkQgAAd0IAAHtCAACWQgAAykIAAPVCAAASQwAAKUMAAF9DAAB8QwAAnUMAALhDAADOQwAA6kMAAABEAAAVRAAAL0QAAEdEAABiRAAAjEQAALpE',
        'AADWRAAA7kQAABNFAAAzRQAAWUUAAHhFAACURQAAs0UAANNFAADtRQAAB0YAACJGAAA+RgAAVkYAAG1GAACKRgAAokYAAMBGAADXRgAA6UYAAPtGAAAQRwAA',
        'I0cAADpHAABNRwAAcEcAAIVHAACnRwAAuUcAANxHAADwRwAABUgAACpIAABGSAAAXEgAAHFIAACFSAAAoEgAALRIAADISAAA30gAAABJAAAcSQAAM0kAAE9J',
        'AAB0SQAAiEkAAKlJAADKSQAA90kAAAZKAAARSgAAH0oAACVKAAAsSgAANkoAADpKAABASgAARkoAAExKAABTSgAAX0oAAGpKAABxSgAAeUoAAIlKAAC7SgAA',
        'wEoAAMZKAADMSgAAE0sAACFLAAAwSwAANEsAADlLAABPSwAAZUsAAIdLAACfSwAAr0sAALZLAAC5SwAAz0sAANlLAADhSwAA50sAAOtLAADxSwAA9ksAAPpL',
        'AAD+SwAAA0wAAAlMAAAPTAAAFEwAABhMAABPTAAAeEwAAKJMAADCTAAAxUwAAMpMAADOTAAA00wAANdMAADcTAAA4EwAAORMAAACTQAALU0AAFxNAABwTQAA',
        'hU0AAJpNAACnTQAAq00AAK9NAACzTQAAt00AALtNAADATQAAxE0AAMxNAADUTQAA5E0AAPFNAAAFTgAAGE4AAClOAABHTgAAlU4AAMFOAADdTgAADE8AADtP',
        'AAByTwAAnU8AAMdPAADiTwAA6k8AAPdPAAADUAAAClAAABdQAAAfUAAAK1AAADRQAAA9UAAARFAAAFNQAABjUAAAeVAAAIpQAACdUAAAqFAAALVQAAC6UAAA',
        'yVAAANFQAADjUAAA6FAAAPRQAAD9UAAAA1EAAA9RAAAdUQAAJFEAAC1RAAA1UQAAOlEAAD9RAABKUQAAVVEAAF9RAABpUQAAc1EAAINRAACPUQAAnVEAAKhR',
        'AAC4UQAAxVEAANBRAADcUQAA51EAAPhRAAAIUgAAE1IAACFSAAAtUgAAOVIAAEhSAABUUgAAZlIAAHBSAAB/UgAAjFIAAJZSAACgUgAAqFIAALdSAAC7UgAA',
        'yFIAAMxSAADaUgAA5VIAAPJSAAAIUwAAFVMAACJTAAAtUwAAN1MAAD9TAABFUwAAS1MAAF1TAABpUwAAcFMAAHhTAACBUwAAh1MAAI9TAACXUwAAnVMAAK5T',
        'AADBUwAA1VMAAORTAADqUwAA71MAAPRTAAABVAAAVlQAAFxUAABjVAAAcFQAAHtUAACDVAAAlVQAAJ9UAACqVAAAtVQAALpUAADEVAAA01QAAN9UAADpVAAA',
        '91QAAAVVAAASVQAAI1UAAC1VAABAVQAASlUAAFtVAABkVQAAcFUAAHZVAACBVQAAilUAAJRVAACiVQAAq1UAALpVAADDVQAAzlUAAOJVAAADVgAAC1YAABBW',
        'AAAXVgAAHFYAAC9WAAA8VgAASlYAAE9WAABaVgAAaFYAAHJWAACVVgAAslYAAMtWAADXVgAA5FYAAPxWAAARVwAAF1cAAB5XAAAqVwAAMVcAADhXAABMVwAA',
        'WFcAAGtXAAB1VwAAgVcAAIlXAACTVwAAoFcAAKpXAAC7VwAAx1cAANNXAADeVwAA5FcAAOpXAAD5VwAABVgAABFYAAAfWAAALFgAADpYAABuWAAAiFgAAJJY',
        'AACgWAAAq1gAALtYAADEWAAAz1gAANxYAADvWAAA/1gAAAdZAAAQWQAAH1kAACdZAAAuWQAAN1kAAElZAABZWQAAYlkAAGlZAABwWQAAelkAAIlZAACMWQAA',
        'j1kAAJ5ZAAChWQAAFwAAAB4AAAAlAAAALQAAADcAAAA4AAAAOQAAADoAAAA7AAAAPAAAAD0AAAA+AAAAPwAAAEAAAABCAAAAQwAAAEQAAABFAAAARgAAAEcA',
        'AABIAAAASQAAAEoAAABLAAAATAAAAE0AAABOAAAATwAAAFAAAABRAAAAUgAAAFMAAABUAAAAVQAAAFYAAABXAAAAWAAAAFkAAABaAAAAWwAAAFwAAABdAAAA',
        'XgAAAF8AAABgAAAAYQAAAGIAAABjAAAAZAAAAGUAAABmAAAAZwAAAGgAAABpAAAAagAAAGsAAABsAAAAbQAAAG4AAABvAAAAcAAAAHEAAAByAAAAcwAAAHQA',
        'AAB1AAAAdgAAAHcAAAB4AAAAeQAAAHoAAAB7AAAAfAAAAH0AAAB+AAAAfwAAAIAAAACBAAAAggAAAIMAAACEAAAAhQAAAKUAAAC4AAAAvgAAAL8AAADAAAAA',
        'wQAAAMIAAADDAAAAxAAAAMUAAADHAAAAGAAAAAAAAABoPQAAHgAAAAEAAAAAAAAAHwAAAAEAAABwPQAAIAAAAAEAAAB4PQAAJQAAAAIAAAAAAAAAJgAAAAIA',
        'AACAPQAAJwAAAAIAAABoPQAAKAAAAAIAAACIPQAAKQAAAAIAAAB4PQAAKQAAAAIAAACQPQAALQAAAAMAAAAAAAAALgAAABIAAAAAAAAAMgAAABQAAACYPQAA',
        'LgAAABYAAAAAAAAALgAAABoAAAAAAAAALgAAABwAAAAAAAAAMwAAACAAAACkPQAALgAAACEAAAAAAAAALgAAAC4AAAAAAAAALgAAADAAAAAAAAAAQQAAADUA',
        'AADEPQAALgAAADYAAAAAAAAANAAAADYAAAB4PQAAMAAAADgAAACAPQAAMQAAADoAAABoPQAALgAAAD4AAAAAAAAANgAAAD4AAADMPQAANAAAAD4AAADUPQAA',
        'LgAAAD8AAAAAAAAANAAAAEEAAADcPQAALgAAAEMAAAAAAAAALgAAAEQAAAAAAAAAMQAAAEQAAABoPQAANAAAAEQAAADkPQAANAAAAEQAAAB4PQAANgAAAEQA',
        'AADsPQAALwAAAEUAAAD0PQAAMQAAAEUAAABoPQAANAAAAEUAAAB4PQAAQQAAAEUAAADEPQAALgAAAEgAAAAAAAAANAAAAEkAAAD8PQAANgAAAEoAAAAEPgAA',
        'LgAAAEsAAAAAAAAAMQAAAEsAAABoPQAANQAAAEsAAAAMPgAALgAAAFEAAAAAAAAApQAAAFIAAAAAAAAAqAAAAFIAAAAYPgAAqQAAAFIAAAAoPgAAqgAAAFIA',
        'AABoPQAAqwAAAFIAAAA0PgAArAAAAFIAAABAPgAArQAAAFIAAABIPgAAsgAAAFIAAABQPgAArgAAAFIAAABYPgAAsgAAAFIAAABgPgAAsgAAAFIAAABoPgAA',
        'rgAAAFIAAABwPgAArgAAAFIAAAB4PgAArgAAAFIAAACAPgAArgAAAFIAAACIPgAAsgAAAFIAAACQPgAArgAAAFIAAACYPgAAsQAAAFIAAACgPgAArgAAAFIA',
        'AACsPgAArwAAAFIAAAC0PgAAsgAAAFIAAAC8PgAArgAAAFIAAADEPgAArwAAAFIAAADMPgAAsgAAAFIAAADUPgAArgAAAFIAAADcPgAArgAAAFIAAADkPgAA',
        'rgAAAFIAAADsPgAArgAAAFIAAABgPQAAsgAAAFIAAAD0PgAArgAAAFIAAAB4PQAArgAAAFIAAAD8PgAAswAAAFIAAADEPQAArgAAAFIAAACQPQAAsAAAAFIA',
        'AAAMPgAAsgAAAFIAAAAEPwAArgAAAFIAAAAMPwAAuAAAAFMAAAAAAAAAuQAAAFMAAAAUPwAAugAAAFMAAADkPQAAugAAAFMAAAB4PQAAuwAAAFMAAAAcPwAA',
        'vAAAAFMAAADEPQAAvQAAAFMAAAAkPwAANAAAAFQAAAAsPwAALgAAAFYAAAAAAAAANAAAAFsAAAB4PQAABwApAJcBAAAHAFsAmQEAAAsADAB8AQAACwAWAJgB',
        'AAAMABUAmgEAAA0AAgAsAAAADQACAIYAAAANAAIAhwAAAA0AAgCRAAAADQACAJIAAAANAAIAlQAAAA0AAgCnAAAADQBTAOEAAAANAFQA4wAAAA0AUQDmAAAA',
        'DQACAO4AAAANAEQA7wAAAA0AAgDwAAAADQABAP0AAAANAFMAGQEAAA0AAgAbAQAADQA+ABwBAAANABQAHgEAAA0AXAAhAQAADQADACIBAAANAFUAKQEAAA0A',
        'VQAqAQAADQA+ACwBAAANAEoANAEAAA0ASgA1AQAADQBKADYBAAANAEoANwEAAA0AUwA7AQAADQA+AEcBAAANABIATAEAAA0APgBNAQAADQAYAFkBAAANAE4A',
        'YQEAAA0AFQBmAQAADQBEAHQBAAANAFEAegEAAA0ARACAAQAADQBEAIMBAAANAEQAhgEAAA0APgCHAQAADQA/AIgBAAANACkAiQEAAA0AUwCKAQAADQAqAIsB',
        'AAANAEQAjgEAAA0AEACeAQAADQACAKABAAAeAAEAUQEAAB4AAQByAQAAHgABAIEBAAAeAAEAggEAAB4AAQCkAQAAHgABAKUBAAAfAAIAHQEAAB8AAgB/AQAA',
        'NQA2AJkAAAA4ADYAmQAAADoANgCZAAAAQABAACsAAABGADIA9AAAAEYALgAfAQAARgAyAEYBAABNAEwApAAAAFAAUACIAAAABAAvABQAAAAEADoAQgEAAAUA',
        'LwAUAAAABQAvAEMBAAAFAC8ARAEAAAUALwBFAQAABgAvABQAAAAGAEoA9gAAAAcAPgAUAAAABwAvAGMBAAAIAC8AFAAAAAgALwBjAQAACQAvABQAAAAJAC8A',
        'YwEAAAoALwAUAAAACgAvAGMBAAALADYAFAAAAAsALwBjAQAADAA7ABQAAAAMAC8AYwEAAA0ACwALAAAADQAZAAwAAAANAC4ADQAAAA0ANwAOAAAADQBMAA8A',
        'AAANADwAEAAAAA0ALwATAAAADQAvABQAAAANAAYA0wAAAA0AAgDlAAAADQAvAOcAAAANAAQA6gAAAA0ANADtAAAADQAiAPUAAAANAFcAFwEAAA0APwAYAQAA',
        'DQAvACABAAANAC8AIwEAAA0AMwAkAQAADQAzACUBAAANADIAJgEAAA0AMAAnAQAADQAxACgBAAANAEwAMgEAAA0AUgA4AQAADQA4AEgBAAANAAgASwEAAA0A',
        'BABOAQAADQAvAF4BAAANAFYAZAEAAA0APABlAQAADQAvAHABAAANAC8AcQEAAA0ALwB3AQAADQAvAHkBAAANAEAAowEAAA8ALwAUAAAAEAAPAAUBAAAQAC8A',
        'XAEAABEAKwAAAQAAEQAEAA4BAAARAAQAEAEAABIALwDoAAAAEgAEAAcBAAASAFsADwEAABIABAAWAQAAFAALANIAAAAUAC8A6AAAABQAEQAUAQAAFAAMAD8B',
        'AAAUADkAbAEAABUATAAUAAAAFQANAM8AAAAVAC8A6AAAABYALwDoAAAAFgASAAgBAAAWABMADQEAABcAPQAUAAAAGABMABQAAAAYAA4ACgEAABgAUwBUAQAA',
        'GAAvAHYBAAAaAC8AMwEAABoALwBQAQAAGwAKAI8BAAAcAAQABgEAAB4ALwAUAAAAHwAvABQAAAAgABAAQQEAACAALwBaAQAAJwBCABQAAAAoAEUAFAAAACkA',
        'SAAUAAAAKQAfAFgBAAAqAEkAFAAAACoALwDoAAAAKgAvAPoAAAAqADIAoQEAACoATAChAQAAKwBBABQAAAArAE8AVgEAACsABABXAQAALABEABQAAAAsAC8A',
        '+gAAACwATwChAQAALABQAKEBAAAsADIAogEAAC4ACQBVAQAALwBDABQAAAAxAEYAFAAAADIALwD6AAAAMgBMAFMBAAA1ABQAnAEAADYAFgD7AAAANgApAAQB',
        'AAA2ACoADAEAADYAHwATAQAAOAADAEkBAAA4ABcAnAEAADkATAAUAAAAOgAIAEoBAAA6ABgAnAEAADwABwA5AQAAPAAHADoBAAA8AAUAYgEAAD0AHwALAQAA',
        'PgAvABQAAAA+ABUAAwEAAD8AHADsAAAAPwASAAgBAAA/ABMADQEAAD8AVACfAQAAQQBSABQAAABBAB0AWwEAAEEAHAB2AQAAQgAvAGMBAABDAE0A1AAAAEMA',
        'HgARAQAARABRABQAAABEAAAA5AAAAEQAVQDyAAAARABWAPMAAABEACMA/AAAAEQAWgABAQAARAAEABoBAABEAFMALwEAAEQABAAxAQAARABcAHUBAABEAFYA',
        'eAEAAEQAHwB+AQAARAAfAIQBAABEACAAnAEAAEQAIQCcAQAARQAvABQAAABFADIAFAAAAEUATAAUAAAARQAkAN8AAABFACUA3wAAAEUAJgDfAAAARQAnAN8A',
        'AABFAB8AfQEAAEYAMgD3AAAARwBLABQAAABHADUAMAEAAEcATgBoAQAARwA1AHMBAABHAC8AdgEAAEgAKAACAQAASAAfAAsBAABIAEcAUgEAAEkAGwA/AQAA',
        'SgAaAC4BAABLAC0A/gAAAEsALABPAQAASwAEAF0BAABLACsAYAEAAE4ALwAUAAAATgABAEABAABRAE4AFAAAAFEAWQDpAAAAUQBTAP4AAABRAFgA/wAAAFEA',
        'TgBnAQAABAAAAAAAAAA+AAAAUD0AAKYAAADgXAAAnVoAAAAAAAAFAAAAAAAAAA8AAAAAAAAApgAAAOBcAACrWgAAAAAAAAYAAAAAAAAAPgAAAFg9AACmAAAA',
        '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',
        'dD0AECIsInVpbnB1dFJlYWR5IjoAAygpVgAjKTsgZmFsbGluZyBiYWNrIHRvIGluamVjdElucHV0RXZlbnQABywiZHBpIjoACiwiaGVpZ2h0IjoADSwidW5p',
        'cXVlSWQiOiIACSwid2lkdGgiOgAZLSQkTmVzdCRzZmdldHBlbmRpbmdJbWFnZQAYLSQkTmVzdCRzZmdldHBlbmRpbmdMb2NrABUtJCROZXN0JHNmZ2V0c3Rv',
        'cHBpbmcAGS0kJE5lc3Qkc2ZwdXRwZW5kaW5nSW1hZ2UAEC0kJE5lc3Qkc21sb2dFcnIAFS0kJE5lc3Qkc21zZXJ2ZUNsaWVudAABMQACOiAACDxjbGluaXQ+',
        'AAY8aW5pdD4ADUJBRF9DTURfTEVOOiAACEJBRF9TTE9UAAFDAAJDSQAXREFFTU9OX1JFQURZIGRpc3BsYXlJZD0ABERPV04ABURPV04gADdEaXNwbGF5TWFu',
        'YWdlckdsb2JhbC5jcmVhdGVWaXJ0dWFsRGlzcGxheSByZXR1cm5lZCBudWxsAAlFTVBUWV9DTUQAAUYAA0ZGSQACRkwABUZSQU1FAB1GYWlsZWQgdG8gaW5p',
        'dGlhbGl6ZSB1aW5wdXQgKAAMSERNSS1EaXNwbGF5ABBIRE1JLVRvdWNoc2NyZWVuAAFJAAJJRgACSUkAA0lJSQACSUwABElORk8AB0lOSEVSSVQADElOSkVD',
        'VF9BU1lOQwABSgABTAACTEMAAkxGAAJMSQAFTElJSUkAD0xKSklJTExJSUZGSUlJSQACTEwABExMSUkAA0xMTAATTFYzRGlzcGxheURhZW1vbiQxOwATTFYz',
        'RGlzcGxheURhZW1vbiQyOwATTFYzRGlzcGxheURhZW1vbiQzOwATTFYzRGlzcGxheURhZW1vbiQ0OwATTFYzRGlzcGxheURhZW1vbiQ1OwATTFYzRGlzcGxh',
        'eURhZW1vbiQ2OwATTFYzRGlzcGxheURhZW1vbiQ3OwAVTFYzRGlzcGxheURhZW1vbiQ4JDE7ABNMVjNEaXNwbGF5RGFlbW9uJDg7ABFMVjNEaXNwbGF5RGFl',
        'bW9uOwACTFoAGUxhbmRyb2lkL2NvbnRlbnQvQ29udGV4dDsAMkxhbmRyb2lkL2hhcmR3YXJlL2Rpc3BsYXkvVmlydHVhbERpc3BsYXkkQ2FsbGJhY2s7AClM',
        'YW5kcm9pZC9oYXJkd2FyZS9kaXNwbGF5L1ZpcnR1YWxEaXNwbGF5OwAbTGFuZHJvaWQvbWVkaWEvSW1hZ2UkUGxhbmU7ABVMYW5kcm9pZC9tZWRpYS9JbWFn',
        'ZTsANExhbmRyb2lkL21lZGlhL0ltYWdlUmVhZGVyJE9uSW1hZ2VBdmFpbGFibGVMaXN0ZW5lcjsAG0xhbmRyb2lkL21lZGlhL0ltYWdlUmVhZGVyOwAfTGFu',
        'ZHJvaWQvbmV0L0xvY2FsU2VydmVyU29ja2V0OwAZTGFuZHJvaWQvbmV0L0xvY2FsU29ja2V0OwAUTGFuZHJvaWQvb3MvSGFuZGxlcjsAGkxhbmRyb2lkL29z',
        'L0hhbmRsZXJUaHJlYWQ7ABRMYW5kcm9pZC9vcy9JQmluZGVyOwATTGFuZHJvaWQvb3MvTG9vcGVyOwAYTGFuZHJvaWQvb3MvU3lzdGVtQ2xvY2s7ABZMYW5k',
        'cm9pZC92aWV3L0Rpc3BsYXk7ABlMYW5kcm9pZC92aWV3L0lucHV0RXZlbnQ7AChMYW5kcm9pZC92aWV3L01vdGlvbkV2ZW50JFBvaW50ZXJDb29yZHM7ACxM',
        'YW5kcm9pZC92aWV3L01vdGlvbkV2ZW50JFBvaW50ZXJQcm9wZXJ0aWVzOwAaTGFuZHJvaWQvdmlldy9Nb3Rpb25FdmVudDsAFkxhbmRyb2lkL3ZpZXcvU3Vy',
        'ZmFjZTsAI0xkYWx2aWsvYW5ub3RhdGlvbi9FbmNsb3NpbmdNZXRob2Q7AB5MZGFsdmlrL2Fubm90YXRpb24vSW5uZXJDbGFzczsAJExkYWx2aWsvYW5ub3Rh',
        'dGlvbi9NZXRob2RQYXJhbWV0ZXJzOwAdTGRhbHZpay9hbm5vdGF0aW9uL1NpZ25hdHVyZTsAGkxkYWx2aWsvYW5ub3RhdGlvbi9UaHJvd3M7AB1MamF2YS9p',
        'by9CdWZmZXJlZElucHV0U3RyZWFtOwAeTGphdmEvaW8vQnVmZmVyZWRPdXRwdXRTdHJlYW07ABhMamF2YS9pby9CdWZmZXJlZFJlYWRlcjsAGExqYXZhL2lv',
        'L0J1ZmZlcmVkV3JpdGVyOwAZTGphdmEvaW8vRGF0YUlucHV0U3RyZWFtOwAaTGphdmEvaW8vRGF0YU91dHB1dFN0cmVhbTsAFkxqYXZhL2lvL0VPRkV4Y2Vw',
        'dGlvbjsAFUxqYXZhL2lvL0lucHV0U3RyZWFtOwAbTGphdmEvaW8vSW5wdXRTdHJlYW1SZWFkZXI7ABZMamF2YS9pby9PdXRwdXRTdHJlYW07ABxMamF2YS9p',
        'by9PdXRwdXRTdHJlYW1Xcml0ZXI7ABVMamF2YS9pby9QcmludFN0cmVhbTsAEExqYXZhL2lvL1JlYWRlcjsAEExqYXZhL2lvL1dyaXRlcjsAE0xqYXZhL2xh',
        'bmcvQm9vbGVhbjsAEUxqYXZhL2xhbmcvQ2xhc3M7ABVMamF2YS9sYW5nL0V4Y2VwdGlvbjsAEUxqYXZhL2xhbmcvRmxvYXQ7ACFMamF2YS9sYW5nL0lsbGVn',
        'YWxTdGF0ZUV4Y2VwdGlvbjsAE0xqYXZhL2xhbmcvSW50ZWdlcjsAIExqYXZhL2xhbmcvSW50ZXJydXB0ZWRFeGNlcHRpb247ABBMamF2YS9sYW5nL01hdGg7',
        'ACFMamF2YS9sYW5nL05vU3VjaE1ldGhvZEV4Y2VwdGlvbjsAEkxqYXZhL2xhbmcvT2JqZWN0OwATTGphdmEvbGFuZy9Qcm9jZXNzOwAjTGphdmEvbGFuZy9Q',
        'cm9jZXNzQnVpbGRlciRSZWRpcmVjdDsAGkxqYXZhL2xhbmcvUHJvY2Vzc0J1aWxkZXI7ABRMamF2YS9sYW5nL1J1bm5hYmxlOwATTGphdmEvbGFuZy9SdW50',
        'aW1lOwASTGphdmEvbGFuZy9TdHJpbmc7ABlMamF2YS9sYW5nL1N0cmluZ0J1aWxkZXI7ABJMamF2YS9sYW5nL1N5c3RlbTsAEkxqYXZhL2xhbmcvVGhyZWFk',
        'OwAVTGphdmEvbGFuZy9UaHJvd2FibGU7AB9MamF2YS9sYW5nL3JlZmxlY3QvQ29uc3RydWN0b3I7ABpMamF2YS9sYW5nL3JlZmxlY3QvTWV0aG9kOwAVTGph',
        'dmEvbmlvL0J5dGVCdWZmZXI7ABpMamF2YS9uaW8vY2hhcnNldC9DaGFyc2V0OwAjTGphdmEvbmlvL2NoYXJzZXQvU3RhbmRhcmRDaGFyc2V0czsAEkxqYXZh',
        'L3V0aWwvUmFuZG9tOwAfTGphdmEvdXRpbC9jb25jdXJyZW50L0V4ZWN1dG9yOwAfTGphdmEvdXRpbC9jb25jdXJyZW50L1RpbWVVbml0OwArTGphdmEvdXRp',
        'bC9jb25jdXJyZW50L2F0b21pYy9BdG9taWNCb29sZWFuOwANTUFYX0NNRF9CWVRFUwAJTUFYX1NMT1RTAAxNSUxMSVNFQ09ORFMABE1PVkUABU1PVkUgAAhO',
        'T19GUkFNRQACT0sABFBJTkcABFBPTkcABFFVSVQABVFVSVQKAApTVEFUVVNfRVJSAAlTVEFUVVNfT0sABVNXSVBFAAZTV0lQRSAADlNXSVBFX0ZSQU1FX01T',
        'ADBTZXJ2aWNlTWFuYWdlci5nZXRTZXJ2aWNlKCJpbnB1dCIpIHJldHVybmVkIG51bGwAA1RBUAAEVEFQIAAEVFlQRQBFVGltZWQgb3V0IHdhaXRpbmcgZm9y',
        'IFVJTlBVVF9SRUFEWTsgZGVzdHJveWluZyBjaGlsZCBhbmQgZmFsbGluZyBiYWNrAAxVSU5QVVRfUkVBRFkADVVOS05PV05fQ01EOiAAAlVQAANVUCAAFFVT',
        'QUdFOiBET1dOIHNsb3QgeCB5ABRVU0FHRTogTU9WRSBzbG90IHggeQAgVVNBR0U6IFNXSVBFIHgxIHkxIHgyIHkyIFtkdXJNc10AFlVTQUdFOiBUQVAgeCB5',
        'IFtkdXJNc10ADlVTQUdFOiBVUCBzbG90AAVVVEZfOAABVgAUVjNEaXNwbGF5RGFlbW9uLmphdmEACFZEX0ZMQUdTAAZWRkZGRkkABFZGRkkAAlZJAARWSUZG',
        'AANWSUoAAlZKAAJWTAADVkxJAARWTElJAARWTElMAANWTEwAAlZaADVWaXJ0dWFsRGlzcGxheSBzdG9wcGVkIGV4dGVybmFsbHk7IHRyaWdnZXJpbmcgY2xl',
        'YW51cAAnVmlydHVhbERpc3BsYXkuZ2V0RGlzcGxheSByZXR1cm5lZCBudWxsAChXQVJOIHNldElnbm9yZUFjdGl2aXR5U2l6ZVJlc3RyaWN0aW9uczogAB5X',
        'QVJOIHNldFJlcXVlc3RlZFJlZnJlc2hSYXRlOiAAAVoAA1pKTAACWkwAA1pMTAACWloAA1paWgACW0IAAltGABxbTGFuZHJvaWQvbWVkaWEvSW1hZ2UkUGxh',
        'bmU7AClbTGFuZHJvaWQvdmlldy9Nb3Rpb25FdmVudCRQb2ludGVyQ29vcmRzOwAtW0xhbmRyb2lkL3ZpZXcvTW90aW9uRXZlbnQkUG9pbnRlclByb3BlcnRp',
        'ZXM7ABJbTGphdmEvbGFuZy9DbGFzczsAE1tMamF2YS9sYW5nL09iamVjdDsAE1tMamF2YS9sYW5nL1N0cmluZzsAC1tWM0RhZW1vbl0gAAJbWgACXCIAAlxc',
        'AAJcbgACXHIAA1xzKwACXHQABlx1JTA0eAAGYWNjZXB0AA5hY2NlcHQgZXJyb3I6IAALYWNjZXNzRmxhZ3MAEmFjcXVpcmVMYXRlc3RJbWFnZQARYWN0aXZl',
        'SW5kZXhPZlNsb3QAD2FkZFNodXRkb3duSG9vawAcYWRkVW5pcXVlSWRBc3NvY2lhdGlvbkJ5UG9ydABMYWRkVW5pcXVlSWRBc3NvY2lhdGlvbkJ5UG9ydCBu',
        'b3QgYXZhaWxhYmxlOyBmYWxsaW5nIGJhY2sgdG8gaW5qZWN0SW5wdXRFdmVudAAqYWRkVW5pcXVlSWRBc3NvY2lhdGlvbkJ5UG9ydCB1bmF2YWlsYWJsZTog',
        'ABphbmRyb2lkLmFwcC5BY3Rpdml0eVRocmVhZAAtYW5kcm9pZC5oYXJkd2FyZS5kaXNwbGF5LkRpc3BsYXlNYW5hZ2VyR2xvYmFsAC1hbmRyb2lkLmhhcmR3',
        'YXJlLmRpc3BsYXkuVmlydHVhbERpc3BsYXlDb25maWcANWFuZHJvaWQuaGFyZHdhcmUuZGlzcGxheS5WaXJ0dWFsRGlzcGxheUNvbmZpZyRCdWlsZGVyAClh',
        'bmRyb2lkLmhhcmR3YXJlLmlucHV0LklJbnB1dE1hbmFnZXIkU3R1YgAoYW5kcm9pZC5tZWRpYS5wcm9qZWN0aW9uLk1lZGlhUHJvamVjdGlvbgAZYW5kcm9p',
        'ZC5vcy5TZXJ2aWNlTWFuYWdlcgAGYXBwZW5kAAthc0ludGVyZmFjZQAKYXNzb2NBZGRlZAAFYnVpbGQAC2NhY2hlZEZyYW1lAAZjaGFyQXQACmNsYW1wQ29v',
        'cmQAB2NsZWFuZWQAB2NsZWFudXAABWNsb3NlAA1jb21wYXJlQW5kU2V0AA5jb3VudEluakFjdGl2ZQAUY3JlYXRlVmlydHVhbERpc3BsYXkAD2Rlc3Ryb3lG',
        'b3JjaWJseQARZGlzcGF0Y2hJbmpNb3Rpb24ACWRpc3BsYXlJZAALZGlzcGxheU5hbWUAA2RwaQANZWFzeV9wdWJnbV92MwAGZXF1YWxzABBlcXVhbHNJZ25v',
        'cmVDYXNlAANlcnIACmVzY2FwZUpzb24AB2V4ZWN1dGUABGV4aXQACmV4dC1oZG1pLTAADGV4dC1oZG1pLXRzMAAFZmx1c2gAB2Zvck5hbWUABmZvcm1hdAAD',
        'ZnBzAANnZXQACWdldEFuZFNldAAJZ2V0QnVmZmVyAAhnZXRCeXRlcwAIZ2V0Q2F1c2UACGdldENsYXNzAA5nZXRDb25zdHJ1Y3RvcgAKZ2V0RGlzcGxheQAM',
        'Z2V0RGlzcGxheUlkAAlnZXRIZWlnaHQADmdldElucHV0U3RyZWFtAAtnZXRJbnN0YW5jZQAJZ2V0TG9vcGVyAApnZXRNZXNzYWdlAAlnZXRNZXRob2QAD2dl',
        'dE91dHB1dFN0cmVhbQAOZ2V0UGl4ZWxTdHJpZGUACWdldFBsYW5lcwAMZ2V0Um93U3RyaWRlAApnZXRSdW50aW1lAApnZXRTZXJ2aWNlAA1nZXRTaW1wbGVO',
        'YW1lAApnZXRTdXJmYWNlABBnZXRTeXN0ZW1Db250ZXh0AAhnZXRXaWR0aAANaGFuZGxlQ29tbWFuZAALaGFuZGxlRnJhbWUACGhhc0ZyYW1lAAhoYXNoQ29k',
        'ZQAGaGVpZ2h0AA1pSW5wdXRNYW5hZ2VyAAJpZAALaW1hZ2VSZWFkZXIAAmluAAxpbml0U2VydmljZXMACWluakFjdGl2ZQALaW5qRG93blRpbWUAFGlualJl',
        'bGVhc2VBbGxRdWlldGx5AAtpbmpTbG90RG93bgALaW5qU2xvdE1vdmUACWlualNsb3RVcAAIaW5qU3dpcGUABmlualRhcAAEaW5qWAAEaW5qWQAQaW5qZWN0',
        'SW5wdXRFdmVudAAKaW5qZWN0TG9jawAFaW5wdXQABmludm9rZQAHaXNFbXB0eQAEam9pbgAGbGVuZ3RoAAZsb2dFcnIABGxvb3AAD21BZGRBc3NvY0J5UG9y',
        'dAARbUluamVjdElucHV0RXZlbnQAEm1SZW1vdmVBc3NvY0J5UG9ydAANbVNldERpc3BsYXlJZAAEbWFpbgADbWF4AANtaW4AC21vdW50VWlucHV0AFNtb3Vu',
        'dFVpbnB1dD0xIGJ1dCB1aW5wdXRCaW5QYXRoL3RvdWNoUG9ydCBtaXNzaW5nOyBmYWxsaW5nIGJhY2sgdG8gaW5qZWN0SW5wdXRFdmVudAAEbmFtZQAFbmFt',
        'ZXMAC25ld0luc3RhbmNlAAluZXh0RmxvYXQABm9idGFpbgAQb25JbWFnZUF2YWlsYWJsZQAIb25QYXVzZWQACW9uUmVzdW1lZAAJb25TdG9wcGVkAANvdXQA',
        'CHBhY2tMb2NrAA1wYWNrUmdiYVRpZ2h0AApwYXJzZUZsb2F0AAhwYXJzZUludAAMcGFyc2VJbnRGbGV4AAxwZW5kaW5nSW1hZ2UAC3BlbmRpbmdMb2NrAA9w',
        'aWNrRnJlZUlualNsb3QACHBvc2l0aW9uABFwcmVwYXJlTWFpbkxvb3BlcgAIcHJlc3N1cmUAD3ByaW50U3RhY2tUcmFjZQAHcHJpbnRsbgAKcXVpdFNhZmVs',
        'eQAEcmVhZAAJcmVhZEZ1bGx5AAdyZWFkSW50AAhyZWFkTGluZQAMcmVhZGVyVGhyZWFkAAdyZWN5Y2xlAA1yZWRpcmVjdEVycm9yAAdyZWxlYXNlAAlyZW1h',
        'aW5pbmcAEnJlbW92ZUFzc29jUXVpZXRseQAfcmVtb3ZlVW5pcXVlSWRBc3NvY2lhdGlvbkJ5UG9ydAAGcmV3aW5kAANybmcABXJvdW5kAANydW4AEXNlbmRV',
        'aW5wdXRDb21tYW5kAAtzZXJ2ZUNsaWVudAAMc2VydmVyU29ja2V0AANzZXQACXNldERhZW1vbgAMc2V0RGlzcGxheUlkAAhzZXRGbGFncwAhc2V0SWdub3Jl',
        'QWN0aXZpdHlTaXplUmVzdHJpY3Rpb25zABtzZXRPbkltYWdlQXZhaWxhYmxlTGlzdGVuZXIAF3NldFJlcXVlc3RlZFJlZnJlc2hSYXRlAApzZXRTdXJmYWNl',
        'AAtzZXRVbmlxdWVJZAAWc2V0dXBVaW5wdXRJZlJlcXVlc3RlZAATc2V0dXBWaXJ0dWFsRGlzcGxheQAEc2l6ZQAFc2xlZXAACnNvY2tldE5hbWUABXNwbGl0',
        'AAVzdGFydAASc3RhcnRTdGRpbldhdGNoZG9nAApzdGFydHNXaXRoABFzdG9wVWlucHV0UXVpZXRseQAIc3RvcHBpbmcACnN5c3RlbU1haW4ABnRoaXMkMAAI',
        'dG9TdHJpbmcAC3RvVXBwZXJDYXNlAAh0b29sVHlwZQAPdG91Y2hEZXZpY2VOYW1lAAp0b3VjaE1ham9yAAp0b3VjaE1pbm9yAAl0b3VjaFBvcnQABHRyaW0A',
        'BHRydWUADXVpbnB1dEJpblBhdGgACnVpbnB1dExvY2sACnVpbnB1dFByb2MADHVpbnB1dFJlYWRlcgALdWlucHV0UmVhZHkADHVpbnB1dFdyaXRlcgAydWlu',
        'cHV0X3RvdWNoIEVPRjsgZmFsbGluZyBiYWNrIHRvIGluamVjdElucHV0RXZlbnQAGHVpbnB1dF90b3VjaCBJL08gZXJyb3IgKAAIdW5pcXVlSWQADHVwdGlt',
        'ZU1pbGxpcwAJdjMtY2xpZW50AA52My1pbWFnZXJlYWRlcgAHdjMtcXVpdAAJdjMtc2VydmVyAAt2My1zaHV0ZG93bgARdjMtc3RkaW4td2F0Y2hkb2cADnYz',
        'LXVpbnB1dC13YWl0AAZ2YWwkYnIAB3ZhbCRjbGkADXZhbCRyZWFkeUxpbmUABnZhbCRzcwAFdmFsdWUAB3ZhbHVlT2YAEHZpcnR1YWw6YW5kcm9pZDoADnZp',
        'cnR1YWxEaXNwbGF5AAd3YWl0Rm9yAAV3aWR0aAAFd3JpdGUACHdyaXRlSW50AA13cml0ZVRleHRSZXNwAAF4AAF5AA17ImRpc3BsYXlJZCI6AAF9AJ8Bfn5E',
        'OHsiYmFja2VuZCI6ImRleCIsImNvbXBpbGF0aW9uLW1vZGUiOiJyZWxlYXNlIiwiaGFzLWNoZWNrc3VtcyI6ZmFsc2UsIm1pbi1hcGkiOjI5LCJzaGEtMSI6',
        'ImE3YWQxOGE3MDQ2MGI3OTlkMDQ4MmU0OTdjMTA5YTc1YmY3ZjkxZGUiLCJ2ZXJzaW9uIjoiOC4xMC45LWRldiJ9AAIiAZsDGjQCIwLRAQQAvQIeAiUBmwMc',
        'ARcFAiIBmwMaMwIiAZsDGiICIgGbAxo1AiIBmwMaLAIkAtEBHAJEEIAAJBAQvgIcAh4eAiIBmwMaEwImAZsDHAEYNwAAAQEAgIAEhCwBAZwsAAABAwKAgATM',
        'LgMB5C4BAfguAQGMLwAAAQEGgIAEzC8HAeQvAAIBAQCQIAGQIAiAgAT8LwkBnDAAAAEBCoCABOQwCwH8MAAAAQEMgIAEtDENAcwxAAABAQ6AgAS8Mg8B1DIA',
        'AgEBApAgAZAgEICABOwyEQGMMwABAQEEkCASgIAEqDMTAcQzLwAkAAUaARoBGgEaARoBGgEaAUoBCgEaAUoBCgEKAQoBSgEKAQoBCgEaAQoBGgEaARoBCgEK',
        'AQoBCgEKARoBCgEaAQoBGgFKAQoBGgEKAQoBCgEaAQoBCgFKAQoBCgEKAQoUyCCgNQHIIIBGAcgghEgByCCcSAHIILRIAcggzEgBiIAE5EgBgYAEkEoBCrhE',
        'AQqIRAEJqEoBCvREAQq4TAEKmEYBCrg1AQqsTwEK4FEBCrxUAQqsVQEK1FYBCtBXAQrMWAEKoFoBCoRbAQnIWwEKrGABCqhFAQrMRQEK5GIBCoxCAQq8YwEK',
        'pGYBCohrAQrscQEKpHIBCtRzLwQARAAAAQQKBAEEAAQORMl9Bx8eHgT/FyMkQAEw8EEfJNACHh4eBgAeHh4eHh4eHx4eHh4eHhfxHhckF/kXAB4eHh8eF/ge',
        'JEAGAAAAAgAAAENaAABKWgAAAQAAAFRaAAACAAAAXVoAAEpaAAACAAAAZFoAAEpaAAACAAAAa1oAAEpaAAACAAAAcloAAEpaAAACAAAAeVoAAFRaAAACAAAA',
        'jVoAAEpaAAABAAAAlFoAAHxcAAAAAAAAAAAAAAAAAACQXAAAAAAAAAEAAAAAAAAACAAAAIhcAACcXAAAAAAAAAAAAAAAAAAAqFwAAAAAAAAAAAAAAAAAALRc',
        'AAAAAAAAAAAAAAAAAADMXAAAAAAAAAEAAAAAAAAAEAAAAMBcAAC0XAAAAAAAAAEAAAAAAAAAEgAAAIhcAAAAAAAAAAAAAAsAAAAAAAAAIAAAANhcAAAiAAAA',
        '2FwAACMAAADYXAAAJAAAANhcAAAmAAAA2FwAACcAAADYXAAAKAAAANhcAAApAAAA2FwAACoAAADYXAAANAAAANhcAAA3AAAA2FwAABEAAAAAAAAAAQAAAAAA',
        'AAABAAAAqQEAAHAAAAACAAAAXQAAABQHAAADAAAAXQAAAIgIAAAEAAAARQAAAOQMAAAFAAAAtwAAAAwPAAAGAAAACgAAAMQUAAABIAAAOAAAAAQWAAADIAAA',
        'LwAAAAw6AAABEAAANgAAAFA9AAACIAAAqQEAADI/AAAEIAAACgAAAENaAAAAIAAACgAAAJ1aAAAFIAAAAQAAAC5cAAADEAAACQAAAHxcAAAGIAAACAAAAOBc',
        'AAAAEAAAAQAAANBdAAA='
    ],
    UINPUT_BIN_SIZE: 11192,
    UINPUT_BIN_SHA256: 'a6510d79e69d880dec9bdd54ffa60c05ea90bc3307b39cfb6e64e5ccf2fd5cae',
    UINPUT_BIN_B64: [
        'f0VMRgIBAQAAAAAAAAAAAAMAtwABAAAAgE8AAAAAAABAAAAAAAAAAPglAAAAAAAAAAAAAEAAOAAMAEAAFwAWAAYAAAAEAAAAQAAAAAAAAABAAAAAAAAAAEAA',
        'AAAAAAAAoAIAAAAAAACgAgAAAAAAAAgAAAAAAAAAAwAAAAQAAADgAgAAAAAAAOACAAAAAAAA4AIAAAAAAAAVAAAAAAAAABUAAAAAAAAAAQAAAAAAAAABAAAA',
        'BAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAIAPAAAAAAAAgA8AAAAAAAAAQAAAAAAAAAEAAAAFAAAAgA8AAAAAAACATwAAAAAAAIBPAAAAAAAA0BIAAAAA',
        'AADQEgAAAAAAAABAAAAAAAAAAQAAAAYAAACAIgAAAAAAAICiAAAAAAAAgKIAAAAAAAB4AgAAAAAAAIANAAAAAAAAAEAAAAAAAAABAAAABgAAAPgkAAAAAAAA',
        '+OQAAAAAAAD45AAAAAAAACwAAAAAAAAASgAAAAAAAAAAQAAAAAAAAAcAAAAEAAAAgCIAAAAAAACAogAAAAAAAICiAAAAAAAAAAAAAAAAAAAAAAAAAAAAAEAA',
        'AAAAAAAAAgAAAAYAAACAIgAAAAAAAICiAAAAAAAAgKIAAAAAAABwAQAAAAAAAHABAAAAAAAACAAAAAAAAABS5XRkBAAAAIAiAAAAAAAAgKIAAAAAAACAogAA',
        'AAAAAHgCAAAAAAAAgA0AAAAAAAABAAAAAAAAAFDldGQEAAAAOAwAAAAAAAA4DAAAAAAAADgMAAAAAAAAhAAAAAAAAACEAAAAAAAAAAQAAAAAAAAAUeV0ZAYA',
        'AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAEAAAABAAAAPgCAAAAAAAA+AIAAAAAAAD4AgAAAAAAAJgAAAAAAAAA',
        'mAAAAAAAAAAEAAAAAAAAAC9zeXN0ZW0vYmluL2xpbmtlcjY0AAAAAAgAAACEAAAAAQAAAEFuZHJvaWQAHQAAAHIyOS1iZXRhMQAAAAAAAAAAAAAAAAAAAAAA',
        'AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAxMzExMzQ1NgAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA',
        'AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAQAAABIAAAAAAAAAAAAAAAAAAAAAAAAADQAAABIAAAAAAAAAAAAAAAAAAAAAAAAAGgAAABIA',
        'AAAAAAAAAAAAAAAAAAAAAAAALAAAABIAAAAAAAAAAAAAAAAAAAAAAAAAMQAAABIAAAAAAAAAAAAAAAAAAAAAAAAAPwAAABIAAAAAAAAAAAAAAAAAAAAAAAAA',
        'RgAAABIAAAAAAAAAAAAAAAAAAAAAAAAAUgAAABIAAAAAAAAAAAAAAAAAAAAAAAAAXAAAABIAAAAAAAAAAAAAAAAAAAAAAAAAYwAAABIAAAAAAAAAAAAAAAAA',
        'AAAAAAAAaAAAABIAAAAAAAAAAAAAAAAAAAAAAAAAbgAAABIAAAAAAAAAAAAAAAAAAAAAAAAAdwAAABEAAAAAAAAAAAAAAAAAAAAAAAAAfgAAABIAAAAAAAAA',
        'AAAAAAAAAAAAAAAAhgAAABIAAAAAAAAAAAAAAAAAAAAAAAAAiwAAABIAAAAAAAAAAAAAAAAAAAAAAAAAkgAAABEAAAAAAAAAAAAAAAAAAAAAAAAAmAAAABIA',
        'AAAAAAAAAAAAAAAAAAAAAAAAngAAABIAAAAAAAAAAAAAAAAAAAAAAAAApQAAABIAAAAAAAAAAAAAAAAAAAAAAAAArAAAABIAAAAAAAAAAAAAAAAAAAAAAAAA',
        'swAAABIAAAAAAAAAAAAAAAAAAAAAAAAAuQAAABEAAAAAAAAAAAAAAAAAAAAAAAAAwAAAABIAAAAAAAAAAAAAAAAAAAAAAAAAyAAAABIAAAAAAAAAAAAAAAAA',
        'AAAAAAAAzgAAABIAAAAAAAAAAAAAAAAAAAAAAAAA1gAAABIAAAAAAAAAAAAAAAAAAAAAAAAAAAACAAIAAgACAAIAAgACAAIAAgACAAIAAgACAAIAAgACAAIA',
        'AgACAAIAAgACAAIAAgACAAIAAgABAAEA4AAAABAAAAAAAAAAYw0FAAAAAgDoAAAAAAAAAAEAAAAcAAAAAQAAABoAAAAAAAAAAAAAAAAAAAAAX19saWJjX2lu',
        'aXQAX19jeGFfYXRleGl0AF9fcmVnaXN0ZXJfYXRmb3JrAGF0b2kAY2xvY2tfZ2V0dGltZQBnZXRwaWQAc2lnZW1wdHlzZXQAc2lnYWN0aW9uAHNpZ25hbABv',
        'cGVuAGlvY3RsAHNucHJpbnRmAHN0ZG91dABzZXR2YnVmAHB1dHMAZmZsdXNoAHN0ZGluAGZnZXRzAHN0cmxlbgBzc2NhbmYAcGVycm9yAGNsb3NlAHN0ZGVy',
        'cgBmcHJpbnRmAHdyaXRlAF9fZXJybm8AbmFub3NsZWVwAGxpYmMuc28ATElCQwBsaWJtLnNvAGxpYmRsLnNvAAAAAAAAAPCjAAAAAAAAAwQAAAAAAAAAAAAA',
        'AAAAAPijAAAAAAAAAwQAAAAAAAAAAAAAAAAAAACkAAAAAAAAAwQAAAAAAACAUAAAAAAAAADlAAAAAAAAAwQAAAAAAAAsUAAAAAAAAAikAAAAAAAAAQQAAA0A',
        'AAAAAAAAAAAAABCkAAAAAAAAAQQAABEAAAAAAAAAAAAAABikAAAAAAAAAQQAABcAAAAAAAAAAAAAADikAAAAAAAAAgQAAAEAAAAAAAAAAAAAAECkAAAAAAAA',
        'AgQAAAIAAAAAAAAAAAAAAEikAAAAAAAAAgQAAAMAAAAAAAAAAAAAAFCkAAAAAAAAAgQAAAQAAAAAAAAAAAAAAFikAAAAAAAAAgQAAAUAAAAAAAAAAAAAAGCk',
        'AAAAAAAAAgQAAAYAAAAAAAAAAAAAAGikAAAAAAAAAgQAAAcAAAAAAAAAAAAAAHCkAAAAAAAAAgQAAAgAAAAAAAAAAAAAAHikAAAAAAAAAgQAAAkAAAAAAAAA',
        'AAAAAICkAAAAAAAAAgQAAAoAAAAAAAAAAAAAAIikAAAAAAAAAgQAAAsAAAAAAAAAAAAAAJCkAAAAAAAAAgQAAAwAAAAAAAAAAAAAAJikAAAAAAAAAgQAAA4A',
        'AAAAAAAAAAAAAKCkAAAAAAAAAgQAAA8AAAAAAAAAAAAAAKikAAAAAAAAAgQAABAAAAAAAAAAAAAAALCkAAAAAAAAAgQAABIAAAAAAAAAAAAAALikAAAAAAAA',
        'AgQAABMAAAAAAAAAAAAAAMCkAAAAAAAAAgQAABQAAAAAAAAAAAAAAMikAAAAAAAAAgQAABUAAAAAAAAAAAAAANCkAAAAAAAAAgQAABYAAAAAAAAAAAAAANik',
        'AAAAAAAAAgQAABgAAAAAAAAAAAAAAOCkAAAAAAAAAgQAABkAAAAAAAAAAAAAAOikAAAAAAAAAgQAABoAAAAAAAAAAAAAAPCkAAAAAAAAAgQAABsAAAAAAAAA',
        'AAAAAAYAKiIBAAEAVUlfU0VUX1BIWVMAUE9ORwBVSV9ERVZfU0VUVVAARVJSIGJhZCBTV0lQRSBhcmdzAFVJX0RFVl9DUkVBVEUARVJSIGJhZCBNT1ZFIGFy',
        'Z3MASW52YWxpZCBhcmd1bWVudHM6IHBoeXM9JXMgd2lkdGg9JWQgaGVpZ2h0PSVkCgBIRE1JLVRvdWNoc2NyZWVuACUzMXMAT0sAJWxmICVsZiAlbGYAJXMA',
        'JWxmICVsZiAlbGYgJWxmICVsZgBFUlIgYmFkIFVQIGFyZ3MARVJSIGJhZCBET1dOIGFyZ3MARVJSIHVua25vd24gY21kACVkICVsZiAlbGYAdWlucHV0IGNh',
        'cGFiaWxpdHkgaW9jdGwAJWQAL2Rldi91aW5wdXQAVUlfQUJTX1NFVFVQAFVJTlBVVF9SRUFEWQBvcGVuIC9kZXYvdWlucHV0AEVSUiBiYWQgVEFQIGFyZ3MA',
        'VXNhZ2U6ICVzIDxwaHlzUG9ydD4gPHdpZHRoPiA8aGVpZ2h0PiBbZGV2aWNlTmFtZV0KAAAAAAAAAAAAQA0DAAAAAAABGwM7hAAAAA8AAABcQwAAnAAAALRD',
        'AAC8AAAAyEMAANAAAADkQwAA5AAAAPRDAAD4AAAASEQAACgBAACsTAAAcAEAAEhOAACsAQAAkE8AAOABAAAkUAAADAIAAJxQAAA4AgAAcFIAAJgCAACAUgAA',
        'rAIAANxSAADUAgAAeFMAAAgDAAAAAAAAEAAAAAAAAAABelIAAXweARsMHwAcAAAAGAAAALhCAABYAAAAAEQtRA5ASAwdEJ4CnQQAABAAAAA4AAAA8EIAABQA',
        'AAAAAAAAEAAAAEwAAADwQgAAHAAAAAAAAAAQAAAAYAAAAPhCAAAQAAAAAAAAACwAAAB0AAAA9EIAAFQAAAAARC1EDiBIDB0gkwKUBJ4GnQh0DB8gSA4ARC3T',
        '1N7dAEQAAACkAAAAGEMAAGQIAAAARA5gWAwdYJMClASVBpYIlwqYDJkOmhCbEpwUnhadGAoD8AYMH2BYDgDT1NXW19jZ2tvc3t1ECzgAAADsAAAANEsAAJwB',
        'AAAAUA5QVAwdUJMClASVBpYIlwqYDJkQnhKdFANgAQwfUFQOANPU1dbX2Nne3TAAAAAoAQAAlEwAAEgBAAAAZA4wTAwdMJMClASVBpYIngqdDAMAAQwfMEwO',
        'ANPU1dbe3QAoAAAAXAEAAKhNAACUAAAAAGQOIEgMHSCTBJ4GnQgCWAwfIEgOANPe3QAAACgAAACIAQAAEE4AAHgAAAAAcA4gSAwdIJMClASeBp0IdAwfIEgO',
        'ANPU3t0AXAAAALQBAABcTgAA1AEAAABEDqABaAwdYJMClASVBpYIlwqYDJkOmhCbEpwUnhadGAVIGgVJHAVKHgVLIAVMJAN8AQwfoAFoDgDT1NXW19jZ2tvc',
        '3t0GSAZJBkoGSwZMEAAAABQCAADQTwAAEAAAAAAAAAAkAAAAKAIAAMxPAABcAAAAAEQOMEgMHRCeAp0ECnAMHzBIDgDe3UQLMAAAAFACAAAAUAAAnAAAAABE',
        'DmBQDB0wkwKUBJUGlgieCp0MAnQMH2BQDgDT1NXW3t0AADgAAACEAgAAaFAAAPwAAAAATA5gWAwdUJMClASVBpYIlwqYDJkQnhKdFAK8DB9gWA4A09TV1tfY',
        '2d7dAAAAAACfJAPVHQCA0h4AgNLgAwCRAQAAFD8jA9X/AwHR/XsDqf3DAJEoAADQKQAA0ADkAG8I+UH5Kf1B+SgBCMsfBQDx4IMAreADgD2LAABUHyAD1Uip',
        'BBDoCwD5IgAA0OMDAJHhAx+qQgBC+ToEAJRfJAPVYAAAtPADAKoAAh/WwANf1l8kA9XhAwCqHyAD1QD//xAfIAPVoqgEEDIEABRfJAPVHyAD1SOoBBAyBAAU',
        'PyMD1f17vqn0TwGp/QMAkTMAALAoAACwc/pB+Qj9QfkIARPrAAEAVAj9Q5NpDgiLFAUA0SmBX/ggAT/W6AMUqnT//7X0T0Gp/XvCqL8jA9XAA1/W/Xu6qfxv',
        'Aan6ZwKp+F8DqfZXBKn0TwWp/QMAkf/DCdEfDABx9gMBqi05AFTzAwAq1YJAqRMEAJT0AwAqwA5A+VcAALD0EgW5DgQAlOQDACpZAACwfxIAcdP///BzYiyR',
        'IBcFuaAAAFTIEkD5CQFAOT8BAHFzAoianwYAcWs1AFSfBABxKzUAVKgCQDnoNAA0oYMA0SAAgFL+AwCUqINeuKkDXrg0AQhK/gMAlAg8EFMA5ABviUIASgrP',
        'ilKKRqJyHwEUa0gAALBJAYka6kMBkQkZBbkfIAPViGoAEEBBAJHggwKt6C8A+fIDAJThQwGRQACAUuIDH6r/UwC58QMAlOFDAZHgAYBS4gMfqu0DAJThQwGR',
        'IACAUuIDH6rpAwCUoAGAUiEAgFLqAwCU+BJFuTcXRbnA///wALAukSEAgVLoAwCUYDH4N/msilIiAIBS9AMAKpkAqHI2DwBR4QMWKuQDAJQALPg3IQsAUeAD',
        'FCpCKYBS3wMAlGAr+DfgAxQq4QMWKmIAgFLaAwCUwCr4N+GsilLgAxQq4gWAUoEAqHLUAwCUACr4N+GsilLgAxQqIgeAUoEAqHLOAwCUQCn4N+GsilLgAxQq',
        'ogaAUoEAqHLIAwCUgCj4N+GsilLgAxQqwgaAUoEAqHLCAwCUwCf4N+GsilLgAxQqAgaAUoEAqHK8AwCUACf4N+GsilLgAxQqQgeAUoEAqHK2AwCUQCb4NyEf',
        'ABHgAxQqIgCAUrEDAJSgJfg3ga2KUuADFCriAxWqAQGocqsDAJTAKfg34AMUKuEFgFIiAYBS+AIAlKAk+DfgAxQqIQeAUuL/n1LzAgCUACT4NwIHAFHgAxQq',
        'oQaAUu4CAJRgI/g34gYAUeADFCrBBoBS6QIAlMAi+DfgAxQqAQaAUuIfgFLkAgCUICL4N+ADFCpBB4BS4h+AUt8CAJSAIfg3AOQAb+hDAZHC///wQvQskQEK',
        'gFLjAxOq/6sAuQCBhDwAgYM8yP//8AFJRf3oQwGR4IOHPAAhAJHgg4Y84IOFPOErAP1+AwCUYaCKUuJDAZHgAxQqgQuocnUDAJRgKfg34AMUKiGgilJxAwCU',
        'QCn4NzwAALBbAACw4QMfqpwHQvkiAIBS4wMfqnQfBbk5AIBSgANA+W4DAJTA///wABQvkW8DAJSAA0D5cQMAlDgAALAWwITSleiJUhgLQvn6QwGR0///8HOm',
        'LJFXAACwNgDA8vXKqXLoMkW5iB8ANQIDQPngQwGRAUCAUmUDAJTgHgC04EMBkWYDAJRgAQC0SAMAiwnxXzgqI8maP4EAcUkBFookmUD6AAEAVAAEANEf8R84',
        '4P7/tVQAgFKfDgBxQf3/VOYAABTgQwGR4sMAkeEDE6pXAwCUHwQAceH+/1ToM0C56dNAOQgBFUoIAQkqiAUANOgzQLmq6YlS6dNAOcqqqHIIAQpKCAEJKkgH',
        'ADToY0B56ctAOaoKilIIAQpKCAEJKmgJADToM0C5iSqIUgkKoHIfAQlrIAsAVOgzQLlq6opS6WtAeSoJqnIfAQprqAiAUiABSHrADQBU6DNAuQoqiVLp00A5',
        'yumocggBCkoIAQkqCBEANOgzQLkqqopS6dNAOSqJqnIIAQpKCAEJKogQADTA///wANgtkVgAABRAEwCR4mMAkeOjAJHkgwCRwf//8CEYLpH/GwC5/38CqRwD',
        'AJQfDABxQQYAVOAbQLnB///wIZAtkR8kAHHoCABU4QNCbQEAZJ4iAGSe0gAAlBUAABRAEwCR4mMAkeOjAJHkgwCRwf//8CEYLpH/GwC5/38CqQcDAJQfDABx',
        'oQYAVOAbQLnB///wIVwrkR8kAHFIBgBU4QNCbQEAZJ4iAGSeJAEAlMH///AhuCyRKwAAFEALAJHiowCRwf//8CGkLpH/KwC58wIAlB8EAHHhCABU6CtAucD/',
        '//AAUC2RHyUAcegDAFTgAwgqZAEAlDwAABTB///wIZAtkRgAABQoCejSQA8AkeKjAJHjgwCR5GMAkcH///AhxCyR/38CqegPAPncAgCUHwgAccD///AAjC+R',
        'awEAVOEDQm3iD0D9QgBkngAAZJ4hAGSecQEAlCQAABTB///wIVwrkeADAaq9AgCU9AMfKoADQPm+AgCUbP//FwgA2NJAFwCR4qMAkUgO6PLjgwCR5GMAkeVD',
        'AJHmIwCRwf//8CEALZH/fwKp/38BqegHAPm7AgCUHxAAccD///AA2CqRS/3/VOEDQm3kB0D94wtBbYQAZJ4AAGSeIQBknkIAZJ5jAGSeawEAlMD///AAuCyR',
        '3v//F8D///AAUC2R2///F8D///AAkCqR2P//F8D///AAuCyRkgIAlHQAgFLV//8XwP//8ABELpGhAgCU4AMUKqMCAJRIAACwCQCAEiAAgFIJHQW5/8MJkfRP',
        'Ran2V0Sp+F9DqfpnQqn8b0Gp/XvGqMADX9YoAACwwf//8CGkK5EIDUL54gMVquMDFCoAAUD5kwIAlAgAABQoAACwHyAD1QGh/RAIDUL5wgJA+QABQPmLAgCU',
        'QACAUuf//xfA///wAEgvkX4CAJTf//8XwP//8ABgKpHZ//8XaB9FucgE+DfzAx+q6AMfKh8gA9XUaAQQiWpzOKkAADdzBgCRfyoA8YH//1QRAAAUYACAUuEF',
        'gFLiAxMqn2ozOLIBAJRgAIBSIQeAUgIAgBKuAQCUfyYA8XMGAJEoAIBSwf3/VEgAALAfNQW5BAAAFEkAALA/NQW5KAEANiAAgFJBKYBS4gMfKqABAJTgAx8q',
        '4QMfKuIDHyqcAQCUYB9FuUGgilIwAgCUYB9FuVICAJTgAx8qCACAEmgfBbmw//8XwP//8ACkKpGm//8XwP//8AAkK5Gj//8XHyQAcUkAAFTAA1/W/Xu7qfkL',
        'APn4XwKp9lcDqfRPBKn9AwCRSAAAsEkAALBLAACwCBFFuSoZRblrFUW58wMAKlkAALBgAIBSCAUAUUo1CkprBQBRPwAIazY3RbkosIgaPwAAcUpFSkr1s4ga',
        'XwALa+EFgFJIsIsaXwAAcUsVCkr0s4gaqD6PUl8VCmtopa1y4gMTKgoBixpLNQpKWAkAEmtFS0psFQtKfxULa2t7iVIL7aVyCAGMGgt9q5soGQW5a/1g0wwB',
        'C0trBUwLbAOAUmt9BFN3oQwbVgEAlB8gA9WoWwQQCUlzOOkBADdJAACwKjdFucz/n1IiIUW5KwCAUgtJMzhIBQARYACAUiEHgFJfAAxrKDcFuWjFghooIQW5',
        'RAEAlGAAgFKhBoBS4gMVKkABAJRgAIBSwQaAUuIDFCo8AQCUAi8AEWAAgFIBBoBSOAEAlOLqABFgAIBSQQeAUjQBAJS2AAA1IACAUkEpgFIiAIBSLwEAlOAD',
        'HyrhAx8q4gMfKvRPRKn5C0D59ldDqfhfQqn9e8WoJgEAFB8kAHFJAABUwANf1h8gA9VJVQQQ6AMAKilJYDgpCQA2/Xu9qfZXAan0TwKp/QMAkUkAALBKAACw',
        'TAAAsCkRRblLGUW5jBVFua6ZmVJgAIBSKQUAUWs1C0qMBQBRPwAJa46ZuXIpsIkaPwAAcWtFS0rzs4kaXwAMa+EFgFJJsIwaXwAAcWwVC0r0s4kaqT6PUn8V',
        'C2tppa1y4gMIKisBjBpsNQtKjEVMSo0VDEqfFQxrbH2um04BgFIpAY0aLXyQUu3Bp3KM/WPTSRkFuS19rZuVrQ4brf1j06sVDQs2AQtL7QAAlGAAgFKhBoBS',
        '4gMTKukAAJRgAIBSwQaAUuIDFCrlAACUoioAEWAAgFIBBoBS4QAAlMLaABFgAIBSQQeAUt0AAJTgAx8q4QMfKuIDHyr0T0Kp9ldBqf17w6jWAAAU4AMIKkj/',
        '/xcfJABxaAQAVB8gA9UoSwQQ4gMAKglJYDg/BQBxoQMAVP17vqnzCwD5/QMAkVMAALAfSSI4aTZFuSkFAHFLAABUaTYFuWAAgFLhBYBSwAAAlGAAgFIhB4BS',
        'AgCAErwAAJRoNkW5qAAANSAAgFJBKYBS4gMfKrYAAJTgAx8q4QMfKuIDHyrzC0D5/XvCqLAAABTAA1/W6AMBKuEDACrpAx+qHyAD1WpGBBBLaWk4fwUAcYEA',
        'AFQpBQCRPykA8WH//1T9e76p9E8Bqf0DAJFKfKIKC6aOUuIDCCpfAQtrU7GLGj8lAHEqAYBSNDGKGuADFCoL//+X4AMTKrwAAJTgAxQq9E9Bqf17wqi+//8X',
        '/4MC0ewLAP3rKwJt6SMDbf17BKn8bwWp+mcGqfhfB6n2Vwip9E8Jqf0DAZGfOABxyQGAUgqmjlKJwIka9AMDKvgDAio/AQpr9QMBKvcDACroAx+qNrGKGh8g',
        'A9VJQAQQKmloOF8FAHGBAABUCAUAkR8pAPFh//9UyR4AEWqShFIfJQBxKX0BUypJsnLhAwCRIACAUjoAgFIpfaqbKgGAUhMxihpIAIBSKf1i0z8JAHE5gYga',
        '4gAAlGmbhtL7I0Cpyfa68uADEyrhAxcqSdDb8uIDFSppY+jyCH1Jmwn9UpM8/UiLy/7/l+gCYh4AA2Ie+AMWqqkCYh6BAmIe9AMZyyoDYx5VAACwCzhoHiw4',
        'aR6oMkW5aAQANeEDAJEgAIBSFwvZmsYAAJSpZJnS6iNAqSkJpfKpL8TyiZz38gh9SZsJ/VKTKP1Ii2kDCssKfYBSiAMIi+gCCIsgIQqbHwQA8UsAAFReAACU',
        'qDJFuagBADVAA2Me4AMTKgAYah5hIUAfgCVAHyEAZJ4CAGSeCP//l5QGALEYAxaLWgcAEaP7/1TgAxMqVP//l/RPSansC0D99ldIqfhfR6n6Z0ap/G9Fqf17',
        'RKnpI0Nt6ytCbf+DApHAA1/WSAAAsCkAgFIJMQW5wANf1v/DANH9ewKp/YMAkf9/AKnhAwB5gaCKUuIPALniAwCRgQOocv8bALn/CwD5owAAlOgDACrgAx8q',
        'iAD4N/17Qqn/wwCRwANf1sD///AA4C6RugAAlAAAgBL5//8X/4MB0f17A6n2VwSp9E8Fqf3DAJHzYwCRFAOAUlUAALAfIAPVlmf9EP//AangUwB54VcAeeIv',
        'ALmgHkW54QMTquIDFKqyAACUgAD4t3MCAIuUAgDLDAAAFLEAAJQIAEC5HxEAcQABAFQfLQBx4QAAVMACwD3gAwCR4QMfquADgD2rAACUtP3/tfRPRan2V0Sp',
        '/XtDqf+DAZHAA1/WHwQAcasHAFT/gwHR/XsBqfkTAPn4XwOp9lcEqfRPBan9QwCRVAAAsIgyRbmoBQA18wMAKuEDAJEgAIBSSQAAlPUjQKmJMkW5yQQANWmb',
        'htK2ZJnSGUiIUsn2uvI2CaXyF32AUknQ2/K2L8TymAKAUmlj6PKWnPfy+QGgcgh9SZsJ/VKTKP1IixNBM4vhAwCRIACAUjMAAJTqI0CpCH1Wmwn9UpMo/UiL',
        'qQIKy2gCCIsoIRebHwUA8UsBAFQfUQDx4AMAkeEDH6oIMZiaCH0Zm/8jAKlvAACUiDJFuYj9/zT0T0Wp+RNA+fZXRKn4X0Op/XtBqf+DAZHAA1/WAAAAAPB7',
        'v6kwAACQERpC+RDCEJEgAh/WHyAD1R8gA9UfIAPVMAAAkBEeQvkQ4hCRIAIf1jAAAJARIkL5EAIRkSACH9YwAACQESZC+RAiEZEgAh/WMAAAkBEqQvkQQhGR',
        'IAIf1jAAAJARLkL5EGIRkSACH9YwAACQETJC+RCCEZEgAh/WMAAAkBE2QvkQohGRIAIf1jAAAJAROkL5EMIRkSACH9YwAACQET5C+RDiEZEgAh/WMAAAkBFC',
        'QvkQAhKRIAIf1jAAAJARRkL5ECISkSACH9YwAACQEUpC+RBCEpEgAh/WMAAAkBFOQvkQYhKRIAIf1jAAAJARUkL5EIISkSACH9YwAACQEVZC+RCiEpEgAh/W',
        'MAAAkBFaQvkQwhKRIAIf1jAAAJARXkL5EOISkSACH9YwAACQEWJC+RACE5EgAh/WMAAAkBFmQvkQIhORIAIf1jAAAJARakL5EEITkSACH9YwAACQEW5C+RBi',
        'E5EgAh/WMAAAkBFyQvkQghORIAIf1jAAAJARdkL5EKITkSACH9YwAACQEXpC+RDCE5EgAh/WAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA',
        'AAAAAAAAAAAAAAAAAQAAAAAAAADtAAAAAAAAAAEAAAAAAAAA9QAAAAAAAAABAAAAAAAAAOAAAAAAAAAAHgAAAAAAAAAIAAAAAAAAAPv//28AAAAAAQAACAAA',
        'AAAVAAAAAAAAAAAAAAAAAAAABwAAAAAAAACoBwAAAAAAAAgAAAAAAAAAqAAAAAAAAAAJAAAAAAAAABgAAAAAAAAA+f//bwAAAAAEAAAAAAAAABcAAAAAAAAA',
        'UAgAAAAAAAACAAAAAAAAAEACAAAAAAAAAwAAAAAAAAAgpAAAAAAAABQAAAAAAAAABwAAAAAAAAAGAAAAAAAAAJADAAAAAAAACwAAAAAAAAAYAAAAAAAAAAUA',
        'AAAAAAAApAYAAAAAAAAKAAAAAAAAAP4AAAAAAAAA9f7/bwAAAACIBgAAAAAAAPD//28AAAAAMAYAAAAAAAD+//9vAAAAAGgGAAAAAAAA////bwAAAAABAAAA',
        'AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA',
        'AACwYAAAAAAAALBgAAAAAAAAsGAAAAAAAACwYAAAAAAAALBgAAAAAAAAsGAAAAAAAACwYAAAAAAAALBgAAAAAAAAsGAAAAAAAACwYAAAAAAAALBgAAAAAAAA',
        'sGAAAAAAAACwYAAAAAAAALBgAAAAAAAAsGAAAAAAAACwYAAAAAAAALBgAAAAAAAAsGAAAAAAAACwYAAAAAAAALBgAAAAAAAAsGAAAAAAAACwYAAAAAAAALBg',
        'AAAAAAAAsGAAAAAAAAD//////////wAAAAAAAAAAAAAAAAAAAABABgAA0AIAALl5N57/////AQAAAAAudGV4dAAuZ290AC5ub3RlLmFuZHJvaWQuaWRlbnQA',
        'LmdvdC5wbHQALnJlbGEucGx0AC5ic3MALmR5bnN0cgAuZWhfZnJhbWVfaGRyAC5nbnUudmVyc2lvbl9yAC5pbnRlcnAALnJlbGEuZHluAC5nbnUudmVyc2lv',
        'bgAuZHluc3ltAC5nbnUuaGFzaAAucmVscm9fcGFkZGluZwAuZWhfZnJhbWUALmR5bmFtaWMALnNoc3RydGFiAC50ZGF0YQAucm9kYXRhAC5kYXRhAAAAAAAA',
        'AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAF0AAAABAAAAAgAAAAAAAADgAgAAAAAAAOAC',
        'AAAAAAAAFQAAAAAAAAAAAAAAAAAAAAEAAAAAAAAAAAAAAAAAAAAMAAAABwAAAAIAAAAAAAAA+AIAAAAAAAD4AgAAAAAAAJgAAAAAAAAAAAAAAAAAAAAEAAAA',
        'AAAAAAAAAAAAAAAAfAAAAAsAAAACAAAAAAAAAJADAAAAAAAAkAMAAAAAAACgAgAAAAAAAAcAAAABAAAACAAAAAAAAAAYAAAAAAAAAG8AAAD///9vAgAAAAAA',
        'AAAwBgAAAAAAADAGAAAAAAAAOAAAAAAAAAADAAAAAAAAAAIAAAAAAAAAAgAAAAAAAABOAAAA/v//bwIAAAAAAAAAaAYAAAAAAABoBgAAAAAAACAAAAAAAAAA',
        'BwAAAAEAAAAEAAAAAAAAAAAAAAAAAAAAhAAAAPb//28CAAAAAAAAAIgGAAAAAAAAiAYAAAAAAAAcAAAAAAAAAAMAAAAAAAAACAAAAAAAAAAAAAAAAAAAADgA',
        'AAADAAAAAgAAAAAAAACkBgAAAAAAAKQGAAAAAAAA/gAAAAAAAAAAAAAAAAAAAAEAAAAAAAAAAAAAAAAAAABlAAAABAAAAAIAAAAAAAAAqAcAAAAAAACoBwAA',
        'AAAAAKgAAAAAAAAAAwAAAAAAAAAIAAAAAAAAABgAAAAAAAAAKQAAAAQAAABCAAAAAAAAAFAIAAAAAAAAUAgAAAAAAABAAgAAAAAAAAMAAAASAAAACAAAAAAA',
        'AAAYAAAAAAAAAMEAAAABAAAAMgAAAAAAAACQCgAAAAAAAJAKAAAAAAAAqAEAAAAAAAAAAAAAAAAAAAgAAAAAAAAAAAAAAAAAAABAAAAAAQAAAAIAAAAAAAAA',
        'OAwAAAAAAAA4DAAAAAAAAIQAAAAAAAAAAAAAAAAAAAAEAAAAAAAAAAAAAAAAAAAAnQAAAAEAAAACAAAAAAAAAMAMAAAAAAAAwAwAAAAAAADAAgAAAAAAAAAA',
        'AAAAAAAACAAAAAAAAAAAAAAAAAAAAAEAAAABAAAABgAAAAAAAACATwAAAAAAAIAPAAAAAAAALBEAAAAAAAAAAAAAAAAAAAQAAAAAAAAAAAAAAAAAAAAuAAAA',
        'AQAAAAYAAAAAAAAAsGAAAAAAAACwIAAAAAAAAKABAAAAAAAAAAAAAAAAAAAQAAAAAAAAAAAAAAAAAAAAugAAAAEAAAADBAAAAAAAAICiAAAAAAAAgCIAAAAA',
        'AAAAAAAAAAAAAAAAAAAAAAAAQAAAAAAAAAAAAAAAAAAAAKcAAAAGAAAAAwAAAAAAAACAogAAAAAAAIAiAAAAAAAAcAEAAAAAAAAHAAAAAAAAAAgAAAAAAAAA',
        'EAAAAAAAAAAHAAAAAQAAAAMAAAAAAAAA8KMAAAAAAADwIwAAAAAAADAAAAAAAAAAAAAAAAAAAAAIAAAAAAAAAAAAAAAAAAAAIAAAAAEAAAADAAAAAAAAACCk',
        'AAAAAAAAICQAAAAAAADYAAAAAAAAAAAAAAAAAAAACAAAAAAAAAAAAAAAAAAAAI4AAAAIAAAAAwAAAAAAAAD4pAAAAAAAAPgkAAAAAAAACAsAAAAAAAAAAAAA',
        'AAAAAAEAAAAAAAAAAAAAAAAAAADJAAAAAQAAAAMAAAAAAAAA+OQAAAAAAAD4JAAAAAAAACwAAAAAAAAAAAAAAAAAAAAIAAAAAAAAAAAAAAAAAAAAMwAAAAgA',
        'AAADAAAAAAAAACjlAAAAAAAAJCUAAAAAAAAaAAAAAAAAAAAAAAAAAAAACAAAAAAAAAAAAAAAAAAAALAAAAADAAAAAAAAAAAAAAAAAAAAAAAAACQlAAAAAAAA',
        'zwAAAAAAAAAAAAAAAAAAAAEAAAAAAAAAAAAAAAAAAAA='
    ]
};

main();
