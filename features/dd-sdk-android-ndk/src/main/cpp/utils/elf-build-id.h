// Copyright Flashcat. Licensed under the Apache License, Version 2.0.
#pragma once

#include <cstddef>
#include <cstdint>

namespace ndk {
    // Keep the entire descriptor. A prefix is not a valid symbol storage key.
    constexpr size_t max_build_id_bytes = 64;
    struct BuildId {
        uint8_t bytes[max_build_id_bytes];
        size_t size;
        const char *arch;
    };

    bool read_build_id(uintptr_t base, BuildId &result);
}
