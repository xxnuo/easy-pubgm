#define _GNU_SOURCE

#include <errno.h>
#include <jni.h>
#include <limits.h>
#include <sched.h>
#include <stdint.h>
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
