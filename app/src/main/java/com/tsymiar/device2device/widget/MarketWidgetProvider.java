package com.tsymiar.device2device.widget;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.View;
import android.widget.RemoteViews;

import androidx.core.content.ContextCompat;

import com.tsymiar.device2device.R;
import com.tsymiar.device2device.activity.MarketActivity;
import com.tsymiar.device2device.market.Quote;
import com.tsymiar.device2device.market.QuoteSource;
import com.tsymiar.device2device.market.QuoteSource.Symbol;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 行情桌面小部件（列表版）：一个部件里可以放多个标的（自选股 / 黄金 / 原油 / 加密货币混着也行）。
 *
 * - 每个小部件实例各自记一份标的列表（未配置时跟随行情页最近查看的标的）；
 * - 标的行装在 ListView 里，超出可视高度可以上下滚动（RemoteViews 里只有 AdapterView
 *   能滚动，ScrollView 会被拒绝加载），数据源是 {@link MarketWidgetService}；
 * - 每行名称下面用小字标出市场代码（sh600519 · 沪 / BTCUSDT · 加密货币）；
 * - 系统每 30 分钟兜底刷新一次（AppWidget 允许的最小间隔），点「刷新」可立即取数；
 * - 点某行进行情页对应标的，点空白处进行情页，行情页取数成功后也会顺带刷新小部件；
 * - 取数是异步的，用 goAsync() 撑住广播生命周期，避免进程被提前回收。
 *
 * 想看单个标的的走势曲线请用另一个部件 {@link MarketChartWidgetProvider}，
 * 两者共用标的配置与小工具类（fmtPrice / marketCode / now 等做成包可见就是为了这个）。
 */
public class MarketWidgetProvider extends AppWidgetProvider {

    /** 手动刷新（无界面交互的取数入口） */
    public static final String ACTION_REFRESH = "com.tsymiar.device2device.action.MARKET_WIDGET_REFRESH";

    private static final String TAG = "MarketWidget";

    /** 每个小部件实例的配置 */
    private static final String PREF_WIDGET = "market_widget_prefs";
    private static final String K_ITEMS = "items_";       // 多标的：一行一条，字段用 \t 分隔
    private static final String K_SOURCE = "source_";     // 单标的回退键（读不到列表时用）
    private static final String K_SYMBOL = "symbol_";
    private static final String K_NAME = "name_";

    /** 未单独配置的小部件跟随行情页（MarketActivity 用同一份 prefs） */
    private static final String PREF_APP = "market_prefs";
    private static final String K_APP_SOURCE = "source";
    private static final String K_APP_SYMBOL = "symbol";
    /** 小部件点击时带过来的周期，键名与行情页 K_INTERVAL 一致，restorePrefs 直接读 */
    private static final String K_APP_INTERVAL = "interval";

    /** 一个部件最多放几个标的：再多也塞不进桌面格子，取数也要翻倍 */
    public static final int MAX_ITEMS = 8;

    /** 只要最新价 + 前收盘；多取几根是为了「未来时间点被剔除」后仍有可比的前收盘 */
    private static final int BARS = 5;
    private static final String INTERVAL = "1d";

    /** 跳转行情页时带的标的（点小部件某一行用） */
    public static final String EXTRA_SOURCE = "market_widget_source";
    public static final String EXTRA_SYMBOL = "market_widget_symbol";
    public static final String EXTRA_NAME = "market_widget_name";
    /** 小部件自己的周期：点进去后行情页应停在同一周期，而不是上次页面里的周期 */
    public static final String EXTRA_INTERVAL = "market_widget_interval";

    /** goAsync 的兜底超时：网络异常时不至于一直挂着广播 */
    private static final long TIMEOUT_MS = 30000L;

    /**
     * 取数结果缓存：RemoteViews 的 ListView 只能从本进程的 Factory 取数据，
     * 所以先在这儿取好，再 notifyAppWidgetViewDataChanged 让列表重画。
     */
    private static final Map<Integer, List<Row>> sRows = new ConcurrentHashMap<>();
    private static final Map<Integer, Long> sStamp = new ConcurrentHashMap<>();
    /** 正在取数的部件：列表重新绑定频繁，避免同一批请求被重复发送 */
    private static final Set<Integer> sPending = Collections.newSetFromMap(new ConcurrentHashMap<Integer, Boolean>());
    /** 配置每变一次就加一代，旧请求的回调即使迟到也不能再写缓存/刷界面 */
    private static final Map<Integer, Long> sGeneration = new ConcurrentHashMap<>();
    /** 缓存多久算过期：列表重新绑定时据此补一次取数 */
    private static final long STALE_MS = 60000L;
    // 与小部件布局 / 行情页一致：文字色与涨跌色都取 color 资源，日间夜间自动切换
    // ===== 配置读写 =====
    /** 一个标的 */
    public static final class Item {
        public final String source;
        public final String symbol;
        public final String name;

