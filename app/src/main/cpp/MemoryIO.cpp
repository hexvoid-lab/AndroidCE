#include "MemoryIO.h"

#include <sys/uio.h>
#include <unistd.h>
#include <fcntl.h>
#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

bool MemoryIO::Attach(pid_t pid, std::string* err) {
    Detach();
    if (pid <= 0) { if (err) *err = "bad pid"; return false; }

    char p[64];
    snprintf(p, sizeof(p), "/proc/%d/mem", pid);
    int fd = open(p, O_RDWR | O_CLOEXEC);
    if (fd < 0) fd = open(p, O_RDONLY | O_CLOEXEC);   // на крайний случай только чтение
    if (fd < 0) {
        if (err) *err = std::string(p) + ": " + strerror(errno) +
                        (geteuid() != 0 ? " (процесс НЕ root: euid=" + std::to_string(geteuid()) + ")" : "");
        return false;
    }
    pid_ = pid;
    fd_ = fd;

    // разрядность процесса: ELF class из /proc/<pid>/exe (1 = 32 бит, 2 = 64 бит)
    is64_ = true;
    char ep[64];
    snprintf(ep, sizeof(ep), "/proc/%d/exe", pid);
    int efd = open(ep, O_RDONLY | O_CLOEXEC);
    if (efd >= 0) {
        unsigned char h[8] = {};
        if (read(efd, h, sizeof(h)) >= 5 && h[0] == 0x7f && h[1] == 'E') is64_ = (h[4] == 2);
        close(efd);
    }
    return true;
}

void MemoryIO::Detach() {
    if (fd_ >= 0) close(fd_);
    fd_ = -1;
    pid_ = -1;
}

ssize_t MemoryIO::Read(uint64_t addr, void* buf, size_t size) const {
    if (fd_ < 0 || !buf || size == 0) return -1;
    addr = Untag(addr);
    if (addr >= (1ULL << 63)) return -1;
    ssize_t n = pread64(fd_, buf, size, static_cast<off64_t>(addr));
    if (n >= 0) return n;

    struct iovec l = { buf, size };
    struct iovec r = { reinterpret_cast<void*>(static_cast<uintptr_t>(addr)), size };
    return process_vm_readv(pid_, &l, 1, &r, 1, 0);
}

ssize_t MemoryIO::Write(uint64_t addr, const void* buf, size_t size) const {
    if (fd_ < 0 || !buf || size == 0) return -1;
    addr = Untag(addr);
    if (addr >= (1ULL << 63)) return -1;
    ssize_t n = pwrite64(fd_, buf, size, static_cast<off64_t>(addr));
    if (n >= 0) return n;

    struct iovec l = { const_cast<void*>(buf), size };
    struct iovec r = { reinterpret_cast<void*>(static_cast<uintptr_t>(addr)), size };
    return process_vm_writev(pid_, &l, 1, &r, 1, 0);
}

std::vector<Region> MemoryIO::GetMaps() const {
    std::vector<Region> v;
    if (pid_ <= 0) return v;

    char p[64];
    snprintf(p, sizeof(p), "/proc/%d/maps", pid_);
    FILE* f = fopen(p, "re");
    if (!f) return v;

    char line[1536];
    while (fgets(line, sizeof(line), f)) {
        char* e = nullptr;
        unsigned long long s = strtoull(line, &e, 16);
        if (!e || *e != '-') continue;
        unsigned long long en = strtoull(e + 1, &e, 16);
        while (*e == ' ') ++e;

        char perms[8] = {};
        int i = 0;
        while (*e && *e != ' ' && i < 7) perms[i++] = *e++;

        for (int skip = 0; skip < 3; ++skip) {          // offset, dev, inode
            while (*e == ' ') ++e;
            while (*e && *e != ' ') ++e;
        }
        while (*e == ' ') ++e;

        std::string path(e);
        while (!path.empty() && (path.back() == '\n' || path.back() == '\r')) path.pop_back();

        Region r;
        r.start = s; r.end = en; r.perms = perms; r.path = path;
        v.push_back(std::move(r));
    }
    fclose(f);
    return v;
}

uint64_t MemoryIO::GetModuleBase(const std::string& name) const {
    uint64_t best = 0;
    for (const auto& r : GetMaps()) {
        if (r.path.empty() || r.path[0] != '/') continue;
        size_t slash = r.path.find_last_of('/');
        std::string base = slash == std::string::npos ? r.path : r.path.substr(slash + 1);
        if (base == name || r.path == name) {
            if (best == 0 || r.start < best) best = r.start;
        }
    }
    return best;
}
