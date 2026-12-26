#include "PointerScan.h"

#include <algorithm>
#include <cstring>
#include <map>

namespace {

struct Node { uint64_t addr; uint32_t parent; uint32_t off; };

struct Reg {
    uint64_t start, end;
    bool isStatic;
    std::string mod;       // базовое имя модуля (для isStatic)
    uint64_t modBase;
};

bool StartsWith(const std::string& s, const char* p) { return s.rfind(p, 0) == 0; }
bool IsSo(const std::string& path) { return path.find(".so") != std::string::npos; }
std::string Base(const std::string& p) { size_t i = p.find_last_of('/'); return i == std::string::npos ? p : p.substr(i + 1); }


// Диапазоны .bss модуля по PT_LOAD (memsz > filesz). Точнее, чем "анонимный регион рядом с .so".
std::vector<std::pair<uint64_t, uint64_t>> ModuleBss(const MemoryIO& io, uint64_t base, bool is64) {
    std::vector<std::pair<uint64_t, uint64_t>> out;
    uint8_t h[64];
    if (io.Read(base, h, sizeof(h)) < 52 || h[0] != 0x7f || h[1] != 'E' || h[2] != 'L' || h[3] != 'F') return out;
    uint64_t phoff; uint16_t phentsize, phnum;
    if (is64 && h[4] == 2) { memcpy(&phoff, h + 32, 8); memcpy(&phentsize, h + 54, 2); memcpy(&phnum, h + 56, 2); }
    else if (!is64 && h[4] == 1) { uint32_t o; memcpy(&o, h + 28, 4); phoff = o; memcpy(&phentsize, h + 42, 2); memcpy(&phnum, h + 44, 2); }
    else return out;
    if (phnum == 0 || phnum > 64 || phentsize < 32 || phentsize > 64) return out;

    std::vector<uint8_t> ph((size_t)phnum * phentsize);
    if (io.Read(base + phoff, ph.data(), ph.size()) != (ssize_t)ph.size()) return out;

    struct Seg { uint64_t vaddr, filesz, memsz; };
    std::vector<Seg> segs;
    for (uint16_t i = 0; i < phnum; ++i) {
        const uint8_t* e = ph.data() + (size_t)i * phentsize;
        uint32_t type; memcpy(&type, e, 4);
        if (type != 1) continue;                       // PT_LOAD
        Seg g;
        if (is64) { memcpy(&g.vaddr, e + 16, 8); memcpy(&g.filesz, e + 32, 8); memcpy(&g.memsz, e + 40, 8); }
        else { uint32_t v, f, m; memcpy(&v, e + 8, 4); memcpy(&f, e + 16, 4); memcpy(&m, e + 20, 4); g = {v, f, m}; }
        segs.push_back(g);
    }
    if (segs.empty()) return out;
    uint64_t minV = segs[0].vaddr;
    for (auto& g : segs) minV = std::min(minV, g.vaddr);
    const uint64_t bias = base - (minV & ~4095ULL);
    for (auto& g : segs) {
        if (g.memsz <= g.filesz) continue;
        uint64_t s0 = (bias + g.vaddr + g.filesz + 4095) & ~4095ULL;
        uint64_t e0 = (bias + g.vaddr + g.memsz + 4095) & ~4095ULL;
        if (e0 > s0) out.push_back({s0, e0});
    }
    return out;
}

std::vector<Reg> BuildRegions(const MemoryIO& io) {
    auto maps = io.GetMaps();
    std::map<std::string, uint64_t> modBase;
    for (auto& r : maps)
        if (!r.path.empty() && r.path[0] == '/' && IsSo(r.path)) {
            auto it = modBase.find(r.path);
            if (it == modBase.end() || r.start < it->second) modBase[r.path] = r.start;
        }

    // точные диапазоны .bss всех модулей
    struct Bss { uint64_t s, e; std::string path; };
    std::vector<Bss> bss;
    for (auto& kv : modBase)
        for (auto& pr : ModuleBss(io, kv.second, io.Is64())) bss.push_back({pr.first, pr.second, kv.first});

    std::vector<Reg> out;
    for (auto& r : maps) {
        const bool file = !r.path.empty() && r.path[0] == '/';
        const bool w = r.perms.size() > 2 && r.perms[1] == 'w';
        const bool rd = r.perms.size() > 2 && r.perms[0] == 'r';
        const bool x = r.perms.size() > 2 && r.perms[2] == 'x';

        std::string mod = file && IsSo(r.path) ? r.path : "";
        if (!file && (r.path.empty() || r.path == "[anon:.bss]")) {
            for (auto& b : bss)
                if (r.start >= b.s && r.start < b.e) { mod = b.path; break; }
        }

        if (!rd || x) continue;
        if (StartsWith(r.path, "/dev/") || StartsWith(r.path, "/proc/") || StartsWith(r.path, "/sys/") ||
            StartsWith(r.path, "[vvar") || StartsWith(r.path, "[vdso") || StartsWith(r.path, "[vsyscall"))
            continue;
        if (file && !w && !IsSo(r.path)) continue;       // apk/dex/шрифты и т.п. только для чтения

        Reg g;
        g.start = r.start; g.end = r.end;
        g.isStatic = w && !mod.empty();
        g.mod = mod.empty() ? "" : Base(mod);
        g.modBase = mod.empty() ? 0 : modBase[mod];
        out.push_back(std::move(g));
    }
    return out;
}

}  // namespace

