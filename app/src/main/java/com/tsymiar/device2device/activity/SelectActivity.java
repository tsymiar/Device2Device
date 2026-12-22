package com.tsymiar.device2device.activity;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.PowerManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.provider.Settings;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MenuItem;
import android.view.Menu;
import android.view.MotionEvent;
import android.view.View;
import android.view.LayoutInflater;
import android.view.ViewStub;
import android.view.ViewGroup;
import android.text.TextUtils;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResult;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;

import com.google.android.material.button.MaterialButtonToggleGroup;
import com.tsymiar.device2device.R;
import com.tsymiar.device2device.dialog.ChatBoxDialog;
import com.tsymiar.device2device.dialog.FileMsgDialog;
import com.tsymiar.device2device.dialog.GameDialog;
import com.tsymiar.device2device.dialog.LanMsgDialog;
import com.tsymiar.device2device.dialog.SshSessionListDialog;
import com.tsymiar.device2device.entity.PubSubSetting;
import com.tsymiar.device2device.entity.Receiver;
import com.tsymiar.device2device.event.EventEntity;
import com.tsymiar.device2device.event.EventHandle;
import com.tsymiar.device2device.event.EventNotify;
import com.tsymiar.device2device.service.FileMsgServerService;
import com.tsymiar.device2device.service.HttpServerService;
import com.tsymiar.device2device.service.PublishService;
import com.tsymiar.device2device.service.SshServerService;
import com.tsymiar.device2device.service.SubscribeService;
import com.tsymiar.device2device.utils.FileMsgStore;
import com.tsymiar.device2device.utils.JvmMethods;
import com.tsymiar.device2device.utils.Utils;
import com.tsymiar.device2device.wrapper.CallbackWrapper;
import com.tsymiar.device2device.wrapper.NetworkWrapper;
import com.tsymiar.device2device.wrapper.TimeWrapper;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