        public Item(String source, String symbol, String name) {
            this.source = source == null ? QuoteSource.AUTO : source;
            this.symbol = symbol == null ? "" : symbol;
            this.name = name == null ? "" : name;
        }

        /** 显示名：没搜到名称就显示代码 */
        public String title() {
            return TextUtils.isEmpty(name) ? symbol : name;
        }

        /**
         * 「显示名 + 代码」拼一行：名称与代码完全一致（没名称时 title 回退成代码）就只出一份，
         * 别拼出 "BTCUSDT  BTCUSDT" 这种重复。编辑界面（列表 / 曲线部件配置页）统一走这里。
         */
        public String displayLabel() {
            String code = symbol == null ? "" : symbol.trim();
            return code.equalsIgnoreCase(title()) ? title() : title() + "  " + code;
        }

        /** 编辑界面整行文本：名称(+代码) + 数据源；源名与名称/代码重复时省掉 */
        public String detailLabel() {
            String text = displayLabel();
            String src = QuoteSource.label(source);
            if (!src.equalsIgnoreCase(title()) && !src.equalsIgnoreCase(symbol)) {
                text += " · " + src;
            }
            return text;
        }
    }

    /** 单个小部件的标的配置 */
    public static final class Config {
        public final List<Item> items;
        /** 首项快捷方式（兼容只有单个标的的场景） */
        public final String source;
        public final String symbol;
        public final String name;

        Config(List<Item> items) {
            this.items = items == null || items.isEmpty()
                    ? new ArrayList<>(fallbackItem(null, null))
                    : items;
            Item first = this.items.get(0);
            this.source = first.source;
            this.symbol = first.symbol;
            this.name = first.name;
        }
    }

    private static List<Item> fallbackItem(String source, String symbol) {
        List<Item> items = new ArrayList<>(1);
        if (TextUtils.isEmpty(symbol)) symbol = QuoteSource.defaultSymbol(
                TextUtils.isEmpty(source) ? QuoteSource.AUTO : source);
        items.add(new Item(TextUtils.isEmpty(source) ? QuoteSource.AUTO : source, symbol, ""));
        return items;
    }

    /** 配置变更 / 部件删除：作废旧代请求并清掉这一代的缓存 */
    static void invalidate(int... appWidgetIds) {
        if (appWidgetIds == null) return;
        for (int id : appWidgetIds) {
            sGeneration.put(id, generationOf(id) + 1);
            sPending.remove(id);
            sRows.remove(id);
            sStamp.remove(id);
        }
    }

    private static long generationOf(int appWidgetId) {
        Long generation = sGeneration.get(appWidgetId);
        return generation == null ? 0L : generation;
    }

    private static boolean isCurrent(int appWidgetId, long generation) {
        return generationOf(appWidgetId) == generation;
    }

