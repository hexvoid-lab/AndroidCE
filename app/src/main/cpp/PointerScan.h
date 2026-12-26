#pragma once
#include "MemoryIO.h"
#include <atomic>
#include <string>
#include <vector>

// Результат: статический указатель (модуль+смещение) и цепочка смещений до цели.
// Адрес считается так: cur = base(module)+modOff; для каждого o в offs: cur = *(cur) + o.
struct PtrResult {
    std::string module;
    uint64_t modOff = 0;
    std::vector<uint32_t> offs;
};

class PointerScanner {
public:
    explicit PointerScanner(MemoryIO& io) : io_(io) {}

    bool Run(uint64_t target, int depth, uint32_t maxOff, size_t maxResults,
             std::atomic<int>& progress, std::atomic<bool>& cancel);

    const std::vector<PtrResult>& Results() const { return results_; }
    bool truncated = false;
    void Clear() { results_.clear(); results_.shrink_to_fit(); truncated = false; }

private:
    MemoryIO& io_;
    std::vector<PtrResult> results_;
};
