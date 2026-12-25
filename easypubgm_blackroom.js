// Easy-PUBGM BlackRoom: 小黑屋自动刷游戏内有效对局时长脚本
// 适配 AutoJS6 6.8.0 (Rhino) + OpenCV + RapidOCR 单引擎 (plugin.rapidocr.ppocrv6)
// 策略：保留常规匹配 -> 陆地中段跳伞 -> 局内持续活跃移动/随机转向/跳跃翻越防卡墙/防溺水上岸 -> 淘汰自动结算续局
'use strict';

// ============================================================================
// 1. 全局配置与运行态
// ============================================================================
var CONFIG = {
    STORAGE_NAME: 'easy_pubgm_v2_calib', // 复用已有左摇杆/离开按钮标定缓存
    CALIB_VERSION: 2,
    PUBGM_PKG: 'com.tencent.tmgp.pubgmhd',
    REMATCH_TIMEOUT_MS: 35000,
    DETECT_POLL_MS: 1000,
    MATCH_POLL_MS: 1500,
    SPAWN_POLL_MS: 1800,
    PLANE_JUMP_DELAY_MIN_MS: 10000, // 看到「离开」后延迟 10~18s，落地图陆地中段尽量苟活
    PLANE_JUMP_DELAY_MAX_MS: 18000,
    EXIT_PLANE_ANIM_WAIT_MS: 1000,
    FLY_POLL_MS: 1500,
    FLY_LAND_CHECK_AFTER_MS: 28000,
    FLY_MAX_MS: 65000,
    SURVIVE_MOVE_MIN_MS: 3200,
    SURVIVE_MOVE_MAX_MS: 6200,
    SURVIVE_PAUSE_MIN_MS: 600,
    SURVIVE_PAUSE_MAX_MS: 1800,
    SETTLE_POLL_MS: 350,
    OCR_KEEPALIVE_MS: 20000, // 低于 AutoJS6 30s IDLE_UNBIND_MS，防 HyperOS 后台重连卡死
    DETECT_STUCK_RECOVERY_MS: 120000,
    DETECT_STUCK_MIN_ROUNDS: 8,
    PROGRESS_STUCK_TIMEOUT_MS: 360000,
    STUCK_RECOVERY_COOLDOWN_MS: 180000,
    INIT_STARTUP_GRACE_MS: 800,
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
    SURVIVING: 'SURVIVING',
    SETTLEMENT: 'SETTLEMENT'
};

var SCREEN = { W: 0, H: 0 };
var MAT_IS_RGBA = true;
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
    totalAliveMs: 0,
    currentMatchStartMs: 0
};

var RUNTIME = {
    exiting: false,
    window: null,
    lastTipText: '',
    startupGraceDone: false,
    fpsSetupDone: false,
    mapSetupDone: false,
    unknownDetectTicks: 0,
    activityPopupClicks: 0,
    overlayEscapeRound: 0,
    detectStuckSinceMs: 0,
    backTriggeredExitGame: false,
    settlementNoProgressRounds: 0,
    hasActiveMatch: false,
    lastProgressMs: 0,
    lastStuckRecoveryAt: 0
};

// ============================================================================
// 2. 基础工具函数
// ============================================================================
function nowMs() {
    return Date.now();
}

