#pragma once

#include <android/log.h>
#include <cstdint>
#include <cstring>
#include <sys/mman.h>
#include <unistd.h>

namespace arm64hook {

static constexpr const char* kTag = "LinkLikeV65";

class Pool {
public:
    bool init(size_t size = 65536) {
        if (base_) return true;
        void* p = mmap(nullptr, size, PROT_READ | PROT_WRITE | PROT_EXEC,
                       MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        if (p == MAP_FAILED) {
            __android_log_print(ANDROID_LOG_ERROR, kTag, "mmap trampoline pool failed");
            return false;
        }
        base_ = static_cast<uint8_t*>(p);
        cap_ = size;
        off_ = 0;
        return true;
    }

    uint8_t* alloc(size_t bytes) {
        size_t aligned = (bytes + 15u) & ~15u;
        if (!base_ || off_ + aligned > cap_) return nullptr;
        uint8_t* out = base_ + off_;
        off_ += aligned;
        return out;
    }

private:
    uint8_t* base_ = nullptr;
    size_t cap_ = 0;
    size_t off_ = 0;
};

inline Pool& pool() {
    static Pool p;
    return p;
}

inline bool make_writable(uintptr_t addr, size_t len) {
    long ps = sysconf(_SC_PAGESIZE);
    if (ps <= 0) ps = 4096;
    uintptr_t page_start = addr & ~(static_cast<uintptr_t>(ps) - 1u);
    uintptr_t page_end = (addr + len + static_cast<uintptr_t>(ps) - 1u) &
                         ~(static_cast<uintptr_t>(ps) - 1u);
    return mprotect(reinterpret_cast<void*>(page_start), page_end - page_start,
                    PROT_READ | PROT_WRITE | PROT_EXEC) == 0;
}

inline void flush_icache(uintptr_t addr, size_t len) {
    __builtin___clear_cache(reinterpret_cast<char*>(addr),
                            reinterpret_cast<char*>(addr + len));
}

inline void emit_u32(uint8_t*& p, uint32_t insn) {
    std::memcpy(p, &insn, 4);
    p += 4;
}

inline void emit_abs_jump(uint8_t*& p, uintptr_t target) {
    // ldr x16, #8  ; br x16 ; .quad target
    emit_u32(p, 0x58000050u);
    emit_u32(p, 0xD61F0200u);
    uint64_t t64 = static_cast<uint64_t>(target);
    std::memcpy(p, &t64, 8);
    p += 8;
}

inline void emit_mov_imm64(uint8_t*& p, uint32_t rd, uint64_t val) {
    // movz xd, imm0 ; movk xd, imm1, lsl #16 ; movk xd, imm2, lsl #32 ; movk xd, imm3, lsl #48
    emit_u32(p, 0xD2800000u | (((val >> 0) & 0xFFFFu) << 5) | (rd & 0x1Fu));
    emit_u32(p, 0xF2A00000u | (((val >> 16) & 0xFFFFu) << 5) | (rd & 0x1Fu));
    emit_u32(p, 0xF2C00000u | (((val >> 32) & 0xFFFFu) << 5) | (rd & 0x1Fu));
    emit_u32(p, 0xF2E00000u | (((val >> 48) & 0xFFFFu) << 5) | (rd & 0x1Fu));
}

// Patch a single 4-byte instruction at `addr` (with optional expected opcode assertion).
inline bool patch_u32(uintptr_t addr, uint32_t expected, uint32_t replacement, const char* name) {
    uint32_t cur = 0;
    std::memcpy(&cur, reinterpret_cast<const void*>(addr), 4);
    if (expected != 0 && cur != expected) {
        __android_log_print(ANDROID_LOG_WARN, kTag,
                            "patch_u32 %s mismatch @ %p: got 0x%08x expected 0x%08x",
                            name, reinterpret_cast<void*>(addr), cur, expected);
        return false;
    }
    if (!make_writable(addr, 4)) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "mprotect failed for %s", name);
        return false;
    }
    std::memcpy(reinterpret_cast<void*>(addr), &replacement, 4);
    flush_icache(addr, 4);
    return true;
}

// Install a 16-byte inline hook at `target`.
// If `orig_out != nullptr`, builds a trampoline executing the relocated first 4 instructions
// (with full ADRP -> movz/movk relocation) and jumping back to `target + 16`.
inline bool install(uintptr_t target, void* replacement, void** orig_out,
                    uint32_t expected_first_insn, const char* name) {
    if (!pool().init()) return false;

    uint32_t orig_insns[4];
    std::memcpy(orig_insns, reinterpret_cast<const void*>(target), 16);
    if (expected_first_insn != 0 && orig_insns[0] != expected_first_insn) {
        __android_log_print(ANDROID_LOG_WARN, kTag,
                            "Hook %s prologue mismatch @ %p: got 0x%08x expected 0x%08x",
                            name, reinterpret_cast<void*>(target), orig_insns[0], expected_first_insn);
        return false;
    }

    if (orig_out != nullptr) {
        // Max 4 instructions * 16B (if all ADRP) + 16B return jump = 80B
        uint8_t* tramp = pool().alloc(96);
        if (!tramp) {
            __android_log_print(ANDROID_LOG_ERROR, kTag, "Trampoline OOM for %s", name);
            return false;
        }
        uint8_t* cur = tramp;
        for (int i = 0; i < 4; ++i) {
            uint32_t insn = orig_insns[i];
            uintptr_t insn_pc = target + static_cast<uintptr_t>(i * 4);
            if ((insn & 0x9F000000u) == 0x90000000u) {
                // ADRP Xd, #imm
                uint32_t rd = insn & 0x1Fu;
                uint32_t immlo = (insn >> 29) & 0x3u;
                uint32_t immhi = (insn >> 5) & 0x7FFFFu;
                uint64_t imm21 = (static_cast<uint64_t>(immhi) << 2) | immlo;
                int64_t simm = static_cast<int64_t>(imm21 << 43) >> 43;
                uint64_t page = (static_cast<uint64_t>(insn_pc) & ~0xFFFULL) +
                                static_cast<uint64_t>(simm << 12);
                emit_mov_imm64(cur, rd, page);
            } else {
                emit_u32(cur, insn);
            }
        }
        emit_abs_jump(cur, target + 16);
        flush_icache(reinterpret_cast<uintptr_t>(tramp), static_cast<size_t>(cur - tramp));
        *orig_out = reinterpret_cast<void*>(tramp);
    }

    if (!make_writable(target, 16)) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "mprotect failed for hook %s", name);
        return false;
    }
    uint8_t* dst = reinterpret_cast<uint8_t*>(target);
    emit_abs_jump(dst, reinterpret_cast<uintptr_t>(replacement));
    flush_icache(target, 16);
    __android_log_print(ANDROID_LOG_INFO, kTag, "Hooked %s @ %p", name, reinterpret_cast<void*>(target));
    return true;
}

} // namespace arm64hook
