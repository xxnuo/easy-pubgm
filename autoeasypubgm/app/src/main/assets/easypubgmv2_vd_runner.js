// AutoEasyPubgm Runner: executes the unmodified easypubgmv2.js inside a virtual display scope.
'use strict';

(function () {
    var BRIDGE_HOST = '127.0.0.1';
    var BRIDGE_PORT = 28765;
    var TARGET_SCRIPT_PATH = '__TARGET_SCRIPT_PATH__';

    var origImages = images;
    var origApp = app;
    var origAuto = auto;
    var origFloaty = floaty;
    var origUi = ui;
    var origStorages = storages;
    var origCurrentPackage = currentPackage;
    var CALIB_STORE_NAME = 'easy_pubgm_v2_calib';

    var socket = null;
    var dis = null;
    var dos = null;
    var sockLock = new java.util.concurrent.locks.ReentrantLock();
    var frameBuf = null;
    var frameBufLen = 0;
    var useOfBitmap = true;
    var exited = false;

    var vdId = -1;
    var vdW = 2400;
    var vdH = 1080;
    var touchBackend = 'a11y';
    var lastStatusText = '';

    function clamp(v, lo, hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    function allocBytes(len) {
        return java.lang.reflect.Array.newInstance(java.lang.Byte.TYPE, len);
    }

    function closeSocketQuietly() {
        try { if (dos) dos.close(); } catch (e) {}
        try { if (dis) dis.close(); } catch (e2) {}
        try { if (socket) socket.close(); } catch (e3) {}
        dos = null;
        dis = null;
        socket = null;
    }

    function ensureConnected() {
        if (socket && dos && dis && !socket.isClosed()) return;
        closeSocketQuietly();
        var s = new java.net.Socket();
        s.setTcpNoDelay(true);
        s.setSoTimeout(15000);
        s.connect(new java.net.InetSocketAddress(BRIDGE_HOST, BRIDGE_PORT), 4000);
        socket = s;
        dis = new java.io.DataInputStream(new java.io.BufferedInputStream(s.getInputStream(), 65536));
        dos = new java.io.DataOutputStream(new java.io.BufferedOutputStream(s.getOutputStream(), 16384));
    }

    function sendTextCmd(cmdStr) {
        sockLock.lock();
        try {
            for (var attempt = 0; attempt < 2; attempt++) {
                try {
                    ensureConnected();
                    var bytes = new java.lang.String(cmdStr).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    dos.writeInt(bytes.length);
                    dos.write(bytes);
                    dos.flush();
                    var status = dis.readInt();
                    var bodyLen = dis.readInt();
                    var bodyBytes = allocBytes(Math.max(0, bodyLen));
                    if (bodyLen > 0) dis.readFully(bodyBytes, 0, bodyLen);
                    var body = String(new java.lang.String(bodyBytes, java.nio.charset.StandardCharsets.UTF_8));
                    return { status: status, body: body };
                } catch (e) {
                    closeSocketQuietly();
                    if (attempt === 1 || exited) throw e;
                    sleep(100);
                }
            }
        } finally {
            sockLock.unlock();
        }
        return { status: 1, body: 'DISCONNECTED' };
    }

    function sendLog(msg) {
        try {
            log('[VD-RUNNER] ' + msg);
            if (!exited) {
                sendTextCmd('LOG ' + String(msg).replace(/\r?\n/g, ' '));
            }
        } catch (e) {}
    }

    function sendStatus(txt) {
        var s = String(txt == null ? '' : txt).replace(/\r?\n/g, ' ');
        if (s === lastStatusText) return;
        lastStatusText = s;
        try {
            if (!exited) sendTextCmd('STATUS ' + s);
        } catch (e) {}
    }

    function wrapRgbaToImage(buf, w, h, pixelLen) {
        if (useOfBitmap) {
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
                useOfBitmap = false;
                sendLog('ImageWrapper.ofBitmap unavailable, switching to Mat fallback: ' + e);
            }
        }
        var mat = new org.opencv.core.Mat(h, w, org.opencv.core.CvType.CV_8UC4);
        try {
            mat.put(0, 0, buf);
            return origImages.matToImage(mat);
        } finally {
            mat.release();
        }
    }

    function stopRunner() {
        exited = true;
        closeSocketQuietly();
        exit();
    }

    function waitIfPausedOrStopped() {
        while (!exited) {
            var r = sendTextCmd('STATE');
            if (r.status === 3) {
                stopRunner();
                return false;
            }
            if (r.status === 2) {
                sleep(250);
                continue;
            }
            return true;
        }
        return false;
    }

    function grabFrameFromBridge() {
        while (!exited) {
            sockLock.lock();
            var paused = false;
            var stopped = false;
            var img = null;
            try {
                ensureConnected();
                var cmdBytes = new java.lang.String('FRAME').getBytes(java.nio.charset.StandardCharsets.UTF_8);
                dos.writeInt(cmdBytes.length);
                dos.write(cmdBytes);
                dos.flush();

                var status = dis.readInt();
                var bodyLen = dis.readInt();
                if (status === 3) {
                    stopped = true;
                } else if (status === 2) {
                    if (bodyLen > 0) dis.readFully(allocBytes(bodyLen), 0, bodyLen);
                    paused = true;
                } else if (status !== 0) {
                    if (bodyLen > 0) dis.readFully(allocBytes(bodyLen), 0, bodyLen);
                } else {
                    var w = dis.readInt();
                    var h = dis.readInt();
                    var pixelLen = dis.readInt();
                    if (w <= 0 || h <= 0 || pixelLen !== w * h * 4 || bodyLen !== 12 + pixelLen) {
                        throw new Error('Malformed FRAME header w=' + w + ' h=' + h + ' len=' + pixelLen);
                    }
                    if (!frameBuf || frameBufLen !== pixelLen) {
                        frameBuf = allocBytes(pixelLen);
                        frameBufLen = pixelLen;
                    }
                    dis.readFully(frameBuf, 0, pixelLen);
                    img = wrapRgbaToImage(frameBuf, w, h, pixelLen);
                }
            } catch (e) {
                closeSocketQuietly();
                if (exited) break;
                sleep(300);
            } finally {
                sockLock.unlock();
            }

            if (stopped) {
                stopRunner();
                return null;
            }
            if (paused) {
                sleep(250);
                continue;
            }
            return img;
        }
        return null;
    }

    function a11yDispatchPoints(points, durMs) {
        var svc = origAuto.service;
        if (!svc) {
            throw new Error('无障碍服务未连接 (auto.service == null)');
        }
        var GD = android.accessibilityservice.GestureDescription;
        var Path = android.graphics.Path;
        var CountDownLatch = java.util.concurrent.CountDownLatch;
        var TimeUnit = java.util.concurrent.TimeUnit;

        var path = new Path();
        var x0 = clamp(Math.round(points[0][0]), 1, vdW - 2);
        var y0 = clamp(Math.round(points[0][1]), 1, vdH - 2);
        path.moveTo(x0, y0);
        if (points.length === 1) {
            path.lineTo(clamp(x0 + 1, 1, vdW - 2), y0);
        } else {
            for (var i = 1; i < points.length; i++) {
                var px = clamp(Math.round(points[i][0]), 1, vdW - 2);
                var py = clamp(Math.round(points[i][1]), 1, vdH - 2);
                path.lineTo(px, py);
            }
        }
        var dMs = clamp(Math.round(durMs || 65), 10, 60000);
        var stroke = new GD.StrokeDescription(path, 0, dMs, false);
        var desc = new GD.Builder().setDisplayId(vdId).addStroke(stroke).build();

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
            sendLog('dispatchGesture rejected on displayId=' + vdId);
            return false;
        }
        latch.await(dMs + 2500, TimeUnit.MILLISECONDS);
        return status === 'completed';
    }

    function patchedPress(x, y, durMs) {
        if (!waitIfPausedOrStopped()) return false;
        var tx = clamp(Math.round(x), 1, vdW - 2);
        var ty = clamp(Math.round(y), 1, vdH - 2);
        var d = clamp(Math.round(durMs || 65), 10, 30000);
        if (touchBackend === 'a11y') {
            return a11yDispatchPoints([[tx, ty]], d);
        }
        var r = sendTextCmd('TAP ' + tx + ' ' + ty + ' ' + d);
        if (r.status === 3) {
            stopRunner();
            return false;
        }
        return r.status === 0;
    }

    function patchedGesture(durMs) {
        if (!waitIfPausedOrStopped()) return false;
        var pts = [];
        for (var i = 1; i < arguments.length; i++) {
            var p = arguments[i];
            if (p && p.length >= 2) {
                pts.push([clamp(Math.round(p[0]), 1, vdW - 2), clamp(Math.round(p[1]), 1, vdH - 2)]);
            }
        }
        if (pts.length < 2) return false;
        var d = clamp(Math.round(durMs || 300), 15, 30000);
        if (vdW < 3000 && pts.length === 2 &&
            Math.abs(pts[1][1] - pts[0][1]) <= 2 &&
            Math.abs(pts[1][0] - pts[0][0]) >= 10) {
            var scaledSpeed = Math.max(0.3, vdW * 0.000375);
            d = clamp(Math.round(Math.abs(pts[1][0] - pts[0][0]) / scaledSpeed), 180, 520);
        }
        if (touchBackend === 'a11y') {
            return a11yDispatchPoints(pts, d);
        }
        var parts = ['PATH', d, pts.length];
        for (var j = 0; j < pts.length; j++) {
            parts.push(pts[j][0], pts[j][1]);
        }
        var r = sendTextCmd(parts.join(' '));
        if (r.status === 3) {
            stopRunner();
            return false;
        }
        return r.status === 0;
    }

    function makeDelegate(base, overrides) {
        var obj = {};
        try {
            obj = Object.create(base);
        } catch (e) {
            for (var key in base) {
                obj[key] = base[key];
            }
        }
        for (var k in overrides) {
            if (Object.prototype.hasOwnProperty.call(overrides, k)) {
                obj[k] = overrides[k];
            }
        }
        return obj;
    }

    // 1. Handshake with AutoEasyPubgm bridge
    var helloResp = sendTextCmd('HELLO ' + TARGET_SCRIPT_PATH);
    if (helloResp.status !== 0) {
        toastLog('AutoEasyPubgm 桥接失败: ' + helloResp.body);
        return;
    }
    var hello = JSON.parse(helloResp.body);
    vdId = hello.displayId;
    vdW = hello.width || 2400;
    vdH = hello.height || 1080;
    touchBackend = String(hello.touchBackend || 'a11y').toLowerCase();

    sendLog('connected displayId=' + vdId + ' ' + vdW + 'x' + vdH + ' touch=' + touchBackend);

    if (touchBackend === 'a11y') {
        origAuto.waitFor();
        if (!origAuto.service) {
            sendLog('ERROR: 无障碍服务未开启');
            toastLog('请先开启 AutoJS6 无障碍服务');
            return;
        }
    }

    events.on('exit', function () {
        if (!exited) {
            exited = true;
            try { sendTextCmd('BYE'); } catch (e) {}
            closeSocketQuietly();
        }
    });

    // 2. Build isolated proxy globals passed to unmodified easypubgmv2.js
    var patchedImages = makeDelegate(origImages, {
        requestScreenCapture: function () {
            sendLog('requestScreenCapture() bypassed (virtual display active)');
            return true;
        },
        captureScreen: function () {
            return grabFrameFromBridge();
        },
        pixel: function (img, x, y) {
            return origImages.pixel(img, x, y);
        },
        matToImage: function (mat) {
            return origImages.matToImage(mat);
        },
        initOpenCvIfNeeded: function () {
            if (typeof origImages.initOpenCvIfNeeded === 'function') {
                return origImages.initOpenCvIfNeeded();
            }
        }
    });

    var patchedApp = makeDelegate(origApp, {
        getAppName: function (pkg) {
            return origApp.getAppName(pkg);
        },
        launchPackage: function (pkg) {
            sendLog('suppressed launchPackage(' + pkg + ')');
            return false;
        }
    });

    var patchedCurrentPackage = function () {
        return 'com.tencent.tmgp.pubgmhd';
    };

    var patchedFloaty = {
        rawWindow: function () {
            return {
                statusText: {
                    setText: function (t) {
                        sendStatus(t);
                    }
                },
                setTouchable: function () {},
                setSize: function () {},
                setPosition: function () {},
                close: function () {}
            };
        }
    };

    var patchedUi = makeDelegate(origUi, {
        run: function (fn) {
            try { fn(); } catch (e) {}
        }
    });

    var patchedAuto = (touchBackend === 'a11y')
        ? origAuto
        : {
            waitFor: function () {},
            service: null
        };

    function healCalibrationProfile() {
        try {
            if (!origStorages || typeof origStorages.create !== 'function') return;
            var store = origStorages.create(CALIB_STORE_NAME);
            var key = 'profile_' + vdW + 'x' + vdH;
            var cur = store.get(key, null);
            if (!cur || !cur.camera || !(cur.camera.turnSign < 0)) return;

            var refCandidates = [
                { key: 'profile_3200x1440', w: 3200 },
                { key: 'profile_2400x1080', w: 2400 },
                { key: 'profile_1920x864', w: 1920 }
            ];
            var ref = null;
            for (var i = 0; i < refCandidates.length; i++) {
                var c = refCandidates[i];
                if (c.w <= vdW) continue;
                var rawRef = store.get(c.key, null);
                if (rawRef && rawRef.camera && rawRef.camera.samples >= 10 &&
                    rawRef.camera.turnSign === 1 && rawRef.camera.pxPerDeg > 0) {
                    ref = { w: c.w, camera: rawRef.camera };
                    break;
                }
            }
            var oldTurnSign = cur.camera.turnSign;
            var oldPxPerDeg = cur.camera.pxPerDeg;
            var newPxPerDeg = ref
                ? ref.camera.pxPerDeg * (vdW / ref.w)
                : vdW * 0.00144;
            cur.camera.turnSign = 1;
            cur.camera.samples = 0;
            cur.camera.pxPerDeg = newPxPerDeg;
            store.put(key, cur);
            sendLog('healed poisoned ' + key + ' turnSign=' + oldTurnSign + ' -> +1, pxPerDeg=' +
                oldPxPerDeg + ' -> ' + newPxPerDeg.toFixed(4) +
                (ref ? (' (ref ' + ref.w + 'w)') : ' (default ratio)'));
        } catch (e) {
            sendLog('healCalibrationProfile error: ' + e);
        }
    }

    var patchedStorages = {
        create: function (name) {
            var rawStore = origStorages.create(name);
            if (name !== CALIB_STORE_NAME) return rawStore;
            return {
                get: function (k, defVal) {
                    return arguments.length >= 2 ? rawStore.get(k, defVal) : rawStore.get(k);
                },
                put: function (k, v) {
                    if (v && v.camera && v.camera.turnSign < 0) {
                        sendLog('blocked poisoned turnSign=' + v.camera.turnSign + ' on ' + k + ', clamping to +1');
                        v.camera.turnSign = 1;
                    }
                    return rawStore.put(k, v);
                },
                remove: function (k) {
                    return rawStore.remove(k);
                },
                contains: function (k) {
                    return rawStore.contains(k);
                },
                clear: function () {
                    return rawStore.clear();
                }
            };
        },
        remove: function (name) {
            return origStorages.remove(name);
        }
    };

    healCalibrationProfile();

    // 3. Load and execute unmodified easypubgmv2.js inside sandboxed parameter scope
    if (!files.exists(TARGET_SCRIPT_PATH)) {
        sendLog('ERROR: target script missing: ' + TARGET_SCRIPT_PATH);
        toastLog('找不到脚本: ' + TARGET_SCRIPT_PATH);
        return;
    }

    var src = files.read(TARGET_SCRIPT_PATH);
    sendLog('launching unmodified script (' + src.length + ' chars): ' + TARGET_SCRIPT_PATH);
    sendStatus('[0][-] 运行壳已连接，正在初始化...');

    var runnerFn = new Function(
        'images', 'press', 'gesture', 'app', 'currentPackage', 'floaty', 'ui', 'auto', 'storages',
        src
    );
    runnerFn(
        patchedImages,
        patchedPress,
        patchedGesture,
        patchedApp,
        patchedCurrentPackage,
        patchedFloaty,
        patchedUi,
        patchedAuto,
        patchedStorages
    );
})();
