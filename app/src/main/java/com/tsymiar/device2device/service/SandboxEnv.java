package com.tsymiar.device2device.service;

import android.content.Context;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

/**
 * SSH 沙箱环境：把 proot + Alpine minirootfs 装进应用私有目录，
 * 通过 proot 在非 root 的 Android 上提供一套真实 Linux 用户态。
 *
 * 二进制（proot / loader / libandroid-shmem / libtalloc）随 assets 打包，
 * rootfs 首次使用时从 Alpine 官方镜像下载并解压，避免 APK 体积膨胀。
 */
final class SandboxEnv {
    private static final String TAG = "SandboxEnv";

    /** Alpine 官方 minirootfs（aarch64，固定版本便于复现） */
    private static final String ROOTFS_URL =
            "https://dl-cdn.alpinelinux.org/alpine/v3.20/releases/aarch64/"
                    + "alpine-minirootfs-3.20.3-aarch64.tar.gz";
    private static final String ASSET_BASE = "sandbox";

    private final Context app;
    private final File base;      // 沙箱根：必须在可执行分区（app 私有 filesDir）
    private final File hostHome;  // 用户家目录：绑定到 guest 的 /host 用于交换文件
    private final File binDir;
    private final File libDir;
    private final File rootfs;    // Alpine 根文件系统
    private final File tmpDir;    // proot 临时目录
    private final File download;  // 下载缓存

    SandboxEnv(Context context, File ownerHome) {
        app = context.getApplicationContext();
        // 外部存储（/storage/emulated/0）是 noexec 挂载，放那里执行 proot 会 EACCES；
        // 所以沙箱主体放 app 私有可执行目录，用户家目录仅以 bind 方式挂到 /host。
        base = new File(app.getFilesDir(), "sandbox");
        hostHome = ownerHome;
        binDir = new File(base, "bin");
        libDir = new File(base, "lib");
        rootfs = new File(base, "rootfs");
        tmpDir = new File(base, "tmp");
        download = new File(base, "alpine.tar.gz");
    }

    File baseDir() {
        return base;
    }

    File rootfsDir() {
        return rootfs;
    }

    boolean isInstalled() {
        return new File(rootfs, "bin/busybox").exists()
                && new File(binDir, "proot").exists();
    }

    /** 释放随 APK 打包的 proot 二进制与依赖库 */
    private void installBinaries() throws IOException {
        copyAsset("bin/proot", new File(binDir, "proot"), true);
        copyAsset("lib/loader", new File(libDir, "loader"), true);
        copyAsset("lib/libandroid-shmem.so", new File(libDir, "libandroid-shmem.so"), true);
        copyAsset("lib/libtalloc.so.2", new File(libDir, "libtalloc.so.2"), true);
    }

