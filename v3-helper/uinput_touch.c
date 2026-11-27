#define _POSIX_C_SOURCE 200809L

#include <errno.h>
#include <fcntl.h>
#include <linux/input.h>
#include <linux/uinput.h>
#include <math.h>
#include <signal.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <time.h>
#include <unistd.h>

#define MAX_SLOTS 10
#define SWIPE_FRAME_MS 14

static volatile sig_atomic_t g_stop = 0;

static int g_fd = -1;
static int g_width = 1600;
static int g_height = 720;

static bool g_slot_active[MAX_SLOTS];
static int g_slot_x[MAX_SLOTS];
static int g_slot_y[MAX_SLOTS];
static int g_active_count = 0;
static int g_next_tid = 1;
static uint32_t g_rng_state = 0x9e3779b9u;

static void handle_signal(int sig) {
    (void)sig;
    g_stop = 1;
}

static uint32_t rng_next(void) {
    uint32_t x = g_rng_state;
    x ^= x << 13;
    x ^= x >> 17;
    x ^= x << 5;
    g_rng_state = x ? x : 0x6d2b79f5u;
    return g_rng_state;
}

static int rng_range(int lo, int hi) {
    if (hi <= lo) return lo;
    return lo + (int)(rng_next() % (uint32_t)(hi - lo + 1));
}

static int clamp_int(int v, int lo, int hi) {
    if (v < lo) return lo;
    if (v > hi) return hi;
    return v;
}

static int alloc_tid(void) {
    int tid = g_next_tid++;
    if (g_next_tid > 65535) {
        g_next_tid = 1;
    }
    return tid;
}

static long long now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (long long)ts.tv_sec * 1000LL + (long long)(ts.tv_nsec / 1000000L);
}

static void sleep_ms_interruptible(int ms) {
    if (ms <= 0 || g_stop) return;
    long long target = now_ms() + (long long)ms;
    while (!g_stop) {
        long long rem = target - now_ms();
        if (rem <= 0) break;
        long long chunk = rem > 20 ? 20 : rem;
        struct timespec req;
        req.tv_sec = chunk / 1000;
        req.tv_nsec = (chunk % 1000) * 1000000L;
        nanosleep(&req, NULL);
    }
}

static int emit(uint16_t type, uint16_t code, int32_t val) {
    struct input_event ie;
    memset(&ie, 0, sizeof(ie));
    ie.type = type;
    ie.code = code;
    ie.value = val;

    const uint8_t *p = (const uint8_t *)&ie;
    size_t left = sizeof(ie);
    while (left > 0) {
        ssize_t n = write(g_fd, p, left);
        if (n < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN) {
                struct timespec ts = {0, 200000};
                nanosleep(&ts, NULL);
                continue;
            }
            return -1;
        }
        p += n;
        left -= (size_t)n;
    }
    return 0;
}

static int setup_abs(int fd, int code, int min_v, int max_v) {
    struct uinput_abs_setup abs_setup;
    memset(&abs_setup, 0, sizeof(abs_setup));
    abs_setup.code = (uint16_t)code;
    abs_setup.absinfo.minimum = min_v;
    abs_setup.absinfo.maximum = max_v;
    if (ioctl(fd, UI_ABS_SETUP, &abs_setup) < 0) {
        perror("UI_ABS_SETUP");
        return -1;
    }
    return 0;
}

static int pick_free_slot(void) {
    for (int i = 0; i < MAX_SLOTS; i++) {
        if (!g_slot_active[i]) return i;
    }
    return MAX_SLOTS - 1;
}

