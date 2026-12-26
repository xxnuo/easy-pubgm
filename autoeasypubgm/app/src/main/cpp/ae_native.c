#define _GNU_SOURCE

#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <limits.h>
#include <linux/input.h>
#include <linux/uinput.h>
#include <sched.h>
#include <stdint.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/resource.h>
#include <sys/syscall.h>
#include <unistd.h>

JNIEXPORT jint JNICALL
Java_com_easypubgm_autoeasypubgm_daemon_NativeSys_nativeSetAffinity(
        JNIEnv *env, jclass clazz, jint tid, jlong cpuMask) {
    (void)env;
    (void)clazz;
    cpu_set_t set;
    CPU_ZERO(&set);
    uint64_t mask = (uint64_t)cpuMask;
    for (int i = 0; i < 63 && i < CPU_SETSIZE; i++) {
        if ((mask & (1ULL << i)) != 0) {
            CPU_SET(i, &set);
        }
    }
    if (sched_setaffinity((pid_t)tid, sizeof(set), &set) != 0) {
        return -errno;
    }
    return 0;
}

JNIEXPORT jlong JNICALL
Java_com_easypubgm_autoeasypubgm_daemon_NativeSys_nativeGetAffinity(
        JNIEnv *env, jclass clazz, jint tid) {
    (void)env;
    (void)clazz;
    cpu_set_t set;
    CPU_ZERO(&set);
    if (sched_getaffinity((pid_t)tid, sizeof(set), &set) != 0) {
        return (jlong)(-errno);
    }
    uint64_t mask = 0;
    for (int i = 0; i < 63 && i < CPU_SETSIZE; i++) {
        if (CPU_ISSET(i, &set)) {
            mask |= (1ULL << i);
        }
    }
    return (jlong)mask;
}

