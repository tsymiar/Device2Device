/*
 * LD_PRELOAD shim for apk inside the proot sandbox.
 *
 * Android SELinux forbids untrusted apps from calling link()/linkat() on
 * app_data_file, so apk-tools fails when extracting hardlink entries
 * (e.g. ncurses-terminfo-base etc/terminfo/v/vt220 -> vt200).
 *
 * This library interposes link()/linkat(): it first tries the real syscall,
 * and if SELinux denies it (EACCES/EPERM/EMLINK/ENOSYS/EOPNOTSUPP) it falls
 * back to copying the file contents, preserving mode bits.
 *
 * Built freestanding (no libc dependency) for aarch64 so Alpine musl can
 * preload it: see app/src/main/cpp/sandbox/build.sh
 *   clang --target=aarch64-linux-gnu -nostdlib -fPIC -shared -O2 \
 *         -fno-stack-protector -fno-builtin \
 *         -Wl,-soname,libnohardlink.so -Wl,-z,noexecstack \
 *         -o app/src/main/assets/sandbox/lib/nohardlink.so nohardlink.c
 */
typedef unsigned long ulong;

extern int *__errno_location(void);

/* aarch64 Linux syscall numbers (asm-generic) */
#define SYS_fchmod 52
#define SYS_linkat 37
#define SYS_openat 56
#define SYS_close 57
#define SYS_read 63
#define SYS_write 64
#define SYS_fstat 80
#define SYS_symlinkat 36
#define SYS_readlinkat 78
#define SYS_unlinkat 35

#define AT_FDCWD (-100)
#define AT_SYMLINK_FOLLOW 0x400

#define O_RDONLY 0
#define O_WRONLY 1
#define O_CREAT 0100
#define O_EXCL 0200
#define O_CLOEXEC 02000000

#define EACCES 13
#define EPERM 1
#define EMLINK 31
#define ENOSYS 38
#define EOPNOTSUPP 95
#define ELOOP 40

struct kstat {
    unsigned long st_dev;
    unsigned long st_ino;
    unsigned int st_mode;
    unsigned int st_nlink;
    unsigned int st_uid;
    unsigned int st_gid;
    unsigned long st_rdev;
    unsigned long __pad1;
    long st_size;
    int st_blksize;
    int __pad2;
    long st_blocks;
    long st_atime_;
    unsigned long st_atime_nsec;
    long st_mtime_;
    unsigned long st_mtime_nsec;
    long st_ctime_;
    unsigned long st_ctime_nsec;
    unsigned int __unused4;
    unsigned int __unused5;
};

static long sc6(long n, long a, long b, long c, long d, long e, long f) {
    register long x8 __asm__("x8") = n;
    register long x0 __asm__("x0") = a;
    register long x1 __asm__("x1") = b;
    register long x2 __asm__("x2") = c;
    register long x3 __asm__("x3") = d;
    register long x4 __asm__("x4") = e;
    register long x5 __asm__("x5") = f;
    __asm__ volatile("svc #0"
                     : "+r"(x0)
                     : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4), "r"(x5)
                     : "memory");
    return x0;
}

static int is_err(long r) {
    return (ulong)r >= (ulong)-4095;
}