static void slot_down(int slot, int x, int y) {
    if (slot < 0 || slot >= MAX_SLOTS) return;
    x = clamp_int(x, 0, g_width - 1);
    y = clamp_int(y, 0, g_height - 1);

    int major = rng_range(11, 18);
    int pressure = rng_range(58, 84);
    bool was_empty = (g_active_count == 0);

    emit(EV_ABS, ABS_MT_SLOT, slot);
    if (!g_slot_active[slot]) {
        g_slot_active[slot] = true;
        g_active_count++;
        emit(EV_ABS, ABS_MT_TRACKING_ID, alloc_tid());
    }
    g_slot_x[slot] = x;
    g_slot_y[slot] = y;
    emit(EV_ABS, ABS_MT_POSITION_X, x);
    emit(EV_ABS, ABS_MT_POSITION_Y, y);
    emit(EV_ABS, ABS_MT_TOUCH_MAJOR, major);
    emit(EV_ABS, ABS_MT_PRESSURE, pressure);
    if (was_empty) {
        emit(EV_KEY, BTN_TOUCH, 1);
    }
    emit(EV_SYN, SYN_REPORT, 0);
}

static void slot_move(int slot, int x, int y) {
    if (slot < 0 || slot >= MAX_SLOTS) return;
    if (!g_slot_active[slot]) {
        slot_down(slot, x, y);
        return;
    }
    x = clamp_int(x, 0, g_width - 1);
    y = clamp_int(y, 0, g_height - 1);
    g_slot_x[slot] = x;
    g_slot_y[slot] = y;

    int major = rng_range(10, 19);
    int pressure = rng_range(54, 86);

    emit(EV_ABS, ABS_MT_SLOT, slot);
    emit(EV_ABS, ABS_MT_POSITION_X, x);
    emit(EV_ABS, ABS_MT_POSITION_Y, y);
    emit(EV_ABS, ABS_MT_TOUCH_MAJOR, major);
    emit(EV_ABS, ABS_MT_PRESSURE, pressure);
    emit(EV_SYN, SYN_REPORT, 0);
}

static void slot_up(int slot) {
    if (slot < 0 || slot >= MAX_SLOTS) return;
    if (!g_slot_active[slot]) return;

    g_slot_active[slot] = false;
    if (g_active_count > 0) g_active_count--;

    emit(EV_ABS, ABS_MT_SLOT, slot);
    emit(EV_ABS, ABS_MT_TRACKING_ID, -1);
    if (g_active_count == 0) {
        emit(EV_KEY, BTN_TOUCH, 0);
    }
    emit(EV_SYN, SYN_REPORT, 0);
}

static void release_all_slots(void) {
    if (g_fd < 0) return;
    bool released_any = false;
    for (int i = 0; i < MAX_SLOTS; i++) {
        if (g_slot_active[i]) {
            g_slot_active[i] = false;
            emit(EV_ABS, ABS_MT_SLOT, i);
            emit(EV_ABS, ABS_MT_TRACKING_ID, -1);
            released_any = true;
        }
    }
    g_active_count = 0;
    if (released_any) {
        emit(EV_KEY, BTN_TOUCH, 0);
        emit(EV_SYN, SYN_REPORT, 0);
    }
}

static void do_tap(int x, int y, int dur_ms) {
    if (dur_ms < 0) dur_ms = 0;
    if (dur_ms > 30000) dur_ms = 30000;
    int slot = pick_free_slot();
    slot_down(slot, x, y);
    sleep_ms_interruptible(dur_ms);
    slot_up(slot);
}

static void do_swipe(int x1, int y1, int x2, int y2, int dur_ms) {
    if (dur_ms < SWIPE_FRAME_MS) dur_ms = SWIPE_FRAME_MS;
    if (dur_ms > 30000) dur_ms = 30000;

    int slot = pick_free_slot();
    int steps = (dur_ms + SWIPE_FRAME_MS / 2) / SWIPE_FRAME_MS;
    if (steps < 2) steps = 2;

    long long t_start = now_ms();
    slot_down(slot, x1, y1);

    for (int i = 1; i <= steps && !g_stop; i++) {
        long long target = t_start + ((long long)dur_ms * i) / steps;
        long long wait = target - now_ms();
        if (wait > 0) {
            sleep_ms_interruptible((int)wait);
        }
        if (g_stop) break;
        double frac = (double)i / (double)steps;
        int cx = (int)llround((double)x1 + ((double)x2 - (double)x1) * frac);
        int cy = (int)llround((double)y1 + ((double)y2 - (double)y1) * frac);
        slot_move(slot, cx, cy);
    }
    slot_up(slot);
}