    private void copyAsset(String name, File dst, boolean executable) throws IOException {
        if (dst.exists() && dst.length() > 0) {
            if (executable) {
                dst.setExecutable(true, false);
            }
            return;
        }
        File parent = dst.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("mkdir failed: " + parent);
        }
        InputStream in = null;
        FileOutputStream out = null;
        try {
            in = app.getAssets().open(ASSET_BASE + "/" + name);
            out = new FileOutputStream(dst);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.flush();
        } finally {
            if (in != null) {
                try { in.close(); } catch (IOException ignored) {}
            }
            if (out != null) {
                try { out.close(); } catch (IOException ignored) {}
            }
        }
        if (executable) {
            dst.setExecutable(true, false);
        }
    }

    /**
     * 安装沙箱：释放二进制、下载 Alpine rootfs 并解压。
     * 阻塞操作，调用方须在后台线程执行。
     */
    void install(Progress cb) throws Exception {
        if (!binDir.exists() && !binDir.mkdirs()) {
            throw new IOException("mkdir failed: " + binDir);
        }
        if (!tmpDir.exists() && !tmpDir.mkdirs()) {
            throw new IOException("mkdir failed: " + tmpDir);
        }
        cb.onProgress("extracting proot binaries");
        installBinaries();
        if (isInstalled()) {
            ensureResolvConf();
            ensureApkCompat();
            ensureBuildPackages(cb);
            cb.onProgress("Alpine rootfs already installed");
            return;
        }
        cb.onProgress("downloading Alpine minirootfs (~4MB) from " + ROOTFS_URL);
        downloadRootfs();
        cb.onProgress("extracting Alpine rootfs");
        if (!rootfs.exists() && !rootfs.mkdirs()) {
            throw new IOException("mkdir failed: " + rootfs);
        }
        // 用系统 toybox 的 tar 解压（Android 无内置 tar 库）
        exec(new String[]{"/system/bin/toybox", "tar", "xzf", download.getAbsolutePath(),
                "-C", rootfs.getAbsolutePath()}, null);
        if (!new File(rootfs, "bin/busybox").exists()) {
            throw new IOException("rootfs extraction failed: bin/busybox missing");
        }
        ensureResolvConf();
        ensureApkCompat();
        ensureBuildPackages(cb);
        cb.onProgress("sandbox installed: " + rootfs.getAbsolutePath());
    }

    /**
     * apk 兼容层：Android SELinux 禁止 app 域对 app_data_file 调用 link()，
     * 导致 apk 解包含硬链接的包（如 ncurses-terminfo-base 的 vt220）失败。
     * 用 LD_PRELOAD 垫片把被拒的 linkat 退化为文件拷贝，并在 PATH 前置 apk 包装脚本。
     */
    void ensureApkCompat() {
        if (!new File(rootfs, "bin/busybox").exists()) {
            return;
        }
        try {
            File shim = new File(rootfs, "usr/lib/nohardlink.so");
            copyAsset("lib/nohardlink.so", shim, true);
            File sbin = new File(rootfs, "usr/local/sbin");
            if (!sbin.exists() && !sbin.mkdirs()) {
                return;
            }
            File wrapper = new File(sbin, "apk");
            byte[] data = "#!/bin/sh\nLD_PRELOAD=/usr/lib/nohardlink.so exec /sbin/apk \"$@\"\n"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            if (!wrapper.exists() || wrapper.length() != data.length) {
                FileOutputStream out = new FileOutputStream(wrapper);
                try {
                    out.write(data);
                } finally {
                    out.close();
                }
                wrapper.setExecutable(true, false);
            }
        } catch (IOException ex) {
            Log.w(TAG, "install apk compat failed: " + ex.getMessage());
        }
    }

    /** glibc/musl 编译兼容层 */
    void ensureBuildHeaders() {
        if (!new File(rootfs, "bin/busybox").exists()) {
            return;
        }
        writeCompatHeader("struct_timespec.h",
                "#ifndef _BITS_TYPES_STRUCT_TIMESPEC_H\n"
                        + "#define _BITS_TYPES_STRUCT_TIMESPEC_H 1\n"
                        + "#include <time.h>\n"
                        + "#endif\n");
        writeCompatHeader("struct_timeval.h",
                "#ifndef _BITS_TYPES_STRUCT_TIMEVAL_H\n"
                        + "#define _BITS_TYPES_STRUCT_TIMEVAL_H 1\n"
                        + "#include <sys/time.h>\n"
                        + "#endif\n");
        writeBitsTypesHeader();
        patchSysTypes();
    }

    private void writeCompatHeader(String name, String body) {
        File dir = new File(rootfs, "usr/include/bits/types");
        File header = new File(dir, name);
        if (header.isFile() && header.length() > 0) {
            return;
        }
        String content = "/* Device2Device: glibc compat header for Alpine/musl */\n" + body;
        try {
            if (!dir.exists() && !dir.mkdirs()) {
                return;
            }
            try (FileOutputStream out = new FileOutputStream(header)) {
                out.write(content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        } catch (IOException ex) {
            Log.w(TAG, "write compat header " + name + " failed: " + ex.getMessage());
        }
    }

    private void writeBitsTypesHeader() {
        File header = new File(rootfs, "usr/include/bits/types.h");
        if (header.isFile() && header.length() > 0) {
            return;
        }
        String content = "/* Device2Device: glibc bits/types.h compat */\n"
                + "#ifndef _BITS_TYPES_H\n"
                + "#define _BITS_TYPES_H 1\n"
                + "#include <stdint.h>\n"
                + "typedef uint32_t __uint32_t;\n"
                + "typedef int32_t __int32_t;\n"
                + "typedef uint16_t __uint16_t;\n"
                + "typedef int16_t __int16_t;\n"
                + "typedef uint64_t __uint64_t;\n"
                + "typedef int64_t __int64_t;\n"
                + "typedef char *caddr_t;\n"
                + "#endif\n";
        try {
            File dir = header.getParentFile();
            if (dir != null && !dir.exists() && !dir.mkdirs()) {
                return;
            }
            try (FileOutputStream out = new FileOutputStream(header)) {
                out.write(content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        } catch (IOException ex) {
            Log.w(TAG, "write bits/types.h failed: " + ex.getMessage());
        }
    }

    /** 补齐 musl 缺少的 glibc 内部类型 */
    private void patchSysTypes() {
        File types = new File(rootfs, "usr/include/sys/types.h");
        if (!types.isFile()) {
            return;
        }
        try {
            String s = new String(java.nio.file.Files.readAllBytes(types.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8);
            if (s.contains("D2D_GLIBC_COMPAT_TYPES")) {
                return;
            }
            String anchor = "#include <features.h>\n";
            int at = s.indexOf(anchor);
            if (at < 0) {
                return;
            }
            String block = anchor + "\n"
                    + "/* Device2Device glibc compat types for Linux-origin projects */\n"
                    + "#ifndef D2D_GLIBC_COMPAT_TYPES\n"
                    + "#define D2D_GLIBC_COMPAT_TYPES\n"
                    + "#include <stdint.h>\n"
                    + "typedef uint32_t __uint32_t;\n"
                    + "typedef int32_t __int32_t;\n"
                    + "typedef uint16_t __uint16_t;\n"
                    + "typedef int16_t __int16_t;\n"
                    + "typedef uint64_t __uint64_t;\n"
                    + "typedef int64_t __int64_t;\n"
                    + "#ifndef D2D_CADDR_T_DEFINED\n"
                    + "#define D2D_CADDR_T_DEFINED\n"
                    + "typedef char *caddr_t;\n"
                    + "#endif\n"
                    + "#endif\n";
            s = s.substring(0, at) + block + s.substring(at + anchor.length());
            String caddr = "typedef char *caddr_t;";
            int ci = s.indexOf(caddr);
            if (ci >= 0) {
                String guarded = "#ifndef D2D_CADDR_T_DEFINED\n"
                        + caddr + "\n"
                        + "#define D2D_CADDR_T_DEFINED\n"
                        + "#endif";
                s = s.substring(0, ci) + guarded + s.substring(ci + caddr.length());
            }
            try (FileOutputStream out = new FileOutputStream(types)) {
                out.write(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        } catch (Exception ex) {
            Log.w(TAG, "patch sys/types.h failed: " + ex.getMessage());
        }
    }

    /** 按需安装编译依赖 */
    private void ensureBuildPackages(Progress cb) {
        boolean noHeaders = !new File(rootfs, "usr/include/asm/types.h").isFile();
        boolean noPkgConfig = !new File(rootfs, "usr/bin/pkg-config").isFile();
        if (noHeaders || noPkgConfig) {
            try {
                if (cb != null) {
                    cb.onProgress("installing build headers and pkgconf");
                }
                String cmd = "LD_PRELOAD=/usr/lib/nohardlink.so /sbin/apk add --no-cache"
                        + (noHeaders ? " linux-headers" : "")
                        + (noPkgConfig ? " pkgconf" : "");
                exec(command(cmd, "/root", "/dev/null"), null);
            } catch (Exception ex) {
                Log.w(TAG, "install build headers failed: " + ex.getMessage());
            }
        }
        // apk 可能覆盖 sys/types.h，安装后重新补丁
        ensureBuildHeaders();
    }

    /** Alpine minirootfs 不带 resolv.conf，缺了它 apk add 等联网操作无法解析域名 */
    void ensureResolvConf() {
        // 进入沙箱时补齐编译兼容头
        ensureBuildHeaders();
        File etc = new File(rootfs, "etc");
        if (!etc.exists() && !etc.mkdirs()) {
            return;
        }
        File resolv = new File(etc, "resolv.conf");
        if (resolv.exists() && resolv.length() > 0) {
            return;
        }
        try (FileOutputStream out = new FileOutputStream(resolv)) {
            out.write("nameserver 1.1.1.1\nnameserver 8.8.8.8\nnameserver 223.5.5.5\n"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (IOException ex) {
            Log.w(TAG, "write resolv.conf failed: " + ex.getMessage());
        }
    }

    private void downloadRootfs() throws IOException {
        HttpURLConnection conn = null;
        InputStream in = null;
        FileOutputStream out = null;
        try {
            conn = (HttpURLConnection) new URL(ROOTFS_URL).openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);
            conn.setInstanceFollowRedirects(true);
            int code = conn.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                throw new IOException("download failed: HTTP " + code);
            }
            in = conn.getInputStream();
            out = new FileOutputStream(download);
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.flush();
        } finally {
            if (in != null) {
                try { in.close(); } catch (IOException ignored) {}
            }
            if (out != null) {
                try { out.close(); } catch (IOException ignored) {}
            }
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    /** 构造在当前沙箱里执行给定命令的 proot 命令行 */
    String[] command(String shellCommand, String cwd, String cwdProbeGuestPath) {
        File proot = new File(binDir, "proot");
        File loader = new File(libDir, "loader");
        List<String> args = new ArrayList<>();
        args.add(proot.getAbsolutePath());
        args.add("--kill-on-exit");
        args.add("-r");
        args.add(rootfs.getAbsolutePath());
        // 宿主系统路径：proot 自身链接器 + musl /proc/self/exe 解析都需要
        args.add("-b"); args.add("/system:/system");
        args.add("-b"); args.add("/vendor:/vendor");
        args.add("-b"); args.add("/apex:/apex");
        args.add("-b"); args.add("/linkerconfig/ld.config.txt:/linkerconfig/ld.config.txt");
        args.add("-b"); args.add("/proc:/proc");
        args.add("-b"); args.add("/dev:/dev");
        // 把用户家目录挂进 guest 的 /host，方便在沙箱内访问/交换文件
        if (hostHome != null) {
            args.add("-b"); args.add(hostHome.getAbsolutePath() + ":/host");
        }
        args.add("-0");                       // guest 内伪装 root
        args.add("-w");
        args.add(cwd == null || cwd.isEmpty() ? "/root" : cwd);
        // 每条沙箱命令都在新的临时 sh 进程里执行：
        // 1) 先加载登录 profile，让 ~/.profile 里的 PATH/环境变量对每条命令持续生效；
        // 2) 用 eval 执行命令，使 profile 里定义的 alias（如 ll）在解析命令时可用；
        // 3) 命令结束后把最终 cwd 写入探针文件，供宿主更新下一次命令的 -w 目录（cd 跨命令保留），
        //    并用原退出码 exit，避免探针影响命令返回码。
        String loginInit = "if [ -r /etc/profile ]; then . /etc/profile; fi; "
                + "if [ -r \"$HOME/.profile\" ]; then . \"$HOME/.profile\"; fi; "
                + "eval \"$1\"; __d2d_rc=$?; "
                + "pwd > \"$2\" 2>/dev/null; "
                + "exit $__d2d_rc";
        args.add("/bin/sh");
        args.add("-c");
        args.add(loginInit);
        args.add("sh");
        args.add(shellCommand);
        args.add(cwdProbeGuestPath == null ? "/dev/null" : cwdProbeGuestPath);
        // 环境在 exec 时设置（见 exec()）
        return args.toArray(new String[0]);
    }

    String[] env(String[] sessionEnv) {
        List<String> out = new ArrayList<>();
        if (sessionEnv != null) {
            for (String e : sessionEnv) {
                // 沙箱内使用 Linux 风格 PATH，不继承 Android 的 /system/bin
                if (e != null && !e.startsWith("PATH=")) {
                    out.add(e);
                }
            }
        }
        out.add("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
        out.add("HOME=/root");
        // 沙箱内程序使用 256 色终端类型，配合命令输出中的 ANSI 颜色转义
        out.add("TERM=xterm-256color");
        out.add("COLORTERM=truecolor");
        out.add("CLICOLOR=1");
        out.add("PROOT_LOADER=" + new File(libDir, "loader").getAbsolutePath());
        out.add("PROOT_TMP_DIR=" + tmpDir.getAbsolutePath());
        out.add("LD_LIBRARY_PATH=" + libDir.getAbsolutePath());
        return out.toArray(new String[0]);
    }

    /** 执行一条宿主命令并等待，把输出逐行交给 cb（null=忽略） */
    int exec(String[] argv, LineCallback cb) throws Exception {
        Process p = Runtime.getRuntime().exec(argv);
        final LineCallback target = cb;
        Thread pump = new Thread(() -> {
            try {
                BufferedReader br = new BufferedReader(new InputStreamReader(
                        p.getInputStream(), java.nio.charset.StandardCharsets.UTF_8));
                String line;
                while ((line = br.readLine()) != null) {
                    if (target != null) {
                        target.onLine(line);
                    }
                }
            } catch (IOException ignored) {
            }
        }, "sandbox-out");
        pump.setDaemon(true);
        pump.start();
        int code = p.waitFor();
        pump.join(2000);
        return code;
    }

    interface Progress {
        void onProgress(String line);
    }

    interface LineCallback {
        void onLine(String line);
    }
}
