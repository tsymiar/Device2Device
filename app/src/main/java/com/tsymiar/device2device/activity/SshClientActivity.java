package com.tsymiar.device2device.activity;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.text.Layout;
import android.text.Spannable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.LineHeightSpan;
import android.text.style.ReplacementSpan;
import android.text.style.ScaleXSpan;
import android.text.style.StyleSpan;
import android.text.style.UnderlineSpan;
import android.text.style.CharacterStyle;
import android.text.method.PasswordTransformationMethod;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.Menu;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.inputmethod.InputMethodManager;
import android.widget.ArrayAdapter;
import android.widget.Filter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.PopupMenu;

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
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** SSH 客户端：持久交互 shell + 流式输出、命令历史与联想；网络操作在后台线程。 */
public class SshClientActivity extends AppCompatActivity {
    private static final String PREFS = "ssh_client_prefs";
    private static final int MAX_HISTORY = 50;
    /** 终端输出缓冲上限：超过后砍掉最旧一段，避免长时间连接把内存吃满 */
    private static final int MAX_OUTPUT = 200_000;
    private static final int KEEP_OUTPUT = 120_000;

    private EditText mHost;
    private EditText mPort;
    private EditText mUser;
    private EditText mPass;
    private TextView mPassToggle;
    private boolean mPassVisible;
    private Button mConnectBtn;
    private TextView mOutput;
    private ScrollView mScroll;
    /** 全屏时隐藏，主题切换时保留原配色 */
    private View mConnPanel;
    private View mCmdPanel;
    /** 终端原始内边距，全屏时清零 */
    private int mTerminalPadding;
    /** 跟随滚动：放到绘制前执行，确保 TextView 已 layout，fullScroll 才拿到真实底部 */
    private boolean mFollowScrollPending;
    private final ViewTreeObserver.OnPreDrawListener mFollowScrollPreDraw = () -> {
        if (mFollowScrollPending) {
            mFollowScrollPending = false;
            followTerminal();
        }
        return true;
    };
    /** 可视区宽/高变化后同步 PTY 尺寸（防抖）：键盘动画/旋转结束后只同步一次 */
    private final Runnable mSizeSyncRunner = () -> syncTerminalSize();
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
    private Button mKeyDot;
    private Button mKeySlash;
    private Button mKeyTilde;
    private Button mKeyMinus;
    private Button mKeyPipe;
    private Button mKeyQuote;
    private final Handler mRepeatHandler = new Handler(Looper.getMainLooper());
    private int mLastVisibleHeight;
    private int mLastContentWidth;
    /** 软键盘是否显示：键盘按钮在「弹出/收起」间切换，按钮文字同步反映状态 */
    private boolean mKeyboardVisible;
    private Button mKeyFontMinus;
    private Button mKeyFontPlus;
    private Button mKeyTheme;
    private Button mKeyClear;
    private Button mKeyKeyboard;

    private View mFabSend;
    private View mFabRestore;
    // ↵ 迷你发送键可拖动；点击发送，长按恢复大发送键，移动超过阈值则只挪位置
    private boolean mRestoreDragging;
    private boolean mRestoreLongPressed;
    private boolean mRestorePosConverted;
    private float mRestoreDownRawX, mRestoreDownRawY;
    private int mRestoreStartLeft, mRestoreStartTop;
    private static final long RESTORE_LONG_PRESS_MS = ViewConfiguration.getLongPressTimeout();
    private final Runnable mRestoreLongPress = () -> {
        mRestoreLongPressed = true;
        restoreSendButton();
        vibrate();
    };

    private void vibrate() {
        Vibrator v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
        if (v != null) {
            v.vibrate(VibrationEffect.createOneShot(40, VibrationEffect.DEFAULT_AMPLITUDE));
        }
    }
    /** 终端区长按菜单：长按期间标记，抬手时不再触发点击聚焦 */
    private boolean mTerminalLongPressed;
    /** 长按菜单锚点 */
    private View mMenuAnchor;
    private static final int MENU_ITEM_COPY = 1;
    private static final int MENU_ITEM_PASTE = 2;
    private final Runnable mLongPressMenu = () -> {
        mTerminalLongPressed = true;
        showTerminalMenu();
    };

    private final SshClientCore mCore = SshClientHolder.get().core();
    private boolean mConnecting = false;
    /** 保存本实例注册的输出监听，onDestroy 时精确移除，避免误清新实例的监听 */
    private SshClientCore.OutputListener mOutputListener;
    private boolean mConnExpanded = true;
    /** 从会话列表进入时非空；临时连接为 null */
    private SshConnection mConn;
    private boolean mPendingSwitchConnect;

    private List<String> mHistory = new ArrayList<>();
    /** 从远端 shell 静默拉取的命令表，用于本地联想（不写入终端输出） */
    private final List<String> mRemoteCommands = new ArrayList<>();
    private boolean mRemoteLoaded;
    private final List<String> mSuggestions = new ArrayList<>();
    private ArrayAdapter<String> mSuggestAdapter;
    private int mHistoryPos = -1;
    /** 实时终端的本地行镜像：仅用于前缀联想，不参与回显 */
    private final StringBuilder mLiveLine = new StringBuilder();
    /** 方向键/历史/Tab 等改变远端行后，本地前缀不再可靠，等回车后重新同步 */
    private boolean mLiveLineTracked = true;
    private View mSuggestionBar;
    private LinearLayout mSuggestionList;
    /** 服务端输出攒批缓冲 */
    private final Object mOutputLock = new Object();
    private final StringBuilder mPendingOutput = new StringBuilder();
    private boolean mOutputFlushPosted;
    /** 联想条刷新防抖 */
    private static final long SUGGEST_DEBOUNCE_MS = 140L;
    private final Runnable mSuggestRunnable = () -> {
        mSuggestPending = false;
        refreshLiveSuggestions();
    };
    private boolean mSuggestPending;
    /** 主线程 Handler：联想条防抖等轻量延时任务 */
    private final Handler mHandler = new Handler(Looper.getMainLooper());

    private AnsiRenderer mAnsi;
    private int mFontSize = 12;
    private float mFontSizeFloat = 12f;
    /** 全屏程序（jtop/htop）自动使用的小字号：为的是拿到足够列数，不改用户保存的字号 */
    private boolean mCompactFontActive;
    private int mCompactFontSize = 8;
    private static final int FULLSCREEN_TARGET_COLS = 96;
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
        mPassToggle = findViewById(R.id.btn_pass_toggle);
        mPassToggle.setOnClickListener(v -> {
            mPassVisible = !mPassVisible;
            mPass.setTransformationMethod(mPassVisible
                    ? null : PasswordTransformationMethod.getInstance());
            mPass.setSelection(mPass.getText().length());
            mPassToggle.setText(mPassVisible
                    ? R.string.ssh_password_hide : R.string.ssh_password_show);
        });
        mConnectBtn = findViewById(R.id.btn_connect);
        mOutput = findViewById(R.id.tv_output);
        mScroll = findViewById(R.id.sv_output);
        mConnPanel = findViewById(R.id.conn_panel);
        mCmdPanel = findViewById(R.id.cmd_panel);
        mTerminalPadding = mScroll.getPaddingLeft();
        mSuggestionBar = findViewById(R.id.hs_suggestions);
        mSuggestionList = findViewById(R.id.ll_suggestions);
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
        mKeyDot = findViewById(R.id.key_dot);
        mKeySlash = findViewById(R.id.key_slash);
        mKeyTilde = findViewById(R.id.key_tilde);
        mKeyMinus = findViewById(R.id.key_minus);
        mKeyPipe = findViewById(R.id.key_pipe);
        mKeyQuote = findViewById(R.id.key_quote);
        mKeyFontMinus = findViewById(R.id.key_font_minus);
        mKeyFontPlus = findViewById(R.id.key_font_plus);
        mKeyTheme = findViewById(R.id.key_theme);
        mKeyClear = findViewById(R.id.key_clear);
        mKeyKeyboard = findViewById(R.id.key_keyboard);
        mFabSend = findViewById(R.id.fab_send);
        mFabRestore = findViewById(R.id.fab_send_restore);

        mMenuAnchor = new View(this);
        mMenuAnchor.setVisibility(View.INVISIBLE);
        FrameLayout.LayoutParams anchorLp = new FrameLayout.LayoutParams(1, 1);
        anchorLp.gravity = Gravity.TOP | Gravity.START;
        FrameLayout terminalArea = findViewById(R.id.fl_terminal);
        terminalArea.addView(mMenuAnchor, anchorLp);

        mAnsi = new AnsiRenderer(mOutput, this::onFullScreenModeChanged);
        // 渲染完成后再标记滚动：即便渲染 post 晚于绘制，也能在下一帧补滚到底
        mAnsi.setAfterRender(this::scheduleScrollBottom);
        // 终端查询应答：vi/vim 会问光标位置（ESC[6n），必须回，否则它一直等
        mAnsi.setReply(data -> {
            if (mCore != null && mCore.isConnected()) {
                mCore.send(data);
            }
        });
        // 已连接时配置标题栏会隐藏，点这行状态文本即可重新展开（含断开按钮）
        mConnStatus.setOnClickListener(v -> setConnExpanded(!mConnExpanded));
        mFontSize = prefs().getInt("font_size", 12);
        mFontSizeFloat = mFontSize;
        mThemeIndex = prefs().getInt("theme", 0);
        if (mThemeIndex < 0 || mThemeIndex >= THEMES.length) {
            mThemeIndex = 0;
        }
        applyFontSize();
        applyTheme();

        // 宽度变化由下方 GlobalLayoutListener 统一防抖同步，避免键盘动画期误算 PTY 列数
        String connId = getIntent().getStringExtra("conn_id");
        mConn = connId == null ? null : SshSessionStore.get(this, connId);
        if (mConn != null) {
            mHost.setText(mConn.host);
            mPort.setText(String.valueOf(mConn.port));
            mUser.setText(mConn.user);
            mPass.setText(mConn.authType == SshConnection.AUTH_PASSWORD ? mConn.password : "");
        } else {
            loadConnection();
        }
        // 切换会话：断开旧连接并清空旧输出
        String activeId = SshClientHolder.get().getSessionId();
        boolean wasConnected = mCore.isConnected() || mCore.isConnecting();
        boolean switchToSaved = wasConnected && connId != null && !connId.equals(activeId);
        boolean switchToTemp = wasConnected && connId == null && !TextUtils.isEmpty(activeId);
        if (switchToSaved || switchToTemp) {
            mCore.disconnect();
            SshClientHolder.get().clearOutput();
            SshClientHolder.get().setSession(null, null);
            SshClientService.stop(getApplicationContext());
            mOutput.setText("");
            mAnsi.resetCursor();
            mPendingSwitchConnect = switchToSaved && mConn != null;
            if (mPendingSwitchConnect) {
                updateConnStatus();
            }
        }
        // 进入客户端先展开连接配置，方便查看/修改连接信息；连接成功后自动收起
        setConnExpanded(true);
        updateConnStatus();