    public static void saveItems(Context context, int appWidgetId, List<Item> items) {
        if (items == null || items.isEmpty()) return;
        List<Item> keep = items.size() > MAX_ITEMS ? new ArrayList<>(items.subList(0, MAX_ITEMS)) : items;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < keep.size(); i++) {
            Item it = keep.get(i);
            if (i > 0) sb.append('\n');
            sb.append(it.source).append('\t').append(it.symbol).append('\t').append(it.name);
        }
        // 配置变了：旧的价格缓存和正在跑的取数请求都作废，下次按新列表来
        // 单标的键同步写一份首项：其它读取点仍能拿到一个标的
        invalidate(appWidgetId);
        Item first = keep.get(0);
        context.getSharedPreferences(PREF_WIDGET, Context.MODE_PRIVATE).edit()
                .putString(K_ITEMS + appWidgetId, sb.toString())
                .putString(K_SOURCE + appWidgetId, first.source)
                .putString(K_SYMBOL + appWidgetId, first.symbol)
                .putString(K_NAME + appWidgetId, first.name)
                .apply();
    }

    /** 保留旧调用点：只配一个标的 */
    public static void saveConfig(Context context, int appWidgetId,
                                  String source, String symbol, String name) {
        List<Item> items = new ArrayList<>(1);
        items.add(new Item(source, symbol, name));
        saveItems(context, appWidgetId, items);
    }

    /** 读取标的列表；没配过就跟随行情页当前标的 */
    public static List<Item> readItems(Context context, int appWidgetId) {
        SharedPreferences w = context.getSharedPreferences(PREF_WIDGET, Context.MODE_PRIVATE);
        List<Item> items = parseItems(w.getString(K_ITEMS + appWidgetId, null));
        if (items.isEmpty()) {
            String source = w.getString(K_SOURCE + appWidgetId, null);
            String symbol = w.getString(K_SYMBOL + appWidgetId, null);
            String name = w.getString(K_NAME + appWidgetId, null);
            if (TextUtils.isEmpty(symbol)) {
                SharedPreferences app = context.getSharedPreferences(PREF_APP, Context.MODE_PRIVATE);
                source = app.getString(K_APP_SOURCE, QuoteSource.AUTO);
                symbol = app.getString(K_APP_SYMBOL, QuoteSource.defaultSymbol(source));
                name = "";
            }
            if (!TextUtils.isEmpty(symbol)) {
                items = new ArrayList<>(1);
                items.add(new Item(source, symbol, name));
            }
        }
        if (items.isEmpty()) items = fallbackItem(QuoteSource.AUTO, null);
        return items;
    }

    /** 读取配置；没配过就跟随行情页当前标的 */
    public static Config readConfig(Context context, int appWidgetId) {
        return new Config(readItems(context, appWidgetId));
    }

    private static List<Item> parseItems(String raw) {
        List<Item> items = new ArrayList<>();
        if (TextUtils.isEmpty(raw)) return items;
        String[] lines = raw.split("\n");
        for (String line : lines) {
            if (TextUtils.isEmpty(line)) continue;
            String[] f = line.split("\t", -1);
            if (f.length < 2 || TextUtils.isEmpty(f[1])) continue;
            items.add(new Item(f[0], f[1], f.length > 2 ? f[2] : ""));
            if (items.size() >= MAX_ITEMS) break;
        }
        return items;
    }

    @Override
    public void onDeleted(Context context, int[] appWidgetIds) {
        super.onDeleted(context, appWidgetIds);
        invalidate(appWidgetIds);
        clearPrefs(context, appWidgetIds);
    }

    /**
     * 清掉某几个部件的配置。
     *
     * 两个部件共用一份 prefs（key 都按 widgetId 区分）：曲线部件删掉自己时也走这里，
     * 见 {@link MarketChartWidgetProvider#onDeleted} —— 否则其 {@code items_} 将残留在文件中。
     */
    static void clearPrefs(Context context, int[] appWidgetIds) {
        if (appWidgetIds == null) return;
        SharedPreferences.Editor editor =
                context.getSharedPreferences(PREF_WIDGET, Context.MODE_PRIVATE).edit();
        for (int id : appWidgetIds) {
            editor.remove(K_ITEMS + id).remove(K_SOURCE + id).remove(K_SYMBOL + id).remove(K_NAME + id);
        }
        editor.apply();
    }

    @Override
    public void onAppWidgetOptionsChanged(Context context, AppWidgetManager manager,
                                          int appWidgetId, Bundle newOptions) {
        // 用户拉伸部件后行数可能要变，直接走一次刷新（行数按新高度算）
        super.onAppWidgetOptionsChanged(context, manager, appWidgetId, newOptions);
        onUpdate(context, manager, new int[]{appWidgetId});
    }
    // ===== 广播入口 =====
    @Override
    public void onReceive(Context context, Intent intent) {
        super.onReceive(context, intent);      // 系统广播（APPWIDGET_UPDATE 等）按默认分发
        if (intent == null) return;
        if (ACTION_REFRESH.equals(intent.getAction())) {
            AppWidgetManager manager = AppWidgetManager.getInstance(context);
            int id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID,
                    AppWidgetManager.INVALID_APPWIDGET_ID);
            int[] ids;
            if (id != AppWidgetManager.INVALID_APPWIDGET_ID) {
                ids = new int[]{id};
            } else {
                ids = manager.getAppWidgetIds(
                        new ComponentName(context, MarketWidgetProvider.class));
            }
            for (int widgetId : ids) {
                WidgetSpin.spin(context, manager, widgetId, R.layout.widget_market_list);
            }
            onUpdate(context, manager, ids);
            return;
        // 深浅模式切换：行里的文字颜色是更新那一刻写死的，不重画就停在旧配色上。
        // 这个广播只投递给运行时注册的接收器（见 MarketWidgetApp），manifest 里收不到
        }
        if (Intent.ACTION_CONFIGURATION_CHANGED.equals(intent.getAction())) {
            repaintAll(context);
        }
    }

    /** 把所有实例按当前配置重画（数据走缓存，不联网） */
    public static void repaintAll(Context context) {
        AppWidgetManager manager = AppWidgetManager.getInstance(context);
        int[] ids = manager.getAppWidgetIds(
                new ComponentName(context, MarketWidgetProvider.class));
        if (ids == null || ids.length == 0) return;
        for (int widgetId : ids) {
            try {
                Long stamp = sStamp.get(widgetId);
                manager.updateAppWidget(widgetId,
                        baseViews(context, widgetId, readItems(context, widgetId),
                // 行也是 RemoteViews 里写死的颜色，让数据源按新配置重铺一遍
                                stamp == null ? "" : timeOf(stamp)));
                manager.notifyAppWidgetViewDataChanged(widgetId, R.id.widget_list);
            } catch (Throwable t) {
                Log.w(TAG, "list widget repaint failed", t);
            }
        }
    }

    @Override
    public void onUpdate(Context context, AppWidgetManager manager, int[] appWidgetIds) {
        if (context == null || manager == null || appWidgetIds == null || appWidgetIds.length == 0) {
            return;
        }
        final PendingResult pending = goAsync();
        final Batch batch = new Batch(pending, appWidgetIds.length);
        // 兜底：网络一直没回来也要结束广播
        batch.schedule(TIMEOUT_MS);

        for (int id : appWidgetIds) {
            refreshOne(context, manager, id, batch);
        }
    }

    /**
     * 刷新单个部件：先把列表按配置对齐（骨架）→ 取数 → 让列表重画。
     * 任何一步出错都要把原因写在部件上，不能让桌面那边崩掉（崩了的表现就是"加不上小部件"）。
     */
    private static void refreshOne(Context context, AppWidgetManager manager, int widgetId, Batch batch) {
        if (!sPending.add(widgetId)) {
            if (batch != null) batch.tick();
            return;
        }
        final long generation = generationOf(widgetId);
        try {
            final List<Item> items = readItems(context, widgetId);
            rowsFor(context, widgetId);     // 行数先按当前配置对齐，列表才会增删行
            manager.updateAppWidget(widgetId,
                    baseViews(context, widgetId, items, context.getString(R.string.market_loading)));
            // 同一批取数还没回来就别再发一遍（列表重绑、配置页刷新都会走到这里）
            manager.notifyAppWidgetViewDataChanged(widgetId, R.id.widget_list);

            fetchAll(context, manager, widgetId, items, generation, rows -> {
                if (!isCurrent(widgetId, generation)) {
                    if (batch != null) batch.tick();
                    return;
                }
                cacheRows(widgetId, rows);
                sPending.remove(widgetId);
                try {
                    manager.notifyAppWidgetViewDataChanged(widgetId, R.id.widget_list);
                    manager.updateAppWidget(widgetId, baseViews(context, widgetId, items, now()));
                } catch (Throwable t) {
                    Log.w(TAG, "widget render failed", t);
                }
                if (batch != null) batch.tick();
            });
        } catch (Throwable t) {
            Log.w(TAG, "widget update failed", t);
            if (isCurrent(widgetId, generation)) sPending.remove(widgetId);
            try {
                List<Item> items;
                try {
                    items = readItems(context, widgetId);
                } catch (Throwable ignored) {
                    items = new ArrayList<>();
                }
                manager.updateAppWidget(widgetId, baseViews(context, widgetId, items,
                        "加载失败：" + t.getClass().getSimpleName()));
            } catch (Throwable ignored) {
            }
            if (batch != null) batch.tick();
        }
    }

    /** 配置页 / 行情页直接刷新某个部件：不走广播，部分 ROM 会拦静态广播导致部件一直空着 */
    public static void refreshNow(Context context, int appWidgetId) {
        if (context == null || appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) return;
        refreshOne(context, AppWidgetManager.getInstance(context), appWidgetId, null);
    }

    /** 列表重新绑定时仅缓存过期才补取一次，避免每次滚动都去请求网络 */
    static void refreshIfStale(Context context, int widgetId) {
        if (context == null || widgetId == AppWidgetManager.INVALID_APPWIDGET_ID) return;
        Long stamp = sStamp.get(widgetId);
        if (stamp != null && System.currentTimeMillis() - stamp < STALE_MS) return;
        if (sPending.contains(widgetId)) return;      // 已经有一批在跑了
        refreshNow(context, widgetId);
    }

    /**
     * 列表要用的行数据：有缓存就用缓存，没有（进程刚起来）就按标的列表摆「加载中」。
     * 配置变更后按代码将旧价格对齐，以免顺序变化导致价格错位至其它标的。
     */
    static List<Row> rowsFor(Context context, int widgetId) {
        List<Item> items = readItems(context, widgetId);
        List<Row> cached = sRows.get(widgetId);
        if (cached != null && cached.size() == items.size()) {
            boolean same = true;
            for (int i = 0; i < items.size(); i++) {
                if (!cached.get(i).item.symbol.equals(items.get(i).symbol)) {
                    same = false;
                    break;
                }
            }
            if (same) return cached;
        }
        List<Row> fresh = new ArrayList<>(items.size());
        for (Item item : items) {
            Row hit = null;
            if (cached != null) {
                for (Row row : cached) {
                    if (row.item.symbol.equals(item.symbol) && row.item.source.equals(item.source)) {
                        hit = row;
                        break;
                    }
                }
            }
            fresh.add(hit != null ? hit : Row.loading(item));
        }
        sRows.put(widgetId, fresh);
        return fresh;
    }

    private static void cacheRows(int widgetId, Row[] rows) {
        cacheRows(widgetId, rows, true);
    }

    /** complete=false 只更新行内容，不写时间戳：部分标的回来不能把整批标记为「新鲜」 */
    private static void cacheRows(int widgetId, Row[] rows, boolean complete) {
        if (rows == null) return;
        sRows.put(widgetId, new ArrayList<>(Arrays.asList(rows)));
        if (complete) sStamp.put(widgetId, System.currentTimeMillis());
    }

    /**
     * 行情页：若是从小部件某一行跳进来的，就把那个标的设成当前标的。
     * 走 SharedPreferences 中转是因为行情页的「上次选择」也读这份 prefs，
     * 退出再进才会停在刚才看的标的上。
     *
     * @return true 表示这次 intent 里确实带了标的，调用方需要按它刷新界面
     */
    public static boolean applyLaunchSymbol(Context context, Intent intent) {
        if (context == null || intent == null) return false;
        String symbol = intent.getStringExtra(EXTRA_SYMBOL);
        if (TextUtils.isEmpty(symbol)) return false;
        String source = intent.getStringExtra(EXTRA_SOURCE);
        if (TextUtils.isEmpty(source)) source = QuoteSource.AUTO;
        context.getSharedPreferences(PREF_APP, Context.MODE_PRIVATE).edit()
                .putString(K_APP_SOURCE, source)
                .putString(K_APP_SYMBOL, symbol)
                .apply();
        applyLaunchInterval(context, intent);
        return true;
    }

    /**
     * 小部件带来的周期单独落地：点空白/标题这些不带标的的入口时也要把周期对齐。
     * 键名与行情页自己的 K_INTERVAL 一致，restorePrefs 直接读得到。
     */
    public static void applyLaunchInterval(Context context, Intent intent) {
        if (context == null || intent == null) return;
        String interval = intent.getStringExtra(EXTRA_INTERVAL);
        if (TextUtils.isEmpty(interval)) return;
        SharedPreferences prefs = context.getSharedPreferences(PREF_APP, Context.MODE_PRIVATE);
        String source = intent.getStringExtra(EXTRA_SOURCE);
        if (TextUtils.isEmpty(source)) source = prefs.getString(K_APP_SOURCE, QuoteSource.AUTO);
        String norm = QuoteSource.normalizeInterval(interval);
        if (!Arrays.asList(QuoteSource.intervals(source)).contains(norm)) norm = "1d";
        prefs.edit().putString(K_APP_INTERVAL, norm).apply();
        // 用掉即摘掉：任务从后台/最近任务再次打开时，不该被旧 intent 再把周期改回去。
        intent.removeExtra(EXTRA_INTERVAL);
    }

    /** 行情页取数成功后调用：让小部件跟着刷新 */
    public static void pushUpdate(Context context) {
        Intent intent = new Intent(context, MarketWidgetProvider.class).setAction(ACTION_REFRESH);
        context.sendBroadcast(intent);
    }
    // ===== 取数 =====
    /** 一个标的的取数结果（包可见：列表 Factory 要按位置取行） */
    static final class Row {
        final Item item;
        final boolean ok;
        final String price;
        final String change;
        final int color;          // 涨跌色资源 id，渲染时再 resolve
        final String error;

        Row(Item item, boolean ok, String price, String change, int color, String error) {
            this.item = item;
            this.ok = ok;
            this.price = price;
            this.change = change;
            this.color = color;
            this.error = error;
        }

        static Row loading(Item item) {
            return new Row(item, false, "…", "", R.color.market_flat, null);
        }

        /** 连标的都还没定下来时的占位行 */
        static Row placeholder(Context context) {
            String symbol = QuoteSource.defaultSymbol(QuoteSource.AUTO);
            return loading(new Item(QuoteSource.AUTO, symbol,
                    context == null ? "" : context.getString(R.string.market_loading)));
        }
    }

    private interface FetchCallback {
        void onDone(List<Quote> quotes, String error);
    }

    private interface RowsCallback {
        void onDone(Row[] rows);
    }

    /** 多个标的并发取数，按原顺序回填 */
    /**
     * 各标的并行取数，谁先回来就先把谁画上去。
     *
     * 等最后一个回来才统一刷一次时，标的越多等待感越明显（一个慢接口能把整块拖住几十秒），
     * 而且用户看到的是「卡住 → 忽然全部跳出来」。所以每回来一个就把缓存里对应那一行的数据换掉、
     * 再 notify 一次列表，界面是「一条条按获取顺序跳出来」，没回来的那几行还是「加载中」。
     */
    private static void fetchAll(Context context, AppWidgetManager manager, int widgetId,
                                 List<Item> items, final long generation,
                                 final RowsCallback callback) {
        final Row[] rows = new Row[Math.max(1, items.size())];
        final AtomicInteger left = new AtomicInteger(items.size());
        for (int i = 0; i < items.size(); i++) {
            final int index = i;
            final Item item = items.get(i);
            rows[index] = Row.loading(item);
            fetch(context, item, (quotes, error) -> {
                if (!isCurrent(widgetId, generation)) return;
                rows[index] = rowOf(item, quotes, error);
                cacheRows(widgetId, rows, false);
                try {
                    manager.notifyAppWidgetViewDataChanged(widgetId, R.id.widget_list);
                } catch (Throwable t) {
                    Log.w(TAG, "widget row notify failed", t);
                }
                if (left.decrementAndGet() <= 0 && isCurrent(widgetId, generation)) {
                    callback.onDone(rows);
                }
            });
        }
    }

    /** 输入的可能是名称/拼音，先搜索成代码再取数 */
    private static void fetch(Context context, final Item item, final FetchCallback callback) {
        if (QuoteSource.needsSearch(item.symbol)) {
            QuoteSource.searchSymbol(item.symbol, new QuoteSource.SearchCallback() {
                @Override
                public void onResult(List<Symbol> items) {
                    if (items == null || items.isEmpty()) {
                        callback.onDone(null, "未找到标的");
                        return;
                    }
                    load(context, item.source, items.get(0).code, callback);
                }

                @Override
                public void onError(String message) {
                    callback.onDone(null, message);
                }
            });
            return;
        }
        load(context, item.source, item.symbol, callback);
    }

    private static void load(Context context, String source, String code,
                             final FetchCallback callback) {
        QuoteSource.load(source, code, INTERVAL, BARS, new QuoteSource.Callback() {
            @Override
            public void onLoaded(String src, String code, List<Quote> quotes) {
                callback.onDone(quotes, null);
            }

            @Override
            public void onFailed(String message) {
                callback.onDone(null, message);
            }
        });
    }

    private static Row rowOf(Item item, List<Quote> quotes, String error) {
        if (quotes == null || quotes.isEmpty()) {
            if (error != null) Log.w(TAG, "widget fetch failed: " + item.symbol + " " + error);
            return new Row(item, false, "--", error == null ? "无数据" : error,
                    R.color.market_flat, error);
        }
        Quote last = quotes.get(quotes.size() - 1);
        float base = quotes.size() > 1 ? quotes.get(quotes.size() - 2).close : last.open;
        float percent = last.changePercent(base);
        int color = percent > 0f ? R.color.market_up : (percent < 0f ? R.color.market_down : R.color.market_flat);
        return new Row(item, true, fmtPrice(last.close),
                String.format(Locale.US, "%+.2f%%", percent), color, null);
    }
    // ===== 渲染 RemoteViews =====
    private static RemoteViews baseViews(Context context, int widgetId, List<Item> items, String meta) {
        RemoteViews views = new RemoteViews(context.getPackageName(), R.layout.widget_market_list);
        String title = context.getString(R.string.market_widget_title)
                + (items.size() > 1 ? " · " + items.size() : "");
        // 布局里的默认色已随深浅模式，这里按当前模式再显式覆盖一次，避免桌面端缓存旧配色
        views.setTextViewText(R.id.widget_title, title);
        views.setTextColor(R.id.widget_title, color(context, R.color.market_widget_text));
        views.setTextColor(R.id.widget_meta, color(context, R.color.market_text_hint));
        views.setTextColor(R.id.widget_empty, color(context, R.color.market_text_hint));
        // 列表：挂上数据源（MarketWidgetService），点击模板负责把某一行的标的带给行情页
        views.setTextViewText(R.id.widget_meta, meta == null ? "" : meta);
        views.setRemoteAdapter(R.id.widget_list, MarketWidgetService.adapterIntent(context, widgetId));
        views.setEmptyView(R.id.widget_list, R.id.widget_empty);
        // 点空白进行情页，点「刷新」只取数
        views.setPendingIntentTemplate(R.id.widget_list, openMarket(context, widgetId));
        views.setOnClickPendingIntent(R.id.widget_root, openMarket(context, widgetId));
        views.setOnClickPendingIntent(R.id.widget_header, openMarket(context, widgetId));
        views.setOnClickPendingIntent(R.id.widget_refresh, refreshIntent(context, widgetId));
        return views;
    }

    /** 一行一个标的：左名称 + 市场代码小字，右最新价与涨跌幅；row 为 null 时给占位行 */
    static RemoteViews rowViews(Context context, Row row, boolean single) {
        Row data = row != null ? row : Row.placeholder(context);
        RemoteViews rowView = new RemoteViews(context.getPackageName(), R.layout.widget_market_item);
        rowView.setTextViewText(R.id.widget_row_name, data.item.title());
        rowView.setTextViewText(R.id.widget_row_symbol, marketCode(data.item));
        rowView.setTextViewText(R.id.widget_row_price, data.price);
        rowView.setTextViewText(R.id.widget_row_change,
                data.error != null && !data.ok ? data.error : data.change);
        rowView.setTextColor(R.id.widget_row_name, color(context, R.color.market_widget_text));
        rowView.setTextColor(R.id.widget_row_symbol, color(context, R.color.market_text_hint));
        rowView.setTextColor(R.id.widget_row_price, color(context, data.color));
        // 尺寸跟着内容：只放一个标的就把字号撑大
        rowView.setTextColor(R.id.widget_row_change, color(context, data.color));
        rowView.setTextViewTextSize(R.id.widget_row_name, TypedValue.COMPLEX_UNIT_SP, single ? 13f : 12f);
        rowView.setTextViewTextSize(R.id.widget_row_price, TypedValue.COMPLEX_UNIT_SP, single ? 20f : 15f);
        rowView.setTextViewTextSize(R.id.widget_row_change, TypedValue.COMPLEX_UNIT_SP, single ? 12f : 11f);
        // 市场代码常显：标的多的时候也要能认出每个是哪个市场的代码
        // 整行可点：跳行情页并带上这一行的标的
        rowView.setTextViewTextSize(R.id.widget_row_symbol, TypedValue.COMPLEX_UNIT_SP, 9f);
        rowView.setViewVisibility(R.id.widget_row_symbol, View.VISIBLE);
        Intent fill = new Intent();
        fill.putExtra(EXTRA_SOURCE, data.item.source);
        fill.putExtra(EXTRA_SYMBOL, data.item.symbol);
        fill.putExtra(EXTRA_NAME, data.item.name);
        fill.putExtra(EXTRA_INTERVAL, INTERVAL);   // 列表部件取的就是日线，点进去也停在日线
        rowView.setOnClickFillInIntent(R.id.widget_row_root, fill);
        return rowView;
    }

    /** 行里那行小字：市场代码 + 市场（sh600519 · 沪 / BTCUSDT · 加密货币）；曲线部件也用它 */
    static String marketCode(Item item) {
        // 名称行已经和代码一模一样时，小字只留市场标签，别把同一串代码印两遍
        String code = item.symbol == null ? "" : item.symbol.trim();
        if (code.equalsIgnoreCase(item.title())) {
            return marketTag(code, item.source);
        }
        // 市场标签与名称重复时同样只出一份
        String tag = marketTag(code, item.source);
        if (TextUtils.isEmpty(tag) || tag.equalsIgnoreCase(item.title())) return code;
        return code + " · " + tag;
    }

    private static String marketTag(String code, String source) {
        String c = code.toLowerCase(Locale.US);
        if (c.startsWith("sh")) return "沪";
        if (c.startsWith("sz")) return "深";
        if (c.startsWith("bj")) return "京";
        if (c.startsWith("hk")) return "港";
        if (c.startsWith("us")) return "美";
        if (source != null) {
            switch (source) {
                case QuoteSource.GOLD:
                case QuoteSource.XAU:
                case QuoteSource.GC:
                    return "黄金";
                case QuoteSource.CRUDE:
                case QuoteSource.BRENT:
                case QuoteSource.NG:
                    return "原油";
                case QuoteSource.USD:
                    return "美元";
                case QuoteSource.BINANCE:
                    return "加密货币";
                default:
                    break;
            }
        }
        return "";
    }

    private static int color(Context context, int resId) {
        return ContextCompat.getColor(context, resId);
    }

    /**
     * 列表项的 fillIn 模板：具体标的由 rowViews 的 fillInIntent 补。
     *
     * requestCode 必须带 widgetId：多个部件共用 0 时，FLAG_UPDATE_CURRENT 会让它们
     * 互相覆盖 extras，点第二个部件也会跳到第一个部件（或第一个标的）上去。
     */
    private static PendingIntent openMarket(Context context, int widgetId) {
        Intent intent = new Intent(context, MarketActivity.class);
        // 列表行的标的靠 fillInIntent 补进来：Android 12+ 只有可变的模板才会收下这些 extra，
        // 模板若建成不可变，点哪一行都只会打开上次那个标的
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        intent.putExtra(EXTRA_INTERVAL, INTERVAL);   // 点空白/标题也要把小部件的周期带过去
        return PendingIntent.getActivity(context, widgetId, intent, templateFlags());
    }

    /** fillInIntent 用可变模板；其余场景保持不可变 */
    private static int templateFlags() {
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            flags |= PendingIntent.FLAG_MUTABLE;
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        return flags;
    }

    private static PendingIntent refreshIntent(Context context, int widgetId) {
        Intent intent = new Intent(context, MarketWidgetProvider.class).setAction(ACTION_REFRESH);
        intent.putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId);
        return PendingIntent.getBroadcast(context, widgetId, intent, flags());
    }

    /** Android 12（targetSdk 31）要求显式声明 PendingIntent 的可变性 */
    private static int flags() {
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        return flags;
    }

    /** 按价位决定小数位：股价两位，小币种/低价标的多给几位；曲线部件也用它 */
    static String fmtPrice(float price) {
        float abs = Math.abs(price);
        int decimals = abs >= 100f ? 2 : (abs >= 1f ? 3 : 4);
        return String.format(Locale.US, "%." + decimals + "f", price);
    }

    /** 取数时间：只给时分，不再加「更新」二字（三个行情小部件放的都是右下角那一格） */
    static String now() {
        return timeOf(System.currentTimeMillis());
    }

    static String timeOf(long millis) {
        return new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date(millis));
    }

    /** 多个小部件一起刷新时，等最后一个回来再结束广播；超时兜底 force() */
    private static final class Batch {
        private final PendingResult pending;
        private final AtomicInteger left;
        private final AtomicBoolean done = new AtomicBoolean(false);
        private final Handler handler = new Handler(Looper.getMainLooper());
        private final Runnable timeout = this::force;

        Batch(PendingResult pending, int count) {
            this.pending = pending;
            this.left = new AtomicInteger(count);
        }

        void schedule(long delay) {
            handler.postDelayed(timeout, delay);
        }

        void tick() {
            if (left.decrementAndGet() <= 0) force();
        }

        void force() {
            handler.removeCallbacks(timeout);
            if (done.compareAndSet(false, true) && pending != null) pending.finish();
        }
    }
}
