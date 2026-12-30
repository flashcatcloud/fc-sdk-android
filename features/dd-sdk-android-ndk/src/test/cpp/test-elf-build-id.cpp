// Copyright Flashcat. Licensed under the Apache License, Version 2.0.
#include "utils/elf-build-id.h"
#include "utils/backtrace-handler.h"
#include "greatest/greatest.h"

#include <cstring>
#include <elf.h>
#include <link.h>
#include <string>
#include <vector>

namespace {
    struct Image {
        ElfW(Ehdr) header{};
        ElfW(Phdr) segments[2]{};
        // An unrelated note with unaligned name and descriptor lengths.
        Elf32_Nhdr other{1, 3, 1};
        char padding[8]{};
        Elf32_Nhdr note{4, 20, NT_GNU_BUILD_ID};
        char owner[4] = "GNU";
        uint8_t id[20]{};

        Image() {
            memcpy(header.e_ident, ELFMAG, SELFMAG);
            header.e_ident[EI_CLASS] = sizeof(uintptr_t) == 8 ? ELFCLASS64 : ELFCLASS32;
            header.e_ident[EI_DATA] = ELFDATA2LSB;
            header.e_type = ET_DYN;
            header.e_machine = sizeof(uintptr_t) == 8 ? EM_AARCH64 : EM_ARM;
            header.e_phoff = offsetof(Image, segments);
            header.e_phnum = 2;
            header.e_phentsize = sizeof(segments[0]);
            auto &load = segments[0];
            load.p_type = PT_LOAD;
            load.p_flags = PF_R;
            load.p_vaddr = 0x4000;
            load.p_filesz = load.p_memsz = sizeof(Image);
            auto &notes = segments[1];
            notes.p_type = PT_NOTE;
            notes.p_offset = offsetof(Image, other);
            notes.p_vaddr = load.p_vaddr + notes.p_offset;
            notes.p_filesz = notes.p_memsz = offsetof(Image, id) + sizeof(id) - notes.p_offset;
            for (size_t i = 0; i < sizeof(id); ++i) id[i] = 0xff - i;
        }
    };
}

TEST read_complete_build_id(void) {
    Image image;
    ndk::BuildId result;
    ASSERT(ndk::read_build_id(reinterpret_cast<uintptr_t>(&image), result));
    ASSERT_EQ(sizeof(image.id), result.size);
    ASSERT_EQ(0, memcmp(image.id, result.bytes, result.size));
    ASSERT_STR_EQ(sizeof(uintptr_t) == 8 ? "arm64" : "arm", result.arch);
    PASS();
}

TEST skip_invalid_image(void) {
    Image image;
    const auto base = reinterpret_cast<uintptr_t>(&image);
    ndk::BuildId result;
    ASSERT_FALSE(ndk::read_build_id(1, result));
    image.segments[1].p_filesz--;
    ASSERT_FALSE(ndk::read_build_id(base, result));
    image.segments[1].p_filesz++;
    image.note.n_descsz = UINT32_MAX;
    ASSERT_FALSE(ndk::read_build_id(base, result));
    image.note.n_descsz = 8;
    ASSERT_FALSE(ndk::read_build_id(base, result));
    image.note.n_descsz = 20;
    image.owner[0] = 'X';
    ASSERT_FALSE(ndk::read_build_id(base, result));
    image.owner[0] = 'G';
    image.segments[0].p_flags = 0;
    ASSERT_FALSE(ndk::read_build_id(base, result));
    image.segments[0].p_flags = PF_R;
    image.header.e_phnum = UINT16_MAX;
    ASSERT_FALSE(ndk::read_build_id(base, result));
    PASS();
}

TEST collect_stack_images_once(void) {
    char stack[max_stack_size];
    char images[max_binary_images_size];
    generate_backtrace(stack, 0, sizeof(stack), images);
    const std::string json(images);
    const std::string library = R"("name":"libdatadog-native-lib.so")";
    const auto first = json.find(library);
    ASSERT(first != std::string::npos);
    ASSERT_EQ(std::string::npos, json.find(library, first + 1));
    ASSERT(json.front() == '[' && json.back() == ']');
    ASSERT(strstr(stack, "libdatadog-native-lib.so") != nullptr);
    ASSERT(strstr(stack, "uuid") == nullptr);
    PASS();
}

namespace {
    // Fill the PC buffer with the same call sites even when the caller changes.
    __attribute__((noinline, disable_tail_calls))
    bool capture_recursive_stack(size_t depth, size_t start, char *stack, char *images) {
        if (depth == 0) return generate_backtrace(stack, start, max_stack_size, images);
        return capture_recursive_stack(depth - 1, start, stack, images);
    }
}

TEST collecting_images_preserves_unread_frames(void) {
    std::vector<char> plain(max_stack_size);
    std::vector<char> with_images(max_stack_size);
    std::vector<char> images(max_binary_images_size);
    for (size_t start : {size_t{0}, stack_frames_start_index}) {
        ASSERT(capture_recursive_stack(max_stack_frames, start, plain.data(), nullptr));
        ASSERT(capture_recursive_stack(max_stack_frames, start, with_images.data(), images.data()));
        ASSERT_STR_EQ(plain.data(), with_images.data());
        const std::string stack(with_images.data());
        ASSERT(stack.find(std::to_string(max_stack_frames - start - 1) + "  pc ") != std::string::npos);
        const std::string json(images.data());
        const std::string library = R"("name":"libdatadog-native-lib-test.so")";
        const auto first = json.find(library);
        ASSERT(first != std::string::npos);
        ASSERT_EQ(std::string::npos, json.find(library, first + 1));
    }
    PASS();
}

TEST classify_system_images(void) {
    ASSERT(ndk::is_system_image("/system_ext/lib64/libext.so"));
    ASSERT(ndk::is_system_image("/odm/lib/liboem.so"));
    ASSERT(ndk::is_system_image("/system/lib/libc.so"));
    ASSERT_FALSE(ndk::is_system_image("/data/app/system_ext/lib64/libext.so"));
    ASSERT_FALSE(ndk::is_system_image("/odm_app/lib/liboem.so"));
    PASS();
}

SUITE (elf_build_id) {
    RUN_TEST(classify_system_images);
    RUN_TEST(read_complete_build_id);
    RUN_TEST(skip_invalid_image);
    RUN_TEST(collect_stack_images_once);
    RUN_TEST(collecting_images_preserves_unread_frames);
}
