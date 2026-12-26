#pragma once
#include "MemoryIO.h"
#include <atomic>
#include <cstdint>
#include <string>
#include <vector>

enum class VType : int { Byte = 0, Word = 1, Dword = 2, Qword = 3, Float = 4, Double = 5, Pattern = 6 };

// Совпадает с выпадающим списком "Scan Type" в Cheat Engine
enum class Mode : int {
    Exact = 0, Bigger = 1, Smaller = 2, Between = 3, Unknown = 4,
    Increased = 5, Decreased = 6, Changed = 7, Unchanged = 8,
    IncBy = 9, DecBy = 10
};

struct Hit {
    uint64_t addr;
    uint64_t prev;   // предыдущее значение (до 8 байт, сырые байты)
};

struct ScanParams {
    VType type = VType::Dword;
    Mode mode = Mode::Exact;
    uint64_t u1 = 0, u2 = 0;      // целые (беззнаковые, уже обрезаны по ширине типа)
    double d1 = 0, d2 = 0;        // float/double (Exact для float = диапазон [d1,d2])
    double eps = 0;               // допуск для IncBy/DecBy у float
    std::vector<int> pattern;     // для Pattern: байт или -1 (wildcard)
    uint64_t start = 0, stop = 0x7fffffffffffULL;
    bool writable = true, exec = false, fileBacked = true;
    size_t align = 0;             // 0 = размер типа
};

size_t SizeOfType(VType t, size_t patLen);
std::string FormatValue(VType t, const uint8_t* b, size_t n);

class Scanner {
public:
    explicit Scanner(MemoryIO& io) : io_(io) {}

    bool First(const ScanParams& p);
    bool Next(const ScanParams& p);
    bool Undo();
    void Reset();

    size_t Count() const { return hits_.size(); }
    const std::vector<Hit>& Hits() const { return hits_; }
    VType Type() const { return type_; }
    size_t ValueSize() const { return SizeOfType(type_, patLen_); }
    bool HasScan() const { return active_; }

    std::atomic<int> progress{0};
    std::atomic<bool> cancel{false};
    bool truncated = false;

    static constexpr size_t kMaxHits = 8000000;

private:
    MemoryIO& io_;
    std::vector<Hit> hits_, undo_;
    bool undoValid_ = false, active_ = false;
    VType type_ = VType::Dword;
    std::vector<int> pattern_;
    size_t patLen_ = 0;
};
