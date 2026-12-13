package com.tsymiar.device2device.activity;

import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.text.style.UnderlineSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.ArrayAdapter;
import android.widget.AutoCompleteTextView;
import android.widget.Filter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.tsymiar.device2device.R;
import com.tsymiar.device2device.entity.SshConnection;
import com.tsymiar.device2device.service.SshClientCore;
import com.tsymiar.device2device.service.SshClientService;
import com.tsymiar.device2device.utils.SshClientHolder;
import com.tsymiar.device2device.utils.SshKeyStore;
import com.tsymiar.device2device.utils.SshKnownHostsStore;
import com.tsymiar.device2device.utils.SshSessionStore;
import com.tsymiar.device2device.view.TerminalInputEditText;

import org.json.JSONArray;
import org.json.JSONException;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * SSH 客户端：持久交互 shell + 流式输出，命令历史联想与回溯。
 * 从会话列表进入时自动载入配置与认证方式；也支持「临时连接」的手动表单。
 * 网络操作在后台线程，结果回主线程刷新 UI。
 */
public class SshClientActivity extends AppCompatActivity {
    private static final String TAG = "SshClientActivity";
    private static final String PREFS = "ssh_client_prefs";
    private static final int MAX_HISTORY = 50;
    /** 终端输出缓冲上限：超过后砍掉最旧一段，避免长时间连接把内存吃满 */
    private static final int MAX_OUTPUT = 200_000;
    private static final int KEEP_OUTPUT = 120_000;

    private EditText mHost;
    private EditText mPort;
    private EditText mUser;
    private EditText mPass;
    private Button mConnectBtn;
    private TextView mOutput;
    private ScrollView mScroll;
    private TextView mConnStatus;
    private TerminalInputEditText mCmd;
    private LinearLayout mConnToggle;
    private TextView mConnArrow;
    private LinearLayout mConnBody;

    private Button mKeyEnter;
    private Button mKeyCtrlC;
    private Button mKeyTab;
    private Button mKeyEsc;
    private Button mKeyLeft;
    private Button mKeyRight;
    private Button mKeyHome;
    private Button mKeyEnd;
    private Button mKeyUp;
    private Button mKeyDown;
    private final Handler mRepeatHandler = new Handler(Looper.getMainLooper());
    private int mLastVisibleHeight;
    private Button mKeyFontMinus;
    private Button mKeyFontPlus;
    private Button mKeyTheme;
    private Button mKeyClear;
    private Button mKeyKeyboard;

    private View mFabSend;
    private View mFabRestore;
    // ↵ 恢复入口可拖动；短按恢复发送键，移动超过阈值则只挪位置
    private boolean mRestoreDragging;
    private boolean mRestorePosConverted;
    private float mRestoreDownRawX, mRestoreDownRawY;
    private int mRestoreStartLeft, mRestoreStartTop;

    private final SshClientCore mCore = SshClientHolder.get().core();
    private boolean mConnecting = false;
    private boolean mConnExpanded = true;
    /** 从会话列表进入时非空；临时连接为 null */
    private SshConnection mConn;

    private List<String> mHistory = new ArrayList<>();
    /** 从远端 shell 静默拉取的命令表，用于本地联想（不写入终端输出） */
    private final List<String> mRemoteCommands = new ArrayList<>();
    private boolean mRemoteLoaded;
    private final List<String> mSuggestions = new ArrayList<>();
    private ArrayAdapter<String> mSuggestAdapter;
    private int mHistoryPos = -1;