static void setup_signals(void) {
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = handle_signal;
    sigemptyset(&sa.sa_mask);
    sa.sa_flags = 0; // Do not set SA_RESTART so blocking reads exit cleanly.
    sigaction(SIGINT, &sa, NULL);
    sigaction(SIGTERM, &sa, NULL);
    sigaction(SIGHUP, &sa, NULL);
    signal(SIGPIPE, SIG_IGN);
}

static int init_uinput(const char *phys, int w, int h, const char *dev_name) {
    int fd = open("/dev/uinput", O_WRONLY | O_NONBLOCK);
    if (fd < 0) {
        perror("open /dev/uinput");
        return -1;
    }

    if (ioctl(fd, UI_SET_EVBIT, EV_KEY) < 0 ||
        ioctl(fd, UI_SET_KEYBIT, BTN_TOUCH) < 0 ||
        ioctl(fd, UI_SET_EVBIT, EV_ABS) < 0 ||
        ioctl(fd, UI_SET_ABSBIT, ABS_MT_SLOT) < 0 ||
        ioctl(fd, UI_SET_ABSBIT, ABS_MT_TRACKING_ID) < 0 ||
        ioctl(fd, UI_SET_ABSBIT, ABS_MT_POSITION_X) < 0 ||
        ioctl(fd, UI_SET_ABSBIT, ABS_MT_POSITION_Y) < 0 ||
        ioctl(fd, UI_SET_ABSBIT, ABS_MT_TOUCH_MAJOR) < 0 ||
        ioctl(fd, UI_SET_ABSBIT, ABS_MT_PRESSURE) < 0 ||
        ioctl(fd, UI_SET_PROPBIT, INPUT_PROP_DIRECT) < 0) {
        perror("uinput capability ioctl");
        close(fd);
        return -1;
    }

    if (ioctl(fd, UI_SET_PHYS, phys) < 0) {
        perror("UI_SET_PHYS");
        close(fd);
        return -1;
    }

    if (setup_abs(fd, ABS_MT_SLOT, 0, MAX_SLOTS - 1) < 0 ||
        setup_abs(fd, ABS_MT_TRACKING_ID, 0, 65535) < 0 ||
        setup_abs(fd, ABS_MT_POSITION_X, 0, w - 1) < 0 ||
        setup_abs(fd, ABS_MT_POSITION_Y, 0, h - 1) < 0 ||
        setup_abs(fd, ABS_MT_TOUCH_MAJOR, 0, 255) < 0 ||
        setup_abs(fd, ABS_MT_PRESSURE, 0, 255) < 0) {
        close(fd);
        return -1;
    }

    struct uinput_setup usetup;
    memset(&usetup, 0, sizeof(usetup));
    usetup.id.bustype = BUS_VIRTUAL;
    usetup.id.vendor = 0x222a;
    usetup.id.product = 0x0001;
    usetup.id.version = 1;
    snprintf(usetup.name, UINPUT_MAX_NAME_SIZE, "%s", dev_name);

    if (ioctl(fd, UI_DEV_SETUP, &usetup) < 0) {
        perror("UI_DEV_SETUP");
        close(fd);
        return -1;
    }
    if (ioctl(fd, UI_DEV_CREATE) < 0) {
        perror("UI_DEV_CREATE");
        close(fd);
        return -1;
    }
    return fd;
}

