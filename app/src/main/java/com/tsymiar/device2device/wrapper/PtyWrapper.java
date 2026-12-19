package com.tsymiar.device2device.wrapper;

/**
 * 沙箱 PTY 能力：给交互式沙箱子进程（python3 REPL、top、vim 等）提供真实终端。
 * 实现位于 app/src/main/cpp/sandbox/PtyJni.cpp，随 jniComm 打包。
 */
public final class PtyWrapper {
    static {
        System.loadLibrary("jniComm");
    }

    private PtyWrapper() {
    }

    /** 分配一对 PTY，返回 master fd（失败 -1）；slave 路径用 {@link #ptySlave(int)} 获取 */
    public static native int openPty(int cols, int rows);

    /** 返回 slave 设备路径（/dev/pts/N），失败 null */
    public static native String ptySlave(int masterFd);

    /** 调整 PTY 窗口大小 */
    public static native void resizePty(int masterFd, int cols, int rows);

    /** 读 master：>0 字节数；-2 被信号打断；-1 EOF/错误 */
    public static native int readPty(int masterFd, byte[] buffer, int off, int len);

    /** 写 master：返回写入字节数；出错 -1 */
    public static native int writePty(int masterFd, byte[] data, int off, int len);

    /** 关闭 master fd */
    public static native void closePty(int masterFd);
}
