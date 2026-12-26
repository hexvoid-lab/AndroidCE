#include "Scanner.h"

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <type_traits>

size_t SizeOfType(VType t, size_t patLen) {
    switch (t) {
        case VType::Byte:    return 1;
        case VType::Word:    return 2;
        case VType::Dword:   return 4;
        case VType::Qword:   return 8;
        case VType::Float:   return 4;
        case VType::Double:  return 8;
        case VType::Pattern: return patLen;
    }
    return 0;
}

std::string FormatValue(VType t, const uint8_t* b, size_t n) {
    char s[64];
    switch (t) {
        case VType::Byte:   snprintf(s, sizeof(s), "%u", (unsigned)b[0]); return s;
        case VType::Word:   { uint16_t v; memcpy(&v, b, 2); snprintf(s, sizeof(s), "%u", (unsigned)v); return s; }
        case VType::Dword:  { uint32_t v; memcpy(&v, b, 4); snprintf(s, sizeof(s), "%u", (unsigned)v); return s; }
        case VType::Qword:  { uint64_t v; memcpy(&v, b, 8); snprintf(s, sizeof(s), "%llu", (unsigned long long)v); return s; }
        case VType::Float:  { float v; memcpy(&v, b, 4); snprintf(s, sizeof(s), "%.7g", (double)v); return s; }
        case VType::Double: { double v; memcpy(&v, b, 8); snprintf(s, sizeof(s), "%.15g", v); return s; }
        case VType::Pattern: {
            std::string out;
            for (size_t i = 0; i < n && i < 8; ++i) {
                snprintf(s, sizeof(s), i ? " %02X" : "%02X", b[i]);
                out += s;
            }
            return out;
        }
    }
    return "?";
}

