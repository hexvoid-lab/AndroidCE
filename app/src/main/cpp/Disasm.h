#pragma once
#include <cstdint>
#include <string>
#include <vector>

struct Insn {
    uint64_t addr = 0;
    uint8_t size = 0;
    uint8_t bytes[8] = {};
    std::string mnem, ops;     // для не-декодируемых: ".word"/".short" + hex
};

enum class DisMode { Arm64 = 0, Arm = 1, Thumb = 2 };

// Чистая обёртка над Capstone: не знает про процесс, работает с буфером.
// Ошибки декодирования превращаются в ".word"/".short", чтобы список не прерывался.
bool DisasmForward(const uint8_t* buf, size_t n, uint64_t addr, int count, DisMode m, std::vector<Insn>& out);

// count инструкций, заканчивающихся ровно перед `addr`. buf = память с адреса (addr - back) длиной back.
// Для Thumb подбирает синхронизацию (инструкции переменной длины).
bool DisasmBackward(const uint8_t* buf, size_t back, uint64_t addr, int count, DisMode m, std::vector<Insn>& out);
