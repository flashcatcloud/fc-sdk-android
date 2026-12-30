// Copyright Flashcat. Licensed under the Apache License, Version 2.0.
#include "datadog-native-lib.h"
#include "utils/signal-monitor.h"

#include <pthread.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/wait.h>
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

static void *crash_worker(void *guard) {
    stack_t stack = {.ss_sp = (char *) guard + getpagesize(), .ss_size = stack_size};
    if (sigaltstack(&stack, NULL) != 0) _exit(2);
    recurse(96, guard); // Fill all 73 PC slots.
    _exit(3);
}

int main(void) {
    // The lower guard page catches overflow. A shared mapping lets the parent
    // inspect the high-water mark after the child dies.
    size_t page = getpagesize();
    unsigned char *guard = mmap(NULL, page + stack_size, PROT_NONE,
                                MAP_SHARED | MAP_ANONYMOUS, -1, 0);
    if (guard == MAP_FAILED || mprotect(guard + page, stack_size, PROT_READ | PROT_WRITE)) {
        perror("signal stack mapping");
        return 1;
    }
    memset(guard + page, 0xa5, stack_size);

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
        pthread_t worker;
        if (pthread_create(&worker, NULL, crash_worker, guard) != 0) _exit(5);
        pthread_join(worker, NULL);
        _exit(6);
    }

    int status;
    if (waitpid(child, &status, 0) != child) return 1;
    // Overflow may hit the guard before leaving a mark on the lowest
    // accessible bytes. Only measure headroom for a successful write.
    if (access("crash_log", R_OK) != 0) {
        perror("no worker crash report on 16 KiB signal stack");
        return 1;
    }
    size_t remaining = 0;
    while (remaining < stack_size && guard[page + remaining] == 0xa5) ++remaining;
    printf("signal stack: %zu bytes used, %zu untouched\n", stack_size - remaining, remaining);
    if (!WIFSIGNALED(status) || WTERMSIG(status) != SIGSEGV || remaining == stack_size) {
        fprintf(stderr, "unexpected child status: %d\n", status);
        return 1;
    }
    return 0;
}