namespace {

template <typename T>
inline bool MatchValue(T cur, const ScanParams& p) {
    if constexpr (std::is_floating_point<T>::value) {
        double c = static_cast<double>(cur);
        switch (p.mode) {
            case Mode::Exact:
            case Mode::Between: return c >= p.d1 && c <= p.d2;
            case Mode::Bigger:  return c > p.d1;
            case Mode::Smaller: return c < p.d1;
            default:            return true;
        }
    } else {
        uint64_t c = static_cast<uint64_t>(cur);
        switch (p.mode) {
            case Mode::Exact:   return c == p.u1;
            case Mode::Bigger:  return c > p.u1;
            case Mode::Smaller: return c < p.u1;
            case Mode::Between: return c >= p.u1 && c <= p.u2;
            default:            return true;
        }
    }
}

template <typename T>
inline bool MatchNext(T cur, uint64_t prevRaw, const ScanParams& p) {
    T prev;
    memcpy(&prev, &prevRaw, sizeof(T));
    switch (p.mode) {
        case Mode::Increased: return cur > prev;
        case Mode::Decreased: return cur < prev;
        case Mode::Changed:   return !(cur == prev);
        case Mode::Unchanged: return cur == prev;
        case Mode::IncBy:
            if constexpr (std::is_floating_point<T>::value)
                return std::fabs((double)cur - (double)prev - p.d1) <= p.eps;
            else
                return static_cast<T>(cur - prev) == static_cast<T>(p.u1);
        case Mode::DecBy:
            if constexpr (std::is_floating_point<T>::value)
                return std::fabs((double)prev - (double)cur - p.d1) <= p.eps;
            else
                return static_cast<T>(prev - cur) == static_cast<T>(p.u1);
        case Mode::Unknown:   return true;
        default:              return MatchValue<T>(cur, p);
    }
}

template <typename T>
void ScanNum(const uint8_t* buf, size_t posLimit, size_t first, size_t align, uint64_t base,
             const ScanParams& p, std::vector<Hit>& out, size_t cap, bool& trunc) {
    for (size_t i = first; i < posLimit; i += align) {
        T cur;
        memcpy(&cur, buf + i, sizeof(T));
        if (!MatchValue<T>(cur, p)) continue;
        if (out.size() >= cap) { trunc = true; return; }
        Hit h{base + i, 0};
        memcpy(&h.prev, buf + i, sizeof(T));
        out.push_back(h);
    }
}

void ScanPattern(const uint8_t* buf, size_t posLimit, size_t first, size_t align, uint64_t base,
                 const std::vector<int>& pat, std::vector<Hit>& out, size_t cap, bool& trunc) {
    const size_t n = pat.size();
    for (size_t i = first; i < posLimit; i += align) {
        bool ok = true;
        for (size_t j = 0; j < n; ++j) {
            if (pat[j] >= 0 && buf[i + j] != (uint8_t)pat[j]) { ok = false; break; }
        }
        if (!ok) continue;
        if (out.size() >= cap) { trunc = true; return; }
        Hit h{base + i, 0};
        memcpy(&h.prev, buf + i, std::min<size_t>(n, 8));
        out.push_back(h);
    }
}

bool NextCompare(const uint8_t* cur, uint64_t prev, VType t, const ScanParams& p,
                 const std::vector<int>& pat) {
    switch (t) {
        case VType::Byte:   return MatchNext<uint8_t>(*cur, prev, p);
        case VType::Word:   { uint16_t v; memcpy(&v, cur, 2); return MatchNext<uint16_t>(v, prev, p); }
        case VType::Dword:  { uint32_t v; memcpy(&v, cur, 4); return MatchNext<uint32_t>(v, prev, p); }
        case VType::Qword:  { uint64_t v; memcpy(&v, cur, 8); return MatchNext<uint64_t>(v, prev, p); }
        case VType::Float:  { float v;    memcpy(&v, cur, 4); return MatchNext<float>(v, prev, p); }
        case VType::Double: { double v;   memcpy(&v, cur, 8); return MatchNext<double>(v, prev, p); }
        case VType::Pattern:
            for (size_t j = 0; j < pat.size(); ++j)
                if (pat[j] >= 0 && cur[j] != (uint8_t)pat[j]) return false;
            return true;
    }
    return false;
}

bool StartsWith(const std::string& s, const char* pre) { return s.rfind(pre, 0) == 0; }

std::vector<Region> FilterRegions(const MemoryIO& io, const ScanParams& p) {
    std::vector<Region> out;
    for (auto& r : io.GetMaps()) {
        if (r.perms.size() < 3 || r.perms[0] != 'r') continue;
        const bool w = r.perms[1] == 'w', x = r.perms[2] == 'x';
        if (p.writable && !w) continue;
        if (!p.exec && x) continue;
        const bool file = !r.path.empty() && r.path[0] == '/';
        if (!p.fileBacked && file) continue;
        if (StartsWith(r.path, "/dev/") || StartsWith(r.path, "/proc/") || StartsWith(r.path, "/sys/") ||
            StartsWith(r.path, "[vvar") || StartsWith(r.path, "[vdso") || StartsWith(r.path, "[vsyscall"))
            continue;
        Region c = r;
        c.start = std::max(r.start, p.start);
        c.end = std::min(r.end, p.stop + 1);
        if (c.start >= c.end) continue;
        out.push_back(std::move(c));
    }
    return out;
}

}  // namespace