    private AnsiRenderer mAnsi;
    private int mFontSize = 12;
    private float mFontSizeFloat = 12f;
    private ScaleGestureDetector mScaleDetector;
    private float mTerminalDownX, mTerminalDownY;
    private int mThemeIndex = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_ssh_client);

        mHost = findViewById(R.id.et_host);
        mPort = findViewById(R.id.et_port);
        mUser = findViewById(R.id.et_user);
        mPass = findViewById(R.id.et_pass);
        mConnectBtn = findViewById(R.id.btn_connect);
        mOutput = findViewById(R.id.tv_output);
        mScroll = findViewById(R.id.sv_output);
        mConnStatus = findViewById(R.id.tv_ssh_conn_status);
        mCmd = findViewById(R.id.et_cmd);
        mConnToggle = findViewById(R.id.conn_toggle);
        mConnArrow = findViewById(R.id.conn_toggle_arrow);
        mConnBody = findViewById(R.id.conn_body);
        mKeyEnter = findViewById(R.id.key_enter);
        mKeyCtrlC = findViewById(R.id.key_ctrlc);
        mKeyTab = findViewById(R.id.key_tab);
        mKeyEsc = findViewById(R.id.key_esc);
        mKeyLeft = findViewById(R.id.key_left);
        mKeyRight = findViewById(R.id.key_right);
        mKeyHome = findViewById(R.id.key_home);
        mKeyEnd = findViewById(R.id.key_end);
        mKeyUp = findViewById(R.id.key_up);
        mKeyDown = findViewById(R.id.key_down);
        mKeyFontMinus = findViewById(R.id.key_font_minus);
        mKeyFontPlus = findViewById(R.id.key_font_plus);
        mKeyTheme = findViewById(R.id.key_theme);
        mKeyClear = findViewById(R.id.key_clear);
        mKeyKeyboard = findViewById(R.id.key_keyboard);
        mFabSend = findViewById(R.id.fab_send);
        mFabRestore = findViewById(R.id.fab_send_restore);

        mAnsi = new AnsiRenderer(mOutput);
        mFontSize = prefs().getInt("font_size", 12);
        mFontSizeFloat = mFontSize;
        mThemeIndex = prefs().getInt("theme", 0);
        if (mThemeIndex < 0 || mThemeIndex >= THEMES.length) {
            mThemeIndex = 0;
        }
        applyFontSize();
        applyTheme();

        // 旋转/分屏等导致输出区宽度变化时，PTY 同步发 window-change，
        // 服务端按新列数折行与定位光标，历史重绘才不会错位
        mOutput.addOnLayoutChangeListener((v, left, top, right, bottom,
                                           oldLeft, oldTop, oldRight, oldBottom) -> {
            if ((right - left) != (oldRight - oldLeft)) {
                syncTerminalSize();
            }
        });

        String connId = getIntent().getStringExtra("conn_id");
        mConn = connId == null ? null : SshSessionStore.get(this, connId);
        if (mConn != null) {
            mHost.setText(mConn.host);
            mPort.setText(String.valueOf(mConn.port));
            mUser.setText(mConn.user);
            mPass.setText(mConn.authType == SshConnection.AUTH_PASSWORD ? mConn.password : "");
            setConnExpanded(false);
        } else {
            loadConnection();
        }
        updateConnStatus();

        // 后台可能还连着：恢复缓存输出，接上实时监听，并还原已连接 UI
        String cached = SshClientHolder.get().cachedOutput();
        if (!TextUtils.isEmpty(cached)) {
            mAnsi.resetStyle();
            mAnsi.resetCursor();
            mAnsi.feed(cached);
            mScroll.post(() -> mScroll.fullScroll(View.FOCUS_DOWN));
        }
        SshClientHolder.get().setListener(text -> runOnUiThread(() -> appendServerOutput(text)));
        // 对端断开（pump 读到 EOF/异常）时把 UI 同步回未连接态，避免按钮停在「断开」却发不出命令
        mCore.setConnectionListener(reason -> runOnUiThread(() -> handleRemoteDisconnect(reason)));
        if (mCore.isConnected()) {
            mConnectBtn.setText(R.string.ssh_disconnect);
            setConnectedUi(true);
            updateConnStatus();
            loadRemoteCompletions(); // 从通知/重建回来时补拉一次
        }

        mHistory = loadHistory();
        // 实时终端：输入框只捕获键盘，字符/控制键立即透传给服务端，本地不再行编辑
        mCmd.setInputSink(new TerminalInputEditText.InputSink() {
            @Override
            public void onText(String text) {
                sendLive(text);
            }

            @Override
            public void onBackspace() {
                sendLiveBytes(new byte[]{0x7f});
            }

            @Override
            public void onDeleteForward() {
                sendLive("\u001b[3~");
            }

            @Override
            public void onEnter() {
                sendLive("\r");
            }

            @Override
            public void onControl(String sequence) {
                sendLive(sequence);
            }
        });

        mConnToggle.setOnClickListener(v -> setConnExpanded(!mConnExpanded));

        mKeyEnter.setOnClickListener(v -> sendCommand());
        // 长按悬浮发送键隐藏它，原位置留下一个恢复入口
        mKeyEnter.setOnLongClickListener(v -> {
            mFabSend.setVisibility(View.GONE);
            mFabRestore.setVisibility(View.VISIBLE);
            return true;
        });
        mFabRestore.setOnClickListener(v -> {
            mFabSend.setVisibility(View.VISIBLE);
            mFabRestore.setVisibility(View.GONE);
        });
        // 拖动 ↵ 入口：按下不动/短按触发上面的恢复点击，移动则只改位置
        mFabRestore.setOnTouchListener((v, event) -> {
            switch (event.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    mRestoreDragging = false;
                    mRestoreDownRawX = event.getRawX();
                    mRestoreDownRawY = event.getRawY();
                    mRestoreStartLeft = mFabRestore.getLeft();
                    mRestoreStartTop = mFabRestore.getTop();
                    return false;
                case MotionEvent.ACTION_MOVE:
                    if (Math.abs(event.getRawX() - mRestoreDownRawX) > 12
                            || Math.abs(event.getRawY() - mRestoreDownRawY) > 12) {
                        mRestoreDragging = true;
                        convertRestoreToAbsolute();
                        FrameLayout.LayoutParams lp =
                                (FrameLayout.LayoutParams) mFabRestore.getLayoutParams();
                        int nx = mRestoreStartLeft + (int) (event.getRawX() - mRestoreDownRawX);
                        int ny = mRestoreStartTop + (int) (event.getRawY() - mRestoreDownRawY);
                        ViewGroup parent = (ViewGroup) mFabRestore.getParent();
                        nx = Math.max(0, Math.min(nx, parent.getWidth() - mFabRestore.getWidth()));
                        ny = Math.max(0, Math.min(ny, parent.getHeight() - mFabRestore.getHeight()));
                        lp.leftMargin = nx;
                        lp.topMargin = ny;
                        mFabRestore.setLayoutParams(lp);
                        return true;
                    }
                    return false;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (mRestoreDragging) {
                        mRestoreDragging = false;
                        return true; // 拖动结束不当点击，避免误恢复
                    }
                    return false;
                default:
                    return false;
            }
        });
        // 实时终端：编辑键全部作为控制序列发给服务端 shell，由它做补全/历史/光标移动
        mKeyCtrlC.setOnClickListener(v -> sendLiveBytes(new byte[]{0x03}));
        mKeyTab.setOnClickListener(v -> sendLive("\t"));
        mKeyEsc.setOnClickListener(v -> sendLive("\u001b"));
        mKeyHome.setOnClickListener(v -> sendLive("\u001b[H"));
        mKeyEnd.setOnClickListener(v -> sendLive("\u001b[F"));
        attachRepeat(mKeyUp, () -> sendLive("\u001b[A"));
        attachRepeat(mKeyDown, () -> sendLive("\u001b[B"));
        attachRepeat(mKeyLeft, () -> sendLive("\u001b[D"));
        attachRepeat(mKeyRight, () -> sendLive("\u001b[C"));
        mKeyFontMinus.setOnClickListener(v -> changeFontSize(-1));
        mKeyFontPlus.setOnClickListener(v -> changeFontSize(1));
        mKeyTheme.setOnClickListener(v -> {
            mThemeIndex = (mThemeIndex + 1) % THEMES.length;
            applyTheme();
            Toast.makeText(this, getString(R.string.ssh_theme_prefix, THEMES[mThemeIndex].name), Toast.LENGTH_SHORT).show();
        });
        mKeyClear.setOnClickListener(v -> clearHistory());
        // 显式唤起软键盘：连接后即使键盘曾被收起，点它也能重新聚焦终端输入并弹出键盘
        mKeyKeyboard.setOnClickListener(v -> focusTerminalInput());

        mConnectBtn.setOnClickListener(v -> {
            if (mCore.isConnected() || mConnecting) {
                disconnect();
            } else {
                connect();
            }
        });

        // ScrollView 会消费 click，用 ACTION_UP 位移判断「点击」
        mScroll.setOnTouchListener((v, event) -> {
            switch (event.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    mTerminalDownX = event.getX();
                    mTerminalDownY = event.getY();
                    break;
                case MotionEvent.ACTION_UP:
                    float dx = Math.abs(event.getX() - mTerminalDownX);
                    float dy = Math.abs(event.getY() - mTerminalDownY);
                    if (dx < 12 && dy < 12) {
                        if (mConnExpanded) {
                            setConnExpanded(false);
                        }
                        focusTerminalInput();
                    }
                    break;
                default:
                    break;
            }
            return false; // 不拦截，保留终端自身滚动与双指缩放
        });

        // 双指缩放调整终端字号；用整个 Activity 的触摸分发，输入框/终端都能响应
        mScaleDetector = new ScaleGestureDetector(this,
                new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    @Override
                    public boolean onScaleBegin(ScaleGestureDetector detector) {
                        mFontSizeFloat = mFontSize;
                        return true;
                    }

                    @Override
                    public boolean onScale(ScaleGestureDetector detector) {
                        mFontSizeFloat = Math.max(5f,
                                Math.min(30f, mFontSizeFloat * detector.getScaleFactor()));
                        int next = Math.round(mFontSizeFloat);
                        if (next != mFontSize) {
                            mFontSize = next;
                            applyFontSize();
                            prefs().edit().putInt("font_size", mFontSize).apply();
                            // 字号变了每行列数就变了，立刻同步 PTY，让服务端按新宽度折行，
                            // 不必等下次连接才生效
                            syncTerminalSize();
                        }
                        return true;
                    }
                });

        // 键盘弹出（可用高度变小）时重排会让之前的滚动失效，再滚一次到底部
        View root = findViewById(R.id.ssh_client_root);
        root.getViewTreeObserver().addOnGlobalLayoutListener(() -> {
            Rect r = new Rect();
            root.getWindowVisibleDisplayFrame(r);
            int visibleHeight = r.height();
            if (mLastVisibleHeight == 0) {
                mLastVisibleHeight = visibleHeight;
                return;
            }
            int diff = mLastVisibleHeight - visibleHeight;
            mLastVisibleHeight = visibleHeight;
            if (diff > 100) {
                mScroll.post(() -> mScroll.fullScroll(View.FOCUS_DOWN));
            }
        });
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (mScaleDetector != null) {
            mScaleDetector.onTouchEvent(ev);
        }
        return super.dispatchTouchEvent(ev);
    }

    private void setConnExpanded(boolean expanded) {
        mConnExpanded = expanded;
        mConnBody.setVisibility(expanded ? View.VISIBLE : View.GONE);
        mConnArrow.setText(expanded ? "▾" : "▴");
    }

    /** 点终端任意空白处：让嵌在终端里的输入框拿焦点并弹键盘 */
    private void focusTerminalInput() {
        if (!mCore.isConnected() || mCmd == null || !mCmd.isEnabled()) {
            return;
        }
        mCmd.requestFocus();
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) {
            imm.showSoftInput(mCmd, InputMethodManager.SHOW_IMPLICIT);
        }
        mScroll.post(() -> mScroll.fullScroll(View.FOCUS_DOWN));
    }

    /** 首次拖动时把 gravity 定位换成绝对 margin，避免布局重排后位置跑掉 */
    private void convertRestoreToAbsolute() {
        if (mRestorePosConverted) {
            return;
        }
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) mFabRestore.getLayoutParams();
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.leftMargin = mFabRestore.getLeft();
        lp.topMargin = mFabRestore.getTop();
        lp.rightMargin = 0;
        lp.bottomMargin = 0;
        mFabRestore.setLayoutParams(lp);
        mRestorePosConverted = true;
    }

    @Override
    protected void onDestroy() {
        // 连接交给进程级持有者：Activity 销毁不断开，只摘掉 UI 监听避免泄漏
        SshClientHolder.get().setListener(null);
        mRepeatHandler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (mCore.isConnected()) {
            // 只结束本页，连接由前台服务保持
            finish();
        } else {
            super.onBackPressed();
        }
    }

    private void connect() {
        final String host = mHost.getText().toString().trim();
        final String portStr = mPort.getText().toString().trim();
        final String user = mUser.getText().toString().trim();
        final String pass = mPass.getText().toString();
        if (TextUtils.isEmpty(host) || TextUtils.isEmpty(user)) {
            Toast.makeText(this, R.string.ssh_client_need_host_user, Toast.LENGTH_SHORT).show();
            return;
        }
        int parsedPort;
        try {
            parsedPort = Integer.parseInt(TextUtils.isEmpty(portStr) ? "22" : portStr);
        } catch (NumberFormatException e) {
            parsedPort = 22;
        }
        final int port = parsedPort;

        SshClientCore.Auth auth;
        if (mConn != null && mConn.authType == SshConnection.AUTH_KEY) {
            File keyFile = SshKeyStore.file(this, mConn.keyFile);
            if (keyFile == null || !keyFile.exists()) {
                Toast.makeText(this, R.string.ssh_session_need_key, Toast.LENGTH_SHORT).show();
                return;
            }
            auth = SshClientCore.Auth.key(keyFile.getAbsolutePath(), mConn.keyPassphrase, pass);
            mConn.host = host;
            mConn.port = port;
            mConn.user = user;
        } else {
            auth = SshClientCore.Auth.password(pass);
            if (mConn != null) {
                mConn.host = host;
                mConn.port = port;
                mConn.user = user;
                mConn.password = pass;
            } else {
                saveConnection(host, portStr, user, pass);
            }
        }
        if (mConn != null) {
            SshSessionStore.save(this, mConn);
            SshSessionStore.setLastId(this, mConn.id);
            updateConnStatus();
        }

        mConnecting = true;
        setConnectedUi(false);
        mConnectBtn.setEnabled(false);
        SshClientHolder.get().clearOutput();
        mOutput.setText("");
        mAnsi.resetCursor();
        mRemoteLoaded = false;
        mRemoteCommands.clear();
        appendOutput("→ 正在连接 " + user + "@" + host + ":" + port + " …\n");

        // 先挂监听，避免错过开场 banner
        SshClientHolder.get().setListener(text -> runOnUiThread(() -> appendServerOutput(text)));

        new Thread(() -> {
            try {
                int[] pty = terminalPtySize();
                mAnsi.setCols(pty[0]);
                mCore.connect(getApplicationContext(), host, port, user, auth, pty[0], pty[1]);
                runOnUiThread(() -> {
                    mConnecting = false;
                    mConnectBtn.setText(R.string.ssh_disconnect);
                    mConnectBtn.setEnabled(true);
                    setConnectedUi(true);
                    updateConnStatus();
                    // 起前台服务：状态栏常驻，下拉点击回到本会话
                    String title = user + "@" + host + ":" + port;
                    SshClientHolder.get().setSession(mConn == null ? null : mConn.id, title);
                    SshClientService.start(getApplicationContext(), title);
                    loadRemoteCompletions();
                    appendOutput("✔ 已连接。主机指纹 " + mCore.getServerFingerprint()
                            + "\n提示：Tab/Esc/Ctrl 组合键和方向键已在下方工具栏。\n");
                });
            } catch (SshClientCore.HostKeyChangedException e) {
                runOnUiThread(() -> showHostKeyWarning(host, port, e));
            } catch (Exception e) {
                runOnUiThread(() -> {
                    resetAfterFailure();
                    appendOutput("✘ 连接失败：" + e.getMessage() + "\n");
                });
            }
        }).start();
    }

    private void resetAfterFailure() {
        mConnecting = false;
        mConnectBtn.setText(R.string.ssh_connect);
        mConnectBtn.setEnabled(true);
        setConnectedUi(false);
        setInputsEnabled(true);
    }

    /** 对端主动断开：Core 的 pump 线程回调，切回 UI 后把状态栏/按钮/工具栏恢复成未连接态 */
    private void handleRemoteDisconnect(String reason) {
        mConnecting = false;
        mConnectBtn.setText(R.string.ssh_connect);
        mConnectBtn.setEnabled(true);
        setConnectedUi(false);
        setInputsEnabled(true);
        updateConnStatus();
        SshClientService.stop(getApplicationContext());
        appendOutput("— 连接已断开（" + reason + "）—\n");
    }

    /** 主机密钥变了：默认拒绝，用户明确确认后才清掉旧指纹重连 */
    private void showHostKeyWarning(String host, int port, SshClientCore.HostKeyChangedException e) {
        resetAfterFailure();
        String msg = "服务器 " + host + ":" + port + " 的主机密钥与上次记录不一致。\n\n"
                + "上次：" + e.expected + "\n本次：" + e.actual
                + "\n\n若服务器确实重装过，可信任新密钥并重试。";
        new AlertDialog.Builder(this)
                .setTitle(R.string.ssh_hostkey_changed)
                .setMessage(msg)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton("信任并重试", (dialog, which) -> {
                    SshKnownHostsStore.forget(this, host, port);
                    connect();
                })
                .show();
        appendOutput(getString(R.string.ssh_host_key_changed) + "\n");
    }

    private void disconnect() {
        new Thread(() -> {
            mCore.disconnect();
            SshClientService.stop(getApplicationContext());
            runOnUiThread(() -> {
                mConnectBtn.setText(R.string.ssh_connect);
                setConnectedUi(false);
                setInputsEnabled(true);
                updateConnStatus();
                appendOutput("— 已断开连接 —\n");
            });
        }).start();
    }

    private void setConnectedUi(boolean connected) {
        Button[] keys = {mKeyEnter, mKeyCtrlC, mKeyTab, mKeyEsc, mKeyLeft, mKeyRight,
                mKeyHome, mKeyEnd, mKeyUp, mKeyDown, mKeyKeyboard};
        for (Button b : keys) {
            b.setEnabled(connected);
        }
        mCmd.setEnabled(connected);
        setInputsEnabled(!connected);
    }

    /** 实时终端：文本/控制序列统一走这里，未连接时给出提示而不静默丢弃 */
    private void sendLive(String text) {
        if (!mCore.isConnected()) {
            return;
        }
        mCore.send(text);
    }

    private void sendLiveBytes(byte[] raw) {
        if (!mCore.isConnected()) {
            return;
        }
        mCore.send(raw);
    }

    /** 悬浮发送键：实时模式下仅等价于回车，命令已在输入过程中逐字发给服务端 */
    private void sendCommand() {
        if (!mCore.isConnected()) {
            Toast.makeText(this, R.string.ssh_not_connected, Toast.LENGTH_SHORT).show();
            return;
        }
        mCore.send("\r");
    }

    /** 箭头键长按连续触发：按下立即执行一次，长按后定时重复，松手停止 */
    private void attachRepeat(View view, final Runnable action) {
        view.setOnTouchListener((v, event) -> {
            switch (event.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    action.run();
                    mRepeatHandler.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            action.run();
                            mRepeatHandler.postDelayed(this, 90);
                        }
                    }, 400);
                    v.setPressed(true);
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    mRepeatHandler.removeCallbacksAndMessages(null);
                    v.setPressed(false);
                    return true;
                default:
                    return true;
            }
        });
    }

    /** dir<0 上溯更旧，dir>0 下溯更新 */
    private void recallHistory(int dir) {
        if (mHistory.isEmpty()) {
            return;
        }
        if (dir < 0) {
            if (mHistoryPos < 0) {
                mHistoryPos = mHistory.size();
            }
            mHistoryPos = Math.max(0, mHistoryPos - 1);
        } else {
            if (mHistoryPos < 0) {
                return;
            }
            mHistoryPos++;
            if (mHistoryPos >= mHistory.size()) {
                mHistoryPos = -1;
                setCmdTextNoSuggest("");
                return;
            }
        }
        setCmdTextNoSuggest(mHistory.get(mHistoryPos));
    }

    /** 程序化回填历史时临时摘掉 adapter，避免触发联想下拉预选框 */
    private void setCmdTextNoSuggest(String text) {
        mCmd.setAdapter(null);
        mCmd.setText(text);
        mCmd.setSelection(mCmd.getText().length());
        mCmd.setAdapter(mSuggestAdapter);
    }

    /** 在本地输入框内移动光标（内置客户端靠本地行编辑，不把 ESC 发给服务端） */
    private void moveInputCursor(int delta) {
        if (!mCmd.isEnabled()) {
            return;
        }
        moveInputCursorTo(Math.max(0, Math.min(mCmd.length(), mCmd.getSelectionStart() + delta)));
    }

    /** 光标跳到指定位置并重新聚焦输入框（按钮点击会抢焦点，不聚焦就看不到光标） */
    private void moveInputCursorTo(int pos) {
        if (!mCmd.isEnabled()) {
            return;
        }
        mCmd.setSelection(Math.max(0, Math.min(mCmd.length(), pos)));
        mCmd.requestFocus();
    }

    private void clearInputLine() {
        if (!mCmd.isEnabled()) {
            return;
        }
        mCmd.setText("");
        mHistoryPos = -1;
        mCmd.requestFocus();
    }

    /** Tab 本地补全：取第一个以当前输入为前缀的联想候选 */
    private void completeCommand() {
        if (!mCmd.isEnabled() || mSuggestions.isEmpty()) {
            return;
        }
        String prefix = mCmd.getText().toString();
        if (prefix.isEmpty()) {
            return;
        }
        for (String c : mSuggestions) {
            if (c.startsWith(prefix) && !c.equals(prefix)) {
                mCmd.setText(c);
                mCmd.setSelection(c.length());
                return;
            }
        }
    }

    private SharedPreferences prefs() {
        return getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private void loadConnection() {
        SharedPreferences sp = prefs();
        mHost.setText(sp.getString("host", ""));
        mPort.setText(sp.getString("port", "22"));
        mUser.setText(sp.getString("user", ""));
        mPass.setText(sp.getString("pass", ""));
    }

    private void saveConnection(String host, String port, String user, String pass) {
        prefs().edit()
                .putString("host", host)
                .putString("port", port)
                .putString("user", user)
                .putString("pass", pass)
                .apply();
    }

    private List<String> loadHistory() {
        List<String> list = new ArrayList<>();
        String raw = prefs().getString("cmd_history", null);
        if (raw == null) {
            return list;
        }
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                list.add(arr.getString(i));
            }
        } catch (JSONException ignored) {
        }
        return list;
    }

    private void saveHistory() {
        JSONArray arr = new JSONArray();
        for (String s : mHistory) {
            arr.put(s);
        }
        prefs().edit().putString("cmd_history", arr.toString()).apply();
    }

    private void addHistory(String cmd) {
        mHistory.remove(cmd);
        mHistory.add(cmd);
        while (mHistory.size() > MAX_HISTORY) {
            mHistory.remove(0);
        }
        saveHistory();
        rebuildSuggestions();
    }

    private void setInputsEnabled(boolean enabled) {
        mHost.setEnabled(enabled);
        mPort.setEnabled(enabled);
        mUser.setEnabled(enabled);
        mPass.setEnabled(enabled);
    }

    /** 服务端输出：流式渲染，保留 ANSI 样式状态 */
    private void appendServerOutput(String text) {
        mAnsi.feed(text);
        trimOutput();
        mScroll.post(() -> mScroll.fullScroll(View.FOCUS_DOWN));
    }

    /** 本地提示：先复位颜色，否则会被上一条彩色输出染色 */
    private void appendOutput(String text) {
        mAnsi.resetStyle();
        mAnsi.feed(text);
        trimOutput();
        mScroll.post(() -> mScroll.fullScroll(View.FOCUS_DOWN));
    }

    private void trimOutput() {
        // 网格渲染器自带滚动上限（MAX_ROWS），无需再裁剪 TextView 文本
    }

    private void changeFontSize(int delta) {
        int next = mFontSize + delta;
        if (next < 5) {
            next = 5;
        }
        if (next > 30) {
            next = 30;
        }
        mFontSize = next;
        mFontSizeFloat = next;
        applyFontSize();
        prefs().edit().putInt("font_size", mFontSize).apply();
        syncTerminalSize();
    }

    /**
     * 字号/输出区尺寸变化后同步渲染网格与服务端 PTY。
     * post 到下一帧，确保 TextView 已按新字号完成 layout，取到的行高/列数才是新值；
     * 连续缩放时用 removeCallbacks 去重，只保留最后一次计算。
     */
    private final Runnable mSyncSizeRunnable = () -> {
        int[] pty = terminalPtySize();
        mAnsi.setCols(pty[0]);
        if (mCore.isConnected()) {
            mCore.resizePty(pty[0], pty[1]);
        }
    };

    private void syncTerminalSize() {
        mOutput.removeCallbacks(mSyncSizeRunnable);
        mOutput.post(mSyncSizeRunnable);
    }

    /**
     * 计算与屏幕显示一致的 PTY 尺寸：列 = 输出区宽 / 等宽字符宽，
     * 行 = 可视高 / 行高。服务端按它折行与定位光标，宽度不匹配时
     * 上下键历史重绘会错位、长命令折行位置对不上。
     */
    private int[] terminalPtySize() {
        try {
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setTypeface(Typeface.MONOSPACE);
            p.setTextSize(mOutput.getTextSize());
            float charW = p.measureText("M");
            float lineH = mOutput.getLineHeight();
            int w = mOutput.getWidth();
            int h = mScroll.getHeight();
            if (charW <= 0 || lineH <= 0 || w <= 0 || h <= 0) {
                return new int[]{120, 40};
            }
            return new int[]{
                    Math.max(20, (int) (w / charW)),
                    Math.max(5, (int) (h / lineH))};
        } catch (Exception e) {
            return new int[]{120, 40};
        }
    }

    private void applyFontSize() {
        mOutput.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, mFontSize);
        // 输入行比输出小一号，缩放时同步跟随
        if (mCmd != null) {
            mCmd.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, Math.max(8, mFontSize - 1));
        }
    }

    // ---------- 终端主题（JuiceSSH 的 Color scheme） ----------

    private static final class TerminalTheme {
        final String name;
        final int bg;
        final int fg;

        TerminalTheme(String name, int bg, int fg) {
            this.name = name;
            this.bg = bg;
            this.fg = fg;
        }
    }

    private static final TerminalTheme[] THEMES = {
            new TerminalTheme("墨青", 0xFF0B1219, 0xFFC8E6DF),
            new TerminalTheme("绿屏", 0xFF000000, 0xFF33FF66),
            new TerminalTheme("浅色", 0xFFFFFFFF, 0xFF1F2937),
            new TerminalTheme("Solarized", 0xFF002B36, 0xFF93A1A1)
    };

    private void applyTheme() {
        TerminalTheme t = THEMES[mThemeIndex];
        mScroll.setBackgroundColor(t.bg);
        mOutput.setTextColor(t.fg);
        // 默认前景/背景色供渲染器判定哪些格子需要着色；光标块用前景色（反色语义）
        mAnsi.setThemeColors(t.fg, t.bg);
        mAnsi.setCursorColor(t.fg);
        mAnsi.feed("");
        // 输入捕获框保持透明：输入内容由服务端 ECHO 渲染到输出区，本地不显示
        prefs().edit().putInt("theme", mThemeIndex).apply();
    }

    private void updateConnStatus() {
        String name = mConn == null ? getString(R.string.ssh_temp_connection) : mConn.displayName();
        String fp = mCore.getServerFingerprint();
        String fpSuffix = TextUtils.isEmpty(fp) ? ""
                : getString(R.string.ssh_fingerprint_suffix, fp.substring(0, Math.min(fp.length(), 24)));
        mConnStatus.setText(getString(R.string.ssh_conn_status, name, fpSuffix));
    }

    /** 静默拉取对端命令表与 bash 历史，作为输入框联想候选；不写入终端输出 */
    private void loadRemoteCompletions() {
        if (mRemoteLoaded || !mCore.isConnected()) {
            return;
        }
        mRemoteLoaded = true;
        new Thread(() -> {
            List<String> cmds = new ArrayList<>();
            List<String> hist = new ArrayList<>();
            try {
                String raw = mCore.execRemote("bash -lc 'compgen -c 2>/dev/null' | sort -u | head -600");
                if (TextUtils.isEmpty(raw.trim())) {
                    raw = mCore.execRemote("ls /bin /usr/bin /usr/local/bin 2>/dev/null | sort -u | head -600");
                }
                for (String line : raw.split("\\r?\\n")) {
                    String s = line.trim();
                    // 只剔除含空白/控制字符的异常行，允许中文与特殊字符命令
                    if (!s.isEmpty() && s.length() <= 40 && !s.matches(".*[\\p{Cntrl}\\s].*")) {
                        cmds.add(s);
                    }
                }
            } catch (Exception ignored) {
            }
            try {
                String raw = mCore.execRemote("tail -n 200 ~/.bash_history 2>/dev/null");
                for (String line : raw.split("\\r?\\n")) {
                    String s = line.trim();
                    if (!s.isEmpty() && s.length() <= 200) {
                        hist.add(0, s);
                    }
                }
            } catch (Exception ignored) {
            }
            final List<String> remoteCmds = cmds;
            final List<String> remoteHist = hist;
            runOnUiThread(() -> {
                mRemoteCommands.clear();
                mRemoteCommands.addAll(remoteCmds);
                for (String h : remoteHist) {
                    if (!mHistory.contains(h)) {
                        mHistory.add(h);
                    }
                }
                rebuildSuggestions();
                if (!remoteCmds.isEmpty()) {
                    appendOutput("✔ 已从对端载入 " + remoteCmds.size() + " 条命令候选；Tab 补全走对端 shell。\n");
                }
            });
        }, "ssh-load-completions").start();
    }

    /** 联想基础候选，运行时与历史命令合并去重 */
    private static final String[] COMMON_COMMANDS = {
            "ls", "ls -l", "ls -la", "cd ..", "pwd", "cat", "tail -f", "head",
            "grep", "find", "chmod +x", "cp", "mv", "rm", "mkdir", "touch",
            "ps", "top", "df -h", "du -sh", "free -m", "uname -a", "whoami",
            "id", "date", "uptime", "clear", "history", "exit",
            "ifconfig", "ip addr", "ping", "ssh", "scp", "tar -xzvf", "unzip",
            "vim", "nano", "sudo", "systemctl status", "docker ps"
    };

    private void rebuildSuggestions() {
        mSuggestions.clear();
        // 远端真实命令优先，其次是内置常用命令与本地历史
        for (String c : mRemoteCommands) {
            if (!mSuggestions.contains(c)) {
                mSuggestions.add(c);
            }
        }
        for (String c : COMMON_COMMANDS) {
            if (!mSuggestions.contains(c)) {
                mSuggestions.add(c);
            }
        }
        for (int i = mHistory.size() - 1; i >= 0; i--) {
            String h = mHistory.get(i);
            if (!mSuggestions.contains(h)) {
                mSuggestions.add(h);
            }
        }
        // 重建适配器：ArrayAdapter 过滤缓存不随 notifyDataSetChanged 刷新，只改后备列表会残留旧候选
        mSuggestAdapter = new AutoHeightAdapter(mSuggestions);
        if (mCmd != null) {
            mCmd.setAdapter(mSuggestAdapter);
        }
    }

    /** 过滤后按候选行数调整下拉高度：少于 4 行时贴合内容，最多 4 行 */
    private final class AutoHeightAdapter extends ArrayAdapter<String> {
        private final List<String> all;
        private final int rowPx;
        private final int maxHeightPx;

        AutoHeightAdapter(List<String> items) {
            super(SshClientActivity.this, R.layout.item_suggestion, new ArrayList<>(items));
            // 必须持有快照：performFiltering 在后台线程遍历，原列表可能被主线程 rebuild 修改
            all = new ArrayList<>(items);
            rowPx = Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP,
                    26, getResources().getDisplayMetrics()));
            maxHeightPx = rowPx * 4;
        }

        @Override
        public Filter getFilter() {
            return new Filter() {
                @Override
                protected FilterResults performFiltering(CharSequence constraint) {
                    FilterResults r = new FilterResults();
                    List<String> out = new ArrayList<>();
                    try {
                        String q = constraint == null ? "" : constraint.toString().toLowerCase();
                        for (String s : all) {
                            if (s != null && (q.isEmpty() || s.toLowerCase().startsWith(q))) {
                                out.add(s);
                            }
                        }
                    } catch (Exception ignored) {
                        // 必须自己兜住，否则 Filter 框架会向 publishResults 传 values=null 导致闪退
                    }
                    r.values = out;
                    r.count = out.size();
                    return r;
                }

                @Override
                @SuppressWarnings("unchecked")
                protected void publishResults(CharSequence constraint, FilterResults results) {
                    // 页面销毁或 results.values 为 null（框架兜底路径）时直接跳过
                    if (isFinishing() || isDestroyed() || results == null
                            || !(results.values instanceof List)) {
                        return;
                    }
                    try {
                        clear();
                        addAll((List<String>) results.values);
                        notifyDataSetChanged();
                        int rows = Math.min(results.count, 4);
                        int height = rows <= 0 ? rowPx : Math.min(maxHeightPx, rows * rowPx);
                        mCmd.setDropDownHeight(height);
                    } catch (Exception ignored) {
                    }
                }
            };
        }
    }

    /** 清空历史（保留常见命令） */
    private void clearHistory() {
        mHistory.clear();
        mHistoryPos = -1;
        saveHistory();
        rebuildSuggestions();
        if (mCmd != null) {
            mCmd.dismissDropDown();
        }
        Toast.makeText(this, R.string.ssh_cleared_history, Toast.LENGTH_SHORT).show();
    }

    /**
     * 流式 ANSI 渲染器（网格模型）：行×列单元 + 光标，与真实终端一致。
     * 服务端把超出 PTY 宽度的输入行视为多行，历史重绘用 CUU/CUD 按行跳转，
     * 线性缓冲无法表达这种移动；这里按网格逐格写入，TextView 逐行展示。
     * 跨数据块保持样式，并缓存被截断的半个转义序列。
     */
    private static final class AnsiRenderer {
        private final TextView target;
        private final StringBuilder pending = new StringBuilder();

        /** 滚动缓冲上限（行） */
        private static final int MAX_ROWS = 500;
        /** 样式打包：bit0-3 标志，bit4-12 背景调色板号，bit13-21 前景调色板号；256 = 默认色 */
        private static final int F_BOLD = 1, F_ITALIC = 2, F_UNDERLINE = 4, F_INVERSE = 8;
        private static final int IDX_DEFAULT = 256;
        private static final int DEFAULT_PACKED = pack(IDX_DEFAULT, IDX_DEFAULT, 0);

        private static final class Row {
            final StringBuilder text = new StringBuilder();
            int[] style = new int[16];

            void ensure(int len) {
                while (text.length() < len) {
                    text.append(' ');
                }
                if (style.length < text.length()) {
                    int[] n = new int[Math.max(text.length(), style.length * 2)];
                    System.arraycopy(style, 0, n, 0, style.length);
                    style = n;
                }
            }

            void set(int col, char c, int s) {
                ensure(col + 1);
                text.setCharAt(col, c);
                style[col] = s;
            }

            int st(int col) {
                return col < style.length ? style[col] : DEFAULT_PACKED;
            }

            /** [from,to) 覆盖为空格（默认样式） */
            void blank(int from, int to) {
                int e = Math.min(to, text.length());
                for (int k = Math.max(0, from); k < e; k++) {
                    text.setCharAt(k, ' ');
                    style[k] = DEFAULT_PACKED;
                }
            }

            /** DCH：删除 [from, from+count) 的格子，右侧左移补空格 */
            void deleteCells(int from, int count) {
                int len = text.length();
                if (count <= 0 || from >= len) {
                    return;
                }
                int end = Math.min(len, from + count);
                int[] old = style.clone();
                text.delete(from, end);
                int newLen = text.length();
                for (int k = from; k < newLen; k++) {
                    int src = k + (end - from);
                    style[k] = src < len ? old[src] : DEFAULT_PACKED;
                }
            }

            /** ICH：在 from 处插入 count 个空格，原有内容右移 */
            void insertBlanks(int from, int count) {
                int len = text.length();
                if (count <= 0) {
                    return;
                }
                int startAt = Math.min(Math.max(0, from), len);
                int[] old = style.clone();
                StringBuilder sb = new StringBuilder(count);
                for (int k = 0; k < count; k++) {
                    sb.append(' ');
                }
                text.insert(startAt, sb.toString());
                ensure(text.length());
                for (int k = startAt; k < text.length(); k++) {
                    int srcIdx = k - count;
                    style[k] = (k < startAt + count || srcIdx >= len)
                            ? DEFAULT_PACKED : old[srcIdx];
                }
            }
        }

        private ArrayList<Row> lines = new ArrayList<>();
        private int cols = 80;
        private int curRow = 0;
        private int curCol = 0;
        private boolean wrapPending = false;

        private int fgIdx = -1;
        private int bgIdx = -1;
        private int flags = 0;

        private int defFg = 0xFF000000;
        private int defBg = 0xFFFFFFFF;
        private int cursorBg = 0xFF93A1A1;
        private Object cursorSpan;

        private int savedRow = -1;
        private int savedCol = -1;

        AnsiRenderer(TextView target) {
            this.target = target;
            lines.add(new Row());
        }

        private static int pack(int fg, int bg, int flg) {
            int f = fg < 0 ? IDX_DEFAULT : (fg & 511);
            int b = bg < 0 ? IDX_DEFAULT : (bg & 511);
            return (f << 13) | (b << 4) | (flg & 15);
        }

        private int pack() {
            return pack(fgIdx, bgIdx, flags);
        }

        /** PTY 列数变化时同步网格宽度；已有内容不重排（历史行保持旧折行位置） */
        void setCols(int c) {
            cols = Math.max(20, c);
            if (curCol > cols - 1) {
                curCol = cols - 1;
            }
        }

        /** 终端主题默认前景/背景色 */
        void setThemeColors(int fg, int bg) {
            defFg = fg;
            defBg = bg;
        }

        void setCursorColor(int color) {
            cursorBg = color;
        }

        void resetStyle() {
            fgIdx = -1;
            bgIdx = -1;
            flags = 0;
        }

        /** 外部清空输出时整体复位（网格与光标全部清掉） */
        void resetCursor() {
            lines.clear();
            lines.add(new Row());
            curRow = 0;
            curCol = 0;
            wrapPending = false;
            pending.setLength(0);
            cursorSpan = null;
            Editable ed = target.getEditableText();
            if (ed != null) {
                ed.clear();
            }
        }

        private void ensureRow(int i) {
            while (lines.size() <= i) {
                lines.add(new Row());
            }
        }

        private void trimOverflow() {
            while (lines.size() > MAX_ROWS) {
                lines.remove(0);
                curRow--;
            }
        }

        void feed(String chunk) {
            String data = pending.length() == 0 ? chunk : pending + chunk;
            pending.setLength(0);
            int i = 0;
            int n = data.length();
            while (i < n) {
                char c = data.charAt(i);
                if (c == 0x1B) {
                    int next = handleEscape(data, i);
                    if (next < 0) {
                        // 转义序列被数据块截断，留到下次
                        pending.append(data, i, n);
                        render();
                        return;
                    }
                    i = next;
                } else if (c == '\r') {
                    curCol = 0;
                    wrapPending = false;
                    i++;
                } else if (c == '\n') {
                    // 换行：下一行；\r\n 由 \r + 这里共同完成
                    wrapPending = false;
                    curRow++;
                    ensureRow(curRow);
                    trimOverflow();
                    i++;
                } else if (c == '\b' || c == 0x7F) {
                    if (curCol > 0) {
                        curCol--;
                    }
                    wrapPending = false;
                    i++;
                } else if (c == '\t') {
                    curCol = Math.min(cols - 1, ((curCol / 8) + 1) * 8);
                    wrapPending = false;
                    i++;
                } else if (c >= ' ') {
                    putChar(c);
                    i++;
                } else {
                    // 其余控制字符（BEL、SO/SI 等）忽略
                    i++;
                }
            }
            render();
        }

        private void putChar(char c) {
            if (wrapPending) {
                // 满行后延迟换行：下一个可打印字符落到新行首
                wrapPending = false;
                curCol = 0;
                curRow++;
                ensureRow(curRow);
                trimOverflow();
            }
            ensureRow(curRow);
            lines.get(curRow).set(curCol, c, pack());
            curCol++;
            if (curCol >= cols) {
                curCol = cols - 1;
                wrapPending = true;
            }
        }

        private void render() {
            Editable ed = target.getEditableText();
            if (ed == null) {
                target.setText("", TextView.BufferType.EDITABLE);
                ed = target.getEditableText();
            }
            SpannableStringBuilder out = new SpannableStringBuilder();
            int[] rowStart = new int[lines.size()];
            for (int i = 0; i < lines.size(); i++) {
                if (i > 0) {
                    out.append('\n');
                }
                rowStart[i] = out.length();
                out.append(lines.get(i).text);
            }
            for (int i = 0; i < lines.size(); i++) {
                Row r = lines.get(i);
                int base = rowStart[i];
                int len = r.text.length();
                int col = 0;
                while (col < len) {
                    int s = r.st(col);
                    int j = col + 1;
                    while (j < len && r.st(j) == s) {
                        j++;
                    }
                    if (s != DEFAULT_PACKED) {
                        applyStyle(out, base + col, base + j, s);
                    }
                    col = j;
                }
            }
            ed.clear();
            ed.append(out);
            if (cursorSpan != null) {
                ed.removeSpan(cursorSpan);
                cursorSpan = null;
            }
            if (curRow < lines.size()) {
                Row r = lines.get(curRow);
                int pos = rowStart[curRow] + Math.min(curCol, r.text.length());
                if (curCol >= r.text.length()) {
                    ed.insert(pos, " ");
                }
                cursorSpan = new BackgroundColorSpan(cursorBg);
                ed.setSpan(cursorSpan, pos, pos + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }

        private void applyStyle(SpannableStringBuilder out, int start, int end, int packed) {
            boolean bold = (packed & F_BOLD) != 0;
            boolean italic = (packed & F_ITALIC) != 0;
            boolean underline = (packed & F_UNDERLINE) != 0;
            boolean inverse = (packed & F_INVERSE) != 0;
            int fgN = (packed >> 13) & 511;
            int bgN = (packed >> 4) & 511;
            int fg = fgN == IDX_DEFAULT ? defFg : paletteColor(fgN);
            int bg = bgN == IDX_DEFAULT ? defBg : paletteColor(bgN);
            if (inverse) {
                int t = fg;
                fg = bg;
                bg = t;
            }
            if (fg != defFg) {
                out.setSpan(new ForegroundColorSpan(fg), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            if (bg != defBg) {
                out.setSpan(new BackgroundColorSpan(bg), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            if (bold) {
                out.setSpan(new StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            if (italic) {
                out.setSpan(new StyleSpan(Typeface.ITALIC), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            if (underline) {
                out.setSpan(new UnderlineSpan(), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }

        /** 返回序列结束下标；被截断返回 -1（调用方缓存剩余部分） */
        private int handleEscape(String data, int i) {
            int n = data.length();
            if (i + 1 >= n) {
                return -1;
            }
            char kind = data.charAt(i + 1);
            if (kind == '[') {
                int j = i + 2;
                while (j < n) {
                    char ch = data.charAt(j);
                    if (ch >= 0x40 && ch <= 0x7E) {
                        applyCsi(data, i + 2, j, ch);
                        return j + 1;
                    }
                    j++;
                }
                return -1;
            }
            if (kind == ']') {
                int j = i + 2;
                while (j < n) {
                    char ch = data.charAt(j);
                    if (ch == 0x07) {
                        return j + 1;
                    }
                    if (ch == 0x1B && j + 1 < n && data.charAt(j + 1) == '\\') {
                        return j + 2;
                    }
                    j++;
                }
                return -1;
            }
            if (kind == '7') {
                savedRow = curRow;
                savedCol = curCol;
            } else if (kind == '8') {
                if (savedRow >= 0) {
                    curRow = savedRow;
                    curCol = savedCol;
                    ensureRow(curRow);
                }
            }
            return i + 2;
        }

        /** CSI 最终字节分发：颜色、光标定位/移动、行编辑 */
        private void applyCsi(String data, int start, int end, char finalChar) {
            // '?' 开头的私有模式序列（如 ?25l 隐藏光标、?2004h 括号粘贴）直接忽略
            if (start < end && data.charAt(start) == '?') {
                return;
            }
            int[] p = parseParams(data, start, end);
            int p0 = p.length > 0 ? p[0] : 0;
            int p1 = p.length > 1 ? p[1] : 0;
            switch (finalChar) {
                case 'm':
                    applySgr(data, start, end);
                    break;
                case 'A':
                    curRow = Math.max(0, curRow - Math.max(1, p0));
                    wrapPending = false;
                    break;
                case 'B':
                    curRow = Math.min(Math.max(0, lines.size() - 1), curRow + Math.max(1, p0));
                    wrapPending = false;
                    break;
                case 'C':
                    curCol = Math.min(cols - 1, curCol + Math.max(1, p0));
                    wrapPending = false;
                    break;
                case 'D':
                    curCol = Math.max(0, curCol - Math.max(1, p0));
                    wrapPending = false;
                    break;
                case 'E':
                    curRow = Math.min(Math.max(0, lines.size() - 1), curRow + Math.max(1, p0));
                    curCol = 0;
                    break;
                case 'F':
                    curRow = Math.max(0, curRow - Math.max(1, p0));
                    curCol = 0;
                    break;
                case 'G':
                case '`':
                    curCol = Math.min(Math.max(0, Math.max(1, p0) - 1), cols - 1);
                    wrapPending = false;
                    break;
                case 'd':
                    curRow = Math.min(Math.max(0, Math.max(1, p0) - 1), Math.max(0, lines.size() - 1));
                    break;
                case 'H':
                case 'f': {
                    // 光标到指定行列（1 基）
                    curRow = Math.min(Math.max(0, Math.max(1, p0) - 1), Math.max(0, lines.size() - 1));
                    curCol = Math.min(Math.max(0, Math.max(1, p1) - 1), cols - 1);
                    wrapPending = false;
                    break;
                }
                case 'K': {
                    Row r = lines.get(Math.min(curRow, lines.size() - 1));
                    if (p0 == 0) {
                        r.blank(curCol, cols);
                    } else if (p0 == 1) {
                        r.blank(0, curCol + 1);
                    } else {
                        r.blank(0, cols);
                    }
                    break;
                }
                case 'J': {
                    if (p0 == 2 || p0 == 3) {
                        lines.clear();
                        lines.add(new Row());
                        curRow = 0;
                        curCol = 0;
                        wrapPending = false;
                    } else if (p0 == 0) {
                        // 光标到屏尾
                        Row r = lines.get(Math.min(curRow, lines.size() - 1));
                        r.blank(curCol, cols);
                        for (int k = curRow + 1; k < lines.size(); k++) {
                            lines.set(k, new Row());
                        }
                    } else {
                        // 屏首到光标
                        for (int k = 0; k < curRow && k < lines.size(); k++) {
                            lines.set(k, new Row());
                        }
                        Row r = lines.get(Math.min(curRow, lines.size() - 1));
                        r.blank(0, curCol + 1);
                    }
                    break;
                }
                case 'P': {
                    // DCH：删除光标处 n 个字符，右侧整体左移。
                    // bash readline 回退到更短的历史行时用它删多余字符。
                    lines.get(Math.min(curRow, lines.size() - 1))
                            .deleteCells(curCol, Math.max(1, p0));
                    break;
                }
                case '@': {
                    // ICH：光标处插入 n 个空格，原有内容右移
                    lines.get(Math.min(curRow, lines.size() - 1))
                            .insertBlanks(curCol, Math.max(1, p0));
                    break;
                }
                case 'X': {
                    // ECH：从光标起 n 个格子用空格覆盖
                    Row r = lines.get(Math.min(curRow, lines.size() - 1));
                    r.blank(curCol, curCol + Math.max(1, p0));
                    break;
                }
                case 's':
                    savedRow = curRow;
                    savedCol = curCol;
                    break;
                case 'u':
                    if (savedRow >= 0) {
                        curRow = savedRow;
                        curCol = savedCol;
                        ensureRow(curRow);
                    }
                    break;
                default:
                    break;
            }
        }

        private int[] parseParams(String data, int start, int end) {
            if (end <= start) {
                return new int[0];
            }
            String[] parts = data.substring(start, end).split(";", -1);
            int[] out = new int[parts.length];
            for (int k = 0; k < parts.length; k++) {
                out[k] = parts[k].isEmpty() ? 0 : parseInt(parts[k]);
            }
            return out;
        }

        private void applySgr(String data, int start, int end) {
            if (end <= start) {
                resetStyle();
                return;
            }
            String[] parts = data.substring(start, end).split(";", -1);
            int k = 0;
            while (k < parts.length) {
                int code = parts[k].isEmpty() ? 0 : parseInt(parts[k]);
                if (code == 0) {
                    resetStyle();
                } else if (code == 1) {
                    flags |= F_BOLD;
                } else if (code == 22) {
                    flags &= ~F_BOLD;
                } else if (code == 3) {
                    flags |= F_ITALIC;
                } else if (code == 23) {
                    flags &= ~F_ITALIC;
                } else if (code == 4) {
                    flags |= F_UNDERLINE;
                } else if (code == 24) {
                    flags &= ~F_UNDERLINE;
                } else if (code == 7) {
                    flags |= F_INVERSE;
                } else if (code == 27) {
                    flags &= ~F_INVERSE;
                } else if (code == 39) {
                    fgIdx = -1;
                } else if (code == 49) {
                    bgIdx = -1;
                } else if (code >= 30 && code <= 37) {
                    fgIdx = code - 30;
                } else if (code >= 40 && code <= 47) {
                    bgIdx = code - 40;
                } else if (code >= 90 && code <= 97) {
                    fgIdx = code - 90 + 8;
                } else if (code >= 100 && code <= 107) {
                    bgIdx = code - 100 + 8;
                } else if (code == 38 || code == 48) {
                    // 扩展色：38;5;n（256 色）/ 38;2;r;g;b（简化仅支持 256 色）
                    if (k + 2 < parts.length && parseIntSafe(parts[k + 1]) == 5) {
                        int v = parseIntSafe(parts[k + 2]);
                        if (code == 38) {
                            fgIdx = v;
                        } else {
                            bgIdx = v;
                        }
                        k += 2;
                    } else {
                        k += 3;
                    }
                }
                k++;
            }
        }

        private static int parseIntSafe(String s) {
            try {
                return Integer.parseInt(s.trim());
            } catch (Exception e) {
                return 0;
            }
        }

        private static int parseInt(String s) {
            try {
                return Integer.parseInt(s.trim());
            } catch (Exception e) {
                return 0;
            }
        }

        /** xterm 256 色映射 */
        private static int paletteColor(int idx) {
            if (idx < 16) {
                return idx < 8 ? BASE[idx] : BRIGHT[idx - 8];
            }
            if (idx < 232) {
                int c = idx - 16;
                int r = c / 36;
                int g = (c % 36) / 6;
                int b = c % 6;
                return Color.rgb(lev(r), lev(g), lev(b));
            }
            int v = 8 + (idx - 232) * 10;
            return Color.rgb(v, v, v);
        }

        private static int lev(int x) {
            return x == 0 ? 0 : 55 + x * 40;
        }

        /** xterm 8 色 + 高亮 8 色（Tango） */
        private static final int[] BASE = {
                0xFF000000, 0xFFCC0000, 0xFF4E9A06, 0xFFC4A000,
                0xFF3465A4, 0xFF75507B, 0xFF06989A, 0xFFD3D7CF };
        private static final int[] BRIGHT = {
                0xFF555753, 0xFFEF2929, 0xFF8AE234, 0xFFFCE94F,
                0xFF729FCF, 0xFFAD7FA8, 0xFF34E2E2, 0xFFEEEEEC };
    }
}
