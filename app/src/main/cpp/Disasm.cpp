#include "Disasm.h"
#include "capstone/capstone.h"

#include <algorithm>
#include <cstdio>
#include <cstring>

namespace {

csh g_h[3];
bool g_open[3] = {false, false, false};

csh Handle(DisMode m) {
    int i = (int)m;
    if (!g_open[i]) {
        cs_err e;
        switch (m) {
            case DisMode::Arm64: e = cs_open(CS_ARCH_ARM64, CS_MODE_LITTLE_ENDIAN, &g_h[i]); break;
            case DisMode::Arm:   e = cs_open(CS_ARCH_ARM, (cs_mode)(CS_MODE_ARM | CS_MODE_LITTLE_ENDIAN), &g_h[i]); break;
            default:             e = cs_open(CS_ARCH_ARM, (cs_mode)(CS_MODE_THUMB | CS_MODE_LITTLE_ENDIAN), &g_h[i]); break;
        }
        if (e != CS_ERR_OK) return 0;
        g_open[i] = true;
    }
    return g_h[i];
}

void Fill(Insn& o, const uint8_t* p, size_t n) {
    o.size = (uint8_t)std::min<size_t>(n, 8);
    memcpy(o.bytes, p, o.size);
}

}  // namespace

bool DisasmForward(const uint8_t* buf, size_t n, uint64_t addr, int count, DisMode m, std::vector<Insn>& out) {
    csh h = Handle(m);
    if (!h) return false;
    cs_insn* ins = cs_malloc(h);
    if (!ins) return false;

    const uint8_t* code = buf;
    size_t size = n;
    uint64_t a = addr;
    const size_t unit = (m == DisMode::Thumb) ? 2 : 4;

    while ((int)out.size() < count && size >= (m == DisMode::Thumb ? 2u : 4u)) {
        const uint8_t* before = code;
        uint64_t aBefore = a;
        Insn o;
        if (cs_disasm_iter(h, &code, &size, &a, ins)) {
            o.addr = ins->address;
            Fill(o, before, ins->size);
            o.mnem = ins->mnemonic;
            o.ops = ins->op_str;
        } else {                                     // не декодируется: данные
            code = before + unit;
            size = n - (size_t)(code - buf);
            a = aBefore + unit;
            o.addr = aBefore;
            Fill(o, before, unit);
            char t[24] = {};
            if (unit == 4) { uint32_t v; memcpy(&v, before, 4); snprintf(t, sizeof(t), "0x%08x", v); o.mnem = ".word"; }
            else { uint16_t v; memcpy(&v, before, 2); snprintf(t, sizeof(t), "0x%04x", v); o.mnem = ".short"; }
            o.ops = t;
        }
        out.push_back(std::move(o));
    }
    cs_free(ins, 1);
    return true;
}

bool DisasmBackward(const uint8_t* buf, size_t back, uint64_t addr, int count, DisMode m, std::vector<Insn>& out) {
    out.clear();
    const uint64_t start = addr - back;

    if (m != DisMode::Thumb) {                       // фиксированная ширина 4 байта
        std::vector<Insn> all;
        if (!DisasmForward(buf, back, start, (int)(back / 4), m, all)) return false;
        size_t from = all.size() > (size_t)count ? all.size() - count : 0;
        out.assign(all.begin() + from, all.end());
        return true;
    }

    // Thumb: пробуем несколько стартовых смещений, пока цепочка не сойдётся ровно на addr
    std::vector<Insn> best;
    for (size_t skip = 0; skip <= 8 && skip < back; skip += 2) {
        std::vector<Insn> all;
        if (!DisasmForward(buf + skip, back - skip, start + skip, (int)(back / 2), m, all)) return false;
        std::vector<Insn> before;
        uint64_t next = start + skip;
        for (auto& i : all) {
            if (i.addr >= addr) break;
            before.push_back(i);
            next = i.addr + i.size;
        }
        if (best.empty()) best = before;
        if (next == addr) { best = before; break; }
    }
    size_t from = best.size() > (size_t)count ? best.size() - count : 0;
    out.assign(best.begin() + from, best.end());
    return true;
}
