#include "Commands.h"
#include "MemoryIO.h"
#include "Scanner.h"
#include "PointerScan.h"
#include "Disasm.h"

#include <dirent.h>
#include <signal.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <cctype>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <map>
#include <mutex>
#include <thread>

namespace {

std::mutex g_mu;
MemoryIO g_io;
Scanner g_scan(g_io);
bool g_paused = false;

PointerScanner g_ptr(g_io);
std::map<std::string, uint64_t> g_modCache;

struct Freeze { VType vt; std::vector<uint8_t> bytes; };
std::map<std::string, Freeze> g_freeze;      // ключ = токен адреса ("7F12AB" или "@lib.so,1A2B,10,28")
bool g_freezeThread = false;

std::vector<std::string> Split(const std::string& s, char d = ' ') {
    std::vector<std::string> v;
    size_t i = 0;
    while (i <= s.size()) {
        size_t j = s.find(d, i);
        if (j == std::string::npos) j = s.size();
        if (j > i) v.push_back(s.substr(i, j - i));
        i = j + 1;
    }
    return v;
}

std::string Err(const std::string& m) { return "ERR " + m; }

bool ParseHex(const std::string& s, uint64_t& out) {
    if (s.empty()) return false;
    char* e = nullptr;
    out = strtoull(s.c_str(), &e, 16);
    return e && *e == 0;
}

uint64_t MaskFor(VType t) {
    switch (t) {
        case VType::Byte: return 0xFFULL;
        case VType::Word: return 0xFFFFULL;
        case VType::Dword: return 0xFFFFFFFFULL;
        default: return ~0ULL;
    }
}

int Decimals(const std::string& s) {
    size_t dot = s.find('.');
    if (dot == std::string::npos) return 0;
    int n = 0;
    for (size_t i = dot + 1; i < s.size() && isdigit((unsigned char)s[i]); ++i) ++n;
    return n;
}

// Значение -> байты нужного типа (для WRITE/FREEZE)
bool ValueToBytes(VType t, const std::string& s, std::vector<uint8_t>& out) {
    out.clear();
    if (t == VType::Float) {
        float f = strtof(s.c_str(), nullptr);
        out.resize(4); memcpy(out.data(), &f, 4);
    } else if (t == VType::Double) {
        double d = strtod(s.c_str(), nullptr);
        out.resize(8); memcpy(out.data(), &d, 8);
    } else {
        char* e = nullptr;
        long long sv = strtoll(s.c_str(), &e, 10);
        uint64_t v = (uint64_t)sv;
        if (!s.empty() && s[0] != '-') v = strtoull(s.c_str(), nullptr, 10);
        size_t n = SizeOfType(t, 0);
        if (!n) return false;
        out.resize(n);
        memcpy(out.data(), &v, n);   // little endian
    }
    return true;
}

bool FillValues(ScanParams& p, const std::string& v1, const std::string& v2) {
    const bool fl = p.type == VType::Float || p.type == VType::Double;
    if (p.type == VType::Pattern) return true;
    if (fl) {
        p.d1 = strtod(v1.c_str(), nullptr);
        p.d2 = strtod(v2.c_str(), nullptr);
        int dec = Decimals(v1);
        double half = dec == 0 ? 0.5 : 0.5 * std::pow(10.0, -dec);
        p.eps = half;
        if (p.mode == Mode::Exact) {            // как "Rounded" в Cheat Engine
            if (dec == 0) {
                if (p.d1 >= 0) { p.d2 = p.d1 + 0.999999; }
                else           { p.d2 = p.d1; p.d1 = p.d1 - 0.999999; }
            } else {
                double c = p.d1; p.d1 = c - half; p.d2 = c + half;
            }
        }
    } else {
        uint64_t m = MaskFor(p.type);
        auto conv = [&](const std::string& s) -> uint64_t {
            if (s.empty() || s == "-") return 0;
            uint64_t v = (s[0] == '-') ? (uint64_t)strtoll(s.c_str(), nullptr, 10)
                                       : strtoull(s.c_str(), nullptr, 10);
            return v & m;
        };
        p.u1 = conv(v1);
        p.u2 = conv(v2);
    }
    return true;
}

bool ParsePattern(const std::string& s, std::vector<int>& out) {
    out.clear();
    for (auto& t : Split(s, ',')) {
        if (t == "??" || t == "?") { out.push_back(-1); continue; }
        char* e = nullptr;
        long v = strtol(t.c_str(), &e, 16);
        if (!e || *e || v < 0 || v > 255) return false;
        out.push_back((int)v);
    }
    return !out.empty() && out.size() <= 256;
}

uint64_t ModBase(const std::string& name, bool refresh) {
    if (!refresh) { auto it = g_modCache.find(name); if (it != g_modCache.end()) return it->second; }
    uint64_t b = g_io.GetModuleBase(name);
    if (b) g_modCache[name] = b; else g_modCache.erase(name);
    return b;
}

// spec = "module,HEXOFF,HEXo1,HEXo2": cur = base+off; для каждого o: cur = *cur + o
bool ResolveSpec(const std::string& spec, uint64_t& out) {
    auto p = Split(spec, ',');
    if (p.size() < 2) return false;
    uint64_t off0;
    if (!ParseHex(p[1], off0)) return false;
    const size_t ps = g_io.Is64() ? 8 : 4;
    for (int attempt = 0; attempt < 2; ++attempt) {
        uint64_t base = ModBase(p[0], attempt == 1);
        if (!base) continue;
        uint64_t cur = base + off0;
        bool ok = true;
        for (size_t i = 2; i < p.size(); ++i) {
            uint64_t o, v = 0;
            if (!ParseHex(p[i], o)) return false;
            if (g_io.Read(cur, &v, ps) != (ssize_t)ps) { ok = false; break; }
            v = ps == 8 ? MemoryIO::Untag(v) : (v & 0xFFFFFFFFULL);
            cur = v + o;
        }
        if (ok) { out = cur; return true; }
    }
    return false;
}

bool ParseAddr(const std::string& tok, uint64_t& out) {
    if (!tok.empty() && tok[0] == '@') return ResolveSpec(tok.substr(1), out);
    return ParseHex(tok, out);
}

void FreezeLoop() {
    while (true) {
        std::this_thread::sleep_for(std::chrono::milliseconds(25));
        std::lock_guard<std::mutex> lk(g_mu);
        if (!g_io.Attached()) continue;
        for (auto& kv : g_freeze) { uint64_t a; if (ParseAddr(kv.first, a)) g_io.Write(a, kv.second.bytes.data(), kv.second.bytes.size()); }
    }
}

void Resume() {
    if (g_paused && g_io.Pid() > 0) kill(g_io.Pid(), SIGCONT);
    g_paused = false;
}

void Pause() {
    if (g_io.Pid() > 0 && !g_paused) { kill(g_io.Pid(), SIGSTOP); g_paused = true; }
}

std::string ReadCmdline(int pid) {
    char p[64];
    snprintf(p, sizeof(p), "/proc/%d/cmdline", pid);
    FILE* f = fopen(p, "re");
    if (!f) return "";
    char buf[256] = {};
    size_t n = fread(buf, 1, sizeof(buf) - 1, f);
    fclose(f);
    buf[n] = 0;
    return buf;   // до первого NUL
}

std::string ReadResultLines(size_t off, size_t cnt) {
    std::string out;
    const auto& hits = g_scan.Hits();
    const VType t = g_scan.Type();
    const size_t sz = g_scan.ValueSize();
    uint8_t cur[256];
    for (size_t i = off; i < hits.size() && i < off + cnt; ++i) {
        const Hit& h = hits[i];
        uint8_t prev[8];
        memcpy(prev, &h.prev, 8);
        std::string curS = "??";
        if (sz <= sizeof(cur) && g_io.Read(h.addr, cur, sz) == (ssize_t)sz) curS = FormatValue(t, cur, sz);
        char a[24];
        snprintf(a, sizeof(a), "%llX", (unsigned long long)h.addr);
        out += a; out += '|';
        out += FormatValue(t, prev, std::min<size_t>(sz, 8)); out += '|';
        out += curS; out += '\n';
    }
    return out;
}

std::string InsnLines(const std::vector<Insn>& v) {
    std::string out;
    char t[32];
    for (const auto& i : v) {
        snprintf(t, sizeof(t), "%llX|", (unsigned long long)i.addr);
        out += t;
        for (int k = 0; k < i.size; ++k) { snprintf(t, sizeof(t), "%02X", i.bytes[k]); out += t; }
        out += '|'; out += i.mnem; out += '|'; out += i.ops; out += '\n';
    }
    return out;
}

bool PickMode(int m, DisMode& out) {
    if (m == 1) { if (g_io.Is64()) return false; out = DisMode::Thumb; return true; }
    out = g_io.Is64() ? DisMode::Arm64 : DisMode::Arm;
    return true;
}

std::string DoScan(bool first, const std::vector<std::string>& a) {
    // FIRST vtype mode v1 v2 flags start stop align
    // NEXT  mode v1 v2 flags
    ScanParams p;
    size_t i = 1;
    int flags;
    std::string v1, v2;
    if (first) {
        if (a.size() < 9) return Err("FIRST: мало аргументов");
        int vt = atoi(a[i++].c_str());
        if (vt < 0 || vt > 6) return Err("bad vtype");
        p.type = (VType)vt;
    } else {
        if (a.size() < 5) return Err("NEXT: мало аргументов");
        if (!g_scan.HasScan()) return Err("нет первого скана");
        p.type = g_scan.Type();
    }
    p.mode = (Mode)atoi(a[i++].c_str());
    v1 = a[i++];
    v2 = a[i++];
    flags = atoi(a[i++].c_str());
    p.writable = flags & 1;
    p.exec = flags & 2;
    p.fileBacked = flags & 4;
    if (first) {
        if (!ParseHex(a[i++], p.start) || !ParseHex(a[i++], p.stop)) return Err("bad range");
        p.align = (size_t)atoi(a[i++].c_str());
    }
    if (p.type == VType::Pattern && first) {
        if (!ParsePattern(v1, p.pattern)) return Err("bad pattern");
        p.mode = Mode::Exact;
    } else {
        FillValues(p, v1, v2);
    }
    if (!g_io.Attached()) return Err("процесс не выбран");

    const bool pause = flags & 8;
    if (pause) Pause();
    bool ok = first ? g_scan.First(p) : g_scan.Next(p);
    if (pause) Resume();
    if (!ok) return Err("скан не удался");
    return "OK " + std::to_string(g_scan.Count()) + (g_scan.truncated ? " TRUNC" : "");
}

}  // namespace

