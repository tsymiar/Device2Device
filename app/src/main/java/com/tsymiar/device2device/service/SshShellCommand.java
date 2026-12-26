package com.tsymiar.device2device.service;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Process;
import android.os.StatFs;
import android.os.SystemClock;
import android.util.Log;

import com.tsymiar.device2device.utils.Utils;
import com.tsymiar.device2device.wrapper.PtyWrapper;

import org.apache.sshd.common.AttributeRepository;
import org.apache.sshd.common.channel.PtyMode;
import org.apache.sshd.server.Environment;
import org.apache.sshd.server.ExitCallback;
import org.apache.sshd.server.channel.ChannelSession;
import org.apache.sshd.server.command.Command;

import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FilterOutputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilenameFilter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * SSH shell / exec 通道实现：交互 shell 由 {@code start(env)} 起的线程循环读命令，
 * 单条命令复用 {@code execute()}。
 *
 * 账户间以 {@code rootDir/users/<user>} 为家目录与访问边界（cd 越界被拦）；
 * 支持 ; && || 链式、>< 重定向、通配符，未识别命令转交 /system/bin/sh -c。
 *
 * shell 状态（cwd + env）按 SSH 会话持久化，exec 模式下的 cd / export 也能跨命令保留。
 */
class SshShellCommand implements Command, Runnable {
    private static final String TAG = "SshShellCommand";

    /** execute() 返回此值表示 exit / 断开，外层循环应结束 */
    private static final int EXIT_SHELL = -1000;
    private static final int MAX_CAT_BYTES = 256 * 1024;
    private static final int EXTERNAL_TIMEOUT_SECONDS = 10;
    private static final String HOST = Build.DEVICE;

    private static final AttributeRepository.AttributeKey<ShellState> ATTR_STATE =
            new AttributeRepository.AttributeKey<ShellState>() {};

    private final Context appContext;
    /** 全局根目录，仅 df 统计用 */
    private final File rootDir;
    /** 家目录 = 命令访问边界 */
    private final File userHome;
    private final String userName;
    /** null = 交互式 shell，非 null = exec 单条命令 */
    private final String singleCommand;

    private InputStream in;
    private OutputStream out;
    private OutputStream err;
    private ExitCallback callback;

    private Thread thread;
    private volatile boolean stopped;
    /** 交互 shell 的输入行队列：读线程入队，主循环与沙箱子进程消费 */
    private volatile BlockingQueue<String> inputQueue;
    /** readCommand 返回的 Ctrl-C 标记 */
    private static final String CMD_CANCEL = "\u0003";
    /** 输入结束哨兵（按引用比较） */
    private static final String INPUT_EOF = new String("input-eof");
    /** readCommand 阻塞期间 PTY 子进程接管输入，重交输入线程重新分派 */
    private static final String RETRY_RAW = new String("retry-raw");
    /** 宿主 shell 可补全的内置命令 */
    private static final String[] BUILTIN_COMMANDS = {
            "exit", "logout", "help", "pwd", "ls", "cd", "cat", "echo", "env", "export",
            "whoami", "id", "uname", "date", "df", "ip", "hostname", "mkdir", "rm",
            "touch", "cp", "mv", "head", "tail", "wc", "grep", "sort", "uniq", "find",
            "du", "stat", "prefix", "pkg", "which", "termux", "sandbox", "clear"
    };
    /** 会话级 cwd + env，从会话属性取，避免每次 exec 重置 */
    private ShellState state;
    /** Android 上 sshd 的 PTY 回显不生效，真实终端改由服务端回显 */
    private boolean hasPty;
    /** 真实终端需逐字符回显；内置客户端(D2DAPP)自带输入框，不需要 */
    private boolean echoInput;
    /** 交互沙箱 PTY 子进程运行时的 master fd；>=0 时输入线程把原始按键直接转发（ESC/Tab/readline） */
    private volatile int rawInputFd = -1;
    /** 保护 rawInputFd 与 PTY master 写入/关闭的竞态 */
    private final Object rawLock = new Object();
    /** 交互 shell 命令历史（上下方向键） */
    private final List<String> historyCmds = new ArrayList<>();
    private int historyIdx = 0;
    private String historyDraft = "";
    /** 当前命令行里灰色联想后缀的显示长度：追加字符时用来把光标挪过它 */
    private int lastHintLen = 0;
    /** 沙箱 cwd 探针（guest 路径，本会话唯一）：命令结束后由子 shell 写入最终 pwd */
    private final String sandboxCwdProbe = "/tmp/.d2d_cwd_" + Long.toHexString(System.nanoTime());

    /** 会话级工作状态：cwd + env + 沙箱 */
    static final class ShellState {
        final File userHome;
        final String userName;
        File cwd;
        final Map<String, String> env = new HashMap<>();
        SandboxEnv sandbox;
        boolean inSandbox;
        /** 沙箱内当前目录：每条命令在新进程执行，由探针文件跨命令维护 */
        String sandboxCwd = "/root";

        ShellState(File userHome, String userName) {
            this.userHome = userHome;
            this.userName = userName;
            this.cwd = userHome;
            env.put("USER", userName);
            env.put("HOME", userHome.getAbsolutePath());
            env.put("SHELL", "/system/bin/sh");
            // Termux 风格的应用内前缀：用户可以往 $PREFIX/bin 放自己的可执行文件/脚本，
            // 外部命令会继承这里的 PATH 和 PREFIX，不需要 root 也不用装 Termux。
            File prefix = new File(userHome, "usr");
            File bin = new File(prefix, "bin");
            File lib = new File(prefix, "lib");
            File tmp = new File(prefix, "tmp");
            if (!bin.exists()) bin.mkdirs();
            if (!lib.exists()) lib.mkdirs();
            if (!tmp.exists()) tmp.mkdirs();
            env.put("PREFIX", prefix.getAbsolutePath());
            env.put("PATH", bin.getAbsolutePath() + ":/system/bin:/system/xbin:/sbin");
            env.put("TMPDIR", tmp.getAbsolutePath());
            env.put("LANG", "C.UTF-8");
            env.put("PWD", userHome.getAbsolutePath());
            if (!env.containsKey("TERM")) {
                env.put("TERM", "xterm");
            }
        }
    }

    SshShellCommand(Context appContext, File rootDir, String userName, String singleCommand) {
        this.appContext = appContext.getApplicationContext();
        this.rootDir = rootDir;
        this.userName = (userName == null || userName.isEmpty()) ? "shell" : userName;
        this.userHome = new File(rootDir, "users" + File.separator + this.userName);
        if (!userHome.exists()) {
            userHome.mkdirs();
        }
        this.singleCommand = singleCommand;
    }

    @Override
    public void setInputStream(InputStream in) {
        this.in = in;
    }

    @Override
    public void setOutputStream(OutputStream out) {
        this.out = out;
    }

    @Override
    public void setErrorStream(OutputStream err) {
        this.err = err;
    }

    @Override
    public void setExitCallback(ExitCallback callback) {
        this.callback = callback;
    }

    @Override
    public void start(ChannelSession session, Environment env) throws IOException {
        ShellState st = session.getSession().getAttribute(ATTR_STATE);
        if (st == null) {
            st = new ShellState(userHome, userName);
            session.getSession().setAttribute(ATTR_STATE, st);
        }
        this.state = st;
        // 真实终端会请求 PTY 并依赖回显，但 Android 上 PTY 回显不生效 → 服务端逐字符回显；
        // 内置客户端带 D2DAPP=1，自带输入框，不回显以免重复。
        boolean pty = false;
        boolean isApp = false;
        if (env != null) {
            Map<PtyMode, Integer> modes = env.getPtyModes();
            pty = modes != null && !modes.isEmpty();
            if (env.getEnv() != null) {
                isApp = "1".equals(env.getEnv().get("D2DAPP"));
            }
        }
        this.hasPty = pty;
        this.echoInput = pty && !isApp;
        // 客户端环境变量合入：TERM 以真实客户端为准（xterm-256color 等），其余不覆盖预设
        if (env != null && env.getEnv() != null) {
            for (Map.Entry<String, String> e : env.getEnv().entrySet()) {
                if ("TERM".equals(e.getKey()) || !st.env.containsKey(e.getKey())) {
                    st.env.put(e.getKey(), e.getValue());
                }
            }
        }
        thread = new Thread(this, "ssh-shell-" + userName);
        thread.setDaemon(true);
        thread.start();
    }

    @Override
    public void destroy(ChannelSession channel) throws Exception {
        Log.i(TAG, "shell destroy() called");
        stopped = true;
        Thread t = thread;
        if (t != null) {
            t.interrupt();
        }
    }

