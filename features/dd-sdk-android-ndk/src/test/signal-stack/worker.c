// Copyright Flashcat. Licensed under the Apache License, Version 2.0.
#include "datadog-native-lib.h"
#include "utils/signal-monitor.h"
#include "utils/crash-beacon.h"

#include <pthread.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

enum { stack_size = 16 * 1024 };

// Only the report directory comes from JNI. Exercise the actual release library
// without starting ART or crashing the instrumentation process.
static const char *get_dir(JNIEnv *env, jstring value, jboolean *copy) {
    return ".";
}

static void release_dir(JNIEnv *env, jstring value, const char *chars) {}

__attribute__((noinline, disable_tail_calls))
static void recurse(unsigned depth, volatile char *guard) {
    if (depth == 0) {
        *guard = 1; // Real SIGSEGV from a write to the inaccessible page.
        return;
    }
    recurse(depth - 1, guard);
}

static int workers_ready;
static int worker_count = 1;

static void *crash_worker(void *guard) {
    stack_t stack = {.ss_sp = (char *) guard + getpagesize(), .ss_size = stack_size};
    if (sigaltstack(&stack, NULL) != 0) _exit(2);
    __atomic_add_fetch(&workers_ready, 1, __ATOMIC_SEQ_CST);
    while (__atomic_load_n(&workers_ready, __ATOMIC_SEQ_CST) < worker_count) {}
    recurse(96, guard); // Fill all 73 PC slots.
    _exit(3);
}

int main(int argc, char **argv) {
    // The lower guard page catches overflow. A shared mapping lets the parent
    // inspect the high-water mark after the child dies.
    if (argc == 2 && strcmp(argv[1], "concurrent") == 0) worker_count = 2;
    size_t page = getpagesize();
    size_t stride = page + stack_size;
    unsigned char *guard = mmap(NULL, stride * worker_count, PROT_NONE,
                                MAP_SHARED | MAP_ANONYMOUS, -1, 0);
    if (guard == MAP_FAILED) return 1;
    for (int i = 0; i < worker_count; ++i) {
        unsigned char *stack = guard + i * stride + page;
        if (mprotect(stack, stack_size, PROT_READ | PROT_WRITE)) return 1;
        memset(stack, 0xa5, stack_size);
    }

    const int stalled = argc == 2 && strcmp(argv[1], "stalled") == 0;
    struct timespec start, end;
    clock_gettime(CLOCK_MONOTONIC, &start);
    pid_t child = fork();
    if (child < 0) return 1;
    if (child == 0) {
        alarm(15);
        const struct JNINativeInterface functions = {
            .GetStringUTFChars = get_dir, .ReleaseStringUTFChars = release_dir
        };
        JNIEnv env = &functions;
        update_main_context(&env, (jstring) ".");
        update_tracking_consent(1);
        // Hand off to the default action once the SDK has written the report.
        if (signal(SIGSEGV, SIG_DFL) == SIG_ERR || !start_monitoring()) _exit(4);
        // Model a first crash stuck inside the unwinder. With beacons off, the real
        // handler on the second thread must neither generate a report nor kill the
        // process immediately. It must eventually chain to SIG_DFL even if the owner
        // never releases its claim.
        if (stalled && !crash_beacon_try_claim(SIGABRT)) _exit(7);
        pthread_t worker;
        for (int i = 0; i < worker_count; ++i) {
            if (pthread_create(&worker, NULL, crash_worker, guard + i * stride) != 0) _exit(5);
        }
        pthread_join(worker, NULL);
        _exit(6);
    }

    int status;
    if (waitpid(child, &status, 0) != child) return 1;
    if (!WIFSIGNALED(status) || WTERMSIG(status) != SIGSEGV) {
        fprintf(stderr, "unexpected child status: %d\n", status);
        return 1;
    }
    if (stalled) {
        clock_gettime(CLOCK_MONOTONIC, &end);
        const double elapsed = end.tv_sec - start.tv_sec + (end.tv_nsec - start.tv_nsec) / 1e9;
        if (elapsed < 2.9 || access("crash_log", F_OK) == 0) {
            fprintf(stderr, "competing worker took over or exited early (%.3f s)\n", elapsed);
            return 1;
        }
        printf("PASS: competing SIGSEGV deferred for %.3f s without writing\n", elapsed);
        return 0;
    }
    // Overflow may hit the guard before leaving a mark on the lowest
    // accessible bytes. Only measure headroom for a successful write.
    if (access("crash_log", R_OK) != 0) {
        perror("no worker crash report on 16 KiB signal stack");
        return 1;
    }
    if (worker_count == 2) return 0; // run.py checks the complete report and image ID.
    size_t remaining = 0;
    while (remaining < stack_size && guard[page + remaining] == 0xa5) ++remaining;
    printf("signal stack: %zu bytes used, %zu untouched\n", stack_size - remaining, remaining);
    return remaining == stack_size ? 1 : 0;
}
