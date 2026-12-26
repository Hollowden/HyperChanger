// SPDX-License-Identifier: AGPL-3.0-or-later
#include "folder_spacing.h"
#include "home_effects.h"
#include "home_full_glass.h"
#include "home_native_dock.h"
#include "widgets/dart_profiles.h"
#include "widgets/widget_capabilities.h"
#include "nativehook/memory_io.h"
#include "nativehook/native_image.h"

#include <android/log.h>
#include "module_safety.h"
#include <algorithm>
#include <array>
#include <atomic>
#include <bit>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <map>
#include <mutex>
#include <optional>
#include <poll.h>
#include <pthread.h>
#include <string>
#include <sys/inotify.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
#include <vector>

bool dock_reveal_allows_dock();

extern "C" {
alignas(4) std::atomic<int32_t> folder_spacing_value{folder_spacing::kDisabledValue};
void folder_spacing_return();
void folder_background_children();
void folder_background_progress();
void folder_background_transform();
void folder_background_size();
[[gnu::visibility("hidden")]] alignas(4) std::atomic<int32_t> folder_background_enabled{0};
[[gnu::visibility("hidden")]] alignas(4) std::atomic<int32_t> folder_background_radius{0};
void widget_support_return();
void multi_split_support_return();
}
static_assert(sizeof(folder_spacing_value) == sizeof(int32_t));
static_assert(std::atomic<int32_t>::is_always_lock_free);

