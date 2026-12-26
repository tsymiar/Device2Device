package com.tsymiar.device2device.activity;

import android.Manifest;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Paint;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.AppCompatSpinner;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import com.tsymiar.device2device.BuildConfig;
import com.tsymiar.device2device.R;
import com.tsymiar.device2device.market.Quote;
import com.tsymiar.device2device.market.QuoteSource;
import com.tsymiar.device2device.market.QuoteSource.Symbol;
import com.tsymiar.device2device.market.MarketPalette;
import com.tsymiar.device2device.market.Snapshot;
import com.tsymiar.device2device.view.KLineView;
import com.tsymiar.device2device.widget.MarketChartWidgetProvider;
import com.tsymiar.device2device.widget.MarketHeatWidgetProvider;
import com.tsymiar.device2device.widget.MarketWidgetProvider;

import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 行情(K线)页面。
 *
 * 功能对应 MyAutomatic/toolset/matkline.py：
 *  - --source：数据源下拉（A股 / 黄金 / 原油 / 天然气 / 美元指数 / 币安 / 自动；
 *              同属一类的源合并成一个入口，取数按类目内顺序回退）
 *  - --interval：周期下拉，列表随所选数据源变化（各源支持的周期不同）
 *  - --symbol：标的输入框，可直接填代码，也可填股票名称/拼音（先搜索再取数，主图显示名称）
 *  - --limit：每屏最多 320 根（可左右拖动查看更早历史）
 *  - 自动更新 ≈ --live + --refresh；刷新间隔可选（跟随时段 / 15 秒 / 1 分钟 / 2 分钟，默认跟随）
 *  - 蜡烛图绘制、MA/成交量/MACD/RSI/KDJ 均在 KLineView 中完成；单击主图弹出详情小窗口
 *  - 数据源/周期/标的/自动更新/多空标记开关均写入 SharedPreferences，退出再进自动恢复上次选择
 *  - 数据源/周期/标的/自动更新/多空标记选择均写入 SharedPreferences，退出再进自动恢复上次选择；
 *    多空标记可按类型单选或多选
 */
public class MarketActivity extends AppCompatActivity {

    /** 每次加载的 K线根数：默认 320，可在「设置」里改；分时取当日全部点，不受此限 */
    private static final int[] BAR_LIMITS = {100, 200, 320, 500, 800, 1000};
    private static final int DEFAULT_BARS = 320;
    private static final long REFRESH_MS = 15000L;
    private static final long REFRESH_IDLE_MS = 120000L;
    /** 刷新间隔档位：auto 跟随时段，其余为固定间隔 */
    private static final String[] REFRESH_CODES = {"auto", "15s", "1m", "2m"};
    private static final String[] REFRESH_LABELS = {"交易时段", "15秒", "1分钟", "2分钟"};
    private static final long[] REFRESH_MILLIS = {0L, 15000L, 60000L, 120000L};
    /** 一轮取数超过这个时长还没回来，就当这次回调丢了：解锁下一次加载，免得永远停在"加载中…" */
    private static final long LOAD_STALE_MS = 60000L;
    private static final int REQ_SAVE_CHART = 3201;

    /** 上次选择的持久化（退出 Activity 再回来自动恢复） */
    private static final String PREF = "market_prefs";
    private static final String K_SOURCE = "source";
    private static final String K_INTERVAL = "interval";
    private static final String K_SYMBOL = "symbol";
    private static final String K_AUTO = "auto_refresh";
    private static final String K_NINE = "show_nine";   // 旧版总开关，仅用于迁移
    private static final String K_MARKS = "enabled_marks";
    /** 新格式标志位：区分旧版只有 16 位标记开关的配置 */
    private static final int MARKS_TAG = 1 << 31;
    private static final String K_REFRESH = "refresh_interval";
    /** 每次加载的 K线根数 */
    private static final String K_BARS = "bar_limit";
    /**
     * 代码 → 名称的小本本（多行 CATALOG 形式）。
     * 名称只在少数路径拿得到（搜索结果、热力图点击），其余靠网络反查，
     * 反查挂掉标题上就只剩一行代码。查到过的记住，下次进页面先把名字显示出来。
     */
    private static final String K_NAMES = "names";
    private static final int NAMES_MAX = 200;
    // 配色：日间 / 夜间两套，由 MarketPalette 从 color 资源（values / values-night）取，
    // 随系统深浅模式自动切换；下面这些字段在 applyPalette() 里赋值

    private MarketPalette mPalette;
    private int C_BG;                    // 页面 / 图表底色
    private int C_FIELD;                 // 输入框 / 下拉底色
    private int C_FIELD_STROKE;          // 输入框 / 下拉描边
    private int C_BTN;                   // 次要按钮 常态
    private int C_BTN_STROKE;
    private int C_BTN_PRESSED;           // 次要按钮 按下
    private int C_BTN_PRESSED_STROKE;
    private int C_PRIMARY;               // 主按钮 查询
    private int C_PRIMARY_PRESSED;
    private int C_ON_PRIMARY;            // 主按钮上的文字
    private int C_ON;                    // 自动更新 开
    private int C_ON_PRESSED;
    private int C_ON_TEXT;               // 橙底上的文字
    private int C_TEXT;                  // 输入文本
    private int C_TEXT_DIM;              // 状态文字
    private int C_TEXT_HINT;             // 底部提示文字
    private int C_EDIT_HINT;             // 输入框 hint

    private AppCompatSpinner mSourceSpinner;
    private AppCompatSpinner mIntervalSpinner;
    private EditText mSymbolEdit;
    private KLineView mChart;
    private TextView mStatus;
    private TextView mHint;
    private TextView mNineBtn;
    /** 九转 + 反弹信号是否显示（一个开关管两类信号） */
    /** 启用的多空标记位掩码：每一位对应一种标记，支持单选/多选 */
    private int mEnabledMarks = KLineView.defaultMarks();
    private String mRefresh = "auto";
    private TextView mAutoRefreshBtn;      // 第一行第三格：自动更新开关
    /** 标的选择区（横屏默认折叠成一行开关，竖屏始终展开） */
    private LinearLayout mSelectRow;
    private LinearLayout mSymbolRow;
    private TextView mFoldBtn;
    private boolean mRowsExpanded = false;

    private String mSource = QuoteSource.AUTO;
    private String mInterval = "1d";
    /**
     * 重建周期下拉期间置 true。
     * Spinner.setAdapter() 会补发一次 onItemSelected(position=0)，若不拦住，
     * 恢复/切换数据源时当前周期会被悄悄改回列表第一项（1m），显示的周期就不对了。
     */
    private boolean mIntervalRebuilding = false;
    /** 重建后 expect 的下标：收到它才算重建真正落地，可以放行后续事件 */
    private int mExpectedIntervalIndex = 0;
    /** 当前数据源的周期列表：下拉显示中文名，选中时按下标回取原始周期（如 季K -> 1Q） */
    private String[] mIntervals = QuoteSource.intervals(QuoteSource.AUTO);
    private boolean mAutoRefresh = false;
    /** 每次加载的 K线根数 */
    private int mBarLimit = DEFAULT_BARS;
    private boolean mLoading = false;
    /** 存储权限弹窗回来后是否继续保存图片 */
    private boolean mPendingSaveChart = false;
    private long mLoadStartAt = 0L;     // 本轮取数发起时刻，配合 LOAD_STALE_MS 兜底
    /**
     * 一轮取数的序号，每次发起都递增。
     * 多源级联最坏要跑上百秒（换 URL、换数据源重试，每跳都是新的连接预算），
     * 慢回来的那次结果会把图表换成上一个标的 / 上一个周期的数据，回调里据此把它作废。
     */
    private int mLoadSeq = 0;
    /** 状态行基准文案：市值到了再按它重拼，避免自动更新把同一段文字反复追加越来越长 */
    private String mStatusBase = "";
    private AlertDialog mPickDialog;    // 选标的对话框，Activity 销毁时要一起收掉
    private String mName = "";          // 当前标的中文名（主图首行）
    private String mNameCode = "";      // mName 属于哪个代码（纯数字），换标的时据此判定这个名字会不会串
    private String mSymbol = "";        // 输入框内容（恢复上次选择时用）
    /** 盘口快照对应的标的 */
    private String mSnapshotCode = "";

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final Runnable mRefreshRunnable = new Runnable() {
        @Override
        public void run() {
            if (!mAutoRefresh) return;
            load();
            mHandler.postDelayed(this, refreshInterval());
        }
    };