JNIEXPORT jint JNICALL
Java_com_easypubgm_autoeasypubgm_daemon_NativeSys_nativeSetPriority(
        JNIEnv *env, jclass clazz, jint tid, jint niceVal) {
    (void)env;
    (void)clazz;
    if (setpriority(PRIO_PROCESS, (id_t)tid, (int)niceVal) != 0) {
        return -errno;
    }
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_easypubgm_autoeasypubgm_daemon_NativeSys_nativeGetPriority(
        JNIEnv *env, jclass clazz, jint tid) {
    (void)env;
    (void)clazz;
    errno = 0;
    int p = getpriority(PRIO_PROCESS, (id_t)tid);
    if (p == -1 && errno != 0) {
        return INT32_MIN;
    }
    return p;
}

JNIEXPORT jint JNICALL
Java_com_easypubgm_autoeasypubgm_daemon_NativeSys_nativeSetIoPriority(
        JNIEnv *env, jclass clazz, jint which, jint who, jint ioprioClass, jint ioprioData) {
    (void)env;
    (void)clazz;
    int ioprio = (((int)ioprioClass) << 13) | (((int)ioprioData) & 0x1fff);
    if (syscall(SYS_ioprio_set, (int)which, (int)who, ioprio) != 0) {
        return -errno;
    }
    return 0;
}

static int uinput_set_abs(int fd, uint16_t code, int32_t min_val, int32_t max_val) {
    if (ioctl(fd, UI_SET_ABSBIT, (unsigned long)code) < 0) {
        return -errno;
    }
    struct uinput_abs_setup abs_setup;
    memset(&abs_setup, 0, sizeof(abs_setup));
    abs_setup.code = code;
    abs_setup.absinfo.minimum = min_val;
    abs_setup.absinfo.maximum = max_val;
    abs_setup.absinfo.resolution = 0;
    if (ioctl(fd, UI_ABS_SETUP, &abs_setup) < 0) {
        return -errno;
    }
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_easypubgm_autoeasypubgm_daemon_NativeSys_nativeUinputOpen(
        JNIEnv *env, jclass clazz, jstring jName, jstring jPhys, jint width, jint height) {
    (void)clazz;
    if (width <= 1 || height <= 1) {
        return -EINVAL;
    }
    int fd = open("/dev/uinput", O_WRONLY | O_NONBLOCK);
    if (fd < 0) {
        return -errno;
    }

    int err = 0;
    if (ioctl(fd, UI_SET_EVBIT, EV_SYN) < 0 ||
        ioctl(fd, UI_SET_EVBIT, EV_KEY) < 0 ||
        ioctl(fd, UI_SET_EVBIT, EV_ABS) < 0 ||
        ioctl(fd, UI_SET_KEYBIT, BTN_TOUCH) < 0 ||
        ioctl(fd, UI_SET_KEYBIT, KEY_BACK) < 0 ||
        ioctl(fd, UI_SET_PROPBIT, INPUT_PROP_DIRECT) < 0) {
        err = -errno;
        close(fd);
        return err;
    }

    if ((err = uinput_set_abs(fd, ABS_MT_SLOT, 0, 9)) < 0 ||
        (err = uinput_set_abs(fd, ABS_MT_TRACKING_ID, 0, 65535)) < 0 ||
        (err = uinput_set_abs(fd, ABS_MT_POSITION_X, 0, width - 1)) < 0 ||
        (err = uinput_set_abs(fd, ABS_MT_POSITION_Y, 0, height - 1)) < 0 ||
        (err = uinput_set_abs(fd, ABS_MT_TOUCH_MAJOR, 0, 255)) < 0 ||
        (err = uinput_set_abs(fd, ABS_MT_PRESSURE, 0, 255)) < 0) {
        close(fd);
        return err;
    }

    if (jPhys != NULL) {
        const char *phys = (*env)->GetStringUTFChars(env, jPhys, NULL);
        if (phys != NULL) {
            if (ioctl(fd, UI_SET_PHYS, phys) < 0) {
                err = -errno;
                (*env)->ReleaseStringUTFChars(env, jPhys, phys);
                close(fd);
                return err;
            }
            (*env)->ReleaseStringUTFChars(env, jPhys, phys);
        }
    }

    struct uinput_setup usetup;
    memset(&usetup, 0, sizeof(usetup));
    usetup.id.bustype = BUS_USB;
    usetup.id.vendor = 0x04f3;
    usetup.id.product = 0x2a01;
    usetup.id.version = 0x0111;

    const char *name = (jName != NULL) ? (*env)->GetStringUTFChars(env, jName, NULL) : NULL;
    if (name != NULL) {
        strncpy(usetup.name, name, UINPUT_MAX_NAME_SIZE - 1);
        (*env)->ReleaseStringUTFChars(env, jName, name);
    } else {
        strncpy(usetup.name, "hdmi_touchscreen", UINPUT_MAX_NAME_SIZE - 1);
    }

    if (ioctl(fd, UI_DEV_SETUP, &usetup) < 0 || ioctl(fd, UI_DEV_CREATE) < 0) {
        err = -errno;
        close(fd);
        return err;
    }
    return fd;
}

JNIEXPORT jint JNICALL
Java_com_easypubgm_autoeasypubgm_daemon_NativeSys_nativeUinputSyncFrame(
        JNIEnv *env, jclass clazz, jint fd,
        jintArray jSlots, jintArray jTrackingIds,
        jintArray jXs, jintArray jYs,
        jintArray jMajors, jintArray jPressures,
        jint count, jint btnTouch) {
    (void)clazz;
    if (fd < 0) return -EBADF;
    if (count < 0 || count > 10) return -EINVAL;

    // Max 6 events per slot + 1 BTN_TOUCH + 1 SYN_REPORT = 62 events
    struct input_event evs[64];
    int n = 0;

    if (count > 0) {
        jint slots[10];
        jint tids[10];
        jint xs[10];
        jint ys[10];
        jint majors[10];
        jint pressures[10];
        (*env)->GetIntArrayRegion(env, jSlots, 0, count, slots);
        (*env)->GetIntArrayRegion(env, jTrackingIds, 0, count, tids);
        (*env)->GetIntArrayRegion(env, jXs, 0, count, xs);
        (*env)->GetIntArrayRegion(env, jYs, 0, count, ys);
        (*env)->GetIntArrayRegion(env, jMajors, 0, count, majors);
        (*env)->GetIntArrayRegion(env, jPressures, 0, count, pressures);
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
            return -EFAULT;
        }

        for (int i = 0; i < count; i++) {
            memset(&evs[n], 0, sizeof(struct input_event));
            evs[n].type = EV_ABS;
            evs[n].code = ABS_MT_SLOT;
            evs[n].value = slots[i];
            n++;

            memset(&evs[n], 0, sizeof(struct input_event));
            evs[n].type = EV_ABS;
            evs[n].code = ABS_MT_TRACKING_ID;
            evs[n].value = tids[i];
            n++;

            if (tids[i] >= 0) {
                memset(&evs[n], 0, sizeof(struct input_event));
                evs[n].type = EV_ABS;
                evs[n].code = ABS_MT_POSITION_X;
                evs[n].value = xs[i];
                n++;

                memset(&evs[n], 0, sizeof(struct input_event));
                evs[n].type = EV_ABS;
                evs[n].code = ABS_MT_POSITION_Y;
                evs[n].value = ys[i];
                n++;

                memset(&evs[n], 0, sizeof(struct input_event));
                evs[n].type = EV_ABS;
                evs[n].code = ABS_MT_TOUCH_MAJOR;
                evs[n].value = majors[i];
                n++;

                memset(&evs[n], 0, sizeof(struct input_event));
                evs[n].type = EV_ABS;
                evs[n].code = ABS_MT_PRESSURE;
                evs[n].value = pressures[i];
                n++;
            }
        }
    }

    if (btnTouch >= 0) {
        memset(&evs[n], 0, sizeof(struct input_event));
        evs[n].type = EV_KEY;
        evs[n].code = BTN_TOUCH;
        evs[n].value = btnTouch ? 1 : 0;
        n++;
    }

    memset(&evs[n], 0, sizeof(struct input_event));
    evs[n].type = EV_SYN;
    evs[n].code = SYN_REPORT;
    evs[n].value = 0;
    n++;

    ssize_t bytes = (ssize_t)((size_t)n * sizeof(struct input_event));
    ssize_t written = write(fd, evs, (size_t)bytes);
    if (written != bytes) {
        return written < 0 ? -errno : -EIO;
    }
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_easypubgm_autoeasypubgm_daemon_NativeSys_nativeUinputSendKey(
        JNIEnv *env, jclass clazz, jint fd, jint linuxKeyCode, jint value) {
    (void)env;
    (void)clazz;
    if (fd < 0) return -EBADF;
    struct input_event evs[2];
    memset(evs, 0, sizeof(evs));
    evs[0].type = EV_KEY;
    evs[0].code = (uint16_t)linuxKeyCode;
    evs[0].value = value ? 1 : 0;
    evs[1].type = EV_SYN;
    evs[1].code = SYN_REPORT;
    evs[1].value = 0;
    ssize_t written = write(fd, evs, sizeof(evs));
    if (written != (ssize_t)sizeof(evs)) {
        return written < 0 ? -errno : -EIO;
    }
    return 0;
}

JNIEXPORT void JNICALL
Java_com_easypubgm_autoeasypubgm_daemon_NativeSys_nativeUinputClose(
        JNIEnv *env, jclass clazz, jint fd) {
    (void)env;
    (void)clazz;
    if (fd < 0) return;
    ioctl(fd, UI_DEV_DESTROY);
    close(fd);
}
