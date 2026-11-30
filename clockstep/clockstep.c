// A wall clock that a test can step back by a few microseconds.
//
// Build it as a dylib and load it with DYLD_INSERT_LIBRARIES (run.sh does both). It interposes
// clock_gettime() and gettimeofday(), which -[NSDate init] and CFAbsoluteTimeGetCurrent() read.
// Nothing changes until a test calls clockstep_arm(ns). Then the next CLOCK_REALTIME read on the
// main thread returns the true time, and every later read returns the true time minus ns: the wall
// clock steps back by ns right after that read, as an NTP or timed correction could step it.
//
// The test finds these functions with dlsym(), so the same test binary runs with and without it.

#include <dlfcn.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdio.h>
#include <sys/time.h>
#include <time.h>

static _Atomic long long offset_ns;   // how far the wall clock is stepped back in total
static _Atomic long long armed_ns;    // a step to make right after the next main-thread read
static int watching;                  // main thread only: a step was made, the next read is noted
static long long step_ns, stepped_read_ns, next_read_ns;
static const void *stepped_caller, *next_caller;
static char report[512];

static long long apply(long long true_ns, const void *caller) {
    long long t = true_ns - atomic_load(&offset_ns);
    if (!pthread_main_np()) return t;
    if (watching) {
        watching = 0;
        next_read_ns = t;
        next_caller = caller;
    }
    long long step = atomic_exchange(&armed_ns, 0);
    if (step) {
        atomic_fetch_add(&offset_ns, step);
        step_ns = step;
        stepped_read_ns = t;
        stepped_caller = caller;
        watching = 1;
    }
    return t;
}

static int clockstep_clock_gettime(clockid_t id, struct timespec *ts) {
    int r = clock_gettime(id, ts);
    if (r == 0 && id == CLOCK_REALTIME) {
        long long t = apply((long long)ts->tv_sec * 1000000000LL + ts->tv_nsec, __builtin_return_address(0));
        ts->tv_sec = t / 1000000000LL;
        ts->tv_nsec = t % 1000000000LL;
    }
    return r;
}

static int clockstep_gettimeofday(struct timeval *tv, void *tz) {
    int r = gettimeofday(tv, tz);
    if (r == 0 && tv) {
        long long t = apply(((long long)tv->tv_sec * 1000000LL + tv->tv_usec) * 1000LL, __builtin_return_address(0));
        tv->tv_sec = t / 1000000000LL;
        tv->tv_usec = (t % 1000000000LL) / 1000;
    }
    return r;
}

__attribute__((used)) static const struct { const void *replacement, *original; } interposers[]
    __attribute__((section("__DATA,__interpose"))) = {
        {(const void *)clockstep_clock_gettime, (const void *)clock_gettime},
        {(const void *)clockstep_gettimeofday, (const void *)gettimeofday},
};

// Steps the wall clock back by ns right after the next CLOCK_REALTIME read on the main thread.
void clockstep_arm(long long ns) { atomic_store(&armed_ns, ns); }

static const char *name(const void *address) {
    Dl_info info;
    return address && dladdr(address, &info) && info.dli_sname ? info.dli_sname : "?";
}

// One line on the last step: which function made the read before it, and which made the next one.
const char *clockstep_report(void) {
    if (!stepped_caller) return "no step was made";
    if (watching) {
        snprintf(report, sizeof report, "stepped the wall clock back %.0f us right after a read by %s",
                 step_ns / 1000.0, name(stepped_caller));
    } else {
        long long earlier = stepped_read_ns - next_read_ns;
        snprintf(report, sizeof report,
                 "stepped the wall clock back %.0f us right after a read by %s; the next "
                 "main-thread read, by %s, returned a time %.0f us %s that read",
                 step_ns / 1000.0, name(stepped_caller), name(next_caller),
                 (earlier < 0 ? -earlier : earlier) / 1000.0, earlier > 0 ? "before" : "after");
    }
    return report;
}