static long s_linkat(int od, const char *op, int nd, const char *np, int fl) {
    return sc6(SYS_linkat, od, (long)op, nd, (long)np, fl, 0);
}
static long s_openat(int d, const char *p, int fl, int mode) {
    return sc6(SYS_openat, d, (long)p, fl, mode, 0, 0);
}
static long s_read(int fd, void *buf, ulong n) {
    return sc6(SYS_read, fd, (long)buf, (long)n, 0, 0, 0);
}
static long s_write(int fd, const void *buf, ulong n) {
    return sc6(SYS_write, fd, (long)buf, (long)n, 0, 0, 0);
}
static long s_close(int fd) {
    return sc6(SYS_close, fd, 0, 0, 0, 0, 0);
}
static long s_fstat(int fd, struct kstat *st) {
    return sc6(SYS_fstat, fd, (long)st, 0, 0, 0, 0);
}
static long s_fchmod(int fd, int mode) {
    return sc6(SYS_fchmod, fd, mode, 0, 0, 0, 0);
}
static long s_unlinkat(int d, const char *p, int fl) {
    return sc6(SYS_unlinkat, d, (long)p, fl, 0, 0, 0);
}
static long s_readlinkat(int d, const char *p, char *buf, ulong sz) {
    return sc6(SYS_readlinkat, d, (long)p, (long)buf, (long)sz, 0, 0);
}
static long s_symlinkat(const char *t, int nd, const char *np) {
    return sc6(SYS_symlinkat, (long)t, nd, (long)np, 0, 0, 0);
}

static int fail(long r) {
    *__errno_location() = (int)-r;
    return -1;
}

static int emu_linkat(int od, const char *op, int nd, const char *np, int fl) {
    long fd = s_openat(od, op, O_RDONLY | O_CLOEXEC, 0);
    if (is_err(fd)) {
        int e = (int)-fd;
        if (e == ELOOP) {
            char lbuf[1024];
            long n = s_readlinkat(od, op, lbuf, sizeof(lbuf) - 1);
            if (!is_err(n)) {
                lbuf[n] = 0;
                long r = s_symlinkat(lbuf, nd, np);
                if (is_err(r)) return fail(r);
                return 0;
            }
        }
        return fail(fd);
    }

    struct kstat st;
    long r = s_fstat((int)fd, &st);
    if (is_err(r)) {
        s_close((int)fd);
        return fail(r);
    }
    unsigned int mode = st.st_mode & 07777;

    long out = s_openat(nd, np, O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, mode);
    if (is_err(out)) {
        s_close((int)fd);
        return fail(out);
    }

    char buf[32768];
    for (;;) {
        long n = s_read((int)fd, buf, sizeof(buf));
        if (is_err(n)) {
            int e = (int)-n;
            s_close((int)out);
            s_close((int)fd);
            s_unlinkat(nd, np, 0);
            *__errno_location() = e;
            return -1;
        }
        if (n == 0) break;
        long off = 0;
        while (off < n) {
            long w = s_write((int)out, buf + off, (ulong)(n - off));
            if (is_err(w)) {
                int e = (int)-w;
                s_close((int)out);
                s_close((int)fd);
                s_unlinkat(nd, np, 0);
                *__errno_location() = e;
                return -1;
            }
            off += w;
        }
    }

    s_fchmod((int)out, (int)mode);
    s_close((int)out);
    s_close((int)fd);
    return 0;
}

static int copy_path(char *dst, const char *src, ulong sz) {
    ulong i = 0;
    if (!src) return 0;
    while (src[i] && i < sz - 1) {
        dst[i] = src[i];
        i++;
    }
    if (src[i]) return 0;  // too long
    dst[i] = 0;
    return 1;
}

int linkat(int od, const char *op, int nd, const char *np, int fl) {
    /*
     * proot rewrites path arguments in the tracee memory to host paths before
     * the syscall executes. Snapshot the original guest paths first, otherwise
     * the fallback syscalls would get rootfs-translated paths translated again.
     */
    char opbuf[4096], npbuf[4096];
    int saved = copy_path(opbuf, op, sizeof(opbuf))
            && copy_path(npbuf, np, sizeof(npbuf));
    long r = s_linkat(od, op, nd, np, fl);
    if (!is_err(r)) return 0;
    int e = (int)-r;
    if (saved && (e == EACCES || e == EPERM || e == EMLINK
            || e == ENOSYS || e == EOPNOTSUPP))
        return emu_linkat(od, opbuf, nd, npbuf, fl);
    return fail(r);
}

int link(const char *op, const char *np) {
    return linkat(AT_FDCWD, op, AT_FDCWD, np, 0);
}
