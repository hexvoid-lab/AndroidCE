#pragma once
#include <sys/types.h>
#include <cstdint>
#include <string>
#include <vector>

struct Region {
    uint64_t start = 0, end = 0;
    std::string perms, path;
};

// Доступ к памяти чужого процесса. Работает ТОЛЬКО из процесса с uid 0
// (root-демон), основной путь: pread/pwrite на /proc/<pid>/mem.
class MemoryIO {
public:
    ~MemoryIO() { Detach(); }

    bool Attach(pid_t pid, std::string* err = nullptr);
    void Detach();
    bool Attached() const { return fd_ >= 0; }
    pid_t Pid() const { return pid_; }
    bool Is64() const { return is64_; }

    ssize_t Read(uint64_t addr, void* buf, size_t size) const;
    ssize_t Write(uint64_t addr, const void* buf, size_t size) const;

    std::vector<Region> GetMaps() const;
    uint64_t GetModuleBase(const std::string& name) const;

    // Android 11+ ставит теги (TBI/MTE) в старший байт указателей кучи.
    static uint64_t Untag(uint64_t a) { return a & 0x00FFFFFFFFFFFFFFULL; }

private:
    pid_t pid_ = -1;
    int fd_ = -1;
    bool is64_ = true;
};