    @Override
    public void run() {
        int exitCode = 0;
        PrintStream o = null;
        PrintStream e = null;
        try {
            if (singleCommand != null) {
                // exec 面向本应用客户端，纯 \n 即可
                o = new PrintStream(new BufferedOutputStream(out, 8192), true, "UTF-8");
                e = (err != null && err != out)
                        ? new PrintStream(new BufferedOutputStream(err, 8192), true, "UTF-8") : o;
            } else {
                // 真实终端用 CRLF；同时兼容字面 ANSI 转义
                o = new PrintStream(new BufferedOutputStream(
                        new AnsiTextFilterOutputStream(new CrlfFilterOutputStream(out)), 8192),
                        true, "UTF-8");
                e = (err != null && err != out)
                        ? new PrintStream(new BufferedOutputStream(
                        new AnsiTextFilterOutputStream(new CrlfFilterOutputStream(err)), 8192),
                        true, "UTF-8") : o;
            }
            if (singleCommand != null) {
                exitCode = execute(singleCommand, o, e);
                if (exitCode == EXIT_SHELL) {
                    exitCode = 0;
                }
            } else {
                o.println("Device2Device shell —— 已登录为 " + state.userName
                        + "，家目录 " + state.userHome.getAbsolutePath());
                o.println("内置命令集，输入 help 查看；支持 ; && || 串联、> >> < 重定向、* ? 通配");
                o.println("应用内环境 PREFIX=" + state.env.get("PREFIX")
                        + "，$PREFIX/bin 中的程序可直接运行（pkg 查看）");
                o.println("Alpine Linux 沙箱：sandbox install 安装 · sandbox enter 进入 · exit 返回");
                o.println("  沙箱内装软件：apk update && apk add <包名>（如 apk add curl vim python3）");
                o.println("  编译 C/C++ 项目：apk add --no-cache gcc musl-dev make cmake pkgconf");
                o.println("  （sandbox help 查看全部用法）");
                o.print(prompt());
                o.flush();
                Log.i(TAG, "shell loop start, hasPty=" + hasPty + ", echoInput=" + echoInput);
                final PrintStream outP = o;
                final BlockingQueue<String> queue = new LinkedBlockingQueue<>();
                inputQueue = queue;
                final BufferedReader reader =
                        new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
                // 独立输入线程：普通时逐行读取并回显入队；沙箱 PTY 子进程运行时把原始按键
                // 直接写入 PTY master，由子进程的 readline/vim 处理 ESC/Tab/方向键。
                Thread inputThread = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            while (!stopped) {
                                if (rawInputFd >= 0) {
                                    if (!forwardRawKey(reader, queue)) {
                                        break;
                                    }
                                    continue;
                                }
                                String l = readCommand(reader, outP, echoInput);
                                if (l == null) {
                                    break;
                                }
                                if (l == RETRY_RAW) {
                                    continue;
                                }
                                queue.put(l);
                            }
                        } catch (Exception ignored) {
                        }
                        try {
                            queue.put(INPUT_EOF);
                        } catch (InterruptedException ignored) {
                        }
                    }
                }, "ssh-input-" + userName);
                inputThread.setDaemon(true);
                inputThread.start();
                while (!stopped) {
                    String line;
                    try {
                        line = queue.take();
                    } catch (InterruptedException ie) {
                        break;
                    }
                    if (line == INPUT_EOF) {
                        break;
                    }
                    if (CMD_CANCEL.equals(line)) {
                        o.print(prompt());
                        o.flush();
                        continue;
                    }
                    Log.i(TAG, "shell recv: [" + line + "]");
                    int code;
                    try {
                        code = execute(line, o, e);
                    } catch (Throwable t) {
                        // 单条命令异常不能关掉 shell，否则后续全报"未连接"
                        o.println(ansi("1;31", "命令执行出错: " + t.getMessage()));
                        code = 1;
                    }
                    if (code == EXIT_SHELL) {
                        break;
                    }
                    o.print(prompt());
                    o.flush();
                }
                Log.i(TAG, stopped ? "shell loop exit: destroyed" : "shell loop exit: input EOF");
                o.println("bye");
            }
        } catch (Exception ex) {
            // 断开时读输入必抛异常，属正常结束
            Log.w(TAG, "shell ended: " + ex.getMessage());
        } finally {
            if (o != null) {
                o.flush();
            }
            if (e != null && e != o) {
                e.flush();
            }
            flushQuietly(out);
            flushQuietly(err);
            ExitCallback cb = callback;
            if (cb != null) {
                cb.onExit(exitCode);
            }
        }
    }

    /** 是否输出 ANSI 颜色转义：真实终端 PTY 且 TERM 不是 dumb */
    private boolean colorEnabled() {
        if (!hasPty || state == null) {
            return false;
        }
        String term = state.env.get("TERM");
        return term == null || !"dumb".equalsIgnoreCase(term.trim());
    }

    /** 按需给文本包裹 ANSI SGR 颜色序列 */
    private String ansi(String code, String text) {
        return colorEnabled() ? "\033[" + code + "m" + text + "\033[0m" : text;
    }

    private String prompt() {
        if (state.inSandbox) {
            String cwd = state.sandboxCwd == null || state.sandboxCwd.isEmpty()
                    ? "/root" : state.sandboxCwd;
            String shown;
            if (cwd.equals("/root")) {
                shown = "~";
            } else if (cwd.startsWith("/root/")) {
                shown = "~" + cwd.substring(5);
            } else {
                shown = cwd;
            }
            if (!colorEnabled()) {
                return "root@alpine:" + shown + "# ";
            }
            return "\033[1;32mroot@alpine\033[0m:\033[1;36m" + shown
                    + "\033[0m \033[1;31m#\033[0m ";
        }
        String shown = relPath(state.cwd);
        if (!colorEnabled()) {
            return state.userName + "@" + HOST + ":" + shown + "$ ";
        }
        return "\033[1;32m" + state.userName + "@" + HOST + "\033[0m:\033[1;34m"
                + shown + "\033[0m \033[1;36m$\033[0m ";
    }

    /** 绝对路径压成家目录相对简写（~、~/xxx） */
    private String relPath(File f) {
        String home = state.userHome.getAbsolutePath();
        String abs = f.getAbsolutePath();
        if (abs.equals(home)) {
            return "~";
        }
        if (abs.startsWith(home + File.separator)) {
            return "~" + abs.substring(home.length());
        }
        return abs;
    }

    /**
     * 逐字符读一行：必须用 read()，Android 上 BufferedReader.readLine() 会在第一条命令后
     * 误判 EOF 并关闭 shell。行结束兼容真实终端的 \r(\r\n) 与内置客户端的 \n。
     *
     * <p>真实终端（echoChars=true）下支持 ANSI 转义序列：左右移动、Home/End/Delete、
     * 上下方向键历史、Tab 补全（命令/路径/沙箱 rootfs 路径）、Ctrl-A/E/B/F/K/U/W/L；
     * ESC 序列整体识别，不再当普通字符写进命令行。返回 null 表示对端断开。
     */
    private String readCommand(BufferedReader reader, PrintStream o, boolean echoChars)
            throws IOException {
        StringBuilder sb = new StringBuilder();
        int cursor = 0;
        while (true) {
            int c = reader.read();
            if (c == -1) {
                return sb.length() == 0 ? null : sb.toString();
            }
            if (rawInputFd >= 0) {
                // 本线程此前阻塞在 readCommand，期间沙箱 PTY 子进程已接管原始输入：
                // 把期间敲下的按键连同已缓存内容转交 PTY，随后由原始转发循环处理
                if (c == 0x03) {
                    return CMD_CANCEL;
                }
                StringBuilder pending = new StringBuilder(sb);
                pending.append((char) c);
                synchronized (rawLock) {
                    if (rawInputFd >= 0) {
                        byte[] bytes = pending.toString().getBytes(StandardCharsets.UTF_8);
                        PtyWrapper.writePty(rawInputFd, bytes, 0, bytes.length);
                    }
                }
                return RETRY_RAW;
            }
            if (c == '\n' || c == '\r') {
                if (c == '\r') {
                    // 不能阻塞预读：否则要按两次回车；ready() 非阻塞，\r\n 连到时顺带吞掉 \n
                    try {
                        if (reader.ready()) {
                            reader.mark(1);
                            int n = reader.read();
                            if (n != '\n') {
                                reader.reset();
                            }
                        }
                    } catch (IOException ignored) {
                    }
                }
                lastHintLen = 0;
                if (echoChars) {
                    // 清掉可能显示的灰色联想后缀后再换行
                    o.print("\r\033[K");
                    o.print(prompt());
                    o.print(sb);
                    o.print("\r\n");
                    o.flush();
                }
                String line = sb.toString();
                if (!line.trim().isEmpty()
                        && (historyCmds.isEmpty()
                        || !line.equals(historyCmds.get(historyCmds.size() - 1)))) {
                    historyCmds.add(line);
                    if (historyCmds.size() > 200) {
                        historyCmds.remove(0);
                    }
                }
                historyIdx = historyCmds.size();
                historyDraft = "";
                return line;
            }
            if (c == 0x03) { // Ctrl-C：放弃当前行
                lastHintLen = 0;
                if (echoChars) {
                    o.print("\r\033[K^C\r\n");
                    o.flush();
                }
                historyIdx = historyCmds.size();
                historyDraft = "";
                return CMD_CANCEL;
            }
            if (c == 0x1b) { // ESC / ANSI 转义序列：整体识别，不写入命令行
                int n = readEscChar(reader);
                if (n == '[') {
                    StringBuilder params = new StringBuilder();
                    int fin = -2;
                    while (true) {
                        int x = readEscChar(reader);
                        if (x == -2 || x == -1) {
                            break;
                        }
                        if (x >= 0x40 && x <= 0x7e) {
                            fin = x;
                            break;
                        }
                        if (params.length() < 12) {
                            params.append((char) x);
                        }
                    }
                    if (fin != -2) {
                        cursor = handleTerminalKey(fin, params.toString(), sb, cursor, o, echoChars);
                    }
                } else if (n == 'O') { // SS3（应用模式方向键）
                    int fin = readEscChar(reader);
                    if (fin != -2 && fin != -1) {
                        cursor = handleTerminalKey(fin, "", sb, cursor, o, echoChars);
                    }
                }
                continue;
            }
            if (c == 0x7f || c == 0x08) { // DEL / Backspace
                if (cursor > 0) {
                    sb.deleteCharAt(cursor - 1);
                    cursor--;
                    redrawLine(o, echoChars, sb, cursor);
                }
                continue;
            }
            if (c == '\t') { // Tab 补全
                cursor = completeLine(sb, cursor, o, echoChars);
                continue;
            }
            if (c < 0x20) { // 其余控制键：行编辑快捷键
                switch (c) {
                    case 0x01: // Ctrl-A
                        cursor = 0;
                        redrawLine(o, echoChars, sb, cursor);
                        break;
                    case 0x05: // Ctrl-E
                        cursor = sb.length();
                        redrawLine(o, echoChars, sb, cursor);
                        break;
                    case 0x02: // Ctrl-B
                        if (cursor > 0) {
                            cursor--;
                            redrawLine(o, echoChars, sb, cursor);
                        }
                        break;
                    case 0x06: // Ctrl-F
                        if (cursor < sb.length()) {
                            cursor++;
                            redrawLine(o, echoChars, sb, cursor);
                        }
                        break;
                    case 0x04: // Ctrl-D：删除光标处字符
                        if (cursor < sb.length()) {
                            sb.deleteCharAt(cursor);
                            redrawLine(o, echoChars, sb, cursor);
                        }
                        break;
                    case 0x0b: // Ctrl-K：删到行尾
                        if (cursor < sb.length()) {
                            sb.setLength(cursor);
                            redrawLine(o, echoChars, sb, cursor);
                        }
                        break;
                    case 0x15: // Ctrl-U：删到行首
                        if (cursor > 0) {
                            sb.delete(0, cursor);
                            cursor = 0;
                            redrawLine(o, echoChars, sb, cursor);
                        }
                        break;
                    case 0x17: { // Ctrl-W：删前一个词
                        if (cursor > 0) {
                            int p = cursor;
                            while (p > 0 && sb.charAt(p - 1) == ' ') {
                                p--;
                            }
                            while (p > 0 && sb.charAt(p - 1) != ' ') {
                                p--;
                            }
                            sb.delete(p, cursor);
                            cursor = p;
                            redrawLine(o, echoChars, sb, cursor);
                        }
                        break;
                    }
                    case 0x0c: // Ctrl-L：清屏重绘
                        if (echoChars) {
                            o.print("\033[2J\033[H");
                        }
                        redrawLine(o, echoChars, sb, cursor);
                        break;
                    default:
                        break; // 忽略不支持的按键，避免控制字符混入命令行
                }
                continue;
            }
            if (cursor == sb.length()) {
                sb.append((char) c);
                cursor++;
                if (echoChars) {
                    // 行尾追加只回显这个字符并刷新后缀，不再整行重画
                    echoAppend(o, sb, (char) c);
                }
            } else {
                sb.insert(cursor, (char) c);
                cursor++;
                redrawLine(o, echoChars, sb, cursor);
            }
        }
    }

    /** 转义序列后续字符读取：最多等待约 60ms，单 ESC 立即返回 -2 */
    private int readEscChar(BufferedReader reader) {
        for (int i = 0; i < 30; i++) {
            try {
                if (reader.ready()) {
                    return reader.read();
                }
                Thread.sleep(2);
            } catch (Exception ignored) {
                return -2;
            }
        }
        return -2;
    }

    /** 处理方向键/Home/End/Delete 等终端按键 */
    private int handleTerminalKey(int key, String params, StringBuilder sb, int cursor,
                                  PrintStream o, boolean echo) {
        switch (key) {
            case 'A': // 上：上一条历史
                if (historyIdx > 0) {
                    if (historyIdx == historyCmds.size()) {
                        historyDraft = sb.toString();
                    }
                    historyIdx--;
                    sb.setLength(0);
                    sb.append(historyCmds.get(historyIdx));
                    cursor = sb.length();
                    redrawLine(o, echo, sb, cursor);
                }
                break;
            case 'B': // 下：下一条历史或草稿
                if (historyIdx < historyCmds.size()) {
                    historyIdx++;
                    sb.setLength(0);
                    if (historyIdx >= historyCmds.size()) {
                        sb.append(historyDraft);
                    } else {
                        sb.append(historyCmds.get(historyIdx));
                    }
                    cursor = sb.length();
                    redrawLine(o, echo, sb, cursor);
                }
                break;
            case 'C': // 右：光标已在行尾时采纳灰色联想后缀
                if (cursor < sb.length()) {
                    cursor++;
                    redrawLine(o, echo, sb, cursor);
                } else if (echo) {
                    String hint = inlineHint(sb, cursor);
                    if (hint != null && !hint.isEmpty()) {
                        sb.append(hint);
                        cursor = sb.length();
                        redrawLine(o, true, sb, cursor);
                    }
                }
                break;
            case 'D': // 左
                if (cursor > 0) {
                    cursor--;
                    redrawLine(o, echo, sb, cursor);
                }
                break;
            case 'H': // Home
                cursor = 0;
                redrawLine(o, echo, sb, cursor);
                break;
            case 'F': // End
                cursor = sb.length();
                redrawLine(o, echo, sb, cursor);
                break;
            case '~': // ESC [ 1/3/4/7/8 ~
                if (params.equals("3")) { // Delete
                    if (cursor < sb.length()) {
                        sb.deleteCharAt(cursor);
                        redrawLine(o, echo, sb, cursor);
                    }
                } else if (params.equals("1") || params.equals("7")) {
                    cursor = 0;
                    redrawLine(o, echo, sb, cursor);
                } else if (params.equals("4") || params.equals("8")) {
                    cursor = sb.length();
                    redrawLine(o, echo, sb, cursor);
                }
                break;
            default:
                break;
        }
        return cursor;
    }

    /** 清行并重绘提示符 + 当前命令行 + 灰色行内联想后缀，再把光标移到 cursor */
    private void redrawLine(PrintStream o, boolean echo, StringBuilder sb, int cursor) {
        if (!echo) {
            lastHintLen = 0;
            return;
        }
        o.print("\r\033[K");
        o.print(prompt());
        o.print(sb);
        String hint = inlineHint(sb, cursor);
        if (hint != null && !hint.isEmpty()) {
            // 24 位终端用 256 色灰；不支持颜色的终端不输出避免乱码
            o.print("\033[38;5;244m");
            o.print(hint);
            o.print("\033[0m");
            o.print("\033[" + hint.length() + "D");
            lastHintLen = hint.length();
        } else {
            lastHintLen = 0;
        }
        int back = sb.length() - cursor;
        if (back > 0) {
            o.print("\033[" + back + "D");
        }
        o.flush();
    }

    /** 行尾追加一个字符的快速回显：挪过后缀、输出该字符、补上新后缀 */
    private void echoAppend(PrintStream o, StringBuilder sb, char c) {
        if (lastHintLen > 0) {
            o.print("\033[" + lastHintLen + "D");
        }
        o.print(c);
        int cursor = sb.length();
        String hint = inlineHint(sb, cursor);
        if (hint != null && !hint.isEmpty()) {
            o.print("\033[38;5;244m");
            o.print(hint);
            o.print("\033[0m");
            o.print("\033[" + hint.length() + "D");
            lastHintLen = hint.length();
        } else {
            lastHintLen = 0;
        }
        o.flush();
    }

    /**
     * 行内脚本/命令/路径联想：只在真实终端、回车末尾且启用颜色时返回灰色后缀。
     * 来源：内置命令、$PREFIX/bin、沙箱 PATH/脚本目录、当前目录路径；唯一或可扩展的公共前缀才展示。
     */
    private String inlineHint(StringBuilder sb, int cursor) {
        if (!echoInput || !colorEnabled() || cursor != sb.length() || sb.length() == 0) {
            return null;
        }
        String line = sb.toString();
        char last = line.charAt(line.length() - 1);
        if (last == ' ' || last == '\t') {
            return null;
        }
        // 引号内不做命令联想，避免污染字符串输入
        int single = 0, dbl = 0;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (ch == '\'' && (i == 0 || line.charAt(i - 1) != '\\')) single++;
            else if (ch == '"' && (i == 0 || line.charAt(i - 1) != '\\')) dbl++;
        }
        if ((single & 1) != 0 || (dbl & 1) != 0) {
            return null;
        }
        int start = cursor;
        while (start > 0) {
            char ch = sb.charAt(start - 1);
            if (ch == ' ' || ch == '\t' || ch == ';' || ch == '|' || ch == '&'
                    || ch == '>' || ch == '<') {
                break;
            }
            start--;
        }
        String prefix = sb.substring(start, cursor);
        if (prefix.isEmpty()) {
            return null;
        }
        int before = start - 1;
        while (before >= 0 && (sb.charAt(before) == ' ' || sb.charAt(before) == '\t')) {
            before--;
        }
        boolean cmdPos = before < 0 || ";|&".indexOf(sb.charAt(before)) >= 0;
        boolean sandbox = state.inSandbox && state.sandbox != null
                && state.sandbox.isInstalled();
        List<String> cands;
        if (cmdPos && prefix.indexOf('/') < 0 && !prefix.startsWith(".")
                && !prefix.startsWith("~")) {
            cands = commandCandidates(prefix, sandbox);
        } else {
            cands = pathCandidates(prefix, sandbox);
        }
        List<String> longer = new ArrayList<>();
        for (String c : cands) {
            if (c != null && c.length() > prefix.length()
                    && c.regionMatches(true, 0, prefix, 0, prefix.length())) {
                longer.add(c);
            }
        }
        if (longer.isEmpty()) {
            return null;
        }
        if (longer.size() == 1) {
            return longer.get(0).substring(prefix.length());
        }
        String lcp = longestCommonPrefix(longer);
        if (lcp.length() > prefix.length()) {
            return lcp.substring(prefix.length());
        }
        // 多个候选且无公共扩展：优先展示最短候选，减少无关长名干扰
        String best = longer.get(0);
        for (String s : longer) {
            if (s.length() < best.length()) {
                best = s;
            }
        }
        return best.substring(prefix.length());
    }

    /** Tab 补全：返回新的光标位置 */
    private int completeLine(StringBuilder sb, int cursor, PrintStream o, boolean echo) {
        int start = cursor;
        while (start > 0) {
            char ch = sb.charAt(start - 1);
            if (ch == ' ' || ch == '\t' || ch == ';' || ch == '|' || ch == '&'
                    || ch == '>' || ch == '<') {
                break;
            }
            start--;
        }
        String prefix = sb.substring(start, cursor);
        int before = start - 1;
        while (before >= 0 && (sb.charAt(before) == ' ' || sb.charAt(before) == '\t')) {
            before--;
        }
        boolean cmdPos = before < 0 || ";|&".indexOf(sb.charAt(before)) >= 0;
        boolean sandbox = state.inSandbox && state.sandbox != null
                && state.sandbox.isInstalled();
        List<String> cands;
        if (cmdPos && prefix.indexOf('/') < 0 && !prefix.startsWith(".")
                && !prefix.startsWith("~")) {
            cands = commandCandidates(prefix, sandbox);
        } else {
            cands = pathCandidates(prefix, sandbox);
        }
        if (cands.isEmpty()) {
            return cursor;
        }
        if (cands.size() > 1) {
            String lcp = longestCommonPrefix(cands);
            if (lcp.length() <= prefix.length()) {
                if (echo) {
                    o.print("\r\n");
                    StringBuilder line = new StringBuilder();
                    int shown = Math.min(cands.size(), 80);
                    for (int i = 0; i < shown; i++) {
                        if (i > 0) {
                            line.append("  ");
                        }
                        String c = cands.get(i);
                        line.append(colorEnabled() ? "\033[1;36m" + c + "\033[0m" : c);
                    }
                    if (cands.size() > shown) {
                        line.append("  ...");
                    }
                    o.print(line);
                    o.print("\r\n");
                    redrawLine(o, true, sb, cursor);
                }
                return cursor;
            }
            sb.replace(start, cursor, lcp);
            cursor = start + lcp.length();
            redrawLine(o, echo, sb, cursor);
            return cursor;
        }
        String match = cands.get(0);
        sb.replace(start, cursor, match);
        cursor = start + match.length();
        // 唯一候选：目录保留光标在 / 后，其余补空格方便继续输入
        if (!match.endsWith("/") && (cursor == sb.length() || sb.charAt(cursor) != ' ')) {
            sb.insert(cursor, ' ');
            cursor++;
        }
        redrawLine(o, echo, sb, cursor);
        return cursor;
    }

    private List<String> commandCandidates(String prefix, boolean sandbox) {
        List<String> out = new ArrayList<>();
        for (String cmd : BUILTIN_COMMANDS) {
            if (cmd.startsWith(prefix)) {
                addCandidate(out, cmd);
            }
        }
        if (sandbox) {
            File root = state.sandbox.rootfsDir();
            for (File dir : sandboxExecDirs(root)) {
                addExecutables(dir, prefix, out);
            }
        } else {
            String prefixDir = state.env.get("PREFIX");
            if (prefixDir != null) {
                addExecutables(new File(prefixDir, "bin"), prefix, out);
            }
            // 应用内用户自己放置的脚本目录
            addExecutables(new File(state.userHome, ".local/bin"), prefix, out);
            addExecutables(new File(state.userHome, "bin"), prefix, out);
        }
        Collections.sort(out);
        return out;
    }

    /**
     * 沙箱内可联想命令/脚本目录：系统 PATH 目录 + 登录 profile 中 PATH 项
     * + $HOME/.local/bin、$HOME/bin、~/.hermes/bin 等脚本目录。
     */
    private List<File> sandboxExecDirsScan(File root) {
        List<File> dirs = new ArrayList<>();
        String[] defaults = {
                "bin", "sbin", "usr/bin", "usr/sbin", "usr/local/bin", "usr/local/sbin",
                "root/.local/bin", "root/bin", "root/.hermes/bin"
        };
        for (String d : defaults) {
            addDir(dirs, new File(root, d));
        }
        String[] profiles = {
                "etc/profile", "root/.profile", "root/.bashrc", "root/.ashrc", "root/.zshrc"
        };
        for (String rel : profiles) {
            File p = new File(root, rel);
            if (!p.isFile()) {
                continue;
            }
            try {
                String text = new String(java.nio.file.Files.readAllBytes(p.toPath()),
                        StandardCharsets.UTF_8);
                for (String raw : text.split("\\r?\\n")) {
                    String s = raw.trim();
                    if (s.startsWith("#")) {
                        continue;
                    }
                    if (s.startsWith("export ")) {
                        s = s.substring(7).trim();
                    }
                    if (!s.startsWith("PATH=")) {
                        continue;
                    }
                    String val = s.substring(5).trim();
                    // 去掉行尾注释与成对引号
                    int hash = val.indexOf(" #");
                    if (hash >= 0) {
                        val = val.substring(0, hash).trim();
                    }
                    if (val.length() >= 2
                            && ((val.startsWith("\"") && val.endsWith("\""))
                            || (val.startsWith("'") && val.endsWith("'")))) {
                        val = val.substring(1, val.length() - 1);
                    }
                    for (String e : val.split(":")) {
                        String dir = e.trim()
                                .replace("${HOME}", "/root")
                                .replace("$HOME", "/root");
                        if (dir.startsWith("~/")) {
                            dir = "/root/" + dir.substring(2);
                        } else if (dir.equals("~")) {
                            dir = "/root";
                        }
                        if (!dir.startsWith("/") || dir.contains("$")) {
                            continue;
                        }
                        addDir(dirs, new File(root, dir.substring(1)));
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return dirs;
    }

    private static void addDir(List<File> dirs, File dir) {
        if (dir == null || !dir.isDirectory()) {
            return;
        }
        String path = dir.getAbsolutePath();
        for (File d : dirs) {
            if (d.getAbsolutePath().equals(path)) {
                return;
            }
        }
        dirs.add(dir);
    }

    /** 可执行文件候选：走目录快照缓存，避免每键列盘 */
    private void addExecutables(File dir, String prefix, List<String> out) {
        DirSnapshot snap = dirSnapshot(dir);
        if (snap == null) {
            return;
        }
        for (int i = 0; i < snap.names.size(); i++) {
            String name = snap.names.get(i);
            if (name.startsWith(prefix) && !snap.dirs.get(i)) {
                addCandidate(out, name);
            }
        }
    }

    /** 目录列表快照：行内联想每键都要列目录，缓存 1.5s 避免每键磁盘 I/O */
    private static final class DirSnapshot {
        final long time;
        final List<String> names = new ArrayList<>();
        final List<Boolean> dirs = new ArrayList<>();

        DirSnapshot(long time) {
            this.time = time;
        }
    }

    private static final long DIR_CACHE_TTL_MS = 1500L;
    private final Map<String, DirSnapshot> dirCache = new HashMap<>();

    /** 取目录快照，缓存不命中才列目录 */
    private DirSnapshot dirSnapshot(File dir) {
        if (dir == null) {
            return null;
        }
        String key = dir.getAbsolutePath();
        long now = SystemClock.uptimeMillis();
        DirSnapshot snap = dirCache.get(key);
        if (snap != null && now - snap.time < DIR_CACHE_TTL_MS) {
            return snap;
        }
        snap = new DirSnapshot(now);
        File[] files = dir.listFiles();
        if (files != null) {
            Arrays.sort(files, new Comparator<File>() {
                @Override
                public int compare(File a, File b) {
                    return a.getName().compareTo(b.getName());
                }
            });
            for (File f : files) {
                snap.names.add(f.getName());
                snap.dirs.add(f.isDirectory());
            }
        }
        if (dirCache.size() > 64) {
            dirCache.clear();
        }
        dirCache.put(key, snap);
        return snap;
    }

    /** 沙箱可执行目录列表同样缓存，避免每键读 profile 文件 */
    private List<File> sandboxExecDirsCache;
    private long sandboxExecDirsTime;

    private List<File> sandboxExecDirs(File root) {
        long now = SystemClock.uptimeMillis();
        if (sandboxExecDirsCache != null && now - sandboxExecDirsTime < DIR_CACHE_TTL_MS) {
            return sandboxExecDirsCache;
        }
        List<File> dirs = sandboxExecDirsScan(root);
        sandboxExecDirsCache = dirs;
        sandboxExecDirsTime = now;
        return dirs;
    }

    private static void addCandidate(List<String> out, String name) {
        if (!out.contains(name)) {
            out.add(name);
        }
    }

    private List<String> pathCandidates(String prefix, boolean sandbox) {
        List<String> out = new ArrayList<>();
        int slash = prefix.lastIndexOf('/');
        String dirPart = slash >= 0 ? prefix.substring(0, slash + 1) : "";
        String namePrefix = slash >= 0 ? prefix.substring(slash + 1) : prefix;
        if (prefix.startsWith("~") && slash < 0) {
            dirPart = "~/";
            namePrefix = prefix.substring(1);
        }
        File baseDir;
        if (sandbox) {
            File root = state.sandbox.rootfsDir();
            File home = new File(root, "root");
            String cwdGuest = state.sandboxCwd == null || state.sandboxCwd.isEmpty()
                    ? "/root" : state.sandboxCwd;
            File cwd = new File(root, cwdGuest.startsWith("/")
                    ? cwdGuest.substring(1) : cwdGuest);
            if (dirPart.startsWith("/")) {
                baseDir = new File(root, dirPart.substring(1));
            } else if (dirPart.startsWith("~/")) {
                baseDir = new File(home, dirPart.substring(2));
            } else if (dirPart.isEmpty()) {
                baseDir = cwd; // 使用 cd 后的真实沙箱当前目录
            } else {
                baseDir = new File(cwd, dirPart);
            }
        } else {
            File home = state.userHome;
            if (dirPart.startsWith("/")) {
                baseDir = new File(dirPart);
            } else if (dirPart.startsWith("~/")) {
                baseDir = new File(home, dirPart.substring(2));
            } else if (dirPart.isEmpty()) {
                baseDir = state.cwd;
            } else {
                baseDir = new File(state.cwd, dirPart);
            }
        }
        DirSnapshot snap = dirSnapshot(baseDir);
        if (snap == null) {
            return out;
        }
        for (int i = 0; i < snap.names.size(); i++) {
            String name = snap.names.get(i);
            if (!name.startsWith(namePrefix)) {
                continue;
            }
            if (!namePrefix.startsWith(".") && name.startsWith(".")) {
                continue; // 隐藏文件需显式输入 . 才补全
            }
            out.add(dirPart + name + (snap.dirs.get(i) ? "/" : ""));
        }
        return out;
    }

    private static String longestCommonPrefix(List<String> items) {
        if (items.isEmpty()) {
            return "";
        }
        String first = items.get(0);
        int len = first.length();
        for (int i = 1; i < items.size(); i++) {
            String s = items.get(i);
            int j = 0;
            int max = Math.min(len, s.length());
            while (j < max && first.charAt(j) == s.charAt(j)) {
                j++;
            }
            len = j;
        }
        return first.substring(0, len);
    }

    /**
     * 沙箱 PTY 活跃时把原始按键字节直接写入 master：
     * ESC 序列、Tab 补全、方向键历史、Ctrl-D 等由子进程（Python readline / vim / sh）处理；
     * Ctrl-C 仍走队列交给 runInSandbox 中断命令。返回 false 表示输入流断开。
     */
    private boolean forwardRawKey(BufferedReader reader, BlockingQueue<String> queue)
            throws IOException, InterruptedException {
        int c = reader.read();
        if (c < 0) {
            return false;
        }
        if (c == 0x03) {
            queue.put(CMD_CANCEL);
            return true;
        }
        String s;
        char ch = (char) c;
        if (Character.isHighSurrogate(ch)) {
            reader.mark(1);
            int lo = reader.read();
            if (lo >= 0 && Character.isLowSurrogate((char) lo)) {
                s = new String(new char[]{ch, (char) lo});
            } else {
                if (lo >= 0) {
                    try {
                        reader.reset();
                    } catch (IOException ignored) {
                    }
                }
                s = String.valueOf(ch);
            }
        } else {
            s = String.valueOf(ch);
        }
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        synchronized (rawLock) {
            if (rawInputFd >= 0) {
                PtyWrapper.writePty(rawInputFd, bytes, 0, bytes.length);
            }
        }
        return true;
    }

    /** 执行一整行（可含 ; 串联），返回最后一条的退出码 */
    private int execute(String line, PrintStream o, PrintStream e) {
        if (line == null) {
            return 0;
        }
        // 沙箱内：整行交给 Alpine 的 /bin/sh -c，原生支持管道/重定向/通配符。
        // 仅保留 sandbox exit 作为回到宿主 shell 的内建出口。
        if (state.inSandbox) {
            String trimmed = line.trim();
            if (trimmed.equals("exit") || trimmed.equals("logout")
                    || trimmed.equals("sandbox exit")) {
                state.inSandbox = false;
                state.sandboxCwd = "/root";
                o.println("[left sandbox]");
                return 0;
            }
            if (trimmed.equals("sandbox status")) {
                o.println("sandbox: Alpine Linux (proot) · " + state.sandbox.rootfsDir());
                return 0;
            }
            return runInSandbox(line, o, e);
        }
        List<String> tokens = tokenize(line);
        if (tokens.isEmpty()) {
            return 0;
        }
        // 按 ; 拆成独立语句，互不阻断
        List<List<String>> statements = new ArrayList<>();
        List<String> cur = new ArrayList<>();
        for (String t : tokens) {
            if (t.equals(";")) {
                if (!cur.isEmpty()) {
                    statements.add(cur);
                    cur = new ArrayList<>();
                }
            } else {
                cur.add(t);
            }
        }
        if (!cur.isEmpty()) {
            statements.add(cur);
        }
        int last = 0;
        for (List<String> stmt : statements) {
            last = runStatement(stmt, o, e);
        }
        return last;
    }

    /** 执行一条语句，支持 && / || 短路 */
    private int runStatement(List<String> stmtTokens, PrintStream o, PrintStream e) {
        List<List<String>> segments = new ArrayList<>();
        List<String> ops = new ArrayList<>();
        List<String> cur = new ArrayList<>();
        for (String t : stmtTokens) {
            if (t.equals("&&") || t.equals("||")) {
                if (!cur.isEmpty()) {
                    segments.add(cur);
                    cur = new ArrayList<>();
                }
                ops.add(t);
            } else {
                cur.add(t);
            }
        }
        if (!cur.isEmpty()) {
            segments.add(cur);
        }
        int code = 0;
        for (int i = 0; i < segments.size(); i++) {
            if (i > 0) {
                String op = ops.get(i - 1);
                if (op.equals("&&") && code != 0) {
                    break;
                }
                if (op.equals("||") && code == 0) {
                    break;
                }
            }
            code = runCommand(segments.get(i), o, e);
        }
        return code;
    }

    /** 执行单条命令：处理 > >> < 重定向与通配后分发 */
    private int runCommand(List<String> segTokens, PrintStream o, PrintStream e) {
        List<String> args = new ArrayList<>();
        String redirOut = null;
        boolean append = false;
        String redirIn = null;
        for (int i = 0; i < segTokens.size(); i++) {
            String t = segTokens.get(i);
            if (t.equals(">")) {
                if (i + 1 < segTokens.size()) {
                    redirOut = segTokens.get(++i);
                }
                append = false;
            } else if (t.equals(">>")) {
                if (i + 1 < segTokens.size()) {
                    redirOut = segTokens.get(++i);
                }
                append = true;
            } else if (t.equals("<")) {
                if (i + 1 < segTokens.size()) {
                    redirIn = segTokens.get(++i);
                }
            } else {
                // 先展开 $VAR，再对文件参数做通配
                String expanded = expand(t);
                args.addAll(glob(expanded));
            }
        }
        if (args.isEmpty()) {
            return 0;
        }
        String name = args.get(0);

        // 非内置命令整段交给 /system/bin/sh -c（自带重定向/通配/管道）
        if (!isBuiltin(name)) {
            String raw = joinRaw(segTokens);
            return external(raw, o, e);
        }

        // 内置命令：应用重定向
        InputStream effectiveIn = in;
        OutputStream effectiveOut = o;
        boolean closeIn = false;
        boolean closeOut = false;
        try {
            if (redirIn != null) {
                File f = resolve(redirIn);
                if (f == null || !f.isFile()) {
                    o.println("redirect: 无法打开输入文件: " + redirIn);
                    return 1;
                }
                effectiveIn = new FileInputStream(f);
                closeIn = true;
            }
            if (redirOut != null) {
                File f = resolve(redirOut);
                if (f == null) {
                    o.println("redirect: 路径越出家目录: " + redirOut);
                    return 1;
                }
                File parent = f.getParentFile();
                if (parent != null && !parent.exists() && !parent.mkdirs()) {
                    o.println("redirect: 无法创建父目录: " + redirOut);
                    return 1;
                }
                effectiveOut = new FileOutputStream(f, append);
                closeOut = true;
            }
            PrintStream so = (effectiveOut == o) ? o
                    : new PrintStream(new BufferedOutputStream(effectiveOut, 4096), false, "UTF-8");
            PrintStream se = e;
            int code = dispatch(args.toArray(new String[0]), effectiveIn, so, se);
            so.flush();
            return code;
        } catch (IOException ex) {
            o.println("redirect: " + ex.getMessage());
            return 1;
        } finally {
            if (closeIn) {
                try {
                    effectiveIn.close();
                } catch (IOException ignored) {
                }
            }
            if (closeOut) {
                try {
                    effectiveOut.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private int dispatch(String[] args, InputStream in, PrintStream o, PrintStream e) {
        String cmd = args[0];
        switch (cmd) {
            case "exit":
            case "logout":
                return EXIT_SHELL;
            case "help":
                help(o);
                return 0;
            case "pwd":
                o.println(state.cwd.getAbsolutePath());
                return 0;
            case "ls":
                return ls(args, o);
            case "cd":
                return cd(args, o);
            case "cat":
                return cat(args, o);
            case "echo":
                return echoBuiltin(args, o);
            case "env":
                return envCmd(o);
            case "export":
                return exportCmd(args, o);
            case "whoami":
                o.println(state.userName);
                return 0;
            case "id":
                o.println("uid=" + Process.myUid() + " pid=" + Process.myPid()
                        + " user=" + state.userName
                        + " context=u:r:untrusted_app:s0 (Android 应用沙箱)");
                return 0;
            case "uname":
                o.println("Android " + Build.VERSION.RELEASE + " api=" + Build.VERSION.SDK_INT
                        + " " + Build.DEVICE + " " + Build.SUPPORTED_ABIS[0]);
                return 0;
            case "date":
                o.println(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
                        .format(new Date()));
                return 0;
            case "df":
                return df(o);
            case "ip":
                o.println(Utils.getLocalWifiIp(appContext));
                return 0;
            case "hostname":
                o.println(HOST);
                return 0;
            case "mkdir":
                return mkdir(args, o);
            case "rm":
                return rm(args, o);
            case "touch":
                return touch(args, o);
            case "cp":
                return cp(args, o);
            case "mv":
                return mv(args, o);
            case "head":
                return headTail(args, o, true);
            case "tail":
                return headTail(args, o, false);
            case "wc":
                return wc(args, o);
            case "grep":
                return grep(args, o);
            case "sort":
                return sortCmd(args, in, o);
            case "uniq":
                return uniqCmd(args, in, o);
            case "find":
                return findCmd(args, o);
            case "du":
                return duCmd(args, o);
            case "stat":
                return statCmd(args, o);
            case "prefix":
                o.println(state.env.get("PREFIX"));
                return 0;
            case "pkg":
                return prefixPkg(args, o);
            case "which":
                return whichCmd(args, o);
            case "termux":
                return termuxBridge(args, o);
            case "sandbox":
                return sandboxCmd(args, o);
            case "clear":
                for (int i = 0; i < 40; i++) {
                    o.println();
                }
                return 0;
            default:
                return external(joinRaw(Arrays.asList(args)), o, e);
        }
    }

    /** echo [-n] [-e] [-E]：支持 \033/\e/\x1b 等 ANSI 颜色转义与常用控制转义 */
    private int echoBuiltin(String[] args, PrintStream o) {
        boolean newline = true;
        boolean interpret = false;
        int i = 1;
        while (i < args.length && args[i].length() > 1 && args[i].startsWith("-")) {
            String opt = args[i];
            boolean valid = true;
            for (int k = 1; k < opt.length(); k++) {
                char ch = opt.charAt(k);
                if (ch != 'n' && ch != 'e' && ch != 'E') {
                    valid = false;
                    break;
                }
            }
            if (!valid) {
                break;
            }
            for (int k = 1; k < opt.length(); k++) {
                char ch = opt.charAt(k);
                if (ch == 'n') {
                    newline = false;
                } else if (ch == 'e') {
                    interpret = true;
                } else {
                    interpret = false;
                }
            }
            i++;
        }
        String text = expand(joinArgs(args, i));
        if (interpret) {
            text = decodeShellEscapes(text);
        }
        if (newline) {
            o.println(text);
        } else {
            o.print(text);
            o.flush();
        }
        return 0;
    }

    /** 解码 echo -e 文本中的反斜杠转义（含终端颜色 033、e、x1b、Unicode 等） */
    private static String decodeShellEscapes(String s) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\' || i + 1 >= s.length()) {
                out.append(c);
                continue;
            }
            char n = s.charAt(++i);
            switch (n) {
                case 'a': out.append('\u0007'); break;
                case 'b': out.append('\b'); break;
                case 'e':
                case 'E': out.append('\u001b'); break;
                case 'f': out.append('\f'); break;
                case 'n': out.append('\n'); break;
                case 'r': out.append('\r'); break;
                case 't': out.append('\t'); break;
                case 'v': out.append('\u000b'); break;
                case '\\': out.append('\\'); break;
                case 'x': {
                    int v = 0, cnt = 0;
                    while (i + 1 < s.length() && cnt < 2) {
                        int d = Character.digit(s.charAt(i + 1), 16);
                        if (d < 0) break;
                        v = (v << 4) | d;
                        i++;
                        cnt++;
                    }
                    if (cnt > 0) out.append((char) v); else out.append("\\x");
                    break;
                }
                case 'u': {
                    int v = 0, cnt = 0;
                    while (i + 1 < s.length() && cnt < 4) {
                        int d = Character.digit(s.charAt(i + 1), 16);
                        if (d < 0) break;
                        v = (v << 4) | d;
                        i++;
                        cnt++;
                    }
                    if (cnt > 0) out.append((char) v); else out.append("\\u");
                    break;
                }
                case '0': {
                    int v = 0, cnt = 0;
                    while (i + 1 < s.length() && cnt < 3) {
                        char oc = s.charAt(i + 1);
                        if (oc < '0' || oc > '7') break;
                        v = (v << 3) | (oc - '0');
                        i++;
                        cnt++;
                    }
                    out.append((char) v);
                    break;
                }
                default:
                    if (n >= '0' && n <= '7') {
                        int v = n - '0', cnt = 1;
                        while (i + 1 < s.length() && cnt < 3) {
                            char oc = s.charAt(i + 1);
                            if (oc < '0' || oc > '7') break;
                            v = (v << 3) | (oc - '0');
                            i++;
                            cnt++;
                        }
                        out.append((char) v);
                    } else {
                        out.append('\\').append(n);
                    }
                    break;
            }
        }
        return out.toString();
    }

    /** 列出应用内 $PREFIX/bin 里可用的程序（Termux 的 pkg list-installed 的轻量版） */
    private int prefixPkg(String[] args, PrintStream o) {
        File bin = new File(state.env.get("PREFIX"), "bin");
        File[] files = bin.listFiles();
        if (files == null || files.length == 0) {
            o.println("$PREFIX/bin 为空。可以把可执行文件放进去：");
            o.println("  " + bin.getAbsolutePath());
            o.println("例如：cp /sdcard/Download/busybox $PREFIX/bin/ && chmod 755 $PREFIX/bin/busybox");
            return 0;
        }
        Arrays.sort(files, Comparator.comparing(File::getName));
        o.println("应用内 $PREFIX/bin (" + files.length + ") :");
        for (File f : files) {
            o.println("  " + f.getName() + (f.canExecute() ? "" : "  (不可执行)"));
        }
        return 0;
    }

    /** 在 PATH 中查找可执行文件，行为对齐 which */
    private int whichCmd(String[] args, PrintStream o) {
        if (args.length < 2) {
            o.println("用法: which <命令> [命令...]");
            return 2;
        }
        int missing = 0;
        String[] dirs = state.env.get("PATH").split(File.pathSeparator);
        for (int i = 1; i < args.length; i++) {
            String name = args[i];
            File found = null;
            if (name.contains("/")) {
                File f = new File(name);
                if (f.isFile() && f.canExecute()) found = f;
            } else {
                for (String dir : dirs) {
                    File f = new File(dir, name);
                    if (f.isFile() && f.canExecute()) {
                        found = f;
                        break;
                    }
                }
            }
            if (found == null) {
                missing++;
            } else {
                o.println(found.getAbsolutePath());
            }
        }
        return missing == 0 ? 0 : 1;
    }

    /**
     * Termux 桥接：
     * - termux          说明应用内环境
     * - termux open     若设备装了 Termux，则拉起它（只是打开 App，不接管 SSH 会话）
     */
    private int termuxBridge(String[] args, PrintStream o) {
        if (args.length > 1 && "open".equalsIgnoreCase(args[1])) {
            try {
                Intent intent = appContext.getPackageManager()
                        .getLaunchIntentForPackage("com.termux");
                if (intent == null) {
                    o.println("未安装 Termux。本 SSH 服务已内置应用内 $PREFIX 环境，无需 Termux。");
                    return 1;
                }
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                appContext.startActivity(intent);
                o.println("已请求启动 Termux（会话仍在 SSH 内）。");
                return 0;
            } catch (ActivityNotFoundException ex) {
                o.println("Termux 启动失败: " + ex.getMessage());
                return 1;
            }
        }
        o.println("应用内模拟环境：$PREFIX=" + state.env.get("PREFIX"));
        o.println("  PATH = " + state.env.get("PATH"));
        o.println("  把可执行文件放到 $PREFIX/bin 后即可直接按名字运行；pkg 可列出已放入的程序。");
        o.println("  termux open 可在设备装有 Termux 时拉起它（不接管当前 SSH 会话）。");
        return 0;
    }

    private void help(PrintStream o) {
        o.println("内置命令（支持 ; && || 串联，> >> < 重定向，* ? 通配）：");
        o.println("  help                 显示本帮助");
        o.println("  pwd                  当前目录绝对路径");
        o.println("  ls [-l] [path]       列出目录");
        o.println("  cd [path]            切换目录，越出家目录会被拒绝");
        o.println("  cat <file>           输出文本文件内容（最多 256KB）");
        o.println("  echo <text>          回显，$VAR / ${VAR} 会展开");
        o.println("  env                  列出当前环境变量");
        o.println("  export NAME=VALUE    设置环境变量");
        o.println("  whoami / id          当前登录账户与进程身份");
        o.println("  uname / date         设备系统信息 / 当前时间");
        o.println("  hostname             设备名");
        o.println("  df / du              存储剩余 / 目录占用");
        o.println("  ip                   当前 Wi-Fi 局域网 IP");
        o.println("  prefix / pkg         应用内 $PREFIX 路径 / 列出 $PREFIX/bin 中的程序");
        o.println("  which <cmd>          在 PATH（含 $PREFIX/bin）中查找可执行文件");
        o.println("  termux [open]        应用内环境说明 / 拉起设备上的 Termux App");
        o.println("  sandbox <cmd>        Alpine Linux 沙箱：install / status / enter / help");
        o.println("  mkdir [-p] / rm [-r] / touch / cp [-r] / mv   文件操作");
        o.println("  head [-n N] / tail [-n N] / wc / grep / sort / uniq   文本处理");
        o.println("  find [dir] -name PAT 按名查找");
        o.println("  stat <file>          文件大小 / 时间");
        o.println("  clear                清屏");
        o.println("  exit | logout        断开连接");
        o.println("其它命令（含管道 | ）转交 /system/bin/sh -c，Android 沙箱常常直接拒绝执行。");
    }

    private int ls(String[] args, PrintStream o) {
        boolean longFmt = false;
        String target = null;
        for (int i = 1; i < args.length; i++) {
            if (args[i].equals("-l")) {
                longFmt = true;
            } else {
                target = args[i];
            }
        }
        File f = target != null ? resolve(target) : state.cwd;
        if (f == null) {
            o.println("ls: 路径越出家目录");
            return 1;
        }
        if (!f.exists()) {
            o.println("ls: " + (target != null ? target : f.getName()) + ": 不存在");
            return 1;
        }
        File[] files = f.isDirectory() ? f.listFiles() : new File[]{f};
        if (files == null) {
            o.println("ls: 无法读取目录");
            return 1;
        }
        Arrays.sort(files, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                return a.getName().compareToIgnoreCase(b.getName());
            }
        });
        SimpleDateFormat fmt = new SimpleDateFormat("MM-dd HH:mm", Locale.getDefault());
        for (File file : files) {
            String shownName = colorFileName(file);
            if (longFmt) {
                String type = file.isDirectory() ? "d" : "-";
                String size = file.isDirectory() ? "<dir>" : String.valueOf(file.length());
                o.println(type + " " + pad(size, 10) + " "
                        + fmt.format(new Date(file.lastModified())) + " " + shownName);
            } else {
                o.print(shownName + "  ");
            }
        }
        if (!longFmt) {
            o.println();
        }
        return 0;
    }

    /** 终端 ls 着色：目录蓝色、可执行脚本绿色、普通文件默认色 */
    private String colorFileName(File f) {
        String name = f.getName();
        if (!colorEnabled()) {
            return name;
        }
        String code = null;
        if (f.isDirectory()) {
            code = "1;34";
        } else if (f.canExecute() || name.endsWith(".sh")) {
            code = "1;32";
        }
        return code == null ? name : "\033[" + code + "m" + name + "\033[0m";
    }

    private int cd(String[] args, PrintStream o) {
        File target = args.length > 1 ? resolve(args[1]) : state.userHome;
        if (target == null) {
            o.println("cd: 路径越出家目录");
            return 1;
        }
        if (!target.exists() || !target.isDirectory()) {
            o.println("cd: 目录不存在: " + args[1]);
            return 1;
        }
        state.cwd = target;
        state.env.put("PWD", state.cwd.getAbsolutePath());
        return 0;
    }

    private int cat(String[] args, PrintStream o) {
        if (args.length < 2) {
            o.println("cat: 需要指定文件");
            return 1;
        }
        File target = resolve(args[1]);
        if (target == null) {
            o.println("cat: 路径越出家目录");
            return 1;
        }
        if (!target.isFile()) {
            o.println("cat: 不是文件: " + args[1]);
            return 1;
        }
        try {
            FileInputStream fis = new FileInputStream(target);
            try {
                byte[] buf = new byte[8192];
                int total = 0;
                int n;
                while ((n = fis.read(buf)) > 0) {
                    o.write(buf, 0, n);
                    total += n;
                    if (total >= MAX_CAT_BYTES) {
                        o.println("\n(cat: 超过 256KB，已截断)");
                        break;
                    }
                }
                o.flush();
            } finally {
                fis.close();
            }
        } catch (IOException ex) {
            o.println("cat: 读取失败: " + ex.getMessage());
            return 1;
        }
        return 0;
    }

    private int envCmd(PrintStream o) {
        Map<String, String> sorted = new TreeMap<>(state.env);
        for (Map.Entry<String, String> en : sorted.entrySet()) {
            o.println(en.getKey() + "=" + en.getValue());
        }
        return 0;
    }

    private int exportCmd(String[] args, PrintStream o) {
        if (args.length < 2) {
            o.println("export: 用法 export NAME=VALUE");
            return 1;
        }
        String kv = args[1];
        int idx = kv.indexOf('=');
        if (idx <= 0) {
            o.println("export: 用法 export NAME=VALUE");
            return 1;
        }
        state.env.put(kv.substring(0, idx), kv.substring(idx + 1));
        return 0;
    }

    private int mkdir(String[] args, PrintStream o) {
        boolean parents = false;
        String target = null;
        for (int i = 1; i < args.length; i++) {
            if (args[i].equals("-p")) {
                parents = true;
            } else {
                target = args[i];
            }
        }
        if (target == null) {
            o.println("mkdir: 需要目录名");
            return 1;
        }
        File dir = resolve(target);
        if (dir == null) {
            o.println("mkdir: 路径越出家目录");
            return 1;
        }
        if (dir.exists()) {
            o.println("mkdir: " + target + ": 已存在");
            return 1;
        }
        boolean ok = parents ? dir.mkdirs() : dir.mkdir();
        if (!ok) {
            o.println("mkdir: 创建失败: " + target);
            return 1;
        }
        return 0;
    }

    private int rm(String[] args, PrintStream o) {
        boolean recursive = false;
        String target = null;
        for (int i = 1; i < args.length; i++) {
            if (args[i].equals("-r") || args[i].equals("-rf") || args[i].equals("-fr")) {
                recursive = true;
            } else {
                target = args[i];
            }
        }
        if (target == null) {
            o.println("rm: 需要路径");
            return 1;
        }
        File f = resolve(target);
        if (f == null) {
            o.println("rm: 路径越出家目录");
            return 1;
        }
        if (!f.exists()) {
            o.println("rm: " + target + ": 不存在");
            return 1;
        }
        if (f.isDirectory() && !recursive) {
            o.println("rm: " + target + ": 是目录（用 -r 递归删除）");
            return 1;
        }
        if (!deleteRecursive(f)) {
            o.println("rm: 删除失败: " + target);
            return 1;
        }
        return 0;
    }

    private int touch(String[] args, PrintStream o) {
        if (args.length < 2) {
            o.println("touch: 需要文件名");
            return 1;
        }
        File f = resolve(args[1]);
        if (f == null) {
            o.println("touch: 路径越出家目录");
            return 1;
        }
        try {
            if (f.exists()) {
                f.setLastModified(System.currentTimeMillis());
            } else {
                File parent = f.getParentFile();
                if (parent != null && !parent.exists() && !parent.mkdirs()) {
                    o.println("touch: 无法创建父目录: " + args[1]);
                    return 1;
                }
                new FileOutputStream(f).close();
            }
            return 0;
        } catch (IOException ex) {
            o.println("touch: 创建失败: " + ex.getMessage());
            return 1;
        }
    }

    private int cp(String[] args, PrintStream o) {
        boolean recursive = false;
        String src = null;
        String dst = null;
        for (int i = 1; i < args.length; i++) {
            if (args[i].equals("-r") || args[i].equals("-rf") || args[i].equals("-fr")) {
                recursive = true;
            } else if (src == null) {
                src = args[i];
            } else {
                dst = args[i];
            }
        }
        if (src == null || dst == null) {
            o.println("cp: 用法 cp [-r] <src> <dst>");
            return 1;
        }
        File s = resolve(src);
        File d = resolve(dst);
        if (s == null || d == null) {
            o.println("cp: 路径越出家目录");
            return 1;
        }
        if (!s.exists()) {
            o.println("cp: " + src + ": 不存在");
            return 1;
        }
        if (s.isDirectory() && !recursive) {
            o.println("cp: " + src + ": 是目录（用 -r 递归复制）");
            return 1;
        }
        if (!copyRecursive(s, d)) {
            o.println("cp: 复制失败: " + src);
            return 1;
        }
        return 0;
    }

    private int mv(String[] args, PrintStream o) {
        if (args.length < 3) {
            o.println("mv: 用法 mv <src> <dst>");
            return 1;
        }
        File s = resolve(args[1]);
        File d = resolve(args[2]);
        if (s == null || d == null) {
            o.println("mv: 路径越出家目录");
            return 1;
        }
        if (!s.exists()) {
            o.println("mv: " + args[1] + ": 不存在");
            return 1;
        }
        if (s.renameTo(d)) {
            return 0;
        }
        if (copyRecursive(s, d) && deleteRecursive(s)) {
            return 0;
        }
        o.println("mv: 移动失败: " + args[1]);
        return 1;
    }

    private int headTail(String[] args, PrintStream o, boolean head) {
        int n = 10;
        String file = null;
        for (int i = 1; i < args.length; i++) {
            if (args[i].startsWith("-n")) {
                String num = args[i].length() > 2 ? args[i].substring(2)
                        : (i + 1 < args.length ? args[++i] : "");
                try {
                    n = Integer.parseInt(num.trim());
                } catch (NumberFormatException ignored) {
                    n = 10;
                }
            } else {
                file = args[i];
            }
        }
        if (file == null) {
            o.println((head ? "head" : "tail") + ": 需要文件名");
            return 1;
        }
        File f = resolve(file);
        if (f == null) {
            o.println((head ? "head" : "tail") + ": 路径越出家目录");
            return 1;
        }
        if (!f.isFile()) {
            o.println((head ? "head" : "tail") + ": 不是文件: " + file);
            return 1;
        }
        try {
            List<String> lines = readLines(f);
            int size = lines.size();
            int from = head ? 0 : Math.max(0, size - n);
            int to = head ? Math.min(size, n) : size;
            for (int i = from; i < to; i++) {
                o.println(lines.get(i));
            }
            return 0;
        } catch (IOException ex) {
            o.println((head ? "head" : "tail") + ": 读取失败: " + ex.getMessage());
            return 1;
        }
    }

    private int wc(String[] args, PrintStream o) {
        if (args.length < 2) {
            o.println("wc: 需要文件名");
            return 1;
        }
        File f = resolve(args[1]);
        if (f == null) {
            o.println("wc: 路径越出家目录");
            return 1;
        }
        if (!f.isFile()) {
            o.println("wc: 不是文件: " + args[1]);
            return 1;
        }
        try {
            List<String> lines = readLines(f);
            int words = 0;
            long bytes = f.length();
            for (String l : lines) {
                for (String w : l.split("\\s+")) {
                    if (!w.isEmpty()) {
                        words++;
                    }
                }
            }
            o.println(pad(String.valueOf(lines.size()), 6)
                    + " " + pad(String.valueOf(words), 6)
                    + " " + pad(String.valueOf(bytes), 8) + " " + args[1]);
            return 0;
        } catch (IOException ex) {
            o.println("wc: 读取失败: " + ex.getMessage());
            return 1;
        }
    }

    private int grep(String[] args, PrintStream o) {
        if (args.length < 3) {
            o.println("grep: 用法 grep <pattern> <file>");
            return 1;
        }
        String pattern = args[1];
        File f = resolve(args[2]);
        if (f == null) {
            o.println("grep: 路径越出家目录");
            return 1;
        }
        if (!f.isFile()) {
            o.println("grep: 不是文件: " + args[2]);
            return 1;
        }
        try {
            for (String l : readLines(f)) {
                if (l.contains(pattern)) {
                    o.println(l);
                }
            }
            return 0;
        } catch (IOException ex) {
            o.println("grep: 读取失败: " + ex.getMessage());
            return 1;
        }
    }

    private int sortCmd(String[] args, InputStream in, PrintStream o) {
        List<String> lines = readInputOrFile(args, 1, in);
        if (lines == null) {
            o.println("sort: 需要文件名");
            return 1;
        }
        Collections.sort(lines);
        for (String l : lines) {
            o.println(l);
        }
        return 0;
    }

    private int uniqCmd(String[] args, InputStream in, PrintStream o) {
        List<String> lines = readInputOrFile(args, 1, in);
        if (lines == null) {
            o.println("uniq: 需要文件名");
            return 1;
        }
        String prev = null;
        for (String l : lines) {
            if (prev == null || !prev.equals(l)) {
                o.println(l);
                prev = l;
            }
        }
        return 0;
    }

    private int findCmd(String[] args, PrintStream o) {
        String dir = ".";
        String pattern = null;
        for (int i = 1; i < args.length; i++) {
            if (args[i].equals("-name") && i + 1 < args.length) {
                pattern = args[++i];
            } else if (!args[i].startsWith("-")) {
                dir = args[i];
            }
        }
        File base = resolve(dir);
        if (base == null || !base.isDirectory()) {
            o.println("find: 目录无效: " + dir);
            return 1;
        }
        findRecursive(base, pattern, o);
        return 0;
    }

    private void findRecursive(File dir, String pattern, PrintStream o) {
        File[] children = dir.listFiles();
        if (children == null) {
            return;
        }
        for (File f : children) {
            if (pattern == null || matchGlob(f.getName(), pattern)) {
                o.println(f.getAbsolutePath());
            }
            if (f.isDirectory()) {
                findRecursive(f, pattern, o);
            }
        }
    }

    private int duCmd(String[] args, PrintStream o) {
        File base = state.cwd;
        for (int i = 1; i < args.length; i++) {
            if (!args[i].startsWith("-")) {
                File r = resolve(args[i]);
                if (r != null) {
                    base = r;
                }
            }
        }
        if (base == null || !base.exists()) {
            o.println("du: 路径无效");
            return 1;
        }
        long total = duRecursive(base);
        o.println(human(total) + "\t" + relPath(base));
        return 0;
    }

    private long duRecursive(File f) {
        if (f.isFile()) {
            return f.length();
        }
        long sum = 0;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) {
                sum += duRecursive(c);
            }
        }
        return sum;
    }

    private int statCmd(String[] args, PrintStream o) {
        if (args.length < 2) {
            o.println("stat: 需要文件名");
            return 1;
        }
        File f = resolve(args[1]);
        if (f == null) {
            o.println("stat: 路径越出家目录");
            return 1;
        }
        if (!f.exists()) {
            o.println("stat: 不存在: " + args[1]);
            return 1;
        }
        o.println("  File: " + relPath(f));
        o.println("  Size: " + f.length() + " bytes");
        o.println("  Type: " + (f.isDirectory() ? "directory" : "regular file"));
        o.println("  MTime: "
                + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
                .format(new Date(f.lastModified())));
        return 0;
    }

    /** sort/uniq：有文件读文件，否则读 stdin（sort < file） */
    private List<String> readInputOrFile(String[] args, int startIdx, InputStream in) {
        for (int i = startIdx; i < args.length; i++) {
            if (!args[i].startsWith("-")) {
                File f = resolve(args[i]);
                if (f != null && f.isFile()) {
                    try {
                        return readLines(f);
                    } catch (IOException ex) {
                        return null;
                    }
                }
            }
        }
        try {
            return readLines(in);
        } catch (IOException ex) {
            return null;
        }
    }

    /** 把 $VAR / ${VAR} 展开成环境变量值 */
    private String expand(String s) {
        if (s == null || s.isEmpty()) {
            return s;
        }
        StringBuilder sb = new StringBuilder();
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '$' && i + 1 < s.length()) {
                char n = s.charAt(i + 1);
                if (n == '{') {
                    int end = s.indexOf('}', i + 2);
                    if (end > i + 2) {
                        sb.append(state.env.getOrDefault(s.substring(i + 2, end), ""));
                        i = end + 1;
                        continue;
                    }
                } else if (Character.isLetterOrDigit(n) || n == '_') {
                    int j = i + 1;
                    while (j < s.length()
                            && (Character.isLetterOrDigit(s.charAt(j)) || s.charAt(j) == '_')) {
                        j++;
                    }
                    sb.append(state.env.getOrDefault(s.substring(i + 1, j), ""));
                    i = j;
                    continue;
                }
            }
            sb.append(c);
            i++;
        }
        return sb.toString();
    }

    private int df(PrintStream o) {
        printStat(o, "内部存储", rootDir);
        File data = new File("/data");
        if (data.exists()) {
            printStat(o, "/data", data);
        }
        return 0;
    }

    private void printStat(PrintStream o, String label, File path) {
        try {
            StatFs stat = new StatFs(path.getAbsolutePath());
            long total = stat.getBlockCountLong() * stat.getBlockSizeLong();
            long avail = stat.getAvailableBlocksLong() * stat.getBlockSizeLong();
            o.println(label + ": 可用 " + human(avail) + " / 共 " + human(total));
        } catch (Exception ex) {
            o.println(label + ": 无法读取 (" + ex.getMessage() + ")");
        }
    }

    /** 非内置命令交给 /system/bin/sh -c，被沙箱拦下则提示 */
    private int external(String raw, PrintStream o, PrintStream e) {
        try {
            // 把会话环境（PATH/PREFIX/HOME/TMPDIR...）传给子进程，
            // 这样 $PREFIX/bin 里的程序可以直接按名字调用，行为接近 Termux
            String[] envp = new String[state.env.size() + 1];
            int idx = 0;
            for (Map.Entry<String, String> kv : state.env.entrySet()) {
                envp[idx++] = kv.getKey() + "=" + kv.getValue();
            }
            envp[idx] = "ANDROID_ROOT=/system";
            final java.lang.Process process = Runtime.getRuntime().exec(
                    new String[]{"/system/bin/sh", "-c", raw}, envp, state.cwd);
            Thread pump = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        BufferedReader br = new BufferedReader(new InputStreamReader(
                                process.getInputStream(), StandardCharsets.UTF_8));
                        String l;
                        while ((l = br.readLine()) != null) {
                            o.println(l);
                        }
                    } catch (IOException ignored) {
                    }
                }
            }, "ssh-cmd-pump");
            pump.setDaemon(true);
            pump.start();
            boolean finished = process.waitFor(EXTERNAL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                process.destroy();
                o.println("(命令超过 " + EXTERNAL_TIMEOUT_SECONDS + " 秒，已终止)");
                return 124;
            }
            pump.join(2000);
            return process.exitValue();
        } catch (Exception ex) {
            o.println(ansi("1;31", raw.trim().split("\\s+")[0]
                    + ": 无法执行（Android 应用沙箱限制），输入 help 查看内置命令"));
            return 127;
        }
    }

    /** 把子进程输出按字符块实时转发（保留无换行的提示符，如 python 的 ">>> "） */
    private Thread pumpSandboxStream(final InputStream src, final PrintStream dst, String name) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    InputStreamReader r = new InputStreamReader(src, StandardCharsets.UTF_8);
                    char[] buf = new char[2048];
                    int n;
                    while ((n = r.read(buf)) > 0) {
                        dst.print(new String(buf, 0, n));
                        dst.flush();
                    }
                } catch (IOException ignored) {
                }
            }
        }, name);
        t.setDaemon(true);
        t.start();
        return t;
    }

    private static void closeQuietly(OutputStream os) {
        if (os == null) {
            return;
        }
        try {
            os.close();
        } catch (IOException ignored) {
        }
    }

    /** 在沙箱里执行整行命令：proot 的 /bin/sh -c 支持管道/重定向/通配符 */
    private int runInSandbox(String raw, PrintStream o, PrintStream e) {
        SandboxEnv env = state.sandbox;
        if (env == null || !env.isInstalled()) {
            o.println("sandbox: 未安装，先在宿主 shell 执行 sandbox install");
            return 1;
        }
        java.lang.Process proc = null;
        int ptyFd = -1;
        OutputStream childIn = null;
        Thread outPump = null;
        Thread errPump = null;
        try {
            // busybox sh 兼容：行首的 source 改写为 POSIX 的 .
            String sandboxCmd = raw;
            String trimmed = raw.trim();
            if (trimmed.startsWith("source ") || trimmed.startsWith("source\t")) {
                sandboxCmd = ". " + trimmed.substring(6).trim();
            }
            String[] argv = env.command(sandboxCmd, state.sandboxCwd, sandboxCwdProbe);
            String[] envp = env.env(toStringEnv(state.env));
            BlockingQueue<String> queue = inputQueue;
            boolean interactive = queue != null;
            if (interactive) {
                // 交互模式优先用 PTY：若 stdin 只是管道，python3 等不进入 REPL
                //（非 tty：无 ">>> " 提示、不回显表达式结果），表现为命令卡住
                int masterFd = PtyWrapper.openPty(80, 24);
                String slavePath = masterFd >= 0 ? PtyWrapper.ptySlave(masterFd) : null;
                if (masterFd >= 0 && slavePath == null) {
                    PtyWrapper.closePty(masterFd);
                    masterFd = -1;
                }
                if (masterFd >= 0) {
                    try {
                        ProcessBuilder pb = new ProcessBuilder(argv);
                        pb.directory(env.rootfsDir());
                        Map<String, String> pe = pb.environment();
                        pe.clear();
                        for (String kv : envp) {
                            int eq = kv.indexOf('=');
                            if (eq > 0) {
                                pe.put(kv.substring(0, eq), kv.substring(eq + 1));
                            }
                        }
                        File slave = new File(slavePath);
                        pb.redirectInput(slave);
                        pb.redirectOutput(slave);
                        pb.redirectError(slave);
                        ptyFd = masterFd;
                        synchronized (rawLock) {
                            rawInputFd = masterFd;
                        }
                        proc = pb.start();
                        final int fd = ptyFd;
                        InputStream ptyIn = new InputStream() {
                            @Override
                            public int read() throws IOException {
                                byte[] one = new byte[1];
                                int n = read(one, 0, 1);
                                return n <= 0 ? -1 : (one[0] & 0xff);
                            }

                            @Override
                            public int read(byte[] b, int off, int len) throws IOException {
                                if (b == null) {
                                    throw new NullPointerException();
                                }
                                if (off < 0 || len < 0 || off + len > b.length) {
                                    throw new IndexOutOfBoundsException();
                                }
                                while (true) {
                                    int n = PtyWrapper.readPty(fd, b, off, len);
                                    if (n == -2) {
                                        continue;
                                    }
                                    return n < 0 ? -1 : n;
                                }
                            }
                        };
                        outPump = pumpSandboxStream(ptyIn, o, "sandbox-pty");
                    } catch (Exception ptyEx) {
                        Log.w(TAG, "pty start failed, fallback to pipe: " + ptyEx.getMessage());
                        synchronized (rawLock) {
                            rawInputFd = -1;
                        }
                        if (proc != null) {
                            proc.destroy();
                            proc = null;
                        }
                        PtyWrapper.closePty(masterFd);
                        ptyFd = -1;
                    }
                }
            }
            if (proc == null) {
                proc = Runtime.getRuntime().exec(argv, envp, env.rootfsDir());
                childIn = proc.getOutputStream();
                outPump = pumpSandboxStream(proc.getInputStream(), o, "sandbox-out");
                errPump = pumpSandboxStream(proc.getErrorStream(), e, "sandbox-err");
            }
            if (!interactive) {
                // exec 单发模式（无交互队列）：把通道输入透传给子进程 stdin
                final OutputStream execIn = childIn;
                if (in != null && execIn != null) {
                    Thread stdinPump = new Thread(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                byte[] buf = new byte[1024];
                                int n;
                                while ((n = in.read(buf)) > 0) {
                                    execIn.write(buf, 0, n);
                                    execIn.flush();
                                }
                            } catch (Exception ignored) {
                            } finally {
                                closeQuietly(execIn);
                            }
                        }
                    }, "sandbox-in");
                    stdinPump.setDaemon(true);
                    stdinPump.start();
                }
                while (proc.isAlive()) {
                    try {
                        proc.waitFor();
                    } catch (InterruptedException ie) {
                        proc.destroy();
                        break;
                    }
                }
            } else {
                // 交互模式：从输入队列取行写入 PTY（或退路管道）stdin，支持 python3 等 REPL；
                // 不设固定超时，由子进程自行退出或 Ctrl-C 中断
                final OutputStream pipeIn = childIn;
                boolean stdinOpen = true;
                while (proc.isAlive() && !stopped) {
                    String line;
                    try {
                        line = queue.poll(50, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException ie) {
                        proc.destroy();
                        break;
                    }
                    if (line == null) {
                        continue;
                    }
                    if (line == INPUT_EOF) {
                        // 通道断开：把 EOF 还回队列让主循环收尾，并结束子进程
                        queue.offer(INPUT_EOF);
                        stdinOpen = false;
                        proc.destroy();
                        break;
                    }
                    if (CMD_CANCEL.equals(line)) {
                        // Ctrl-C：中断当前前台命令
                        stdinOpen = false;
                        proc.destroy();
                        break;
                    }
                    if (stdinOpen) {
                        byte[] bytes = (line + "\n").getBytes(StandardCharsets.UTF_8);
                        try {
                            if (ptyFd >= 0) {
                                if (PtyWrapper.writePty(ptyFd, bytes, 0, bytes.length) < 0) {
                                    stdinOpen = false;
                                }
                            } else if (pipeIn != null) {
                                pipeIn.write(bytes);
                                pipeIn.flush();
                            }
                        } catch (IOException ex) {
                            stdinOpen = false;
                        }
                    }
                }
            }
            if (proc.isAlive() && stopped) {
                proc.destroy();
            }
            int rc = 130;
            try {
                if (proc.waitFor(2, TimeUnit.SECONDS)) {
                    rc = proc.exitValue();
                } else {
                    proc.destroyForcibly();
                    if (proc.waitFor(1, TimeUnit.SECONDS)) {
                        rc = proc.exitValue();
                    }
                }
            } catch (InterruptedException ie) {
                proc.destroyForcibly();
            }
            // 子进程已退出：先恢复普通行输入，再排空输出与关闭 PTY master
            synchronized (rawLock) {
                rawInputFd = -1;
            }
            try {
                if (outPump != null) {
                    outPump.join(2000);
                }
                if (errPump != null) {
                    errPump.join(2000);
                }
            } catch (InterruptedException ignored) {
            }
            synchronized (rawLock) {
                rawInputFd = -1;
                if (ptyFd >= 0) {
                    PtyWrapper.closePty(ptyFd);
                    ptyFd = -1;
                }
            }
            closeQuietly(childIn);
            // 读取子 shell 写出的最终 pwd：cd 结果跨命令保留，并更新提示符显示
            readSandboxCwd(env);
            return rc;
        } catch (Exception ex) {
            if (proc != null) {
                proc.destroy();
            }
            synchronized (rawLock) {
                rawInputFd = -1;
                if (ptyFd >= 0) {
                    PtyWrapper.closePty(ptyFd);
                    ptyFd = -1;
                }
            }
            closeQuietly(childIn);
            o.println("sandbox: 执行失败 - " + ex.getMessage());
            return 1;
        }
    }

    /** 读取子 shell 写出的最终 pwd 并更新会话 cwd，供下一条命令的 -w 使用 */
    private void readSandboxCwd(SandboxEnv env) {
        try {
            String rel = sandboxCwdProbe.startsWith("/")
                    ? sandboxCwdProbe.substring(1) : sandboxCwdProbe;
            File probe = new File(env.rootfsDir(), rel);
            if (probe.isFile()) {
                String pwd = new String(java.nio.file.Files.readAllBytes(probe.toPath()),
                        StandardCharsets.UTF_8).trim();
                if (pwd.startsWith("/")) {
                    state.sandboxCwd = pwd;
                }
                probe.delete();
            }
        } catch (Exception ignored) {
        }
    }

    private String[] toStringEnv(Map<String, String> map) {
        String[] out = new String[map.size()];
        int i = 0;
        for (Map.Entry<String, String> kv : map.entrySet()) {
            out[i++] = kv.getKey() + "=" + kv.getValue();
        }
        return out;
    }

    /** sandbox 命令：install / status / enter / help */
    private int sandboxCmd(String[] args, PrintStream o) {
        if (state.sandbox == null) {
            state.sandbox = new SandboxEnv(appContext, userHome);
        }
        SandboxEnv env = state.sandbox;
        String sub = args.length > 1 ? args[1] : "status";
        switch (sub) {
            case "install":
                o.println("Installing Alpine Linux sandbox (this may take a while)...");
                try {
                    env.install(line -> o.println("  " + line));
                    o.println("Sandbox ready. Use: sandbox enter");
                    return 0;
                } catch (Exception ex) {
                    o.println("Install failed: " + ex.getMessage());
                    return 1;
                }
            case "status":
                o.println("sandbox: " + (env.isInstalled() ? "installed" : "NOT installed"));
                o.println("  rootfs: " + env.rootfsDir());
                o.println("  alpine: 3.20.3 (aarch64) via proot");
                return 0;
            case "enter":
                if (!env.isInstalled()) {
                    o.println("Sandbox not installed. Run: sandbox install");
                    return 1;
                }
                env.ensureResolvConf();
                state.inSandbox = true;
                state.sandboxCwd = "/root";
                o.println("Entering Alpine Linux sandbox (type 'exit' to leave).");
                return 0;
            case "help":
            default:
                o.println("Usage: sandbox <install|status|enter|help>");
                o.println("  install  download & extract Alpine rootfs (~4MB)");
                o.println("  status   show sandbox installation state");
                o.println("  enter    enter the Alpine shell (proot, fake root)");
                o.println("  exit     leave sandbox (while inside)");
                return 0;
        }
    }

    /** 解析到 userHome 之下，越界返回 null */
    private File resolve(String path) {
        File base = path.startsWith("/") ? new File(state.userHome, path)
                : (path.startsWith("~") ? new File(state.userHome, path.substring(1))
                : new File(state.cwd, path));
        try {
            File canonical = base.getCanonicalFile();
            File home = state.userHome.getCanonicalFile();
            if (canonical.equals(home)) {
                return canonical;
            }
            String homePath = home.getAbsolutePath();
            String targetPath = canonical.getAbsolutePath();
            if (!targetPath.startsWith(homePath + File.separator)) {
                return null;
            }
            return canonical;
        } catch (IOException ex) {
            return null;
        }
    }

    /** 拆 token：运算符各自成 token，引号内原样保留 */
    private List<String> tokenize(String s) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                } else {
                    cur.append(c);
                }
            } else if (c == '\'' || c == '"') {
                quote = c;
            } else if (c == ' ' || c == '\t') {
                if (cur.length() > 0) {
                    out.add(cur.toString());
                    cur.setLength(0);
                }
            } else if (c == ';') {
                if (cur.length() > 0) {
                    out.add(cur.toString());
                    cur.setLength(0);
                }
                out.add(";");
            } else if (c == '|') {
                if (cur.length() > 0) {
                    out.add(cur.toString());
                    cur.setLength(0);
                }
                out.add("|");
            } else if (c == '>') {
                if (cur.length() > 0) {
                    out.add(cur.toString());
                    cur.setLength(0);
                }
                if (i + 1 < s.length() && s.charAt(i + 1) == '>') {
                    out.add(">>");
                    i++;
                } else {
                    out.add(">");
                }
            } else if (c == '<') {
                if (cur.length() > 0) {
                    out.add(cur.toString());
                    cur.setLength(0);
                }
                out.add("<");
            } else if (c == '&') {
                if (cur.length() > 0) {
                    out.add(cur.toString());
                    cur.setLength(0);
                }
                out.add("&&");
                i++;
            } else {
                cur.append(c);
            }
        }
        if (cur.length() > 0) {
            out.add(cur.toString());
        }
        return out;
    }

    private boolean isBuiltin(String name) {
        switch (name) {
            case "exit":
            case "logout":
            case "help":
            case "pwd":
            case "ls":
            case "cd":
            case "cat":
            case "echo":
            case "env":
            case "export":
            case "whoami":
            case "id":
            case "uname":
            case "date":
            case "df":
            case "ip":
            case "hostname":
            case "mkdir":
            case "rm":
            case "touch":
            case "cp":
            case "mv":
            case "head":
            case "tail":
            case "wc":
            case "grep":
            case "sort":
            case "uniq":
            case "find":
            case "du":
            case "stat":
            case "prefix":
            case "pkg":
            case "which":
            case "termux":
            case "sandbox":
            case "clear":
                return true;
            default:
                return false;
        }
    }

    /** token 拼回命令行原文（供 sh -c） */
    private String joinRaw(List<String> tokens) {
        StringBuilder sb = new StringBuilder();
        for (String t : tokens) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(t);
        }
        return sb.toString();
    }

    private String joinArgs(String[] args, int from) {
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < args.length; i++) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(args[i]);
        }
        return sb.toString();
    }

    /** 通配展开（* ? [..]），无匹配原样返回 */
    private List<String> glob(String token) {
        if (token.indexOf('*') < 0 && token.indexOf('?') < 0 && token.indexOf('[') < 0) {
            return Collections.singletonList(token);
        }
        int slash = token.lastIndexOf('/');
        File base;
        String namePattern;
        if (slash >= 0) {
            base = resolve(token.substring(0, slash + 1));
            namePattern = token.substring(slash + 1);
        } else {
            base = state.cwd;
            namePattern = token;
        }
        if (base == null || !base.isDirectory()) {
            return Collections.singletonList(token);
        }
        File[] matches = base.listFiles(new FilenameFilter() {
            @Override
            public boolean accept(File d, String name) {
                return matchGlob(name, namePattern);
            }
        });
        if (matches == null || matches.length == 0) {
            return Collections.singletonList(token);
        }
        List<String> res = new ArrayList<>();
        for (File f : matches) {
            res.add(slash >= 0 ? f.getAbsolutePath() : f.getName());
        }
        Collections.sort(res);
        return res;
    }

    private boolean matchGlob(String name, String pattern) {
        StringBuilder regex = new StringBuilder();
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '*') {
                regex.append(".*");
            } else if (c == '?') {
                regex.append('.');
            } else if (c == '[') {
                int end = pattern.indexOf(']', i);
                if (end > i) {
                    regex.append(pattern.substring(i, end + 1));
                    i = end;
                } else {
                    regex.append("\\[");
                }
            } else {
                regex.append(Pattern.quote(String.valueOf(c)));
            }
        }
        return name.matches(regex.toString());
    }

    private static List<String> readLines(File f) throws IOException {
        return readLines(new FileInputStream(f));
    }

    private static List<String> readLines(InputStream is) throws IOException {
        List<String> lines = new ArrayList<>();
        BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8));
        try {
            String l;
            while ((l = br.readLine()) != null) {
                lines.add(l);
            }
        } finally {
            br.close();
        }
        return lines;
    }

    private static boolean copyRecursive(File src, File dst) {
        if (src.isDirectory()) {
            if (!dst.exists() && !dst.mkdirs()) {
                return false;
            }
            File[] children = src.listFiles();
            if (children == null) {
                return false;
            }
            for (File c : children) {
                if (!copyRecursive(c, new File(dst, c.getName()))) {
                    return false;
                }
            }
            return true;
        } else {
            File parent = dst.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                return false;
            }
            try {
                FileInputStream in = new FileInputStream(src);
                FileOutputStream out = new FileOutputStream(dst);
                try {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                    }
                } finally {
                    in.close();
                    out.close();
                }
                return true;
            } catch (IOException ex) {
                return false;
            }
        }
    }

    private static boolean deleteRecursive(File f) {
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) {
                    if (!deleteRecursive(c)) {
                        return false;
                    }
                }
            }
        }
        return f.delete();
    }

    private static String pad(String text, int width) {
        StringBuilder sb = new StringBuilder(text);
        while (sb.length() < width) {
            sb.insert(0, ' ');
        }
        return sb.toString();
    }

    private static String human(long bytes) {
        String[] units = {"B", "KB", "MB", "GB", "TB"};
        double value = bytes;
        int i = 0;
        while (value >= 1024 && i < units.length - 1) {
            value /= 1024;
            i++;
        }
        return String.format(Locale.US, "%.1f%s", value, units[i]);
    }

    private static void flushQuietly(OutputStream stream) {
        try {
            if (stream != null) {
                stream.flush();
            }
        } catch (IOException ignored) {
        }
    }

    /**
     * 单独出现的 \n 转成 \r\n（已有 \r\n 不重复加）：真实终端需 CRLF 才会回车到行首。
     */
    /** 把字面 \033[ / \e[ / \x1b[ 转成真实 ESC [ */
    private static class AnsiTextFilterOutputStream extends FilterOutputStream {
        private static final String OCT_CSI = "\\033[";
        private static final String E_CSI = "\\e[";
        private static final String HEX_CSI = "\\x1b[";
        private final StringBuilder pending = new StringBuilder();

        AnsiTextFilterOutputStream(OutputStream out) {
            super(out);
        }

        @Override
        public void write(int b) throws IOException {
            int v = b & 0xff;
            if (pending.length() > 0) {
                pending.append((char) v);
                String p = pending.toString();
                if (isComplete(p)) {
                    out.write(0x1b);
                    out.write('[');
                    pending.setLength(0);
                    return;
                }
                if (isPrefix(p)) {
                    return;
                }
                // 不匹配则原样输出前缀
                String flush = pending.substring(0, pending.length() - 1);
                pending.setLength(0);
                for (int i = 0; i < flush.length(); i++) {
                    out.write(flush.charAt(i));
                }
            }
            if (v == '\\') {
                pending.append('\\');
            } else {
                out.write(v);
            }
        }

        private static boolean isComplete(String p) {
            return p.equals(OCT_CSI) || p.equalsIgnoreCase(E_CSI)
                    || p.equalsIgnoreCase(HEX_CSI);
        }

        private static boolean isPrefix(String p) {
            String u = p.toUpperCase(Locale.ROOT);
            return OCT_CSI.startsWith(p)
                    || E_CSI.toUpperCase(Locale.ROOT).startsWith(u)
                    || HEX_CSI.toUpperCase(Locale.ROOT).startsWith(u);
        }

        @Override
        public void write(byte[] buf, int off, int len) throws IOException {
            for (int i = 0; i < len; i++) {
                write(buf[off + i] & 0xff);
            }
        }

        @Override
        public void flush() throws IOException {
            if (pending.length() > 0) {
                for (int i = 0; i < pending.length(); i++) {
                    out.write(pending.charAt(i));
                }
                pending.setLength(0);
            }
            super.flush();
        }
    }

    private static class CrlfFilterOutputStream extends FilterOutputStream {
        private boolean lastWasCr;

        CrlfFilterOutputStream(OutputStream out) {
            super(out);
        }

        @Override
        public void write(int b) throws IOException {
            if (b == '\n' && !lastWasCr) {
                super.write('\r');
                super.write('\n');
            } else {
                super.write(b);
            }
            lastWasCr = (b == '\r');
        }

        @Override
        public void write(byte[] buf, int off, int len) throws IOException {
            for (int i = 0; i < len; i++) {
                write(buf[off + i] & 0xff);
            }
        }
    }
}