namespace {
constexpr char kTag[] = "HyperChangerFolder";
constexpr size_t kMaxSlots = 32;
std::atomic_bool started{false};
struct Slot {
    uintptr_t address;
    nhk::CodeSource source;
    uint32_t branch;
};
std::vector<Slot> slots;
struct EffectSlot {
    uintptr_t address;
    nhk::CodeSource source;
    uint32_t original;
    uint32_t branch;
    uint64_t *data;
    size_t parameter;
    bool dock;
    unsigned native_parameter = 0; // 1 class, 2 glass radius, 3 advanced radius, 4 padding
    std::array<uint64_t, 2> class_headers{};
};
std::vector<EffectSlot> effect_slots;
std::vector<EffectSlot> full_glass_slots;
struct NativeGate {
    uintptr_t address;
    nhk::CodeSource source;
    uint32_t original;
    uint32_t replacement;
    uint32_t reported_failures = 0;
    const char *label = "Native Dock";
    bool multi_split = false;
    uint32_t widget_mask = 0;
};
std::vector<NativeGate> native_gates;
std::vector<NativeGate> widget_gates;
std::vector<NativeGate> folder_background_gates;
std::vector<std::vector<nhk::ExecutableMapping>> widget_rejected_generations;
std::mutex observer_mutex;
std::map<std::string, std::optional<std::pair<uint64_t, uint64_t>>> zip_cache;
// 按运行期不可变代码镜像指纹缓存已扫描结果，避免未适配桌面版本上无限重复全量扫内存导致高功耗
std::map<uint64_t, uint32_t> scanned_effects_mask;
std::map<uint64_t, bool> scanned_folder_gens;
std::map<uint64_t, bool> scanned_multi_split_gens;

uint64_t generation_fingerprint(const std::vector<nhk::ExecutableMapping> &generation) {
    uint64_t h = 14695981039346656037ULL;
    const auto mix = [&](uint64_t v) {
        h ^= v;
        h *= 1099511628211ULL;
    };
    for (const auto &m : generation) {
        mix(static_cast<uint64_t>(m.begin));
        mix(static_cast<uint64_t>(m.end));
        mix(m.file_offset);
        mix(m.inode);
        mix((static_cast<uint64_t>(m.device_major) << 32) | m.device_minor);
    }
    return h;
}

std::string config_file_path() {
    // Launcher UID can read its own atomically published file. Resolve the active
    // Android user from UID; never depend on root access inside the launcher.
    return "/data/user/" + std::to_string(getuid() / 100000)
        + "/com.miui.home/files/hyperpatch.bin";
}

std::optional<std::span<const std::byte>> read_blob(std::array<std::byte, 512> &buffer, std::streamsize &size) {
    const std::string path = config_file_path();
    std::ifstream file(path, std::ios::binary);
    if (!file) return {};
    file.read(reinterpret_cast<char *>(buffer.data()), buffer.size());
    size = file.gcount();
    if (size <= 0 || size == static_cast<std::streamsize>(buffer.size())) return {};
    return std::span(buffer).first(static_cast<size_t>(size));
}

struct ConfigSnapshot {
    folder_spacing::Settings spacing;
    folder_spacing::MaterialSettings material;
    folder_spacing::MultiSplitSettings multi_split;
    uint32_t widgets = 0;
    bool folder_background = false;
    int32_t folder_background_radius = 0;
};

ConfigSnapshot read_config() {
    std::array<std::byte, 512> buffer{};
    std::streamsize size = 0;
    const auto blob = read_blob(buffer, size);
    if (!blob) return {};
    const auto tail = folder_spacing::read_launcher_config_tail(*blob);
    const auto core = blob->first(tail.core_size);
    return {folder_spacing::read_settings(core), folder_spacing::read_material_settings(core),
        folder_spacing::read_multi_split_settings(core), tail.widgets, tail.folder_background,
        tail.folder_background_radius};
}

std::vector<nhk::ExecutableMapping> inventory() {
    std::ifstream maps("/proc/self/maps");
    const auto entries = nhk::parse_file_mappings(maps);
    std::vector<nhk::ImageContainer> containers;
    for (const auto &entry : entries) {
        const std::string path(nhk::strip_deleted(entry.path));
        if (path.ends_with("/libapp.so")) {
            containers.push_back({path, 0, UINT64_MAX});
        } else if (path.ends_with(".apk")) {
            auto cached = zip_cache.find(path);
            if (cached == zip_cache.end())
                cached = zip_cache.emplace(path, nhk::zip_stored_entry(path, "libapp.so")).first;
            if (cached->second) {
                const auto [start, size] = *cached->second;
                containers.push_back({path, nhk::page_down(start), nhk::page_up(start + size)});
            }
        }
    }
    std::sort(containers.begin(), containers.end(), [](const auto &a, const auto &b) {
        return a.path < b.path;
    });
    containers.erase(std::unique(containers.begin(), containers.end(), [](const auto &a, const auto &b) {
        return a.path == b.path && a.view_begin == b.view_begin && a.view_end == b.view_end;
    }), containers.end());
    return nhk::owned_image_mappings(entries, containers);
}

std::optional<nhk::CodeSource> source_at(const std::vector<nhk::ExecutableMapping> &maps,
                                      uintptr_t address) {
    for (const auto &mapping : maps)
        if (auto source = mapping.source_at(address, sizeof(uint32_t))) return source;
    return {};
}

// One atomic B instruction replaces MOV X0,X22. A permanent, nearby island uses
// an absolute jump to our complete epilogue. No four-word torn patch, relocated
// Dart instructions, saved original trampoline, or retained heap pointers.
std::optional<uint32_t> allocate_branch(uintptr_t target, uintptr_t destination, uintptr_t continuation = 0) {
    const size_t page_size = nhk::host_page_size();
    constexpr intptr_t kReach = 128 * 1024 * 1024;
    for (intptr_t distance = 1024 * 1024; distance < kReach; distance += 1024 * 1024) {
        for (const intptr_t direction : {-1, 1}) {
            const intptr_t hint = static_cast<intptr_t>(nhk::page_down(target)) + direction * distance;
            if (hint <= 0) continue;
            void *page = mmap(reinterpret_cast<void *>(hint), page_size,
                              PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
            if (page == MAP_FAILED) continue;
            const uintptr_t address = reinterpret_cast<uintptr_t>(page);
            const intptr_t relative = static_cast<intptr_t>(address) - static_cast<intptr_t>(target);
            if (relative < -kReach || relative >= kReach || relative % 4 != 0) {
                munmap(page, page_size);
                continue;
            }
            const std::array<uint32_t, 8> island{
                continuation ? 0x58000091U : 0x58000090U, // ldr x17 or x16, [pc,#16]
                continuation ? 0x580000b0U : 0xd61f0200U,
                0xd61f0200, 0xd503201f, // br x16; nop
                static_cast<uint32_t>(continuation ? continuation : destination),
                static_cast<uint32_t>((continuation ? continuation : destination) >> 32),
                static_cast<uint32_t>(destination), static_cast<uint32_t>(destination >> 32)};
            std::memcpy(page, island.data(), sizeof(island));
            __builtin___clear_cache(static_cast<char *>(page), static_cast<char *>(page) + sizeof(island));
            if (mprotect(page, page_size, PROT_READ | PROT_EXEC) != 0) {
                munmap(page, page_size);
                continue;
            }
            // The page remains mapped for process life, including stale image aliases.
            return 0x14000000 | (static_cast<uint32_t>(relative / 4) & 0x03ffffff);
        }
    }
    return {};
}

std::optional<uint32_t> allocate_branch(uintptr_t target) {
    return allocate_branch(target, reinterpret_cast<uintptr_t>(folder_spacing_return));
}

bool write_branch(const Slot &slot, bool enabled = true) {
    uint32_t current = 0;
    if (!nhk::safe_read(slot.address, std::as_writable_bytes(std::span(&current, 1)))) return false;
    const uint32_t desired = enabled ? slot.branch : folder_spacing::kReturnStart;
    const uint32_t expected = enabled ? folder_spacing::kReturnStart : slot.branch;
    if (current == desired) return true;
    if (current != expected) return false;
    const uintptr_t page = nhk::page_down(slot.address);
    const size_t page_size = nhk::host_page_size();
    void *base = reinterpret_cast<void *>(page);
    if (mprotect(base, page_size, PROT_READ | PROT_WRITE | PROT_EXEC) != 0) return false;
    __atomic_store_n(reinterpret_cast<uint32_t *>(slot.address), desired, __ATOMIC_RELEASE);
    __builtin___clear_cache(reinterpret_cast<char *>(slot.address), reinterpret_cast<char *>(slot.address + 4));
    const bool protected_again = mprotect(base, page_size, PROT_READ | PROT_EXEC) == 0;
    if (!protected_again)
        __android_log_print(ANDROID_LOG_ERROR, kTag, "Cannot restore code page permissions");
    return protected_again;
}

void resolve(const std::vector<nhk::ExecutableMapping> &mappings) {
    for (const auto &generation : nhk::runtime_generations(mappings)) {
        const size_t known = std::ranges::count_if(slots, [&](const Slot &slot) {
            return source_at(generation, slot.address) == slot.source;
        });
        if (known == 2) continue;
        const uint64_t fp = generation_fingerprint(generation);
        if (scanned_folder_gens.contains(fp)) continue;
        std::vector<uintptr_t> matches;
        size_t total = 0;
        for (const auto &mapping : generation) total += mapping.end - mapping.begin;
        if (total > nhk::kMaxExecutableCodeBytes) continue;
        scanned_folder_gens[fp] = true;
        for (const auto &mapping : generation) {
            const size_t bytes = mapping.end - mapping.begin;
            std::vector<uint32_t> code(bytes / sizeof(uint32_t));
            if (!nhk::safe_read(mapping.begin, std::as_writable_bytes(std::span(code)))) continue;
            for (const auto &slot : slots) {
                if (mapping.source_at(slot.address, 4) != slot.source) continue;
                const size_t at = (slot.address - mapping.begin) / 4;
                if (code[at] == slot.branch) code[at] = folder_spacing::kReturnStart;
            }
            for (size_t i = 0; i + folder_spacing::kFunctionWords <= code.size(); ++i) {
                if (code[i] == 0xa9bf79fd && folder_spacing::matches(std::span(code).subspan(i)))
                    matches.push_back(mapping.begin + i * sizeof(uint32_t));
            }
        }
        // One calItemSpacing per generation. Ambiguity never patches any candidate.
        if (matches.size() != 1 || slots.size() + 2 > kMaxSlots) continue;
        const auto fresh = inventory();
        std::array<uint32_t, folder_spacing::kFunctionWords> live{};
        if (!nhk::safe_read(matches[0], std::as_writable_bytes(std::span(live)))) continue;
        for (const auto &slot : slots) {
            if (slot.address < matches[0] || slot.address >= matches[0] + sizeof(live)
                || source_at(fresh, slot.address) != slot.source) continue;
            const size_t at = (slot.address - matches[0]) / 4;
            if (live[at] == slot.branch) live[at] = folder_spacing::kReturnStart;
        }
        if (!folder_spacing::matches(live)) continue;
        for (const size_t index : folder_spacing::kReturnIndices) {
            const uintptr_t address = matches[0] + index * 4;
            const auto source = source_at(generation, address);
            if (!source || source_at(fresh, address) != source) continue;
            if (std::ranges::any_of(slots, [&](const Slot &slot) {
                return slot.address == address && slot.source == *source;
            })) continue;
            const auto branch = allocate_branch(address);
            if (!branch) {
                __android_log_print(ANDROID_LOG_WARN, kTag, "No nearby branch island available");
                continue;
            }
            Slot slot{address, *source, *branch};
            // Revalidate mapping ownership immediately before writing the instruction.
            if (source_at(inventory(), address) != source) continue;
            slots.push_back(slot); // retain branch for healing even if protection fails
            if (write_branch(slot))
                __android_log_print(ANDROID_LOG_INFO, kTag, "Absolute row spacing installed at %p", reinterpret_cast<void *>(address));
        }
    }
}

std::optional<EffectSlot> make_effect(uintptr_t target, const nhk::CodeSource &source,
        uint32_t original, size_t parameter, uint32_t reg, bool ior, bool dock, unsigned native = 0) {
    const size_t page_size = nhk::host_page_size();
    constexpr intptr_t kReach = 128 * 1024 * 1024;
    std::ifstream maps("/proc/self/maps");
    std::vector<home_effects::AddressRange> ranges;
    std::string line;
    while (std::getline(maps, line)) {
        unsigned long long begin = 0, end = 0;
        if (std::sscanf(line.c_str(), "%llx-%llx", &begin, &end) == 2 && end > begin)
            ranges.push_back({static_cast<uintptr_t>(begin), static_cast<uintptr_t>(end)});
    }
    for (uintptr_t hint : home_effects::island_candidates(ranges, target, page_size, page_size * 2)) {
            // MAP_FIXED_NOREPLACE never overwrites a concurrently allocated map.
            // Older kernels may ignore the flag; verify the actual return address.
            void *page = mmap(reinterpret_cast<void *>(hint), page_size * 2,
                PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | 0x100000, -1, 0);
            if (page == MAP_FAILED) continue;
            const uintptr_t address = reinterpret_cast<uintptr_t>(page);
            if (address != hint) { munmap(page, page_size * 2); continue; }
            const intptr_t relative = static_cast<intptr_t>(address) - static_cast<intptr_t>(target);
            if (relative <= -kReach + 128 || relative >= kReach - 128 || relative % 4 != 0) {
                munmap(page, page_size * 2);
                continue;
            }
            const auto code = native == 5 ? home_full_glass::island_program(address, address + page_size, original, reg, target + 4)
                : native == 1 ? home_native_dock::class_program(address, address + page_size, original, target)
                : home_effects::island_program(address, address + page_size,
                    original, reg, ior, dock, target + 4, native != 0 || (!dock && parameter == 5));
            std::memcpy(page, code.data(), code.size() * 4);
            __builtin___clear_cache(static_cast<char *>(page), static_cast<char *>(page) + code.size() * 4);
            if (mprotect(page, page_size, PROT_READ | PROT_EXEC) != 0) {
                munmap(page, page_size * 2);
                continue;
            }
            // Never free an installed island: another Dart thread may still be
            // executing a pre-disable branch. Its data and continuation survive.
            return EffectSlot{target, source, original,
                0x14000000 | (static_cast<uint32_t>(relative / 4) & 0x03ffffff),
                reinterpret_cast<uint64_t *>(address + page_size), parameter, dock, native, {}};
    }
    __android_log_print(ANDROID_LOG_WARN, kTag, "No effect island: target=%p gaps=%zu errno=%d",
        reinterpret_cast<void *>(target), ranges.size(), errno);
    return {};
}

bool write_effect(const EffectSlot &slot, bool enabled) {
    uint32_t current = 0;
    if (!nhk::safe_read(slot.address, std::as_writable_bytes(std::span(&current, 1)))) return false;
    const uint32_t desired = enabled ? slot.branch : slot.original;
    if (current == desired) return true;
    if (current != (enabled ? slot.original : slot.branch)) return false;
    const uintptr_t page = nhk::page_down(slot.address);
    const size_t size = nhk::host_page_size();
    if (mprotect(reinterpret_cast<void *>(page), size, PROT_READ | PROT_WRITE | PROT_EXEC) != 0) return false;
    __atomic_store_n(reinterpret_cast<uint32_t *>(slot.address), desired, __ATOMIC_RELEASE);
    __builtin___clear_cache(reinterpret_cast<char *>(slot.address), reinterpret_cast<char *>(slot.address + 4));
    return mprotect(reinterpret_cast<void *>(page), size, PROT_READ | PROT_EXEC) == 0;
}

bool write_native_gate(NativeGate &gate, bool enabled) {
    const auto fail = [&](uint32_t reason, const char *operation, uint32_t live, int error) {
        if (!(gate.reported_failures & reason)) {
            gate.reported_failures |= reason;
            __android_log_print(ANDROID_LOG_WARN, kTag,
                "%s gate %s failed at %p live=%08x original=%08x replacement=%08x errno=%d",
                gate.label, operation, reinterpret_cast<void *>(gate.address), live, gate.original, gate.replacement, error);
        }
        return false;
    };
    uint32_t current = 0;
    if (!nhk::safe_read(gate.address, std::as_writable_bytes(std::span(&current, 1))))
        return fail(1, "read", current, errno);
    const uint32_t desired = enabled ? gate.replacement : gate.original;
    const uint32_t expected = enabled ? gate.original : gate.replacement;
    if (current == desired) return true;
    if (current != expected) return fail(2, "instruction check", current, 0);
    const uintptr_t page = nhk::page_down(gate.address);
    const size_t size = nhk::host_page_size();
    if (mprotect(reinterpret_cast<void *>(page), size, PROT_READ | PROT_WRITE | PROT_EXEC) != 0)
        return fail(4, "write permission", current, errno);
    __atomic_store_n(reinterpret_cast<uint32_t *>(gate.address), desired, __ATOMIC_RELEASE);
    __builtin___clear_cache(reinterpret_cast<char *>(gate.address), reinterpret_cast<char *>(gate.address + 4));
    if (mprotect(reinterpret_cast<void *>(page), size, PROT_READ | PROT_EXEC) != 0)
        return fail(8, "restore permission", desired, errno);
    __android_log_print(ANDROID_LOG_INFO, kTag, "%s gate %s at %p %08x -> %08x",
        gate.label, enabled ? "enabled" : "restored", reinterpret_cast<void *>(gate.address), current, desired);
    return true;
}

bool multi_split_entry_matches(std::span<const uint32_t> code) {
    if (code.size() < 12) return false;
    // The Dart pool loads are image-specific. Keep the stable frame, null
    // singleton compare, and return epilogue; the call displacement is masked.
    if (code[0] != 0xa9bf79fd || code[1] != 0xaa0f03fd
        || (code[2] & 0xffc00000) != 0xf9400000
        || (code[3] & 0xffc00000) != 0xf9400000
        || (code[4] & 0xffc00000) != 0xf9400000
        || (code[5] & 0xffe0001f) != 0xeb00001f
        || (code[6] & 0xff00001f) != 0x54000000
        || (code[8] & 0xfc000000) != 0x94000000
        || (code[9] & 0xffc00000) != 0xb8400000) return false;
    return true;
}

void update_folder_background(const std::vector<nhk::ExecutableMapping> &mappings, bool enabled,
                              int32_t radius) {
    folder_background_radius.store(radius, std::memory_order_release);
    folder_background_enabled.store(enabled, std::memory_order_release);
    if (!enabled) return;

    // 8.01.03.308 / 8.01.03.311. Verify the ELF build ID and each call-site neighborhood
    // before making the children hook reachable. The three callback hooks stay
    // installed so an already-mounted backdrop can finish a transition.
    constexpr uintptr_t kBuildId = 0x1d8;
    struct FolderSite {
        uintptr_t rva;
        void (*entry)();
        std::array<uint32_t, 5> shape;
        const char *label;
    };
    struct FolderProfile {
        std::array<uint8_t, 16> build_id;
        std::array<FolderSite, 4> sites;
    };
    const std::array profiles{
        FolderProfile{
            {0x4f, 0x1b, 0xda, 0xed, 0x4b, 0x58, 0x78, 0x38, 0xfb, 0x2d, 0xd5, 0xed, 0x66, 0xcb, 0x8d, 0x6a},
            {{
                FolderSite{0x156e264, folder_background_progress, {0x6b10003f, 0x54000520, 0xb848b020, 0x8b1c8000, 0xf9402370}, "iOS folder progress"},
                FolderSite{0x156e2b4, folder_background_transform, {0x6b16001f, 0x54000360, 0xfc407020, 0xfc1f83a0, 0x941867dd}, "iOS folder transform"},
                FolderSite{0x156e2d0, folder_background_size, {0xf94f1361, 0xb8017001, 0x1e6e1000, 0xfc01b000, 0xf802b01f}, "iOS folder scale fallback"},
                FolderSite{0x1573e90, folder_background_children, {0xb800f020, 0xd2800080, 0xb800b020, 0x9414351c, 0xaa0003e1}, "iOS folder background"},
            }},
        },
        FolderProfile{
            {0x4f, 0x1b, 0xda, 0xed, 0x31, 0x75, 0xe7, 0xae, 0xfb, 0x2d, 0xd5, 0xed, 0xbb, 0x96, 0xc6, 0x2c},
            {{
                FolderSite{0x156cc44, folder_background_progress, {0x6b10003f, 0x54000520, 0xb848b020, 0x8b1c8000, 0xf9402370}, "iOS folder progress"},
                FolderSite{0x156cc94, folder_background_transform, {0x6b16001f, 0x54000360, 0xfc407020, 0xfc1f83a0, 0x94186714}, "iOS folder transform"},
                FolderSite{0x156ccb0, folder_background_size, {0xf94f1361, 0xb8017001, 0x1e6e1000, 0xfc01b000, 0xf802b01f}, "iOS folder scale fallback"},
                FolderSite{0x1572870, folder_background_children, {0xb800f020, 0xd2800080, 0xb800b020, 0x9414351e, 0xaa0003e1}, "iOS folder background"},
            }},
        },
    };
    for (const auto &map : mappings) {
        if (map.file_offset > 0x156e264 - 8) continue;
        const auto generation = nhk::generation_key(map);
        if (!generation) continue;
        const auto base = static_cast<uintptr_t>(generation->load_bias);
        std::array<uint8_t, 16> live_id{};
        if (!nhk::safe_read(base + kBuildId, std::as_writable_bytes(std::span(live_id)))) continue;
        const auto profile_it = std::ranges::find_if(profiles, [&](const FolderProfile &p) { return p.build_id == live_id; });
        if (profile_it == profiles.end()) continue;
        const auto &sites = profile_it->sites;
        if (map.file_offset > sites.front().rva - 8) continue;
        if (generation->load_bias > UINTPTR_MAX - sites.back().rva - 8) continue;
        const auto anchor = map.source_at(base + sites.front().rva, sizeof(uint32_t));
        if (!anchor) continue;

        std::array<size_t, 4> gate_indices{};
        bool ready = true;
        for (size_t i = 0; i < sites.size(); ++i) {
            const auto &site = sites[i];
            const auto address = base + site.rva;
            const auto source = source_at(mappings, address);
            if (!source || source->inode != anchor->inode || source->device_major != anchor->device_major
                || source->device_minor != anchor->device_minor || source->file_offset != site.rva) {
                ready = false;
                break;
            }
            const auto existing = std::ranges::find_if(folder_background_gates, [&](const NativeGate &gate) {
                return gate.address == address && gate.source == *source;
            });
            if (existing != folder_background_gates.end()) {
                gate_indices[i] = static_cast<size_t>(existing - folder_background_gates.begin());
                continue;
            }
            std::array<uint32_t, 5> live{};
            if (folder_background_gates.size() >= kMaxSlots
                || !nhk::safe_read(address - 8, std::as_writable_bytes(std::span(live))) || live != site.shape) {
                ready = false;
                break;
            }
            const auto branch = allocate_branch(address, reinterpret_cast<uintptr_t>(site.entry), address + 4);
            if (!branch || source_at(inventory(), address) != source) {
                ready = false;
                break;
            }
            gate_indices[i] = folder_background_gates.size();
            folder_background_gates.push_back({address, *source, site.shape[2], *branch, 0, site.label});
        }
        if (!ready) continue;
        for (const auto index : gate_indices) {
            if (!write_native_gate(folder_background_gates[index], true)) break;
        }
    }
}


// Resolve reviewed Dart functions as complete preimages. Normalize only patches
// owned by this implementation with the same backing file identity.
void update_widgets(const std::vector<nhk::ExecutableMapping> &mappings, uint32_t flags, unsigned tick) {
    bool picker_ready = false;
    // Do not transiently disable metadata on every observer pass. The previous
    // picker patch remains valid only while its mapping and live word still match.
    for (const auto &gate : widget_gates) {
        uint32_t live = 0;
        if (gate.widget_mask == 6 && (flags & 6) && source_at(mappings, gate.address) == gate.source
            && nhk::safe_read(gate.address, std::as_writable_bytes(std::span(&live, 1)))
            && live == gate.replacement) picker_ready = true;
    }
    const bool bridge_ready = update_widget_capabilities(flags, picker_ready);
    picker_ready = false;
    for (auto &gate : widget_gates) {
        if (source_at(mappings, gate.address) != gate.source) continue;
        const bool requested = (flags & gate.widget_mask) && (gate.widget_mask == 1 || bridge_ready);
        const bool applied = write_native_gate(gate, requested);
        if (gate.widget_mask == 6 && requested && applied) picker_ready = true;
    }
    update_widget_capabilities(flags, picker_ready);
    if (!flags || (tick >= 40 && tick % 10 != 0)) return;
    for (const auto &generation : nhk::runtime_generations(mappings)) {
        if (std::ranges::find(widget_rejected_generations, generation) != widget_rejected_generations.end()) continue;
        if (std::ranges::count_if(widget_gates, [&](const NativeGate &g) {
            return source_at(generation, g.address) == g.source;
        }) == 3) continue;
        size_t total = 0;
        for (const auto &m : generation) total += m.end - m.begin;
        if (total > nhk::kMaxExecutableCodeBytes) continue;
        struct Match { uintptr_t base; const home_widgets::Profile *profile; };
        std::vector<Match> matches;
        const auto preimage = [&](uintptr_t address, size_t size, uint64_t hash) {
            std::vector<uint32_t> words(size / 4);
            if (!source_at(generation, address) || !source_at(generation, address + size - 4)
                || !nhk::safe_read(address, std::as_writable_bytes(std::span(words)))) return false;
            for (const auto &gate : widget_gates)
                if (gate.address >= address && gate.address < address + size
                    && source_at(generation, gate.address) == gate.source
                    && words[(gate.address - address) / 4] == gate.replacement)
                    words[(gate.address - address) / 4] = gate.original;
            uint64_t h = 14695981039346656037ULL;
            for (const auto byte : std::as_bytes(std::span(words))) h = (h ^ std::to_integer<uint8_t>(byte)) * 1099511628211ULL;
            return h == hash;
        };
        for (const auto &m : generation) {
            std::vector<uint32_t> code((m.end - m.begin) / 4);
            if (!nhk::safe_read(m.begin, std::as_writable_bytes(std::span(code)))) continue;
            for (size_t i = 0; i + 8 <= code.size(); ++i) {
                if (code[i] != 0xa9bf79fd) continue;
                for (const auto &p : home_widgets::profiles) {
                    if (!std::equal(p.anchor.begin(), p.anchor.end(), code.begin() + i)) continue;
                    const uintptr_t address = m.begin + i * 4;
                    if (address < p.support) continue;
                    const uintptr_t base = address - p.support;
                    if (preimage(address, p.support_size, p.support_hash)
                        && preimage(base + p.picker, p.picker_size, p.picker_hash)) matches.push_back({base, &p});
                }
            }
        }
        if (matches.size() != 1) {
            // Unknown images are scanned once per mapping generation, rather
            // than allocating/scanning their complete code every five seconds.
            if (widget_rejected_generations.size() < nhk::kMaxExecutableMappings)
                widget_rejected_generations.push_back(generation);
            __android_log_print(ANDROID_LOG_WARN, kTag, "Widget Dart profile rejected: matches=%zu", matches.size());
            continue;
        }
        const auto &[base, profile] = matches[0];
        const auto add = [&](uintptr_t address, uint32_t original, uint32_t replacement, uint32_t mask) {
            const auto source = source_at(generation, address);
            if (!source || source_at(inventory(), address) != source
                || std::ranges::any_of(widget_gates, [&](const NativeGate &g) { return g.address == address && g.source == *source; })) return;
            widget_gates.push_back({address, *source, original, replacement, 0, "Widgets", false, mask});
        };
        for (const auto offset : profile->returns) {
            const uintptr_t address = base + profile->support + offset;
            if (std::ranges::any_of(widget_gates, [&](const NativeGate &g) { return g.address == address && source_at(generation,address) == g.source; })) continue;
            if (auto branch = allocate_branch(address, reinterpret_cast<uintptr_t>(widget_support_return)))
                add(address, 0xaa1d03ef, *branch, 1);
        }
        // TBNZ false -> Android inclusion. NOP falls through into the MIUI
        // exclusion path and hides providers. Preserve the false successor.
        add(base + profile->picker + profile->picker_gate, 0x37200a00, 0x14000050, 6);
    }
}



void resolve_multi_split(const std::vector<nhk::ExecutableMapping> &mappings) {
    for (const auto &generation : nhk::runtime_generations(mappings)) {
        const uint64_t fp = generation_fingerprint(generation);
        if (scanned_multi_split_gens.contains(fp)) continue;
        scanned_multi_split_gens[fp] = true;
        std::vector<uintptr_t> supports;
        for (const auto &mapping : generation) {
            const size_t bytes = mapping.end - mapping.begin;
            if (bytes < home_native_dock::kNewerSupportShape.size() * 4) continue;
            std::vector<uint32_t> code(bytes / sizeof(uint32_t));
            if (!nhk::safe_read(mapping.begin, std::as_writable_bytes(std::span(code)))) continue;
            for (size_t i = 0; i + home_native_dock::kNewerSupportShape.size() <= code.size(); ++i)
                if (home_native_dock::matches(std::span(code).subspan(i), home_native_dock::kNewerSupportShape))
                    supports.push_back(mapping.begin + i * sizeof(uint32_t));
        }
        // The 8.01.02.7748 support predicate is the unique image anchor used
        // by the existing Dock resolver. Unknown/rebuilt images are refused.
        if (supports.size() != 1 || supports[0] < home_native_dock::kNewestSupportRva) continue;
        const uintptr_t base = supports[0] - home_native_dock::kNewestSupportRva;
        const uintptr_t target = base + 0x1690b5c;
        std::array<uint32_t, 12> live{};
        const auto source = source_at(generation, target);
        if (!source || !nhk::safe_read(target, std::as_writable_bytes(std::span(live)))
            || !multi_split_entry_matches(live)) continue;
        if (std::ranges::any_of(native_gates, [&](const NativeGate &gate) {
                return gate.address == target && gate.source == *source;
            })) continue;
        const auto branch = allocate_branch(target, reinterpret_cast<uintptr_t>(multi_split_support_return));
        if (!branch || source_at(inventory(), target) != source) continue;
        native_gates.push_back({target, *source, live[0], *branch, 0, "Multiple split", true});
        __android_log_print(ANDROID_LOG_INFO, kTag,
            "Multiple split support resolver matched 8.01.02.7748 at %p", reinterpret_cast<void *>(target));
    }
}

void publish_effect(const EffectSlot &slot, const folder_spacing::MaterialSettings &settings) {
    const bool enabled = slot.native_parameter ? settings.native_dock_enabled : slot.dock ? settings.dock_enabled : settings.enabled;
    if (!enabled) __atomic_store_n(slot.data, uint64_t{0}, __ATOMIC_RELEASE);
    // Brightness uses a direct stock ratio. Four other strength controls use
    // the opposite direction, with 100% retaining the stock value. The shader's
    // alpha is transparency, so opacity needs an absolute complement in [0,1].
    const double value = slot.native_parameter == 4 ? settings.native_dock_padding
        : slot.native_parameter ? settings.native_dock_radius
        : slot.dock ? settings.dock_offset
        : slot.parameter == 5 ? 1.0 - settings.percent[5] / 100.0
        : slot.parameter == 4 ? settings.percent[slot.parameter] / 100.0
        : 2.0 - settings.percent[slot.parameter] / 100.0;
    const uint64_t bits = slot.native_parameter == 1 ? slot.class_headers[settings.native_dock_style - 1] : std::bit_cast<uint64_t>(value);
    __atomic_store_n(slot.data + 1, bits, __ATOMIC_RELEASE);
    if (enabled) __atomic_store_n(slot.data, uint64_t{1}, __ATOMIC_RELEASE);
}

void publish_full_glass(const EffectSlot &slot, const folder_spacing::MaterialSettings &settings) {
    const size_t p = slot.parameter;
    const std::array<folder_spacing::FullGlassRecord, 2> records{settings.desktop_glass, settings.dock_glass};
    for (size_t r = 0; r < records.size(); ++r) {
        uint64_t *data = slot.data + r * 5;
        __atomic_store_n(data, uint64_t{0}, __ATOMIC_RELEASE);
        const int delta = p == 0 ? records[r].values[p] - 100 : p == 11 ? -records[r].values[p] : records[r].values[p];
        const double factor = 1.0 + delta / 100.0;
        const double fallback = p == 0 ? 0.0 : delta / 100.0;
        __atomic_store_n(data+1, std::bit_cast<uint64_t>(factor), __ATOMIC_RELEASE);
        __atomic_store_n(data+2, std::bit_cast<uint64_t>(fallback), __ATOMIC_RELEASE);
        __atomic_store_n(data+3, std::bit_cast<uint64_t>(home_full_glass::kMinimum[p]), __ATOMIC_RELEASE);
        __atomic_store_n(data+4, std::bit_cast<uint64_t>(home_full_glass::kMaximum[p]), __ATOMIC_RELEASE);
        if (settings.full_glass_present && records[r].enabled && delta != 0)
            __atomic_store_n(data, uint64_t{1}, __ATOMIC_RELEASE);
    }
}

void install_full_glass(uintptr_t v7, const std::vector<nhk::ExecutableMapping> &generation,
        const folder_spacing::MaterialSettings &settings) {
    using namespace home_full_glass;
    uintptr_t base = 0;
    const Profile *selected = nullptr;
    const auto verify = [&](uintptr_t rva, const auto &shape) {
        std::vector<uint32_t> live(shape.size());
        if (!source_at(generation, base+rva) || !nhk::safe_read(base+rva, std::as_writable_bytes(std::span(live)))) return false;
        for (const auto &slot : full_glass_slots) {
            if (slot.address < base+rva || slot.address >= base+rva+live.size()*4
                || source_at(generation,slot.address) != slot.source) continue;
            auto &word = live[(slot.address-base-rva)/4];
            if (word == slot.branch) word = slot.original;
        }
        return home_full_glass::matches(live,shape);
    };
    for (const auto &candidate : kProfiles) {
        if (v7 < candidate.v7) continue;
        base = v7 - candidate.v7;
        if (verify(candidate.constructor,kConstructorShape) && verify(candidate.factory_tail,candidate.factory_tail_shape)
            && verify(candidate.dark_call,candidate.dark_shape) && verify(candidate.light_call,candidate.light_shape)) {
            if (selected) return; // Refuse an ambiguous profile.
            selected = &candidate;
        }
    }
    if (!selected) return;
    const auto &profile = *selected;
    base = v7 - profile.v7;
    // Confirm both Dock builders call this factory, and the factory this exact
    // constructor. A BL-shaped instruction alone is not an ABI proof.
    for (const auto &[rva, target] : std::array<std::pair<uintptr_t,uintptr_t>,3>{{
            {profile.dark_return-4,profile.factory}, {profile.light_return-4,profile.factory}, {profile.factory_call,profile.constructor}}}) {
        uint32_t call=0;
        if (!nhk::safe_read(base+rva,std::as_writable_bytes(std::span(&call,1)))
            || home_native_dock::call_target(base+rva,call) != base+target) return;
    }
    for (const auto &field : kFields) {
        const uintptr_t address=base+profile.constructor+field.index*4;
        const auto source=source_at(generation,address);
        if (!source || full_glass_slots.size() >= 60 || std::ranges::any_of(full_glass_slots,[&](const EffectSlot &s) {
                return s.address==address && s.source==*source;
            })) continue;
        uint32_t live=0;
        if (source_at(inventory(),address)!=source || !nhk::safe_read(address,std::as_writable_bytes(std::span(&live,1)))
            || live!=kConstructorShape[field.index]) continue;
        auto slot=make_effect(address,*source,live,field.parameter,field.reg,false,false,5);
        if (!slot) continue;
        __atomic_store_n(slot->data+10,uint64_t{base+profile.dark_return},__ATOMIC_RELEASE);
        __atomic_store_n(slot->data+11,uint64_t{base+profile.light_return},__ATOMIC_RELEASE);
        __atomic_store_n(slot->data+12,uint64_t{base+profile.factory_call+4},__ATOMIC_RELEASE);
        publish_full_glass(*slot,settings);
        full_glass_slots.push_back(*slot);
        if (source_at(inventory(),address)==source) write_effect(*slot,true);
    }
}

void update_effects(const std::vector<nhk::ExecutableMapping> &mappings,
        const folder_spacing::MaterialSettings &requested,
        const folder_spacing::MultiSplitSettings &multi_split, unsigned tick) {
    auto settings = requested;
    if (settings.native_dock_enabled && settings.native_dock_style == 1)
        settings.native_dock_enabled = dock_reveal_allows_dock();
    if (multi_split.enabled) resolve_multi_split(mappings);
    for (auto &gate : native_gates)
        if (source_at(mappings, gate.address) == gate.source)
            write_native_gate(gate, gate.multi_split ? multi_split.enabled : settings.native_dock_enabled);
    for (const auto &slot : effect_slots) {
        publish_effect(slot, settings); // disable gate before restoring code
        if (source_at(mappings, slot.address) == slot.source)
            write_effect(slot, slot.native_parameter ? settings.native_dock_enabled : slot.dock ? settings.dock_enabled : settings.enabled);
    }
    const bool full_enabled = settings.full_glass_present && (settings.desktop_glass.enabled || settings.dock_glass.enabled);
    for (const auto &slot : full_glass_slots) {
        publish_full_glass(slot,settings);
        if (source_at(mappings,slot.address)==slot.source) write_effect(slot,full_enabled);
    }
    if ((!settings.enabled && !settings.dock_enabled && !settings.native_dock_enabled && !multi_split.enabled && !full_enabled)
        || (tick >= 40 && tick % 10 != 0)) return;
    for (const auto &generation : nhk::runtime_generations(mappings)) {
        size_t total = 0;
        for (const auto &mapping : generation) total += mapping.end - mapping.begin;
        if (total > nhk::kMaxExecutableCodeBytes) continue;
        const auto known = [&](bool dock) {
            return std::ranges::count_if(effect_slots, [&](const EffectSlot &slot) {
                return slot.native_parameter == 0 && slot.dock == dock && source_at(generation, slot.address) == slot.source;
            });
        };
        const bool want_glass = settings.enabled && known(false) != home_effects::kGlassFields.size();
        const bool want_full = full_enabled && std::ranges::count_if(full_glass_slots,[&](const EffectSlot &s) {
            return source_at(generation,s.address)==s.source;
        }) != home_full_glass::kFields.size();
        const bool want_dock = settings.dock_enabled && known(true) != 1;
        const bool want_native = settings.native_dock_enabled && std::ranges::count_if(effect_slots, [&](const EffectSlot &s) {
            return s.native_parameter != 0 && source_at(generation,s.address) == s.source;
        }) < 4;
        const uint32_t want_mask = (want_glass ? 1u : 0u) | (want_full ? 2u : 0u)
            | (want_dock ? 4u : 0u) | (want_native ? 8u : 0u);
        if (want_mask == 0) continue;
        // 同一不可变运行期镜像若已完成对应特性的完整特征码探测，不再重复做几十 MB 全量扫描
        const uint64_t fp = generation_fingerprint(generation);
        uint32_t &done_mask = scanned_effects_mask[fp];
        const uint32_t pending = want_mask & ~done_mask;
        if (pending == 0) continue;
        done_mask |= pending;
        const bool need_glass = (pending & 1u) != 0;
        const bool need_full = (pending & 2u) != 0;
        const bool need_dock = (pending & 4u) != 0;
        const bool need_native = (pending & 8u) != 0;
        std::vector<uintptr_t> glass, dock, gates, supports, new_supports, newer_supports, strategies, glass_radii, advanced_radii, paddings;
        std::vector<uintptr_t> release8583_supports;
        std::vector<uintptr_t> release8583_strategies, release8583_glass_radii,
            release8583_advanced_radii, release8583_paddings;
        std::vector<uintptr_t> release8593_strategies, release8593_glass_radii, release8593_advanced_radii;
        using namespace home_native_dock;
        constexpr std::array no_label_shapes{kNoLabelLayoutShape, kNoLabelOffsetShape, kNoLabelPositionShape};
        constexpr std::array r308_no_label_shapes{kNoLabelLayoutShape, kRelease308NoLabelOffsetShape, kNoLabelPositionShape};
        std::array<std::vector<std::pair<uintptr_t, uintptr_t>>, no_label_shapes.size()> no_label_calls;
        std::vector<std::pair<uintptr_t, uintptr_t>> r308_no_label_offset_calls;
        std::vector<uintptr_t> modern_backgrounds, modern_strategies, modern_glass_radii,
            modern_advanced_radii, modern_paddings;
        std::vector<uintptr_t> release308_gates, release308_strategies, release308_glass_radii,
            release308_advanced_radii, release308_paddings;
        std::vector<uintptr_t> release311_strategies, release311_glass_radii,
            release311_advanced_radii, release311_paddings;
        struct ModernPaddingRead { uintptr_t address; uint32_t original; uint32_t reg; };
        std::vector<ModernPaddingRead> modern_padding_reads, release308_padding_reads, release311_padding_reads;
        for (const auto &mapping : generation) {
            std::vector<uint32_t> code((mapping.end - mapping.begin) / 4);
            if (!nhk::safe_read(mapping.begin, std::as_writable_bytes(std::span(code)))) continue;
            for (const auto &slot : effect_slots) {
                if (mapping.source_at(slot.address, 4) != slot.source) continue;
                const size_t at = (slot.address - mapping.begin) / 4;
                if (code[at] == slot.branch) code[at] = slot.original;
            }
            for (const auto &gate : native_gates) {
                if (mapping.source_at(gate.address, 4) != gate.source) continue;
                const size_t at = (gate.address - mapping.begin) / 4;
                if (code[at] == gate.replacement) code[at] = gate.original;
            }
            for (size_t i = 0; i < code.size(); ++i) {
                const auto candidate = std::span(code).subspan(i);
                if (need_native && code[i] == home_native_dock::kGateShape[0]
                    && home_native_dock::matches(candidate,home_native_dock::kGateShape)) gates.push_back(mapping.begin+i*4);
                if (need_native && code[i] == home_native_dock::kRelease308GateShape[0]
                    && home_native_dock::matches(candidate,home_native_dock::kRelease308GateShape)) release308_gates.push_back(mapping.begin+i*4);
                if (need_native && code[i] == home_native_dock::kSupportShape[0]
                    && home_native_dock::matches(candidate,home_native_dock::kSupportShape)) supports.push_back(mapping.begin+i*4);
                if (need_native && code[i] == home_native_dock::kNewSupportShape[0]
                    && home_native_dock::matches(candidate,home_native_dock::kNewSupportShape)) new_supports.push_back(mapping.begin+i*4);
                if (need_native && code[i] == home_native_dock::kNewerSupportShape[0]
                    && home_native_dock::matches(candidate,home_native_dock::kNewerSupportShape)) newer_supports.push_back(mapping.begin+i*4);
                if (need_native && code[i] == home_native_dock::kRelease8583SupportShape[0]
                    && home_native_dock::matches(candidate,home_native_dock::kRelease8583SupportShape))
                    release8583_supports.push_back(mapping.begin+i*4);
                if (need_native && code[i] == kModernBackgroundShape[0] && matches(candidate, kModernBackgroundShape))
                    modern_backgrounds.push_back(mapping.begin + (i + 2) * 4);
                if (need_native && code[i] == kModernPaddingReadShape[0] && matches(candidate, kModernPaddingReadShape)) {
                    if (const auto unbox = find_padding_unbox(candidate.subspan(kModernPaddingReadShape.size())))
                        modern_padding_reads.push_back({
                            mapping.begin + (i + kModernPaddingReadShape.size() + unbox->offset) * 4,
                            unbox->word,
                            unbox->reg,
                        });
                }
                if (need_native && code[i] == kRelease308PaddingReadShape[0] && matches(candidate, kRelease308PaddingReadShape)) {
                    if (const auto unbox = find_padding_unbox(candidate.subspan(kRelease308PaddingReadShape.size())))
                        release308_padding_reads.push_back({
                            mapping.begin + (i + kRelease308PaddingReadShape.size() + unbox->offset) * 4,
                            unbox->word,
                            unbox->reg,
                        });
                }
                if (need_native && code[i] == kRelease311PaddingReadShape[0] && matches(candidate, kRelease311PaddingReadShape)) {
                    if (const auto unbox = find_padding_unbox(candidate.subspan(kRelease311PaddingReadShape.size())))
                        release311_padding_reads.push_back({
                            mapping.begin + (i + kRelease311PaddingReadShape.size() + unbox->offset) * 4,
                            unbox->word,
                            unbox->reg,
                        });
                }
                if (need_native && (code[i] & 0xfc000000) == 0x94000000 && i + 1 < code.size()) {
                    for (size_t role = 0; role < no_label_shapes.size(); ++role) {
                        const auto &shape = no_label_shapes[role];
                        if (code[i + 1] != shape[1] || !matches(candidate, shape)) continue;
                        const uintptr_t call = mapping.begin + i * 4;
                        no_label_calls[role].emplace_back(call + 4, call_target(call, code[i]));
                    }
                    if (code[i + 1] == kRelease308NoLabelOffsetShape[1] && matches(candidate, kRelease308NoLabelOffsetShape)) {
                        const uintptr_t call = mapping.begin + i * 4;
                        r308_no_label_offset_calls.emplace_back(call + 4, call_target(call, code[i]));
                    }
                }
                if (code[i] != 0xa9bf79fd) continue;
                if ((need_glass || need_full) && home_effects::matches_glass(candidate)) glass.push_back(mapping.begin + i * 4);
                if (need_dock && home_effects::matches_dock(candidate)) dock.push_back(mapping.begin + i * 4);
                if (need_native) {
                    if(home_native_dock::matches(candidate,home_native_dock::kStrategyShape)) strategies.push_back(mapping.begin+i*4);
                    if(home_native_dock::matches(candidate,home_native_dock::kGlassRadiusShape)) glass_radii.push_back(mapping.begin+i*4);
                    if(home_native_dock::matches(candidate,home_native_dock::kAdvancedRadiusShape)) advanced_radii.push_back(mapping.begin+i*4);
                    if(home_native_dock::matches(candidate,home_native_dock::kPaddingShape)) paddings.push_back(mapping.begin+i*4);
                    if(home_native_dock::matches(candidate,home_native_dock::kRelease8583StrategyShape)) release8583_strategies.push_back(mapping.begin+i*4);
                    if(home_native_dock::matches(candidate,home_native_dock::kRelease8583GlassRadiusShape)) release8583_glass_radii.push_back(mapping.begin+i*4);
                    if(home_native_dock::matches(candidate,home_native_dock::kRelease8583AdvancedRadiusShape)) release8583_advanced_radii.push_back(mapping.begin+i*4);
                    if(home_native_dock::matches(candidate,home_native_dock::kRelease8583PaddingShape)) release8583_paddings.push_back(mapping.begin+i*4);
                    if(home_native_dock::matches(candidate,home_native_dock::kRelease8593StrategyShape)) release8593_strategies.push_back(mapping.begin+i*4);
                    if(home_native_dock::matches(candidate,home_native_dock::kRelease8593GlassRadiusShape)) release8593_glass_radii.push_back(mapping.begin+i*4);
                    if(home_native_dock::matches(candidate,home_native_dock::kRelease8593AdvancedRadiusShape)) release8593_advanced_radii.push_back(mapping.begin+i*4);
                    if (matches(candidate, kModernStrategyShape)) modern_strategies.push_back(mapping.begin + i * 4);
                    if (matches(candidate, kModernGlassRadiusShape)) modern_glass_radii.push_back(mapping.begin + i * 4);
                    if (matches(candidate, kModernAdvancedRadiusShape)) modern_advanced_radii.push_back(mapping.begin + i * 4);
                    if (matches(candidate, kModernPaddingShape)) modern_paddings.push_back(mapping.begin + i * 4);
                    if (matches(candidate, kRelease308StrategyShape)) release308_strategies.push_back(mapping.begin + i * 4);
                    if (matches(candidate, kRelease308GlassRadiusShape)) release308_glass_radii.push_back(mapping.begin + i * 4);
                    if (matches(candidate, kRelease308AdvancedRadiusShape)) release308_advanced_radii.push_back(mapping.begin + i * 4);
                    if (matches(candidate, kRelease308PaddingShape)) release308_paddings.push_back(mapping.begin + i * 4);
                    if (matches(candidate, kRelease311StrategyShape)) release311_strategies.push_back(mapping.begin + i * 4);
                    if (matches(candidate, kRelease311GlassRadiusShape)) release311_glass_radii.push_back(mapping.begin + i * 4);
                    if (matches(candidate, kRelease311AdvancedRadiusShape)) release311_advanced_radii.push_back(mapping.begin + i * 4);
                    if (matches(candidate, kRelease311PaddingShape)) release311_paddings.push_back(mapping.begin + i * 4);
                }
            }
        }
        if (need_native)
            __android_log_print(ANDROID_LOG_INFO, kTag,
                "Native Dock scan: legacy_gates=%zu r308_gates=%zu release8583_support=%zu modern_bg=%zu r308_strat=%zu r308_glass=%zu r308_adv=%zu r308_pad=%zu r308_pad_reads=%zu",
                gates.size(), release308_gates.size(), release8583_supports.size(), modern_backgrounds.size(),
                release308_strategies.size(), release308_glass_radii.size(), release308_advanced_radii.size(),
                release308_paddings.size(), release308_padding_reads.size());
        // Refuse unsupported/ambiguous bodies; never derive an address from
        // load_bias, which includes the ZIP container offset for APK images.
        const auto install = [&](uintptr_t base, auto shape, size_t index,
                size_t parameter, uint32_t reg, bool ior, bool is_dock) {
            const uintptr_t address = base + index * 4;
            const auto source = source_at(generation, address);
            if (!source || effect_slots.size() >= 64) return;
            if (std::ranges::any_of(effect_slots, [&](const EffectSlot &s) {
                return s.address == address && s.source == *source;
            })) return;
            const auto fresh = inventory();
            if (source_at(fresh, address) != source) return;
            std::vector<uint32_t> live(shape.size());
            if (!nhk::safe_read(base, std::as_writable_bytes(std::span(live)))) return;
            for (const auto &s : effect_slots) {
                if (s.address >= base && s.address < base + live.size() * 4 && source_at(fresh, s.address) == s.source) {
                    const size_t at = (s.address - base) / 4;
                    if (live[at] == s.branch) live[at] = s.original;
                }
            }
            if (!(is_dock ? home_effects::matches_dock(live) : home_effects::matches_glass(live))) return;
            auto slot = make_effect(address, *source, live[index], parameter, reg, ior, is_dock);
            if (!slot) return;
            publish_effect(*slot, settings);
            if (source_at(inventory(), address) != source) return;
            effect_slots.push_back(*slot);
            if (write_effect(*slot, true)) __android_log_print(ANDROID_LOG_INFO, kTag,
                "%s parameter %zu installed at %p", is_dock ? "Dock icon offset" : "Soft glass", parameter, reinterpret_cast<void *>(address));
        };
        if (need_full && glass.size()==1) install_full_glass(glass[0],generation,settings);
        if (need_glass && glass.size() == 1) for (const auto &field : home_effects::kGlassFields)
            install(glass[0], std::span(home_effects::kGlassShape), field.index, field.parameter, field.reg, field.refractive_index, false);
        if (dock.size() == 1) install(dock[0], std::span(home_effects::kDockShape), home_effects::kDockReturnIndex, 0, 0, false, true);
        // The Dock capability branch is independent from the optional
        // material parameter constructors. Install it as soon as its unique
        // guarded body is found; requiring every secondary body used to make
        // the native Dock silently miss on this launcher build.
        if (need_native && gates.size() == 1) {
            const uintptr_t address = gates[0] + 2 * 4;
            const auto source = source_at(generation, address);
            if (source && source_at(inventory(), address) == source
                && !std::ranges::any_of(native_gates, [&](const NativeGate &s) {
                    return s.address == address && s.source == *source;
                })) {
                native_gates.push_back({address, *source, home_native_dock::kGateShape[2], 0xd503201f});
                __android_log_print(ANDROID_LOG_INFO, kTag,
                    "Native Dock capability gate found at %p", reinterpret_cast<void *>(address));
            }
        }
        if (need_native && release308_gates.size() == 1) {
            const uintptr_t address = release308_gates[0] + 2 * 4;
            const auto source = source_at(generation, address);
            if (source && source_at(inventory(), address) == source
                && !std::ranges::any_of(native_gates, [&](const NativeGate &s) {
                    return s.address == address && s.source == *source;
                })) {
                native_gates.push_back({address, *source, home_native_dock::kRelease308GateShape[2], 0xd503201f});
                __android_log_print(ANDROID_LOG_INFO, kTag,
                    "Native Dock 308 capability gate found at %p", reinterpret_cast<void *>(address));
            }
        }
        if (need_native && supports.size() == 1) {
            const uintptr_t address = supports[0] + 2 * 4;
            const auto source = source_at(generation, address);
            if (source && source_at(inventory(), address) == source
                && !std::ranges::any_of(native_gates, [&](const NativeGate &s) {
                    return s.address == address && s.source == *source;
                })) {
                native_gates.push_back({address, *source, home_native_dock::kSupportShape[2], 0xd503201f});
                __android_log_print(ANDROID_LOG_INFO, kTag,
                    "Native Dock support predicate found at %p", reinterpret_cast<void *>(address));
            }
        }
        // 8.01.02.6245 and later keep the same support predicate semantics but
        // moved the actual Dock background decision into _DockBackgroundViewState.build.
        // Anchor the new targets to that predicate instead of guessing a load bias.
        const auto add_gate = [&](uintptr_t address, uint32_t original, uint32_t replacement,
                const char *label, std::span<const uint32_t> shape = {}) {
            const auto source = source_at(generation, address);
            if (!source || std::ranges::any_of(native_gates, [&](const NativeGate &s) {
                return s.address == address && s.source == *source;
            })) return;
            uint32_t live = 0;
            if (source_at(inventory(), address) != source
                || !nhk::safe_read(address, std::as_writable_bytes(std::span(&live, 1)))) return;
            // Count repeated discovery failures once for each instruction in a
            // mapped image. The worker retries, but must not flood logcat.
            static std::map<std::pair<uintptr_t, uint32_t>, bool> reported;
            const auto mismatch = [&] {
                if (reported.emplace(std::pair{address, live}, true).second)
                    __android_log_print(ANDROID_LOG_WARN, kTag,
                        "Native Dock %s rejected at %p live=%08x expected=%08x replacement=%08x",
                        label, reinterpret_cast<void *>(address), live, original, replacement);
            };
            if (live != original) { mismatch(); return; }
            if (!shape.empty()) {
                std::array<uint32_t, 6> context{};
                if (shape.size() != context.size() || !source_at(generation, address - 4)
                    || !source_at(generation, address + 16)
                    || !nhk::safe_read(address - 4, std::as_writable_bytes(std::span(context)))) return;
                for (size_t i = 0; i < context.size(); ++i) {
                    const uint32_t mask = (shape[i] & 0xfc000000) == 0x94000000 ? 0xfc000000 : 0xffffffff;
                    if ((context[i] & mask) != (shape[i] & mask)) { mismatch(); return; }
                }
            }
            native_gates.push_back({address, *source, original, replacement});
            __android_log_print(ANDROID_LOG_INFO, kTag,
                "Native Dock %s validated at %p live=%08x replacement=%08x",
                label, reinterpret_cast<void *>(address), live, replacement);
        };
        if (need_native && new_supports.size() == 1) {
            const uintptr_t base = new_supports[0] - home_native_dock::kNewSupportRva;
            // The support predicate's TBZ branches to the fallback object when
            // the capability bit is clear. Jump over that fallback to the
            // supported object path (the ADD immediately after TBZ). The old
            // +3 target entered the fallback path and made the Dock invisible
            // on the new launcher.
            add_gate(new_supports[0] + 8, home_native_dock::kNewSupportShape[2], 0x14000001, "support");
            add_gate(base + home_native_dock::kNewBackgroundGateRva, 0x37200101, 0x14000008, "background");
            // The new launcher computes the Dock bounds through backgroundLayout.
            // Select Dart true's fallthrough in all three Dock-only callers.
            add_gate(base + home_native_dock::kNewNoLabelLayoutGateRva, 0x37200220,
                home_native_dock::kNoLabelFallthrough, "no-label-layout", home_native_dock::kNoLabelLayoutShape);
            add_gate(base + home_native_dock::kNewNoLabelOffsetGateRva, 0x37200160,
                home_native_dock::kNoLabelFallthrough, "no-label-offset", home_native_dock::kNoLabelOffsetShape);
            add_gate(base + home_native_dock::kNewNoLabelPositionGateRva, 0x372000a0,
                home_native_dock::kNoLabelFallthrough, "no-label-position", home_native_dock::kNoLabelPositionShape);
        }
        // 8.01.02.7722 keeps the same generated bodies, but the support
        // predicate and background builder moved. Resolve the newer anchor from
        // its own signature instead of applying old RVAs to the wrong image.
        if (need_native && newer_supports.size() == 1) {
            struct LayoutRvas {
                uintptr_t support;
                uintptr_t background;
                uintptr_t layout;
                uintptr_t offset;
                uintptr_t position;
                const char *label;
            };
            const std::array candidates{
                LayoutRvas{home_native_dock::kNewerSupportRva,
                    home_native_dock::kNewerBackgroundGateRva,
                    home_native_dock::kNewerNoLabelLayoutGateRva,
                    home_native_dock::kNewerNoLabelOffsetGateRva,
                    home_native_dock::kNewerNoLabelPositionGateRva, "8.01.02.7722"},
                LayoutRvas{home_native_dock::kNewestSupportRva,
                    home_native_dock::kNewestBackgroundGateRva,
                    home_native_dock::kNewestNoLabelLayoutGateRva,
                    home_native_dock::kNewestNoLabelOffsetGateRva,
                    home_native_dock::kNewestNoLabelPositionGateRva, "8.01.02.7748"},
            };
            const auto valid_candidate = [&](const LayoutRvas &rvas) {
                if (newer_supports[0] < rvas.support) return false;
                const uintptr_t base = newer_supports[0] - rvas.support;
                const std::array<std::pair<uintptr_t, uint32_t>, 4> checks{{
                    {base + rvas.background, 0x37200101},
                    {base + rvas.layout, 0x37200220},
                    {base + rvas.offset, 0x37200160},
                    {base + rvas.position, 0x372000a0},
                }};
                for (const auto &[address, expected] : checks) {
                    uint32_t live = 0;
                    if (!source_at(generation, address)
                        || source_at(inventory(), address) != source_at(generation, address)
                        || !nhk::safe_read(address, std::as_writable_bytes(std::span(&live, 1)))
                        || live != expected) return false;
                }
                return true;
            };
            const LayoutRvas *selected = nullptr;
            for (const auto &candidate : candidates) {
                if (valid_candidate(candidate)) {
                    selected = &candidate;
                    break;
                }
            }
            if (!selected) {
                __android_log_print(ANDROID_LOG_WARN, kTag,
                    "Native Dock support matched but no known layout variant validated at %p",
                    reinterpret_cast<void *>(newer_supports[0]));
                continue;
            }
            const uintptr_t base = newer_supports[0] - selected->support;
            __android_log_print(ANDROID_LOG_INFO, kTag,
                "Native Dock layout variant %s validated (base=%p)", selected->label,
                reinterpret_cast<void *>(base));
            add_gate(newer_supports[0] + 8, home_native_dock::kNewerSupportShape[2], 0x14000001, "support");
            add_gate(base + selected->background, 0x37200101, 0x14000008, "background");
            add_gate(base + selected->layout, 0x37200220,
                home_native_dock::kNoLabelFallthrough, "no-label-layout", home_native_dock::kNoLabelLayoutShape);
            add_gate(base + selected->offset, 0x37200160,
                home_native_dock::kNoLabelFallthrough, "no-label-offset", home_native_dock::kNoLabelOffsetShape);
            add_gate(base + selected->position, 0x372000a0,
                home_native_dock::kNoLabelFallthrough, "no-label-position", home_native_dock::kNoLabelPositionShape);
        }
        const bool release311_layout = need_native && release8583_supports.size() == 1
            && release308_gates.size() == 1 && modern_backgrounds.size() == 1
            && release311_strategies.size() == 1 && release311_glass_radii.size() == 1
            && release311_advanced_radii.size() == 1 && release311_paddings.size() == 1
            && no_label_calls[0].size() == 1 && r308_no_label_offset_calls.size() == 1 && no_label_calls[2].size() == 1
            && no_label_calls[0][0].second == r308_no_label_offset_calls[0].second
            && no_label_calls[0][0].second == no_label_calls[2][0].second
            && source_at(generation, no_label_calls[0][0].second);
        const bool release308_layout = !release311_layout && need_native && release8583_supports.size() == 1
            && release308_gates.size() == 1 && modern_backgrounds.size() == 1
            && release308_strategies.size() == 1 && release308_glass_radii.size() == 1
            && release308_advanced_radii.size() == 1 && release308_paddings.size() == 1
            && no_label_calls[0].size() == 1 && r308_no_label_offset_calls.size() == 1 && no_label_calls[2].size() == 1
            && no_label_calls[0][0].second == r308_no_label_offset_calls[0].second
            && no_label_calls[0][0].second == no_label_calls[2][0].second
            && source_at(generation, no_label_calls[0][0].second);
        if (release311_layout || release308_layout) {
            __android_log_print(ANDROID_LOG_INFO, kTag, "Native Dock layout matched %s by code signatures",
                release311_layout ? "8.01.03.311" : "8.01.03.308");
            add_gate(release8583_supports[0] + 8, kRelease8583SupportShape[2], 0x14000001, "support");
            add_gate(modern_backgrounds[0], kModernBackgroundShape[2], 0x14000008, "background");
            add_gate(no_label_calls[0][0].first, r308_no_label_shapes[0][1], kNoLabelFallthrough,
                "no-label-layout", r308_no_label_shapes[0]);
            add_gate(r308_no_label_offset_calls[0].first, r308_no_label_shapes[1][1], kNoLabelFallthrough,
                "no-label-offset", r308_no_label_shapes[1]);
            add_gate(no_label_calls[2][0].first, r308_no_label_shapes[2][1], kNoLabelFallthrough,
                "no-label-position", r308_no_label_shapes[2]);
        }
        // The three Dock label callers must share a predicate in this image.
        // Unique layout and material signatures let compatible builds move
        // functions without requiring a new set of release offsets.
        const bool modern_layout = !release311_layout && !release308_layout && need_native && release8583_supports.size() == 1
            && gates.size() == 1 && modern_backgrounds.size() == 1
            && modern_strategies.size() == 1 && modern_glass_radii.size() == 1
            && modern_advanced_radii.size() == 1 && modern_paddings.size() == 1
            && std::ranges::all_of(no_label_calls, [](const auto &calls) { return calls.size() == 1; })
            && no_label_calls[0][0].second == no_label_calls[1][0].second
            && no_label_calls[0][0].second == no_label_calls[2][0].second
            && source_at(generation, no_label_calls[0][0].second);
        if (modern_layout) {
            __android_log_print(ANDROID_LOG_INFO, kTag, "Native Dock layout matched by code signatures");
            add_gate(release8583_supports[0] + 8, kRelease8583SupportShape[2], 0x14000001, "support");
            add_gate(modern_backgrounds[0], kModernBackgroundShape[2], 0x14000008, "background");
            constexpr std::array labels{"no-label-layout", "no-label-offset", "no-label-position"};
            for (size_t role = 0; role < no_label_shapes.size(); ++role)
                add_gate(no_label_calls[role][0].first, no_label_shapes[role][1], kNoLabelFallthrough,
                    labels[role], no_label_shapes[role]);
        }
        // 8583 and 8593 share the support bytes. Choose exactly one complete
        // layout; a shared predicate alone must never select another image's RVAs.
        bool release8593 = false;
        if (need_native && !release311_layout && !release308_layout && !modern_layout && release8583_supports.size() == 1) {
            struct Layout {
                uintptr_t support, background, layout, offset, position;
                const char *name;
                bool is8593;
            };
            const std::array layouts{
                Layout{home_native_dock::kRelease8583SupportRva,
                    home_native_dock::kRelease8583BackgroundGateRva,
                    home_native_dock::kRelease8583NoLabelLayoutGateRva,
                    home_native_dock::kRelease8583NoLabelOffsetGateRva,
                    home_native_dock::kRelease8583NoLabelPositionGateRva, "8.01.02.8583", false},
                Layout{home_native_dock::kRelease8593SupportRva,
                    home_native_dock::kRelease8593BackgroundGateRva,
                    home_native_dock::kRelease8593NoLabelLayoutGateRva,
                    home_native_dock::kRelease8593NoLabelOffsetGateRva,
                    home_native_dock::kRelease8593NoLabelPositionGateRva, "8.01.02.8593", true},
            };
            const Layout *selected = nullptr;
            for (const auto &candidate : layouts) {
                if (release8583_supports[0] < candidate.support) continue;
                const uintptr_t base = release8583_supports[0] - candidate.support;
                const std::array<std::pair<uintptr_t, uint32_t>, 4> checks{{
                    {base + candidate.background, 0x37200101},
                    {base + candidate.layout, 0x37200220},
                    {base + candidate.offset, 0x37200160},
                    {base + candidate.position, 0x372000a0},
                }};
                bool valid = true;
                for (const auto &[address, expected] : checks) {
                    uint32_t live = 0;
                    if (!source_at(generation, address)
                        || source_at(inventory(), address) != source_at(generation, address)
                        || !nhk::safe_read(address, std::as_writable_bytes(std::span(&live, 1)))) {
                        valid = false;
                        break;
                    }
                    // A previous pass may have installed only some targets. Accept
                    // only our own replacement with the same image ownership so
                    // material-island allocation can retry after gates are active.
                    for (const auto &gate : native_gates)
                        if (gate.address == address && source_at(generation, address) == gate.source
                            && live == gate.replacement) live = gate.original;
                    if (live != expected) { valid = false; break; }
                }
                if (valid) {
                    if (selected) { selected = nullptr; break; }
                    selected = &candidate;
                }
            }
            if (!selected) {
                __android_log_print(ANDROID_LOG_WARN, kTag,
                    "Native Dock 8583/8593 support matched but layout validation failed at %p",
                    reinterpret_cast<void *>(release8583_supports[0]));
                continue;
            }
            const uintptr_t base = release8583_supports[0] - selected->support;
            release8593 = selected->is8593;
            __android_log_print(ANDROID_LOG_INFO, kTag,
                "Native Dock layout variant %s validated (base=%p)", selected->name,
                reinterpret_cast<void *>(base));
            add_gate(release8583_supports[0] + 8, home_native_dock::kRelease8583SupportShape[2],
                0x14000001, "support");
            add_gate(base + selected->background, 0x37200101, 0x14000008, "background");
            add_gate(base + selected->layout, 0x37200220,
                home_native_dock::kNoLabelFallthrough, "no-label-layout", home_native_dock::kNoLabelLayoutShape);
            add_gate(base + selected->offset, 0x37200160,
                home_native_dock::kNoLabelFallthrough, "no-label-offset", home_native_dock::kNoLabelOffsetShape);
            add_gate(base + selected->position, 0x372000a0,
                home_native_dock::kNoLabelFallthrough, "no-label-position", home_native_dock::kNoLabelPositionShape);
        }
        const bool release8583 = release8583_supports.size() == 1;
        if (release311_layout) {
            gates = std::move(release308_gates);
            strategies = std::move(release311_strategies);
            glass_radii = std::move(release311_glass_radii);
            advanced_radii = std::move(release311_advanced_radii);
            paddings = std::move(release311_paddings);
        } else if (release308_layout) {
            gates = std::move(release308_gates);
            strategies = std::move(release308_strategies);
            glass_radii = std::move(release308_glass_radii);
            advanced_radii = std::move(release308_advanced_radii);
            paddings = std::move(release308_paddings);
        } else if (modern_layout) {
            strategies = std::move(modern_strategies);
            glass_radii = std::move(modern_glass_radii);
            advanced_radii = std::move(modern_advanced_radii);
            paddings = std::move(modern_paddings);
        } else if (release8593) {
            strategies = std::move(release8593_strategies);
            glass_radii = std::move(release8593_glass_radii);
            advanced_radii = std::move(release8593_advanced_radii);
            paddings = std::move(release8583_paddings);
        } else if (release8583) {
            strategies = std::move(release8583_strategies);
            glass_radii = std::move(release8583_glass_radii);
            advanced_radii = std::move(release8583_advanced_radii);
            paddings = std::move(release8583_paddings);
        }
        const auto &gate_shape = (release311_layout || release308_layout) ? kRelease308GateShape : kGateShape;
        const auto &strategy_shape = release311_layout ? kRelease311StrategyShape
            : release308_layout ? kRelease308StrategyShape
            : modern_layout ? kModernStrategyShape
            : release8593 ? kRelease8593StrategyShape
            : release8583 ? kRelease8583StrategyShape : kStrategyShape;
        const auto &glass_shape = release311_layout ? kRelease311GlassRadiusShape
            : release308_layout ? kRelease308GlassRadiusShape
            : modern_layout ? kModernGlassRadiusShape
            : release8593 ? kRelease8593GlassRadiusShape
            : release8583 ? kRelease8583GlassRadiusShape : kGlassRadiusShape;
        const auto &advanced_shape = release311_layout ? kRelease311AdvancedRadiusShape
            : release308_layout ? kRelease308AdvancedRadiusShape
            : modern_layout ? kModernAdvancedRadiusShape
            : release8593 ? kRelease8593AdvancedRadiusShape
            : release8583 ? kRelease8583AdvancedRadiusShape : kAdvancedRadiusShape;
        const auto &padding_shape = release311_layout ? kRelease311PaddingShape
            : release308_layout ? kRelease308PaddingShape
            : modern_layout ? kModernPaddingShape
            : release8583 ? kRelease8583PaddingShape : kPaddingShape;
        if (need_native && gates.size()==1 && strategies.size()==1 && glass_radii.size()==1 && advanced_radii.size()==1 && paddings.size()==1) {
            std::array<uint32_t,109> strategy{};
            std::array<uint32_t,14> gate{};
            if(!nhk::safe_read(strategies[0],std::as_writable_bytes(std::span(strategy)))
                || !nhk::safe_read(gates[0],std::as_writable_bytes(std::span(gate)))) continue;
            for (const auto &patched : native_gates) {
                if (patched.address == gates[0] + 8 && source_at(generation, patched.address) == patched.source
                    && gate[2] == 0xd503201f) gate[2] = patched.original;
            }
            if (!home_native_dock::matches(std::span(strategy), strategy_shape)
                || !home_native_dock::matches(std::span(gate), gate_shape)) continue;
            // Discover both official class headers from the strategy's allocation
            // calls; class IDs are neither guessed nor pinned to a runtime address.
            const uintptr_t glass_stub=home_native_dock::call_target(strategies[0]+44*4,strategy[44]);
            const uintptr_t advanced_stub=home_native_dock::call_target(strategies[0]+59*4,strategy[59]);
            const uintptr_t wrapper=home_native_dock::call_target(gates[0]+6*4,gate[6]);
            std::array<uint32_t,6> thunk{};
            std::array<uint32_t,3> a{},b{},old{};
            if(!nhk::safe_read(wrapper,std::as_writable_bytes(std::span(thunk))) || thunk[0]!=0xa9bf79fd
                || thunk[1]!=0xaa0f03fd || (thunk[2]&0xfc000000)!=0x94000000
                || thunk[3]!=0xaa1d03ef || thunk[4]!=0xa8c179fd || thunk[5]!=0xd65f03c0) continue;
            const uintptr_t stub=home_native_dock::call_target(wrapper+8,thunk[2]);
            if(!source_at(generation,glass_stub) || !source_at(generation,advanced_stub) || !source_at(generation,stub)
                || !nhk::safe_read(glass_stub,std::as_writable_bytes(std::span(a)))
                || !nhk::safe_read(advanced_stub,std::as_writable_bytes(std::span(b)))
                || !nhk::safe_read(stub,std::as_writable_bytes(std::span(old)))) continue;
            for(const auto &s:effect_slots) if(s.address==stub && s.native_parameter==1 && source_at(generation,stub)==s.source) old[0]=s.original;
            const auto ah=home_native_dock::class_header(a),bh=home_native_dock::class_header(b),oh=home_native_dock::class_header(old);
            if(!ah || !bh || !oh || *ah==*bh) continue;
            // 3.4's reference resolves the two official 48/32-byte classes.
            // Validate that ABI and the shared allocator in this image before
            // changing the phone stub; never import its class IDs as constants.
            if (release8583 && (((*ah >> 8) & 15) != 3 || ((*bh >> 8) & 15) != 2
                || (*ah >> 12) != (*bh >> 12) + 1
                || home_native_dock::call_target(glass_stub + 8, a[2]) != home_native_dock::call_target(advanced_stub + 8, b[2])
                || home_native_dock::call_target(glass_stub + 8, a[2]) != home_native_dock::call_target(stub + 8, old[2]))) continue;
            const auto add_native=[&](uintptr_t addr,uint32_t original,unsigned role,uint32_t reg = 0) {
                const auto source=source_at(generation,addr);
                if(!source || source_at(inventory(),addr)!=source || effect_slots.size()>=64
                    || std::ranges::any_of(effect_slots,[&](const EffectSlot &s){return s.address==addr && s.source==*source;})) return;
                auto slot=make_effect(addr,*source,original,0,reg,false,false,role);
                if(!slot) return;
                slot->class_headers={*ah,*bh}; publish_effect(*slot,settings);
                if(source_at(inventory(),addr)!=source) return;
                effect_slots.push_back(*slot);
                if (write_effect(*slot,true)) __android_log_print(ANDROID_LOG_INFO, kTag,
                    "Native Dock role=%u reg=d%u installed at %p", role, reg, reinterpret_cast<void *>(addr));
            };
            add_native(stub,old[0],1);
            add_native(glass_radii[0]+22*4,glass_shape[22],2);
            add_native(advanced_radii[0]+28*4,advanced_shape[28],3);
            add_native(paddings[0]+9*4,padding_shape[9],4);
            const auto &live_padding_reads = release311_layout ? release311_padding_reads
                : release308_layout ? release308_padding_reads : modern_padding_reads;
            if ((release311_layout || release308_layout || modern_layout) && !live_padding_reads.empty()) {
                __android_log_print(ANDROID_LOG_INFO, kTag,
                    "Native Dock live padding reads matched: %zu sites", live_padding_reads.size());
                for (const auto &site : live_padding_reads)
                    add_native(site.address, site.original, 4, site.reg);
            }
        }
    }
}

void *worker(void *) {
    pthread_setname_np(pthread_self(), "hc-folder");
    int previous = -1000;
    bool previous_glass = false;
    bool previous_dock = false;
    bool previous_native_dock = false;
    unsigned tick = 0;
    const std::string cfg_path = config_file_path();
    const auto slash_pos = cfg_path.find_last_of('/');
    const std::string cfg_dir = (slash_pos != std::string::npos) ? cfg_path.substr(0, slash_pos) : std::string{};
    int inotify_fd = ::inotify_init1(IN_NONBLOCK | IN_CLOEXEC);
    int watch_fd = -1;
    if (inotify_fd >= 0 && !cfg_dir.empty()) {
        watch_fd = ::inotify_add_watch(
            inotify_fd,
            cfg_dir.c_str(),
            IN_CLOSE_WRITE | IN_MOVED_TO | IN_CREATE | IN_DELETE | IN_MODIFY
        );
    }
    bool has_last_stat = false;
    off_t last_size = -1;
    time_t last_mtime_sec = 0;
    long last_mtime_nsec = 0;
    ConfigSnapshot snapshot{};
    while (true) {
        // 先做微秒级 stat() 检测，仅在首次启动或配置文件变更时才重新读取与立刻扫描
        struct stat st{};
        const bool stat_ok = (::stat(cfg_path.c_str(), &st) == 0);
        const bool cfg_changed = (tick == 0)
            || (stat_ok != has_last_stat)
            || (stat_ok && (st.st_size != last_size
                || st.st_mtim.tv_sec != last_mtime_sec
                || st.st_mtim.tv_nsec != last_mtime_nsec));
        if (cfg_changed) {
            has_last_stat = stat_ok;
            last_size = stat_ok ? st.st_size : -1;
            last_mtime_sec = stat_ok ? st.st_mtim.tv_sec : 0;
            last_mtime_nsec = stat_ok ? st.st_mtim.tv_nsec : 0;
            snapshot = read_config();
        }
        const auto &settings = snapshot.spacing;
        const auto &material = snapshot.material;
        if (material.enabled != previous_glass || material.dock_enabled != previous_dock
            || material.native_dock_enabled != previous_native_dock) {
            tick = 0;
            __android_log_print(ANDROID_LOG_INFO, kTag,
                "Soft glass enabled=%d; Dock icon offset enabled=%d; Native Dock enabled=%d style=%u",
                material.enabled, material.dock_enabled, material.native_dock_enabled, material.native_dock_style);
            previous_glass = material.enabled;
            previous_dock = material.dock_enabled;
            previous_native_dock = material.native_dock_enabled;
        }
        const int value = settings.enabled ? settings.value : folder_spacing::kDisabledValue;
        folder_spacing_value.store(value, std::memory_order_release);
        if (value != previous) {
            __android_log_print(ANDROID_LOG_INFO, kTag, "Row spacing enabled=%d value=%d dp", settings.enabled, settings.value);
            previous = value;
            tick = 0;
        }
        const bool full_enabled = material.full_glass_present
            && (material.desktop_glass.enabled || material.dock_glass.enabled);
        const bool any_active = settings.enabled || !slots.empty() || material.enabled || material.dock_enabled
            || material.native_dock_enabled || full_enabled || snapshot.multi_split.enabled
            || snapshot.widgets || !widget_gates.empty() || snapshot.folder_background || !folder_background_gates.empty()
            || !effect_slots.empty() || !native_gates.empty();
        // 稳态下避免每 500ms 反复打开并解析数千行 /proc/self/maps：
        // - 配置变化或冷启动前 20 次（约 2 秒内）立即同步；
        // - 冷启动后 20~40 次每 2 次同步一次以捕获异步加载的 libapp.so；
        // - 进入稳态后每 40 次（约 20 秒）做一次低频 COW 护卫与新镜像检查，其余周期直接休眠。
        const bool should_poll_maps = any_active && (cfg_changed
            || tick < 20
            || (tick < 40 && tick % 2 == 0)
            || (tick % 40 == 0));
        if (should_poll_maps) {
            const std::lock_guard lock(observer_mutex);
            const auto mappings = inventory();
            for (const auto &slot : slots) {
                // Restore discarded COW code only when the original instruction and
                // backing file identity still match. Unknown code is never overwritten.
                if (source_at(mappings, slot.address) == slot.source) write_branch(slot, settings.enabled);
            }
            if (settings.enabled) resolve(mappings);
            if (settings.enabled && slots.empty() && tick == 40)
                __android_log_print(ANDROID_LOG_WARN, kTag,
                    "Folder resolver pending: mappings=%zu value=%d", mappings.size(), settings.value);
            update_widgets(mappings, snapshot.widgets, cfg_changed ? 0u : tick);
            update_folder_background(mappings, snapshot.folder_background, snapshot.folder_background_radius);
            update_effects(mappings, material, snapshot.multi_split, cfg_changed ? 0u : tick);
        }
        ++tick;
        // 冷启动前 20 次（约 2 秒）100ms 快速捕捉异步加载的 libapp.so；
        // 进入稳态后改用 inotify + poll 事件驱动：配置修改 0ms 立即唤醒，平时 0 轮询，
        // 仅在有激活项时每 20 秒做一次低频 COW 护卫，无激活项时彻底休眠。
        if (tick < 20) {
            usleep(100000);
        } else if (tick < 40) {
            usleep(500000);
        } else if (inotify_fd >= 0 && watch_fd >= 0) {
            struct pollfd pfd{};
            pfd.fd = inotify_fd;
            pfd.events = POLLIN;
            const int timeout_ms = any_active ? 20000 : -1;
            const int ready = ::poll(&pfd, 1, timeout_ms);
            if (ready > 0 && (pfd.revents & POLLIN)) {
                alignas(struct inotify_event) char buf[1024];
                while (::read(inotify_fd, buf, sizeof(buf)) > 0) {}
            }
        } else {
            // 降级兜底：无法创建 inotify 时使用 5 秒低频休眠
            usleep(5000000);
        }
    }
    return nullptr;
}
} // namespace

void refresh_home_effects_on_load() {
    const std::lock_guard lock(observer_mutex);
    const auto snapshot = read_config();
    if (snapshot.material.enabled || snapshot.material.dock_enabled || snapshot.material.native_dock_enabled
        || snapshot.multi_split.enabled || snapshot.widgets || snapshot.folder_background) {
        const auto mappings = inventory();
        update_widgets(mappings, snapshot.widgets, 0);
        update_folder_background(mappings, snapshot.folder_background, snapshot.folder_background_radius);
        update_effects(mappings, snapshot.material, snapshot.multi_split, 0);
    }
}

void start_folder_spacing() {
    if (started.exchange(true)) return;
    pthread_t thread{};
    if (pthread_create(&thread, nullptr, worker, nullptr) != 0) {
        started.store(false);
        __android_log_print(ANDROID_LOG_ERROR, kTag, "Cannot start folder observer");
    } else {
        pthread_detach(thread);
        __android_log_print(ANDROID_LOG_INFO, kTag, "Folder spacing observer registered");
    }
}
