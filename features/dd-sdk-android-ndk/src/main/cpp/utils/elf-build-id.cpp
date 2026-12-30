// Copyright Flashcat. Licensed under the Apache License, Version 2.0.
#include "elf-build-id.h"

#include <cstring>
#include <elf.h>
#include <link.h>
#include <sys/uio.h>
#include <unistd.h>

namespace {
    // A frame may refer to an unloaded or unreadable mapping. Never dereference its
    // headers directly in a signal handler. Use the kernel to copy from this process
    // and reject partial reads. No loader enumeration, file I/O or heap allocation.
    bool read_memory(uintptr_t address, void *out, size_t size) {
        if (size > UINTPTR_MAX - address) return false;
        iovec local{out, size};
        iovec remote{reinterpret_cast<void *>(address), size};
        return process_vm_readv(getpid(), &local, 1, &remote, 1, 0) == static_cast<ssize_t>(size);
    }

    const char *architecture(uint16_t machine) {
        switch (machine) {
            case EM_AARCH64: return "arm64";
            case EM_ARM: return "arm";
            case EM_386: return "x86";
            case EM_X86_64: return "x64";
            default: return nullptr;
        }
    }

    bool read_notes(uintptr_t address, size_t remaining, ndk::BuildId &result) {
        // Both ELF classes have the same note header and 4-byte GNU note padding.
        Elf32_Nhdr note;
        for (size_t i = 0; i < 64 && remaining >= sizeof(note); ++i) {
            if (!read_memory(address, &note, sizeof(note))) return false;
            address += sizeof(note);
            remaining -= sizeof(note);
            const uint64_t name_size = (uint64_t{note.n_namesz} + 3) & ~uint64_t{3};
            const uint64_t desc_size = (uint64_t{note.n_descsz} + 3) & ~uint64_t{3};
            if (name_size + desc_size > remaining) return false;

            if (note.n_type == NT_GNU_BUILD_ID && note.n_namesz == 4) {
                char name[4];
                if (!read_memory(address, name, sizeof(name))) return false;
                if (memcmp(name, "GNU", 4) == 0) {
                    // The backend derives its debug ID from the first 16 bytes.
                    if (note.n_descsz < 16 || note.n_descsz > sizeof(result.bytes)) return false;
                    result.size = note.n_descsz;
                    return read_memory(address + name_size, result.bytes, result.size);
                }
            }
            address += name_size + desc_size;
            remaining -= name_size + desc_size;
        }
        return false;
    }
}

bool ndk::read_build_id(uintptr_t base, BuildId &result) {
    ElfW(Ehdr) header;
    constexpr size_t max_headers = 64;
    constexpr size_t max_header_span = 65536;
    constexpr size_t max_note_size = 65536;
    const auto elf_class = sizeof(uintptr_t) == 8 ? ELFCLASS64 : ELFCLASS32;
    if (!base || !read_memory(base, &header, sizeof(header)) ||
        memcmp(header.e_ident, ELFMAG, SELFMAG) != 0 ||
        header.e_ident[EI_CLASS] != elf_class || header.e_ident[EI_DATA] != ELFDATA2LSB ||
        header.e_type != ET_DYN || header.e_phentsize != sizeof(ElfW(Phdr)) ||
        !header.e_phnum || header.e_phnum > max_headers ||
        header.e_phoff > max_header_span || header.e_phoff > UINTPTR_MAX - base) return false;

    result.arch = architecture(header.e_machine);
    if (!result.arch) return false;
    ElfW(Phdr) headers[max_headers];
    if (!read_memory(base + header.e_phoff, headers, header.e_phnum * sizeof(headers[0]))) return false;

    // dli_fbase is the mapped image base. Translate virtual addresses relative
    // to the segment containing the ELF header, including for APK-backed DSOs.
    const ElfW(Phdr) *first = nullptr;
    for (size_t i = 0; i < header.e_phnum; ++i) {
        const auto &p = headers[i];
        if (p.p_type == PT_LOAD && p.p_offset == 0 && (p.p_flags & PF_R) &&
            p.p_filesz >= header.e_phoff + header.e_phnum * sizeof(headers[0])) {
            first = &p;
            break;
        }
    }
    if (!first) return false;
    for (size_t i = 0; i < header.e_phnum; ++i) {
        const auto &note = headers[i];
        if (note.p_type != PT_NOTE || note.p_filesz > max_note_size ||
            note.p_vaddr < first->p_vaddr) continue;
        const auto offset = note.p_vaddr - first->p_vaddr;
        if (offset > UINTPTR_MAX - base || note.p_filesz > UINTPTR_MAX - base - offset) continue;
        for (size_t j = 0; j < header.e_phnum; ++j) {
            const auto &load = headers[j];
            if (load.p_type != PT_LOAD || !(load.p_flags & PF_R) || note.p_vaddr < load.p_vaddr ||
                note.p_offset < load.p_offset) continue;
            const auto delta = note.p_vaddr - load.p_vaddr;
            if (delta == note.p_offset - load.p_offset && delta <= load.p_filesz &&
                note.p_filesz <= load.p_filesz - delta &&
                read_notes(base + offset, note.p_filesz, result)) return true;
        }
    }
    return false;
}