std::string Dispatch(const std::string& line) {
    auto a = Split(line);
    if (a.empty()) return Err("empty");
    const std::string& c = a[0];

    // эти команды не берут мьютекс - работают во время долгого скана
    if (c == "PROGRESS") return "OK " + std::to_string(g_scan.progress.load());
    if (c == "CANCEL") { g_scan.cancel = true; return "OK"; }
    if (c == "PING") return "OK " + std::to_string(geteuid());

    std::lock_guard<std::mutex> lk(g_mu);

    if (c == "PROCS") {
        std::string out = "OK\n";
        DIR* d = opendir("/proc");
        if (!d) return Err("opendir /proc");
        while (dirent* e = readdir(d)) {
            if (e->d_name[0] < '0' || e->d_name[0] > '9') continue;
            int pid = atoi(e->d_name);
            std::string name = ReadCmdline(pid);
            if (name.empty()) continue;
            char sp[64];
            snprintf(sp, sizeof(sp), "/proc/%d", pid);
            struct stat st;
            unsigned uid = stat(sp, &st) == 0 ? st.st_uid : 0;
            out += std::to_string(pid) + "|" + std::to_string(uid) + "|" + name + "\n";
        }
        closedir(d);
        return out;
    }

    if (c == "ATTACH" && a.size() >= 2) {
        Resume();
        g_scan.Reset();
        g_freeze.clear();
        g_modCache.clear();
        g_ptr.Clear();
        int pid = atoi(a[1].c_str());
        std::string err;
        if (!g_io.Attach(pid, &err)) return Err(err);
        return "OK " + ReadCmdline(pid);
    }

    if (c == "DETACH") {
        Resume();
        g_freeze.clear();
        g_scan.Reset();
        g_io.Detach();
        return "OK";
    }

    if (c == "MAPS") {
        if (!g_io.Attached()) return Err("процесс не выбран");
        std::string out = "OK\n";
        for (auto& r : g_io.GetMaps()) {
            char b[64];
            snprintf(b, sizeof(b), "%llX-%llX %s ", (unsigned long long)r.start, (unsigned long long)r.end, r.perms.c_str());
            out += b; out += r.path; out += '\n';
        }
        return out;
    }

    if (c == "MODBASE" && a.size() >= 2) {
        uint64_t b = g_io.GetModuleBase(a[1]);
        if (!b) return Err("модуль не найден");
        char s[24]; snprintf(s, sizeof(s), "OK %llX", (unsigned long long)b);
        return s;
    }

    if (c == "FIRST") return DoScan(true, a);
    if (c == "NEXT") return DoScan(false, a);

    if (c == "UNDO") return g_scan.Undo() ? "OK " + std::to_string(g_scan.Count()) : Err("нечего отменять");
    if (c == "RESET") { g_scan.Reset(); return "OK"; }
    if (c == "COUNT") return "OK " + std::to_string(g_scan.Count());

    if (c == "RES" && a.size() >= 3)
        return "OK " + std::to_string(g_scan.Count()) + "\n" +
               ReadResultLines((size_t)strtoull(a[1].c_str(), nullptr, 10), (size_t)strtoull(a[2].c_str(), nullptr, 10));

    if (c == "MREAD") {                      // MREAD addrhex:vt  |  @spec=vt ...
        if (!g_io.Attached()) return Err("процесс не выбран");
        std::string out = "OK\n";
        for (size_t i = 1; i < a.size(); ++i) {
            const std::string& t = a[i];
            size_t sep = t[0] == '@' ? t.rfind('=') : t.find(':');
            uint64_t addr = 0;
            std::string res = "??";
            if (sep != std::string::npos && ParseAddr(t.substr(0, sep), addr)) {
                int vt = atoi(t.c_str() + sep + 1);
                if (vt >= 0 && vt <= 5) {
                    uint8_t b[8];
                    size_t sz = SizeOfType((VType)vt, 0);
                    if (g_io.Read(addr, b, sz) == (ssize_t)sz) res = FormatValue((VType)vt, b, sz);
                }
            }
            out += res; out += '\n';
        }
        return out;
    }

    if (c == "INFO") {                       // INFO -> OK <64|32> <pid>
        if (!g_io.Attached()) return Err("процесс не выбран");
        return std::string("OK ") + (g_io.Is64() ? "64" : "32") + " " + std::to_string(g_io.Pid());
    }

    if ((c == "DISASM" || c == "DISASMUP") && a.size() >= 4) {   // DISASM addrHex count mode(0=ARM/ARM64,1=Thumb)
        if (!g_io.Attached()) return Err("процесс не выбран");
        uint64_t addr;
        if (!ParseAddr(a[1], addr)) return Err("bad addr");
        int count = std::max(1, std::min(200, atoi(a[2].c_str())));
        DisMode dm;
        if (!PickMode(atoi(a[3].c_str()), dm)) return Err("Thumb только для 32-бит процессов");
        std::vector<Insn> out;
        std::vector<uint8_t> buf((size_t)count * 4);
        if (c == "DISASM") {
            ssize_t n = g_io.Read(addr, buf.data(), buf.size());
            if (n < 2) return Err("память не читается");
            DisasmForward(buf.data(), (size_t)n, addr, count, dm, out);
        } else {
            size_t back = (size_t)count * 4;
            if (addr < back) return Err("начало адресного пространства");
            ssize_t n = g_io.Read(addr - back, buf.data(), back);
            if ((size_t)n != back) return Err("память не читается");
            DisasmBackward(buf.data(), back, addr, count, dm, out);
        }
        return "OK\n" + InsnLines(out);
    }

    if (c == "PSCAN" && a.size() >= 5) {     // PSCAN targetHex depth maxOffHex maxResults
        if (!g_io.Attached()) return Err("процесс не выбран");
        uint64_t target, maxOff;
        if (!ParseHex(a[1], target) || !ParseHex(a[3], maxOff)) return Err("bad args");
        g_scan.cancel = false;
        g_scan.progress = 0;
        g_ptr.Run(target, atoi(a[2].c_str()), (uint32_t)maxOff, (size_t)atoi(a[4].c_str()), g_scan.progress, g_scan.cancel);
        return "OK " + std::to_string(g_ptr.Results().size()) + (g_ptr.truncated ? " TRUNC" : "");
    }

    if (c == "PRES" && a.size() >= 3) {      // PRES offset count -> module|modOffHex|o1,o2,...|currentAddrHex
        std::string out = "OK " + std::to_string(g_ptr.Results().size()) + "\n";
        const auto& rs = g_ptr.Results();
        size_t off = (size_t)strtoull(a[1].c_str(), nullptr, 10), cnt = (size_t)strtoull(a[2].c_str(), nullptr, 10);
        for (size_t i = off; i < rs.size() && i < off + cnt; ++i) {
            char t[40];
            std::string spec = rs[i].module;
            snprintf(t, sizeof(t), ",%llX", (unsigned long long)rs[i].modOff);
            spec += t;
            std::string offs;
            for (uint32_t o : rs[i].offs) { snprintf(t, sizeof(t), ",%X", o); spec += t; offs += (offs.empty() ? "" : ","); snprintf(t, sizeof(t), "%X", o); offs += t; }
            uint64_t cur = 0;
            std::string curS = ResolveSpec(spec, cur) ? (snprintf(t, sizeof(t), "%llX", (unsigned long long)cur), t) : "??";
            snprintf(t, sizeof(t), "%llX", (unsigned long long)rs[i].modOff);
            out += rs[i].module + "|" + t + "|" + offs + "|" + curS + "\n";
        }
        return out;
    }

    if (c == "RESOLVE" && a.size() >= 2) {   // RESOLVE module,off,o1,... -> OK addrHex
        uint64_t v;
        if (!ResolveSpec(a[1], v)) return Err("не разрешается");
        char t[32]; snprintf(t, sizeof(t), "OK %llX", (unsigned long long)v);
        return t;
    }

    if (c == "WRITE" && a.size() >= 4) {     // WRITE addrhex|@spec vt value
        uint64_t addr;
        if (!ParseAddr(a[1], addr)) return Err("bad addr");
        int vt = atoi(a[2].c_str());
        if (vt < 0 || vt > 5) return Err("bad type");
        std::vector<uint8_t> bytes;
        ValueToBytes((VType)vt, a[3], bytes);
        if (g_io.Write(addr, bytes.data(), bytes.size()) != (ssize_t)bytes.size()) return Err("запись не удалась");
        auto it = g_freeze.find(a[1]);
        if (it != g_freeze.end()) it->second.bytes = bytes;
        return "OK";
    }

    if (c == "FREEZE" && a.size() >= 3) {    // FREEZE addrhex|@spec vt [value]
        uint64_t addr;
        if (!ParseAddr(a[1], addr)) return Err("bad addr");
        int vt = atoi(a[2].c_str());
        if (vt < 0 || vt > 5) return Err("bad type");
        Freeze f; f.vt = (VType)vt;
        if (a.size() >= 4) ValueToBytes(f.vt, a[3], f.bytes);
        else {
            f.bytes.resize(SizeOfType(f.vt, 0));
            if (g_io.Read(addr, f.bytes.data(), f.bytes.size()) != (ssize_t)f.bytes.size()) return Err("не читается");
        }
        g_freeze[a[1]] = f;
        if (!g_freezeThread) { g_freezeThread = true; std::thread(FreezeLoop).detach(); }
        return "OK";
    }
    if (c == "UNFREEZE" && a.size() >= 2) { g_freeze.erase(a[1]); return "OK"; }
    if (c == "UNFREEZEALL") { g_freeze.clear(); return "OK"; }

    if (c == "READMEM" && a.size() >= 3) {   // READMEM addrhex len -> "OK\n<HEX><HEX>..." ("??" = нечитаемо)
        uint64_t addr;
        if (!ParseHex(a[1], addr)) return Err("bad addr");
        size_t len = (size_t)atoi(a[2].c_str());
        if (len == 0 || len > 65536) return Err("bad len");
        std::vector<uint8_t> buf(len);
        std::string out = "OK\n";
        out.reserve(len * 2 + 8);
        char t[4];
        size_t pos = 0;
        while (pos < len) {
            size_t chunk = std::min<size_t>(len - pos, 4096 - ((addr + pos) & 4095));
            ssize_t n = g_io.Read(addr + pos, buf.data() + pos, chunk);
            for (size_t k = 0; k < chunk; ++k) {
                if (n >= 0 && (size_t)n > k) { snprintf(t, sizeof(t), "%02X", buf[pos + k]); out += t; }
                else out += "??";
            }
            pos += chunk;
        }
        return out;
    }

    if (c == "WRITEMEM" && a.size() >= 3) {  // WRITEMEM addrhex AABBCC
        uint64_t addr;
        if (!ParseHex(a[1], addr)) return Err("bad addr");
        const std::string& h = a[2];
        if (h.size() % 2 || h.empty()) return Err("bad hex");
        std::vector<uint8_t> b;
        for (size_t i = 0; i < h.size(); i += 2) b.push_back((uint8_t)strtoul(h.substr(i, 2).c_str(), nullptr, 16));
        if (g_io.Write(addr, b.data(), b.size()) != (ssize_t)b.size()) return Err("запись не удалась");
        return "OK";
    }

    return Err("неизвестная команда: " + c);
}
