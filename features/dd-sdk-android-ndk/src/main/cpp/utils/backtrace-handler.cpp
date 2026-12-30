/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache License Version 2.0.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2016-Present Datadog, Inc.
 */

#include "backtrace-handler.h"
#include "elf-build-id.h"

#include <charconv>
#include <cstring>
#include <cstdlib>
#include <cstdio>
#include <dlfcn.h>
#include <fcntl.h>
#include <iomanip>
#include <iosfwd>
#include <unwind.h>
#include <unistd.h>
#include <string>
#include <string_view>

struct BacktraceState {
    uintptr_t *current;
    uintptr_t *end;
};

namespace {
    // One bounded JSON array per backtrace. Only emit complete entries, independently
    // of the stack text budget. Cache failed lookups too, including recursive frames.
    struct BinaryImages {
        char *output;
        size_t used = 0;
        uintptr_t (&seen)[max_stack_frames];
        size_t count = 0;

        BinaryImages(char *buffer, uintptr_t (&frames)[max_stack_frames])
            : output(buffer), seen(frames) {
            if (output) output[0] = '\0';
        }

        void add(uintptr_t base, std::string_view path) {
            if (!output || count == max_stack_frames) return;
            for (size_t i = 0; i < count; ++i) {
                if (seen[i] == base) return;
            }
            seen[count++] = base;
            const auto name = path.substr(path.rfind('/') + 1);
            if (name.size() < 4 || name.size() > 255 || name.substr(name.size() - 3) != ".so") return;
            // Never let a non-standard filename break the crash JSON.
            for (unsigned char c : name) {
                if (c < 0x20 || c > 0x7e || c == '"' || c == '\\') return;
            }
            ndk::BuildId id;
            if (!ndk::read_build_id(base, id)) return;
            const bool system = ndk::is_system_image(path);
            char uuid[2 * ndk::max_build_id_bytes];
            constexpr char hex[] = "0123456789abcdef";
            for (size_t i = 0; i < id.size; ++i) {
                uuid[2 * i] = hex[id.bytes[i] >> 4];
                uuid[2 * i + 1] = hex[id.bytes[i] & 15];
            }
            char address[2 * sizeof(base)];
            const auto end = std::to_chars(address, address + sizeof(address), base, 16).ptr;
            const std::string_view parts[] = {
                used ? "," : "[", R"({"uuid":")", {uuid, 2 * id.size},
                R"(","name":")", name, R"(","is_system":)", system ? "true" : "false",
                R"(,"arch":")", id.arch, R"(","load_address":"0x)",
                {address, static_cast<size_t>(end - address)}, R"("})"
            };
            size_t required = 2; // Closing bracket and NUL.
            for (auto part : parts) required += part.size();
            if (required > max_binary_images_size - used) return;
            for (auto part : parts) {
                memcpy(output + used, part.data(), part.size());
                used += part.size();
            }
            output[used] = ']';
            output[used + 1] = '\0';
        }
    };

    static_assert(sizeof(BinaryImages) <= 64,
                  "Keep per-frame storage off the signal stack; reuse consumed PCs");

    _Unwind_Reason_Code unwind_callback(struct _Unwind_Context *context, void *arg) {
        auto *state = static_cast<BacktraceState *>(arg);
        uintptr_t pointer_to_stack_line = _Unwind_GetIP(context);
        if (pointer_to_stack_line) {
            // we have reached the end of the given buffer size so we stop the unwind loop
            if (state->current == state->end) {
                return _URC_END_OF_STACK;
            } else {
                // we set the state->current to current+1 and we set
                // its value as the pointer of the current stack line
                *state->current++ = pointer_to_stack_line;
            }
        }
        return _URC_NO_REASON;
    }

    size_t capture_backtrace(uintptr_t *buffer, size_t max) {
        BacktraceState state = {buffer, buffer + max};
        // unwinds the backtrace and fills the buffer with stack lines addresses
        _Unwind_Backtrace(unwind_callback, &state);
        return state.current - buffer;
    }

    void append_hex_address_no_prefix(uintptr_t address, std::string& string) {
        char address_as_hexa[20];
        // The ARM_32 processors will use an unsigned long long to represent a pointer so we will choose the
        // String format that fits both ARM_32 and ARM_64 (lx).
#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wformat"
        std::snprintf(address_as_hexa, sizeof(address_as_hexa), "%08lx", address);
#pragma clang diagnostic pop
        string.append(address_as_hexa);
    }

    void get_info_from_address(size_t index,
                               const uintptr_t address,
                               std::string& backtrace,
                               BinaryImages &images) {
        Dl_info info;
        int fetch_info_success = dladdr(reinterpret_cast<void *>(address), &info);
        backtrace.append(std::to_string(index));
        backtrace.append("  pc ");
        // No reason to output relative pointers if we don't have both the name
        // and base address of the shared object
        if (fetch_info_success && info.dli_fbase && info.dli_fname) {
            uintptr_t offset = address - (uintptr_t)info.dli_fbase;
            append_hex_address_no_prefix(offset, backtrace);

            backtrace.append("  ");
            const size_t path_start = backtrace.size();
            backtrace.append(info.dli_fname);
            const size_t path_length = backtrace.size() - path_start;

            if (info.dli_sname) {
                backtrace.append(" (");
                backtrace.append(info.dli_sname);

                if (info.dli_saddr) {
                    uintptr_t symbol_offset = address - (uintptr_t)info.dli_saddr;
                    backtrace.append("+");
                    backtrace.append(std::to_string(symbol_offset));
                }
                backtrace.append(")");
            }
            images.add(reinterpret_cast<uintptr_t>(info.dli_fbase),
                       std::string_view(backtrace).substr(path_start, path_length));
        } else {
            append_hex_address_no_prefix(address, backtrace);
        }

        backtrace.append("\\n");
    }

    // Unwinding is the peak stack user on small worker signal stacks. Allocate
    // formatting locals only after the unwinder has returned, even in release builds.
    __attribute__((noinline))
    bool format_backtrace(uintptr_t (&frames)[max_stack_frames], size_t frame_count,
                          char *backtrace_ptr, size_t start_index, size_t max_size, char *images) {
        std::string backtrace;
        backtrace.reserve(max_size);
        // A second max_stack_frames array can exhaust the signal stack on worker threads.
        // Each frame contributes at most one base, so seen[count] can only overwrite a
        // consumed PC (count <= idx). Read the PC by value before recording its image.
        BinaryImages binary_images(images, frames);
        for (size_t idx = start_index; idx < frame_count; ++idx) {
            const uintptr_t pc = frames[idx];
            get_info_from_address(idx - start_index, pc, backtrace, binary_images);
            if (backtrace.length() > max_size) {
                // No reason to continue, we're at the max size we're willing to dedicate to
                // this string
                break;
            }
        }
        return copyString(backtrace, backtrace_ptr, max_size);
    }
}

bool copyString(const std::string &str, char *ptr, size_t max_size) {
    if (max_size == 0) {
        return false;
    }
    size_t str_size = str.size();
    size_t copy_size = std::min(str_size, max_size - 1);
    memcpy(ptr, str.data(), copy_size);
    ptr[copy_size] = '\0';
    return copy_size == str_size;
}

bool generate_backtrace(char *backtrace_ptr, size_t start_index, size_t max_size, char *images) {
    uintptr_t frames[max_stack_frames];
    const size_t frame_count = capture_backtrace(frames, max_stack_frames);
    return format_backtrace(frames, frame_count, backtrace_ptr, start_index, max_size, images);
}