bool Scanner::First(const ScanParams& p) {
    hits_.clear();
    hits_.shrink_to_fit();
    undo_.clear();
    undoValid_ = false;
    truncated = false;
    progress = 0;
    cancel = false;
    active_ = false;

    type_ = p.type;
    pattern_ = p.pattern;
    patLen_ = p.pattern.size();
    const size_t sz = SizeOfType(type_, patLen_);
    if (sz == 0 || !io_.Attached()) return false;
    size_t align = p.align ? p.align : (type_ == VType::Pattern ? 1 : sz);

    auto regions = FilterRegions(io_, p);
    uint64_t total = 0, done = 0;
    for (auto& r : regions) total += r.end - r.start;
    if (total == 0) total = 1;

    const size_t CH = 4u << 20;
    std::vector<uint8_t> buf(CH + sz + 16);

    for (auto& r : regions) {
        for (uint64_t a = r.start; a < r.end;) {
            if (cancel) goto finish;
            const size_t want = (size_t)std::min<uint64_t>(CH, r.end - a);
            const size_t withOv = (size_t)std::min<uint64_t>(want + (sz - 1), r.end - a);
            ssize_t n = io_.Read(a, buf.data(), withOv);
            if (n < 0) n = 0;

            if ((size_t)n >= sz) {
                size_t posLimit = std::min<size_t>(want, (size_t)n - sz + 1);
                size_t first = (size_t)((align - (a % align)) % align);
                switch (type_) {
                    case VType::Byte:    ScanNum<uint8_t >(buf.data(), posLimit, first, align, a, p, hits_, kMaxHits, truncated); break;
                    case VType::Word:    ScanNum<uint16_t>(buf.data(), posLimit, first, align, a, p, hits_, kMaxHits, truncated); break;
                    case VType::Dword:   ScanNum<uint32_t>(buf.data(), posLimit, first, align, a, p, hits_, kMaxHits, truncated); break;
                    case VType::Qword:   ScanNum<uint64_t>(buf.data(), posLimit, first, align, a, p, hits_, kMaxHits, truncated); break;
                    case VType::Float:   ScanNum<float   >(buf.data(), posLimit, first, align, a, p, hits_, kMaxHits, truncated); break;
                    case VType::Double:  ScanNum<double  >(buf.data(), posLimit, first, align, a, p, hits_, kMaxHits, truncated); break;
                    case VType::Pattern: ScanPattern(buf.data(), posLimit, first, align, a, pattern_, hits_, kMaxHits, truncated); break;
                }
                if (truncated) goto finish;
            }

            uint64_t adv;
            if ((size_t)n < withOv) adv = ((uint64_t)n & ~4095ULL) + 4096;   // короткое чтение: пропускаем битую страницу
            else adv = want;
            a += adv;
            done += adv;
            progress = (int)std::min<uint64_t>(99, done * 100 / total);
        }
    }

finish:
    progress = 100;
    active_ = true;
    return true;
}

bool Scanner::Next(const ScanParams& p) {
    if (!active_ || !io_.Attached()) return false;

    if (hits_.size() <= 2000000) { undo_ = hits_; undoValid_ = true; }
    else { undo_.clear(); undo_.shrink_to_fit(); undoValid_ = false; }

    const size_t sz = SizeOfType(type_, patLen_);
    std::vector<Hit> nx;
    nx.reserve(hits_.size() / 4 + 16);

    uint64_t pageBase = ~0ULL;
    ssize_t pageLen = 0;
    std::vector<uint8_t> page(8192);
    uint8_t cur[256];
    std::vector<uint8_t> big;
    uint8_t* curp = cur;
    if (sz > sizeof(cur)) { big.resize(sz); curp = big.data(); }

    progress = 0;
    const size_t total = hits_.size();
    for (size_t i = 0; i < total; ++i) {
        const Hit& h = hits_[i];
        const uint64_t a = MemoryIO::Untag(h.addr);
        const uint64_t pb = a & ~4095ULL;
        if (pb != pageBase) {
            pageLen = io_.Read(pb, page.data(), 8192);
            if (pageLen < 0) pageLen = 0;
            pageBase = pb;
        }
        const size_t off = (size_t)(a - pb);
        bool got;
        if (off + sz <= (size_t)pageLen) { memcpy(curp, page.data() + off, sz); got = true; }
        else got = io_.Read(a, curp, sz) == (ssize_t)sz;
        if (!got) continue;

        if (NextCompare(curp, h.prev, type_, p, pattern_)) {
            Hit n2{h.addr, 0};
            memcpy(&n2.prev, curp, std::min<size_t>(sz, 8));
            nx.push_back(n2);
        }
        if ((i & 0xFFFF) == 0) progress = (int)(i * 100 / (total ? total : 1));
    }
    hits_.swap(nx);
    progress = 100;
    return true;
}

bool Scanner::Undo() {
    if (!undoValid_) return false;
    hits_.swap(undo_);
    undo_.clear();
    undoValid_ = false;
    return true;
}

void Scanner::Reset() {
    hits_.clear();
    hits_.shrink_to_fit();
    undo_.clear();
    undo_.shrink_to_fit();
    undoValid_ = false;
    active_ = false;
    truncated = false;
    progress = 0;
}
