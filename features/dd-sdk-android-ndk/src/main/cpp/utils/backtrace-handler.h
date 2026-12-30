/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache License Version 2.0.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2016-Present Datadog, Inc.
 */


#ifndef BACKTRACE_HANDLER_H
#define BACKTRACE_HANDLER_H

#include <stdio.h>

#ifdef __cplusplus
extern "C" {
#endif

const size_t stack_frames_start_index = 3;
const size_t max_stack_frames = 70 + stack_frames_start_index;
const size_t max_characters_per_stack_frame = 500;
const size_t max_stack_size = max_stack_frames * max_characters_per_stack_frame;
const size_t max_binary_images_size = 16 * 1024;

// We cannot use a namespace here as this function will be called from C file (signal_monitor.c)
// images is either null or a separate buffer of max_binary_images_size bytes.
bool generate_backtrace(char *backtrace_ptr, size_t start_index, size_t max_size, char *images);

#ifdef __cplusplus
}

#include <string>
#include <string_view>

namespace ndk {
    constexpr bool is_system_image(std::string_view path) {
        return path.find("/system/") == 0 || path.find("/system_ext/") == 0 ||
               path.find("/apex/") == 0 || path.find("/vendor/") == 0 ||
               path.find("/odm/") == 0 || path.find("/product/") == 0;
    }
}

// Copies at most max_size - 1 characters and always NUL-terminates within max_size bytes.
bool copyString(const std::string &str, char *ptr, size_t max_size);
#endif
#endif