bool PointerScanner::Run(uint64_t target, int depth, uint32_t maxOff, size_t maxResults,
                         std::atomic<int>& progress, std::atomic<bool>& cancel) {
    Clear();
    if (!io_.Attached() || depth < 1) return false;
    if (depth > 6) depth = 6;
    if (maxOff > 0xFFFF) maxOff = 0xFFFF;

    const size_t PS = io_.Is64() ? 8 : 4;
    const auto regs = BuildRegions(io_);
    uint64_t totalBytes = 0;
    for (auto& g : regs) totalBytes += g.end - g.start;
    if (totalBytes == 0) totalBytes = 1;

    constexpr size_t kMaxNodes = 3000000;
    std::vector<std::vector<Node>> levels;
    levels.push_back({Node{MemoryIO::Untag(target), 0, 0}});

    const size_t CH = 4u << 20;
    std::vector<uint8_t> buf(CH + 16);

    for (int lvl = 0; lvl < depth; ++lvl) {
        const auto& cur = levels[lvl];
        if (cur.empty()) break;

        std::vector<uint32_t> order(cur.size());
        for (uint32_t i = 0; i < order.size(); ++i) order[i] = i;
        std::sort(order.begin(), order.end(), [&](uint32_t a, uint32_t b) { return cur[a].addr < cur[b].addr; });
        std::vector<uint64_t> sa(cur.size());
        for (size_t i = 0; i < sa.size(); ++i) sa[i] = cur[order[i]].addr;
        const uint64_t minA = sa.front(), maxA = sa.back();
        const uint64_t lo = minA > maxOff ? minA - maxOff : 0;

        std::vector<Node> nx;
        uint64_t done = 0;

        for (const auto& g : regs) {
            for (uint64_t a = g.start; a < g.end;) {
                if (cancel) goto finish;
                const size_t want = (size_t)std::min<uint64_t>(CH, g.end - a);
                ssize_t n = io_.Read(a, buf.data(), want);
                if (n < 0) n = 0;
                const size_t lim = (size_t)n >= PS ? (size_t)n - PS + 1 : 0;

                for (size_t i = 0; i < lim; i += PS) {
                    uint64_t v = 0;
                    if (PS == 8) { memcpy(&v, buf.data() + i, 8); v = MemoryIO::Untag(v); }
                    else { uint32_t t; memcpy(&t, buf.data() + i, 4); v = t; }
                    if (v < lo || v > maxA || v < 0x10000) continue;

                    size_t j = std::lower_bound(sa.begin(), sa.end(), v) - sa.begin();
                    int matches = 0;
                    for (; j < sa.size() && sa[j] - v <= maxOff && matches < 8; ++j, ++matches) {
                        const uint32_t parent = order[j];
                        const uint32_t off = (uint32_t)(sa[j] - v);
                        const uint64_t cell = a + i;
                        if (g.isStatic) {
                            if (results_.size() >= maxResults) { truncated = true; goto finish; }
                            PtrResult r;
                            r.module = g.mod;
                            r.modOff = cell - g.modBase;
                            r.offs.push_back(off);
                            uint32_t idx = parent;
                            for (int l = lvl; l >= 1; --l) { r.offs.push_back(levels[l][idx].off); idx = levels[l][idx].parent; }
                            results_.push_back(std::move(r));
                        } else {
                            if (nx.size() >= kMaxNodes) { truncated = true; continue; }
                            nx.push_back(Node{cell, parent, off});
                        }
                    }
                }

                uint64_t adv = ((size_t)n < want) ? (((uint64_t)n & ~4095ULL) + 4096) : want;
                a += adv;
                done += adv;
                progress = (int)std::min<uint64_t>(99, (lvl * 100ULL + done * 100ULL / totalBytes) / depth);
            }
        }
        levels.push_back(std::move(nx));
    }

finish:
    std::stable_sort(results_.begin(), results_.end(), [](const PtrResult& a, const PtrResult& b) {
        return a.offs.size() < b.offs.size();
    });
    progress = 100;
    return true;
}