    private long refreshInterval() {
        int index = Arrays.asList(REFRESH_CODES).indexOf(mRefresh);
        if (index > 0) return REFRESH_MILLIS[index];
        return QuoteSource.marketOpen(mSource, symbolText()) ? REFRESH_MS : REFRESH_IDLE_MS;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle(R.string.market_quote);

        // 从小部件某一行跳进来时带着标的，下面 restorePrefs 会把它读成当前标的
        applyPalette();      // 配色先按当前深浅模式定下来，再搭界面
        boolean fromWidget = MarketWidgetProvider.applyLaunchSymbol(this, getIntent());
        // 没带标的（点小部件空白/标题）时也要把周期对齐到小部件
        MarketWidgetProvider.applyLaunchInterval(this, getIntent());
        restorePrefs();      // 先恢复上次选择，再按它初始化下拉
            // 名称也一并带过来了：它是这块色块/这一行列表上已经显示过的名字，直接落进标题
        if (fromWidget) {
            applyName(mSymbol, getIntent().getStringExtra(MarketWidgetProvider.EXTRA_NAME));
        }
        getWindow().setBackgroundDrawable(new ColorDrawable(C_BG));
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(C_BG);
        root.setPadding(dp(8), dp(8), dp(8), dp(8));

        mSelectRow = buildSelectRow();
        mSymbolRow = buildSymbolRow();
        mFoldBtn = buildFoldButton();
        root.addView(mFoldBtn);
        root.addView(mSelectRow);
        root.addView(mSymbolRow);
        buildChart(root);
        root.addView(buildBottom());
        applyFoldState();       // 横屏默认折叠选择区，给图表腾高度
        if (getResources().getConfiguration().orientation
            // 横屏收掉标题栏，图表再多一行高度
                == Configuration.ORIENTATION_LANDSCAPE) {
            if (getSupportActionBar() != null) getSupportActionBar().hide();
        }
        // 屏幕常亮：自动更新时不希望熄屏中断行情查看
        // 数据源下拉选中上次选中的那一档（false 表示不要触发 onItemSelected 里的重复加载）
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        int sourceIndex = Arrays.asList(QuoteSource.CATEGORIES).indexOf(mSource);
        mSourceSpinner.setSelection(Math.max(0, sourceIndex), false);

        setContentView(root);
        // 点标题栏收起 K 线详情浮窗
        applyImmersive();       // 横屏全屏，竖屏常规
        View titleBar = findViewById(androidx.appcompat.R.id.action_bar_container);
        if (titleBar != null) {
            titleBar.setClickable(true);
            titleBar.setOnClickListener(v -> {
                if (mChart != null) mChart.clearSelection();
            });
        }
        refreshIntervals(false);
        load();
    }

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        getMenuInflater().inflate(R.menu.market, menu);
        MenuItem versionItem = menu.findItem(R.id.action_version);
        if (versionItem != null) {
            String hash = BuildConfig.GIT_HASH;
            versionItem.setTitle("v" + BuildConfig.VERSION_NAME + " · "
                    + (hash.length() >= 8 ? hash.substring(0, 8) : hash));
        }
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        if (item.getItemId() == R.id.action_save_chart) {
            saveChart();
            return true;
        }
        if (item.getItemId() == R.id.action_version) {
            new AlertDialog.Builder(this)
                    .setTitle(R.string.market_version)
                    .setMessage(getString(R.string.market_version_detail,
                            BuildConfig.VERSION_NAME, BuildConfig.GIT_HASH))
                    .setPositiveButton(android.R.string.ok, null)
                    .show();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    private void saveChart() {
        if (mChart == null) return;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
                && ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            mPendingSaveChart = true;
            ActivityCompat.requestPermissions(this,
                    new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_SAVE_CHART);
            return;
        }
        doSaveChart();
    }

