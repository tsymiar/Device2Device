/*
 * PTY helpers for the Alpine proot sandbox (interactive terminal for guest commands).
 *
 * 沙箱内 python3 等交互程序以管道作 stdin 时不会进入 REPL（非 tty 模式：没有 ">>> "
 * 提示也不回显表达式结果），表现为命令卡住。这里给沙箱子进程分配真实 PTY，使其看到 tty。
 *
 * 只依赖 bionic libc，注册到 jniComm，由 PtyWrapper.java 调用。
 */
#define _GNU_SOURCE
#include <jni.h>
#include <errno.h>
#include <fcntl.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <termios.h>
#include <unistd.h>

static int pty_slave_number(int master_fd) {
    int ptn = -1;
    if (master_fd < 0) {
        return -1;
    }
    if (ioctl(master_fd, TIOCGPTN, &ptn) != 0) {
        return -1;
    }
    return ptn;
}

static void pty_apply_terms(int master_fd) {
    int ptn = pty_slave_number(master_fd);
    if (ptn < 0) {
        return;
    }
    char path[64];
    snprintf(path, sizeof(path), "/dev/pts/%d", ptn);
    int slave = open(path, O_RDWR | O_NOCTTY | O_CLOEXEC);
    if (slave < 0) {
        return;
    }
    // 外层 SSH shell 负责逐字符回显和 CRLF 转换：
    // 关闭内核回显避免重复，关闭 ONLCR 避免与 CrlfFilter 叠加成 \r\r\n。
    struct termios tio;
    if (tcgetattr(slave, &tio) == 0) {
        tio.c_lflag &= ~(tcflag_t) (ECHO | ECHONL);
        tio.c_oflag &= ~(tcflag_t) ONLCR;
        tcsetattr(slave, TCSANOW, &tio);
    }
    close(slave);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_tsymiar_device2device_wrapper_PtyWrapper_openPty(JNIEnv *, jclass,
                                                           jint cols, jint rows) {
    int master = posix_openpt(O_RDWR | O_NOCTTY | O_CLOEXEC);
    if (master < 0) {
        return -1;
    }
    if (grantpt(master) != 0 || unlockpt(master) != 0) {
        close(master);
        return -1;
    }
    pty_apply_terms(master);
    struct winsize ws;
    memset(&ws, 0, sizeof(ws));
    ws.ws_col = (unsigned short) (cols > 0 ? cols : 80);
    ws.ws_row = (unsigned short) (rows > 0 ? rows : 24);
    ioctl(master, TIOCSWINSZ, &ws);
    return master;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_tsymiar_device2device_wrapper_PtyWrapper_ptySlave(JNIEnv *env, jclass,
                                                            jint master_fd) {
    int ptn = pty_slave_number(master_fd);
    if (ptn < 0) {
        return nullptr;
    }
    char path[64];
    snprintf(path, sizeof(path), "/dev/pts/%d", ptn);
    return env->NewStringUTF(path);
}

extern "C" JNIEXPORT void JNICALL
Java_com_tsymiar_device2device_wrapper_PtyWrapper_resizePty(JNIEnv *, jclass,
                                                             jint master_fd,
                                                             jint cols, jint rows) {
    if (master_fd < 0) {
        return;
    }
    struct winsize ws;
    memset(&ws, 0, sizeof(ws));
    ws.ws_col = (unsigned short) (cols > 0 ? cols : 80);
    ws.ws_row = (unsigned short) (rows > 0 ? rows : 24);
    ioctl(master_fd, TIOCSWINSZ, &ws);
}

/** 读 master：>0 字节数；-2 被信号打断；-1 EOF/错误 */
extern "C" JNIEXPORT jint JNICALL
Java_com_tsymiar_device2device_wrapper_PtyWrapper_readPty(JNIEnv *env, jclass,
                                                           jint master_fd,
                                                           jbyteArray buffer,
                                                           jint off, jint len) {
    if (master_fd < 0 || buffer == nullptr || len <= 0) {
        return -1;
    }
    jbyte tmp[4096];
    if (len > (jint) sizeof(tmp)) {
        len = (jint) sizeof(tmp);
    }
    ssize_t n = read(master_fd, tmp, (size_t) len);
    if (n > 0) {
        env->SetByteArrayRegion(buffer, off, (jsize) n, tmp);
        return (jint) n;
    }
    if (n < 0 && errno == EINTR) {
        return -2;
    }
    return -1;
}

/** 写 master：返回写入字节数；出错 -1 */
extern "C" JNIEXPORT jint JNICALL
Java_com_tsymiar_device2device_wrapper_PtyWrapper_writePty(JNIEnv *env, jclass,
                                                            jint master_fd,
                                                            jbyteArray data,
                                                            jint off, jint len) {
    if (master_fd < 0 || data == nullptr || len <= 0) {
        return -1;
    }
    jbyte tmp[4096];
    int total = 0;
    while (total < len) {
        int chunk = len - total;
        if (chunk > (int) sizeof(tmp)) {
            chunk = (int) sizeof(tmp);
        }
        env->GetByteArrayRegion(data, off + total, chunk, tmp);
        ssize_t n = write(master_fd, tmp, (size_t) chunk);
        if (n < 0) {
            if (errno == EINTR) {
                continue;
            }
            return -1;
        }
        total += (int) n;
    }
    return total;
}

extern "C" JNIEXPORT void JNICALL
Java_com_tsymiar_device2device_wrapper_PtyWrapper_closePty(JNIEnv *, jclass,
                                                            jint master_fd) {
    if (master_fd >= 0) {
        close(master_fd);
    }
}
