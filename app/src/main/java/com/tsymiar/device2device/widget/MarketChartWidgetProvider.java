package com.tsymiar.device2device.widget;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.DisplayMetrics;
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

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 行情曲线小部件：桌面小部件列表里和「行情」并列的一个独立部件。
 *
 * 与列表版（{@link MarketWidgetProvider}）是两个不同的 AppWidget 组件：各有自己的 provider 配置、
 * 布局、配置页和广播 Action，互不干扰 —— 桌面上想看一排标的用列表版，想盯单个标的看走势用这个。
 *
 * 这个部件只盯一个标的：标题 / 市场代码 → 走势曲线 → 大字最新价 + 涨跌幅（相对当天开盘价）
 * → 底部一行（周期 + 区间高低在左，更新时间靠右）。
 * 曲线是把最近 N 根收盘价画成位图（{@link MarketSparkline}）后贴上去的，
 * RemoteViews 不支持自定义 View，桌面那边只认它自己能 inflate 的东西，没有别的路可走。
 *
 * 标的配置（{@link MarketWidgetProvider#readItems}）与列表版共用：
 * AppWidget id 全局唯一，按 id 存的 key 天然不会串；只是这里只用列表里的第一个。
 */
public class MarketChartWidgetProvider extends AppWidgetProvider {

    /** 手动刷新（无界面交互的取数入口） */
    public static final String ACTION_REFRESH = "com.tsymiar.device2device.action.MARKET_CHART_WIDGET_REFRESH";

    private static final String TAG = "MarketChartWidget";

    /** 与列表部件共用一份 prefs 文件：widgetId 全局唯一，按 id 存的 key 天然互不覆盖 */
    private static final String PREF_WIDGET = "market_widget_prefs";
    private static final String K_CINTERVAL = "cint_";    // 曲线取哪个周期

    /** 连成曲线的点数：太少看不清动向，太多请求变慢、每次刷新也更费流量 */
    private static final int BARS = 120;
    /** 没配过周期时的默认：日线各数据源都支持，也最能代表"最近这段走势" */
    public static final String DEFAULT_INTERVAL = "1d";

    /** 曲线之外的占用高度（dp） */
    private static final int CHART_CHROME_DP = 90;
    private static final int CHART_SIDE_DP = 18;
    /** 黄金那行人民币标注占掉的高度（dp）：只有显示时才从曲线高度里扣 */
    private static final int NOTE_DP = 12;

    /** 价格行里大字价与涨跌幅之间的间距（dp）：与布局里 widget_change 的 marginStart 一致 */
    private static final int PRICE_GAP_DP = 6;
    /**
     * 大字价与涨跌幅的字号下限：为了把这一行挤进卡片，两个字号可以一起往下缩，但不能缩到认不出来 ——
     * 缩到下限还摆不下时，被截的是大字价（见 {@link #priceLine}），不再动涨跌幅。
     */
    private static final int PRICE_SP_MIN = 12;
    private static final int CHANGE_SP_MIN = 8;

    /** goAsync 的兜底超时：网络异常时不至于一直挂着广播 */
    private static final long TIMEOUT_MS = 30000L;

    /** 取数结果缓存（每个部件一行，不需要列表那种按位置取行） */
    private static final Map<Integer, Row> sRow = new ConcurrentHashMap<>();
    private static final Set<Integer> sPending =
            Collections.newSetFromMap(new ConcurrentHashMap<Integer, Boolean>());
    /** 配置/删除后旧取数回调不能再落缓存，否则旧标的会盖掉新配置 */
    private static final Map<Integer, Long> sGeneration = new ConcurrentHashMap<>();
    // ===== 配置读写 =====
    /** 曲线周期；未配置时使用日线。数据源不支持的周期回退为默认值，以免每次刷新均报错 */
    public static String readInterval(Context context, int appWidgetId, String source) {
        SharedPreferences w = context.getSharedPreferences(PREF_WIDGET, Context.MODE_PRIVATE);
        String saved = w.getString(K_CINTERVAL + appWidgetId, DEFAULT_INTERVAL);
        String norm = QuoteSource.normalizeInterval(saved);
        List<String> supported = Arrays.asList(QuoteSource.intervals(source));
        return supported.contains(norm) ? norm : DEFAULT_INTERVAL;
    }

    private static long generationOf(int appWidgetId) {
        Long generation = sGeneration.get(appWidgetId);
        return generation == null ? 0L : generation;
    }

    private static boolean isCurrent(int appWidgetId, long generation) {
        return generationOf(appWidgetId) == generation;
    }

    /** 周期/标的/删除变更：作废旧代请求和缓存 */
    private static void invalidate(int... appWidgetIds) {
        if (appWidgetIds == null) return;
        for (int id : appWidgetIds) {
            sGeneration.put(id, generationOf(id) + 1);
            sPending.remove(id);
            sRow.remove(id);
        }
    }

    public static void saveInterval(Context context, int appWidgetId, String interval) {
        context.getSharedPreferences(PREF_WIDGET, Context.MODE_PRIVATE).edit()
                .putString(K_CINTERVAL + appWidgetId,
                        TextUtils.isEmpty(interval) ? DEFAULT_INTERVAL : interval)
                .apply();
        // 周期已变更，缓存的点数不可再用于绘制
        invalidate(appWidgetId);
    }

    private static MarketWidgetProvider.Item target(Context context, int appWidgetId) {
        return MarketWidgetProvider.readItems(context, appWidgetId).get(0);
    }
    // ===== 生命周期 =====
    @Override
    public void onDeleted(Context context, int[] appWidgetIds) {
        // 标的列表配置也要跟着清：它与 MarketWidgetProvider 共用同一份 prefs
        super.onDeleted(context, appWidgetIds);
        MarketWidgetProvider.clearPrefs(context, appWidgetIds);
        if (appWidgetIds == null) return;
        invalidate(appWidgetIds);
        MarketWidgetProvider.invalidate(appWidgetIds);
        SharedPreferences.Editor editor =
                context.getSharedPreferences(PREF_WIDGET, Context.MODE_PRIVATE).edit();
        for (int id : appWidgetIds) editor.remove(K_CINTERVAL + id);
        editor.apply();
    }

    @Override
    public void onAppWidgetOptionsChanged(Context context, AppWidgetManager manager,
                                          int appWidgetId, Bundle newOptions) {
        // 拉伸之后曲线要按新尺寸重画
        super.onAppWidgetOptionsChanged(context, manager, appWidgetId, newOptions);
        onUpdate(context, manager, new int[]{appWidgetId});
    }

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
                        new ComponentName(context, MarketChartWidgetProvider.class));
            }
            for (int widgetId : ids) {
                WidgetSpin.spin(context, manager, widgetId, R.layout.widget_market_chart);
            }
            onUpdate(context, manager, ids);
            return;
        // 深浅模式切换：曲线位图与文字颜色都是更新那一刻按当时配置画好的，桌面只会用新配置
        // 重新 inflate 布局，写死的那些色值不会变。这个广播只投递给运行时注册的接收器
        // （见 MarketWidgetApp），manifest 里收不到；收到就重画一遍（数据走缓存，不联网）
        }
        if (Intent.ACTION_CONFIGURATION_CHANGED.equals(intent.getAction())) {
            repaintAll(context);
        }
    }
    /** 日线不显示时间 */
    private static String metaOf(Row row) {
        return row == null ? "" : MarketWidgetProvider.now();
    }

    /** 把所有实例按当前配置重画（曲线位图与文字色都重取，数据走缓存，不联网） */
    public static void repaintAll(Context context) {
        AppWidgetManager manager = AppWidgetManager.getInstance(context);
        int[] ids = manager.getAppWidgetIds(
                new ComponentName(context, MarketChartWidgetProvider.class));
        if (ids == null || ids.length == 0) return;
        for (int widgetId : ids) {
            try {
                Row row = sRow.get(widgetId);
                if (row == null) {
                    MarketWidgetProvider.Item item = target(context, widgetId);
                    row = Row.loading(item, readInterval(context, widgetId, item.source));
                }
                manager.updateAppWidget(widgetId,
                        views(context, manager, widgetId, row, metaOf(row)));
            } catch (Throwable t) {
                Log.w(TAG, "chart widget repaint failed", t);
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
    // ===== 刷新 =====
    /** 配置页 / 行情页直接刷新某个部件：不走广播，部分 ROM 会拦静态广播导致部件一直空着 */
    public static void refreshNow(Context context, int appWidgetId) {
        if (context == null || appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) return;
        refreshOne(context, AppWidgetManager.getInstance(context), appWidgetId, null);
    }

    /** 行情页取数成功后调用：让桌面上这类部件跟着刷新 */
    public static void pushUpdate(Context context) {
        if (context == null) return;
        context.sendBroadcast(new Intent(context, MarketChartWidgetProvider.class)
                .setAction(ACTION_REFRESH));
    }

    /**
     * 刷新单个部件：先 rendering 骨架（用缓存的行数据）→ 取数 → 带着曲线位图再刷一次。
     * 任何一步出错都要把原因写在部件上，不能让桌面那边崩掉（崩了的表现就是"加不上小部件"）。
     */
    private static void refreshOne(Context context, AppWidgetManager manager, int widgetId,
                                   Batch batch) {
        if (!sPending.add(widgetId)) {
            if (batch != null) batch.tick();
            return;
        }
        final long generation = generationOf(widgetId);
        try {
            final MarketWidgetProvider.Item item = target(context, widgetId);
            final String interval = readInterval(context, widgetId, item.source);
            Row cached = sRow.get(widgetId);
            Row skeleton = cached != null && cached.item != null
                    && cached.item.symbol.equals(item.symbol) ? cached : Row.loading(item, interval);
            manager.updateAppWidget(widgetId,
                    views(context, manager, widgetId, skeleton,
            // 同一批取数还没回来就别再发一遍
                            context.getString(R.string.market_loading)));

            fetch(context, item, interval, (quotes, error, prevClose) -> {
                if (!isCurrent(widgetId, generation)) return;
                final Row row = rowOf(item, quotes, error, interval, prevClose);
                sRow.put(widgetId, row);
                    // 国际金报的是美元/盎司，等汇率回来换成元/克再落一次界面
                if (row.needFx()) {
                    QuoteSource.loadUsdCny(rate -> {
                        if (!isCurrent(widgetId, generation)) return;
                        sRow.put(widgetId, row.withNote(goldNote(row.item, row.last, rate)));
                        sPending.remove(widgetId);
                        publish(context, manager, widgetId, batch);
                    });
                    return;
                }
                sPending.remove(widgetId);
                publish(context, manager, widgetId, batch);
            });
        } catch (Throwable t) {
            Log.w(TAG, "chart widget update failed", t);
            if (isCurrent(widgetId, generation)) sPending.remove(widgetId);
            try {
                MarketWidgetProvider.Item item = target(context, widgetId);
                String interval = readInterval(context, widgetId, item.source);
                manager.updateAppWidget(widgetId, views(context, manager, widgetId,
                        Row.loading(item, interval), "加载失败：" + t.getClass().getSimpleName()));
            } catch (Throwable ignored) {
            }
            if (batch != null) batch.tick();
        }
    }

    /** 把缓存的行数据画到部件上；batch 非空时结尾收一次广播（不等它时 goAsync 会挂到超时） */
    private static void publish(Context context, AppWidgetManager manager, int widgetId,
                                Batch batch) {
        Row row = sRow.get(widgetId);
        if (row != null) {
            try {
                manager.updateAppWidget(widgetId,
                        views(context, manager, widgetId, row, metaOf(row)));
            } catch (Throwable t) {
                Log.w(TAG, "chart widget render failed", t);
            }
        }
        if (batch != null) batch.tick();
    }
    // ===== 取数 =====
    private interface FetchCallback {
        /**
         * @param prevClose 分时的昨收（作基准用）；不是分时周期时给 0
         */
        void onDone(List<Quote> quotes, String error, float prevClose);
    }

    /** 这一档周期画的是当日分时（跟着 QuoteSource 的口径走，见 {@code QuoteSource.intervalLabel}） */
    private static boolean isIntradayInterval(String interval) {
        return "1m".equals(interval);
    }

    /** 输入的可能是名称/拼音，先搜索成代码再取数 */
    private static void fetch(Context context, final MarketWidgetProvider.Item item,
                              final String interval, final FetchCallback callback) {
        if (QuoteSource.needsSearch(item.symbol)) {
            QuoteSource.searchSymbol(item.symbol, new QuoteSource.SearchCallback() {
                @Override
                public void onResult(List<Symbol> items) {
                    if (items == null || items.isEmpty()) {
                        callback.onDone(null, "未找到标的", 0f);
                        return;
                    }
                    load(context, item.source, items.get(0).code, interval, callback);
                }

                @Override
                public void onError(String message) {
                    callback.onDone(null, message, 0f);
                }
            });
            return;
        }
        load(context, item.source, item.symbol, interval, callback);
    }

    private static void load(Context context, String source, String code, String interval,
        // 分时这一档要的就是「今天到现在的走势 + 昨收」，K线接口给的是最近几百根分钟线，画不出那个形状
                             final FetchCallback callback) {
        if (isIntradayInterval(interval)) {
            QuoteSource.fetchIntraday(source, code, new QuoteSource.IntradayCallback() {
                @Override
                public void onResult(List<Quote> quotes, float prevClose) {
                    callback.onDone(quotes, null, prevClose);
                }

                @Override
                public void onError(String message) {
                    callback.onDone(null, message, 0f);
                }
            });
            return;
        }
        QuoteSource.load(source, code, interval, BARS, new QuoteSource.Callback() {
            @Override
            public void onLoaded(String src, String code, List<Quote> quotes) {
                callback.onDone(quotes, null, 0f);
            }

            @Override
            public void onFailed(String message) {
                callback.onDone(null, message, 0f);
            }
        });
    }

    /** 一次取数的结果：既要算价格/涨跌幅，也要留下能连成曲线的那串收盘价 */
    private static final class Row {
        final MarketWidgetProvider.Item item;
        final boolean ok;
        final String price;
        final String change;
        final String error;
        final int color;
        final String interval;
        final float[] series;
        final float base;
        final float high;
        final float low;
        final float last;
        /** 黄金那一行（人民币价 / 单位）的补充标注，非黄金为 null */
        final String note;

        Row(MarketWidgetProvider.Item item, boolean ok, String price, String change, int color,
            String error, String interval, float[] series, float base, float high, float low,
            float last, String note) {
            this.item = item;
            this.ok = ok;
            this.price = price;
            this.change = change;
            this.color = color;
            this.error = error;
            this.interval = interval;
            this.series = series;
            this.base = base;
            this.high = high;
            this.low = low;
            this.last = last;
            this.note = note;
        }

        static Row loading(MarketWidgetProvider.Item item, String interval) {
            return new Row(item, false, "…", "", R.color.market_flat, null, interval,
                    null, 0f, 0f, 0f, 0f, null);
        }

        /** 汇率回来之后补上人民币标注，其余字段照旧 */
        Row withNote(String value) {
            return new Row(item, ok, price, change, color, error, interval,
                    series, base, high, low, last, value);
        }

        /** 国际金（美元/盎司）要等汇率回来才能算元/克 */
        boolean needFx() {
            return ok && QuoteSource.isGold(item.source, item.symbol)
                    && !QuoteSource.isCnyGold(item.source, item.symbol);
        }
    }

    /**
     * 黄金的人民币标注：沪金报价本来就是元/克，只补个单位；伦敦金 / 纽约金是美元/盎司，
     * 乘汇率再除以盎司克重换成元/克。汇率取不到就返回 null（界面上不显示该行）。
     */
    private static String goldNote(MarketWidgetProvider.Item item, float last, float rate) {
        if (item == null || !QuoteSource.isGold(item.source, item.symbol)) return null;
        if (QuoteSource.isCnyGold(item.source, item.symbol)) return "单位 元/克";
        if (last <= 0f || rate <= 0f) return null;
        return "≈ " + MarketWidgetProvider.fmtPrice(last * rate / QuoteSource.OUNCE_GRAMS) + " 元/克";
    }

    /**
     * @param prevClose 分时昨收（>0 时用它做基准，涨跌幅也是相对它的）；
     *                  K线周期给 0 —— 那时基准是当天第一根的开盘（见 {@link #dayOpen}）
     */
    private static Row rowOf(MarketWidgetProvider.Item item, List<Quote> quotes, String error,
                             String interval, float prevClose) {
        if (quotes == null || quotes.isEmpty()) {
            if (error != null) Log.w(TAG, "chart fetch failed: " + item.symbol + " " + error);
            return new Row(item, false, "--", error == null ? "无数据" : error,
                    R.color.market_flat, error, interval, null, 0f, 0f, 0f, 0f, null);
        }
        // 分时图（行情软件的规矩）一律以昨收为 0%，其余周期才用当日开盘
        Quote last = quotes.get(quotes.size() - 1);
        float base = prevClose > 0f ? prevClose : dayOpen(quotes);
        float percent = last.changePercent(base);
        int color = percent > 0f ? R.color.market_up
                : (percent < 0f ? R.color.market_down : R.color.market_flat);
        float[] series = new float[quotes.size()];
        float high = quotes.get(0).high;
        float low = quotes.get(0).low;
        for (int i = 0; i < quotes.size(); i++) {
            Quote quote = quotes.get(i);
            series[i] = quote.close;
            if (quote.high > high) high = quote.high;
            if (quote.low < low) low = quote.low;
        }
        return new Row(item, true, priceText(last.close),
                String.format(java.util.Locale.US, "%+.2f%%", percent),
                color, null, interval, series, base, high, low, last.close,
                goldNote(item, last.close, 0f));
    }

    /**
     * 大字价一律两位小数：三位四位时（金价 1900.5000）它长得没边，窄部件上再被截一下就是
     * 「1,234.5…」—— 连现在到底多少都看不出来。第二位以后那点精度，对「看一眼现在多少」没有意义；
     * 真要看精细报价，下面的区间高低与行情页里都有。
     */
    private static String priceText(float price) {
        return String.format(java.util.Locale.US, "%.2f", price);
    }

    /**
     * 当天开盘价 —— 涨跌幅的基准。
     *
     * 序列里最后一根就是"当前"这根，往前回溯到同一天的第一根取它的 open：
     * 日线周期下它就是 last.open；分钟周期（5m/15m/…）下 BARS 根会跨过午夜，
     * 直接用上一根收盘算出来的"涨幅"是相对上一根的，跟行情软件对不上。
     */
    private static float dayOpen(List<Quote> quotes) {
        Quote last = quotes.get(quotes.size() - 1);
        String day = dayOf(last.time);
        if (day == null) return firstPositive(last.open, last.close);
        int i = quotes.size() - 1;
        while (i > 0 && day.equals(dayOf(quotes.get(i - 1).time))) {
            i--;
        }
        return firstPositive(quotes.get(i).open, last.open, last.close);
    }

    /** K线时间的前 10 位就是日期 "YYYY-MM-DD"；格式不对（或数据源没给时间）返回 null */
    private static String dayOf(String time) {
        if (time == null || time.length() < 10) return null;
        return time.substring(0, 10);
    }

    /** 依次取第一个 >0 的值：开盘价为 0（部分接口当日未开盘时会给 0）时退回昨收 */
    private static float firstPositive(float... values) {
        if (values != null) {
            for (float value : values) {
                if (value > 0f) return value;
            }
        }
        return 0f;
    }
    // ===== 渲染 RemoteViews =====
    /**
     * 整块 RemoteViews：标题 / 代码 → 占满剩余空间的曲线位图 → 最新价 + 涨跌幅
     * → 底部一行（周期 / 区间高低靠左，更新时间靠右）。
     *
     * 曲线不挂在 ListView 上，跟着这次 updateAppWidget 一起过去就行，不需要再 notify 什么。
     */
    private static RemoteViews views(Context context, AppWidgetManager manager, int widgetId,
                                     Row row, String meta) {
        RemoteViews views = new RemoteViews(context.getPackageName(), R.layout.widget_market_chart);
        views.setTextViewText(R.id.widget_title, row.item.title());
        // 涨跌幅那一格也是错误文案的落点（价格行只有两格，没别处可放）；两串都留着 ——
        // 后面要按它们的实际宽度算这一行的字号（见 priceLine）
        views.setTextViewText(R.id.widget_symbol, MarketWidgetProvider.marketCode(row.item));
        String price = row.price;
        String change = row.error != null && !row.ok ? row.error : row.change;
        views.setTextViewText(R.id.widget_price, price);
        views.setTextViewText(R.id.widget_change, change);
        // 黄金才多这一行标注（人民币价 / 单位），非黄金收起来，别白占一格高度
        views.setTextViewText(R.id.widget_range, rangeText(row));
        boolean note = !TextUtils.isEmpty(row.note);
        views.setViewVisibility(R.id.widget_note, note ? View.VISIBLE : View.GONE);
        if (note) views.setTextViewText(R.id.widget_note, row.note);
        // 布局里的默认色随深浅模式，这里按当前模式显式覆盖一次，避免桌面缓存了旧配色
        views.setTextViewText(R.id.widget_meta, meta == null ? "" : meta);
        views.setTextColor(R.id.widget_title, color(context, R.color.market_widget_text));
        views.setTextColor(R.id.widget_symbol, color(context, R.color.market_text_hint));
        views.setTextColor(R.id.widget_meta, color(context, R.color.market_text_hint));
        views.setTextColor(R.id.widget_range, color(context, R.color.market_text_hint));
        views.setTextColor(R.id.widget_chart_empty, color(context, R.color.market_text_hint));
        // 价格与涨跌幅统一用涨跌色，一眼看红绿
        views.setTextColor(R.id.widget_note, color(context, R.color.market_text_hint));
        views.setTextColor(R.id.widget_price, color(context, row.color));
        views.setTextColor(R.id.widget_change, color(context, row.color));
        // 部件尺寸差很大（从 2x2 小格到拉满的 4x3），字号跟着宽度自适应，窄格子里不溢出
        int[] size = sizeDp(context, manager, widgetId);
        // 大字价 / 涨跌幅：字号跟着宽度自适应之后，还要按量出来的实际宽度再收一次 ——
        // 大字价吃掉了弹性空间（layout_weight），摆不下时它会被截断成「1,234.5…」，
        // 所以先把字号收到真正摆得下的那一份（见 priceLine）
        int wdp = size[0];
        int[] sp = priceLine(context, wdp, price, change);
        views.setTextViewTextSize(R.id.widget_price, TypedValue.COMPLEX_UNIT_SP, sp[0]);
        views.setTextViewTextSize(R.id.widget_change, TypedValue.COMPLEX_UNIT_SP, sp[1]);
        views.setTextViewTextSize(R.id.widget_title, TypedValue.COMPLEX_UNIT_SP,
                clampSp(wdp / 18, 9, 12));
        views.setTextViewTextSize(R.id.widget_symbol, TypedValue.COMPLEX_UNIT_SP,
                clampSp(wdp / 26, 7, 9));
        views.setTextViewTextSize(R.id.widget_meta, TypedValue.COMPLEX_UNIT_SP,
                clampSp(wdp / 30, 7, 9));
        views.setTextViewTextSize(R.id.widget_range, TypedValue.COMPLEX_UNIT_SP,
                clampSp(wdp / 30, 7, 9));
        views.setTextViewTextSize(R.id.widget_note, TypedValue.COMPLEX_UNIT_SP,
                clampSp(wdp / 28, 8, 11));
        // 按部件当前尺寸绘制，拉伸后由 onAppWidgetOptionsChanged 重画
        int chrome = Math.min(CHART_CHROME_DP, Math.round(size[1] * 0.53f));
        if (note) chrome += NOTE_DP;    // 黄金多一行标注，避免曲线被压缩
        int chartW = Math.max(1, size[0] - CHART_SIDE_DP);
        int chartH = Math.max(1, size[1] - chrome);
        android.graphics.Bitmap bitmap = MarketSparkline.render(context, row.series, row.base,
                chartW, chartH, color(context, R.color.market_panel));
        if (bitmap != null) {
            views.setImageViewBitmap(R.id.widget_chart, bitmap);
            views.setViewVisibility(R.id.widget_chart_empty, View.GONE);
            // 没有位图就不给 ImageView 设图（RemoteViews 不接受 null），让空态文案兜住
        } else {
            views.setViewVisibility(R.id.widget_chart_empty, View.VISIBLE);
            views.setTextViewText(R.id.widget_chart_empty,
                    row.ok ? context.getString(R.string.market_widget_chart_none)
                           : context.getString(R.string.market_widget_chart_wait));
        }

        views.setOnClickPendingIntent(R.id.widget_root, openMarket(context, widgetId, row.item));
        views.setOnClickPendingIntent(R.id.widget_header, openMarket(context, widgetId, row.item));
        views.setOnClickPendingIntent(R.id.widget_refresh, refreshIntent(context, widgetId));
        return views;
    }

    /**
     * 价格行两个字号（{@code [0]} 大字价、{@code [1]} 涨跌幅），按量出来的宽度收到摆得下的那一份。
     *
     * 宽度不够时先缩涨跌幅、再缩大字价（各到下限），都缩到下限才截断大字价 ——
     * 涨跌幅连 % 都不许丢。宽度与字号成正比，按比例一次算完，不用迭代。
     */
    private static int[] priceLine(Context context, int wdp, String price, String change) {
        DisplayMetrics metrics = context.getResources().getDisplayMetrics();
        // 行宽：根布局两侧各 9dp padding，两个 View 之间还隔着 6dp
        float fontScale = metrics.scaledDensity;
        int avail = Math.max(1, Math.round((wdp - CHART_SIDE_DP - PRICE_GAP_DP) * metrics.density));
        int priceSp = clampSp(wdp / 9, 14, 23);
        int changeSp = clampSp(wdp / 20, 9, 13);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        // 让出位置来：先涨跌幅（拿剩下的那点地方），再大字价（拿再剩下的）
        Paint pricePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        pricePaint.setTypeface(Typeface.DEFAULT_BOLD);
        float pricePx = textWidthPx(pricePaint, price, priceSp * fontScale);
        float changePx = textWidthPx(paint, change, changeSp * fontScale);
        changeSp = fitSp(changeSp, changePx, avail - pricePx, CHANGE_SP_MIN);
        changePx = textWidthPx(paint, change, changeSp * fontScale);
        priceSp = fitSp(priceSp, pricePx, avail - changePx, PRICE_SP_MIN);
        return new int[]{priceSp, changeSp};
    }

    /** 这串字最多能占 {@code allow}（px）：按这个额度把字号缩到摆得下，但不低于 {@code min} */
    private static int fitSp(int sp, float widthPx, float allow, int min) {
        if (widthPx <= allow || widthPx <= 0f) return sp;
        return Math.max(min, (int) (sp * Math.max(0f, allow) / widthPx));
    }

    /**
     * 这行字在这个字号下排出来有多宽（px）。
     *
     * 不能只信 {@code measureText}：它不做字体回退，默认的拉丁字体里没有汉字，量出来是缺字
     * 宽度（≈0.56em），而错误文案就是汉字（「未找到标的」）—— 按缺字宽度算出来的行宽会短一半。
     * 所以两个都算取大的：实测值 + 「全角 1em、其余 0.6em」的估算。估大了不过是字小一点。
     */
    private static float textWidthPx(Paint paint, CharSequence text, float sizePx) {
        paint.setTextSize(Math.max(1f, sizePx));
        float measured = paint.measureText(text, 0, text.length());
        float estimate = 0f;
        for (int i = 0; i < text.length(); ) {
            int cp = Character.codePointAt(text, i);
            estimate += (isWide(cp) ? 1f : 0.6f) * sizePx;
            i += Character.charCount(cp);
        }
        return Math.max(measured, estimate);
    }

    /** 这个码位是不是全角字（汉字 / 假名 / 谚文 / 全角标点）：它们占满一个 em */
    private static boolean isWide(int cp) {
        return (cp >= 0x1100 && cp <= 0x115F)          // 谚文字母
                || (cp >= 0x2E80 && cp <= 0xA4CF)      // CJK 部首 / 假名 / 汉字 / 注音
                || (cp >= 0xAC00 && cp <= 0xD7A3)      // 谚文音节
                || (cp >= 0xFF00 && cp <= 0xFF60);     // 全角 ASCII
    }

    /** 底部一行左侧：周期 + 区间高低（曲线未绘制时不显示高低，以免误导） */
    private static String rangeText(Row row) {
        StringBuilder sb = new StringBuilder(QuoteSource.intervalLabel(row.interval));
        if (row.ok && row.high > 0f && row.low > 0f) {
            sb.append("  高 ").append(MarketWidgetProvider.fmtPrice(row.high))
              .append("  低 ").append(MarketWidgetProvider.fmtPrice(row.low));
        }
        return sb.toString();
    }

    /**
     * 部件当前的尺寸（dp）：min / max 是「当前朝向下的上下界」，两个朝向各存一套 ——
     * 竖屏要窄的那份（另一份是横着的尺寸），横屏反之。
     *
     * 照 max 一把取会出事：竖屏里部件实际只有那么宽，字号 / 曲线却按横屏的宽度算，
     * 大字价那一行就直接排到卡片外面去了。
     */
    private static int[] sizeDp(Context context, AppWidgetManager manager, int widgetId) {
        Bundle opts = manager == null ? null : manager.getAppWidgetOptions(widgetId);
        int minW = opts == null ? 0 : opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0);
        int minH = opts == null ? 0 : opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0);
        int maxW = opts == null ? minW : opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, minW);
        int maxH = opts == null ? minH : opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, minH);
        boolean portrait = context == null
                || context.getResources().getConfiguration().orientation
                != Configuration.ORIENTATION_LANDSCAPE;
        int w = pickSize(minW, maxW, portrait);
        int h = pickSize(minH, maxH, portrait);
        return new int[]{w > 0 ? w : 250, h > 0 ? h : 130};
    }

    /** 两个朝向各报了一套数：竖屏取窄的、横屏取宽的；只报了一套时就用那一套 */
    private static int pickSize(int min, int max, boolean portrait) {
        int a = min > 0 ? min : max;
        int b = max > 0 ? max : min;
        return portrait ? Math.min(a, b) : Math.max(a, b);
    }

    /** 点整块进行情页并带上这个标的；requestCode 用 widgetId，多部件互相不该覆盖 extras */
    private static PendingIntent openMarket(Context context, int widgetId,
                                            MarketWidgetProvider.Item item) {
        Intent intent = new Intent(context, MarketActivity.class);
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        intent.putExtra(MarketWidgetProvider.EXTRA_SOURCE, item.source);
        intent.putExtra(MarketWidgetProvider.EXTRA_SYMBOL, item.symbol);
        // 这个部件没有 ListView，不需要 fillInIntent 的可变模板，保持不可变
        intent.putExtra(MarketWidgetProvider.EXTRA_NAME, item.name);
        // 曲线部件显示的周期由实例配置决定，点进去让行情页停在同一周期
        intent.putExtra(MarketWidgetProvider.EXTRA_INTERVAL,
                readInterval(context, widgetId, item.source));
        return PendingIntent.getActivity(context, widgetId, intent, flags());
    }

    private static PendingIntent refreshIntent(Context context, int widgetId) {
        Intent intent = new Intent(context, MarketChartWidgetProvider.class)
                .setAction(ACTION_REFRESH);
        intent.putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId);
        return PendingIntent.getBroadcast(context, widgetId, intent, flags());
    }

    /** Android 12（targetSdk 31）要求显式声明 PendingIntent 的可变性 */
    private static int flags() {
        int value = PendingIntent.FLAG_UPDATE_CURRENT;
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
            value |= PendingIntent.FLAG_IMMUTABLE;
        }
        return value;
    }

    private static int color(Context context, int resId) {
        return ContextCompat.getColor(context, resId);
    }

    /** 把字号夹在 [lo, hi] 之间（sp） */
    private static int clampSp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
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