        // 后台可能还连着：恢复缓存输出，接上实时监听，并还原已连接 UI
        String cached = SshClientHolder.get().cachedOutput();
        if (!TextUtils.isEmpty(cached)) {
            mAnsi.resetStyle();
            mAnsi.resetCursor();
            mAnsi.feed(cached);
            scheduleScrollBottom();
        }
        mOutputListener = text -> {
            // 输出攒批后每帧最多处理一次，避免逐包投递把主线程消息堆满
            synchronized (mOutputLock) {
                mPendingOutput.append(text);
                if (mOutputFlushPosted) {
                    return;
                }
                mOutputFlushPosted = true;
            }
            runOnUiThread(this::flushPendingOutput);
        };
        SshClientHolder.get().setListener(mOutputListener);
        // 对端断开（pump 读到 EOF/异常）时把 UI 同步回未连接态；后台自动重连成功后恢复连接态
        mCore.setConnectionListener(new SshClientCore.ConnectionListener() {
            @Override
            public void onDisconnected(String reason) {
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed()) handleRemoteDisconnect(reason);
                });
            }

            @Override
            public void onReconnected() {
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed() || !mCore.isConnected()) return;
                    mConnecting = false;
                    mConnectBtn.setText(R.string.ssh_disconnect);
                    mConnectBtn.setEnabled(true);
                    setConnectedUi(true);
                    setConnExpanded(false);
                    updateConnStatus();
                    String endpoint = mUser.getText().toString().trim() + "@"
                            + mHost.getText().toString().trim() + ":"
                            + mPort.getText().toString().trim();
                    String title = mConn != null && !TextUtils.isEmpty(mConn.name)
                            && !mConn.name.trim().isEmpty()
                            ? mConn.name.trim() + " · " + endpoint : endpoint;
                    SshClientHolder.get().setSession(mConn == null ? null : mConn.id, title);
                    SshClientService.start(getApplicationContext(), title);
                });
            }
        });
        if (mCore.isConnected()) {
            mConnectBtn.setText(R.string.ssh_disconnect);
            setConnectedUi(true);
            setConnExpanded(false); // 已连接：保持配置收起
            updateConnStatus();
            loadRemoteCompletions(); // 从通知/重建回来时补拉一次
        } else if (mCore.isConnecting()) {
            // 连接尚在进行（旋转/通知返回）：禁用按钮，防止重复发起 connect
            mConnecting = true;
            mConnectBtn.setEnabled(false);
            updateConnStatus();
        }

        mHistory = loadHistory();
        rebuildSuggestions();
        // 实时终端：输入框只捕获键盘，字符/控制键立即透传给服务端，本地不再行编辑
        mCmd.setInputSink(new TerminalInputEditText.InputSink() {
            @Override
            public void onText(String text) {
                trackLiveInput(text);
                // 远端开了括号粘贴模式，多行粘贴要包裹，否则 vi 会把换行当回车执行
                if (mAnsi != null && mAnsi.isBracketedPaste() && hasNewline(text)) {
                    sendLive("\u001b[200~" + text + "\u001b[201~");
                } else {
                    sendLive(text);
                }
            }

            @Override
            public void onBackspace() {
                if (mLiveLineTracked && mLiveLine.length() > 0) {
                    deleteLastCodePoint(mLiveLine);
                    scheduleLiveSuggestions();
                }
                sendLiveBytes(new byte[]{0x7f});
            }

            @Override
            public void onDeleteForward() {
                invalidateLiveLine();
                sendLive("\u001b[3~");
            }

            @Override
            public void onEnter() {
                String cmd = mLiveLine.toString().trim();
                mLiveLine.setLength(0);
                mLiveLineTracked = true;
                hideLiveSuggestions();
                recordLiveCommand(cmd);
                sendLive("\r");
            }

            @Override
            public void onControl(String sequence) {
                invalidateLiveLine();
                sendLive(sequence);
            }
        });

        mConnToggle.setOnClickListener(v -> setConnExpanded(!mConnExpanded));

        mKeyEnter.setOnClickListener(v -> sendCommand());
        // 长按悬浮发送键：缩成可拖动的迷你 ↵ 按钮；点击发送，长按恢复大发送键
        mKeyEnter.setOnLongClickListener(v -> {
            placeRestoreAtSend();
            mFabSend.setVisibility(View.GONE);
            mFabRestore.setVisibility(View.VISIBLE);
            vibrate();
            return true;
        });
        mFabRestore.setOnClickListener(v -> {
            if (!mRestoreLongPressed) sendCommand();
        });
        // 拖动 ↵ 按钮：按下不动/短按触发发送，长按恢复大发送键，移动超过阈值则只改位置
        mFabRestore.setOnTouchListener((v, event) -> {
            switch (event.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    mRestoreDragging = false;
                    mRestoreLongPressed = false;
                    mRestoreDownRawX = event.getRawX();
                    mRestoreDownRawY = event.getRawY();
                    mRestoreStartLeft = mFabRestore.getLeft();
                    mRestoreStartTop = mFabRestore.getTop();
                    mFabRestore.removeCallbacks(mRestoreLongPress);
                    mFabRestore.postDelayed(mRestoreLongPress, RESTORE_LONG_PRESS_MS);
                    return false;
                case MotionEvent.ACTION_MOVE:
                    if (Math.abs(event.getRawX() - mRestoreDownRawX) > 12
                            || Math.abs(event.getRawY() - mRestoreDownRawY) > 12) {
                        mRestoreDragging = true;
                        mFabRestore.removeCallbacks(mRestoreLongPress);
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
                    mFabRestore.removeCallbacks(mRestoreLongPress);
                    if (mRestoreDragging || mRestoreLongPressed) {
                        mRestoreDragging = false;
                        return true; // 拖动或长按恢复结束，不当点击发送
                    }
                    return false;
                default:
                    return false;
            }
        });
        // 实时终端：编辑键全部作为控制序列发给服务端 shell，由它做补全/历史/光标移动
        mKeyCtrlC.setOnClickListener(v -> {
            resetLiveInputState();
            sendLiveBytes(new byte[]{0x03});
        });
        mKeyTab.setOnClickListener(v -> {
            invalidateLiveLine();
            sendLive("\t");
        });
        mKeyEsc.setOnClickListener(v -> {
            invalidateLiveLine();
            sendLive("\u001b");
        });
        mKeyHome.setOnClickListener(v -> {
            invalidateLiveLine();
            sendLive("\u001b[H");
        });
        mKeyEnd.setOnClickListener(v -> {
            invalidateLiveLine();
            sendLive("\u001b[F");
        });
        attachRepeat(mKeyUp, () -> sendArrow('A'));
        attachRepeat(mKeyDown, () -> sendArrow('B'));
        attachRepeat(mKeyLeft, () -> sendArrow('D'));
        attachRepeat(mKeyRight, () -> sendArrow('C'));
        // 字符键：复用软键盘输入路径
        mKeyDot.setOnClickListener(v -> sendLiteral("."));
        mKeySlash.setOnClickListener(v -> sendLiteral("/"));
        mKeyTilde.setOnClickListener(v -> sendLiteral("~"));
        mKeyMinus.setOnClickListener(v -> sendLiteral("-"));
        mKeyPipe.setOnClickListener(v -> sendLiteral("|"));
        mKeyQuote.setOnClickListener(v -> sendLiteral("'"));
        mKeyFontMinus.setOnClickListener(v -> changeFontSize(-1));
        mKeyFontPlus.setOnClickListener(v -> changeFontSize(1));
        mKeyTheme.setOnClickListener(v -> {
            mThemeIndex = (mThemeIndex + 1) % THEMES.length;
            applyTheme();
            Toast.makeText(this, getString(R.string.ssh_theme_prefix, THEMES[mThemeIndex].name), Toast.LENGTH_SHORT).show();
        });
        mKeyClear.setOnClickListener(v -> clearHistory());
        // 键盘按钮：已显示则收起，未显示则聚焦终端输入并弹出
        mKeyKeyboard.setOnClickListener(v -> {
            if (isKeyboardVisible()) {
                hideKeyboard();
                mKeyKeyboard.setText("键盘");
            } else {
                focusTerminalInput();
                mKeyKeyboard.setText("收起");
            }
        });

        mConnectBtn.setOnClickListener(v -> {
            // 以 Core 状态为准，避免重建后本地标志丢失导致并发 connect
            if (mCore.isConnected() || mConnecting || mCore.isConnecting()) {
                disconnect();
            } else {
                connect();
            }
        });

        // 输出刷新后的跟随滚动放到绘制前执行，确保 TextView 已完成 layout
        mScroll.getViewTreeObserver().addOnPreDrawListener(mFollowScrollPreDraw);

        // ScrollView 会消费 click，用 ACTION_UP 位移判断「点击」；长按输出区域弹出操作菜单
        mScroll.setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    mTerminalDownX = event.getX();
                    mTerminalDownY = event.getY();
                    mTerminalLongPressed = false;
                    mRepeatHandler.removeCallbacks(mLongPressMenu);
                    mRepeatHandler.postDelayed(mLongPressMenu, 500);
                    break;
                case MotionEvent.ACTION_POINTER_DOWN:
                    mRepeatHandler.removeCallbacks(mLongPressMenu);
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (Math.abs(event.getX() - mTerminalDownX) > 12
                            || Math.abs(event.getY() - mTerminalDownY) > 12) {
                        mRepeatHandler.removeCallbacks(mLongPressMenu);
                    }
                    break;
                case MotionEvent.ACTION_UP:
                    mRepeatHandler.removeCallbacks(mLongPressMenu);
                    float dx = Math.abs(event.getX() - mTerminalDownX);
                    float dy = Math.abs(event.getY() - mTerminalDownY);
                    if (!mTerminalLongPressed && dx < 12 && dy < 12) {
                        if (mConnExpanded) {
                            setConnExpanded(false);
                        }
                        focusTerminalInput();
                    }
                    mTerminalLongPressed = false;
                    break;
                case MotionEvent.ACTION_CANCEL:
                    mRepeatHandler.removeCallbacks(mLongPressMenu);
                    mTerminalLongPressed = false;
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
                        mFontSizeFloat = mCompactFontActive ? mCompactFontSize : mFontSize;
                        return true;
                    }

                    @Override
                    public boolean onScale(ScaleGestureDetector detector) {
                        mFontSizeFloat = Math.max(5f,
                                Math.min(30f, mFontSizeFloat * detector.getScaleFactor()));
                        int next = Math.round(mFontSizeFloat);
                        int current = mCompactFontActive ? mCompactFontSize : mFontSize;
                        if (next != current) {
                            if (mCompactFontActive) {
                                mCompactFontSize = next;
                            } else {
                                mFontSize = next;
                                prefs().edit().putInt("font_size", mFontSize).apply();
                            }
                            applyFontSize();
                            // 字号变了每行列数就变了，立刻同步 PTY，让服务端按新宽度折行，
                            // 不必等下次连接才生效
                            syncTerminalSize();
                        }
                        return true;
                    }
                });

        // 可视区尺寸变化时防抖同步 PTY 宽高，避免动画期瞬时尺寸让 jtop 按错误列重绘
        View root = findViewById(R.id.ssh_client_root);
        root.getViewTreeObserver().addOnGlobalLayoutListener(() -> {
            Rect r = new Rect();
            root.getWindowVisibleDisplayFrame(r);
            int visibleHeight = r.height();
            int contentWidth = mOutput.getWidth();
            // 返回键等其他方式收起键盘时，同步按钮文字
            boolean kbVisible = isKeyboardVisible();
            if (kbVisible != mKeyboardVisible) {
                mKeyboardVisible = kbVisible;
                mKeyKeyboard.setText(kbVisible ? "收起" : "键盘");
            }
            if (mLastVisibleHeight == 0 || mLastContentWidth == 0) {
                mLastVisibleHeight = visibleHeight;
                mLastContentWidth = contentWidth;
                return;
            }
            int heightDiff = Math.abs(mLastVisibleHeight - visibleHeight);
            int widthDiff = Math.abs(mLastContentWidth - contentWidth);
            mLastVisibleHeight = visibleHeight;
            mLastContentWidth = contentWidth;
            // 忽略状态栏等微小抖动；宽或高任一明显变化都要重算 PTY 尺寸
            if (heightDiff < 80 && widthDiff < 8) {
                return;
            }
            root.removeCallbacks(mSizeSyncRunner);
            root.postDelayed(mSizeSyncRunner, 250);
            // 跟随视图：全屏程序滚顶部、普通输出滚底部
            scheduleScrollBottom();
        });

        if (mPendingSwitchConnect) {
            mPendingSwitchConnect = false;
            mConnectBtn.post(() -> {
                if (!isFinishing() && !isDestroyed()) {
                    connect();
                }
            });
        }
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
        // 已连接且收起时连标题栏一起隐藏，只留一行状态文本，把高度让给终端；
        // 点状态文本可再次展开（否则连接/断开按钮也跟着藏起来）。
        mConnToggle.setVisibility(expanded || !mCore.isConnected() ? View.VISIBLE : View.GONE);
        mConnArrow.setText(expanded ? "▾" : "▴");
        updateConnStatus();
    }

    /** 全屏程序（jtop/htop）自动切紧凑字号以换取约 96 列，退出后恢复用户字号 */
    private void onFullScreenModeChanged(boolean fullScreen) {
        if (fullScreen == mCompactFontActive) {
            return;
        }
        if (fullScreen) {
            Paint p = mOutput.getPaint();
            float charW = p.measureText("M");
            int w = mOutput.getWidth();
            if (charW > 0 && w > 0) {
                int colsNow = Math.max(1, (int) (w / charW));
                mCompactFontSize = Math.round((float) mFontSize * colsNow / FULLSCREEN_TARGET_COLS);
            } else {
                mCompactFontSize = mFontSize - 4;
            }
            mCompactFontSize = Math.max(5, Math.min(mFontSize, mCompactFontSize));
            mCompactFontActive = true;
        } else {
            mCompactFontActive = false;
        }
        mFontSizeFloat = mCompactFontActive ? mCompactFontSize : mFontSize;
        applyFontSize();
        // 全屏时让出状态行和内边距，jtop 才能画满；底部按键栏保留
        mConnPanel.setVisibility(fullScreen ? View.GONE : View.VISIBLE);
        int pad = fullScreen ? 0 : mTerminalPadding;
        mScroll.setPadding(pad, pad, pad, pad);
        if (fullScreen) {
            hideLiveSuggestions();
        }
        hideKeyboard(); // 全屏程序需要完整屏幕高度，收起软键盘
        scheduleScrollBottom();
        syncTerminalSize();
    }

    /** 软键盘是否显示：用 decor view 可见区高度差判断，兼容 adjustResize/adjustPan */
    private boolean isKeyboardVisible() {
        View decor = getWindow().getDecorView();
        Rect r = new Rect();
        decor.getWindowVisibleDisplayFrame(r);
        int threshold = Math.round(120 * getResources().getDisplayMetrics().density);
        return decor.getHeight() - r.height() > threshold;
    }

    private void hideKeyboard() {
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) {
            imm.hideSoftInputFromWindow(mOutput.getWindowToken(), 0);
        }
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
        scheduleScrollBottom();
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

    /** 长按大发送键时，让迷你 ↵ 按钮接着它当前中心出现 */
    private void placeRestoreAtSend() {
        ViewGroup parent = (ViewGroup) mFabSend.getParent();
        convertRestoreToAbsolute();
        int left = mFabSend.getLeft() + (mFabSend.getWidth() - mFabRestore.getWidth()) / 2;
        int top = mFabSend.getTop() + (mFabSend.getHeight() - mFabRestore.getHeight()) / 2;
        left = Math.max(0, Math.min(left, parent.getWidth() - mFabRestore.getWidth()));
        top = Math.max(0, Math.min(top, parent.getHeight() - mFabRestore.getHeight()));
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) mFabRestore.getLayoutParams();
        lp.leftMargin = left;
        lp.topMargin = top;
        mFabRestore.setLayoutParams(lp);
    }

    /** 长按迷你 ↵ 按钮恢复大发送键，位置沿用拖动后的位置 */
    private void restoreSendButton() {
        ViewGroup parent = (ViewGroup) mFabRestore.getParent();
        int left = mFabRestore.getLeft() + (mFabRestore.getWidth() - mFabSend.getWidth()) / 2;
        int top = mFabRestore.getTop() + (mFabRestore.getHeight() - mFabSend.getHeight()) / 2;
        left = Math.max(0, Math.min(left, parent.getWidth() - mFabSend.getWidth()));
        top = Math.max(0, Math.min(top, parent.getHeight() - mFabSend.getHeight()));
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) mFabSend.getLayoutParams();
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.leftMargin = left;
        lp.topMargin = top;
        lp.rightMargin = 0;
        lp.bottomMargin = 0;
        mFabSend.setLayoutParams(lp);
        mFabSend.setVisibility(View.VISIBLE);
        mFabRestore.setVisibility(View.GONE);
    }

    @Override
    protected void onDestroy() {
        // 连接交给进程级持有者：Activity 销毁不断开，只精确摘掉本实例的 UI 监听避免泄漏
        SshClientHolder.get().removeListener(mOutputListener);
        mCore.setConnectionListener(null);
        mRepeatHandler.removeCallbacksAndMessages(null);
        mHandler.removeCallbacksAndMessages(null);
        if (mAnsi != null) {
            mAnsi.release();
        }
        if (mScroll != null && mScroll.getViewTreeObserver().isAlive()) {
            mScroll.getViewTreeObserver().removeOnPreDrawListener(mFollowScrollPreDraw);
        }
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
        // 连接提示走状态栏
        updateConnStatus();

        // 先挂监听，避免错过开场 banner（复用 onCreate 注册的同一个实例）
        SshClientHolder.get().setListener(mOutputListener);

        new Thread(() -> {
            try {
                int[] pty = terminalPtySize();
                mAnsi.setCols(pty[0]);
                mCore.connect(getApplicationContext(), host, port, user, auth, pty[0], pty[1]);
                runOnUiThread(() -> {
                    mConnecting = false;
                    if (isFinishing() || isDestroyed()) {
                        return; // 旧实例已被重建，新实例会在 onCreate 按 Core 状态恢复
                    }
                    if (!mCore.isConnected()) {
                        // 成功回调与断线回调可能乱序：以 Core 实时状态为准，不落在假连接态
                        handleRemoteDisconnect("连接已断开");
                        return;
                    }
                    mConnectBtn.setText(R.string.ssh_disconnect);
                    mConnectBtn.setEnabled(true);
                    setConnectedUi(true);
                    setConnExpanded(false); // 连接成功：收起配置，把空间让给终端
                    hideKeyboard();
                    updateConnStatus();
                    String endpoint = user + "@" + host + ":" + port;
                    String title = endpoint;
                    if (mConn != null && !TextUtils.isEmpty(mConn.name)
                            && !mConn.name.trim().isEmpty()) {
                        title = mConn.name.trim() + " · " + endpoint;
                    }
                    SshClientHolder.get().setSession(mConn == null ? null : mConn.id, title);
                    SshClientService.start(getApplicationContext(), title);
                    loadRemoteCompletions();
                });
            } catch (SshClientCore.HostKeyChangedException e) {
                runOnUiThread(() -> showHostKeyWarning(host, port, e));
            } catch (Exception e) {
                runOnUiThread(() -> {
                    resetAfterFailure();
                    // 失败原因压成一行
                    String reason = e.getMessage() == null ? "" : e.getMessage();
                    reason = reason.replace('\n', ' ').replace('\r', ' ').trim();
                    appendOutput("✘ 连接失败：" + reason);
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
        setConnExpanded(true);
        updateConnStatus();
    }

    /** 对端主动断开：Core 的 pump 线程回调，切回 UI 后把状态栏/按钮/工具栏恢复成未连接态 */
    private void handleRemoteDisconnect(String reason) {
        mConnecting = false;
        mConnectBtn.setText(R.string.ssh_connect);
        mConnectBtn.setEnabled(true);
        setConnectedUi(false);
        setInputsEnabled(true);
        setConnExpanded(true); // 断开后重新展开配置，便于重连
        updateConnStatus();
        boolean autoReconnect = mCore.isAutoReconnectPending();
        SshClientHolder.get().setSession(null, null);
        SshClientService.stop(getApplicationContext());
        appendOutput(autoReconnect
                ? "— 连接已断开（" + reason + "），正在自动重连…"
                : "— 连接已断开（" + reason + "）—");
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
    }

    private void disconnect() {
        new Thread(() -> {
            mCore.disconnect();
            SshClientHolder.get().setSession(null, null);
            SshClientService.stop(getApplicationContext());
            runOnUiThread(() -> {
                mConnectBtn.setText(R.string.ssh_connect);
                setConnectedUi(false);
                setInputsEnabled(true);
                setConnExpanded(true);
                updateConnStatus();
            });
        }).start();
    }

    private void setConnectedUi(boolean connected) {
        Button[] keys = {mKeyEnter, mKeyCtrlC, mKeyTab, mKeyEsc, mKeyLeft, mKeyRight,
                mKeyHome, mKeyEnd, mKeyUp, mKeyDown, mKeyDot, mKeySlash, mKeyTilde,
                mKeyMinus, mKeyPipe, mKeyQuote, mKeyKeyboard};
        for (Button b : keys) {
            b.setEnabled(connected);
        }
        mCmd.setEnabled(connected);
        setInputsEnabled(!connected);
        if (!connected) {
            resetLiveInputState();
        }
    }

    /** 全屏程序用 SS3（ESC O x），普通 shell 用 CSI（ESC [ x）发方向键 */
    private void sendArrow(final char dir) {
        invalidateLiveLine();
        if (mAnsi.isFullScreenMode()) {
            sendLive("\u001bO" + dir);
        } else {
            sendLive("\u001b[" + dir);
        }
    }

    /** 字符键输入：复用软键盘路径 */
    private void sendLiteral(String text) {
        trackLiveInput(text);
        sendLive(text);
    }

    /** 实时终端：文本/控制序列统一走这里，未连接时给出提示而不静默丢弃 */
    private void sendLive(String text) {
        if (!mCore.isConnected()) {
            return;
        }
        mCore.send(text);
    }

    /** 文本是否含换行（多行粘贴才需要括号粘贴包裹） */
    private static boolean hasNewline(String s) {
        if (s == null) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\n' || c == '\r') {
                return true;
            }
        }
        return false;
    }

    private void sendLiveBytes(byte[] raw) {
        if (!mCore.isConnected()) {
            return;
        }
        mCore.send(raw);
    }

    /** 悬浮发送键：实时模式下仅等价于回车，走统一去重入口避免软键盘回车重复执行 */
    private void sendCommand() {
        if (!mCore.isConnected()) {
            Toast.makeText(this, R.string.ssh_not_connected, Toast.LENGTH_SHORT).show();
            return;
        }
        mCmd.fireEnter();
    }

    /** 箭头键长按连续触发：每个键用独立 Runnable，松手只停自己，不多指互相打断 */
    private void attachRepeat(View view, final Runnable action) {
        final Runnable repeater = new Runnable() {
            @Override
            public void run() {
                action.run();
                mRepeatHandler.postDelayed(this, 90);
            }
        };
        view.setTag(repeater);
        view.setOnTouchListener((v, event) -> {
            switch (event.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    action.run();
                    mRepeatHandler.removeCallbacks(repeater);
                    mRepeatHandler.postDelayed(repeater, 400);
                    v.setPressed(true);
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    mRepeatHandler.removeCallbacks(repeater);
                    v.setPressed(false);
                    return true;
                default:
                    return true;
            }
        });
    }

    /** 程序化回填历史时临时摘掉 adapter，避免触发联想下拉预选框 */
    private void setCmdTextNoSuggest(String text) {
        mCmd.setAdapter(null);
        mCmd.setText(text);
        mCmd.setSelection(mCmd.getText().length());
        mCmd.setAdapter(mSuggestAdapter);
    }

    /** 光标跳到指定位置并重新聚焦输入框（按钮点击会抢焦点，不聚焦就看不到光标） */
    private void moveInputCursorTo(int pos) {
        if (!mCmd.isEnabled()) {
            return;
        }
        mCmd.setSelection(Math.max(0, Math.min(mCmd.length(), pos)));
        mCmd.requestFocus();
    }

    // ---------- 实时输入的命令/脚本前缀联想 ----------

    /** 只记录明确像命令的输入：已收录命令、绝对/相对路径脚本；避免把密码等交互输入存入历史 */
    private void recordLiveCommand(String cmd) {
        if (TextUtils.isEmpty(cmd) || mAnsi.isFullScreenMode()) {
            return;
        }
        int ws = cmd.length();
        for (int i = 0; i < cmd.length(); i++) {
            char ch = cmd.charAt(i);
            if (ch == ' ' || ch == '\t') {
                ws = i;
                break;
            }
        }
        String first = cmd.substring(0, ws);
        if (first.isEmpty()) {
            return;
        }
        boolean looksCommand = first.indexOf('/') >= 0 || first.startsWith(".")
                || first.startsWith("~");
        if (!looksCommand) {
            for (String s : mSuggestions) {
                if (s != null && (s.equalsIgnoreCase(first)
                        || s.regionMatches(true, 0, first + " ", 0, first.length() + 1))) {
                    looksCommand = true;
                    break;
                }
            }
        }
        if (looksCommand) {
            addHistory(cmd);
        }
    }

    /** 同步本地行镜像：只跟踪最后一个换行之后的内容，用于显示前缀候选 */
    private void trackLiveInput(String text) {
        if (text == null || text.isEmpty()) {
            return;
        }
        int lastNl = Math.max(text.lastIndexOf('\n'), text.lastIndexOf('\r'));
        if (lastNl >= 0) {
            // 含换行的粘贴/多行输入会执行命令，从最后一个换行后重新开始跟踪
            mLiveLine.setLength(0);
            mLiveLineTracked = true;
            if (lastNl + 1 < text.length()) {
                mLiveLine.append(text.substring(lastNl + 1));
            }
        } else if (mLiveLineTracked) {
            mLiveLine.append(text);
        }
        scheduleLiveSuggestions();
    }

    /** 联想条防抖刷新：停手 140ms 后才重建标签 */
    private void scheduleLiveSuggestions() {
        if (mSuggestPending) {
            return;
        }
        mSuggestPending = true;
        mHandler.postDelayed(mSuggestRunnable, SUGGEST_DEBOUNCE_MS);
    }

    private static void deleteLastCodePoint(StringBuilder sb) {
        if (sb.length() == 0) {
            return;
        }
        int end = sb.length();
        int cp = sb.codePointBefore(end);
        sb.delete(end - Character.charCount(cp), end);
    }

    /** 方向键/历史/Tab/Ctrl-C 等改变远端行后，本地前缀不再可靠 */
    private void invalidateLiveLine() {
        mLiveLine.setLength(0);
        mLiveLineTracked = false;
        cancelLiveSuggestions();
        hideLiveSuggestions();
    }

    /** 取消待执行的联想刷新（回车/控制键后不再弹联想） */
    private void cancelLiveSuggestions() {
        mHandler.removeCallbacks(mSuggestRunnable);
        mSuggestPending = false;
    }

    private void resetLiveInputState() {
        mLiveLine.setLength(0);
        mLiveLineTracked = true;
        cancelLiveSuggestions();
        hideLiveSuggestions();
    }

    private void hideLiveSuggestions() {
        cancelLiveSuggestions();
        if (mSuggestionBar != null) {
            mSuggestionBar.setVisibility(View.GONE);
        }
        if (mSuggestionList != null) {
            mSuggestionList.removeAllViews();
        }
    }

    /** 按当前本地行镜像过滤远端命令/脚本/历史候选，并渲染成可点击标签 */
    private void refreshLiveSuggestions() {
        if (mSuggestionBar == null || mCore == null) {
            return;
        }
        if (!mCore.isConnected() || !mLiveLineTracked || mAnsi.isFullScreenMode()) {
            hideLiveSuggestions();
            return;
        }
        String typed = mLiveLine.toString();
        if (typed.isEmpty() || typed.indexOf('\n') >= 0 || typed.indexOf('\r') >= 0) {
            hideLiveSuggestions();
            return;
        }
        List<String> matches = new ArrayList<>();
        for (String c : mSuggestions) {
            if (c == null) {
                continue;
            }
            if (c.length() > typed.length()
                    && c.regionMatches(true, 0, typed, 0, typed.length())) {
                if (!matches.contains(c)) {
                    matches.add(c);
                    if (matches.size() >= 24) {
                        break;
                    }
                }
            }
        }
        if (matches.isEmpty()) {
            hideLiveSuggestions();
            return;
        }
        float d = getResources().getDisplayMetrics().density;
        mSuggestionList.removeAllViews();
        int fg = getResources().getColor(R.color.ssh_key_text, getTheme());
        for (final String s : matches) {
            TextView chip = new TextView(this);
            chip.setText(s);
            chip.setSingleLine(true);
            chip.setEllipsize(TextUtils.TruncateAt.END);
            chip.setTypeface(Typeface.MONOSPACE);
            chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            chip.setTextColor(fg);
            chip.setBackgroundResource(R.drawable.bg_ssh_suggestion);
            chip.setPadding(Math.round(9 * d), Math.round(4 * d),
                    Math.round(9 * d), Math.round(4 * d));
            chip.setFocusable(false);
            chip.setClickable(true);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMarginEnd(Math.round(4 * d));
            chip.setLayoutParams(lp);
            chip.setOnClickListener(v -> applyLiveSuggestion(s));
            mSuggestionList.addView(chip);
        }
        mSuggestionBar.setVisibility(View.VISIBLE);
    }

    /** 点选候选：Ctrl-U 清空远端当前行后回填候选，简单命令补一个空格方便继续输入参数 */
    private void applyLiveSuggestion(String suggestion) {
        if (!mCore.isConnected()) {
            return;
        }
        String replacement = suggestion;
        if (!replacement.endsWith("/") && replacement.indexOf(' ') < 0
                && replacement.indexOf('\t') < 0) {
            replacement = replacement + " ";
        }
        sendLive("\u0015" + replacement);
        mLiveLine.setLength(0);
        mLiveLine.append(replacement);
        mLiveLineTracked = true;
        hideLiveSuggestions();
        focusTerminalInput();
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

    /**
     * 跟随终端视图：全屏程序（jtop/htop，整屏从顶部重绘）滚到顶部，
     * 普通 shell 输出滚到底部。裁剪尾部空行后普通输出滚底不会落到空白区。
     */
    private void followTerminal() {
        if (mAnsi.isFullScreenMode()) {
            mScroll.scrollTo(0, 0);
        } else {
            mScroll.fullScroll(View.FOCUS_DOWN);
        }
    }

    /** 滚动跟随（节流）：高频输出只置一次标志，绘制前统一滚到真实底部 */
    private void scheduleScrollBottom() {
        mFollowScrollPending = true;
        // 触发一次绘制：下一帧 renderRunner 会先把新内容写进 TextView，
        // 随后 OnPreDraw 在 layout 完成后执行 followTerminal，拿到真实高度。
        mScroll.invalidate();
    }

    /** 服务端输出：流式渲染，保留 ANSI 样式状态 */
    private void appendServerOutput(String text) {
        mAnsi.feed(text);
        trimOutput();
        scheduleScrollBottom();
    }

    /** 把攒下的服务端输出一次性喂给渲染器（每帧最多一次） */
    private void flushPendingOutput() {
        if (isFinishing() || isDestroyed()) {
            synchronized (mOutputLock) {
                mPendingOutput.setLength(0);
                mOutputFlushPosted = false;
            }
            return;
        }
        String data;
        synchronized (mOutputLock) {
            if (mPendingOutput.length() == 0) {
                mOutputFlushPosted = false;
                return;
            }
            data = mPendingOutput.toString();
            mPendingOutput.setLength(0);
            mOutputFlushPosted = false;
        }
        appendServerOutput(data);
    }

    /** 本地提示：另起一行并回到行首，避免接续服务端提示符造成错位 */
    private void appendOutput(String text) {
        mAnsi.beginStatusLine();
        mAnsi.resetStyle();
        mAnsi.feed(text);
        mAnsi.feed("\r\n");
        trimOutput();
        scheduleScrollBottom();
    }

    private void trimOutput() {
        // 网格渲染器自带滚动上限（MAX_ROWS），无需再裁剪 TextView 文本
    }

    private void changeFontSize(int delta) {
        int current = mCompactFontActive ? mCompactFontSize : mFontSize;
        int next = Math.max(5, Math.min(30, current + delta));
        if (mCompactFontActive) {
            // 全屏程序里 A-/A+ 只改当前显示，不改用户保存的字号
            mCompactFontSize = next;
        } else {
            mFontSize = next;
            prefs().edit().putInt("font_size", mFontSize).apply();
        }
        mFontSizeFloat = next;
        applyFontSize();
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
        mAnsi.setScreenRows(pty[1]);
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
            // 直接用 TextView 自己的 Paint 量宽度：它带着真实的 typeface/textSize/
            // letterSpacing，和最终绘制同一套参数。之前用新建的 Paint(MONOSPACE)
            // 测量，某些机型上与 TextView 实际字宽不一致，导致列数偏小、jtop 画不满屏。
            Paint p = mOutput.getPaint();
            float charW = p.measureText("M");
            // 全屏程序按含方块/中文符号的实际行高算行数，避免整屏内容超出可视区裁掉底部菜单
            float lineH = mAnsi.isFullScreenMode() ? mAnsi.lineHeight() : mOutput.getLineHeight();
            int w = mOutput.getWidth();
            // ScrollView 自身有 10dp 上下 padding，行数是「内容区」高度决定的；
            // 用整个 ScrollView 高度会多算两行，jtop 的底框就会落到可视区之外。
            int h = mScroll.getHeight() - mScroll.getPaddingTop() - mScroll.getPaddingBottom();
            if (charW <= 0 || lineH <= 0 || w <= 0 || h <= 0) {
                return new int[]{120, 40};
            }
            return new int[]{
                    Math.max(20, (int) (w / charW) - 1),
                    Math.max(5, (int) (h / lineH))};
        } catch (Exception e) {
            return new int[]{120, 40};
        }
    }

    private void applyFontSize() {
        int sp = mCompactFontActive ? mCompactFontSize : mFontSize;
        mOutput.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, sp);
        if (mAnsi != null) {
            mAnsi.invalidateLineHeight();
        }
        // 输入行比输出小一号，缩放时同步跟随
        if (mCmd != null) {
            mCmd.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, Math.max(8, sp - 1));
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

    /** 中间层级：常用键 */
    private static final int[] COMMON_KEYS = {
            R.id.key_enter,
            R.id.key_esc, R.id.key_tab, R.id.key_ctrlc,
            R.id.key_left, R.id.key_right, R.id.key_up, R.id.key_down,
            R.id.key_home, R.id.key_end,
            R.id.key_dot, R.id.key_slash, R.id.key_tilde, R.id.key_minus,
            R.id.key_pipe, R.id.key_quote
    };
    /** 最轻层级：显示/设置键 */
    private static final int[] QUIET_KEYS = {
            R.id.key_keyboard, R.id.key_font_minus, R.id.key_font_plus,
            R.id.key_theme, R.id.key_clear
    };

    private void applyTheme() {
        TerminalTheme t = THEMES[mThemeIndex];
        mScroll.setBackgroundColor(t.bg);
        mOutput.setTextColor(t.fg);
        // 终端与底部跟随主题，连接配置保持原色
        mCmdPanel.setBackgroundColor(t.bg);
        tintPanelText((ViewGroup) mCmdPanel, t.fg);
        styleControlButtons(t);
        Window w = getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(t.bg));
            w.setStatusBarColor(t.bg);
            w.setNavigationBarColor(t.bg);
            updateSystemBarIcons(t.bg);
        }
        // 默认前景/背景色供渲染器判定哪些格子需要着色；光标块用前景色（反色语义）
        mAnsi.setThemeColors(t.fg, t.bg);
        mAnsi.setCursorColor(t.fg);
        mAnsi.feed("");
        // 输入捕获框保持透明：输入内容由服务端 ECHO 渲染到输出区，本地不显示
        prefs().edit().putInt("theme", mThemeIndex).apply();
    }

    /** 面板文字跟随主题，按钮单独分层 */
    private void tintPanelText(ViewGroup panel, int fg) {
        for (int i = 0; i < panel.getChildCount(); i++) {
            View child = panel.getChildAt(i);
            if (child instanceof Button) {
                // 按钮由 styleControlButtons 单独配色，避免深底深字
                continue;
            }
            if (child instanceof TextView) {
                ((TextView) child).setTextColor(fg);
            } else if (child instanceof ViewGroup) {
                tintPanelText((ViewGroup) child, fg);
            }
        }
    }

    /** 系统栏图标随背景明暗切换 */
    private void updateSystemBarIcons(int bg) {
        int r = Color.red(bg), g = Color.green(bg), b = Color.blue(bg);
        boolean light = (r * 299 + g * 587 + b * 114) / 1000 > 128;
        View decor = getWindow().getDecorView();
        int flags = decor.getSystemUiVisibility();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags = light ? (flags | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR)
                          : (flags & ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            flags = light ? (flags | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR)
                          : (flags & ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        }
        decor.setSystemUiVisibility(flags);
    }

    /** 控件分三层：常用键中等底色，设置键弱化，主操作保持强调色 */
    private void styleControlButtons(TerminalTheme t) {
        int commonBg = blend(t.bg, t.fg, 0.16f);
        int quietBg = blend(t.bg, t.fg, 0.05f);
        int quietFg = withAlpha(t.fg, 0.62f);
        for (int id : COMMON_KEYS) {
            Button b = findViewById(id);
            b.setBackgroundTintList(ColorStateList.valueOf(commonBg));
            b.setTextColor(t.fg);
        }
        for (int id : QUIET_KEYS) {
            Button b = findViewById(id);
            b.setBackgroundTintList(ColorStateList.valueOf(quietBg));
            b.setTextColor(quietFg);
        }
    }

    private static int blend(int bg, int fg, float ratio) {
        int r = Math.round(Color.red(bg) * (1 - ratio) + Color.red(fg) * ratio);
        int g = Math.round(Color.green(bg) * (1 - ratio) + Color.green(fg) * ratio);
        int b = Math.round(Color.blue(bg) * (1 - ratio) + Color.blue(fg) * ratio);
        return Color.rgb(r, g, b);
    }

    private static int withAlpha(int color, float factor) {
        return Color.argb(Math.round(Color.alpha(color) * factor),
                Color.red(color), Color.green(color), Color.blue(color));
    }

    private void updateConnStatus() {
        String name = mConn == null ? getString(R.string.ssh_temp_connection) : mConn.label();
        String fp = mCore.getServerFingerprint();
        String fpSuffix = TextUtils.isEmpty(fp) ? ""
                : getString(R.string.ssh_fingerprint_suffix, fp.substring(0, Math.min(fp.length(), 24)));
        String endpointSuffix = "";
        if (mConn != null && !TextUtils.isEmpty(mConn.name)
                && !mConn.name.trim().isEmpty()) {
            endpointSuffix = " · " + mConn.displayName();
        }
        String hint;
        if (mConnecting) {
            hint = "  ·  " + getString(R.string.ssh_connecting);
        } else if (mCore.isConnected() && !mConnExpanded) {
            hint = "  ·  点击展开";
        } else {
            hint = "";
        }
        mConnStatus.setText(getString(R.string.ssh_conn_status, name,
                endpointSuffix + fpSuffix + hint));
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
            String raw = "";
            try {
                raw = mCore.execRemote("bash -lc 'compgen -c 2>/dev/null' | sort -u | head -600");
            } catch (Exception ignored) {
            }
            if (TextUtils.isEmpty(raw.trim())) {
                try {
                    // 兼容没有 bash / compgen 的远程主机，并纳入 ~/.local/bin 等脚本目录
                    raw = mCore.execRemote("for d in /bin /usr/bin /usr/local/bin "
                            + "\"$HOME/.local/bin\" \"$HOME/bin\"; do "
                            + "[ -d \"$d\" ] && ls -1 \"$d\"; done 2>/dev/null | sort -u | head -600");
                } catch (Exception ignored) {
                }
            }
            for (String line : raw.split("\\r?\\n")) {
                String s = line.trim();
                // 只剔除含空白/控制字符的异常行与 ls 目录标题
                if (s.isEmpty() || s.endsWith(":")) {
                    continue;
                }
                if (s.length() <= 40 && !s.matches(".*[\\p{Cntrl}\\s].*")) {
                    cmds.add(s);
                }
            }
            try {
                String histRaw = mCore.execRemote("tail -n 200 ~/.bash_history 2>/dev/null");
                if (TextUtils.isEmpty(histRaw.trim())) {
                    histRaw = mCore.execRemote("tail -n 200 ~/.ash_history 2>/dev/null");
                }
                if (TextUtils.isEmpty(histRaw.trim())) {
                    histRaw = mCore.execRemote("tail -n 200 ~/.sh_history 2>/dev/null");
                }
                for (String line : histRaw.split("\\r?\\n")) {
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
                // 命令候选/历史已在上面载入。这里不再往终端写提示：
                // 它是本地状态、并非服务端输出，切后台重建回来会再打一条，
                // 全屏 ncurses 程序（jtop/htop）运行时还会破坏画面。
            });
        }, "ssh-load-completions").start();
    }

    /** 联想基础候选，运行时与历史命令合并去重 */
    private static final String[] COMMON_COMMANDS = {
            "ls", "ls -l", "ls -la", "ll", "cd ..", "pwd", "cat", "tail -f", "head",
            "grep", "find", "chmod +x", "cp", "mv", "rm", "mkdir", "touch",
            "ps", "top", "df -h", "du -sh", "free -m", "uname -a", "whoami",
            "id", "date", "uptime", "clear", "history", "exit",
            "ifconfig", "ip addr", "ping", "ssh", "scp", "tar -xzvf", "unzip",
            "vim", "nano", "sudo", "systemctl status", "docker ps",
            "sh", "bash", "ash", "python3", "node", "git status", "git pull",
            "curl", "wget", "apk add", "sandbox enter", "hermes"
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
        if (mSuggestionBar != null) {
            refreshLiveSuggestions();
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

    /** 长按终端弹出复制/粘贴小菜单 */
    private void showTerminalMenu() {
        if (mMenuAnchor == null) {
            return;
        }
        // 锚点用可见坐标，不能叠加 scrollY，否则上滑后菜单跑出屏幕
        float density = getResources().getDisplayMetrics().density;
        int menuHeight = Math.round(120 * density);
        View parent = (View) mMenuAnchor.getParent();
        int terminalW = parent.getWidth();
        int terminalH = parent.getHeight();
        int x = Math.round(mTerminalDownX);
        int y = Math.round(mTerminalDownY);
        // 靠下时上移锚点，让菜单向上弹
        if (y + menuHeight > terminalH) {
            y = Math.max(0, terminalH - menuHeight);
        }
        x = Math.max(0, Math.min(x, Math.max(0, terminalW - 1)));
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) mMenuAnchor.getLayoutParams();
        lp.leftMargin = x;
        lp.topMargin = y;
        mMenuAnchor.setLayoutParams(lp);

        PopupMenu popup = new PopupMenu(this, mMenuAnchor);
        popup.getMenu().add(Menu.NONE, MENU_ITEM_COPY, 0, R.string.ssh_terminal_copy);
        popup.getMenu().add(Menu.NONE, MENU_ITEM_PASTE, 1, R.string.ssh_terminal_paste);
        popup.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == MENU_ITEM_COPY) {
                showCopyDialog();
            } else {
                pasteFromClipboard();
            }
            return true;
        });
        popup.show();
    }

    /** 粘贴：复用输入法提交路径 */
    private void pasteFromClipboard() {
        if (!mCore.isConnected()) {
            Toast.makeText(this, R.string.ssh_not_connected, Toast.LENGTH_SHORT).show();
            return;
        }
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        ClipData clip = cm == null ? null : cm.getPrimaryClip();
        CharSequence text = clip != null && clip.getItemCount() > 0
                ? clip.getItemAt(0).getText() : null;
        if (TextUtils.isEmpty(text)) {
            Toast.makeText(this, R.string.ssh_paste_empty, Toast.LENGTH_SHORT).show();
            return;
        }
        mCmd.paste(text.toString());
    }

    /**
     * 长按终端菜单选「复制」：基于当前网格生成静态纯文本快照，
     * 弹窗内可长按文本选中任意片段用系统菜单复制，也可一键复制全部。
     * 用静态快照而非直接让实时刷新的输出 TextView 可选中，避免新输出重绘把选区冲掉。
     */
    private void showCopyDialog() {
        final String text = mAnsi.snapshotText();
        if (TextUtils.isEmpty(text)) {
            Toast.makeText(this, R.string.ssh_copy_empty, Toast.LENGTH_SHORT).show();
            return;
        }
        TerminalTheme theme = THEMES[mThemeIndex];
        final float density = getResources().getDisplayMetrics().density;
        int pad = Math.round(10 * density);
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextIsSelectable(true);
        tv.setTypeface(Typeface.MONOSPACE);
        // 预览用小一号字：整屏输出塞进弹窗，12sp 显得拥挤
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        tv.setTextColor(theme.fg);
        tv.setBackgroundColor(theme.bg);
        tv.setPadding(pad, pad, pad, pad);

        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(false);
        sv.setBackgroundColor(theme.bg);
        sv.addView(tv, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        int maxH = Math.max(Math.round(180 * density),
                Math.round(getResources().getDisplayMetrics().heightPixels * 0.55f));
        sv.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, maxH));

        new AlertDialog.Builder(this)
                .setTitle(R.string.ssh_copy_title)
                .setView(sv)
                .setPositiveButton(R.string.ssh_copy_all, (d, w) -> copyToClipboard(text))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void copyToClipboard(String text) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("ssh terminal", text));
            Toast.makeText(this, R.string.ssh_copied, Toast.LENGTH_SHORT).show();
        }
    }

    /**
     * 流式 ANSI 渲染器（网格模型）：行×列单元 + 光标，与真实终端一致。
     * 服务端把超出 PTY 宽度的输入行视为多行，历史重绘用 CUU/CUD 按行跳转，
     * 线性缓冲无法表达这种移动；这里按网格逐格写入，TextView 逐行展示。
     * 跨数据块保持样式，并缓存被截断的半个转义序列。
     */
    private static final class AnsiRenderer {
        interface FullScreenListener {
            void onChanged(boolean fullScreen);
        }

        /** 终端查询应答（DSR/DA）：vi 会问光标位置，不答就一直等 */
        interface Reply {
            void send(String data);
        }

        private final TextView target;
        private final FullScreenListener listener;
        /** 终端查询应答通道 */
        private Reply reply;
        private final StringBuilder pending = new StringBuilder();
        /** 渲染完成后回调（用于触发跟随滚动，确保拿到最新内容高度） */
        private Runnable afterRender;

        void setAfterRender(Runnable r) {
            afterRender = r;
        }

        void setReply(Reply r) {
            reply = r;
        }

        /** 仅全屏程序回复终端查询，避免 shell 回显应答字符 */
        private void sendReply(String data) {
            if (fullScreenMode && reply != null) {
                reply.send(data);
            }
        }

        /** 滚动缓冲上限（行） */
        private static final int MAX_ROWS = 500;
        /** 样式打包：bit0-4 标志，bit5-13 背景调色板号，bit14-22 前景调色板号；256 = 默认色 */
        private static final int F_BOLD = 1, F_ITALIC = 2, F_UNDERLINE = 4, F_INVERSE = 8;
        /** 宽字符（中文等）占两格：第二格是渲染时需要跳过的续格 */
        private static final int F_CONT = 16;
        private static final int IDX_DEFAULT = 256;
        private static final int DEFAULT_PACKED = pack(IDX_DEFAULT, IDX_DEFAULT, 0);

        /** 新建样式数组：未写过的格子要填默认色，留 0 会被当成纯黑调色板 */
        private static int[] newRowStyle(int len) {
            int[] s = new int[len];
            Arrays.fill(s, DEFAULT_PACKED);
            return s;
        }

        private static final class Row {
            final StringBuilder text = new StringBuilder();
            int[] style = newRowStyle(16);
            /** 软换行标记：本行写满后由下一个可打印字符自然续到下一行（非显式 \r\n） */
            boolean softWrap = false;
            void ensure(int len) {
                if (text.length() < len) {
                    while (text.length() < len) {
                        text.append(' ');
                    }
                }
                if (style.length < text.length()) {
                    int[] n = newRowStyle(Math.max(text.length(), style.length * 2));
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

            boolean isBlank() {
                for (int k = 0; k < text.length(); k++) {
                    if (text.charAt(k) != ' ') {
                        return false;
                    }
                }
                return true;
            }

            /**
             * [from,to) 覆盖为空格（默认样式）。
             * 必须把行补到 to（通常是 cols），不能只覆盖已有长度：ncurses 全屏程序
             * （jtop/htop）先 ESC[2J/ESC[K 清行再逐列绘制，若行长度不扩到列宽，
             * 边框右半段就没有格子承载， jtop 表框会只画到屏幕一部分、右侧留白。
             */
            void blank(int from, int to) {
                ensure(to);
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

            /** 追加另一行内容与样式（用于重排时合并软换行链） */
            void append(Row other) {
                int base = text.length();
                text.append(other.text);
                ensure(text.length());
                for (int k = 0; k < other.text.length(); k++) {
                    style[base + k] = other.st(k);
                }
                softWrap = other.softWrap;
            }

            /** 截取 [from,to) 生成新行，样式随内容拷贝（重排时按新宽度切分） */
            Row slice(int from, int to) {
                Row r = new Row();
                to = Math.min(to, text.length());
                if (to > from) {
                    r.text.append(text, from, to);
                    r.ensure(r.text.length());
                    for (int k = from; k < to; k++) {
                        r.style[k - from] = st(k);
                    }
                }
                return r;
            }
        }

        private ArrayList<Row> lines = new ArrayList<>();
        /** alternate screen 切换前的主屏幕快照，退出 jtop/htop 时恢复，避免残留内容混叠 */
        private ArrayList<Row> savedMainLines;
        private int savedMainRow, savedMainCol;
        private boolean savedMainWrap, savedMainCursorVisible;
        private int savedMainScrollTop, savedMainScrollBottom;
        /** 渲染时复用，避免全屏程序高频重绘产生大量临时数组 */
        private final int[] renderRowStart = new int[MAX_ROWS];
        private final int[][] renderMaps = new int[MAX_ROWS][];
        /** 单格符号的水平缩放比例缓存：符号字体更宽，压回一格才不会折行 */
        private final Map<Character, Float> charScaleCache = new HashMap<>();
        /** 固定行高：符号字体会撑高每行导致底部溢出；span 按行复用 */
        private final FixedLineHeightSpan[] lineSpans = new FixedLineHeightSpan[MAX_ROWS];
        {
            for (int i = 0; i < MAX_ROWS; i++) {
                lineSpans[i] = new FixedLineHeightSpan();
            }
        }

        private static final class FixedLineHeightSpan implements LineHeightSpan {
            int ascent, descent;
            @Override
            public void chooseHeight(CharSequence text, int start, int end,
                    int spanstartv, int v, Paint.FontMetricsInt fm) {
                if (ascent == 0 && descent == 0) {
                    return;
                }
                fm.ascent = fm.top = ascent;
                fm.descent = fm.bottom = descent;
            }
        }

        /** 缓存含方块/中文符号时的实际行高与基线，字号变化时失效 */
        private int cachedLineH = -1;
        private int lineAscent, lineDescent;

        void invalidateLineHeight() {
            cachedLineH = -1;
        }

        /** 实测含方块/中文符号时的行高与基线，统一所有行，既不撑高也不裁字 */
        int lineHeight() {
            if (cachedLineH > 0) {
                return cachedLineH;
            }
            int h = Math.max(1, target.getLineHeight());
            lineAscent = -(h * 3 / 4);
            lineDescent = h + lineAscent;
            int w = target.getWidth();
            if (w > 0) {
                CharSequence sample = "M█▁▆├─│中";
                StaticLayout layout = new StaticLayout(sample, target.getPaint(), w,
                        Layout.Alignment.ALIGN_NORMAL, 1f, 0f, false);
                int lh = layout.getHeight();
                if (lh > 0) {
                    int baseline = layout.getLineBaseline(0);
                    h = lh;
                    lineAscent = -baseline;
                    lineDescent = lh - baseline;
                }
            }
            cachedLineH = h;
            return h;
        }
        private int cols = 80;
        private int curRow = 0;
        private int curCol = 0;
        private boolean wrapPending = false;

        private int fgIdx = -1;
        private int bgIdx = -1;
        private int flags = 0;
        /** 真彩色动态调色板：9 位色号 257..511 映射到完整 24 位 RGB */
        private final Map<Integer, Integer> extraColorIndex = new HashMap<>();
        private final List<Integer> extraColors = new ArrayList<>();

        private int defFg = 0xFF000000;
        private int defBg = 0xFFFFFFFF;
        private int cursorBg = 0xFF93A1A1;
        /** 光标是否显示（ESC[?25h/l） */
        private boolean cursorVisible = true;
        /** 光标块的底色/反色 span：闪烁时直接改色，不触发整屏重排 */
        private CursorBlockSpan cursorBgSpan;
        private CursorTextSpan cursorFgSpan;

        /** 可改色的光标底色 span（BackgroundColorSpan 没有 setter，这里自己实现） */
        private static final class CursorBlockSpan extends CharacterStyle {
            int bg;

            CursorBlockSpan(int bg) {
                this.bg = bg;
            }

            @Override
            public void updateDrawState(TextPaint p) {
                p.bgColor = bg;
            }
        }

        /** 可改色的光标前景 span：把光标处字符反色成终端背景色，否则末字符会被盖住 */
        private static final class CursorTextSpan extends CharacterStyle {
            int fg;

            CursorTextSpan(int fg) {
                this.fg = fg;
            }

            @Override
            public void updateDrawState(TextPaint p) {
                p.setColor(fg);
            }
        }

        private int savedRow = -1;
        private int savedCol = -1;

        /** 滚动区域（DECSTBM CSI r）：vi/vim 分屏、less/man 靠它圈定窗口范围 */
        private int scrollTop = 0;
        private int scrollBottom = -1;
        /** 自动换行（DECAWM ?7h/l）：关掉后行尾字符覆盖最后一格，不换行 */
        private boolean autoWrap = true;
        /** 光标形状：0=方块 1=下划线 2=竖线（DECSCUSR / xterm 的 CSI Ps q） */
        private int cursorShape = 0;
        /** 括号粘贴模式（?2004h）：远端开启后粘贴文本要带 ESC[200~…ESC[201~ */
        private boolean bracketedPaste = false;
        /** 同步输出模式（CSI ?2026h）：期间攒住重绘，结束时一次刷新，避免整屏闪动 */
        private boolean syncOutput = false;
        private boolean blinkOn = true;
        private boolean blinkRunning;
        private long lastActivityMs;
        private static final long BLINK_INTERVAL_MS = 530L;
        private static final long BLINK_IDLE_MS = 1800L;
        private final Runnable blinkRunnable = new Runnable() {
            @Override
            public void run() {
                if (!blinkRunning) {
                    return;
                }
                if (SystemClock.uptimeMillis() - lastActivityMs > BLINK_IDLE_MS) {
                    // 空闲下来就停掉闪烁（光标常亮），不再周期性整屏重绘
                    blinkRunning = false;
                    blinkOn = true;
                    applyBlink();
                    return;
                }
                blinkOn = !blinkOn;
                applyBlink();
                target.postDelayed(this, BLINK_INTERVAL_MS);
            }
        };
        /** 同步输出兜底：只有开始标记时最多冻结 100ms */
        private final Runnable syncRelease = () -> {
            if (syncOutput) {
                syncOutput = false;
                scheduleRender();
            }
        };

        // 字符集状态：ncurses（jtop/htop 等）用 ESC(B 切回 ASCII、ESC)0 切到 DEC 线描集，
        // 再用 SO(0x0E)/SI(0x0F) 在 G1/G0 间切换。不跟踪就会把 B/0 当可见字符、把 q 显示成字母。
        private char g0Charset = 'B';
        private char g1Charset = 'B';
        private boolean useG1 = false;

        // jtop/htop 等全屏程序会进入 alternate screen（CSI ?1049h/?47h），
        // 内容从顶部整屏重绘。这类程序要滚到顶部而不是底部，否则上半部分被顶掉。
        private boolean fullScreenMode = false;
        /** PTY 行数：全屏模式下渲染补足到整屏，底部信息才会贴在可视区底边 */
        private int screenRows = 0;
        boolean isFullScreenMode() {
            return fullScreenMode;
        }

        void setScreenRows(int rows) {
            screenRows = rows;
            target.post(renderRunner);
        }

        /**
         * 渲染节流：ncurses（jtop/htop）全屏刷新一帧会被拆成几十个 TCP 包，
         * 每包都全量重建 500 行文本+span 造成卡顿。用消息队列去重，
         * 同一时刻只保留一个待执行的 render，网格始终先吃完全部数据再画一次。
         */
        private final Runnable renderRunner = this::render;

        AnsiRenderer(TextView target, FullScreenListener listener) {
            this.target = target;
            this.listener = listener;
            lines.add(new Row());
        }

        private void scheduleRender() {
            // 同步输出模式（CSI ?2026h）期间攒住重绘，收到 ?2026l 再一次性刷新
            if (syncOutput) {
                return;
            }
            target.removeCallbacks(renderRunner);
            target.post(renderRunner);
        }

        /** 有输入/输出时唤醒光标闪烁；空闲自动停 */
        private void noteActivity() {
            lastActivityMs = SystemClock.uptimeMillis();
            if (!blinkRunning) {
                blinkRunning = true;
                blinkOn = true;
                applyBlink();
                target.removeCallbacks(blinkRunnable);
                target.postDelayed(blinkRunnable, BLINK_INTERVAL_MS);
            }
        }

        /** 切换光标闪烁：只改光标 span 颜色并 invalidate，不重建整段文本 */
        private void applyBlink() {
            if (cursorBgSpan == null || cursorFgSpan == null) {
                return;
            }
            Object cur = target.getText();
            if (!(cur instanceof Spannable)) {
                return;
            }
            Spannable s = (Spannable) cur;
            if (s.getSpanStart(cursorBgSpan) < 0) {
                return; // span 已随新一轮渲染失效
            }
            cursorBgSpan.bg = blinkOn ? cursorBg : defBg;
            cursorFgSpan.fg = blinkOn ? defBg : defFg;
            target.invalidate();
        }

        /** 释放闪烁定时器（Activity 销毁时调用） */
        void release() {
            blinkRunning = false;
            target.removeCallbacks(blinkRunnable);
            target.removeCallbacks(renderRunner);
        }

        private static int pack(int fg, int bg, int flg) {
            int f = fg < 0 ? IDX_DEFAULT : (fg & 511);
            int b = bg < 0 ? IDX_DEFAULT : (bg & 511);
            return (f << 14) | (b << 5) | (flg & 31);
        }

        private int pack() {
            return pack(fgIdx, bgIdx, flags);
        }

        /**
         * PTY 列数变化（字号缩放/屏幕旋转）时同步网格宽度并重排历史内容：
         * 软换行（写满自动续行）的逻辑行按新宽度重新折行，硬换行（\r\n）保持不动，
         * 光标随内容平移。全屏程序（jtop/htop）自绘整屏会立即重画，跳过重排避免干扰。
         */
        void setCols(int c) {
            c = Math.max(20, c);
            if (c == cols) {
                return;
            }
            cols = c;
            if (curCol > cols - 1) {
                curCol = cols - 1;
            }
            if (!fullScreenMode) {
                reflow();
                scheduleRender();
            } else {
                // 全屏程序自绘整屏，跳过重排，但旧行不得宽于新列宽以免折行
                for (Row r : lines) {
                    if (r.text.length() > cols) {
                        r.text.setLength(cols);
                    }
                }
                scheduleRender();
            }
        }

        /**
         * 列宽变化后的历史重排：
         * 1) 相邻的软换行行合并成逻辑行（硬换行 \r\n 是边界，不动）；
         * 2) 逻辑行按新列宽重新折行，软换行标记同步更新；
         * 3) 光标按它在逻辑行内的字符偏移平移到新位置。
         * 样式（颜色/粗体等）随格子一起搬移，历史内容缩放后不乱版。
         */
        private void reflow() {
            int n = lines.size();
            ArrayList<Row> logical = new ArrayList<>(n);
            int cursorLine = -1;
            int cursorOffset = 0;
            int i = 0;
            while (i < n) {
                // 找到本逻辑行的最后一行：软换行链的结尾
                int end = i;
                while (end < n - 1 && lines.get(end).softWrap) {
                    end++;
                }
                if (curRow >= i && curRow <= end) {
                    // 记录光标所在逻辑行及其字符偏移（重排后据此平移）
                    cursorLine = logical.size();
                    for (int k = i; k < curRow; k++) {
                        cursorOffset += lines.get(k).text.length();
                    }
                    cursorOffset += Math.min(curCol, lines.get(curRow).text.length());
                }
                if (end == i) {
                    logical.add(lines.get(i));
                } else {
                    Row merged = new Row();
                    for (int k = i; k <= end; k++) {
                        merged.append(lines.get(k));
                    }
                    logical.add(merged);
                }
                i = end + 1;
            }

            ArrayList<Row> reflowed = new ArrayList<>(n);
            int newCursorRow = 0;
            int newCursorCol = 0;
            boolean cursorAtWrap = false;
            for (int li = 0; li < logical.size(); li++) {
                Row l = logical.get(li);
                int startRow = reflowed.size();
                int len = l.text.length();
                if (len <= cols) {
                    l.softWrap = false;
                    reflowed.add(l);
                } else {
                    int off = 0;
                    while (off < len) {
                        int end = Math.min(off + cols, len);
                        Row part = l.slice(off, end);
                        part.softWrap = end < len;
                        reflowed.add(part);
                        off = end;
                    }
                }
                if (li == cursorLine) {
                    // 光标落位：在重排后的行序列中按偏移找回行/列
                    int acc = 0;
                    for (int r = startRow; r < reflowed.size(); r++) {
                        int rowLen = reflowed.get(r).text.length();
                        if (cursorOffset <= acc + rowLen) {
                            newCursorRow = r;
                            if (cursorOffset == acc + rowLen) {
                                // 恰在行尾：满列时恢复延迟换行语义，否则停在本行末
                                if (rowLen >= cols) {
                                    newCursorCol = cols - 1;
                                    cursorAtWrap = true;
                                } else {
                                    newCursorCol = rowLen;
                                }
                            } else {
                                newCursorCol = cursorOffset - acc;
                            }
                            break;
                        }
                        acc += rowLen;
                    }
                }
            }
            lines = reflowed;
            curRow = Math.min(newCursorRow, Math.max(0, lines.size() - 1));
            curCol = Math.max(0, Math.min(newCursorCol, cols - 1));
            // 满行行尾的延迟换行状态要保留，否则继续输入会覆盖最后一个字符而不换行
            wrapPending = cursorAtWrap;
            trimOverflow();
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

        /** 本地状态行起点：当前行有内容就换行，否则回到行首 */
        void beginStatusLine() {
            Row r = lines.get(Math.min(curRow, lines.size() - 1));
            if (curCol > 0 || r.text.length() > 0) {
                feed("\r\n");
            } else {
                curCol = 0;
            }
        }

        /** 外部清空输出时整体复位（网格与光标全部清掉） */
        void resetCursor() {
            lines.clear();
            lines.add(new Row());
            curRow = 0;
            curCol = 0;
            wrapPending = false;
            pending.setLength(0);
            cursorBgSpan = null;
            cursorFgSpan = null;
            cursorVisible = true;
            savedMainLines = null;
            target.setText("", TextView.BufferType.SPANNABLE);
        }

        /** 进入 alternate screen：存下主屏幕，另起一块干净网格给全屏程序 */
        private void saveMainScreen() {
            savedMainLines = new ArrayList<>(lines);
            savedMainRow = curRow;
            savedMainCol = curCol;
            savedMainWrap = wrapPending;
            savedMainCursorVisible = cursorVisible;
            savedMainScrollTop = scrollTop;
            savedMainScrollBottom = scrollBottom;
            lines.clear();
            lines.add(new Row());
            curRow = 0;
            curCol = 0;
            wrapPending = false;
            scrollTop = 0;
            scrollBottom = -1;
        }

        /** 退出 alternate screen：恢复主屏幕，避免全屏画面与后续 shell 输出混在一起 */
        private void restoreMainScreen() {
            if (savedMainLines != null) {
                lines = savedMainLines;
                savedMainLines = null;
                curRow = savedMainRow;
                curCol = savedMainCol;
                wrapPending = savedMainWrap;
                cursorVisible = savedMainCursorVisible;
                scrollTop = savedMainScrollTop;
                scrollBottom = savedMainScrollBottom;
            } else {
                lines.clear();
                lines.add(new Row());
                curRow = 0;
                curCol = 0;
                wrapPending = false;
                scrollTop = 0;
                scrollBottom = -1;
            }
        }

        /** 滚动区域顶行 */
        private int regionTop() {
            int last = Math.max(0, lines.size() - 1);
            return Math.max(0, Math.min(scrollTop, last));
        }

        /** 滚动区域底行（含）。未设置时取屏幕底边 */
        private int regionBottom() {
            int last = (fullScreenMode && screenRows > 0) ? screenRows - 1 : lines.size() - 1;
            int b = (scrollBottom < 0) ? last : Math.min(scrollBottom, last);
            if (b < regionTop()) {
                b = regionTop();
            }
            return b;
        }

        /** 区域内向上滚动 n 行 */
        private void scrollRegionUp(int n) {
            int top = regionTop();
            int bottom = regionBottom();
            if (bottom <= top || n <= 0) {
                return;
            }
            n = Math.min(n, bottom - top + 1);
            ensureRow(bottom);
            for (int k = 0; k < n; k++) {
                lines.remove(top);
                lines.add(bottom, new Row());
            }
            if (curRow >= top && curRow <= bottom) {
                curRow = Math.max(top, curRow - n);
            }
        }

        /** 区域内向下滚动 n 行 */
        private void scrollRegionDown(int n) {
            int top = regionTop();
            int bottom = regionBottom();
            if (bottom <= top || n <= 0) {
                return;
            }
            n = Math.min(n, bottom - top + 1);
            ensureRow(bottom);
            for (int k = 0; k < n; k++) {
                lines.remove(bottom);
                lines.add(top, new Row());
            }
            if (curRow >= top && curRow <= bottom) {
                curRow = Math.min(bottom, curRow + n);
            }
        }

        /** 光标形状：3/4 下划线，5/6 竖线，其余方块 */
        private void setCursorShape(int ps) {
            if (ps == 3 || ps == 4) {
                cursorShape = 1;
            } else if (ps == 5 || ps == 6) {
                cursorShape = 2;
            } else {
                cursorShape = 0;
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

        /** 纯文本快照：每行去掉右侧补位空格、去掉尾部空行，供长按复制/选择 */
        String snapshotText() {
            int rows = lines.size();
            while (rows > 0 && lines.get(rows - 1).isBlank()) {
                rows--;
            }
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < rows; i++) {
                Row r = lines.get(i);
                int len = r.text.length();
                while (len > 0 && r.text.charAt(len - 1) == ' ') {
                    len--;
                }
                if (i > 0) {
                    out.append('\n');
                }
                for (int k = 0; k < len; k++) {
                    if ((r.st(k) & F_CONT) == 0) {
                        out.append(r.text.charAt(k));
                    }
                }
            }
            return out.toString();
        }

        void feed(String chunk) {
            String data = pending.length() == 0 ? chunk : pending + chunk;
            pending.setLength(0);
            noteActivity();
            int i = 0;
            int n = data.length();
            while (i < n) {
                char c = data.charAt(i);
                if (c == 0x1B) {
                    int next = handleEscape(data, i);
                    if (next < 0) {
                        // 转义序列被数据块截断，留到下次
                        pending.append(data, i, n);
                        scheduleRender();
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
                    // 全屏程序在屏幕底边换行应滚屏，撑高网格会让整屏错一行
                    if (fullScreenMode && regionBottom() > regionTop()
                            && curRow >= regionBottom()) {
                        scrollRegionUp(1);
                    } else {
                        curRow++;
                        ensureRow(curRow);
                        trimOverflow();
                    }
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
                } else if (c == 0x0E) {
                    // SO：启用 G1 字符集（DEC 线描集）
                    useG1 = true;
                    i++;
                } else if (c == 0x0F) {
                    // SI：切回 G0（ASCII）
                    useG1 = false;
                    i++;
                } else if (c >= ' ') {
                    char active = useG1 ? g1Charset : g0Charset;
                    putChar(active == '0' ? decSpecial(c) : c);
                    i++;
                } else {
                    // 其余控制字符（BEL、SO/SI 等）忽略
                    i++;
                }
            }
            scheduleRender();
        }

        /**
         * DEC 特殊图形/线描字符集（VT100）映射。ncurses 在 G1 设为 '0' 后用
         * q=横线、x=竖线、l/k/m/j=四角 等画表格，不映射就会显示成 qqq、xxx。
         */
        private static char decSpecial(char c) {
            switch (c) {
                case 'q': return '\u2500'; // ─ 水平线
                case 'x': return '\u2502'; // │ 垂直线
                case 'l': return '\u250C'; // ┌ 左上
                case 'k': return '\u2510'; // ┐ 右上
                case 'm': return '\u2514'; // └ 左下
                case 'j': return '\u2518'; // ┘ 右下
                case 't': return '\u251C'; // ├ 左叉
                case 'u': return '\u2524'; // ┤ 右叉
                case 'v': return '\u2534'; // ┴ 下叉
                case 'w': return '\u252C'; // ┬ 上叉
                case 'n': return '\u253C'; // ┼ 交叉
                case 'a': return '\u2592'; // ▒ 棋盘格
                case 'f': return '\u00B0'; // ° 度
                case 'g': return '\u00B1'; // ±
                case 'h': return '\u2424'; // ␤ 换行符
                case 'i': return '\u240B'; // ␋
                case 'b': return '\u2409'; // ␉ 制表符
                case 'c': return '\u240C'; // ␌ 换页符
                case 'd': return '\u240D'; // ␍ 回车符
                case 'e': return '\u240A'; // ␊ 换行符
                case 'z': return '\u2265'; // ≥
                case 'y': return '\u2264'; // ≤
                case '{': return '\u03C0'; // π
                case '|': return '\u2260'; // ≠
                case '}': return '\u00A3'; // £
                case '~': return '\u00B7'; // ·
                case '_': return '\u00A0'; // 空格
                default: return c;
            }
        }

        /** 东亚全角字符在等宽字体里占两列；按一列排版会让 jtop/中文输出整行右移错列 */
        private static boolean isWideChar(char c) {
            return (c >= 0x1100 && c <= 0x115F)
                    || c == 0x2329 || c == 0x232A
                    || (c >= 0x2E80 && c <= 0xA4CF && c != 0x303F)
                    || (c >= 0xAC00 && c <= 0xD7A3)
                    || (c >= 0xF900 && c <= 0xFAFF)
                    || (c >= 0xFE10 && c <= 0xFE19)
                    || (c >= 0xFE30 && c <= 0xFE6F)
                    || (c >= 0xFF00 && c <= 0xFF60)
                    || (c >= 0xFFE0 && c <= 0xFFE6);
        }

        private void putChar(char c) {
            if (wrapPending) {
                // 满行后延迟换行：下一个可打印字符落到新行首。
                // 这是「软换行」——与显式 \r\n 不同，字号缩放重排时按逻辑行重新折行
                wrapPending = false;
                lines.get(curRow).softWrap = true;
                curCol = 0;
                curRow++;
                ensureRow(curRow);
                trimOverflow();
            }
            ensureRow(curRow);
            boolean wide = isWideChar(c);
            if (wide && curCol + 1 >= cols) {
                if (!autoWrap) {
                    // 关闭自动换行时行尾放不下宽字符，直接丢弃，避免跨行撕裂
                    return;
                }
                // 行尾剩余不足两格，宽字符整体挪到下一行，避免跨行撕裂
                lines.get(curRow).softWrap = true;
                curCol = 0;
                curRow++;
                ensureRow(curRow);
                trimOverflow();
            }
            Row r = lines.get(curRow);
            int s = pack();
            r.set(curCol, c, s);
            if (wide) {
                r.set(curCol + 1, ' ', s | F_CONT);
                curCol += 2;
            } else {
                curCol += 1;
            }
            if (curCol >= cols) {
                curCol = cols - 1;
                // 关闭自动换行（vim 用 CSI ?7l）时，行尾字符覆盖最后一格、光标停在原地
                if (autoWrap) {
                    wrapPending = true;
                }
            }
        }

        /** 单格字符相对 ASCII 的压缩比例，只测一次并缓存（同字体下与字号无关） */
        private float charScale(Paint paint, char c, float baseW) {
            Float cached = charScaleCache.get(c);
            if (cached != null) {
                return cached;
            }
            float w = paint.measureText(String.valueOf(c));
            float s = (w > baseW * 1.04f && w > 0) ? baseW / w : 1f;
            charScaleCache.put(c, s);
            return s;
        }

        /** 一次性 setText 写入，避免多次文本变更导致闪动或排版不更新 */
        private void render() {
            int rows = renderRows();
            // 全屏程序以整屏为界：超出屏幕高度时卷掉顶部旧行，避免一直渲染旧内容
            if (fullScreenMode && screenRows > 0) {
                int limit = Math.min(screenRows, MAX_ROWS);
                while (lines.size() > limit) {
                    lines.remove(0);
                    curRow--;
                }
                if (curRow < 0) curRow = 0;
            }
            while (lines.size() < rows) {
                lines.add(new Row());
            }

            SpannableStringBuilder out = new SpannableStringBuilder();
            Paint paint = target.getPaint();
            float baseW = paint.measureText("M");
            int lineH = fullScreenMode ? lineHeight() : 0;

            // 先定位光标单元格：空行/行尾也要有格子承载光标，
            // 否则 vi 在空行或行尾完全看不到光标位置
            int curLine = -1, curCell = -1;
            float curCellScale = 1f;
            if (cursorVisible && curRow >= 0 && curRow < rows
                    && curRow < lines.size()) {
                Row cr = lines.get(curRow);
                int need = Math.min(cols, curCol + 1);
                if (cr.text.length() < need) {
                    cr.ensure(need);
                }
                int clen = Math.min(cr.text.length(), cols);
                int col = Math.min(curCol, clen);
                if (col < clen && (cr.st(col) & F_CONT) != 0) {
                    col--; // 光标落在宽字符续格：退回宽字符本身
                }
                if (col >= clen && col > 0) {
                    col--;
                }
                if (col >= 0 && col < clen) {
                    curLine = curRow;
                    curCell = col;
                }
            }

            for (int i = 0; i < rows; i++) {
                if (i > 0) {
                    out.append('\n');
                }
                int base = out.length();
                renderRowStart[i] = base;
                Row r = lines.get(i);
                int len = Math.min(r.text.length(), cols);
                int[] map = renderMaps[i];
                if (map == null || map.length < len + 1) {
                    map = renderMaps[i] = new int[len + 1];
                }
                for (int col = 0; col < len; col++) {
                    map[col] = out.length() - base;
                    // 宽字符已自带两格宽度，跳过它的续格空格，列与显示宽度才能对齐
                    if ((r.st(col) & F_CONT) == 0) {
                        char c = r.text.charAt(col);
                        int at = out.length();
                        out.append(c);
                        // 把回退变宽的方块/线描符号压回一格，避免整行超宽触发自动折行
                        float scale = (baseW > 0 && !isWideChar(c)) ? charScale(paint, c, baseW) : 1f;
                        if (i == curLine && col == curCell) {
                            // 光标格改由光标装饰 span 绘制，缩放交给它处理，避免宽度算两次
                            curCellScale = scale;
                        } else if (scale < 0.98f) {
                            out.setSpan(new ScaleXSpan(scale), at, at + 1,
                                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        }
                    }
                }
                map[len] = out.length() - base;
                if (lineH > 0 && out.length() > base) {
                    FixedLineHeightSpan ls = lineSpans[i];
                    ls.ascent = lineAscent;
                    ls.descent = lineDescent;
                    out.setSpan(ls, base, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
            }
            for (int i = 0; i < rows; i++) {
                Row r = lines.get(i);
                int base = renderRowStart[i];
                int[] map = renderMaps[i];
                int len = Math.min(r.text.length(), cols);
                int col = 0;
                while (col < len) {
                    int s = r.st(col);
                    int j = col + 1;
                    while (j < len && r.st(j) == s) {
                        j++;
                    }
                    if (s != DEFAULT_PACKED) {
                        int from = base + map[col];
                        int to = base + map[j];
                        if (to > from) {
                            applyStyle(out, from, to, s);
                        }
                    }
                    col = j;
                }
            }
            // 隐藏时不画；行尾高亮末字符，不插空格以免后续行 span 错位。
            // 光标块底色等于默认文字前景色，因此必须把该字符前景反色成终端背景色，
            // 否则同色叠加会把光标下的最后一个字符完全盖住。
            if (curLine >= 0) {
                Row r = lines.get(curLine);
                int len = Math.min(r.text.length(), cols);
                int[] map = renderMaps[curLine];
                int curPos = renderRowStart[curLine] + map[curCell];
                if (curPos < renderRowStart[curLine] + map[len]) {
                    if (cursorShape == 0) {
                        // 方块光标：整格反色
                        cursorBgSpan = new CursorBlockSpan(blinkOn ? cursorBg : defBg);
                        cursorFgSpan = new CursorTextSpan(blinkOn ? defBg : defFg);
                        out.setSpan(cursorBgSpan, curPos, curPos + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        out.setSpan(cursorFgSpan, curPos, curPos + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    } else {
                        // 下划线/竖线光标：字符照常显示，只在格内补光标形状
                        int thickness = Math.max(2, Math.round(paint.getTextSize() * 0.1f));
                        out.setSpan(new CursorDecorationSpan(cursorShape, cursorBg, thickness,
                                        curCellScale),
                                curPos, curPos + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    }
                } else {
                    cursorBgSpan = null;
                    cursorFgSpan = null;
                }
            } else {
                cursorBgSpan = null;
                cursorFgSpan = null;
            }
            target.setText(out, TextView.BufferType.SPANNABLE);
            if (afterRender != null) {
                afterRender.run();
            }
        }

        /** 光标形状装饰：套在字符上，字符自己画，宽度按缩放比例折算保持对齐 */
        private static final class CursorDecorationSpan extends ReplacementSpan {
            private final int mode;          // 1=下划线 2=竖线
            private final int color;
            private final int thickness;
            private final float scale;
            private final Paint fill = new Paint();

            CursorDecorationSpan(int mode, int color, int thickness, float scale) {
                this.mode = mode;
                this.color = color;
                this.thickness = thickness;
                this.scale = (scale > 0.05f && scale < 1f) ? scale : 1f;
                fill.setColor(color);
                fill.setStyle(Paint.Style.FILL);
            }

            @Override
            public int getSize(Paint p, CharSequence t, int start, int end,
                    Paint.FontMetricsInt fm) {
                int w = Math.round(p.measureText(t, start, end) * scale);
                if (fm != null) {
                    Paint.FontMetricsInt src = p.getFontMetricsInt();
                    fm.ascent = src.ascent;
                    fm.descent = src.descent;
                    fm.top = src.top;
                    fm.bottom = src.bottom;
                }
                return w;
            }

            @Override
            public void draw(Canvas canvas, CharSequence t, int start, int end, float x,
                    int top, int y, int bottom, Paint p) {
                canvas.save();
                if (scale != 1f) {
                    canvas.scale(scale, 1f, x, y);
                }
                canvas.drawText(t, start, end, x, y, p);
                canvas.restore();
                float w = p.measureText(t, start, end) * scale;
                if (mode == 1) {
                    // 下划线：贴在格底
                    canvas.drawRect(x, bottom - thickness, x + w, bottom, fill);
                } else {
                    // 竖线：贴在格左
                    canvas.drawRect(x, top, x + thickness, bottom, fill);
                }
            }
        }

        /** 远端是否开启了括号粘贴模式 */
        boolean isBracketedPaste() {
            return bracketedPaste;
        }

        /** 渲染行数：去掉尾部空行，但至少显示到光标行 */
        private int renderRows() {
            if (fullScreenMode && screenRows > 0) {
                // 全屏程序补足到整屏，避免底部内容上移
                return Math.min(screenRows, MAX_ROWS);
            }
            int rows = lines.size();
            while (rows > 0 && lines.get(rows - 1).isBlank()) {
                rows--;
            }
            rows = Math.max(rows, Math.min(curRow + 1, lines.size()));
            return Math.max(rows, 1);
        }

        private void applyStyle(Spannable out, int start, int end, int packed) {
            boolean bold = (packed & F_BOLD) != 0;
            boolean italic = (packed & F_ITALIC) != 0;
            boolean underline = (packed & F_UNDERLINE) != 0;
            boolean inverse = (packed & F_INVERSE) != 0;
            int fgN = (packed >> 14) & 511;
            int bgN = (packed >> 5) & 511;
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
            } else if (kind == 'c') {
                // ESC c：主设备属性查询，回一个最小实现让 vi 继续
                sendReply("\u001b[?1;2c");
                return i + 2;
            } else if (kind == '(' || kind == ')' || kind == '*' || kind == '+') {
                // 字符集指定 ESC ( X / ESC ) X（G0/G1），是三字节序列：
                // 必须连第三个字节一起吞掉，否则 B/0 会作为可见字符漏到屏幕上。
                // 若第三个字节不在本块内，留给下次拼接后再解析。
                if (i + 2 >= n) {
                    return -1;
                }
                char charset = data.charAt(i + 2);
                if (kind == '(' || kind == '*') {
                    g0Charset = charset;
                } else {
                    g1Charset = charset;
                }
                return i + 3;
            }
            // 其余两字节 ESC 序列（如 ESC= / ESC> 等）直接吞掉两个字节
            return i + 2;
        }

        /** CSI 最终字节分发：颜色、光标定位/移动、行编辑 */
        private void applyCsi(String data, int start, int end, char finalChar) {
            // '?' 开头的私有模式序列（?25l 隐藏光标、?2004h 括号粘贴、?7l 关闭自动换行等）
            if (start < end && data.charAt(start) == '?') {
                // 私有模式：去掉前导 '?' 再比较，避免 "?250" 之类被误判成 "?25"
                String modes = data.substring(start + 1, end);
                if (modes.equals("25")) {
                    // ?25l/h：光标显隐。vim 重绘整屏时隐藏光标、定位完成后才显示
                    cursorVisible = finalChar == 'h';
                } else if (modes.equals("7")) {
                    // ?7l/h：自动换行开关，关掉后行尾字符覆盖最后一格、光标不动
                    autoWrap = finalChar == 'h';
                    if (!autoWrap) {
                        wrapPending = false;
                    }
                } else if (modes.equals("2004")) {
                    // ?2004h/l：括号粘贴模式
                    bracketedPaste = finalChar == 'h';
                } else if (modes.equals("2026")) {
                    // ?2026h/l：同步输出。期间不重绘，结束时一次刷新，避免整屏闪动
                    target.removeCallbacks(syncRelease);
                    if (finalChar == 'h') {
                        syncOutput = true;
                        target.postDelayed(syncRelease, 100);
                    } else {
                        syncOutput = false;
                        scheduleRender();
                    }
                } else if (modes.equals("1049") || modes.equals("1047")
                        || modes.equals("47")) {
                    boolean next = finalChar == 'h';
                    if (next != fullScreenMode) {
                        fullScreenMode = next;
                        if (next) {
                            saveMainScreen();
                        } else {
                            restoreMainScreen();
                        }
                        if (listener != null) {
                            listener.onChanged(next);
                        }
                    }
                }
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
                    // 相对下移：目标行超出当前网格时要扩展，否则 ncurses 全屏重绘
                    // （先 ESC[2J 清屏只剩 1 行，再逐行定位）会被钳在第 0 行。
                    curRow = Math.min(MAX_ROWS - 1, curRow + Math.max(1, p0));
                    ensureRow(curRow);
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
                    curRow = Math.min(MAX_ROWS - 1, curRow + Math.max(1, p0));
                    ensureRow(curRow);
                    curCol = 0;
                    wrapPending = false;
                    break;
                case 'F':
                    curRow = Math.max(0, curRow - Math.max(1, p0));
                    curCol = 0;
                    wrapPending = false;
                    break;
                case 'G':
                case '`':
                    curCol = Math.min(Math.max(0, Math.max(1, p0) - 1), cols - 1);
                    wrapPending = false;
                    break;
                case 'd':
                    // VPA：绝对行定位（1 基）。清屏后网格只剩 1 行，必须扩展，
                    // 否则 jtop/htop 按行号重绘时全被钳到第 0 行。
                    curRow = Math.min(MAX_ROWS - 1, Math.max(0, Math.max(1, p0) - 1));
                    ensureRow(curRow);
                    wrapPending = false;
                    break;
                case 'H':
                case 'f': {
                    // 光标到指定行列（1 基）。同理：目标行超出当前网格时要扩展，
                    // 不能钳到 lines.size()-1——ncurses 先 ESC[2J 清屏再从第 1 行
                    // 逐行 ESC[n;1H 定位绘制，钳制会把所有行叠到一行。
                    curRow = Math.min(MAX_ROWS - 1, Math.max(0, Math.max(1, p0) - 1));
                    curCol = Math.min(Math.max(0, Math.max(1, p1) - 1), cols - 1);
                    ensureRow(curRow);
                    wrapPending = false;
                    break;
                }
                case 'K': {
                    wrapPending = false;
                    Row r = lines.get(Math.min(curRow, lines.size() - 1));
                    if (p0 == 0) {
                        r.blank(curCol, cols);
                    } else if (p0 == 1) {
                        r.blank(0, Math.min(cols, curCol + 1));
                    } else {
                        r.blank(0, cols);
                    }
                    break;
                }
                case 'J': {
                    wrapPending = false;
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
                        r.blank(0, Math.min(cols, curCol + 1));
                    }
                    break;
                }
                case 'P': {
                    // DCH：删除光标处 n 个字符，右侧整体左移。
                    // bash readline 回退到更短的历史行时用它删多余字符。
                    wrapPending = false;
                    lines.get(Math.min(curRow, lines.size() - 1))
                            .deleteCells(curCol, Math.max(1, p0));
                    break;
                }
                case '@': {
                    // ICH：插入 n 个空格，原有内容右移；超列宽部分丢弃，避免折行
                    wrapPending = false;
                    Row r = lines.get(Math.min(curRow, lines.size() - 1));
                    r.insertBlanks(curCol, Math.max(1, p0));
                    if (r.text.length() > cols) {
                        r.text.setLength(cols);
                    }
                    break;
                }
                case 'X': {
                    // ECH：从光标起 n 个格子用空格覆盖
                    wrapPending = false;
                    Row r = lines.get(Math.min(curRow, lines.size() - 1));
                    r.blank(curCol, Math.min(cols, curCol + Math.max(1, p0)));
                    break;
                }
                case 's':
                    savedRow = curRow;
                    savedCol = curCol;
                    break;
                case 'u':
                    if (p.length > 0 && p[0] > 0) {
                        // DECSCUSR：带参数时是光标形状，无参数才是恢复光标位置
                        setCursorShape(p[0]);
                    } else if (savedRow >= 0) {
                        curRow = savedRow;
                        curCol = savedCol;
                        ensureRow(curRow);
                    }
                    break;
                case 'q':
                    // xterm 光标形状：CSI Ps q（DECSCUSR 的变体）
                    if (p.length > 0) {
                        setCursorShape(p[0]);
                    }
                    break;
                case 'r': {
                    // DECSTBM：设置滚动区域（1 基，含首尾），vi/vim 分屏靠它圈定窗口
                    int top = p0 > 0 ? p0 - 1 : 0;
                    int bottom = (p.length > 1 && p1 > 0) ? p1 - 1 : -1;
                    if (bottom < 0 || bottom > top) {
                        scrollTop = Math.max(0, top);
                        scrollBottom = bottom;
                        // 设置区域后光标回到屏幕左上角（xterm 行为，origin 关闭时）
                        curRow = 0;
                        curCol = 0;
                        ensureRow(curRow);
                        wrapPending = false;
                    }
                    break;
                }
                case 'L': {
                    // IL：在光标行插入 n 个空行（只在滚动区域内生效）
                    int top = regionTop();
                    int bottom = regionBottom();
                    if (curRow >= top && curRow <= bottom) {
                        ensureRow(bottom);
                        int n = Math.max(1, p0);
                        for (int k = 0; k < n; k++) {
                            lines.add(curRow, new Row());
                            if (bottom + 1 < lines.size()) {
                                lines.remove(bottom + 1);
                            }
                        }
                    }
                    break;
                }
                case 'M': {
                    // DL：删除光标行的 n 行（只在滚动区域内生效）
                    int top = regionTop();
                    int bottom = regionBottom();
                    if (curRow >= top && curRow <= bottom) {
                        ensureRow(bottom);
                        int n = Math.max(1, p0);
                        for (int k = 0; k < n; k++) {
                            if (curRow < lines.size()) {
                                lines.remove(curRow);
                            }
                            // 删掉的行由区域底部的一行空行顶上
                            lines.add(Math.min(bottom, lines.size()), new Row());
                        }
                    }
                    break;
                }
                case 'S':
                    // SU：区域上滚 n 行
                    scrollRegionUp(Math.max(1, p0));
                    break;
                case 'T':
                    // SD：区域下滚 n 行
                    scrollRegionDown(Math.max(1, p0));
                    break;
                case 'n': {
                    // DSR：光标位置报告，vi 启动时会问，不答就一直等
                    if (p0 == 6) {
                        sendReply("\u001b[" + (curRow + 1) + ";" + (curCol + 1) + "R");
                    } else if (p0 == 5) {
                        sendReply("\u001b[0n");
                    }
                    break;
                }
                case 'c': {
                    // DA：设备属性。ESC[>c 是主/次要属性查询，分别回不同格式
                    boolean secondary = start < end && data.charAt(start) == '>';
                    sendReply(secondary ? "\u001b[>0;95;0c" : "\u001b[?1;2c");
                    break;
                }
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
                String part = parts[k];
                if (part.indexOf(':') >= 0) {
                    applyColonSgr(part);
                    k++;
                    continue;
                }
                int code = part.isEmpty() ? 0 : parseIntSafe(part);
                if (code == 38 || code == 48) {
                    // 扩展色：38;5;n / 38;2;r;g;b，也兼容 38;5:n / 38;2:r:g:b
                    if (k + 1 < parts.length) {
                        String modePart = parts[k + 1];
                        if (modePart.indexOf(':') >= 0) {
                            applyColonSgr(code + ":" + modePart);
                            k += 2;
                            continue;
                        }
                        int mode = parseIntSafe(modePart);
                        if (mode == 5 && k + 2 < parts.length) {
                            setSgrPalette(code, parseIntSafe(parts[k + 2]));
                            k += 3;
                            continue;
                        }
                        if (mode == 2 && k + 4 < parts.length) {
                            setSgrRgb(code, parseIntSafe(parts[k + 2]),
                                    parseIntSafe(parts[k + 3]), parseIntSafe(parts[k + 4]));
                            k += 5;
                            continue;
                        }
                        // 不完整/未知扩展色：直接结束，避免把颜色分量误当普通 SGR
                        k = parts.length;
                        continue;
                    }
                    k++;
                    continue;
                }
                applySimpleSgr(code);
                k++;
            }
        }

        private void applySimpleSgr(int code) {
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
            }
        }

        /** 冒号形式 SGR：38:5:n、38:2::r:g:b、38:2:r:g:b 等 */
        private void applyColonSgr(String part) {
            String[] f = part.split(":", -1);
            if (f.length == 0) {
                return;
            }
            int code = parseIntSafe(f[0]);
            if ((code == 38 || code == 48) && f.length >= 3) {
                int mode = parseIntSafe(f[1]);
                if (mode == 5) {
                    setSgrPalette(code, parseIntSafe(f[2]));
                    return;
                }
                if (mode == 2) {
                    // 标准形式 38:2:<colorspace>:r:g:b（colorspace 可为空），也接受省略 colorspace
                    int off = f.length >= 6 ? 3 : 2;
                    if (f.length >= off + 3) {
                        setSgrRgb(code, parseIntSafe(f[off]),
                                parseIntSafe(f[off + 1]), parseIntSafe(f[off + 2]));
                    }
                    return;
                }
            }
            applySimpleSgr(code);
        }

        private void setSgrPalette(int code, int idx) {
            if (idx < 0) {
                idx = 0;
            } else if (idx > 255) {
                idx = 255;
            }
            if (code == 38) {
                fgIdx = idx;
            } else {
                bgIdx = idx;
            }
        }

        private void setSgrRgb(int code, int r, int g, int b) {
            int idx = rgbIndex(r, g, b);
            if (code == 38) {
                fgIdx = idx;
            } else {
                bgIdx = idx;
            }
        }

        /** 24 位真彩色写入动态调色板；超过 255 种后回退到 6x6x6 近似色 */
        private int rgbIndex(int r, int g, int b) {
            r = Math.max(0, Math.min(255, r));
            g = Math.max(0, Math.min(255, g));
            b = Math.max(0, Math.min(255, b));
            int rgb = (r << 16) | (g << 8) | b;
            Integer cached = extraColorIndex.get(rgb);
            if (cached != null) {
                return cached;
            }
            if (extraColors.size() < 255) {
                int idx = 257 + extraColors.size();
                extraColors.add(0xFF000000 | rgb);
                extraColorIndex.put(rgb, idx);
                return idx;
            }
            int ri = cubeLevelIndex(r);
            int gi = cubeLevelIndex(g);
            int bi = cubeLevelIndex(b);
            return 16 + 36 * ri + 6 * gi + bi;
        }

        private static int cubeLevelIndex(int v) {
            if (v < 48) return 0;
            if (v < 115) return 1;
            if (v < 155) return 2;
            if (v < 195) return 3;
            if (v < 235) return 4;
            return 5;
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

        /** xterm 256 色映射 + 真彩色动态调色板 */
        private int paletteColor(int idx) {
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
            if (idx < 256) {
                int v = 8 + (idx - 232) * 10;
                return Color.rgb(v, v, v);
            }
            if (idx < 512) {
                int pos = idx - 257;
                if (pos >= 0 && pos < extraColors.size()) {
                    return extraColors.get(pos);
                }
            }
            return 0xFF909090;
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