    private void doSaveChart() {
        Bitmap bitmap = mChart.exportBitmap();
        if (bitmap == null) {
            Toast.makeText(this, R.string.market_save_failed, Toast.LENGTH_SHORT).show();
            return;
        }
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(new Date());
        String code = TextUtils.isEmpty(mSymbol) ? "quote" : mSymbol.replaceAll("[^0-9A-Za-z]", "_");
        String title = code + "_" + mInterval + "_" + stamp;
        boolean ok;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ok = saveViaMediaStore(bitmap, title + ".png");
        } else {
            String uri = MediaStore.Images.Media.insertImage(
                    getContentResolver(), bitmap, title, "Device2Device");
            ok = uri != null;
        }
        bitmap.recycle();
        Toast.makeText(this, ok ? R.string.market_save_success : R.string.market_save_failed,
                Toast.LENGTH_SHORT).show();
    }

    /** Android 10+ 走 MediaStore，不需要存储权限，图片落到 Pictures/Device2Device */
    private boolean saveViaMediaStore(Bitmap bitmap, String fileName) {
        ContentValues values = new ContentValues();
        values.put(MediaStore.Images.Media.DISPLAY_NAME, fileName);
        values.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
        values.put(MediaStore.Images.Media.RELATIVE_PATH,
                Environment.DIRECTORY_PICTURES + "/Device2Device");
        values.put(MediaStore.Images.Media.IS_PENDING, 1);
        Uri uri = null;
        try {
            uri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
            if (uri == null) return false;
            try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                if (out == null) return false;
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
            }
            values.clear();
            values.put(MediaStore.Images.Media.IS_PENDING, 0);
            getContentResolver().update(uri, values, null, null);
            return true;
        } catch (Exception e) {
            if (uri != null) getContentResolver().delete(uri, null, null);
            return false;
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_SAVE_CHART) return;
        mPendingSaveChart = false;
        if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            doSaveChart();
        } else {
            Toast.makeText(this, R.string.market_save_failed, Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        startAutoRefresh();     // 开关是从 preferences 恢复的，回到前台接着按它走
    }

    @Override
    protected void onPause() {
        super.onPause();
        // 页面不可见就停止轮询：后台刷新拿到的结果只会打到看不见的界面上，白白耗流量和电
        savePrefs();
        stopAutoRefresh();
    }

    /** 起/停都做成幂等的，任何时候重复调用队列里都只留一个定时任务 */
    private void startAutoRefresh() {
        mHandler.removeCallbacks(mRefreshRunnable);
        if (mAutoRefresh && !isFinishing()) mHandler.postDelayed(mRefreshRunnable, refreshInterval());
    }

    private void stopAutoRefresh() {
        mHandler.removeCallbacks(mRefreshRunnable);
    }

    /**
     * 小部件某一行点进来时，若行情页已在栈里（CLEAR_TOP 复用 / singleTop），
     * 新 intent 会走这里而不是 onCreate，也要切到点击的那个标的。
     */
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        MarketWidgetProvider.applyLaunchInterval(this, intent);
        if (MarketWidgetProvider.applyLaunchSymbol(this, intent)) {
            restorePrefs();
            applyLaunchSymbolToUi(intent.getStringExtra(MarketWidgetProvider.EXTRA_NAME));
        }
    }

    /** 把当前标的写回输入框与数据源下拉，并立刻重新取数 */
    private void applyLaunchSymbolToUi(String launchName) {
        if (mSymbolEdit != null) {
            mSymbolEdit.setText(mSymbol);
            mSymbolEdit.setSelection(mSymbol == null ? 0 : mSymbol.length());
        }
        int sourceIndex = Arrays.asList(QuoteSource.CATEGORIES).indexOf(mSource);
        if (mSourceSpinner != null) {
            mSourceSpinner.setSelection(Math.max(0, sourceIndex), false);
        }
        if (launchName != null && !launchName.isEmpty()) {
            applyName(mSymbol, launchName);
            // 这次没带名称：留在标题上的还是上一只票的名字，先摘掉
        } else {
            mName = "";
            mNameCode = "";
            if (mChart != null) mChart.setName("");
        }
        refreshIntervals(false);
        load();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        // 序号一跳，所有在途回调都因轮次过期被丢弃，不会再打到半销毁的 Activity 上
        savePrefs();
        mLoadSeq++;
        dismissPickDialog();
        mAutoRefresh = false;
        mHandler.removeCallbacks(mRefreshRunnable);
    }
    // ===== 记忆上次选择 =====
    private void restorePrefs() {
        // 历史版本存的是单源 id（tencent/gold/crude...），先归并到合并类目；
        // 仍不在入口列表里的（如已下线的 okx）回落 auto
        SharedPreferences prefs = getSharedPreferences(PREF, MODE_PRIVATE);
        mSource = QuoteSource.toCategory(prefs.getString(K_SOURCE, QuoteSource.AUTO));
        if (!Arrays.asList(QuoteSource.CATEGORIES).contains(mSource)) mSource = QuoteSource.AUTO;
        mInterval = prefs.getString(K_INTERVAL, "1d");
        mSymbol = prefs.getString(K_SYMBOL, QuoteSource.defaultSymbol(mSource));
        mAutoRefresh = prefs.getBoolean(K_AUTO, false);
        int savedMarks = prefs.getInt(K_MARKS, -1);
        if (savedMarks != -1 && (savedMarks & MARKS_TAG) != 0) {
            mEnabledMarks = savedMarks & KLineView.allMarks();
        } else if (savedMarks != -1) {
            mEnabledMarks = (savedMarks & KLineView.allMarks()) | KLineView.overlayMask();
        } else if (prefs.contains(K_NINE)) {
            // 兼容旧版本总开关：旧用户选择全开/全关保持原样。
            boolean oldOn = prefs.getBoolean(K_NINE, true);
            mEnabledMarks = oldOn ? KLineView.allMarks() : KLineView.overlayMask();
        } else {
            // 新安装默认只显示常用信号，减少标记重叠。
            mEnabledMarks = KLineView.defaultMarks();
        }
        mRefresh = prefs.getString(K_REFRESH, "auto");
        mBarLimit = prefs.getInt(K_BARS, DEFAULT_BARS);
        if (barLimitIndex(mBarLimit) < 0) mBarLimit = DEFAULT_BARS;
        // 名字本本里有这只票就先把名字顶上，不必等网络反查
        if (!Arrays.asList(REFRESH_CODES).contains(mRefresh)) mRefresh = "auto";
        mNameCode = digitsOf(mSymbol);
        String known = nameOf(prefs, mSymbol);
        mName = known == null ? "" : known;
    }

    private void savePrefs() {
        SharedPreferences prefs = getSharedPreferences(PREF, MODE_PRIVATE);
        prefs.edit()
                .putString(K_SOURCE, mSource)
                .putString(K_INTERVAL, mInterval)
                .putString(K_SYMBOL, symbolText())
                .putBoolean(K_AUTO, mAutoRefresh)
                .putInt(K_MARKS, mEnabledMarks | MARKS_TAG)
                .putString(K_REFRESH, mRefresh)
                .putInt(K_BARS, mBarLimit)
                .apply();
    }

    /** 按当前日间 / 夜间模式取整套行情配色；深浅模式切换时 Activity 会重建，这里会重新走一遍 */
    private void applyPalette() {
        mPalette = MarketPalette.of(this);
        C_BG = mPalette.bg;
        C_FIELD = mPalette.panel;
        C_FIELD_STROKE = mPalette.stroke;
        C_BTN = mPalette.panel;
        C_BTN_STROKE = mPalette.stroke;
        C_BTN_PRESSED = mPalette.panelPressed;
        C_BTN_PRESSED_STROKE = mPalette.strokePressed;
        C_PRIMARY = mPalette.accent;
        C_PRIMARY_PRESSED = mPalette.accentPressed;
        C_ON_PRIMARY = mPalette.onAccent;
        C_ON = mPalette.on;
        C_ON_PRESSED = mPalette.onPressed;
        C_ON_TEXT = mPalette.onText;
        C_TEXT = mPalette.text;
        C_TEXT_DIM = mPalette.textDim;
        C_TEXT_HINT = mPalette.textHint;
        C_EDIT_HINT = mPalette.textHint;
    }
    // ===== 界面构建 =====
    /** 1 分钟这种超短周期改画折线（分时）：同屏几百根蜡烛过密，折线更易读趋势 */
    private boolean isMinuteInterval() {
        return "1m".equals(mInterval);
    }

    private LinearLayout buildSelectRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        boolean landscape = getResources().getConfiguration().orientation
                == Configuration.ORIENTATION_LANDSCAPE;
        int ctrlH = landscape ? dp(30) : dp(38);

        mSourceSpinner = spinner(QuoteSource.CATEGORIES.length);
        String[] sourceLabels = new String[QuoteSource.CATEGORIES.length];
        for (int i = 0; i < QuoteSource.CATEGORIES.length; i++) {
            sourceLabels[i] = QuoteSource.label(QuoteSource.CATEGORIES[i]);
        }
        mSourceSpinner.setAdapter(adapter(sourceLabels));
        mSourceSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                String source = QuoteSource.CATEGORIES[position];
                if (source.equals(mSource)) return;
                // 换数据源=换一套指标口径（有无成交量都可能变），副图选择回到该源默认
                // 商品源：默认标的直接进编辑框（可看可改）；其它源清空，只留该源代码写法的提示
                mSource = source;
                mChart.resetPanelChoice();
                String defaultSym = QuoteSource.isCommodity(mSource)
                        ? QuoteSource.defaultSymbol(mSource) : "";
                mSymbolEdit.setText(defaultSym);
                if (!defaultSym.isEmpty()) {
                    mSymbolEdit.setSelection(defaultSym.length());
                }
                mSymbolEdit.setHint(QuoteSource.symbolHint(mSource));
                mName = "";
                mChart.setName("");
                savePrefs();
                refreshIntervals(true);
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });

        mIntervalSpinner = spinner(QuoteSource.SOURCES.length);
        mIntervalSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
                // 重建下拉时 Spinner 补发的选中事件不算用户操作，直接忽略；
                // 收到期望下标说明重建已落地，立刻放行，避免把用户真正的操作一起吞掉
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (mIntervalRebuilding) {
                    if (position == mExpectedIntervalIndex) mIntervalRebuilding = false;
                    return;
                // 下拉里是「季K/年K」这类中文名，周期值要按下标从 mIntervals 回取
                }
                if (mIntervals == null || position < 0 || position >= mIntervals.length) return;
                String interval = mIntervals[position];
                if (interval.equals(mInterval)) return;
                mInterval = interval;
                savePrefs();
                load();
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });

        // 第一行第三格放自动更新开关（跟随时段已移入设置弹窗）
        mAutoRefreshBtn = autoRefreshButton();

        LinearLayout.LayoutParams sourceLp = new LinearLayout.LayoutParams(0, ctrlH, 1f);
        LinearLayout.LayoutParams intervalLp = new LinearLayout.LayoutParams(0, ctrlH, 0.6f);
        intervalLp.setMargins(dp(6), 0, 0, 0);
        LinearLayout.LayoutParams autoLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ctrlH);
        autoLp.setMargins(dp(6), 0, 0, 0);
        row.addView(mSourceSpinner, sourceLp);
        row.addView(mIntervalSpinner, intervalLp);
        row.addView(mAutoRefreshBtn, autoLp);
        return row;
    }

    /** 第二行：代码输入 + 查询 + 自动更新 */
    private LinearLayout buildSymbolRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        boolean landscape = getResources().getConfiguration().orientation
                == Configuration.ORIENTATION_LANDSCAPE;
        int ctrlH = landscape ? dp(30) : dp(38);
        int rowPad = landscape ? dp(2) : dp(6);
        row.setPadding(0, rowPad, 0, rowPad);

        mSymbolEdit = new EditText(this);
        mSymbolEdit.setBackground(rounded(C_FIELD, C_FIELD_STROKE));
        mSymbolEdit.setHint(QuoteSource.symbolHint(mSource));
        mSymbolEdit.setSingleLine();
        mSymbolEdit.setTextColor(C_TEXT);
        mSymbolEdit.setHintTextColor(C_EDIT_HINT);
        mSymbolEdit.setTextSize(13);
        mSymbolEdit.setPadding(dp(8), landscape ? dp(3) : dp(8), dp(8), landscape ? dp(3) : dp(8));
        if (!TextUtils.isEmpty(mSymbol)) {
            mSymbolEdit.setText(mSymbol);
            mSymbolEdit.setSelection(mSymbol.length());
        }
        mSymbolEdit.setOnEditorActionListener((v, actionId, event) -> {
            load();
            return true;
        });
        LinearLayout.LayoutParams editLp = new LinearLayout.LayoutParams(0, ctrlH, 1f);
        row.addView(mSymbolEdit, editLp);

        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ctrlH);
        btnLp.setMargins(dp(6), 0, 0, 0);
        row.addView(primaryButton("查询", v -> load()), btnLp);
        // 九转与反弹共用一个开关：两者都是「在K线上标信号」，一起开一起关比各占一个按钮清爽
        mNineBtn = new TextView(this);
        mNineBtn.setGravity(Gravity.CENTER);
        mNineBtn.setTextSize(13);
        mNineBtn.setPadding(dp(10), 0, dp(10), 0);
        mNineBtn.setClickable(true);
        mNineBtn.setFocusable(true);
        mNineBtn.setOnClickListener(v -> showMarksDialog());
        row.addView(mNineBtn, btnLp);
        updateMarksBtn();
        // 设置放最右：跟随时段与每次加载根数都收进弹窗
        row.addView(settingsButton(), btnLp);
        return row;
    }

    private void buildChart(LinearLayout root) {
        mChart = new KLineView(this);
        mChart.setPalette(mPalette);      // K线坐标/均线/涨跌一整套跟着日间或夜间走
        mChart.setLineMode(isMinuteInterval());
        mChart.setEnabledMarks(mEnabledMarks);
        root.addView(mChart, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
    }

    private LinearLayout buildBottom() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setClickable(true);
        box.setOnClickListener(v -> {
            if (mChart != null) mChart.clearSelection();
        // 固定高度占位防图表抖动：竖屏各两行，横屏各一行
        });
        boolean landscape = getResources().getConfiguration().orientation
                == Configuration.ORIENTATION_LANDSCAPE;
        int lines = landscape ? 1 : 2;
        mStatus = new TextView(this);
        mStatus.setTextColor(C_TEXT_DIM);
        mStatus.setTextSize(11);
        mStatus.setText(R.string.market_loading);
        // 行高按真实字高算（跟随系统字号），否则放大字体后固定 16dp 装不下，两行会挤在一起
        mStatus.setIncludeFontPadding(false);
        Paint.FontMetrics fm = mStatus.getPaint().getFontMetrics();
        int rowHeight = ((int) Math.ceil(fm.descent - fm.ascent) + dp(2)) * lines;
        mStatus.setHeight(rowHeight);
        mStatus.setGravity(Gravity.CENTER_VERTICAL);
        mStatus.setMaxLines(lines);
        mStatus.setEllipsize(TextUtils.TruncateAt.END);
        mHint = new TextView(this);
        mHint.setTextColor(C_TEXT_HINT);
        mHint.setTextSize(11);
        mHint.setText(R.string.market_hint);
        mHint.setIncludeFontPadding(false);
        mHint.setHeight(rowHeight);
        mHint.setGravity(Gravity.CENTER_VERTICAL);
        mHint.setMaxLines(lines);
        mHint.setEllipsize(TextUtils.TruncateAt.END);

        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        statusRow.addView(mStatus, new LinearLayout.LayoutParams(0, rowHeight, 1f));
        if (landscape) {
            TextView save = new TextView(this);
            save.setText(R.string.market_save_image);
            save.setTextColor(C_TEXT);
            save.setTextSize(11);
            save.setGravity(Gravity.CENTER);
            save.setPadding(dp(8), 0, dp(8), 0);
            save.setBackground(buttonBg(C_BTN, C_BTN_STROKE, C_BTN_PRESSED, C_BTN_PRESSED_STROKE));
            save.setClickable(true);
            save.setFocusable(true);
            save.setOnClickListener(v -> saveChart());
            LinearLayout.LayoutParams saveLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, rowHeight);
            saveLp.setMargins(dp(6), 0, dp(32), 0);   // 横屏沉浸模式下离右边缘再收一点
            statusRow.addView(save, saveLp);
        }
        box.addView(statusRow);
        box.addView(mHint);
        return box;
    }

    /** 横屏全屏：隐系统栏，下滑临时呼出；竖屏恢复常规 */
    private void applyImmersive() {
        Window window = getWindow();
        WindowInsetsControllerCompat insets =
                WindowCompat.getInsetsController(window, window.getDecorView());
        boolean landscape = getResources().getConfiguration().orientation
                == Configuration.ORIENTATION_LANDSCAPE;
        WindowCompat.setDecorFitsSystemWindows(window, !landscape);
        if (landscape) {
            insets.hide(WindowInsetsCompat.Type.systemBars());
            insets.setSystemBarsBehavior(
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        } else {
            insets.show(WindowInsetsCompat.Type.systemBars());
        }
    }

    /** 折叠开关行：横屏常驻并靠右，竖屏不显示（始终展开） */
    private TextView buildFoldButton() {
        TextView fold = new TextView(this);
        fold.setTextSize(12);
        fold.setTextColor(C_TEXT_DIM);
        fold.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
        fold.setPadding(dp(4), dp(1), dp(4), dp(1));
        fold.setClickable(true);
        fold.setOnClickListener(v -> {
            mRowsExpanded = !mRowsExpanded;
            applyFoldState();
        });
        return fold;
    }

    /** 横屏默认折叠选择区，竖屏强制展开 */
    private void applyFoldState() {
        boolean landscape = getResources().getConfiguration().orientation
                == Configuration.ORIENTATION_LANDSCAPE;
        if (!landscape) {
            mFoldBtn.setVisibility(View.GONE);
            mSelectRow.setVisibility(View.VISIBLE);
            mSymbolRow.setVisibility(View.VISIBLE);
            return;
        }
        mFoldBtn.setVisibility(View.VISIBLE);
        mFoldBtn.setText(mRowsExpanded ? "▾ 收起" : "▸ 展开");
        int rowVisibility = mRowsExpanded ? View.VISIBLE : View.GONE;
        mSelectRow.setVisibility(rowVisibility);
        mSymbolRow.setVisibility(rowVisibility);
    }

    private AppCompatSpinner spinner(int items) {
        AppCompatSpinner spinner = new AppCompatSpinner(this);
        spinner.setBackground(rounded(C_FIELD, C_FIELD_STROKE));
        spinner.setPopupBackgroundDrawable(new ColorDrawable(C_FIELD));
        spinner.setMinimumHeight(0);   // 横屏压缩高度时别被默认 minHeight 顶回去
        return spinner;
    }

    /** 收起态用带箭头的布局，展开后的列表项用无箭头布局 */
    private ArrayAdapter<String> adapter(String[] items) {
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this,
                R.layout.item_market_spinner_selected, items);
        adapter.setDropDownViewResource(R.layout.item_market_spinner);
        return adapter;
    }

    /** 主按钮：青绿实心（项目主强调色） */
    private TextView primaryButton(String text, View.OnClickListener listener) {
        TextView button = new TextView(this);
        button.setText(text);
        button.setGravity(Gravity.CENTER);
        button.setTextColor(C_ON_PRIMARY);
        button.setTextSize(13);
        button.setPadding(dp(14), 0, dp(14), 0);
        button.setBackground(buttonBg(C_PRIMARY, 0, C_PRIMARY_PRESSED, 0));
        button.setOnClickListener(listener);
        return button;
    }

    /** 第一行第三格：自动更新开关（关=描边灰，开=橙色实心） */
    private TextView autoRefreshButton() {
        TextView button = new TextView(this);
        button.setGravity(Gravity.CENTER);
        button.setTextSize(12);
        button.setPadding(dp(6), 0, dp(6), 0);
        applyAutoRefreshStyle(button);
        button.setClickable(true);
        button.setFocusable(true);
        button.setOnClickListener(v -> {
            mAutoRefresh = !mAutoRefresh;
            if (mAutoRefresh) startAutoRefresh();
            else stopAutoRefresh();
            applyAutoRefreshStyle(button);
            savePrefs();
        });
        return button;
    }

    private void applyAutoRefreshStyle(TextView button) {
        button.setText(mAutoRefresh ? "自动更新 开" : "自动更新 关");
        button.setTextColor(mAutoRefresh ? C_ON_TEXT : C_TEXT);
        button.setBackground(mAutoRefresh
                ? buttonBg(C_ON, 0, C_ON_PRESSED, 0)
                : buttonBg(C_BTN, C_BTN_STROKE, C_BTN_PRESSED, C_BTN_PRESSED_STROKE));
    }

    /** 第二行最右：设置入口（跟随时段 + 每次加载根数） */
    private TextView settingsButton() {
        TextView button = new TextView(this);
        button.setText(R.string.market_settings);
        button.setGravity(Gravity.CENTER);
        button.setTextSize(12);
        button.setPadding(dp(10), 0, dp(10), 0);
        button.setTextColor(C_TEXT);
        button.setBackground(buttonBg(C_BTN, C_BTN_STROKE, C_BTN_PRESSED, C_BTN_PRESSED_STROKE));
        button.setClickable(true);
        button.setFocusable(true);
        button.setOnClickListener(v -> showSettingsDialog());
        return button;
    }

    /** 根数档位在 BAR_LIMITS 中的下标，找不到返回 -1 */
    private int barLimitIndex(int value) {
        for (int i = 0; i < BAR_LIMITS.length; i++) {
            if (BAR_LIMITS[i] == value) return i;
        }
        return -1;
    }

    /** 设置弹窗：跟随时段 + 每次加载根数；确定后统一应用并按需重新取数 */
    private void showSettingsDialog() {
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(16), dp(8), dp(16), dp(4));

        // 跟随时段（刷新间隔）单选
        TextView refreshTitle = new TextView(this);
        refreshTitle.setText(R.string.market_settings_refresh_title);
        refreshTitle.setTextSize(13);
        refreshTitle.setTextColor(C_TEXT);
        refreshTitle.setPadding(0, dp(2), 0, dp(2));
        content.addView(refreshTitle, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 跟随时段（刷新间隔）单选：两列排布，每项约半宽，避免「跟随时段」等文字换行。
        // RadioButton 嵌在 LinearLayout 里时 RadioGroup 不互斥，故手动维护互斥与选中下标。
        final RadioButton[] refreshButtons = new RadioButton[REFRESH_CODES.length];
        final int[] refreshChecked = {Math.max(0, Arrays.asList(REFRESH_CODES).indexOf(mRefresh))};
        LinearLayout refreshContainer = new LinearLayout(this);
        refreshContainer.setOrientation(LinearLayout.VERTICAL);
        for (int row = 0; row < REFRESH_CODES.length; row += 2) {
            LinearLayout line = new LinearLayout(this);
            line.setOrientation(LinearLayout.HORIZONTAL);
            for (int col = 0; col < 2 && row + col < REFRESH_CODES.length; col++) {
                int idx = row + col;
                RadioButton rb = new RadioButton(this);
                rb.setText(REFRESH_LABELS[idx]);
                rb.setTextSize(13);
                rb.setTextColor(C_TEXT);
                rb.setMinimumWidth(dp(90));
                rb.setPadding(dp(2), dp(1), dp(2), dp(1));
                rb.setChecked(idx == refreshChecked[0]);   // 设初值在挂监听之前，避免误触发互斥
                final int myIdx = idx;
                rb.setOnCheckedChangeListener((buttonView, isChecked) -> {
                    if (!isChecked) return;
                    refreshChecked[0] = myIdx;
                    for (int j = 0; j < refreshButtons.length; j++) {
                        if (j != myIdx && refreshButtons[j] != null) refreshButtons[j].setChecked(false);
                    }
                });
                refreshButtons[idx] = rb;
                line.addView(rb, new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            }
            refreshContainer.addView(line, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        content.addView(refreshContainer, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 每次加载根数说明
        TextView hint = new TextView(this);
        hint.setText(R.string.market_settings_bars_hint);
        hint.setTextSize(12);
        hint.setTextColor(C_TEXT_DIM);
        hint.setPadding(0, dp(6), 0, dp(2));
        content.addView(hint, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 根数单选：两列排布，选中态跟随当前值。
        // RadioButton 嵌在 LinearLayout 里时 RadioGroup 不会对它们做互斥（只管直接子 View），
        // 故这里手动维护互斥与选中下标，确定时直接读下标取档位。
        final RadioButton[] barsButtons = new RadioButton[BAR_LIMITS.length];
        final int[] barsChecked = {Math.max(0, barLimitIndex(mBarLimit))};
        LinearLayout barsContainer = new LinearLayout(this);
        barsContainer.setOrientation(LinearLayout.VERTICAL);
        for (int row = 0; row < BAR_LIMITS.length; row += 2) {
            LinearLayout line = new LinearLayout(this);
            line.setOrientation(LinearLayout.HORIZONTAL);
            for (int col = 0; col < 2 && row + col < BAR_LIMITS.length; col++) {
                int idx = row + col;
                RadioButton rb = new RadioButton(this);
                rb.setText(String.valueOf(BAR_LIMITS[idx]));
                rb.setTextSize(13);
                rb.setTextColor(C_TEXT);
                rb.setMinimumWidth(dp(80));
                rb.setPadding(dp(2), dp(1), dp(2), dp(1));
                rb.setChecked(idx == barsChecked[0]);   // 设初值在挂监听之前，避免误触发互斥
                final int myIdx = idx;
                rb.setOnCheckedChangeListener((buttonView, isChecked) -> {
                    if (!isChecked) return;
                    barsChecked[0] = myIdx;
                    for (int j = 0; j < barsButtons.length; j++) {
                        if (j != myIdx && barsButtons[j] != null) barsButtons[j].setChecked(false);
                    }
                });
                barsButtons[idx] = rb;
                line.addView(rb, new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            }
            barsContainer.addView(line, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        content.addView(barsContainer, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ScrollView scroll = new ScrollView(this);
        scroll.addView(content);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setPadding(dp(12), dp(8), dp(12), dp(12));
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(0, dp(32), 1f);
        btnLp.setMargins(dp(4), 0, dp(4), 0);
        final AlertDialog[] ref = new AlertDialog[1];
        actions.addView(dialogButton(getString(R.string.action_cancel), false,
                v -> ref[0].dismiss()), btnLp);
        actions.addView(dialogButton(getString(android.R.string.ok), true, v -> {
            String newRefresh = REFRESH_CODES[refreshChecked[0]];
            boolean refreshChanged = !newRefresh.equals(mRefresh);
            mRefresh = newRefresh;
            int newLimit = BAR_LIMITS[barsChecked[0]];
            boolean limitChanged = newLimit != mBarLimit;
            mBarLimit = newLimit;
            savePrefs();
            if (refreshChanged && mAutoRefresh) startAutoRefresh();  // 时段变了按新间隔续跑
            ref[0].dismiss();
            if (limitChanged) load();       // 根数变了才重新取数
        }), btnLp);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(actions, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ref[0] = new AlertDialog.Builder(this)
                .setTitle(R.string.market_settings_title)
                .setView(root)
                .create();
        ref[0].show();
    }

    private void updateMarksBtn() {
        if (mNineBtn == null) return;
        int count = Integer.bitCount(mEnabledMarks & KLineView.allMarks());
        mNineBtn.setText(getString(R.string.market_marks_button, count, KLineView.signalCount()));
        boolean on = count > 0;
        mNineBtn.setTextColor(on ? C_ON_TEXT : C_TEXT);
        mNineBtn.setBackground(on
                ? buttonBg(C_ON, 0, C_ON_PRESSED, 0)
                : buttonBg(C_BTN, C_BTN_STROKE, C_BTN_PRESSED, C_BTN_PRESSED_STROKE));
    }

    /** 多选对话框：勾选一类就是单选，勾多类就是多选；全选 / 清空只改勾选，确定后才应用 */
    private void showMarksDialog() {
        String[] labels = KLineView.signalLabels();
        int[] markTextColors = new int[labels.length];
        for (int i = 0; i < labels.length; i++) {
            if (i < KLineView.markCount()) {
                markTextColors[i] = KLineView.signalColor(i, mPalette.up, mPalette.down);
            } else {
                markTextColors[i] = i % 2 == 0 ? mPalette.bollUpper : mPalette.bollLower;
            }
        }
        CheckBox[] boxes = new CheckBox[labels.length];
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(dp(16), dp(8), dp(16), dp(8));
        for (int i = 0; i < labels.length; i += 2) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            for (int j = i; j < Math.min(i + 2, labels.length); j++) {
                CheckBox box = new CheckBox(this);
                box.setText(labels[j]);
                box.setTextSize(13);
                box.setTextColor(markTextColors[j]);
                box.setPadding(0, dp(3), 0, dp(3));
                box.setMinHeight(dp(34));
                box.setChecked((mEnabledMarks & (1 << j)) != 0);
                row.addView(box, new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                boxes[j] = box;
            }
            list.addView(row, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        ScrollView scroll = new ScrollView(this);
        scroll.addView(list);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setPadding(dp(12), dp(10), dp(12), dp(12));   // 下巴留白
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(0, dp(32), 1f);
        btnLp.setMargins(dp(4), 0, dp(4), 0);
        final AlertDialog[] ref = new AlertDialog[1];
        actions.addView(dialogButton(getString(R.string.market_marks_all), false,
                v -> setAllChecked(boxes, true)), btnLp);
        actions.addView(dialogButton(getString(R.string.action_clear), false,
                v -> setAllChecked(boxes, false)), btnLp);
        actions.addView(dialogButton(getString(R.string.action_cancel), false,
                v -> ref[0].dismiss()), btnLp);
        actions.addView(dialogButton(getString(android.R.string.ok), true, v -> {
            int mask = 0;
            for (int i = 0; i < boxes.length; i++) {
                if (boxes[i].isChecked()) mask |= 1 << i;
            }
            applyMarks(mask);
            ref[0].dismiss();
        }), btnLp);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int height = Math.min(dp(480), getResources().getDisplayMetrics().heightPixels - dp(140));
        content.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, height));
        content.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        content.addView(actions, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ref[0] = new AlertDialog.Builder(this)
                .setTitle(R.string.market_marks_title)
                .setView(content)
                .create();
        ref[0].show();
    }

    private void setAllChecked(CheckBox[] boxes, boolean checked) {
        for (CheckBox box : boxes) box.setChecked(checked);
    }

    private TextView dialogButton(String text, boolean primary, View.OnClickListener listener) {
        TextView button = new TextView(this);
        button.setText(text);
        button.setGravity(Gravity.CENTER);
        button.setTextSize(11);
        button.setTextColor(primary ? C_ON_PRIMARY : C_TEXT);
        button.setPadding(dp(2), 0, dp(2), 0);
        button.setBackground(primary
                ? buttonBg(C_PRIMARY, 0, C_PRIMARY_PRESSED, 0)
                : buttonBg(C_BTN, C_BTN_STROKE, C_BTN_PRESSED, C_BTN_PRESSED_STROKE));
        button.setClickable(true);
        button.setFocusable(true);
        button.setOnClickListener(listener);
        return button;
    }

    private void applyMarks(int mask) {
        mEnabledMarks = mask & KLineView.allMarks();
        if (mChart != null) mChart.setEnabledMarks(mEnabledMarks);
        updateMarksBtn();
        savePrefs();
    }

    /** 周期列表随数据源重建，不支持的周期回落日线 */
    private void refreshIntervals(boolean reload) {
        String[] intervals = QuoteSource.intervals(mSource);
        mIntervals = intervals;
        String[] labels = new String[intervals.length];
        for (int i = 0; i < intervals.length; i++) labels[i] = QuoteSource.intervalLabel(intervals[i]);
        mIntervalRebuilding = true;
        mExpectedIntervalIndex = 0;
        mIntervalSpinner.setAdapter(adapter(labels));
        int index = 0;
        for (int i = 0; i < intervals.length; i++) {
            if (intervals[i].equals(mInterval)) index = i;
        }
            // 当前周期不被该数据源支持：回落到日线，都不支持就用第一项
        if (!mInterval.equals(intervals[index])) {
            index = -1;
            for (int i = 0; i < intervals.length; i++) {
                if ("1d".equals(intervals[i])) index = i;
            }
            if (index < 0) index = 0;
            mInterval = intervals[index];
        }
        mExpectedIntervalIndex = index;
        // 兜底：万一补发的选中事件迟迟不来（或顺序和预期不同），两帧后也必须放行
        mIntervalSpinner.setSelection(index, false);
        mIntervalSpinner.postDelayed(() -> mIntervalRebuilding = false, 200);
        if (mChart != null) mChart.setInterval(mInterval);
        if (mSymbolEdit != null) mSymbolEdit.setHint(QuoteSource.symbolHint(mSource));
        if (reload) load();
    }
    // ===== 取数 =====
    /** 周期显示文本：1d 之类原始值看不出是什么线，日K/周K 更直观，两者都给出来便于核对 */
    private String intervalText() {
        String label = QuoteSource.intervalLabel(mInterval);
        if (label == null || label.isEmpty()) return mInterval;
        return label;
    }

    /** 输入框内容（为空时按数据源默认标的） */
    private String symbolText() {
        String text = mSymbolEdit == null ? "" : mSymbolEdit.getText().toString().trim();
        return text.isEmpty() ? QuoteSource.defaultSymbol(mSource) : text;
    }

    /** 回调到达时页面是否还活着：旋转屏幕 / 深浅色重建 Activity 时 isFinishing() 仍是 false */
    private boolean alive() {
        return !isFinishing() && !isDestroyed();
    }

    /** 回调所属轮次是否仍是最新一轮 */
    private boolean isCurrent(int seq) {
        return seq == mLoadSeq;
    }

    /** 状态行只走这一个出口，顺带记下基准文案（市值到货时按它重拼） */
    private void setStatus(String text) {
        mStatusBase = text == null ? "" : text;
        if (mStatus != null) mStatus.setText(mStatusBase);
    }

    /** 查询：输入是名称/拼音时先搜索出代码，再按代码取K线 */
        // 上一次超过一分钟还没回调，多半是接口挂住或回调丢了；解锁，否则从此再也不刷新了
    private void load() {
        if (mLoading && System.currentTimeMillis() - mLoadStartAt > LOAD_STALE_MS) mLoading = false;
        if (mLoading) return;
        mLoading = true;
        mLoadStartAt = System.currentTimeMillis();
        final int seq = ++mLoadSeq;
        String input = symbolText();
        if (QuoteSource.needsSearch(input)) {
            setStatus("搜索中…  " + input);
            QuoteSource.searchSymbol(input, new QuoteSource.SearchCallback() {
                @Override
                public void onResult(List<Symbol> items) {
                    if (!isCurrent(seq)) return;      // 期间又换过标的，这次结果作废
                    mLoading = false;
                    if (!alive()) return;
                    if (items == null || items.isEmpty()) {
                        setStatus("未找到匹配的标的：" + input);
                        return;
                    }
                    if (items.size() == 1) {
                        applySymbol(items.get(0));
                        loadQuotes();
                    } else {
                        pickSymbol(items);
                    }
                }

                @Override
                public void onError(String message) {
                    if (!isCurrent(seq)) return;
                    mLoading = false;
                    if (!alive()) return;
                    setStatus("搜索失败：" + message);
                }
            });
            return;
        }
        loadQuotes();
    }

    /** 多个同名/近似标的时让用户选一个 */
    private void pickSymbol(List<Symbol> items) {
        if (!alive()) return;
        String[] labels = new String[items.size()];
        for (int i = 0; i < items.size(); i++) {
            Symbol s = items.get(i);
            boolean same = s.name == null || s.name.equalsIgnoreCase(s.code);
            labels[i] = same ? s.code : s.name + "  " + s.code;
        }
        dismissPickDialog();
        mPickDialog = new AlertDialog.Builder(this)
                .setTitle(R.string.title_select_symbol)
                .setItems(labels, (dialog, which) -> {
                    if (!alive()) return;
                    applySymbol(items.get(which));
                    loadQuotes();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 对话框挂在 Activity 的 window 上，Activity 一走它必须跟着走，否则 WindowLeaked */
    private void dismissPickDialog() {
        if (mPickDialog == null) return;
        if (mPickDialog.isShowing()) mPickDialog.dismiss();
        mPickDialog = null;
    }

    private void applySymbol(Symbol symbol) {
        mSymbolEdit.setText(symbol.code);
        mSymbolEdit.setSelection(symbol.code.length());
        // 搜到的是股票而当前数据源是商品/加密分类时，自动切回 A股类目，避免查不到
        applyName(symbol.code, symbol.name);
        if (!QuoteSource.accepts(mSource, symbol.code)) {
            mSource = QuoteSource.ASTOCK;
            int index = Arrays.asList(QuoteSource.CATEGORIES).indexOf(mSource);
            mSourceSpinner.setSelection(Math.max(0, index), false);
            mChart.resetPanelChoice();
            refreshIntervals(false);
        }
        savePrefs();
    }

    /**
     * 按代码取数（名称搜索完成后也走这里）。
     * 1 分钟这一档走当日分时：那时画出来的是今天开盘到现在的走势，而不是最近几百根分钟K线。
     */
    private void loadQuotes() {
        String symbol = symbolText();
        final int seq = mLoadSeq;
        mLoading = true;
        mLoadStartAt = System.currentTimeMillis();
        setStatus("加载中…  " + mSource + " / " + intervalText() + " / " + symbol);
        if (isMinuteInterval()) {
            QuoteSource.fetchIntraday(mSource, symbol, new QuoteSource.IntradayCallback() {
                @Override
                public void onResult(List<Quote> quotes, float prevClose) {
                    if (!isCurrent(seq)) return;
                    mLoading = false;
                    if (!alive()) return;
                    if (quotes == null || quotes.isEmpty()) {
                        setStatus("暂无分时数据");
                        return;
                    }
                    applyQuotes("分时", symbol, symbol, quotes, prevClose);
                }

                @Override
                public void onError(String message) {
                    if (!isCurrent(seq)) return;
                    mLoading = false;
                    if (!alive()) return;
                    setStatus("分时取数失败：" + message);
                }
            });
            return;
        }
        QuoteSource.load(mSource, symbol, mInterval, mBarLimit, new QuoteSource.Callback() {
            @Override
            public void onLoaded(String source, String code, List<Quote> quotes) {
                if (!isCurrent(seq)) return;      // 期间标的 / 周期已换，这次结果作废
                mLoading = false;
                if (!alive()) return;
                applyQuotes(source, symbol, code, quotes == null ? new ArrayList<>() : quotes, 0f);
            }

            @Override
            public void onFailed(String message) {
                if (!isCurrent(seq)) return;
                mLoading = false;
                if (!alive()) return;
                setStatus("查询失败：" + message);
            }
        });
    }

    /**
     * 取到数据之后的共同流程：代码回填 → 画到图上 → 反查名称 → 顺带刷新桌面那几个部件。
     *
     * 分时与K线唯一的差别是昨收：分时数据只含当天这一段，昨收在其之外，需另行给出
     * （见 {@code KLineView.setPrevClose}）；K线自己带着上一天，传 0 让它照旧回溯。
     */
    private void applyQuotes(String source, String wanted, String code, List<Quote> bars,
                             float prevClose) {
        if (!code.equals(wanted)) {          // 归一化后的代码回填输入框
            mSymbolEdit.setText(code);
            mSymbolEdit.setSelection(code.length());
        }
        mChart.setPrevClose(isMinuteInterval() ? prevClose : 0f);
        mChart.setLineMode(isMinuteInterval());
        // 标题第二行只留代码与周期：数据源是取数用哪条线路，不是看盘要看的信息
        mChart.setInterval(mInterval);
        mChart.setData(code + "  ·  " + intervalText(), bars);
        resolveName(code);
        setStatus(source + "  symbol=" + code + "  interval=" + intervalText()
                + "  " + (isMinuteInterval() ? "点数" : "bars") + "=" + bars.size()
                + "  " + span(bars));
        loadSnapshot(code);
        // 顺带刷新桌面上的行情小部件（未单独配置的实例跟随这里的标的）
        savePrefs();
        MarketWidgetProvider.pushUpdate(MarketActivity.this);
        MarketChartWidgetProvider.pushUpdate(MarketActivity.this);
        MarketHeatWidgetProvider.pushUpdate(MarketActivity.this);
    }

    /** 实时盘口：只换标的时清空旧快照 */
    private void loadSnapshot(String code) {
        if (mChart == null) return;
        final int seq = mLoadSeq;
        if (!code.equals(mSnapshotCode)) {
            mSnapshotCode = code;
            mChart.setSnapshot(null);
        }
        QuoteSource.fetchSnapshot(code, snapshot -> {
            if (!isCurrent(seq) || snapshot == null) return;
            if (!alive()) return;
            mChart.setSnapshot(snapshot);
                // 按基准文案重拼，不再往状态行上追加：自动更新每 15 秒来一次，追加会越加越长
            if (snapshot.totalCap > 0 && mStatus != null) {
                mStatus.setText(mStatusBase + "  市值 " + Snapshot.cap(snapshot.totalCap));
            }
        });
    }

    /**
     * 主图名称，按「已经知道 → 内置商品名 → 名字本本 → 网络反查」逐级兜底（异步，失败不影响K线）。
     *
     * 直接发一次反查时，反查挂了标题上就只剩一行代码 —— 从热力图、列表点进来时
     * 那些地方本来就有名称，白白可惜；也不能因为代码形态特殊（带后缀、非 A 股）
     * 就把已经知道的名字清掉，那是"有时只显示代码"的来源。
     */
    private void resolveName(String code) {
        if (mChart == null) return;
        final int seq = mLoadSeq;
        // 名字就是这个代码的，直接用；不必再去问一轮接口
        String digits = digitsOf(code);
        if (!digits.isEmpty() && mName != null && !mName.isEmpty() && digits.equals(mNameCode)) {
            mChart.setName(mName);
            return;
        }
        String alias = QuoteSource.aliasName(code);
        if (!alias.isEmpty()) {
            applyName(code, alias);
            return;
        }
        String cached = nameOf(getSharedPreferences(PREF, MODE_PRIVATE), code);
        if (cached != null && !cached.isEmpty()) {
            applyName(code, cached);
            return;
        // 走到这里说明确实不知道它叫什么；若标题上还留着上一只票的名字，先摘掉别串台
        }
        if (mName != null && !mName.isEmpty()) {
            mName = "";
            mNameCode = "";
            mChart.setName("");
        }
        if (digits.length() < 4 || digits.length() > 8) return;   // 认不出这只票，标题留代码本身即可
        QuoteSource.searchSymbol(digits, new QuoteSource.SearchCallback() {
            @Override
            public void onResult(List<Symbol> items) {
                if (!isCurrent(seq)) return;
                if (!alive() || items == null || items.isEmpty()) return;
                applyName(code, items.get(0).name);
            }

            @Override
                // 名称反查失败不打扰看盘
            public void onError(String message) {
            }
        });
    }

    /** 确认这个名字：写进标题，同时记进名字本本，下次不用联网也能显示 */
    private void applyName(String code, String name) {
        if (name == null || name.isEmpty()) return;
        mName = name;
        mNameCode = digitsOf(code);
        rememberName(code, name);
        if (mChart != null) mChart.setName(mName);
    }

    /** 记住这只票叫什么：按纯数字代码归档，sh600519 / 1.600519 / 600519 算同一条 */
    private void rememberName(String code, String name) {
        String digits = digitsOf(code);
        if (digits.isEmpty() || name == null || name.isEmpty()) return;
        SharedPreferences prefs = getSharedPreferences(PREF, MODE_PRIVATE);
        LinkedHashMap<String, String> map = readNames(prefs);
        if (name.equals(map.get(digits))) return;      // 没变化就别写盘
        map.put(digits, name);
        while (map.size() > NAMES_MAX) {
            String oldest = map.keySet().iterator().next();
            map.remove(oldest);
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> entry : map.entrySet()) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(entry.getKey()).append('=').append(entry.getValue());
        }
        prefs.edit().putString(K_NAMES, sb.toString()).apply();
    }

    private static String nameOf(SharedPreferences prefs, String code) {
        return readNames(prefs).get(digitsOf(code));
    }

    private static LinkedHashMap<String, String> readNames(SharedPreferences prefs) {
        LinkedHashMap<String, String> map = new LinkedHashMap<>();
        String raw = prefs.getString(K_NAMES, "");
        if (raw == null || raw.isEmpty()) return map;
        for (String line : raw.split("\n")) {
            int at = line.indexOf('=');
            if (at > 0) map.put(line.substring(0, at), line.substring(at + 1));
        }
        return map;
    }

    /** 从 sh600519 / 1.600519 这类代码里取出纯数字部分 */
    private static String digitsOf(String text) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= '0' && c <= '9') sb.append(c);
        }
        return sb.toString();
    }

    /** 数据实际跨度描述（对应脚本 span_text） */
    private static String span(List<Quote> quotes) {
        if (quotes == null || quotes.isEmpty()) return "无数据";
        return quotes.get(0).time + " ~ " + quotes.get(quotes.size() - 1).time;
    }

    /** 圆角矩形背景（替代 shape XML）；stroke 传 0 表示不描边 */
    private Drawable rounded(int fill, int stroke) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(fill);
        drawable.setCornerRadius(dp(6));
        if (stroke != 0) drawable.setStroke(Math.max(1, dp(1)), stroke);
        return drawable;
    }

    /** 按钮背景：按下态 + 常态（替代 selector XML） */
    private Drawable buttonBg(int fill, int stroke, int pressedFill, int pressedStroke) {
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_pressed}, rounded(pressedFill, pressedStroke));
        states.addState(new int[0], rounded(fill, stroke));
        return states;
    }

    private int dp(float value) {
        return (int) (value * getResources().getDisplayMetrics().density);
    }
}