function clamp(v, lo, hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

function randRange(minVal, maxVal) {
    return minVal + Math.random() * (maxVal - minVal);
}

function randInt(minVal, maxVal) {
    return Math.floor(randRange(minVal, maxVal + 1));
}

function safeRecycle(img) {
    if (!img) return;
    try {
        if (typeof img.isRecycled === 'function') {
            if (!img.isRecycled()) img.recycle();
        } else if (typeof img.recycle === 'function') {
            img.recycle();
        }
    } catch (e) {}
}

function releaseMats(mats) {
    if (!mats) return;
    for (var i = 0; i < mats.length; i++) {
        var m = mats[i];
        if (m) {
            try { m.release(); } catch (e) {}
        }
    }
}

function allocJavaArray(javaType, len) {
    return java.lang.reflect.Array.newInstance(javaType, len);
}

function formatMinutes(ms) {
    var totalSec = Math.max(0, Math.floor(ms / 1000));
    var mins = Math.floor(totalSec / 60);
    var secs = totalSec % 60;
    if (mins >= 60) {
        var hrs = Math.floor(mins / 60);
        var remMin = mins % 60;
        return hrs + 'h' + (remMin < 10 ? '0' : '') + remMin + 'm';
    }
    return mins + 'm' + (secs < 10 ? '0' : '') + secs + 's';
}

function getLiveTotalAliveMs() {
    var extra = (STATS.currentMatchStartMs > 0) ? Math.max(0, nowMs() - STATS.currentMatchStartMs) : 0;
    return STATS.totalAliveMs + extra;
}

function startMatchAliveClockIfNeeded() {
    if (STATS.currentMatchStartMs === 0) {
        STATS.currentMatchStartMs = nowMs();
        STATS.matchCount++;
        log('[BLACKROOM] match #' + STATS.matchCount + ' alive timer started');
    }
}

function finalizeMatchAliveClock() {
    if (STATS.currentMatchStartMs > 0) {
        var dur = Math.max(0, nowMs() - STATS.currentMatchStartMs);
        STATS.totalAliveMs += dur;
        STATS.currentMatchStartMs = 0;
        log('[BLACKROOM] match #' + STATS.matchCount + ' finished alive=' + formatMinutes(dur) +
            ' total=' + formatMinutes(STATS.totalAliveMs));
    }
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

function doBack() {
    try {
        back();
        return true;
    } catch (e) {
        log('[WARN] back() failed: ' + e);
        return false;
    }
}

function doPress(x, y, durMs) {
    press(clamp(Math.round(x), 2, Math.max(2, SCREEN.W - 2)),
          clamp(Math.round(y), 2, Math.max(2, SCREEN.H - 2)),
          Math.max(20, Math.round(durMs || 65)));
    return true;
}

function doGesture(durMs) {
    gesture.apply(null, arguments);
    return true;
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
    tip('界面卡死，尝试恢复游戏');
    log('[RECOVER] stuck recovery triggered (' + reason + ')');
    try {
        if (typeof currentPackage === 'function') {
            var curPkg = '';
            try { curPkg = String(currentPackage() || ''); } catch (e0) {}
            if (curPkg && curPkg !== CONFIG.PUBGM_PKG) {
                app.launchPackage(CONFIG.PUBGM_PKG);
                sleep(2500);
                return true;
            }
        }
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

// ============================================================================
// 3. 悬浮窗与日志（左下角安全窄条）
// ============================================================================
function initFloaty() {
    var xml =
        '<frame w="*" h="auto" gravity="left|center_vertical">' +
        '  <card w="auto" h="auto" cardCornerRadius="8dp" cardBackgroundColor="#99000000" contentPadding="6dp">' +
        '    <text id="statusText" w="auto" text="小黑屋初始化中..." textSize="11sp" textColor="#FFFFFF" singleLine="true" />' +
        '  </card>' +
        '</frame>';
    try {
        RUNTIME.window = floaty.rawWindow(xml);
        RUNTIME.window.setTouchable(false);
        var fw = Math.round(SCREEN.W * 0.34);
        RUNTIME.window.setSize(fw, -2);
        var fx = Math.round(SCREEN.W * 0.01);
        var fy = Math.round(SCREEN.H * 0.92);
        RUNTIME.window.setPosition(fx, fy);
        log('[INIT] floaty ready at (' + fx + ',' + fy + ') w=' + fw);
    } catch (e) {
        log('[WARN] floaty init failed: ' + e);
        RUNTIME.window = null;
    }

    events.on('exit', function () {
        RUNTIME.exiting = true;
        finalizeMatchAliveClock();
        if (RUNTIME.window) {
            try { RUNTIME.window.close(); } catch (err) {}
            RUNTIME.window = null;
        }
    });
}

function tip(msg) {
    var prefix = '[小黑屋 ' + formatMinutes(getLiveTotalAliveMs()) + '|' + STATS.matchCount + '局] ';
    var full = prefix + String(msg);
    if (full !== RUNTIME.lastTipText) {
        RUNTIME.lastTipText = full;
        if (RUNTIME.window) {
            ui.run(function () {
                try {
                    if (RUNTIME.window && RUNTIME.window.statusText) {
                        RUNTIME.window.statusText.setText(full);
                    }
                } catch (e) {}
            });
        }
        log(full);
    }
}

// ============================================================================
// 4. 标定缓存（复用 easy_pubgm_v2_calib 的左摇杆/离开按钮缓存）
// ============================================================================
function calibKey() {
    return 'profile_' + SCREEN.W + 'x' + SCREEN.H;
}

function loadCalib() {
    var raw = CALIB_STORE.get(calibKey(), null);
    if (raw && raw.version === CONFIG.CALIB_VERSION && raw.w === SCREEN.W && raw.h === SCREEN.H) {
        CALIB = raw;
        log('[CALIB] loaded ' + calibKey() + ' joystick=' + (!!CALIB.joystick) + ' leaveBtn=' + (!!CALIB.leaveBtn));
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
            camera: { pxPerDeg: SCREEN.W * 0.00144, turnSign: 1, samples: 0 },
            compass: { degPerPx: 0 }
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
// 5. 截屏、OpenCV 初始化与通道自检
// ============================================================================
function updateScreenDims(img) {
    if (img && img.width > 0 && img.height > 0) {
        if (SCREEN.W !== img.width || SCREEN.H !== img.height) {
            SCREEN.W = img.width;
            SCREEN.H = img.height;
        }
    }
}

function safeCapture() {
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
    log('[INIT] mat channels=' + ch + ' order=' + (MAT_IS_RGBA ? 'RGBA' : 'BGRA'));
}

function cvtSourceMatToBgr(srcMat, dstBgr) {
    var ch = srcMat.channels();
    if (ch === 4) {
        CV.Imgproc.cvtColor(srcMat, dstBgr, MAT_IS_RGBA ? CV.Imgproc.COLOR_RGBA2BGR : CV.Imgproc.COLOR_BGRA2BGR);
    } else if (ch === 3) {
        if (MAT_IS_RGBA) CV.Imgproc.cvtColor(srcMat, dstBgr, CV.Imgproc.COLOR_RGB2BGR);
        else srcMat.copyTo(dstBgr);
    } else {
        CV.Imgproc.cvtColor(srcMat, dstBgr, CV.Imgproc.COLOR_GRAY2BGR);
    }
}

function initOpenCvAndCapture() {
    auto.waitFor();
    var ok = false;
    try { ok = images.requestScreenCapture(); } catch (e) { log('[WARN] requestScreenCapture first try: ' + e); }
    if (!ok) {
        sleep(400);
        images.requestScreenCapture();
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
        CvType: org.opencv.core.CvType
    };
    log('[INIT] opencv ready (' + (nowMs() - t0) + 'ms)');
}

function initScreenProfile() {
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
    if (!firstImg) firstImg = safeCapture();
    if (!firstImg) throw new Error('首次截屏失败，请检查录屏权限');
    try {
        detectMatChannelOrder(firstImg);
        log('[INIT] screen=' + SCREEN.W + 'x' + SCREEN.H);
    } finally {
        safeRecycle(firstImg);
    }
    loadCalib();
}

// ============================================================================
// 6. 单引擎 RapidOCR (HyperOS 前台预热 + 20s 保活)
// ============================================================================
function createTinyBlankImage() {
    var m = new CV.Mat(64, 64, CV.CvType.CV_8UC4, new CV.Scalar(255, 255, 255, 255));
    try { return images.matToImage(m); } finally { m.release(); }
}

function initOcrEngines() {
    var selfPkg = '';
    var origPkg = '';
    try {
        selfPkg = String(context.getPackageName() || '');
        origPkg = String(currentPackage() || '');
    } catch (e) {}

    var switchedForWarmup = false;
    if (selfPkg && origPkg !== selfPkg) {
        try {
            log('[INIT] foregrounding AutoJS6 briefly for HyperOS RapidOCR warmup (from ' + origPkg + ')');
            app.launchPackage(selfPkg);
            sleep(450);
            switchedForWarmup = true;
        } catch (e2) {}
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
            try {
                ocr.detect(tiny);
                OCR_CTX.lastCallAt = nowMs();
            } catch (eD) {}
        }
    } finally {
        safeRecycle(tiny);
    }

    if (switchedForWarmup || (selfPkg && origPkg === selfPkg)) {
        var targetPkg = (origPkg && origPkg !== selfPkg) ? origPkg : CONFIG.PUBGM_PKG;
        try {
            app.launchPackage(targetPkg);
            var waitUntil = nowMs() + 3000;
            while (nowMs() < waitUntil) {
                if (currentPackage() === targetPkg) break;
                sleep(150);
            }
            sleep(450);
        } catch (e3) {}
    }
}

function clampRegion(region, imgW, imgH) {
    if (!region || region.length < 4) return [0, 0, imgW, imgH];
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
                useUpscale = false;
            }
        }
        if (!useUpscale || raw === null) {
            if (OCR_CTX.useRapid) {
                var rOpts = { maxSideLen: reqMaxSide };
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
            var wTiny = null;
            try {
                wTiny = createTinyBlankImage();
                if (wTiny) {
                    if (OCR_CTX.useRapid) ocr.rapid.detect(wTiny, { maxSideLen: 64 });
                    else ocr.detect(wTiny);
                    OCR_CTX.lastCallAt = nowMs();
                }
            } catch (eWarm) {} finally { safeRecycle(wTiny); }
        }
        return [];
    } finally {
        safeRecycle(upImg);
        safeRecycle(clipImg);
    }

    if (!raw || !raw.length) return [];
    var isFullFrame = (SCREEN.W > 0 && SCREEN.H > 0 && img.width === SCREEN.W && img.height === SCREEN.H);
    var floatyMaxX = SCREEN.W * 0.38;
    var floatyMinY = SCREEN.H * 0.88;
    var out = [];
    for (var i = 0; i < raw.length; i++) {
        var item = raw[i];
        var lbl = String(item.label || item.text || '').trim();
        if (!lbl || lbl.indexOf('小黑屋 ') !== -1 || lbl.indexOf('][') !== -1) continue;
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
    var isRegex = (pattern instanceof RegExp);
    var terms = isRegex ? null : (String(pattern).indexOf('|') !== -1 ? String(pattern).split('|') : [String(pattern)]);
    var best = null;
    for (var i = 0; i < results.length; i++) {
        var item = results[i];
        var lbl = item.label;
        var matched = false;
        if (isRegex) {
            matched = pattern.test(lbl);
        } else {
            for (var j = 0; j < terms.length; j++) {
                if (exact ? (lbl === terms[j]) : (lbl.indexOf(terms[j]) !== -1)) {
                    matched = true;
                    break;
                }
            }
        }
        if (matched) {
            if (!best || item.confidence > best.confidence ||
                (item.confidence === best.confidence && item.label.length > best.label.length)) {
                best = item;
            }
        }
    }
    return best;
}

function clickPoint(x, y, opts) {
    opts = opts || {};
    var maxOff = opts.maxOffset !== undefined ? opts.maxOffset : 6;
    var dur = opts.clickTime !== undefined ? opts.clickTime : 65;
    var cx = clamp(Math.round(x + randRange(-maxOff, maxOff)), 2, Math.max(2, SCREEN.W - 2));
    var cy = clamp(Math.round(y + randRange(-maxOff, maxOff)), 2, Math.max(2, SCREEN.H - 2));
    return doPress(cx, cy, dur);
}

function clickMatch(match, opts) {
    if (!match || !match.bounds) return false;
    opts = opts || {};
    var b = match.bounds;
    var halfW = Math.max(1, (b.right - b.left) * 0.25);
    var halfH = Math.max(1, (b.bottom - b.top) * 0.25);
    var maxOff = opts.maxOffset !== undefined ? opts.maxOffset : 6;
    var ox = Math.min(maxOff, halfW);
    var oy = Math.min(maxOff, halfH);
    var tx = (b.left + b.right) * 0.5 + randRange(-ox, ox);
    var ty = (b.top + b.bottom) * 0.5 + randRange(-oy, oy);
    return clickPoint(tx, ty, { maxOffset: 0, clickTime: opts.clickTime || 65 });
}

function clickNormalized(nx, ny, opts) {
    return clickPoint(SCREEN.W * nx, SCREEN.H * ny, opts);
}

// ============================================================================
// 7. 视觉辅助（亮度/黄色占比/亮白关闭 X/左摇杆标定与动作控制）
// ============================================================================
function isRegionBright(img, rect, vThresh) {
    var r = clampRegion(rect, img.width, img.height);
    var sub = null;
    var bgr = new CV.Mat();
    var hsv = new CV.Mat();
    var mask = new CV.Mat();
    try {
        sub = img.mat.submat(new CV.Rect(r[0], r[1], r[2], r[3]));
        cvtSourceMatToBgr(sub, bgr);
        CV.Imgproc.cvtColor(bgr, hsv, CV.Imgproc.COLOR_BGR2HSV);
        CV.Core.inRange(hsv, new CV.Scalar(0, 0, vThresh || 160), new CV.Scalar(179, 255, 255), mask);
        return CV.Core.countNonZero(mask) / Math.max(1, r[2] * r[3]);
    } finally {
        releaseMats([mask, hsv, bgr, sub]);
    }
}

function countYellowRatioInRect(img, rect) {
    var r = clampRegion(rect, img.width, img.height);
    var sub = null;
    var bgr = new CV.Mat();
    var hsv = new CV.Mat();
    var mask = new CV.Mat();
    try {
        sub = img.mat.submat(new CV.Rect(r[0], r[1], r[2], r[3]));
        cvtSourceMatToBgr(sub, bgr);
        CV.Imgproc.cvtColor(bgr, hsv, CV.Imgproc.COLOR_BGR2HSV);
        CV.Core.inRange(hsv, new CV.Scalar(14, 90, 140), new CV.Scalar(38, 255, 255), mask);
        return CV.Core.countNonZero(mask) / Math.max(1, r[2] * r[3]);
    } finally {
        releaseMats([mask, hsv, bgr, sub]);
    }
}

function findBrightCloseX(img, roi) {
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
        CV.Core.inRange(hsv, new CV.Scalar(0, 0, 205), new CV.Scalar(179, 45, 255), mask);
        var numL = CV.Imgproc.connectedComponentsWithStats(mask, labels, stats, cents, 8, CV.CvType.CV_32S);
        if (numL <= 1) return null;
        var statArr = allocJavaArray(java.lang.Integer.TYPE, numL * 5);
        var centArr = allocJavaArray(java.lang.Double.TYPE, numL * 2);
        stats.get(0, 0, statArr);
        cents.get(0, 0, centArr);
        var minSide = Math.max(10, Math.round(SCREEN.H * 0.018));
        var maxSide = Math.max(minSide + 4, Math.round(SCREEN.H * 0.090));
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
        return best;
    } finally {
        releaseMats([cents, stats, labels, mask, hsv, bgr, sub]);
    }
}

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
        joyX: Math.round(SCREEN.W * 0.195),
        joyY: Math.round(SCREEN.H * 0.755),
        sprintX: Math.round(SCREEN.W * 0.195),
        sprintY: Math.round(SCREEN.H * 0.45)
    };
}

function calibrateJoystickOnSpawn() {
    if (CALIB.joystick) return true;
    tip('自动标定左摇杆');
    var probes = [[0.20, 0.75], [0.16, 0.78], [0.24, 0.78], [0.18, 0.84]];
    var blRoi = normRegion(0.04, 0.35, 0.38, 0.58);
    for (var i = 0; i < probes.length; i++) {
        var jx = Math.round(SCREEN.W * probes[i][0]);
        var jy = Math.round(SCREEN.H * probes[i][1]);
        var sy = Math.round(Math.max(SCREEN.H * 0.18, jy - SCREEN.H * 0.36));
        doGesture(850, [jx, jy], [jx, sy]);
        sleep(180);
        var img = safeCapture();
        if (!img) continue;
        try {
            var tl = detectText(img, { region: normRegion(0, 0, 0.32, 0.25), maxSideLen: 640, upscaleForLowRes: true });
            if (findMatch(tl, '剩余|舱内')) return false;
            var blText = detectText(img, { region: blRoi, maxSideLen: 640, upscaleForLowRes: true });
            var sprintMatch = findMatch(blText, '冲刺');
            var yellowDisk = detectYellowSprintDisk(img, blRoi);
            if (sprintMatch || yellowDisk) {
                var sxPx = (sprintMatch && sprintMatch.bounds)
                    ? Math.round((sprintMatch.bounds.left + sprintMatch.bounds.right) * 0.5)
                    : (yellowDisk ? yellowDisk.x : jx);
                var syPx = (sprintMatch && sprintMatch.bounds)
                    ? Math.round((sprintMatch.bounds.top + sprintMatch.bounds.bottom) * 0.5)
                    : (yellowDisk ? yellowDisk.y : sy);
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
    return false;
}

function swipeCameraHorizontal(dxPx) {
    var y = Math.round(SCREEN.H * randRange(0.46, 0.56));
    var minX = Math.round(SCREEN.W * 0.56);
    var maxX = Math.round(SCREEN.W * 0.90);
    var maxSpan = maxX - minX;
    var clipped = clamp(Math.round(dxPx), -maxSpan, maxSpan);
    if (Math.abs(clipped) < Math.max(8, Math.round(SCREEN.W * 0.006))) return 0;
    var x1 = clipped < 0 ? Math.round(SCREEN.W * 0.86) : Math.round(SCREEN.W * 0.58);
    var x2 = clamp(x1 + clipped, minX, maxX);
    var dur = clamp(Math.round(Math.abs(x2 - x1) / Math.max(0.35, SCREEN.W * 0.00042)), 200, 560);
    doGesture(dur, [x1, y], [x2, y]);
    return x2 - x1;
}

function lookUp() {
    var x = Math.round(SCREEN.W * 0.80);
    var yFrom = Math.round(SCREEN.H * 0.80);
    var yTo = Math.round(SCREEN.H * 0.38);
    doGesture(300, [x, yFrom], [x, yTo]);
    sleep(80);
    doGesture(300, [x, yFrom], [x, yTo]);
}

function pushJoystickForDuration(durMs, angleDegFromUp, preferSprint) {
    var jc = getJoystickCoords();
    var jx = clamp(Math.round(jc.joyX + randRange(-6, 6)), 12, SCREEN.W - 12);
    var jy = clamp(Math.round(jc.joyY + randRange(-6, 6)), 12, SCREEN.H - 12);
    var rad = (angleDegFromUp || 0) * Math.PI / 180.0;
    var radius = preferSprint ? Math.round(SCREEN.H * 0.32) : Math.round(SCREEN.H * 0.21);
    var tx = clamp(Math.round(jx + Math.sin(rad) * radius), 12, Math.round(SCREEN.W * 0.45));
    var ty = clamp(Math.round(jy - Math.cos(rad) * radius), Math.round(SCREEN.H * 0.16), SCREEN.H - 12);
    var tx2 = clamp(Math.round(tx + randRange(-14, 14)), 12, Math.round(SCREEN.W * 0.45));
    var ty2 = clamp(Math.round(ty + randRange(-10, 10)), Math.round(SCREEN.H * 0.16), SCREEN.H - 12);
    var totalDur = clamp(Math.round(durMs || 3500), 800, 7500);
    // 多点微抖保持活跃移动，同时避免长时间单点不动
    doGesture(totalDur, [jx, jy], [tx, ty], [tx2, ty2], [tx, ty], [tx2, ty2]);
}

function unlockSprintIfNeeded(jc) {
    var yEnd = Math.min(SCREEN.H - 16, jc.joyY + Math.round(SCREEN.H * 0.14));
    doGesture(200, [jc.joyX, jc.joyY], [jc.joyX, yEnd]);
    sleep(150);
}

// ============================================================================
// 8. HUD / 弹窗 / 聊天 AI 页 / 渐进逃逸
// ============================================================================
var SHARE_KEYWORDS = '保存至手机|和平营地|QQ空间|朋友圈|分享战绩';
var SPAWN_BANNER_RE = /军事竞赛|距离.*开始|即将登机/;
var BLACK_ROOM_INFO_RE = /小黑屋说明|已被移入小黑屋|因多次违规|匹配的玩家均为小黑屋|不计算积分和战绩|不触发晋级赛|可对队友造成伤害/;
var CHAT_STRONG_RE = /吉事通|智能助手|AI助手|和平小助手|问问吉莉|随便聊聊|清空对话|开启新对话|新对话|快捷提问|输入消息|输入聊天内容|输入.*问题|按住说话|语音转文字|智能客服|人工客服|猜你想问/;
var CHAT_SOFT_TOKENS = ['吉莉', '光子鸡', '机器人', '发送', '聊天', '回复', '提问', '对话', '助手', '说点什么', '语音输入', '换一换'];

function isTopLeftHudBox(box) {
    if (!box || !box.bounds || SCREEN.W <= 0 || SCREEN.H <= 0) return false;
    var cx = (box.bounds.left + box.bounds.right) * 0.5;
    var cy = (box.bounds.top + box.bounds.bottom) * 0.5;
    return cx < SCREEN.W * 0.28 && cy < SCREEN.H * 0.14;
}

function findTopLeftHudMatch(boxes, pattern) {
    if (!boxes || !boxes.length) return null;
    var re = (pattern instanceof RegExp) ? pattern : new RegExp(pattern);
    for (var i = 0; i < boxes.length; i++) {
        if (isTopLeftHudBox(boxes[i]) && re.test(boxes[i].label)) return boxes[i];
    }
    return null;
}

function isLobbyScreen(tlRes, img) {
    var startBtn = findMatch(tlRes, '开始游戏');
    if (!startBtn || findMatch(tlRes, '匹配中')) return false;
    if (img) {
        var checkRect = startBtn.bounds
            ? [
                Math.floor(startBtn.bounds.left),
                Math.floor(startBtn.bounds.top),
                Math.max(8, Math.ceil(startBtn.bounds.right - startBtn.bounds.left)),
                Math.max(8, Math.ceil(startBtn.bounds.bottom - startBtn.bounds.top))
            ]
            : normRegion(0.04, 0.01, 0.14, 0.10);
        if (isRegionBright(img, checkRect, 160) < 0.35) return false;
    }
    return true;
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

function dismissBlackRoomInfoModalIfAny(img, skipPixelPrefilter) {
    if (!img) return false;
    if (!skipPixelPrefilter && !hasCenterWhiteYellowOkModal(img)) return false;
    var modalRes = detectText(img, { region: normRegion(0.28, 0.21, 0.44, 0.58), maxSideLen: 640, upscaleForLowRes: true });
    if (!isBlackRoomInfoModal(modalRes)) return false;
    var okBtn = findMatch(modalRes, '确定');
    tip('关闭小黑屋说明弹窗');
    if (okBtn) {
        clickMatch(okBtn, { maxOffset: 6, clickTime: 70 });
        log('[BLACKROOM] dismissed info modal via 确定');
    } else {
        clickNormalized(0.500, 0.705, { maxOffset: 6, clickTime: 70 });
        log('[BLACKROOM] dismissed info modal via fallback (0.500,0.705)');
    }
    RUNTIME.activityPopupClicks = 0;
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

function closeSettingsIfOpened(img) {
    var topRes = detectText(img, { region: normRegion(0.04, 0.02, 0.94, 0.22), maxSideLen: 960 });
    if (!findMatch(topRes, '高频设置|辅助瞄准|云端方案管理|基础设置|操作设置|画面设置|灵敏度设置|效果设置|声音设置|退出登录')) {
        return false;
    }
    clickNormalized(0.946, 0.052, { maxOffset: 5, clickTime: 65 });
    sleep(320);
    return true;
}

function dismissShareRankingOverlay(img) {
    var shareX = findBrightCloseX(img, normRegion(0.83, 0.01, 0.14, 0.12)) || {
        x: Math.round(SCREEN.W * 0.862),
        y: Math.round(SCREEN.H * 0.056)
    };
    tip('关闭分享名次页');
    clickPoint(shareX.x, shareX.y, { maxOffset: 4, clickTime: 70 });
    return shareX;
}

function findLeaveButton(img) {
    if (!img) return null;
    if (CALIB && CALIB.leaveBtn) {
        var cRoi = normRegion(
            clamp(CALIB.leaveBtn.nx - 0.10, 0, 0.85),
            clamp(CALIB.leaveBtn.ny - 0.12, 0, 0.80),
            0.20, 0.24
        );
        var cHit = findMatch(detectText(img, { region: cRoi, maxSideLen: 640, upscaleForLowRes: true }), '离开');
        if (cHit) return cHit;
    }
    var lHit = findMatch(detectText(img, { region: normRegion(0.0, 0.38, 0.38, 0.56), maxSideLen: 640, upscaleForLowRes: true }), '离开');
    if (lHit && lHit.bounds) {
        CALIB.leaveBtn = {
            nx: ((lHit.bounds.left + lHit.bounds.right) * 0.5) / SCREEN.W,
            ny: ((lHit.bounds.top + lHit.bounds.bottom) * 0.5) / SCREEN.H
        };
        saveCalib();
        return lHit;
    }
    var rHit = findMatch(detectText(img, { region: normRegion(0.55, 0.38, 0.45, 0.56), maxSideLen: 640, upscaleForLowRes: true }), '离开');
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

function findCancelFollowButton(img) {
    if (!img) return null;
    return findMatch(detectText(img, { region: normRegion(0.0, 0.35, 0.38, 0.55), maxSideLen: 640, upscaleForLowRes: true }), '取消跟随') ||
        findMatch(detectText(img, { region: normRegion(0.62, 0.35, 0.38, 0.55), maxSideLen: 640, upscaleForLowRes: true }), '取消跟随');
}

function detectWaterButtons(img) {
    var raw = detectText(img, { region: normRegion(0.65, 0.50, 0.35, 0.45), maxSideLen: 960, upscaleForLowRes: true });
    return {
        diveHit: findMatch(raw, '下潜'),
        floatHit: findMatch(raw, '上浮'),
        raw: raw
    };
}

function hasPositiveAirborneHud(img) {
    if (!img) return false;
    var airRes = detectText(img, { region: normRegion(0.26, 0.20, 0.50, 0.62), maxSideLen: 640, upscaleForLowRes: true });
    if (findMatch(airRes, '海拔|千米|开伞')) return true;
    var wRes = detectWaterButtons(img);
    return !!(findMatch(wRes.raw, '开伞'));
}

function selectEscapeAction(round, backTriggeredExitGame) {
    var m = round % 6;
    var base = (m === 0) ? 'TOP_RIGHT_CLOSE_X'
        : (m === 1) ? 'SEND_BACK'
        : (m === 2) ? 'TOP_LEFT_BACK'
        : (m === 3) ? 'BOTTOM_CANCEL_OR_EDGE'
        : (m === 4) ? 'DOUBLE_BACK_OR_CORNER_X'
        : 'STANDARD_CLOSE_X';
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
    log('[' + tag + '] round=' + RUNTIME.overlayEscapeRound + ' backExit=' + RUNTIME.backTriggeredExitGame +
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
    if (round === 0 || (round % 3) === 0) logStuckScreenSummary(img, 'STUCK_DIAG');
    var action = selectEscapeAction(round, RUNTIME.backTriggeredExitGame);
    if (action === 'TOP_RIGHT_CLOSE_X') {
        var fbClose = findBrightCloseX(img, normRegion(0.75, 0.01, 0.24, 0.18));
        if (fbClose) {
            tip('尝试关闭未知覆盖页');
            clickPoint(fbClose.x, fbClose.y, { maxOffset: 4, clickTime: 70 });
        } else {
            var tlFb = findBrightCloseX(img, normRegion(0.01, 0.01, 0.13, 0.14)) ||
                { x: Math.round(SCREEN.W * 0.045), y: Math.round(SCREEN.H * 0.055) };
            tip('尝试左上返回关闭页面');
            clickPoint(tlFb.x, tlFb.y, { maxOffset: 4, clickTime: 70 });
        }
    } else if (action === 'SEND_BACK') {
        doBack();
        tip('尝试返回关闭未知页');
    } else if (action === 'TOP_LEFT_BACK') {
        var tlBack = findBrightCloseX(img, normRegion(0.01, 0.01, 0.13, 0.14)) ||
            { x: Math.round(SCREEN.W * 0.045), y: Math.round(SCREEN.H * 0.055) };
        tip('尝试左上返回关闭页面');
        clickPoint(tlBack.x, tlBack.y, { maxOffset: 4, clickTime: 70 });
    } else if (action === 'BOTTOM_CANCEL_OR_EDGE') {
        if (hasBottomWhiteYellowModal(img)) {
            tip('尝试关闭未知弹窗');
            clickNormalized(0.370, 0.905, { maxOffset: 4, clickTime: 70 });
        } else {
            tip('点击边缘关闭浮窗');
            clickNormalized((Math.floor(round / 6) % 2 === 0) ? 0.965 : 0.035, 0.500, { maxOffset: 4, clickTime: 70 });
        }
    } else if (action === 'DOUBLE_BACK_OR_CORNER_X') {
        if (!RUNTIME.backTriggeredExitGame) {
            doBack();
            sleep(320);
            doBack();
            tip('连续返回退出覆盖页');
        } else {
            tip('尝试右上角关闭页面');
            clickNormalized(0.946, 0.052, { maxOffset: 4, clickTime: 70 });
        }
    } else {
        var useOuter = (Math.floor(round / 6) % 2 === 0);
        tip('尝试关闭覆盖页');
        clickNormalized(useOuter ? 0.946 : 0.851, useOuter ? 0.045 : 0.100, { maxOffset: 4, clickTime: 70 });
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
        return true;
    }

    var round = RUNTIME.overlayEscapeRound++;
    if (round === 0 || (round % 3) === 0) logStuckScreenSummary(img, 'CHAT_OVERLAY');
    var m = round % 5;
    if (m === 0 && !RUNTIME.backTriggeredExitGame) {
        doBack();
        tip('返回关闭聊天助手');
    } else if (m === 0 || m === 1) {
        var tl = findBrightCloseX(img, normRegion(0.01, 0.01, 0.13, 0.14)) ||
            { x: Math.round(SCREEN.W * 0.045), y: Math.round(SCREEN.H * 0.055) };
        tip('点击左上返回关闭聊天');
        clickPoint(tl.x, tl.y, { maxOffset: 4, clickTime: 70 });
    } else if (m === 2) {
        var tr = findBrightCloseX(img, normRegion(0.84, 0.01, 0.15, 0.14)) ||
            { x: Math.round(SCREEN.W * 0.946), y: Math.round(SCREEN.H * 0.052) };
        tip('点击右上关闭聊天');
        clickPoint(tr.x, tr.y, { maxOffset: 4, clickTime: 70 });
    } else if (m === 3 && !RUNTIME.backTriggeredExitGame) {
        doBack();
        sleep(320);
        doBack();
        tip('连续返回关闭聊天与键盘');
    } else {
        tip('点击边缘收起聊天窗口');
        clickNormalized(0.965, 0.500, { maxOffset: 4, clickTime: 70 });
    }
    return true;
}

function dismissStartupOverlayIfAny(img, tlRes, bannerRes) {
    if (!CONFIG.STARTUP_POPUP_DISMISS_ENABLED || !img) return null;
    if (RUNTIME.detectStuckSinceMs === 0) RUNTIME.detectStuckSinceMs = nowMs();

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
    var isExitGamePrompt = !!findMatch(popRes, '退出游戏|离开游戏|确认退出');
    if (isExitGamePrompt && cancelBtn) {
        RUNTIME.activityPopupClicks = 0;
        RUNTIME.backTriggeredExitGame = true;
        tip('取消退出游戏弹窗');
        clickMatch(cancelBtn, { maxOffset: 6, clickTime: 70 });
        return 'DETECT';
    }
    // 小黑屋模式：遇到残局重连提示点「确定」重连回去继续刷完该局时长
    var isReconnectPrompt = !!findMatch(popRes, '重新进入竞赛|重新连接|重连|重新进入');
    if (isReconnectPrompt && confirmBtn) {
        RUNTIME.activityPopupClicks = 0;
        tip('重连对局继续刷时长');
        clickMatch(confirmBtn, { maxOffset: 6, clickTime: 70 });
        return 'DETECT';
    }
    var centerBright = (cancelBtn && confirmBtn) ? isRegionBright(img, normRegion(0.32, 0.30, 0.36, 0.32), 170) : 0.0;
    if (!isExitGamePrompt && confirmBtn && cancelBtn && centerBright > 0.4) {
        RUNTIME.activityPopupClicks = 0;
        RUNTIME.overlayEscapeRound++;
        tip('处理弹窗: ' + confirmBtn.label);
        clickMatch(confirmBtn, { maxOffset: 6, clickTime: 70 });
        return 'DETECT';
    }

    if (dismissChatOrAssistantIfAny(img, tlRes, bannerRes || [], popRes)) return 'DETECT';

    var shareLeftRes = detectText(img, { region: normRegion(0.10, 0.84, 0.28, 0.16), maxSideLen: 640, upscaleForLowRes: true });
    if (findMatch(shareLeftRes, SHARE_KEYWORDS)) {
        RUNTIME.activityPopupClicks = 0;
        dismissShareRankingOverlay(img);
        return 'SETTLEMENT';
    }

    var annRes = detectText(img, { region: normRegion(0.15, 0.08, 0.35, 0.38), maxSideLen: 640, upscaleForLowRes: true });
    if (findMatch(annRes, '更新公告|历史修复公告|公告')) {
        if (RUNTIME.overlayEscapeRound >= 3) {
            runProgressiveEscapeStep(img, 'announcement_stuck');
            return 'DETECT';
        }
        RUNTIME.activityPopupClicks = 0;
        RUNTIME.overlayEscapeRound++;
        var annX = findBrightCloseX(img, normRegion(0.75, 0.11, 0.10, 0.10)) ||
            { x: Math.round(SCREEN.W * 0.797), y: Math.round(SCREEN.H * 0.157) };
        tip('关闭公告弹窗');
        clickPoint(annX.x, annX.y, { maxOffset: 4, clickTime: 70 });
        return 'DETECT';
    }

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
        } else {
            var closeX = findBrightCloseX(img, normRegion(0.75, 0.01, 0.24, 0.18));
            if (closeX) clickPoint(closeX.x, closeX.y, { maxOffset: 4, clickTime: 70 });
            else doBack();
        }
        return 'DETECT';
    }

    var hasPromoBtn = !!findMatch(popRes, '立即前往|立即抢号|立即参与|立即领取|前往查看');
    var ignorePromo = RUNTIME.activityPopupClicks >= 3;
    if (!hasPromoBtn || ignorePromo) {
        var pat = ignorePromo
            ? '确定|取消|我知道了|知道了|暂不需要|返回大厅|退出观战|继续|同意|跳过|稍后再说'
            : '暂不需要|返回大厅|退出观战|继续|确定|我知道了|知道了|同意|跳过|稍后再说';
        var popupBtn = findMatch(popRes, pat);
        if (popupBtn) {
            RUNTIME.activityPopupClicks = 0;
            RUNTIME.overlayEscapeRound++;
            tip('处理弹窗: ' + popupBtn.label);
            clickMatch(popupBtn, { maxOffset: 6, clickTime: 70 });
            var isSettleAction = /返回大厅|退出观战|继续/.test(popupBtn.label);
            return (RUNTIME.hasActiveMatch && isSettleAction && RUNTIME.settlementNoProgressRounds < 2)
                ? 'SETTLEMENT'
                : 'DETECT';
        }
    }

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
        var actX = findBrightCloseX(img, normRegion(0.78, 0.04, 0.16, 0.16)) ||
            { x: Math.round(SCREEN.W * 0.851), y: Math.round(SCREEN.H * 0.100) };
        tip('关闭活动弹窗');
        clickPoint(actX.x, actX.y, { maxOffset: 4, clickTime: 70 });
        return 'DETECT';
    }

    var rightTabRes = detectText(img, { region: normRegion(0.88, 0.08, 0.12, 0.45), maxSideLen: 640, upscaleForLowRes: true });
    if (findMatch(rightTabRes, '活动|资讯')) {
        if (RUNTIME.overlayEscapeRound >= 3) {
            runProgressiveEscapeStep(img, 'activity_center_stuck');
            return 'DETECT';
        }
        RUNTIME.activityPopupClicks = 0;
        RUNTIME.overlayEscapeRound++;
        var fullX = findBrightCloseX(img, normRegion(0.91, 0.01, 0.08, 0.09)) ||
            { x: Math.round(SCREEN.W * 0.946), y: Math.round(SCREEN.H * 0.042) };
        tip('关闭活动中心');
        clickPoint(fullX.x, fullX.y, { maxOffset: 4, clickTime: 70 });
        return 'DETECT';
    }

    if (closeSettingsIfOpened(img)) {
        RUNTIME.overlayEscapeRound++;
        return 'DETECT';
    }
    return null;
}

// ============================================================================
// 9. 小黑屋刷时长状态机（DETECT -> LOBBY -> MATCHING -> SPAWN -> PLANE -> FLYING -> SURVIVING -> SETTLEMENT）
// ============================================================================
function handleDetect() {
    var img = safeCapture();
    if (!img) {
        sleep(500);
        return STATE.DETECT;
    }
    try {
        var tlRoi = normRegion(0.0, 0.0, 0.34, 0.36);
        var botRoi = normRegion(0.35, 0.85, 0.65, 0.15);
        var bannerRoi = normRegion(0.28, 0.00, 0.44, 0.20);

        if (dismissBlackRoomInfoModalIfAny(img)) {
            RUNTIME.unknownDetectTicks = 0;
            return STATE.DETECT;
        }

        var botRes = detectText(img, { region: botRoi, maxSideLen: 640, upscaleForLowRes: true });
        var strongSettle = findMatch(botRes, '返回大厅|退出观战');
        var softSettle = (!strongSettle && RUNTIME.settlementNoProgressRounds < 2)
            ? findMatch(botRes, RUNTIME.hasActiveMatch ? '继续|暂不需要|确定' : '继续|暂不需要')
            : null;
        if ((strongSettle || softSettle) && !isChatOrAssistantScreen(botRes)) {
            RUNTIME.unknownDetectTicks = 0;
            RUNTIME.activityPopupClicks = 0;
            log('[STATE] DETECT -> SETTLEMENT');
            return STATE.SETTLEMENT;
        }
        if (findMatch(botRes, SHARE_KEYWORDS)) {
            RUNTIME.unknownDetectTicks = 0;
            RUNTIME.activityPopupClicks = 0;
            dismissShareRankingOverlay(img);
            sleep(500);
            return STATE.SETTLEMENT;
        }

        var tlRes = detectText(img, { region: tlRoi, maxSideLen: 640, upscaleForLowRes: true });
        if (findMatch(tlRes, '匹配中')) {
            clearDetectStuckState();
            RUNTIME.settlementNoProgressRounds = 0;
            return STATE.MATCHING;
        }
        if (isLobbyScreen(tlRes, img)) {
            clearDetectStuckState();
            RUNTIME.settlementNoProgressRounds = 0;
            finalizeMatchAliveClock();
            tip('已识别大厅');
            if (!RUNTIME.startupGraceDone) {
                RUNTIME.startupGraceDone = true;
                sleep(CONFIG.INIT_STARTUP_GRACE_MS);
            }
            return STATE.LOBBY;
        }

        if (findTopLeftHudMatch(tlRes, '舱内')) {
            clearDetectStuckState();
            RUNTIME.settlementNoProgressRounds = 0;
            markProgress();
            return STATE.ON_PLANE;
        }
        if (findTopLeftHudMatch(tlRes, '剩余|小黑屋')) {
            clearDetectStuckState();
            RUNTIME.settlementNoProgressRounds = 0;
            markProgress();
            var midCabin = detectText(img, { region: normRegion(0.15, 0.30, 0.40, 0.25), maxSideLen: 640, upscaleForLowRes: true });
            var followBtn = findCancelFollowButton(img);
            if (findMatch(midCabin, '舱内') || findLeaveButton(img) || followBtn) {
                if (followBtn) {
                    clickMatch(followBtn, { maxOffset: 6, clickTime: 70 });
                    sleep(250);
                }
                return STATE.ON_PLANE;
            }
            if (hasPositiveAirborneHud(img)) {
                return STATE.FLYING;
            }
            log('[STATE] DETECT -> SURVIVING (in-match active survival)');
            return STATE.SURVIVING;
        }
        if (findTopLeftHudMatch(tlRes, '人数')) {
            clearDetectStuckState();
            RUNTIME.settlementNoProgressRounds = 0;
            markProgress();
            return STATE.SPAWN_ISLAND;
        }

        var bannerRes = detectText(img, { region: bannerRoi, maxSideLen: 640, upscaleForLowRes: true });
        for (var bi = 0; bi < bannerRes.length; bi++) {
            if (SPAWN_BANNER_RE.test(bannerRes[bi].label)) {
                clearDetectStuckState();
                RUNTIME.settlementNoProgressRounds = 0;
                markProgress();
                return STATE.SPAWN_ISLAND;
            }
        }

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

        RUNTIME.unknownDetectTicks++;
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

function waitBackToCleanLobby(maxCloseTries) {
    var tries = maxCloseTries || 2;
    var tlRoi = normRegion(0.0, 0.0, 0.34, 0.36);
    for (var i = 0; i <= tries; i++) {
        var img = safeCapture();
        if (img) {
            try {
                if (dismissBlackRoomInfoModalIfAny(img)) continue;
                var tlRes = detectText(img, { region: tlRoi, maxSideLen: 640, upscaleForLowRes: true });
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
    var settingsHit = null;
    for (var mt = 0; mt < 2; mt++) {
        clickNormalized(0.940, 0.966, { maxOffset: 4, clickTime: 65 });
        sleep(750);
        var mImg = safeCapture();
        if (mImg) {
            try {
                if (dismissBlackRoomInfoModalIfAny(mImg)) continue;
                var drawerRes = detectText(mImg, { region: normRegion(0.70, 0.05, 0.30, 0.45), maxSideLen: 640, upscaleForLowRes: true });
                settingsHit = findMatch(drawerRes, '设置');
                if (settingsHit) break;
            } finally { safeRecycle(mImg); }
        }
    }
    if (settingsHit && settingsHit.bounds) clickMatch(settingsHit, { maxOffset: 5, clickTime: 65 });
    else clickNormalized(0.905, 0.145, { maxOffset: 5, clickTime: 65 });
    sleep(900);

    var gfxHit = null;
    var inSettings = false;
    var sImg = safeCapture();
    if (sImg) {
        try {
            var sideRes = detectText(sImg, { region: normRegion(0.87, 0.06, 0.13, 0.70), maxSideLen: 640, upscaleForLowRes: true });
            gfxHit = findMatch(sideRes, '画面');
            inSettings = !!(gfxHit || findMatch(sideRes, '基础'));
        } finally { safeRecycle(sImg); }
    }
    if (!inSettings) {
        waitBackToCleanLobby(2);
        return;
    }
    if (gfxHit && gfxHit.bounds) clickMatch(gfxHit, { maxOffset: 5, clickTime: 65 });
    else clickNormalized(0.930, 0.280, { maxOffset: 5, clickTime: 65 });
    sleep(750);

    var inGraphics = false;
    var lowHit = null;
    var gImg = safeCapture();
    if (gImg) {
        try {
            var hdrRes = detectText(gImg, { region: normRegion(0.04, 0.12, 0.55, 0.45), maxSideLen: 640, upscaleForLowRes: true });
            var fpsLabel = findMatch(hdrRes, '帧数设置');
            inGraphics = !!(fpsLabel || findMatch(hdrRes, '画面品质'));
            if (inGraphics) {
                var rowY = (fpsLabel && fpsLabel.bounds) ? clamp(fpsLabel.bounds.bottom / SCREEN.H, 0.30, 0.50) : 0.40;
                var lowRes = detectText(gImg, { region: normRegion(0.04, rowY, 0.26, 0.14), maxSideLen: 640, upscaleForLowRes: true });
                lowHit = findMatch(lowRes, '低', { exact: true });
            }
        } finally { safeRecycle(gImg); }
    }
    if (lowHit && lowHit.bounds) clickMatch(lowHit, { maxOffset: 4, clickTime: 65 });
    else if (inGraphics) clickNormalized(0.098, 0.470, { maxOffset: 4, clickTime: 65 });
    else { waitBackToCleanLobby(2); return; }
    sleep(550);

    var cImg = safeCapture();
    if (cImg) {
        try {
            var cOk = findMatch(detectText(cImg, { region: normRegion(0.25, 0.35, 0.50, 0.40), maxSideLen: 640, upscaleForLowRes: true }), '确定');
            if (cOk) { clickMatch(cOk, { maxOffset: 5, clickTime: 65 }); sleep(400); }
        } finally { safeRecycle(cImg); }
    }
    clickNormalized(0.946, 0.045, { maxOffset: 4, clickTime: 65 });
    sleep(750);
    waitBackToCleanLobby(1);
}

function ensureClassicErangelSoloSquad() {
    if (!CONFIG.STARTUP_SELECT_CLASSIC_ERANGEL_SOLO_SQUAD) return;
    tip('选择经典海岛四人关匹配');

    var entered = false;
    var classicBtn = null;
    for (var ot = 0; ot < 2; ot++) {
        clickNormalized(0.110, 0.190, { maxOffset: 6, clickTime: 65 });
        sleep(950);
        var mImg = safeCapture();
        if (mImg) {
            try {
                if (dismissBlackRoomInfoModalIfAny(mImg)) continue;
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
            } finally { safeRecycle(mImg); }
        }
    }
    if (!entered) {
        log('[SETUP] map selector did not open, returning to lobby');
        waitBackToCleanLobby(1);
        return;
    }

    if (classicBtn && classicBtn.bounds) clickMatch(classicBtn, { maxOffset: 5, clickTime: 65 });
    else clickNormalized(0.115, 0.255, { maxOffset: 5, clickTime: 65 });
    sleep(650);

    // 2x3 网格强制单选「经典海岛」（小黑屋保持匹配不切排位，取消勾选其他主题海岛）
    var mapSlots = [
        { tag: 'r0c0', x0: 0.547, x1: 0.748, y0: 0.080, y1: 0.320 },
        { tag: 'r0c1', x0: 0.753, x1: 0.955, y0: 0.080, y1: 0.320 },
        { tag: 'r1c0', x0: 0.547, x1: 0.748, y0: 0.335, y1: 0.575 },
        { tag: 'r1c1', x0: 0.753, x1: 0.955, y0: 0.335, y1: 0.575 },
        { tag: 'r2c0', x0: 0.547, x1: 0.748, y0: 0.590, y1: 0.830 },
        { tag: 'r2c1', x0: 0.753, x1: 0.955, y0: 0.590, y1: 0.830 }
    ];
    var erangelSlotIdx = 1;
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
        } finally { safeRecycle(mapImg); }
    }
    if (needSelectErangel) {
        var erS = mapSlots[erangelSlotIdx];
        if (erangelHit && erangelHit.bounds) clickMatch(erangelHit, { maxOffset: 6, clickTime: 65 });
        else clickNormalized((erS.x0 + erS.x1) * 0.5, (erS.y0 + erS.y1) * 0.5, { maxOffset: 6, clickTime: 65 });
        log('[SETUP] selected 经典海岛 slot=' + erS.tag + ' prevYellow=' + erPrevYellow.toFixed(3));
        sleep(450);
    }

    var uImg = safeCapture();
    if (uImg) {
        var uncheckList = [];
        try {
            for (var ui = 0; ui < mapSlots.length; ui++) {
                if (ui === erangelSlotIdx) continue;
                var sl = mapSlots[ui];
                var yr = countYellowRatioInRect(uImg, normRegion(sl.x0, sl.y0, 0.042, 0.082));
                if (yr >= 0.10) uncheckList.push({ slot: sl, ratio: yr });
            }
        } finally { safeRecycle(uImg); }
        for (var uk = 0; uk < uncheckList.length && !RUNTIME.exiting; uk++) {
            var uItem = uncheckList[uk];
            clickNormalized((uItem.slot.x0 + uItem.slot.x1) * 0.5, (uItem.slot.y0 + uItem.slot.y1) * 0.5, { maxOffset: 6, clickTime: 65 });
            log('[SETUP] unchecked other map slot=' + uItem.slot.tag + ' yellow=' + uItem.ratio.toFixed(3));
            sleep(400);
        }
    }

    var needSquad4 = false;
    var sqImg = safeCapture();
    if (sqImg) {
        try {
            var sqRes = detectText(sqImg, { region: normRegion(0.76, 0.00, 0.18, 0.10), maxSideLen: 640, upscaleForLowRes: true });
            needSquad4 = !findMatch(sqRes, '四人|4人');
        } finally { safeRecycle(sqImg); }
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
        } finally { safeRecycle(aImg); }
        if (!needToggle) {
            log('[SETUP] auto-match off confirmed (try=' + (at + 1) + ', yellow=' + ratio.toFixed(3) + ')');
            break;
        }
        clickPoint(clickPt.x, clickPt.y, { maxOffset: 2, clickTime: 65 });
        log('[SETUP] toggled auto-match off (try=' + (at + 1) + ', yellow=' + ratio.toFixed(3) + ')');
        sleep(550);
    }

    var cfHit = null;
    var fImg = safeCapture();
    if (fImg) {
        try {
            cfHit = findMatch(detectText(fImg, { region: normRegion(0.80, 0.86, 0.19, 0.13), maxSideLen: 640, upscaleForLowRes: true }), '确定');
        } finally { safeRecycle(fImg); }
    }
    if (cfHit && cfHit.bounds) clickMatch(cfHit, { maxOffset: 5, clickTime: 65 });
    else clickNormalized(0.900, 0.938, { maxOffset: 5, clickTime: 65 });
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
        try { ensureLowestFrameRate(); } catch (e1) { waitBackToCleanLobby(2); }
    }
    if (RUNTIME.exiting) return;
    if (!RUNTIME.mapSetupDone) {
        try { ensureClassicErangelSoloSquad(); } catch (e2) { waitBackToCleanLobby(2); }
    }
}

function handleLobby() {
    finalizeMatchAliveClock();
    runLobbyStartupSetup();
    tip('准备开始小黑屋匹配');
    var img = safeCapture();
    if (!img) {
        sleep(400);
        return STATE.DETECT;
    }
    try {
        if (dismissBlackRoomInfoModalIfAny(img)) return STATE.DETECT;
        var tlRes = detectText(img, { region: normRegion(0.0, 0.0, 0.34, 0.36), maxSideLen: 640, upscaleForLowRes: true });
        if (findMatch(tlRes, '匹配中')) {
            RUNTIME.hasActiveMatch = true;
            return STATE.MATCHING;
        }
        if (!isLobbyScreen(tlRes, img)) return STATE.DETECT;
        var startBtn = findMatch(tlRes, '开始游戏');
        if (startBtn) {
            clickMatch(startBtn, { maxOffset: 8, clickTime: 70 });
            sleep(800);
            return STATE.MATCHING;
        }
        return STATE.DETECT;
    } finally {
        safeRecycle(img);
    }
}

function handleMatching() {
    tip('小黑屋等待匹配');
    var matchStartAt = nowMs();
    var enterAt = matchStartAt;
    var startClicks = 0;
    var missedFrames = 0;
    var inQueue = false;
    var tlRoi = normRegion(0.0, 0.0, 0.34, 0.36);

    while (!RUNTIME.exiting) {
        if (nowMs() - enterAt > 180000) return STATE.DETECT;
        var img = safeCapture();
        if (!img) { sleep(400); continue; }
        var nextState = null;
        var dismissedModal = false;
        try {
            if (dismissBlackRoomInfoModalIfAny(img)) {
                dismissedModal = true;
            } else {
                var tlRes = detectText(img, { region: tlRoi, maxSideLen: 640, upscaleForLowRes: true });
                if (findTopLeftHudMatch(tlRes, '剩余|舱内|小黑屋')) {
                    nextState = STATE.ON_PLANE;
                } else if (findTopLeftHudMatch(tlRes, '人数')) {
                    nextState = STATE.SPAWN_ISLAND;
                } else {
                    var startBtn = findMatch(tlRes, '开始游戏');
                    var matchingBtn = findMatch(tlRes, '匹配中');
                    if (startBtn && !matchingBtn) {
                        inQueue = false;
                        if (!isLobbyScreen(tlRes, img) || startClicks >= 3) {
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
                        if (!inQueue) markProgress();
                        inQueue = true;
                        if (nowMs() - matchStartAt > CONFIG.REMATCH_TIMEOUT_MS) {
                            tip('匹配超时重排');
                            clickMatch(matchingBtn, { maxOffset: 6, clickTime: 70 });
                            sleep(500);
                            var img2 = safeCapture();
                            if (img2) {
                                try {
                                    var s2 = findMatch(detectText(img2, { region: tlRoi, maxSideLen: 640, upscaleForLowRes: true }), '开始游戏');
                                    if (s2) clickMatch(s2, { maxOffset: 8, clickTime: 70 });
                                } finally { safeRecycle(img2); }
                            }
                            matchStartAt = nowMs();
                            inQueue = false;
                            sleep(400);
                        }
                    } else {
                        inQueue = false;
                        missedFrames++;
                        if (missedFrames >= 8) nextState = STATE.DETECT;
                    }
                }
            }
        } finally {
            safeRecycle(img);
        }
        if (dismissedModal) continue;
        if (nextState) return nextState;
        sleep(CONFIG.MATCH_POLL_MS);
    }
    return STATE.DETECT;
}

function handleSpawnIsland() {
    tip('出生岛等待登机');
    RUNTIME.hasActiveMatch = true;
    markProgress();
    var enterAt = nowMs();
    var tlRoi = normRegion(0.0, 0.0, 0.34, 0.30);
    var botRoi = normRegion(0.35, 0.85, 0.65, 0.15);

    if (!CALIB.joystick) calibrateJoystickOnSpawn();

    var lastMicroMoveAt = nowMs();
    while (!RUNTIME.exiting) {
        if (nowMs() - enterAt > 120000) return STATE.DETECT;
        var img = safeCapture();
        if (!img) { sleep(500); continue; }
        var nextState = null;
        var dismissedModal = false;
        try {
            if (dismissBlackRoomInfoModalIfAny(img)) {
                dismissedModal = true;
            } else {
                var tlRes = detectText(img, { region: tlRoi, maxSideLen: 640, upscaleForLowRes: true });
                if (findTopLeftHudMatch(tlRes, '剩余|舱内|小黑屋')) {
                    nextState = STATE.ON_PLANE;
                } else if (isLobbyScreen(tlRes, img)) {
                    nextState = STATE.LOBBY;
                } else if (!findMatch(tlRes, '人数')) {
                    var botRes = detectText(img, { region: botRoi, maxSideLen: 640, upscaleForLowRes: true });
                    if (findMatch(botRes, '继续|返回大厅|退出观战')) nextState = STATE.SETTLEMENT;
                }
            }
        } finally {
            safeRecycle(img);
        }
        if (dismissedModal) continue;
        if (nextState) return nextState;

        if (nowMs() - lastMicroMoveAt >= 9000) {
            lastMicroMoveAt = nowMs();
            pushJoystickForDuration(1200, randRange(-40, 40), false);
        }
        sleep(CONFIG.SPAWN_POLL_MS);
    }
    return STATE.DETECT;
}

function handleOnPlane() {
    tip('上飞机，准备中段跳伞入陆');
    RUNTIME.hasActiveMatch = true;
    startMatchAliveClockIfNeeded();
    markProgress();

    var waitAfterLeaveMs = randInt(CONFIG.PLANE_JUMP_DELAY_MIN_MS, CONFIG.PLANE_JUMP_DELAY_MAX_MS);
    var hardCap = nowMs() + 75000;
    var firstLeaveAt = 0;
    var airborneStreak = 0;
    var pollIdx = 0;
    var lastTipAt = 0;

    while (!RUNTIME.exiting && nowMs() < hardCap) {
        var img = safeCapture();
        if (!img) { sleep(250); continue; }
        var done = false;
        var dismissedModal = false;
        try {
            if (dismissBlackRoomInfoModalIfAny(img)) {
                dismissedModal = true;
            } else {
                var leaveHit = findLeaveButton(img);
                if (leaveHit) {
                    airborneStreak = 0;
                    if (firstLeaveAt === 0) {
                        firstLeaveAt = nowMs();
                        lastTipAt = firstLeaveAt;
                        hardCap = Math.max(hardCap, firstLeaveAt + waitAfterLeaveMs + 12000);
                        log('[PLANE] LEAVE appeared, waiting ' + (waitAfterLeaveMs / 1000.0).toFixed(1) + 's for inland drop');
                        tip('等机 ' + (waitAfterLeaveMs / 1000.0).toFixed(1) + 's 后跳陆地');
                    } else if (nowMs() - lastTipAt >= 2000) {
                        var rem = Math.max(0, waitAfterLeaveMs - (nowMs() - firstLeaveAt));
                        if (rem > 0) {
                            lastTipAt = nowMs();
                            tip('等机 ' + (rem / 1000.0).toFixed(1) + 's 后跳陆地');
                        }
                    }
                    if (nowMs() - firstLeaveAt >= waitAfterLeaveMs) {
                        clickMatch(leaveHit, { maxOffset: 8, clickTime: 70 });
                        sleep(240);
                        var cImg = safeCapture();
                        if (cImg) {
                            try {
                                var again = findLeaveButton(cImg);
                                if (again) clickMatch(again, { maxOffset: 6, clickTime: 75 });
                            } finally { safeRecycle(cImg); }
                        }
                        log('[PLANE] clicked LEAVE for inland drop');
                        done = true;
                    }
                } else if (firstLeaveAt === 0 && (pollIdx % 4) === 2) {
                    var followHit = findCancelFollowButton(img);
                    if (followHit) {
                        tip('取消跟随队友');
                        clickMatch(followHit, { maxOffset: 6, clickTime: 70 });
                        sleep(300);
                    }
                } else if ((pollIdx % 2) === 1) {
                    if (hasPositiveAirborneHud(img)) {
                        airborneStreak++;
                        if (airborneStreak >= 2) done = true;
                    } else {
                        airborneStreak = 0;
                    }
                }
            }
        } finally {
            safeRecycle(img);
        }
        if (dismissedModal) continue;
        if (done) break;
        pollIdx++;
        sleep(250);
    }
    return STATE.FLYING;
}

function handleFlying() {
    tip('跳伞平飞分散落点');
    startMatchAliveClockIfNeeded();
    markProgress();
    sleep(CONFIG.EXIT_PLANE_ANIM_WAIT_MS);

    // 温和随机偏转方向避开航线正下方热区，抬头平飞远离交火中心
    var sideSign = Math.random() < 0.5 ? -1 : 1;
    swipeCameraHorizontal(sideSign * SCREEN.W * randRange(0.08, 0.18));
    sleep(160);
    lookUp();

    var flyStartAt = nowMs();
    var landedStreak = 0;
    var tlRoi = normRegion(0.0, 0.0, 0.34, 0.25);
    var botRoi = normRegion(0.35, 0.85, 0.65, 0.15);

    while (!RUNTIME.exiting) {
        var elapsed = nowMs() - flyStartAt;
        if (elapsed >= CONFIG.FLY_MAX_MS) {
            log('[FLY] max flight duration reached -> SURVIVING');
            return STATE.SURVIVING;
        }

        // 持续前飞滑翔（分段手势便于随时响应落地与结算）
        pushJoystickForDuration(2400, randRange(-10, 10), true);

        var img = safeCapture();
        if (!img) { sleep(400); continue; }
        var nextState = null;
        var dismissedModal = false;
        try {
            if (dismissBlackRoomInfoModalIfAny(img)) {
                dismissedModal = true;
            } else {
                var wRes = detectWaterButtons(img);
                if (wRes.diveHit || wRes.floatHit) {
                    log('[FLY] landed in water, switching to SURVIVING swim-back');
                    nextState = STATE.SURVIVING;
                } else {
                    var botRes = detectText(img, { region: botRoi, maxSideLen: 640, upscaleForLowRes: true });
                    if (findMatch(botRes, '继续|分享名次|退出观战|返回大厅')) {
                        nextState = STATE.SETTLEMENT;
                    } else if (elapsed >= CONFIG.FLY_LAND_CHECK_AFTER_MS) {
                        if (hasPositiveAirborneHud(img)) {
                            landedStreak = 0;
                        } else {
                            var tlRes = detectText(img, { region: tlRoi, maxSideLen: 640, upscaleForLowRes: true });
                            if (findTopLeftHudMatch(tlRes, '剩余|小黑屋')) {
                                landedStreak++;
                                if (landedStreak >= 2) {
                                    log('[FLY] landed safely in ' + (elapsed / 1000.0).toFixed(1) + 's -> SURVIVING');
                                    nextState = STATE.SURVIVING;
                                }
                            } else if (isLobbyScreen(tlRes, img)) {
                                nextState = STATE.LOBBY;
                            }
                        }
                    }
                }
            }
        } finally {
            safeRecycle(img);
        }
        if (dismissedModal) continue;
        if (nextState) return nextState;
        sleep(300);
    }
    return STATE.DETECT;
}

function handleSurviving() {
    RUNTIME.hasActiveMatch = true;
    startMatchAliveClockIfNeeded();
    markProgress();
    tip('局内活跃移动刷时长');

    var jc = getJoystickCoords();
    var tlRoi = normRegion(0.0, 0.0, 0.34, 0.25);
    var botRoi = normRegion(0.35, 0.85, 0.65, 0.15);
    var missingHudStreak = 0;
    var cycleIdx = 0;
    var lastTurnSign = Math.random() < 0.5 ? 1 : -1;

    while (!RUNTIME.exiting) {
        cycleIdx++;
        var img = safeCapture();
        if (!img) { sleep(500); continue; }

        var nextState = null;
        var inWater = false;
        var dismissedModal = false;
        try {
            maybeKeepOcrAlive(img);

            if (dismissBlackRoomInfoModalIfAny(img)) {
                markProgress();
                dismissedModal = true;
            } else {
                // 1. 优先检查淘汰/结算/分享覆盖页
                var botRes = detectText(img, { region: botRoi, maxSideLen: 640, upscaleForLowRes: true });
                if (findMatch(botRes, '返回大厅|退出观战|继续|分享名次')) {
                    log('[SURVIVE] settlement detected after ' + formatMinutes(nowMs() - STATS.currentMatchStartMs));
                    nextState = STATE.SETTLEMENT;
                } else if (findMatch(botRes, SHARE_KEYWORDS)) {
                    dismissShareRankingOverlay(img);
                    nextState = STATE.SETTLEMENT;
                } else {
                    // 2. 检查左上对局 HUD 仍在
                    var tlRes = detectText(img, { region: tlRoi, maxSideLen: 640, upscaleForLowRes: true });
                    if (isLobbyScreen(tlRes, img)) {
                        finalizeMatchAliveClock();
                        nextState = STATE.LOBBY;
                    } else if (findTopLeftHudMatch(tlRes, '剩余|小黑屋')) {
                        missingHudStreak = 0;
                        markProgress();
                        var wRes = detectWaterButtons(img);
                        if (wRes.diveHit || wRes.floatHit) {
                            inWater = true;
                        }
                    } else {
                        missingHudStreak++;
                        if (missingHudStreak >= 3) {
                            log('[SURVIVE] in-match HUD absent x3 -> DETECT');
                            nextState = STATE.DETECT;
                        }
                    }
                }
            }
        } finally {
            safeRecycle(img);
        }

        if (dismissedModal) continue;
        if (nextState) return nextState;

        // 3. 若意外进水：严禁下潜！大角度调头并持续前游回到岸上
        if (inWater) {
            tip('检测到水域，调头游回岸边');
            log('[SURVIVE] water detected, turning around to swim back');
            swipeCameraHorizontal(lastTurnSign * SCREEN.W * 0.26);
            sleep(180);
            lookUp();
            pushJoystickForDuration(4800, 0, true);
            sleep(300);
            continue;
        }

        // 4. 活跃防挂机动作组合（移动 + 定期转向防卡墙 + 间歇跳跃翻越障碍 + 偶尔蹲起）
        tip('活跃移动刷时长 (第' + cycleIdx + '轮)');
        if ((cycleIdx % 2) === 0) {
            // 周期换向：70% 小幅转向，30% 大幅换向脱离围墙/房屋死角
            if (Math.random() < 0.30) {
                lastTurnSign = -lastTurnSign;
                swipeCameraHorizontal(lastTurnSign * SCREEN.W * randRange(0.16, 0.28));
            } else {
                swipeCameraHorizontal(lastTurnSign * SCREEN.W * randRange(0.05, 0.14));
            }
            sleep(randInt(140, 280));
        }

        var moveDur = randInt(CONFIG.SURVIVE_MOVE_MIN_MS, CONFIG.SURVIVE_MOVE_MAX_MS);
        var moveAngle = randRange(-32, 32);
        var useSprint = (cycleIdx % 3) !== 0;
        pushJoystickForDuration(moveDur, moveAngle, useSprint);

        // 每 2 轮点一次右侧跳跃按钮（约 0.935, 0.72），自动翻越矮墙/障碍并增加动作多样性
        if ((cycleIdx % 2) === 1) {
            sleep(randInt(120, 260));
            clickNormalized(0.935, 0.720, { maxOffset: 8, clickTime: 65 });
        } else if ((cycleIdx % 6) === 0) {
            // 偶尔蹲下再起立，解除可能残留的冲刺锁定
            sleep(randInt(150, 300));
            clickNormalized(0.840, 0.910, { maxOffset: 8, clickTime: 65 });
            sleep(randInt(450, 850));
            clickNormalized(0.840, 0.910, { maxOffset: 8, clickTime: 65 });
            unlockSprintIfNeeded(jc);
        }

        sleep(randInt(CONFIG.SURVIVE_PAUSE_MIN_MS, CONFIG.SURVIVE_PAUSE_MAX_MS));
    }
    return STATE.DETECT;
}

function handleSettlement() {
    finalizeMatchAliveClock();
    tip('结算回大厅，准备下一局');
    var settleStartAt = nowMs();
    var botRoi = normRegion(0.35, 0.85, 0.65, 0.15);
    var tlRoi = normRegion(0.0, 0.0, 0.34, 0.36);
    var popupRoi = normRegion(0.22, 0.28, 0.56, 0.52);
    var idleTicks = 0;
    var sawRealSettlement = false;

    while (!RUNTIME.exiting) {
        var settleElapsed = nowMs() - settleStartAt;
        var settleLimit = sawRealSettlement ? 90000 : 35000;
        if (settleElapsed > settleLimit) {
            if (!sawRealSettlement) {
                RUNTIME.settlementNoProgressRounds++;
                if (RUNTIME.settlementNoProgressRounds >= 2) {
                    RUNTIME.settlementNoProgressRounds = 0;
                    recoverStuckGame('settlement loop without progress');
                }
            }
            return STATE.DETECT;
        }

        var img = safeCapture();
        if (!img) { sleep(300); continue; }
        var nextState = null;
        var clickedBtn = false;
        var dismissedModal = false;
        try {
            if (dismissBlackRoomInfoModalIfAny(img)) {
                dismissedModal = true;
            } else {
                var botRes = detectText(img, { region: botRoi, maxSideLen: 640, upscaleForLowRes: true });
                var btn = findMatch(botRes, '继续') ||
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
                        tip('已回到大厅');
                        nextState = STATE.LOBBY;
                    } else {
                        idleTicks++;
                        if (idleTicks >= 2) {
                            idleTicks = 0;
                            var popRes = detectText(img, { region: popupRoi, maxSideLen: 640, upscaleForLowRes: true });
                            var popBtn = findMatch(popRes, '继续') ||
                                findMatch(popRes, '返回大厅') ||
                                findMatch(popRes, '暂不需要') ||
                                findMatch(popRes, '确定') ||
                                findMatch(popRes, '退出观战');
                            if (popBtn) {
                                tip('结算弹窗: ' + popBtn.label);
                                clickMatch(popBtn, { maxOffset: 8, clickTime: 70 });
                            }
                        }
                    }
                }
            }
        } finally {
            safeRecycle(img);
        }
        if (dismissedModal) continue;
        if (nextState) return nextState;
        sleep(clickedBtn ? 480 : CONFIG.SETTLE_POLL_MS);
    }
    return STATE.DETECT;
}

// ============================================================================
// 10. 主入口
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
    } catch (e) {}
}

function main() {
    stopOtherInstances();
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
                case STATE.DETECT:       state = handleDetect(); break;
                case STATE.LOBBY:        state = handleLobby(); break;
                case STATE.MATCHING:     state = handleMatching(); break;
                case STATE.SPAWN_ISLAND: state = handleSpawnIsland(); break;
                case STATE.ON_PLANE:     state = handleOnPlane(); break;
                case STATE.FLYING:       state = handleFlying(); break;
                case STATE.SURVIVING:    state = handleSurviving(); break;
                case STATE.SETTLEMENT:   state = handleSettlement(); break;
                default:                 state = STATE.DETECT; break;
            }
        } catch (err) {
            if (RUNTIME.exiting) break;
            log('[ERROR] state=' + state + ' err=' + err);
            sleep(1000);
            state = STATE.DETECT;
        }
    }
}

main();
