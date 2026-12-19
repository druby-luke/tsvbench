/*
 * tsvbench drag robot (perf-backlog 62): a uinput virtual touchscreen that injects a scripted drag
 * with USER-CONTROLLED timestamps (uinput honors input_event.time), so the input pipeline sees
 * the same event times a real controller scan would produce. The device is marked internal via
 * its IDC file (device.internal = 1), so events are NOT flagged injected and DO go through the
 * real EventHub -> InputReader -> dispatcher path.
 *
 * Build: tools/build-robot.sh  (NDK clang, aarch64, static) -> tools/robot
 * Run on device (root): robot <duration_s> <rate_hz> <jitter_ms> <phase_ms> <w> <h>
 *   duration_s  how long to drag
 *   rate_hz     report rate (60/62/90/120)
 *   jitter_ms   uniform +- jitter on each interval (0 = none)
 *   phase_ms    fixed offset added to every timestamp relative to vsync-ish start (informational)
 *   w h         panel size in px; the drag runs vertically in the middle (x = w/2, y from 0.75h to 0.25h)
 *
 * The matching IDC file (push as /vendor/usr/idc/tsvbench-robot.idc, remount /vendor rw first):
 *   touch.deviceType = touchScreen
 *   device.internal = 1
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <fcntl.h>
#include <errno.h>
#include <time.h>
#include <linux/uinput.h>
#include <sys/ioctl.h>

#define DEV_NAME "tsvbench-robot"

static int ufd;
static void emit(int type, int code, int value, long long ns) {
    struct input_event ev;
    memset(&ev, 0, sizeof ev);
    ev.type = type; ev.code = code; ev.value = value;
    ev.time.tv_sec = ns / 1000000000LL;
    ev.time.tv_usec = (ns / 1000LL) % 1000000LL;
    if (write(ufd, &ev, sizeof ev) != (ssize_t)sizeof ev) { perror("write"); exit(1); }
}

static long long now_ns(void) {
    struct timespec ts; clock_gettime(CLOCK_MONOTONIC, &ts);
    return (long long)ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

int main(int argc, char **argv) {
    if (argc < 7) { fprintf(stderr, "usage: robot <duration_s> <rate_hz> <jitter_ms> <phase_ms> <w> <h>\n"); return 2; }
    double duration_s = atof(argv[1]);
    double rate_hz = atof(argv[2]);
    double jitter_ms = atof(argv[3]);
    double phase_ms = atof(argv[4]);
    int w = atoi(argv[5]), h = atoi(argv[6]);

    ufd = open("/dev/uinput", O_WRONLY | O_NONBLOCK);
    if (ufd < 0) { perror("open /dev/uinput"); return 1; }
    ioctl(ufd, UI_SET_EVBIT, EV_SYN);
    ioctl(ufd, UI_SET_EVBIT, EV_KEY);
    ioctl(ufd, UI_SET_EVBIT, EV_ABS);
    ioctl(ufd, UI_SET_KEYBIT, BTN_TOUCH);
    ioctl(ufd, UI_SET_ABSBIT, ABS_MT_SLOT);
    ioctl(ufd, UI_SET_ABSBIT, ABS_MT_TRACKING_ID);
    ioctl(ufd, UI_SET_ABSBIT, ABS_MT_POSITION_X);
    ioctl(ufd, UI_SET_ABSBIT, ABS_MT_POSITION_Y);
    struct uinput_setup us;
    memset(&us, 0, sizeof us);
    snprintf(us.name, UINPUT_MAX_NAME_SIZE, DEV_NAME);
    us.id.bustype = BUS_VIRTUAL;
    us.id.vendor = 0x18d1; us.id.product = 0x4e45; us.id.version = 1;
    struct uinput_abs_setup ax = { .code = ABS_MT_POSITION_X, .absinfo = { .minimum = 0, .maximum = w - 1 } };
    struct uinput_abs_setup ay = { .code = ABS_MT_POSITION_Y, .absinfo = { .minimum = 0, .maximum = h - 1 } };
    ioctl(ufd, UI_ABS_SETUP, &ax);
    ioctl(ufd, UI_ABS_SETUP, &ay);
    if (ioctl(ufd, UI_DEV_SETUP, &us) < 0) { perror("UI_DEV_SETUP"); return 1; }
    if (ioctl(ufd, UI_DEV_CREATE) < 0) { perror("UI_DEV_CREATE"); return 1; }
    sleep(1);   // let EventHub notice the device

    int x = w / 2;
    int y0 = (int)(0.75 * h), y1 = (int)(0.25 * h);
    double period_ms = 1000.0 / rate_hz;
    long long start = now_ns() + (long long)(phase_ms * 1e6);
    long long end = start + (long long)(duration_s * 1e9);

    // touch down at y0
    long long t = start;
    emit(EV_ABS, ABS_MT_SLOT, 0, t);
    emit(EV_ABS, ABS_MT_TRACKING_ID, 0, t);
    emit(EV_ABS, ABS_MT_POSITION_X, x, t);
    emit(EV_ABS, ABS_MT_POSITION_Y, y0, t);
    emit(EV_KEY, BTN_TOUCH, 1, t);
    emit(EV_SYN, SYN_REPORT, 0, t);

    int i = 0;
    int dir = -1;   // moving from y0 to y1
    double pos = y0;
    while (t < end) {
        double step = (y1 - y0) * (period_ms / (1000.0 * (y0 - y1 > 0 ? 1 : 1) / 1.0)) ; // placeholder, replaced below
        (void)step;
        // move linearly toward the current target at the report rate
        double target = (dir < 0) ? y1 : y0;
        double span = (double)(y0 - y1) * 2;  // full up+down span
        // advance along a triangle wave of period = 2 * travel time; travel time chosen so the
        // finger speed is ~ 1/3 of the screen per second
        double speed = span / (3.0 * 1000.0);   // px per ms
        pos += dir * speed * period_ms;
        if (pos <= y1) { pos = y1; dir = 1; }
        if (pos >= y0) { pos = y0; dir = -1; }
        i++;
        double jit = jitter_ms > 0 ? ((2.0 * rand() / RAND_MAX) - 1.0) * jitter_ms : 0.0;
        t += (long long)((period_ms + jit) * 1e6);
        // pace in real time: sleep until the target timestamp
        struct timespec ts = { t / 1000000000LL, t % 1000000000LL };
        clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &ts, NULL);
        emit(EV_ABS, ABS_MT_POSITION_X, x, t);
        emit(EV_ABS, ABS_MT_POSITION_Y, (int)pos, t);
        emit(EV_SYN, SYN_REPORT, 0, t);
    }
    // lift
    emit(EV_ABS, ABS_MT_TRACKING_ID, -1, t);
    emit(EV_KEY, BTN_TOUCH, 0, t);
    emit(EV_SYN, SYN_REPORT, 0, t);
    ioctl(ufd, UI_DEV_DESTROY);
    close(ufd);
    fprintf(stderr, "robot: done, %d reports at %.1f Hz over %.1f s\n", i, rate_hz, duration_s);
    return 0;
}