public class SelectActivity extends AppCompatActivity implements EventHandle,
        com.tsymiar.device2device.utils.ActivityResultRequester {
    private static final String TAG = SelectActivity.class.getCanonicalName();
    public static final int RequestStorage = 10001;
    public static final int RequestFloat = 10002;
    public static final int RequestAudio = 10003;
    public static final int RequestHttpFolder = 10004;
    private static final int RequestBatteryOptimize = 10005;
    private static final int RequestBluetooth = 10006;
    private static final int RequestEnableBt = 10007;
    private SshSessionListDialog mSshSessionDialog;
    /** 单进程内只引导一次“忽略电池优化”，避免每次启动 HTTP 都打扰 */
    private static boolean sBatteryPromptShown = false;
    @SuppressLint("StaticFieldLeak")
    static SelectActivity mainActivity;
    BroadcastReceiverClass mBroadcastReceiverClass = new BroadcastReceiverClass();
    private ServiceConnection mServiceConnection = null;
    SubscribeService mFloatService;
    private int mGValue = 1;
    Intent mPublisherIntent;
    Intent mSubscribeIntent;
    /** KCP 客户端按钮：把消息框里的内容（留空则随机串）发给「对端地址」那一台 */
    Button mKcpBtn;
    /** 原 TCP 按钮：现在是「KCP 服务启停」 */
    Button mKcpServerBtn;
    /** KCP 服务端最近收到的几条消息（server 按钮下方滚动显示） */
    private final java.util.List<String> mKcpLog = new java.util.ArrayList<>();
    /** KCP 客户端最近几条消息（client 按钮下方滚动显示） */
    private final java.util.List<String> mKcpStatusLog = new java.util.ArrayList<>();
    /** 文件传输后台运行时打到 txt_hint 的滚动日志（对话框关着时唯一可见的出口） */
    private final java.util.List<String> mFileMsgHintLog = new java.util.ArrayList<>();

    // ===== 左滑进入文件浏览器 =====
    /** 手势起点：按下时的坐标与时间 */
    private float mSwipeDownX = 0f;
    private float mSwipeDownY = 0f;
    private long mSwipeDownTime = 0L;
    /** 本次触摸是否可能触发左滑（落在输入框里的拖动不算） */
    private boolean mSwipeCandidate = false;
    /** 打开文件浏览器的冷却时间，避免一次滑动连开两个页面 */
    private long mLastFileBrowserOpen = 0L;

    /** 后台服务把关键状态/异常上屏到状态卡片的本地广播 */
    public static final String ACTION_SERVICE_LOG = "com.tsymiar.device2device.SERVICE_LOG";
    public static final String EXTRA_SERVICE_LOG = "log";

    /** 服务在往 Logcat 写日志的同时调它，把必要信息送到底部状态卡片（Activity 在前台时可见） */
    public static void serviceLog(Context context, String line) {
        if (context == null || line == null || line.isEmpty()) return;
        Intent i = new Intent(ACTION_SERVICE_LOG).setPackage(context.getPackageName())
                .putExtra(EXTRA_SERVICE_LOG, line);
        context.sendBroadcast(i);
    }
    /** 通知栏接收进度展示的文件名（RECEIVE_START 时记录，常规进度消息不带文件名） */
    private String mReceivingFile;
    private boolean mKcpServerStart = false;
    private boolean mKcpClientStart = false;
    private long mCurTime;
    ChatBoxDialog mChatBoxDialog;
    FileMsgDialog mFileMsgDialog;
    /** 局域网文本消息对话框：复用同一个实例，事件转发才有稳定的落点 */
    LanMsgDialog mLanMsgDialog;
    /**
     * 页面是否在前台：后台收到局域网消息时不弹对话框（弹了也看不见），
     * 改发状态栏通知，点击通知回到本页并展开对话框。
     */
    private volatile boolean mResumed = false;
    /** 局域网消息通知渠道：新消息覆盖上一条，始终只有一个通知 */
    private static final String LAN_NOTIFY_CHANNEL = "lan_msg";
    private static final int LAN_NOTIFY_ID = 2001;
    /** 通知点击打开对话框的标记：onCreate / onNewIntent 里检查 */
    public static final String EXTRA_SHOW_LAN_MSG = "show_lan_msg";
    /** native 事件轮询线程：Activity 销毁必须停，否则线程和 Activity 一起泄漏 */
    private volatile boolean mStopPolling;
    private Thread mPollThread;
    private volatile boolean mActivityDestroyed;
    /** SSH 正在启动（还没收到服务广播）：这段时间置灰启动按钮，避免连点 */
    private boolean mSshStarting = false;
    /** 最近一次 SSH 启动失败的原因：显示在状态卡片里，直到下次启动成功或手动再启动 */
    private String mSshError = null;
    /** SSH 折叠区的内容与箭头：服务在跑时由 showSshState() 强制展开 */
    private LinearLayout mSshContent = null;
    private TextView mSshArrow = null;
    private final Runnable mSshStartTimeout = new Runnable() {
        @Override
        public void run() {
            if (!mSshStarting) return;
            setSshStarting(false);
            showSshState();
            if (!SshServerService.isRunning()) {
                Toast.makeText(SelectActivity.this, R.string.ssh_start_timeout, Toast.LENGTH_SHORT).show();
            }
        }
    };

    /** KCP 服务端绑 0.0.0.0 收局域网报文；客户端按页面上填的对端 IP 发 */
    private static final int KCP_PORT = 8090;
    /** 对端地址输入框：默认是本机局域网 IP，跨机互发时填对方的 */
    private EditText mKcpAddrEdit = null;
    /** 要发的消息输入框：send 按钮正下方，留空时回退到随机串自测 */
    private EditText mKcpMsgEdit = null;
    /** 客户端当前连着的对端地址：改了地址要按新地址重建会话 */
    private String mKcpTarget = null;
    /** 设备发现的 multicast 锁：部分 ROM 不持锁收不到广播 */
    private WifiManager.MulticastLock mDiscoverLock = null;
    /** 本次发现是否由本页拉起：若由本页拉起，退出页面时负责收掉，别人（消息对话框）拉起的不管 */
    private boolean mDiscoverStarted = false;
    /** 发现方式：局域网广播或蓝牙 Classic 扫描 */
    private static final int MODE_LAN = 0;
    private static final int MODE_BT = 1;
    private int mDiscoverMode = MODE_LAN;
    /** 已发现设备：LAN 时 key=ip:port / value={name, ip, port}；BT 时 key=MAC / value={name, MAC, ""} */
    private final Map<String, String[]> mDiscoverPeers = new LinkedHashMap<>();
    private BluetoothAdapter mBtAdapter;
    private BroadcastReceiver mBtReceiver;

    public static SelectActivity getInstance() {
        return mainActivity;
    }

    public ServiceConnection getServiceConnection() {
        return mServiceConnection;
    }

    public void setServiceConnection(ServiceConnection mServiceConnection) {
        this.mServiceConnection = mServiceConnection;
    }

    @Override
    public void handle(EventEntity... event) {
        Log.i(TAG, Arrays.toString(event));
    }

    /**
     * 往状态区写一行。
     *
     * native 的推送（订阅收到的消息就走这里）随时可能到，Activity 已经收摊时
     * findViewById 返回 null，tv.setText 就是一句 NPE。
     */
    private void setTextSafely(int viewId, String text) {
        if (text == null) return;
        TextView tv = findViewById(viewId);
        if (tv != null) {
            tv.setText(text);
        }
    }

    private final Handler handler = new UiHandler(this);

    /** 静态内部类 + 弱引用：处理消息的是主线程 Looper，不能让在途消息把 Activity 留住。 */
    private static final class UiHandler extends Handler {
        private final WeakReference<SelectActivity> mActivity;

        UiHandler(SelectActivity activity) {
            super(Looper.getMainLooper());
            mActivity = new WeakReference<>(activity);
        }

        @Override
        public void handleMessage(@NonNull Message msg) {
            SelectActivity activity = mActivity.get();
            if (activity != null) activity.handleUiMessage(msg);
        }
    }

    @SuppressLint("SetTextI18n")
    private void handleUiMessage(@NonNull Message msg) {
        // Activity 已经销毁后不再碰 UI（轮询线程退出前的在途消息）
        if (mActivityDestroyed || msg.obj == null) return;
        switch (msg.what) {
            case Receiver.MSG_STAT:
            case Receiver.SUBSCRIBER:
                setTextSafely(R.id.txt_status, msg.obj.toString());
                break;
            case Receiver.FILE_PROGRESS: {
                // 格式: "status[|落盘路径]|current|total|event"
                // 事件码由 native 回调携带，UI 按事件判定状态，不再解析状态字符串。
                String data = msg.obj.toString();
                FileMsgDialog.Progress progress = FileMsgDialog.Progress.parse(data);
                // 路由目标取 FragmentManager 里的活实例：mFileMsgDialog 在关闭重开 /
                // Activity 重建后会过期，isShowing() 判断错会把终态事件丢到主界面
                androidx.fragment.app.Fragment shown =
                        getSupportFragmentManager().findFragmentByTag("file_trans");
                FileMsgDialog dialog = shown instanceof FileMsgDialog
                        ? (FileMsgDialog) shown : mFileMsgDialog;
                boolean dialogVisible = dialog != null && dialog.isShowing();
                if (!progress.valid) {
                    if (dialogVisible) dialog.updateStatus(data);
                    else appendFileMsgHint(data);
                    break;
                }
                if (dialogVisible) {
                    dialog.updateProgress(progress.current, progress.total,
                            progress.status, progress.event);
                } else {
                    // 对话框没开（服务端在后台跑）：把状态打到状态卡片的 txt_hint，
                    // 用户不打开对话框也能看到收发进度；文件照样要搬。
                    appendFileMsgHint(progress.hintLine());
                    // 服务在跑时接收进度同时上通知栏；文件名只在 RECEIVE_START 里带，需先记住
                    if (FileMsgServerService.isRunning()) {
                        if (progress.event == FileMsgDialog.Progress.EVT_RECEIVE_START) {
                            mReceivingFile = receivingName(progress.status);
                        }
                        boolean ended = progress.event == FileMsgDialog.Progress.EVT_TRANSFER_COMPLETE
                                || progress.event == FileMsgDialog.Progress.EVT_TRANSFER_CANCELLED
                                || progress.event == FileMsgDialog.Progress.EVT_DISCONNECTED;
                        int pct = progress.total > 0
                                ? (int) (progress.current * 100 / progress.total) : 0;
                        FileMsgServerService.showProgress(SelectActivity.this,
                                ended ? "" : (mReceivingFile != null ? mReceivingFile : ""),
                                ended ? 0 : pct);
                        if (ended) mReceivingFile = null;
                    }
                }
                publishReceived(progress);
                break;
            }
            case Receiver.FILE_PEER: {
                // 发现快照 "ip:port;ip:port"：只更新文件传输对话框的列表
                androidx.fragment.app.Fragment fileShown =
                        getSupportFragmentManager().findFragmentByTag("file_trans");
                if (fileShown instanceof FileMsgDialog) {
                    ((FileMsgDialog) fileShown).onPeerSnapshot(msg.obj.toString());
                }
                break;
            }
            case Receiver.TOAST:
                Toast.makeText(getApplicationContext(), msg.obj.toString(), Toast.LENGTH_SHORT).show();
                break;
            case Receiver.TEXTURE:
                TextureActivity.log(msg.obj.toString());
                break;
            case Receiver.KCP_VIEW:
                if (mKcpBtn != null) {
                    mKcpBtn.setText(msg.obj.toString());
                }
                break;
            case Receiver.KCP_HINT:
                appendKcpLog(msg.obj.toString());
                break;
            case Receiver.KCP_CLIENT:
                // 客户端的 sn / RTT
                appendKcpStatus(msg.obj.toString());
                break;
            case Receiver.MSG_HINT:
            case Receiver.PUBLISHER:
                setTextSafely(R.id.txt_hint, msg.obj.toString());
                break;
            case Receiver.LAN_PEER: {
                String peerEvent = msg.obj.toString();
                // 设备发现列表：不管对话框开不开都维护，点「发现设备」才看得到
                onDiscoverPeerEvent(peerEvent);
                // 对话框开着就再交给它维护自己那份
                if (mLanMsgDialog != null && mLanMsgDialog.isShowing()) {
                    mLanMsgDialog.onPeerEvent(peerEvent);
                }
                break;
            }
            case Receiver.LAN_MESSAGE: {
                String lanEvent = msg.obj.toString();
                if (mLanMsgDialog != null && mLanMsgDialog.isShowing()) {
                    mLanMsgDialog.onMessageEvent(lanEvent);
                } else if (mLanMsgDialog != null) {
                    // 对话框收起了但监听还在跑。三类事件分开对待：
                    //  - 对端发来的内容：
                    //      前台把界面弹回来，不然只落到状态卡片上很容易漏看；
                    //      后台（对话框弹了也看不见）发一条状态栏通知，显示消息内容，
                    //      点击通知回到本页并展开对话框；
                    //  - 自己发消息的回执（MDV / MUD / MSF / MSI）：
                    //    照旧转给对话框，那些气泡行还在它里面，不转时回执就落到状态卡片上
                    //    被丢掉，重新打开对话框看到的一直是"发送中"。
                    boolean incoming = isIncomingLanMessage(lanEvent);
                    if (incoming && !SelectActivity.this.isFinishing()
                            && !SelectActivity.this.isDestroyed()) {
                        if (mResumed) {
                            mLanMsgDialog.show();
                        } else {
                            notifyIncomingLanMessage(lanEvent);
                        }
                    }
                    mLanMsgDialog.onMessageEvent(lanEvent);
                } else {
                    setTextSafely(R.id.txt_hint, lanEvent);
                }
                break;
            }
            default:
                setTextSafely(R.id.txt_hint, msg.obj.toString());
                break;
        }
    }

    /**
     * 只有对端发来的消息才配把对话框弹回来。
     *
     * 自己发消息的那些回执（MDV / MUD / MSF）每发一条都来一次，
     * 跟着弹界面等于自己打断自己。
     */
    private static boolean isIncomingLanMessage(String event) {
        return event != null && (event.startsWith("MRT|") || event.startsWith("MRI|"));
    }

    // ---------- 局域网消息状态栏通知 ----------

    /**
     * 后台收到对端消息时发一条状态栏通知。
     *
     * 标题是对端名字，内容是消息文本（图片消息显示 [图片]）；一条新消息直接覆盖上一条，
     * 避免长聊把通知栏刷爆。点击通知回到本页并展开对话框（EXTRA_SHOW_LAN_MSG）。
     */
    private void notifyIncomingLanMessage(String event) {
        NotificationManagerCompat nm = NotificationManagerCompat.from(this);
        if (!nm.areNotificationsEnabled()) return;

        String[] p = event.split("\\|");
        if (p.length < 4) return;
        String name = p[2];
        String body = event.startsWith("MRI|")
                ? getString(R.string.lan_notify_image) : p[3];

        com.tsymiar.device2device.utils.NotificationHelper.ensureChannel(
                this, LAN_NOTIFY_CHANNEL, getString(R.string.lan_notify_channel),
                NotificationManager.IMPORTANCE_HIGH, null, true);

        Intent intent = new Intent(this, SelectActivity.class)
                .putExtra(EXTRA_SHOW_LAN_MSG, true)
                .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_CLEAR_TOP
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, LAN_NOTIFY_ID, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        NotificationCompat.Builder builder =
                new NotificationCompat.Builder(this, LAN_NOTIFY_CHANNEL)
                        .setSmallIcon(R.drawable.ic_stat_notify)
                        .setContentTitle(name)
                        .setContentText(body)
                        .setStyle(new NotificationCompat.BigTextStyle().bigText(body))
                        .setContentIntent(pi)
                        .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                        .setPriority(NotificationCompat.PRIORITY_HIGH)
                        .setAutoCancel(true);
        try {
            nm.notify(LAN_NOTIFY_ID, builder.build());
        } catch (SecurityException ignored) {
            // 用户在系统设置里关掉了通知权限，不打扰
        }
    }

    /** 回到本页后把局域网消息对话框弹出来，并清掉消息通知 */
    private void cancelLanMsgNotification() {
        NotificationManagerCompat.from(this).cancel(LAN_NOTIFY_ID);
    }

    /** 从通知点回来（onCreate / onNewIntent）或点主界面按钮：弹出对话框 */
    private void openLanMsgDialog() {
        if (isFinishing() || isDestroyed()) return;
        if (mLanMsgDialog == null) {
            mLanMsgDialog = new LanMsgDialog(SelectActivity.this);
        }
        if (!mLanMsgDialog.isShowing()) {
            mLanMsgDialog.show();
        }
        cancelLanMsgNotification();
    }

    /** 通知点击入口：带 EXTRA_SHOW_LAN_MSG 的 Intent 才弹对话框 */
    private void maybeOpenLanMsgDialog(Intent intent) {
        if (intent != null && intent.getBooleanExtra(EXTRA_SHOW_LAN_MSG, false)) {
            openLanMsgDialog();
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        // singleTop：点通知回来时复用本实例，监听状态不丢
        maybeOpenLanMsgDialog(intent);
    }

    /**
     * 退到后台多久自动收掉局域网收发。
     *
     * 关对话框不停监听是为了还能收到消息，但人走了就没必要让端口和那几个 native 线程
     * 一直挂着。太短时来回收拾一下又启停一次，5 分钟是个不打扰又不白占的档。
     */
    private static final long LAN_IDLE_STOP_MS = 5 * 60 * 1000;

    private final Runnable mLanIdleStop = new Runnable() {
        @Override
        public void run() {
            if (mLanMsgDialog == null || !mLanMsgDialog.isMessengerStarted()) return;
            // 传 true 记一笔：回到前台据此自动恢复，不会让"随手切走一下"变成永远收不到
            mLanMsgDialog.stopMessenger(true);
        }
    };

    @RequiresApi(api = Build.VERSION_CODES.M)
    @SuppressLint({ "SetTextI18n", "UnspecifiedRegisterReceiverFlag" })
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_select);
        // a call to a native method
        TextView textView = findViewById(R.id.sample_text);
        textView.setText((new CallbackWrapper()).stringGetJNI());
        Utils.Time time = new Utils.Time();

        CallbackWrapper.initJvmEnv(JvmMethods.TAG);
        CallbackWrapper.callJavaMethod("hello", 0, "non-static call", false);
        CallbackWrapper.callJavaMethod("welcome", 2, "callJavaStaticMethod!", true);

        TimeWrapper.getBootTimestamp();

        IntentFilter intentFilter = new IntentFilter();
        intentFilter.addAction(SubscribeService.BROADCAST_ACTION);
        intentFilter.addAction(HttpServerService.ACTION_STATE);
        intentFilter.addAction(SshServerService.ACTION_STATE);
        intentFilter.addAction(FileMsgServerService.ACTION_STATE);
        intentFilter.addAction(ACTION_SERVICE_LOG);
        this.registerReceiver(mBroadcastReceiverClass, intentFilter);

        setServiceConnection(new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder service) {
                SubscribeService.Binder binder = (SubscribeService.Binder)service;
                mFloatService = binder.getService();
                mFloatService.setCallback(data -> {
                    Message msg = new Message();
                    msg.obj = data;
                    handler.sendMessage(msg);
                });
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                // 服务被杀/崩了才会走到这里，不是正常解绑：提到 W 级，D 级根本注意不到
                Log.w(TAG, name + " service disconnected unexpectedly");
            }
        });

        mSubscribeIntent = new Intent(SelectActivity.this, SubscribeService.class);
        mPublisherIntent = new Intent(SelectActivity.this, PublishService.class);

        mStopPolling = false;
        mPollThread = new Thread(() -> {
            // JNI getMessage 只回填传入的 Receiver 字段，对象与 Message 均可复用，
            // 避免 50ms 一次的高频循环每秒产生 80+ 个短命对象。
            final Receiver receiver = new Receiver();
            final CallbackWrapper wrapper = new CallbackWrapper();
            while (!mStopPolling && !Thread.currentThread().isInterrupted()) {
                receiver.message = null;
                receiver.receiver = 0;
                if (wrapper.getMessage(receiver) != null && receiver.message != null) {
                    Message msg = handler.obtainMessage(receiver.receiver, receiver.message);
                    handler.sendMessage(msg);
                }
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }, "native-event-poll");
        mPollThread.start();

        findViewById(R.id.btn_texture)
                .setOnClickListener(v -> startActivity(new Intent(SelectActivity.this, TextureActivity.class)));
        findViewById(R.id.btn_wave)
                .setOnClickListener(v -> startActivity(new Intent(SelectActivity.this, WaveActivity.class)));
        findViewById(R.id.btn_chart)
                .setOnClickListener(v -> startActivity(new Intent(SelectActivity.this, GraphActivity.class)));
        findViewById(R.id.btn_bluetooth)
                .setOnClickListener(v -> startActivity(new Intent(SelectActivity.this, BtDialogActivity.class)));
        findViewById(R.id.btn_time).setOnClickListener(v -> {
            TextView tv = findViewById(R.id.txt_time);
            time.x = (int)tv.getX();
            time.t = System.currentTimeMillis();
            Log.i(TAG, time.t + "\n---- " + Arrays.toString(time.toByte()));
            tv.setText(String.valueOf(new CallbackWrapper().timeSetJNI(time.toByte(), Utils.Time.length)));
        });
        findViewById(R.id.btn_event).setOnClickListener(view -> {
            EventNotify notify = new EventNotify();
            notify.register(this);
            EventEntity event = new EventEntity();
            event.setEvent("event: " + mGValue);
            notify.notifyListeners(event);
            mGValue++;
            TextView tv = findViewById(R.id.txt_event);
            tv.setText(event.getEvent().toString() + ", value = " + mGValue);
        });
        // 发现方式切换
        MaterialButtonToggleGroup discoverModes = findViewById(R.id.tg_discover_mode);
        if (discoverModes != null) {
            discoverModes.addOnButtonCheckedListener((group, checkedId, isChecked) -> {
                if (!isChecked) return;
                int mode = checkedId == R.id.btn_mode_bt ? MODE_BT : MODE_LAN;
                if (mode == mDiscoverMode) return;
                stopDiscoveryQuietly();
                mDiscoverMode = mode;
                hideDiscoverAddress();
                mDiscoverPeers.clear();
                updateDiscoverList();
                setTextSafely(R.id.txt_hint, getString(
                        mode == MODE_BT ? R.string.discover_mode_bt : R.string.discover_mode_lan));
            });
        }
        findViewById(R.id.btn_discover).setOnClickListener(v -> startDiscovery());
        findViewById(R.id.btn_discover_stop).setOnClickListener(v -> stopDiscovery());
        findViewById(R.id.btn_subscribe).setOnClickListener(v -> {
            if (!Settings.canDrawOverlays(this)) {
                String title = getString(R.string.subscribe) + " " + getString(R.string.permission_required);
                new AlertDialog.Builder(this)
                        .setTitle(title)
                        .setMessage(R.string.overlay_permission_hint)
                        .setPositiveButton(R.string.go_to_settings, (dialog, which) -> {
                            dialog.dismiss();
                            launchFor(RequestFloat,
                                    new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                            Uri.parse("package:" + getPackageName())));
                        })
                        .setNegativeButton(android.R.string.cancel, (dialog, which) -> dialog.dismiss())
                        .show();
            } else {
                startService(mSubscribeIntent);
            }
        });
        findViewById(R.id.btn_publisher).setOnClickListener(v -> {
            if (!Settings.canDrawOverlays(this)) {
                String title = getString(R.string.publish) + " " + getString(R.string.permission_required);
                new AlertDialog.Builder(this)
                        .setTitle(title)
                        .setMessage(R.string.overlay_permission_hint)
                        .setPositiveButton(R.string.go_to_settings, (dialog, which) -> {
                            dialog.dismiss();
                            launchFor(RequestFloat,
                                    new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                            Uri.parse("package:" + getPackageName())));
                        })
                        .setNegativeButton(android.R.string.cancel, (dialog, which) -> dialog.dismiss())
                        .show();
            } else {
                startService(mPublisherIntent);
            }
        });
        // KCP 服务启停（TCP 服务端代码保留在 native，这里不再调用）
        mKcpServerBtn = findViewById(R.id.btn_kcp_server);
        mKcpServerBtn.setText(R.string.kcp_server);
        mKcpServerBtn.setOnClickListener(v -> toggleKcpServer());
        // KCP 客户端：把消息框内容（留空则随机串）发给「对端地址」那一台
        mKcpBtn = findViewById(R.id.btn_kcp_client);
        mKcpBtn.setText(R.string.kcp_client);
        mKcpBtn.setOnClickListener(v -> sendKcpMessage());
        // 对端地址：默认填本机局域网 IP，方便另一台设备照抄过来互发
        mKcpAddrEdit = findViewById(R.id.et_kcp_addr);
        mKcpMsgEdit = findViewById(R.id.et_kcp_msg);
        refreshKcpSelfAddress();
        findViewById(R.id.btn_market).setOnClickListener(v ->
                startActivity(new Intent(SelectActivity.this, MarketActivity.class)));
        findViewById(R.id.btn_avatar).setOnClickListener(v -> showAvatarEnginePicker());

        if (savedInstanceState != null && mChatBoxDialog != null) {
            mChatBoxDialog.restoreState(savedInstanceState);
        }
        findViewById(R.id.btn_chat).setOnClickListener(v ->
        {
            // Activity 正在收摊时 show() 会抛 BadTokenException
            if (SelectActivity.this.isFinishing() || SelectActivity.this.isDestroyed()) return;
            // 复用同一个实例：避免每次点击都新建一个 Dialog（也就不会再叠加一堆 Handler）
            if (mChatBoxDialog == null) {
                mChatBoxDialog = new ChatBoxDialog(SelectActivity.this);
            }
            if (!mChatBoxDialog.isShowing()) {
                mChatBoxDialog.show();
            }
        });
        findViewById(R.id.btn_file_trans).setOnClickListener(v ->
        {
            mFileMsgDialog = FileMsgDialog.newInstance();
            mFileMsgDialog.show(getSupportFragmentManager(), "file_trans");
        });
        findViewById(R.id.btn_http_server).setOnClickListener(v ->
        {
            Toast.makeText(SelectActivity.this, R.string.http_server_select_hint, Toast.LENGTH_SHORT).show();
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            launchFor(RequestHttpFolder, intent);
        });
        // HTTP 前台服务只在显式停止时关闭，退出页面不影响后台服务
        View httpStop = findViewById(R.id.btn_http_stop);
        if (httpStop != null) {
            httpStop.setOnClickListener(v -> HttpServerService.stop(SelectActivity.this));
        }
        View httpCopy = findViewById(R.id.btn_http_copy);
        if (httpCopy != null) {
            httpCopy.setOnClickListener(v -> copyHttpAccessUrl());
        }
        findViewById(R.id.btn_clear_status).setOnClickListener(v -> clearStatusCard());

        // 局域网文本消息对话框（发现 + 收发都在 C++ 侧）；状态栏通知点击也走同一入口
        findViewById(R.id.btn_lan_msg).setOnClickListener(v -> openLanMsgDialog());
        // 从状态栏通知直接启动（进程被杀后点通知）：带标记就弹对话框
        maybeOpenLanMsgDialog(getIntent());

        // SSH 服务同样交给前台服务：启动 / 复制连接信息 / 停止
        findViewById(R.id.btn_ssh_server).setOnClickListener(v -> startSshServer());
        findViewById(R.id.btn_ssh_stop).setOnClickListener(v ->
                SshServerService.stop(SelectActivity.this));
        findViewById(R.id.btn_ssh_copy).setOnClickListener(v -> copySshConnectionInfo());
        // SSH 客户端：底部浮窗展示会话列表，点会话进入对应连接；
        // 浮窗里的「临时连接」仍走原来的手动输入表单。
        findViewById(R.id.btn_ssh_client).setOnClickListener(v -> {
            if (mSshSessionDialog == null) {
                mSshSessionDialog = new SshSessionListDialog(this);
            }
            mSshSessionDialog.show();
        });

        // SSH 区域折叠/展开：默认收起，点标题栏摊开；服务运行中由 showSshState() 强制展开
        final LinearLayout sshContent = findViewById(R.id.ssh_content);
        final TextView sshArrow = findViewById(R.id.ssh_arrow);
        mSshContent = sshContent;
        mSshArrow = sshArrow;
        findViewById(R.id.ssh_header).setOnClickListener(v ->
                setSectionExpanded(sshContent.getVisibility() != View.VISIBLE,
                        sshContent, sshArrow));

        // 网络服务区域折叠/展开
        final LinearLayout networkContent = findViewById(R.id.network_content);
        final TextView networkArrow = findViewById(R.id.network_arrow);
        findViewById(R.id.network_header).setOnClickListener(v -> {
            if (networkContent.getVisibility() == View.VISIBLE) {
                networkContent.setVisibility(View.GONE);
                networkArrow.setText(R.string.expand);
            } else {
                networkContent.setVisibility(View.VISIBLE);
                networkArrow.setText(R.string.collapse);
            }
        });
        // 游戏区域折叠/展开：内容由 ViewStub 延迟创建，首次展开才 inflate
        final LinearLayout gameContent = findViewById(R.id.game_content);
        final TextView gameArrow = findViewById(R.id.game_arrow);
        final ViewStub gameStub = findViewById(R.id.game_stub);
        if (gameStub != null) {
            gameStub.setOnInflateListener((stub, inflated) -> initGameSection(inflated));
        }
        findViewById(R.id.game_header).setOnClickListener(v -> {
            if (gameStub != null && gameStub.getParent() != null) gameStub.inflate();
            setSectionExpanded(gameContent.getVisibility() != View.VISIBLE,
                    gameContent, gameArrow);
        });

        // 页面恢复时同步 HTTP / SSH 前台服务运行状态（若已在后台运行）
        showHttpState();
        showSshState();
    }

    /** ViewStub 展开后才绑定推演按钮，避免首屏为隐藏区块做无用的 inflate/findViewById */
    private void initGameSection(View inflated) {
        View btn = inflated.findViewById(R.id.btn_deduction);
        if (btn != null) {
            btn.setOnClickListener(v -> GameDialog.showDeduction(SelectActivity.this));
        }
    }

    private class BroadcastReceiverClass extends BroadcastReceiver {
        @SuppressLint("SetTextI18n")
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if (ACTION_SERVICE_LOG.equals(action)) {
                appendFileMsgHint(intent.getStringExtra(EXTRA_SERVICE_LOG));
                return;
            }
            if (HttpServerService.ACTION_STATE.equals(action)) {
                String state = intent.getStringExtra(HttpServerService.EXTRA_STATE);
                TextView tvStatus = findViewById(R.id.txt_status);
                if (HttpServerService.STATE_STARTED.equals(state)) {
                    Toast.makeText(SelectActivity.this,
                            "HTTP 服务已启动\n访问地址: " + HttpServerService.getAccessUrl(),
                            Toast.LENGTH_LONG).show();
                    showHttpState();
                } else if (HttpServerService.STATE_FAILED.equals(state)) {
                    tvStatus.setText(R.string.http_start_failed);
                    String reason = intent.getStringExtra(HttpServerService.EXTRA_REASON);
                    if (!TextUtils.isEmpty(reason)) {
                        appendFileMsgHint("HTTP start failed: " + reason);
                    }
                    Toast.makeText(SelectActivity.this,
                            "HTTP service start failed: port in use or directory not accessible",
                            Toast.LENGTH_SHORT).show();
                } else if (HttpServerService.STATE_STOPPED.equals(state)) {
                    tvStatus.setText(R.string.http_stopped);
                    showHttpState();
                }
                return;
            }
            if (SshServerService.ACTION_STATE.equals(action)) {
                String state = intent.getStringExtra(SshServerService.EXTRA_STATE);
                TextView tvStatus = findViewById(R.id.txt_status);
                handler.removeCallbacks(mSshStartTimeout);
                if (SshServerService.STATE_STARTED.equals(state)) {
                    setSshStarting(false);
                    mSshError = null;
                    tvStatus.setText(getString(R.string.ssh_started_with_cmd,
                            SshServerService.getConnectionCommand()));
                    Toast.makeText(SelectActivity.this, R.string.ssh_started, Toast.LENGTH_SHORT).show();
                    showSshState();
                } else if (SshServerService.STATE_FAILED.equals(state)) {
                    String reason = intent.getStringExtra(SshServerService.EXTRA_REASON);
                    setSshStarting(false);
                    mSshError = TextUtils.isEmpty(reason) ? "端口被占用或初始化失败" : reason;
                    tvStatus.setText(R.string.ssh_start_failed);
                    showSshState();   // 失败原因挂在 txt_hint 上，不再弹 Toast
                } else if (SshServerService.STATE_STOPPED.equals(state)) {
                    setSshStarting(false);
                    mSshError = null;
                    tvStatus.setText(R.string.ssh_stopped);
                    showSshState();
                }
                return;
            }
            if (FileMsgServerService.ACTION_STATE.equals(action)) {
                String state = intent.getStringExtra(FileMsgServerService.EXTRA_STATE);
                if (FileMsgServerService.STATE_STARTED.equals(state)) {
                    appendFileMsgHint("文件接收服务已启动 · 对端连接 "
                            + FileMsgServerService.getEndpoint(SelectActivity.this));
                } else if (FileMsgServerService.STATE_FAILED.equals(state)) {
                    String reason = intent.getStringExtra(FileMsgServerService.EXTRA_REASON);
                    appendFileMsgHint("File receive service start failed: "
                            + (reason == null ? "unknown reason" : reason));
                } else if (FileMsgServerService.STATE_STOPPED.equals(state)) {
                    appendFileMsgHint("文件接收服务已停止");
                }
                return;
            }
            if (!SubscribeService.BROADCAST_ACTION.equals(action)) {
                return;
            }
            TextView tvStatus = findViewById(R.id.txt_status);
            String subscribe = intent.getStringExtra("Subscribe");
            System.out.println("Subscribe status ==> " + subscribe);
            if ("SUCCESS".equals(subscribe)) {
                PubSubSetting setting = PubSubSetting.getSetting();
                if (setting != null) {
                    Log.i(TAG, setting.toString());
                }
                int ret = CallbackWrapper.StartSubscribe(PubSubSetting.getAddr(), PubSubSetting.getPort(),
                        PubSubSetting.getTopic(), "txt_status", R.id.txt_status);
                if (ret < 0) {
                    tvStatus.setText(R.string.subscribe_failed);
                    Log.e(TAG, "Subscribe failed with error code: " + ret);
                } else {
                    Toast.makeText(SelectActivity.this, R.string.success, Toast.LENGTH_SHORT).show();
                }
            } else if (subscribe != null) {
                Log.i(TAG, "Subscribe with " + subscribe);
                tvStatus.setText(getString(R.string.subscribe_status, subscribe));
            }
            String publish = intent.getStringExtra("Publish");
            if ("SUCCESS".equals(publish)) {
                PubSubSetting setting = PubSubSetting.getSetting();
                if (setting != null) {
                    Log.i(TAG, "Publish status ==> " + publish + ":\n" + setting);
                }
                if (PubSubSetting.getAddr().isEmpty() || PubSubSetting.getPort() == 0) {
                    Toast.makeText(SelectActivity.this, R.string.confirm_subscribe_first, Toast.LENGTH_SHORT).show();
                } else {
                    String topic = PubSubSetting.getTopic();
                    if (topic == null || topic.isEmpty()) {
                        Toast.makeText(SelectActivity.this, R.string.publish_topic_empty, Toast.LENGTH_SHORT).show();
                    } else {
                        CallbackWrapper.Publish(topic, PubSubSetting.getPayload(), PubSubSetting.getAddr(),
                                PubSubSetting.getPort(), PubSubSetting.getTarget());
                    }
                }
            } else if (publish != null) {
                Log.i(TAG, "Publish status: " + publish);
            }
        }
    }

    /** 左滑进入文件浏览器；标题栏右侧「三横」图标也能直接打开 */
    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            mSwipeDownX = ev.getX();
            mSwipeDownY = ev.getY();
            mSwipeDownTime = ev.getEventTime();
            // 输入框里的横向拖动是选文本，不算翻页手势
            mSwipeCandidate = !touchInsideInput(mSwipeDownX, mSwipeDownY);
        } else if (action == MotionEvent.ACTION_UP) {
            boolean fire = false;
            if (mSwipeCandidate) {
                float dx = ev.getX() - mSwipeDownX;
                float dy = ev.getY() - mSwipeDownY;
                float threshold = 72 * getResources().getDisplayMetrics().density;
                // 以左滑为主，纵向偏移小、时长短才算翻页
                fire = dx < -threshold
                        && Math.abs(dy) < threshold * 0.75f
                        && ev.getEventTime() - mSwipeDownTime < 900L;
            }
            mSwipeCandidate = false;
            if (fire) {
                openFileBrowser();
            }
        } else if (action == MotionEvent.ACTION_CANCEL) {
            mSwipeCandidate = false;
        }
        return super.dispatchTouchEvent(ev);
    }

    /** 触点是否落在输入框上 */
    private boolean touchInsideInput(float x, float y) {
        EditText[] inputs = {mKcpAddrEdit, mKcpMsgEdit};
        for (EditText input : inputs) {
            if (input == null || !input.isShown()) continue;
            int[] loc = new int[2];
            input.getLocationInWindow(loc);
            if (x >= loc[0] && x <= loc[0] + input.getWidth()
                    && y >= loc[1] && y <= loc[1] + input.getHeight()) {
                return true;
            }
        }
        return false;
    }

    /** 打开文件浏览器（1 秒内不重复触发） */
    private void openFileBrowser() {
        long now = System.currentTimeMillis();
        if (now - mLastFileBrowserOpen < 1000L) return;
        mLastFileBrowserOpen = now;
        try {
            startActivity(new Intent(SelectActivity.this, FileBrowserActivity.class));
        } catch (Throwable t) {
            Log.w(TAG, "Open file browser failed", t);
        }
    }

    /** 标题栏右侧「三横」菜单 */
    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        getMenuInflater().inflate(R.menu.select, menu);
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        // 三横图标直接拉出文件浏览器面板
        if (item.getItemId() == R.id.action_more) {
            openFileBrowser();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    @Override
    protected void onStart() {
        super.onStart();
        handler.removeCallbacks(mLanIdleStop);
        // 上一轮是被"退到后台超时"停掉的：回到前台直接恢复，不用再点一次「启动」
        if (mLanMsgDialog != null && mLanMsgDialog.isAutoStopped()) {
            mLanMsgDialog.startMessenger();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        mResumed = true;
        // 人已经回来了，消息通知没有存在的必要
        cancelLanMsgNotification();
        showHttpState();
        showSshState();
        // 换过 WiFi 时本机 IP 会变，每次回前台重新同步一次对端地址提示
        refreshKcpSelfAddress();
        // HTTP / SSH 运行中且未处于系统“忽略电池优化”白名单时，前台引导一次
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                && (HttpServerService.isRunning() || SshServerService.isRunning())) {
            maybeRequestBatteryOptimization();
        }
        // START_STICKY 重建服务可能晚于页面恢复，稍后再同步一次
        handler.postDelayed(() -> {
            if (!isFinishing() && !isDestroyed()) {
                showHttpState();
                showSshState();
            }
        }, 400);
    }

    @Override
    protected void onPause() {
        super.onPause();
        mResumed = false;
    }

    @Override
    protected void onStop() {
        super.onStop();
        // 退到后台：到点还没回来就把监听收掉。回前台由 onStart 撤掉这个定时
        handler.removeCallbacks(mLanIdleStop);
        handler.postDelayed(mLanIdleStop, LAN_IDLE_STOP_MS);
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacks(mSshStartTimeout);
        mActivityDestroyed = true;
        mStopPolling = true;
        if (mPollThread != null) {
            mPollThread.interrupt();
            try {
                mPollThread.join(300);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            mPollThread = null;
        }
        handler.removeCallbacksAndMessages(null);
        handler.removeCallbacks(mLanIdleStop);
        // dismiss() 已经不停监听了（关对话框后还要继续收消息），所以退出页面得在这里
        // 显式收掉：不然 39000 端口和那几个 native 线程会一直挂在后台
        if (mLanMsgDialog != null) {
            mLanMsgDialog.shutdown();
            mLanMsgDialog.dismiss();
        }
        SelectActivity.this.unregisterReceiver(mBroadcastReceiverClass);
        stopService(mSubscribeIntent);
        stopService(mPublisherIntent);
        if (mFloatService != null) {
            mFloatService.closeWindow();
        }
        // KCP 是进程内的收发线程：退出页面就收掉，免得端口一直占着、线程空转
        if (mKcpServerStart) {
            NetworkWrapper.stopKcpServer();
            mKcpServerStart = false;
        }
        if (mKcpClientStart) {
            NetworkWrapper.stopKcpClient();
            mKcpClientStart = false;
        }
        // HTTP 文件服务由前台服务托管：退出页面不停止，后台继续运行
        // 本页自己拉起的设备发现要在这里收掉：不然 39000 端口和那几个 native 线程会一直挂在后台
        stopDiscovery();
        super.onDestroy();
    }

    /** 局域网消息默认端口，与 LanMsgDialog 一致，发现机制复用同一套 */
    private static final int LAN_DISCOVER_PORT = 39000;
    /** 发现广播自己的端口（默认 39001，与收发的 39000 分开，可单独改） */
    private static final int DISCOVERY_PORT = 39001;

    /** 按当前选项启动发现 */
    private void startDiscovery() {
        if (mDiscoverMode == MODE_BT) {
            startBtDiscovery();
        } else {
            startLanDiscovery();
        }
    }

    /** 局域网广播发现，只列设备 */
    private void startLanDiscovery() {
        acquireDiscoverLock();
        String selfIp = Utils.getLocalWifiIp(this);
        // 发现用广播地址 + 自己的端口，与收发（KCP 会话端口）分开设：改这一个不动那一个
        NetworkWrapper.setLanDiscoveryPort(DISCOVERY_PORT);
        int ret = NetworkWrapper.startLanMessenger(Build.MODEL, selfIp, LAN_DISCOVER_PORT);
        // ret==1 表示已经在跑（消息对话框先拉起的），那份不由本页负责收
        if (ret == 0) {
            mDiscoverStarted = true;
        }
        if (ret < 0) {
            setTextSafely(R.id.txt_hint, getString(R.string.discover_failed, ret));
            releaseDiscoverLock();
            return;
        }
        mDiscoverPeers.clear();
        updateDiscoverList();
        NetworkWrapper.refreshLanPeers();
        showDiscoverAddress(selfIp);
        setTextSafely(R.id.txt_hint, getString(R.string.discover_started,
                discoveryAddress(selfIp), DISCOVERY_PORT));
    }

    /** 停止发现：按当前选项收掉对应那一轮 */
    private void stopDiscovery() {
        if (mDiscoverMode == MODE_BT) {
            stopBtDiscovery(true);
        } else {
            stopLanDiscovery();
            setTextSafely(R.id.txt_hint, getString(R.string.discover_stopped));
        }
    }

    /** 切换时静默清理上一轮 */
    private void stopDiscoveryQuietly() {
        if (mDiscoverMode == MODE_BT) {
            stopBtDiscovery(false);
        } else {
            stopLanDiscovery();
        }
    }

    /** 只收本页自己拉起的局域网发现，消息对话框那份留给对话框自己管 */
    private void stopLanDiscovery() {
        if (mDiscoverStarted) {
            NetworkWrapper.stopLanMessenger();
            mDiscoverStarted = false;
        }
        releaseDiscoverLock();
        hideDiscoverAddress();
        mDiscoverPeers.clear();
        updateDiscoverList();
    }

    // ===== 蓝牙发现 =====

    private boolean hasBtPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return ActivityCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN)
                    == PackageManager.PERMISSION_GRANTED
                    && ActivityCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    private String[] btPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return new String[]{Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_CONNECT};
        }
        return new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
    }

    private void startBtDiscovery() {
        hideDiscoverAddress();
        BluetoothManager bm = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        mBtAdapter = bm == null ? null : bm.getAdapter();
        if (mBtAdapter == null) {
            setTextSafely(R.id.txt_hint, getString(R.string.discover_bt_unsupported));
            return;
        }
        if (!hasBtPermissions()) {
            ActivityCompat.requestPermissions(this, btPermissions(), RequestBluetooth);
            return;
        }
        if (!mBtAdapter.isEnabled()) {
            launchFor(RequestEnableBt, new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE));
            return;
        }
        startBtScan();
    }

    private void startBtScan() {
        stopBtDiscovery(false);
        mDiscoverPeers.clear();
        // 已配对设备也列出来，仅展示
        Set<BluetoothDevice> bonded = mBtAdapter.getBondedDevices();
        for (BluetoothDevice device : bonded) {
            String name = device.getName();
            mDiscoverPeers.put(device.getAddress(), new String[]{
                    TextUtils.isEmpty(name) ? getString(R.string.bt_unknown_device) : name,
                    device.getAddress(), ""});
        }
        mBtReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                String action = intent.getAction();
                if (action == null) return;
                BluetoothDevice device;
                if (BluetoothDevice.ACTION_FOUND.equals(action)) {
                    device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                    if (device == null || !hasBtPermissions()) return;
                    String name = device.getName();
                    mDiscoverPeers.put(device.getAddress(), new String[]{
                            TextUtils.isEmpty(name) ? getString(R.string.bt_unknown_device) : name,
                            device.getAddress(), ""});
                    updateDiscoverList();
                } else if (BluetoothDevice.ACTION_NAME_CHANGED.equals(action)) {
                    device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                    if (device == null) return;
                    String name = intent.getStringExtra(BluetoothDevice.EXTRA_NAME);
                    if (TextUtils.isEmpty(name)) name = device.getName();
                    String[] peer = mDiscoverPeers.get(device.getAddress());
                    if (peer != null) {
                        peer[0] = TextUtils.isEmpty(name)
                                ? getString(R.string.bt_unknown_device) : name;
                        updateDiscoverList();
                    }
                } else if (BluetoothAdapter.ACTION_DISCOVERY_FINISHED.equals(action)) {
                    setTextSafely(R.id.txt_hint, getString(R.string.discover_bt_finished));
                }
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(BluetoothDevice.ACTION_FOUND);
        filter.addAction(BluetoothDevice.ACTION_NAME_CHANGED);
        filter.addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED);
        registerReceiver(mBtReceiver, filter);
        mBtAdapter.startDiscovery();
        updateDiscoverList();
        setTextSafely(R.id.txt_hint, getString(R.string.discover_bt_started));
    }

    private void stopBtDiscovery(boolean showHint) {
        if (mBtAdapter != null && hasBtPermissions()) {
            try {
                if (mBtAdapter.isDiscovering()) mBtAdapter.cancelDiscovery();
            } catch (Exception ignored) {
            }
        }
        if (mBtReceiver != null) {
            try {
                unregisterReceiver(mBtReceiver);
            } catch (IllegalArgumentException ignored) {
            }
            mBtReceiver = null;
        }
        mDiscoverPeers.clear();
        updateDiscoverList();
        if (showHint) setTextSafely(R.id.txt_hint, getString(R.string.discover_bt_stopped));
    }

    /** 发现喊话的两个目标地址：全局广播 + 本机 /24 广播，两者都写进 hint 才看得出用的是哪个 */
    private String discoveryAddress(String selfIp) {
        String subnet = "255.255.255.255";
        if (!TextUtils.isEmpty(selfIp) && selfIp.contains(".")) {
            String[] seg = selfIp.split("\\.");
            if (seg.length == 4) {
                subnet += " / " + seg[0] + "." + seg[1] + "." + seg[2] + ".255";
            }
        }
        return subnet;
    }

    /** 组播/广播地址单独成行显示，避免被其它 hint 消息覆盖 */
    private void showDiscoverAddress(String selfIp) {
        TextView tv = findViewById(R.id.txt_discover_addr);
        if (tv == null) return;
        tv.setText(getString(R.string.discover_addr, discoveryAddress(selfIp), DISCOVERY_PORT));
        tv.setVisibility(View.VISIBLE);
    }

    private void hideDiscoverAddress() {
        TextView tv = findViewById(R.id.txt_discover_addr);
        if (tv != null) tv.setVisibility(View.GONE);
    }

    /** 设备发现事件：PCL 清空、PAD|ip|port|device 加入/改名、PDL|ip|port|device 下线。 */
    private void onDiscoverPeerEvent(String event) {
        // 蓝牙模式忽略 LAN 事件
        if (mDiscoverMode != MODE_LAN) return;
        if (event == null || event.isEmpty()) return;
        String[] p = event.split("\\|");
        if (p.length == 0) return;
        if ("PCL".equals(p[0])) {
            mDiscoverPeers.clear();
            updateDiscoverList();
            return;
        }
        if (p.length < 4) return;
        int port;
        try {
            port = Integer.parseInt(p[2]);
        } catch (NumberFormatException e) {
            return;
        }
        String key = p[1] + ":" + port;
        if ("PAD".equals(p[0])) {
            mDiscoverPeers.put(key, new String[]{p[3], p[1], String.valueOf(port)});
            updateDiscoverList();
        } else if ("PDL".equals(p[0])) {
            mDiscoverPeers.remove(key);
            updateDiscoverList();
        }
    }

    /** 按当前发现结果重画列表：一台一行（名字在左、ip:端口在右），一台都没有时给占位 */
    private void updateDiscoverList() {
        LinearLayout box = findViewById(R.id.ll_discover_peers);
        if (box == null) return;
        box.removeAllViews();
        if (mDiscoverPeers.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText(R.string.discover_empty);
            empty.setTextColor(0xFF9E9E9E);
            empty.setTextSize(10);
            empty.setPadding(dp(4), dp(6), dp(4), dp(6));
            box.addView(empty);
            return;
        }
        for (String[] peer : mDiscoverPeers.values()) {
            View row = LayoutInflater.from(this).inflate(R.layout.item_lan_peer, box, false);
            TextView name = row.findViewById(R.id.tv_peer_name);
            TextView addr = row.findViewById(R.id.tv_peer_addr);
            if (name != null) name.setText(peer[0]);
            if (addr != null) {
                addr.setText(TextUtils.isEmpty(peer[2])
                        ? peer[1] : peer[1] + ":" + peer[2]);
            }
            box.addView(row);
        }
    }

    private int dp(float value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    /** 广播接收在部分 ROM 上要持有 MulticastLock 才不被过滤掉 */
    private void acquireDiscoverLock() {
        try {
            WifiManager wm = (WifiManager) getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wm == null) return;
            if (mDiscoverLock == null) {
                mDiscoverLock = wm.createMulticastLock("device2device:discover");
                mDiscoverLock.setReferenceCounted(false);
            }
            if (!mDiscoverLock.isHeld()) mDiscoverLock.acquire();
        } catch (Exception ignored) {
        }
    }

    private void releaseDiscoverLock() {
        try {
            if (mDiscoverLock != null && mDiscoverLock.isHeld()) mDiscoverLock.release();
        } catch (Exception ignored) {
        }
    }

    private int mPendingResultCode = -1;

    private final ActivityResultLauncher<Intent> mResultLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(),
            this::dispatchActivityResult);

    /** Dialog 通过此接口借用宿主的 Activity Result 注册点 */
    @Override
    public void launchForResult(Intent intent, int requestCode) {
        launchFor(requestCode, intent);
    }

    private void launchFor(int requestCode, Intent intent) {
        mPendingResultCode = requestCode;
        mResultLauncher.launch(intent);
    }

    private void dispatchActivityResult(ActivityResult result) {
        int requestCode = mPendingResultCode;
        mPendingResultCode = -1;
        int resultCode = result.getResultCode();
        Intent data = result.getData();

        if (requestCode == RequestEnableBt) {
            if (resultCode == RESULT_OK) {
                startBtDiscovery();
            } else {
                setTextSafely(R.id.txt_hint, getString(R.string.discover_bt_enable));
            }
            return;
        }
        // SSH 会话浮窗里「选择私钥」的结果要转交回浮窗处理
        if (mSshSessionDialog != null) {
            mSshSessionDialog.onActivityResult(requestCode, resultCode, data);
        }
        if (requestCode == RequestFloat) {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, R.string.permission_denied, Toast.LENGTH_SHORT).show();
            } else {
                startService(new Intent(SelectActivity.this, SubscribeService.class));
            }
        }
        if (requestCode == RequestHttpFolder && resultCode == RESULT_OK) {
            if (data != null && data.getData() != null) {
                Uri treeUri = data.getData();
                getContentResolver().takePersistableUriPermission(treeUri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startHttpServer(treeUri);
            }
        }
        if (requestCode == RequestBatteryOptimize) {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                    && pm != null && pm.isIgnoringBatteryOptimizations(getPackageName())) {
                Toast.makeText(this, R.string.battery_optimization_allowed, Toast.LENGTH_SHORT).show();
            }
        }
        if (requestCode == ChatBoxDialog.CHAT_FILE_REQUEST && resultCode == RESULT_OK) {
            if (data != null) {
                Uri uri = data.getData();
                if (mChatBoxDialog != null) {
                    mChatBoxDialog.handleFileResult(uri);
                }
            }
        }
        if (requestCode == LanMsgDialog.LAN_IMAGE_REQUEST && resultCode == RESULT_OK) {
            if (data != null && mLanMsgDialog != null) {
                mLanMsgDialog.handleImageResult(data.getData());
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions,
                                           @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        // LAN 聊天语音录音权限：转交给对话框处理（它借用本 Activity 发起请求）
        if (requestCode == LanMsgDialog.LAN_RECORD_REQUEST) {
            if (mLanMsgDialog != null) {
                mLanMsgDialog.onRecordPermissionResult(requestCode, grantResults);
            }
            return;
        }
        if (requestCode != RequestBluetooth) return;
        boolean granted = grantResults.length > 0;
        for (int result : grantResults) {
            if (result != PackageManager.PERMISSION_GRANTED) granted = false;
        }
        if (granted) {
            startBtDiscovery();
        } else {
            setTextSafely(R.id.txt_hint, getString(R.string.discover_bt_permission));
        }
    }

    /**
     * 启动前台服务承载的 HTTP 文件服务（进程回收后 START_STICKY 自动续跑）。
     * 启动结果经由 HttpServerService.ACTION_STATE 广播回执刷新 UI。
     */
    private void startHttpServer(Uri treeUri) {
        HttpServerService.start(this, treeUri);
    }

    /**
     * 保活引导：Doze/厂商后台限制会掐断息屏后的联网，导致“服务在跑但连不上”。
     * 已处于“忽略电池优化”白名单或本次进程提示过则跳过，仅引导一次。
     */
    @RequiresApi(api = Build.VERSION_CODES.M)
    private void maybeRequestBatteryOptimization() {
        if (sBatteryPromptShown) {
            return;
        }
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm == null || pm.isIgnoringBatteryOptimizations(getPackageName())) {
            return;
        }
        sBatteryPromptShown = true;
        new AlertDialog.Builder(this)
                .setTitle(R.string.keep_alive_title)
                .setMessage(R.string.keep_alive_message)
                .setPositiveButton(R.string.keep_alive_go_settings, (dialog, which) -> {
                    dialog.dismiss();
                    Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:" + getPackageName()));
                    try {
                        launchFor(RequestBatteryOptimize, intent);
                    } catch (Exception e) {
                        startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                    }
                })
                .setNegativeButton("暂不", (dialog, which) -> dialog.dismiss())
                .show();
    }

    /**
     * 进入 avatar 之前先选建模引擎：原生（程序化）/ 高分（Anny）。
     * 选择会记在 avatar_prefs 里，下次打开默认选中上一次的。
     */
    private void showAvatarEnginePicker() {
        final SharedPreferences pref = getSharedPreferences("avatar_prefs", MODE_PRIVATE);
        int current = pref.getInt("engine", AvatarActivity.ENGINE_NATIVE);
        if (current != AvatarActivity.ENGINE_ANNY) current = AvatarActivity.ENGINE_NATIVE;
        final int[] pick = {current};
        String[] items = {
                "原生：SDF 隐式曲面 + 等值面提取",
                "高分：Anny · MakeHuman 人体测量形变基"
        };
        new AlertDialog.Builder(this)
                .setTitle(R.string.engine_title)
                .setSingleChoiceItems(items, current, (dialog, which) -> pick[0] = which)
                .setNegativeButton("取消", null)
                .setPositiveButton("进入", (dialog, which) -> {
                    pref.edit().putInt("engine", pick[0]).apply();
                    Intent intent = new Intent(SelectActivity.this, AvatarActivity.class);
                    intent.putExtra(AvatarActivity.EXTRA_ENGINE, pick[0]);
                    startActivity(intent);
                })
                .show();
    }

    /** 把本机局域网 IP 填进「对端地址」并显示出来：跨机互发时对方照抄这个就行 */
    private void refreshKcpSelfAddress() {
        String self = Utils.getLocalWifiIp(this);
        TextView tv = findViewById(R.id.txt_kcp_self);
        if (tv != null) {
            tv.setText(getString(R.string.kcp_self, self, KCP_PORT));
        }
        if (mKcpAddrEdit != null) {
            String cur = mKcpAddrEdit.getText() == null ? "" : mKcpAddrEdit.getText().toString().trim();
            // 只在用户还没改过（仍留着 layout 里的默认占位）时替他填本机地址
            if (cur.isEmpty() || getString(R.string.address).equals(cur)) {
                mKcpAddrEdit.setText(self);
            }
        }
    }

    private void toggleKcpServer() {
        if (!mKcpServerStart) {
            int ret = NetworkWrapper.startKcpServer(KCP_PORT);
            if (ret == 0 || ret == 1) {
                mKcpServerStart = true;
                mKcpServerBtn.setText(R.string.kcp_stop);
                updateKcpTextVisibility();
                // 服务端是绑 0.0.0.0 的，说清楚本机地址，局域网里另一台才知道往哪发
                appendKcpLog(getString(R.string.kcp_listen, KCP_PORT, Utils.getLocalWifiIp(this)));
            }
        } else {
            NetworkWrapper.stopKcpServer();
            // 服务端停了，客户端跟着一起收
            if (mKcpClientStart) {
                NetworkWrapper.stopKcpClient();
                mKcpClientStart = false;
            }
            mKcpServerStart = false;
            mKcpServerBtn.setText(R.string.kcp_server);
            clearKcpViews();
        }
    }

    /** 停服务时清掉 KCP 两个文字区的内容并把它们收起来 */
    private void clearKcpViews() {
        mKcpLog.clear();
        mKcpStatusLog.clear();
        setKcpText(R.id.txt_kcp_server, "");
        setKcpText(R.id.txt_kcp_client, "");
        updateKcpTextVisibility();
    }

    /** 谁 start 就显示谁的文字区，都停了整行收回 */
    private void updateKcpTextVisibility() {
        View row = findViewById(R.id.kcp_text_row);
        if (row != null) {
            row.setVisibility(mKcpServerStart || mKcpClientStart ? View.VISIBLE : View.GONE);
        }
        setKcpViewVisible(R.id.txt_kcp_server, mKcpServerStart);
        setKcpViewVisible(R.id.txt_kcp_client, mKcpClientStart);
    }

    private void setKcpViewVisible(int id, boolean visible) {
        TextView tv = findViewById(id);
        if (tv != null) {
            tv.setVisibility(visible ? View.VISIBLE : View.GONE);
        }
    }

    private void setKcpText(int id, String text) {
        TextView tv = findViewById(id);
        if (tv != null) {
            tv.setText(text);
        }
    }

    /** 每次发送的随机数长度：16 个十六进制字符（= 8 个随机字节） */
    private static final int KCP_RANDOM_CHARS = 16;

    /**
     * KCP 客户端：首次点击顺带把客户端拉起来，之后每次把消息框里的文字发给「对端地址」那一台；
     * 框里留空则发一串「8 字符时间戳 + 16 字符随机数」做自测。填本机 IP 是回环自测，
     * 填同网段另一台的 IP 走局域网。服务端会原样回射，客户端收到后把 sn / RTT 打到文字区。
     */
    @SuppressLint("SetTextI18n")
    private void sendKcpMessage() {
        // 目标地址来自页面上的输入框：默认本机（回环自测），填对方 IP 就走局域网
        String target = mKcpAddrEdit != null && mKcpAddrEdit.getText() != null
                ? mKcpAddrEdit.getText().toString().trim() : "";
        if (target.isEmpty()) {
            appendKcpStatus(getString(R.string.kcp_target_empty));
            return;
        }
        // 换了对端就把客户端重连过去：会话是建在地址上的，不重建还是发给旧的那台
        if (mKcpClientStart && !target.equals(mKcpTarget)) {
            NetworkWrapper.stopKcpClient();
            mKcpClientStart = false;
            mKcpTarget = null;
        }
        if (!mKcpClientStart) {
            int ret = NetworkWrapper.startKcpClient(target, KCP_PORT);
            mKcpClientStart = (ret == 0 || ret == 1);
            if (!mKcpClientStart) {
                appendKcpStatus("KCP client start failed(" + ret + ")");
                return;
            }
            mKcpTarget = target;
            updateKcpTextVisibility();
        }
        if (!mKcpServerStart) {
            appendKcpStatus("KCP server not running, start it first");
        }
        // 消息框有内容就发内容；留空时退回到随机十六进制串（一眼能看出有没有被截断或错位）
        String msg = mKcpMsgEdit != null && mKcpMsgEdit.getText() != null
                ? mKcpMsgEdit.getText().toString() : "";
        String payload = msg.isEmpty() ? (timeHex() + randomHex(KCP_RANDOM_CHARS)) : msg;
        int ret = NetworkWrapper.sendKcpData(payload, payload.length());
        if (ret < 0) {
            appendKcpStatus("KCP send failed(" + ret + "): " + payload);
        }
    }

    /** 时间戳取当前毫秒的低 32 位，固定 8 位十六进制，不足补 0 */
    private static String timeHex() {
        return String.format(java.util.Locale.US, "%08x", System.currentTimeMillis() & 0xFFFFFFFFL);
    }

    /** 生成十六进制随机串（小写），charCount 是要的字符数（奇数时按 (charCount+1)/2 字节生成后截断） */
    private static String randomHex(int charCount) {
        int byteCount = (charCount + 1) / 2;
        byte[] buf = new byte[byteCount];
        new java.security.SecureRandom().nextBytes(buf);
        StringBuilder sb = new StringBuilder(byteCount * 2);
        for (byte b : buf) {
            sb.append(Character.toLowerCase(Character.forDigit((b >> 4) & 0xF, 16)));
            sb.append(Character.toLowerCase(Character.forDigit(b & 0xF, 16)));
        }
        return sb.substring(0, Math.min(charCount, sb.length()));
    }

    /** KCP server 按钮下方滚动显示最近 6 条（服务端收到什么） */
    private void appendKcpLog(String line) {
        mKcpLog.add(line);
        while (mKcpLog.size() > 6) {
            mKcpLog.remove(0);
        }
        setKcpText(R.id.txt_kcp_server, TextUtils.join("\n", mKcpLog));
    }

    /** KCP client 按钮下方滚动显示最近 6 条（启动 / 发送 / 回射的 sn 与 RTT） */
    private void appendKcpStatus(String line) {
        mKcpStatusLog.add(line);
        while (mKcpStatusLog.size() > 6) {
            mKcpStatusLog.remove(0);
        }
        setKcpText(R.id.txt_kcp_client, TextUtils.join("\n", mKcpStatusLog));
    }

    /**
     * 收到完整文件后：把 native 暂存目录里的文件搬到公共下载目录。
     * 与对话框是否在场无关 —— 服务端现在跑在前台服务里，对话框关着照样收文件，
     * 不搬时文件会一直躺在应用私有目录（用户看不到）。
     */
    private void publishReceived(FileMsgDialog.Progress progress) {
        if (progress == null || !progress.valid) return;
        // 只有"传输完成"事件才带真实落盘路径；发送完成 / 取消 / 连接事件都不用搬。
        if (progress.event != FileMsgDialog.Progress.EVT_TRANSFER_COMPLETE) return;
        String path = progress.savedPath();
        if (path == null || path.isEmpty()) return;
        FileMsgStore.publishAsync(this, path, (ok, dest) -> {
            if (!ok) return; // 失败则留在应用私有目录，不打扰
            // 对话框开着时由对话框自己打 "Saved:"，避免重复；关着才打到 txt_hint
            if (!(mFileMsgDialog != null && mFileMsgDialog.isShowing())) {
                appendFileMsgHint("已保存：" + dest);
            }
        });
    }

    /** 进度状态里的文件名："…[ip:port] Receiving: xxx.mp4" → xxx.mp4（通知栏展示用） */
    private static String receivingName(String status) {
        if (status == null) return "";
        int idx = status.indexOf("Receiving: ");
        return idx >= 0 ? status.substring(idx + "Receiving: ".length()) : "";
    }

    /** 文件传输日志滚动展示在状态卡片的 txt_hint（保留最近 6 条）。可能来自工作线程，统一切回主线程 */
    private void appendFileMsgHint(String line) {
        mFileMsgHintLog.add(line);
        while (mFileMsgHintLog.size() > 6) {
            mFileMsgHintLog.remove(0);
        }
        final String text = TextUtils.join("\n", mFileMsgHintLog);
        runOnUiThread(() -> {
            TextView tv = findViewById(R.id.txt_hint);
            if (tv != null) tv.setText(text);
        });
    }

    /** hint 那份是滚动追加的：缓冲不清掉，下一条会把旧的一起带回来 */
    private void clearStatusCard() {
        mFileMsgHintLog.clear();
        setTextSafely(R.id.txt_hint, getString(R.string.dftHint));
        setTextSafely(R.id.txt_status, getString(R.string.dftHint));
    }

    /**
     * 根据前台服务快照同步 HTTP 状态：复制/停止这两个按钮整行显示或隐藏。
     *
     * 没起来就整行 GONE：常驻 + setEnabled() 时，服务没起时也杵着两个灰按钮，
     * 占地方又没得点。只有服务真的起来了（ACTION_STATE 回执 STATE_STARTED）才显示出来。
     */
    private void showHttpState() {
        boolean running = HttpServerService.isRunning();
        View ops = findViewById(R.id.ll_http_ops);
        if (ops != null) {
            ops.setVisibility(running ? View.VISIBLE : View.GONE);
        }
        Button stopBtn = findViewById(R.id.btn_http_stop);
        if (stopBtn != null) {
            stopBtn.setEnabled(running);
        }
        Button copyBtn = findViewById(R.id.btn_http_copy);
        if (copyBtn != null) {
            copyBtn.setEnabled(running);
        }
        refreshServiceHint();
    }

    /** 把当前 HTTP 访问地址复制到系统剪贴板 */
    private void copyHttpAccessUrl() {
        if (!HttpServerService.isRunning()) {
            Toast.makeText(this, R.string.http_not_running, Toast.LENGTH_SHORT).show();
            return;
        }
        String url = HttpServerService.getAccessUrl();
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("Device2Device HTTP", url));
            Toast.makeText(this, getString(R.string.http_copy_done, url), Toast.LENGTH_LONG).show();
        }
    }

    /** 折叠区展开/收起：内容显隐 + 箭头方向。SSH 与游戏两块共用 */
    private void setSectionExpanded(boolean expanded, LinearLayout content, TextView arrow) {
        if (content != null) {
            content.setVisibility(expanded ? View.VISIBLE : View.GONE);
        }
        if (arrow != null) {
            arrow.setText(expanded ? "▲" : "▼");
        }
    }

    /** 根据前台服务快照同步 SSH 状态：连接信息卡片与启动/复制/停止按钮可用性 */
    private void showSshState() {
        boolean running = SshServerService.isRunning();
        // 服务还在跑就把折叠区摊开：否则状态卡片有 SSH 信息，按钮却收着，状态不一致
        if (running) {
            setSectionExpanded(true, mSshContent, mSshArrow);
        }
        // 复制/停止这两个操作默认折叠，服务跑起来后才展开
        View actions = findViewById(R.id.ssh_actions);
        if (actions != null) {
            actions.setVisibility(running ? View.VISIBLE : View.GONE);
        }
        Button stopBtn = findViewById(R.id.btn_ssh_stop);
        if (stopBtn != null) {
            stopBtn.setEnabled(running);
        }
        Button copyBtn = findViewById(R.id.btn_ssh_copy);
        if (copyBtn != null) {
            copyBtn.setEnabled(running);
        }
        Button startBtn = findViewById(R.id.btn_ssh_server);
        if (startBtn != null && !mSshStarting) {
            // 运行中置灰并改文案，避免连点反复 startForegroundService 造成端口漂移
            startBtn.setEnabled(!running);
            startBtn.setText(running ? R.string.ssh_server_running : R.string.ssh_server);
        }
        refreshServiceHint();
    }

    /** 启动 SSH 服务：已在运行就只提示，启动过程中置灰按钮防连点 */
    private void startSshServer() {
        if (SshServerService.isRunning()) {
            Toast.makeText(this, R.string.ssh_already_running, Toast.LENGTH_SHORT).show();
            showSshState();
            return;
        }
        setSshStarting(true);
        mSshError = null;      // 重新开始时清掉上一次的错误，别让旧失败信息一直挂着
        TextView tvStatus = findViewById(R.id.txt_status);
        if (tvStatus != null) {
            tvStatus.setText(R.string.ssh_starting);
        }
        refreshServiceHint();
        SshServerService.start(SelectActivity.this);
        // 服务被系统限制启动等情况下可能一直收不到广播，到点也要把按钮放出来
        handler.removeCallbacks(mSshStartTimeout);
        handler.postDelayed(mSshStartTimeout, 8000);
    }

    private void setSshStarting(boolean starting) {
        mSshStarting = starting;
        Button startBtn = findViewById(R.id.btn_ssh_server);
        if (startBtn == null) {
            return;
        }
        startBtn.setEnabled(!starting);
        startBtn.setText(starting ? "SSH 服务启动中…" : getString(R.string.ssh_server));
    }

    /**
     * 状态卡片由 HTTP 与 SSH 共用：谁在跑就拼谁的连接信息（两个都跑就都显示），
     * 都停了留个空白占位，避免两个服务互相把对方那行覆盖掉。
     */
    @SuppressLint("SetTextI18n")
    private void refreshServiceHint() {
        TextView tv = findViewById(R.id.txt_hint);
        if (tv == null) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        if (HttpServerService.isRunning()) {
            sb.append("🌐 HTTP 文件服务\n访问地址: ").append(HttpServerService.getAccessUrl())
                    .append("\n共享目录: ").append(HttpServerService.getFolder());
        }
        if (SshServerService.isRunning()) {
            if (sb.length() > 0) {
                sb.append("\n\n");
            }
            sb.append("🔐 SSH 服务\n").append(SshServerService.getConnectionCommand())
                    .append("\n登录密码: ").append(SshServerService.getPassword())
                    .append("\n根目录: ").append(SshServerService.getRootDir());
        }
        // 启动失败的原因也挂在状态卡片上：通知/Toast 一闪而过，这里能一直看着排查
        if (!TextUtils.isEmpty(mSshError)) {
            if (sb.length() > 0) {
                sb.append("\n\n");
            }
            sb.append("⚠️ SSH 服务启动失败\n").append(mSshError);
        }
        // KCP 的收发内容不再进这里：各自显示在 server / client 按钮下方的文字区
        tv.setText(sb.length() == 0 ? " " : sb.toString());
    }

    /** 复制 SSH 连接命令（带密码）到剪贴板 */
    private void copySshConnectionInfo() {
        if (!SshServerService.isRunning()) {
            Toast.makeText(this, R.string.ssh_not_running, Toast.LENGTH_SHORT).show();
            return;
        }
        String command = SshServerService.getConnectionCommand()
                + "   # password: " + SshServerService.getPassword();
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("Device2Device SSH", command));
            Toast.makeText(this, R.string.connection_info_copied, Toast.LENGTH_SHORT).show();
        }
    }
    @Override
    protected void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        if (mChatBoxDialog != null) {
            mChatBoxDialog.saveState(outState);
        }
    }
    @Override
    public boolean onKeyDown(int keyCode, @NonNull KeyEvent event) {
        /* Called when the activity is first created. */
        long mLastTime = mCurTime;
        mCurTime = System.currentTimeMillis();
        if ((keyCode == KeyEvent.KEYCODE_BACK) && (mCurTime - mLastTime >= 800)) {
            Toast.makeText(SelectActivity.this, R.string.exit_app, Toast.LENGTH_SHORT).show();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }
}