int main(int argc, char **argv) {
    if (argc < 4) {
        fprintf(stderr, "Usage: %s <physPort> <width> <height> [deviceName]\n", argv[0]);
        return 2;
    }

    const char *phys = argv[1];
    g_width = atoi(argv[2]);
    g_height = atoi(argv[3]);
    const char *dev_name = (argc >= 5 && argv[4][0] != '\0') ? argv[4] : "HDMI-Touchscreen";

    if (g_width <= 0 || g_height <= 0 || phys[0] == '\0') {
        fprintf(stderr, "Invalid arguments: phys=%s width=%d height=%d\n", phys, g_width, g_height);
        return 2;
    }

    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    g_rng_state = (uint32_t)(ts.tv_nsec ^ ts.tv_sec ^ ((uint32_t)getpid() << 16));
    if (g_rng_state == 0) g_rng_state = 0x12345678u;

    setup_signals();

    g_fd = init_uinput(phys, g_width, g_height, dev_name);
    if (g_fd < 0) {
        return 1;
    }

    // Line-buffered stdout so protocol replies flush immediately.
    setvbuf(stdout, NULL, _IOLBF, 0);
    printf("UINPUT_READY\n");
    fflush(stdout);

    char line[512];
    while (!g_stop) {
        if (!fgets(line, sizeof(line), stdin)) {
            break; // EOF or signal interruption
        }
        size_t len = strlen(line);
        while (len > 0 && (line[len - 1] == '\n' || line[len - 1] == '\r' ||
                           line[len - 1] == ' ' || line[len - 1] == '\t')) {
            line[--len] = '\0';
        }
        if (len == 0) continue;

        char cmd[32];
        if (sscanf(line, "%31s", cmd) != 1) continue;

        if (strcmp(cmd, "DOWN") == 0) {
            int slot = 0;
            double dx = 0.0, dy = 0.0;
            if (sscanf(line + 4, "%d %lf %lf", &slot, &dx, &dy) == 3 &&
                slot >= 0 && slot < MAX_SLOTS) {
                slot_down(slot, (int)llround(dx), (int)llround(dy));
                printf("OK\n");
            } else {
                printf("ERR bad DOWN args\n");
            }
        } else if (strcmp(cmd, "MOVE") == 0) {
            int slot = 0;
            double dx = 0.0, dy = 0.0;
            if (sscanf(line + 4, "%d %lf %lf", &slot, &dx, &dy) == 3 &&
                slot >= 0 && slot < MAX_SLOTS) {
                slot_move(slot, (int)llround(dx), (int)llround(dy));
                printf("OK\n");
            } else {
                printf("ERR bad MOVE args\n");
            }
        } else if (strcmp(cmd, "UP") == 0) {
            int slot = 0;
            if (sscanf(line + 2, "%d", &slot) == 1 && slot >= 0 && slot < MAX_SLOTS) {
                slot_up(slot);
                printf("OK\n");
            } else {
                printf("ERR bad UP args\n");
            }
        } else if (strcmp(cmd, "TAP") == 0) {
            double dx = 0.0, dy = 0.0, ddur = 50.0;
            int matched = sscanf(line + 3, "%lf %lf %lf", &dx, &dy, &ddur);
            if (matched >= 2) {
                do_tap((int)llround(dx), (int)llround(dy), (int)llround(ddur));
                printf("OK\n");
            } else {
                printf("ERR bad TAP args\n");
            }
        } else if (strcmp(cmd, "SWIPE") == 0) {
            double dx1 = 0.0, dy1 = 0.0, dx2 = 0.0, dy2 = 0.0, ddur = 300.0;
            int matched = sscanf(line + 5, "%lf %lf %lf %lf %lf", &dx1, &dy1, &dx2, &dy2, &ddur);
            if (matched >= 4) {
                do_swipe((int)llround(dx1), (int)llround(dy1),
                         (int)llround(dx2), (int)llround(dy2), (int)llround(ddur));
                printf("OK\n");
            } else {
                printf("ERR bad SWIPE args\n");
            }
        } else if (strcmp(cmd, "PING") == 0) {
            printf("PONG\n");
        } else if (strcmp(cmd, "QUIT") == 0) {
            printf("OK\n");
            fflush(stdout);
            break;
        } else {
            printf("ERR unknown cmd\n");
        }
        fflush(stdout);
    }

    release_all_slots();
    ioctl(g_fd, UI_DEV_DESTROY);
    close(g_fd);
    g_fd = -1;
    return 0;
}
