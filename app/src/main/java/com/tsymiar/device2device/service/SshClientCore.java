package com.tsymiar.device2device.service;

import android.content.Context;
import android.text.TextUtils;
import android.util.Log;

import com.tsymiar.device2device.utils.SshKnownHostsStore;

import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.channel.ChannelExec;
import org.apache.sshd.client.channel.ChannelShell;
import org.apache.sshd.client.channel.ClientChannelEvent;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.config.keys.FilePasswordProvider;
import org.apache.sshd.common.keyprovider.FileKeyPairProvider;
import org.apache.sshd.core.CoreModuleProperties;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.security.KeyPair;
import java.time.Duration;
import java.util.EnumSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * SSH 客户端核心（薄封装 Apache MINA SSHD client）。
 * 须先调用 {@link SshServerCore#installAndroidHooks} 做 Android 兼容。
 * 连接后打开持久交互 shell（保留 cd/export 状态），输出由 pump 线程回调 {@link OutputListener}。
 * 支持密码/私钥认证，主机密钥首次信任 + 后续比对。
 */
public final class SshClientCore {
    private static final String TAG = "SshClientCore";
    private static final long CONNECT_TIMEOUT_MS = 10000;
    private static final long AUTH_TIMEOUT_MS = 10000;
    private static final long SHELL_TIMEOUT_MS = 10000;

    private SshClient client;
    private ClientSession session;
    private ChannelShell shellChannel;
    /** 当前 PTY 尺寸（列/行），与屏幕显示尺寸保持一致 */
    private volatile int ptyCols = 120;
    private volatile int ptyRows = 40;
    private volatile OutputStream shellIn;   // 写入对端
    private InputStream shellOut;   // 读取对端
    private Thread pumpThread;
    private volatile OutputListener outputListener;
    private volatile ConnectionListener connectionListener;
    /** 连接存活标志：pump 读到 EOF/异常后立即置 false，保证 isConnected() 与 UI 状态一致 */
    private volatile boolean alive = false;
    /** 连接中标志：connect 阻塞在 verify/auth 期间为 true，防止并发 connect/disconnect 竞态 */
    private volatile boolean connecting = false;
    /** 连接代次：每次断开递增，用于让过期 connect 的结果失效、避免旧连接"复活" */
    private volatile int generation = 0;
    /** 所有连接状态的读写都在此锁内，保证 connect 与 disconnect 互斥 */
    private final Object mLock = new Object();
    /** 连接建立时刻：刚建连的一小段时间内忽略 window-change，避免 shell 启动期被尺寸变更扰动 */
    private volatile long connectedAtMs = 0;
    private static final long RESIZE_GRACE_MS = 1500;

    /** 最近一次连接参数：切后台被 NAT/服务器踢掉后用于自动重连 */
    private Context appContext;
    private String lastHost;
    private int lastPort;
    private String lastUser;
    private Auth lastAuth;
    private volatile boolean manualDisconnect = false;
    private final java.util.concurrent.atomic.AtomicInteger reconnectAttempt =
            new java.util.concurrent.atomic.AtomicInteger();
    private final ScheduledExecutorService reconnector = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "ssh-client-reconnect");
        t.setDaemon(true);
        return t;
    });

    private volatile String serverFingerprint = "";
    private volatile String expectedFingerprint = "";
    private volatile boolean hostKeyChanged;

    /** 单线程写入器：write 是网络 I/O，留在主线程会抛 NetworkOnMainThreadException；单线程同时保证命令顺序。 */
    private final ExecutorService writer = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ssh-client-writer");
        t.setDaemon(true);
        return t;
    });

    /** 定时器：宽限期内被推迟的 PTY 尺寸变更，到点后回投到 writer */
    private final ScheduledExecutorService resizer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "ssh-client-resizer");
        t.setDaemon(true);
        return t;
    });

    /** 输出回调：非主线程触发，调用方自行切回 UI */
    public interface OutputListener {
        void onOutput(String text);
    }

    public void setOutputListener(OutputListener l) {
        this.outputListener = l;
    }

    /** 连接状态回调：pump 线程检测到对端断开/异常时触发，调用方自行切回 UI */
    public interface ConnectionListener {
        void onDisconnected(String reason);
        default void onReconnected() {}
    }

    public void setConnectionListener(ConnectionListener l) {
        this.connectionListener = l;
    }

    /** 认证参数：密码或私钥二选一（都填则先私钥后密码） */
    public static final class Auth {
        final String password;
        final String keyPath;
        final String keyPassphrase;

        private Auth(String password, String keyPath, String keyPassphrase) {
            this.password = password;
            this.keyPath = keyPath;
            this.keyPassphrase = keyPassphrase;
        }

        public static Auth password(String password) {
            return new Auth(password, null, null);
        }

        public static Auth key(String keyPath, String passphrase, String fallbackPassword) {
            return new Auth(fallbackPassword, keyPath, passphrase);
        }
    }

    /** 主机密钥与上次记录不一致：极可能是中间人攻击或服务器重装 */
    public static final class HostKeyChangedException extends Exception {
        public final String expected;
        public final String actual;

        HostKeyChangedException(String expected, String actual) {
            super("服务器主机密钥已变更");
            this.expected = expected;
            this.actual = actual;
        }
    }

    /** 兼容旧调用：密码认证 */
    public void connect(Context context, String host, int port, String user, String password)
            throws Exception {
        connect(context, host, port, user, Auth.password(password), 0, 0);
    }

    /** 兼容旧调用：PTY 用默认 120x40 */
    public void connect(Context context, String host, int port, String user, Auth auth)
            throws Exception {
        connect(context, host, port, user, auth, 0, 0);
    }

    /** 连接 + 认证 + 打开交互 shell；阻塞网络操作，须在后台线程调用 */
    public void connect(Context context, String host, int port, String user, Auth auth,
                        int ptyCols, int ptyRows)
            throws Exception {
        final int myGen;
        synchronized (mLock) {
            if (connecting || alive) {
                throw new IllegalStateException("already connected or connecting");
            }
            connecting = true;
            myGen = generation;
            serverFingerprint = "";
            expectedFingerprint = "";
            hostKeyChanged = false;
        }

        SshServerCore.installAndroidHooks(context.getApplicationContext());
        SshClient sshClient = SshClient.setUpDefaultClient();
        // 每 10s 发一次无回复的 keepalive 请求：不依赖服务器是否支持该请求，
        // 仅靠发出的数据包刷新 NAT 映射与服务端空闲计时；同时开启 TCP keepalive
        CoreModuleProperties.HEARTBEAT_INTERVAL.set(sshClient, Duration.ofSeconds(10));
        CoreModuleProperties.HEARTBEAT_REPLY_WAIT.set(sshClient, Duration.ZERO);
        CoreModuleProperties.HEARTBEAT_REQUEST.set(sshClient, "keepalive@openssh.com");
        CoreModuleProperties.SOCKET_KEEPALIVE.set(sshClient, true);
        // 关闭 Nagle：终端是「一个按键一个包」的小包流，被 Nagle 攒着会明显滞后
        try {
            CoreModuleProperties.TCP_NODELAY.set(sshClient, true);
        } catch (Throwable ignored) {
            // 老版本 MINA SSHD 没有该开关，忽略即可
        }
        ClientSession s = null;
        ChannelShell shell = null;
        boolean committed = false;
        try {
            // 首次连接记住指纹，之后不一致直接拒绝
            sshClient.setServerKeyVerifier((verSession, remote, serverKey) -> {
                String fp = SshKnownHostsStore.fingerprint(serverKey);
                serverFingerprint = fp;
                SshKnownHostsStore.Result r = SshKnownHostsStore.check(context, host, port, fp);
                if (r == SshKnownHostsStore.Result.MISMATCH) {
                    expectedFingerprint = SshKnownHostsStore.stored(context, host, port);
                    hostKeyChanged = true;
                    Log.w(TAG, "host key mismatch for " + host + ":" + port
                            + " expected=" + expectedFingerprint + " actual=" + fp);
                    return false;
                }
                return true;
            });
            sshClient.start();
            s = sshClient.connect(user, host, port)
                    .verify(CONNECT_TIMEOUT_MS)
                    .getSession();

            if (!TextUtils.isEmpty(auth.keyPath)) {
                FileKeyPairProvider provider = new FileKeyPairProvider(Paths.get(auth.keyPath));
                if (!TextUtils.isEmpty(auth.keyPassphrase)) {
                    provider.setPasswordFinder(FilePasswordProvider.of(auth.keyPassphrase));
                }
                int count = 0;
                for (KeyPair kp : provider.loadKeys(s)) {
                    s.addPublicKeyIdentity(kp);
                    count++;
                }
                if (count == 0) {
                    throw new IOException("私钥解析失败：仅支持 PEM / PKCS8 / OpenSSH 格式");
                }
            }
            if (!TextUtils.isEmpty(auth.password)) {
                s.addPasswordIdentity(auth.password);
            }
            s.auth().verify(AUTH_TIMEOUT_MS);

            // PTY 列数须与屏幕一致，否则服务端折行与光标算术会错位
            ptyCols = Math.max(20, ptyCols > 0 ? ptyCols : 120);
            ptyRows = Math.max(5, ptyRows > 0 ? ptyRows : 40);
            shell = s.createShellChannel();
            shell.setPtyType("xterm-256color");
            shell.setPtyColumns(ptyCols);
            shell.setPtyLines(ptyRows);
            shell.open().verify(SHELL_TIMEOUT_MS);

            synchronized (mLock) {
                // 连接过程中若发生 disconnect，generation 已变，这次连接结果作废料处理
                if (myGen != generation) {
                    throw new IOException("connection cancelled");
                }
                client = sshClient;
                session = s;
                shellChannel = shell;
                shellIn = shell.getInvertedIn();
                shellOut = shell.getInvertedOut();
                alive = true;
                connecting = false;
                connectedAtMs = System.currentTimeMillis();
                appContext = context.getApplicationContext();
                lastHost = host;
                lastPort = port;
                lastUser = user;
                lastAuth = auth;
                manualDisconnect = false;
                reconnectAttempt.set(0);
                committed = true;
            }
            startPump();
        } catch (Exception e) {
            synchronized (mLock) {
                if (myGen == generation) {
                    connecting = false;
                }
            }
            // 只有未提交的连接才由这里关闭；已提交的连接交给 disconnect/pump 统一清理
            if (!committed) {
                closeQuietly(shell);
                closeQuietly(s);
                closeQuietly(sshClient);
            }
            if (hostKeyChanged) {
                throw new HostKeyChangedException(expectedFingerprint, serverFingerprint);
            }
            throw e;
        }
    }

    public boolean isConnected() {
        return alive && session != null && session.isOpen()
                && shellChannel != null && shellChannel.isOpen();
    }

    /** 最近一次连接的主机密钥指纹 */
    public String getServerFingerprint() {
        return serverFingerprint;
    }

    /**
     * 在同一 session 上单独开 exec channel 执行命令（须后台线程调用）。
     * 不用 executeRemoteCommand()：它引用的 java.rmi.RemoteException 在 Android 上不存在。
     */
    public String execRemote(String command) throws Exception {
        ClientSession s = session;
        if (s == null || !s.isOpen()) {
            throw new IOException("not connected");
        }
        ChannelExec channel = null;
        try {
            channel = s.createExecChannel(command);
            ByteArrayOutputStream stdout = new ByteArrayOutputStream();
            ByteArrayOutputStream stderr = new ByteArrayOutputStream();
            channel.setOut(stdout);
            channel.setErr(stderr);
            if (!channel.open().await(10, TimeUnit.SECONDS)) {
                throw new java.net.SocketTimeoutException("open exec channel timeout: " + command);
            }
            Set<ClientChannelEvent> events = channel.waitFor(
                    EnumSet.of(ClientChannelEvent.CLOSED, ClientChannelEvent.EXIT_STATUS),
                    TimeUnit.SECONDS.toMillis(15));
            if (events != null && events.contains(ClientChannelEvent.TIMEOUT)) {
                throw new java.net.SocketTimeoutException("remote command timeout: " + command);
            }
            Integer status = channel.getExitStatus();
            if (status != null && status != 0) {
                String err = stderr.toString(StandardCharsets.UTF_8.name()).trim();
                throw new IOException("remote command failed (" + status + ")"
                        + (err.isEmpty() ? "" : ": " + err));
            }
            return stdout.toString(StandardCharsets.UTF_8.name());
        } finally {
            if (channel != null) {
                try {
                    channel.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    /** 发送文本（不含换行则不会执行） */
    public void send(String text) {
        final byte[] data = text.getBytes(StandardCharsets.UTF_8);
        writer.execute(() -> doSend(data));
    }

    /** 发送原始字节（Ctrl-C / Tab / 方向键等控制键） */
    public void send(byte[] raw) {
        final byte[] data = raw.clone();
        writer.execute(() -> doSend(data));
    }

    private void doSend(byte[] data) {
        OutputStream out = shellIn;
        if (out == null) {
            Log.w(TAG, "send dropped (shellIn null), bytes=" + data.length);
            return;
        }
        try {
            out.write(data);
            out.flush();
        } catch (IOException e) {
            Log.w(TAG, "send failed: " + e.getMessage());
            // 半开连接下 pump 可能还没读到 EOF，写失败同样意味着连接已不可用
            handleDisconnected("发送失败：" + e.getMessage());
        }
    }

    private void startPump() {
        pumpThread = new Thread(() -> {
            byte[] buf = new byte[4096];
            byte[] pending = new byte[0]; // 上次未解码完的不完整多字节序列
            // 增量解码：UTF-8 多字节字符可能被分包切断，逐包 new String 会乱码
            CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPLACE)
                    .onUnmappableCharacter(CodingErrorAction.REPLACE);
            int n;
            try {
                while (!Thread.currentThread().isInterrupted()
                        && (n = shellOut.read(buf)) != -1) {
                    byte[] data;
                    if (pending.length == 0) {
                        data = new byte[n];
                        System.arraycopy(buf, 0, data, 0, n);
                    } else {
                        data = new byte[pending.length + n];
                        System.arraycopy(pending, 0, data, 0, pending.length);
                        System.arraycopy(buf, 0, data, pending.length, n);
                    }
                    ByteBuffer in = ByteBuffer.wrap(data);
                    CharBuffer out = CharBuffer.allocate(data.length * 2 + 4);
                    decoder.decode(in, out, false);
                    out.flip();
                    String chunk = out.toString();
                    pending = new byte[in.remaining()];
                    in.get(pending);

                    OutputListener l = outputListener;
                    if (l != null && !chunk.isEmpty()) {
                        l.onOutput(chunk);
                    }
                }
                // EOF：以 endOfInput=true 结束解码，不能直接 flush（状态非法会抛异常）
                CharBuffer tail = CharBuffer.allocate(16);
                decoder.decode(ByteBuffer.allocate(0), tail, true);
                tail.flip();
                if (tail.hasRemaining()) {
                    OutputListener l = outputListener;
                    if (l != null) {
                        l.onOutput(tail.toString());
                    }
                }
                Log.i(TAG, "ssh client pump ended: EOF(-1) from server");
                handleDisconnected("对端关闭了连接");
            } catch (IOException e) {
                Log.i(TAG, "ssh client pump ended: IOException " + e.getMessage());
                handleDisconnected("连接异常：" + e.getMessage());
            }
        }, "ssh-client-pump");
        pumpThread.setDaemon(true);
        pumpThread.start();
    }

    /** 供 UI 查询：connect 正在阻塞执行中（此时 isConnected 仍为 false） */
    public boolean isConnecting() {
        return connecting;
    }

    /** 统一断线：递增代次、释放底层资源、回调 UI；幂等 */
    private void handleDisconnected(String reason) {
        final boolean wasAlive;
        final Thread pump;
        final ChannelShell ch;
        final ClientSession s;
        final SshClient c;
        final ConnectionListener l;
        synchronized (mLock) {
            wasAlive = alive;
            generation++;
            connecting = false;
            alive = false;
            pump = pumpThread;
            pumpThread = null;
            ch = shellChannel;
            shellChannel = null;
            shellIn = null;
            shellOut = null;
            s = session;
            session = null;
            c = client;
            client = null;
            l = connectionListener;
        }
        if (pump != null && pump != Thread.currentThread()) {
            pump.interrupt();
        }
        closeQuietly(ch);
        closeQuietly(s);
        closeQuietly(c);
        if (wasAlive && !manualDisconnect && appContext != null && lastHost != null) {
            scheduleAutoReconnect();
        }
        if (wasAlive && l != null) {
            l.onDisconnected(reason);
        }
        Log.i(TAG, "ssh client disconnected: " + reason);
    }

    /** 是否有后台自动重连在排队（UI 据此显示「正在自动重连」） */
    public boolean isAutoReconnectPending() {
        return !manualDisconnect && reconnectAttempt.get() > 0 && reconnectAttempt.get() <= 6;
    }

    private void scheduleAutoReconnect() {
        int attempt = reconnectAttempt.getAndIncrement();
        if (attempt >= 6) return;
        long delayMs = Math.min(30000L, 2000L << attempt);
        reconnector.schedule(this::tryAutoReconnect, delayMs, TimeUnit.MILLISECONDS);
    }

    private void tryAutoReconnect() {
        if (manualDisconnect || alive || connecting || appContext == null || lastHost == null) return;
        try {
            connect(appContext, lastHost, lastPort, lastUser, lastAuth, ptyCols, ptyRows);
            ConnectionListener l = connectionListener;
            if (l != null) l.onReconnected();
            OutputListener ol = outputListener;
            if (ol != null) ol.onOutput("\n— 连接已自动恢复 —\n");
        } catch (HostKeyChangedException e) {
            // 主机密钥变更不再自动重试，交给用户确认
            manualDisconnect = true;
            Log.w(TAG, "auto reconnect stopped: host key changed");
        } catch (Throwable t) {
            Log.w(TAG, "auto reconnect failed: " + t.getMessage());
            scheduleAutoReconnect();
        }
    }

    private static void closeQuietly(SshClient c) {
        if (c != null) {
            try { c.close(); } catch (Exception ignored) {}
        }
    }

    private static void closeQuietly(ClientSession s) {
        if (s != null) {
            try { s.close(); } catch (Exception ignored) {}
        }
    }

    private static void closeQuietly(ChannelShell ch) {
        if (ch != null) {
            try { ch.close(); } catch (Exception ignored) {}
        }
    }

    /** window-change 须与命令写入串行（并发会致 SSH 包交错断连），密集请求合并为最后一次 */
    private final int[] pendingResize = new int[]{-1, -1};
    private final AtomicBoolean resizeScheduled = new AtomicBoolean(false);

    public void resizePty(int cols, int rows) {
        if (!alive) {
            return;
        }
        cols = Math.max(20, cols);
        rows = Math.max(5, rows);
        if (cols == ptyCols && rows == ptyRows) {
            return;
        }
        synchronized (pendingResize) {
            pendingResize[0] = cols;
            pendingResize[1] = rows;
        }
        if (resizeScheduled.compareAndSet(false, true)) {
            writer.execute(this::drainResize);
        }
    }

    /** 在 writer 线程执行：取合并后的最新尺寸发 window-change，保证与数据流同线程串行 */
    private void drainResize() {
        int cols, rows;
        synchronized (pendingResize) {
            cols = pendingResize[0];
            rows = pendingResize[1];
            resizeScheduled.set(false);
        }
        ChannelShell ch = shellChannel;
        if (ch == null || !alive) {
            return;
        }
        // 宽限期内不直接丢弃，推迟到结束后按 pending 的最新尺寸重发，避免用兜底宽度折行
        long elapsed = System.currentTimeMillis() - connectedAtMs;
        if (elapsed < RESIZE_GRACE_MS) {
            resizer.schedule(() -> {
                if (resizeScheduled.compareAndSet(false, true)) {
                    writer.execute(this::drainResize);
                }
            }, RESIZE_GRACE_MS - elapsed, TimeUnit.MILLISECONDS);
            return;
        }
        if (cols < 0 || (cols == ptyCols && rows == ptyRows)) {
            return;
        }
        try {
            ch.sendWindowChange(cols, rows, 0, 0);
            ptyCols = cols;
            ptyRows = rows;
        } catch (Exception e) {
            Log.w(TAG, "sendWindowChange failed", e);
        }
    }

    public void disconnect() {
        manualDisconnect = true;
        reconnectAttempt.set(0);
        handleDisconnected("manual");
    }
}
