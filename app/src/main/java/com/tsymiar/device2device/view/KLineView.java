package com.tsymiar.device2device.view;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.text.TextPaint;
import android.util.AttributeSet;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.VelocityTracker;
import android.view.View;
import android.widget.OverScroller;

import com.tsymiar.device2device.market.Indicators;
import com.tsymiar.device2device.market.MarketPalette;
import com.tsymiar.device2device.market.Quote;
import com.tsymiar.device2device.market.Snapshot;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * K线视图（对应 matkline.py）：主图蜡烛/分时 + MA/BOLL/标记，副图量/MACD/RSI/KDJ/CCI/DMI/OBV。
 * 支持平移、惯性、缩放、十字光标与详情浮窗。
 */
public class KLineView extends View {

    /** 选中的K线详情回调（时间/开高低收/量/涨跌幅），交由外层展示 */
    public interface QuoteInfoListener {
        void onQuoteInfo(String text);
    }
    // 配色由 setPalette 按日/夜切换
    private int mBg = 0xFF0E1116;
    private int mGrid = 0xFF20262F;
    private int mText = 0xFFB7BDC7;
    // 红涨绿跌（与脚本 UP_COLOR/DOWN_COLOR 一致）
    private int mTextDim = 0xFF6B7280;
    private int mUp = 0xFFD62728;
    private int mDown = 0xFF2CA02C;
    private int mFlat = 0xFF64748B;
    private int mCursor = 0xFF9AA4B2;
    private int mDif = 0xFFFFA726;
    private int mDea = 0xFF42A5F5;
    private int mRsi = 0xFFAB47BC;
    private int mBollUpper = 0xFF00695C;
    private int mBollLower = 0xFFC2185B;
    private int mTooltipBg = 0xF2F7F9FC;
    private int mTooltipStroke = 0x80A8B8CC;
    /** 浮窗文字：日间浅底深字、夜间深底浅字，单独取色，不直接跟页面正文色走 */
    private int mTooltipText = 0xFF1F2937;
    private int mTooltipTextDim = 0xFF5B6675;
    /** 分时折线（1分钟等超短周期用折线代替蜡烛）：线色与下方半透明面积色 */
    private int mTrend = 0xFF2F6FD0;
    private int mTrendFill = 0x332F6FD0;
    /** 分时均价线（参考 PhoneStock：黄色，随调色板日/夜切换） */
    private int mAvg = 0xFFB45309;

    /** 副图标题带指标参数（脚本 PANEL_LABEL_FMT） */
    private static final String[] PANEL_NAMES = {"成交量", "MACD(12,26,9)", "RSI(14)", "KDJ(9,3,3)",
            "CCI(14)", "DMI/ADX(14)", "OBV"};
    private static final int PANEL_VOLUME = 0;
    private static final int PANEL_MACD = 1;
    private static final int PANEL_RSI = 2;
    private static final int PANEL_KDJ = 3;
    private static final int PANEL_CCI = 4;
    private static final int PANEL_DMI = 5;
    private static final int PANEL_OBV = 6;
    private static final int[] MA_WINDOWS = {5, 10, 20};
    private int[] mMaColors = {0xFFE8890C, 0xFF2F6FD0, 0xFF8A5CD6};
    /** 主图曲线作为可选显示项，紧跟在多空标记位后面；中轨即 MA20，不重复列出 */
    private static final int OVERLAY_BOLL_UPPER = MarkEngine.MK_COUNT;
    private static final int OVERLAY_BOLL_LOWER = MarkEngine.MK_COUNT + 1;
    private static final String[] OVERLAY_LABELS = {"BOLL上轨", "BOLL下轨"};
    private static final int SELECTABLE_COUNT = MarkEngine.MK_COUNT + OVERLAY_LABELS.length;

    private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mLinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint mTextPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    /** 复用字型，避免每帧创建 */
    private static final Typeface BOLD_TYPEFACE = Typeface.DEFAULT_BOLD;
    private static final Typeface NORMAL_TYPEFACE = Typeface.DEFAULT;
    /** 多空标记使用等宽字体，宽度一致、排布更整齐 */
    private static final Typeface MARK_TYPEFACE = Typeface.MONOSPACE;

    private List<Quote> mData = new ArrayList<>();
    private String mTitle = "";
    private String mName = "";      // 标的名称（股票名/商品中文名），显示在主图首行
    /** 当前周期（1d/1w/1M/1Q/1Y…） */
    private String mInterval = "1d";
    /** 底部时间轴高度 */
    private float mAxisHeight = 0f;
    /** 时间轴格式化器按 pattern 复用 */
    private SimpleDateFormat mAxisFormatter;
    private String mAxisPattern = "";
    private int mPanelMode = PANEL_VOLUME;
    /**
     * 用户手动点选过的副图：-1 = 还没选过，跟随默认；
     * 选定后刷新数据（自动刷新 / 切换周期）不再将其重置为成交量。
     */
    private int mPanelLocked = -1;
    /** true = 折线（分时）模式：1分钟这种超短周期下蜡烛过密，改画收盘价折线 */
    private boolean mLineMode = false;
    /** 分时昨收基准价；<=0 时从数据回溯 */
    private float mPrevClose = 0f;
    private QuoteInfoListener mListener;
    /** 实时盘口快照，没有时为 null */
    private Snapshot mSnapshot;
    /** 浮窗静置自动收起的延时 */
    private static final long TOOLTIP_IDLE_MS = 5000L;
    private final Runnable mHideTooltip = new Runnable() {
        @Override
        public void run() {
            if (mCrosshair) {
                scheduleTooltipHide();
                return;
            }
            clearSelection();
        }
    };

    private float mDensity = 2f;
    private float mScaledDensity = 1f;
    private final RectF mMainRect = new RectF();
    private final RectF mPanelRect = new RectF();
    private float mHeaderHeight;
    private float mAxisTop;

    /** 默认 K 线槽宽，标记缩放也以它为基准 */
    private static final float DEFAULT_SLOT_DP = 8f;
    /** 最大槽宽占屏幕宽度的比例：放大到单根 K 线占大部分视野 */
    private static final float MAX_SLOT_RATIO = 0.75f;
    /** 最小槽宽：亚像素级可一屏看完全部已加载 K 线 */
    private static final float MIN_SLOT_DP = 0.45f;
    /** 每根K线占的宽度(px)，双指缩放改变；视窗由此推出可显示的根数 */
    private float mSlot;
    /** 亚像素拖动偏移，取值 (-slot, 0] */
    private float mScrollOffsetX;
    private int mStart;        // 视窗首根下标
    private int mVisible;      // 视窗根数
    private int mSelected = -1;
    private boolean mPendingTail = true;
    private int mDecimals = 2;
    /** 上一次生效的纵轴量程 [低, 高]：用于迟滞，避免刷新时整幅图上下抖 */
    private float[] mRange = null;
    /** 纵轴收窄的死区（占当前量程的比例）：小于它就不改量程 */
    /** 量程跨度收窄的死区（占当前量程的比例）：小于它就不收窄，避免刷新抖动 */
    private static final float RANGE_DEAD_BAND = 0.03f;

    /** 按数据版本缓存的价格序列与指标：拖动/缩放每一帧都读同一份结果 */
    private int mDataVersion;
    private int mIndicatorVersion = -1;
    private float[] mCloses;
    private float[] mHighs;
    private float[] mLows;
    private float[] mVolumes;
    private float[] mMa5;
    private float[] mMa10;
    private float[] mMa20;
    private Indicators.Boll mBoll;
    private Indicators.Macd mMacd;
    private float[] mRsiValues;
    private Indicators.Kdj mKdj;
    private float[] mCci;
    private Indicators.Dmi mDmi;
    private float[] mObv;
    private float mCloseSum;
    private float[] mClosePrefix;
    private boolean mHasVolume;
    /** 标记计算时实际开启的掩码，切换开关后据此重算 */
    private int mMarksMask = -1;
    private final float[] mMarkTextWidths = new float[MarkEngine.MK_COUNT];

    private float mLastX;
    private int mActivePointerId = -1;
    private boolean mMoved;
    private boolean mScaling;
    private final ScaleGestureDetector mScaleDetector;
    /** 长按进入十字光标跟随，暂停滚动 */
    private boolean mCrosshair;
    private final GestureDetector mGestureDetector;
    /** fling 惯性滚动状态 */
    private final OverScroller mScroller;
    private VelocityTracker mVelocityTracker;
    // ===== 多空标记 =====
    // 同一根可能命中多个信号，按位存；位定义见 MarkEngine.MK_*。
    /** 每根 K 线的多空标记，setData 时算好 */
    private int[] mMarks;
    /** 反弹 / 超买回落的颜色（深浅模式自适应），跟九转、金叉死叉用的涨跌色分开 */
    private int mReboundColor = 0xFFC2185B;
    /** 多空标记是否显示（行情页一个开关管全部标记） */
    /** 启用的多空标记位掩码，每一位对应一个 MarkEngine.MK_* */
    private int mEnabledMarks = defaultMarks();

    public KLineView(Context context) {
        this(context, null);
    }

    public KLineView(Context context, AttributeSet attrs) {
        super(context, attrs);
        mDensity = getResources().getDisplayMetrics().density;
        mScaledDensity = getResources().getDisplayMetrics().scaledDensity;
        mSlot = dp(DEFAULT_SLOT_DP);
        setBackgroundColor(mBg);
        mScroller = new OverScroller(context);
        mGestureDetector = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override
                // 长按后进入十字跟随：之后的 ACTION_MOVE 全部用于移动光标，滚动被挂起
            public void onLongPress(MotionEvent e) {
                if (mScaling || e.getPointerCount() > 1) return;
                mCrosshair = true;
                if (mVelocityTracker != null) mVelocityTracker.clear();
                select(indexOfX(e.getX()));
            }

            @Override
                // 双击复位：默认槽宽 + 跳最新
            public boolean onDoubleTap(MotionEvent e) {
                mScroller.forceFinished(true);
                mSlot = dp(DEFAULT_SLOT_DP);
                mScrollOffsetX = 0f;
                mPendingTail = true;
                mSelected = -1;
                cancelTooltipHide();
                computeVisible();
                clampStart();
                publishSelection();
                invalidate();
                return true;
            }
        });
        mScaleDetector = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScaleBegin(ScaleGestureDetector detector) {
                mScaling = true;
                return true;
            }

            @Override
            public boolean onScale(ScaleGestureDetector detector) {
                // 以手指落点下的那根 K 线为锚：缩放后让它仍停在原来的屏幕位置，
                // 跟手不跳变。原先是把锚点拽到画面中心，双指缩放时整幅图会明显抖动。
                if (mMainRect.width() <= 0) return true;
                float focusX = detector.getFocusX();
                // 反解 mStart 使 xOf(anchor) ≈ focusX，锚点始终贴着手指
                int anchor = mStart + (int) Math.floor(
                        (focusX - mMainRect.left - mScrollOffsetX) / mSlot);
                mSlot = clamp(mSlot * detector.getScaleFactor(), minSlot(), maxSlot());
                computeVisible();
                float desired = anchor + 0.5f - (focusX - mMainRect.left) / mSlot;
                mStart = (int) Math.floor(desired);
                mScrollOffsetX = (mStart - desired) * mSlot;
                clampStart();
                invalidate();
                return true;
            }

            @Override
            public void onScaleEnd(ScaleGestureDetector detector) {
                mScaling = false;
            }
        });
    }

    /** 整套换色并立即重绘 */
    public void setPalette(MarketPalette p) {
        if (p == null) return;
        mBg = p.bg;
        mGrid = p.grid;
        mText = p.axis;
        mTextDim = p.textDim;
        mUp = p.up;
        mDown = p.down;
        mFlat = p.flat;
        mMaColors = new int[]{p.ma5, p.ma10, p.ma20};
        mCursor = p.cursor;
        mDif = p.dif;
        mDea = p.dea;
        mRsi = p.rsi;
        mBollUpper = p.bollUpper;
        mBollLower = p.bollLower;
        mTooltipBg = p.tooltipBg;
        mTooltipStroke = p.tooltipStroke;
        mTooltipText = p.tooltipText;
        mTooltipTextDim = p.tooltipTextDim;
        mTrend = p.trend;
        mTrendFill = (p.trend & 0x00FFFFFF) | 0x33000000;    // 同色 20% 透明做面积
        mAvg = p.avg;
        mReboundColor = p.rebound;
        setBackgroundColor(mBg);
        invalidate();
    }

    /** 涨跌幅文本色：按百分比符号取色 */
    private int changeColor(float percent) {
        return percent > 0f ? mUp : (percent < 0f ? mDown : mFlat);
    }

    /** 九转与反弹信号的总开关（行情页上两者共用一个按钮） */
    /** 全部标记类型与主图曲线都开启时的掩码 */
    public static int allMarks() {
        return (1 << SELECTABLE_COUNT) - 1;
    }

    /** 默认显示常用信号（九转、RSI、MACD）及主图曲线，减少初次打开时的标记拥挤。 */
    public static int defaultMarks() {
        int commonSignals = (1 << MarkEngine.MK_NINE_BUY)
                | (1 << MarkEngine.MK_NINE_SELL)
                | (1 << MarkEngine.MK_REBOUND)
                | (1 << MarkEngine.MK_FALLBACK)
                | (1 << MarkEngine.MK_MACD_GOLD)
                | (1 << MarkEngine.MK_MACD_DEAD);
        return commonSignals | overlayMask();
    }

    /** 开关对话框名称，下标与 allMarks() 位一致 */
    public static String[] signalLabels() {
        String[] labels = new String[SELECTABLE_COUNT];
        System.arraycopy(MarkEngine.MK_LABELS, 0, labels, 0, MarkEngine.MK_COUNT);
        System.arraycopy(OVERLAY_LABELS, 0, labels, MarkEngine.MK_COUNT, OVERLAY_LABELS.length);
        return labels;
    }

    public static int signalCount() {
        return SELECTABLE_COUNT;
    }

    public static int markCount() {
        return MarkEngine.MK_COUNT;
    }

    /** 主图曲线（非多空标记）占的位，迁移旧版只有标记开关的配置时用 */
    public static int overlayMask() {
        return allMarks() ^ ((1 << MarkEngine.MK_COUNT) - 1);
    }

    /** 按位启停某几类多空标记：0 表示全关，allMarks() 表示全开 */
    public void setEnabledMarks(int mask) {
        if (mEnabledMarks == mask) return;
        mEnabledMarks = mask;
        mMarks = mEnabledMarks == 0 ? new int[mData.size()] : MarkEngine.compute(mData, mEnabledMarks);
        mMarksMask = mEnabledMarks;
        invalidate();
    }

    public int getEnabledMarks() {
        return mEnabledMarks;
    }

    /** 兼容旧调用：true 全开、false 全关 */
    public void setShowSignals(boolean show) {
        setEnabledMarks(show ? allMarks() : 0);
    }

    /** true = 折线（分时）模式：1分钟这种超短周期下蜡烛过密，改画收盘价折线 */
    public void setLineMode(boolean lineMode) {
        if (mLineMode == lineMode) return;
        mLineMode = lineMode;
        mRange = null;
        mSlot = clamp(mSlot, minSlot(), maxSlot());
        mScrollOffsetX = 0f;
        computeVisible();
        clampStart();
        invalidate();
    }

    /**
     * 分时图那条基准线 —— 昨收（见 {@code prevClose}）。
     *
     * 分时数据只含当天这一段，昨收不在其中，「回溯上一个交易日的最后一根」推不出来；
     * 换标的时由 caller 直接给，没给（或给了 0）才回退到推算。
     */
    public void setPrevClose(float prevClose) {
        mPrevClose = prevClose;
        invalidate();
    }

    /** 设置当前周期：季/年线的时间轴按周期出标签，避免长跨度下退化成年份刷屏 */
    public void setInterval(String interval) {
        String next = interval == null || interval.isEmpty() ? "1d" : interval;
        if (mInterval.equals(next)) return;
        mInterval = next;
        mRange = null;
        // 缩放槽宽不能跨周期沿用：分时点数随时段变化，computeVisible() 为铺满宽度
        // 会按分时点数放大 mSlot，带到中长周期后同屏根数就被分时点数决定了。
        // 这里先复位，等新周期数据到齐后再由 setData 按新数据计算视窗。
        mSlot = dp(DEFAULT_SLOT_DP);
        mScrollOffsetX = 0f;
        mPendingTail = true;
        mSelected = -1;
        cancelTooltipHide();
        publishSelection();
        invalidate();
    }

    /** 以视窗中心为锚缩放：factor>1 放大，<1 缩小 */
    public void zoom(float factor) {
        if (factor <= 0 || mMainRect.width() <= 0 || mData.isEmpty()) return;
        float centerX = (mMainRect.left + mMainRect.right) / 2f;
        int anchor = mStart + Math.max(0, (int) Math.floor(
                (centerX - mMainRect.left - mScrollOffsetX) / mSlot));
        mSlot = clamp(mSlot * factor, minSlot(), maxSlot());
        computeVisible();
        float desired = anchor + 0.5f - (centerX - mMainRect.left) / mSlot;
        mStart = (int) Math.floor(desired);
        mScrollOffsetX = (mStart - desired) * mSlot;
        clampStart();
        if (mStart + mVisible >= mData.size()) mPendingTail = true;
        invalidate();
    }

    /** 一屏放下全部已加载 K 线 */
    public void fitAll() {
        if (mData.isEmpty() || mMainRect.width() <= 0) return;
        mSlot = clamp(mMainRect.width() / mData.size(), minSlot(), maxSlot());
        mScrollOffsetX = 0f;
        mPendingTail = true;
        computeVisible();
        clampStart();
        invalidate();
    }

    public void setName(String name) {
        mName = name == null ? "" : name;
        invalidate();
    }

    public void setInfoListener(QuoteInfoListener listener) {
        mListener = listener;
    }

    /**
     * 实时盘口（市值 / 市盈 / 换手）：换标的时先传 null 清掉，取到再传进来。
     * 只有部分标的（A股 / 港股）拿得到，没有的时候详情小窗只显示 K 线自带的数据。
     */
    public void setSnapshot(Snapshot snapshot) {
        mSnapshot = snapshot;
        invalidate();
    }

    /**
     * 装载数据并立即重绘。自动刷新也走这里，故做"就地更新"：
     * 贴尾时继续跟随最新；用户在看历史/选中某根时保持不动；量程迟滞防抖。
     */
    public void setData(String title, List<Quote> quotes) {
        String oldTitle = mTitle;
        mTitle = title == null ? "" : title;
        boolean symbolChanged = !oldTitle.equals(mTitle);
        if (symbolChanged) {
            mRange = null;
            mSelected = -1;
            cancelTooltipHide();
            // 标题含周期：换标的或换周期时都从默认槽宽、贴最新重新起算，
            // 不让上一组数据（尤其是分时点数）决定新周期的同屏根数。
            mSlot = dp(DEFAULT_SLOT_DP);
            mScrollOffsetX = 0f;
            mPendingTail = true;
        }
        int oldSize = mData.size();
        boolean resetView = symbolChanged || oldSize == 0;
        boolean atTail = resetView || mPendingTail || mStart + mVisible >= oldSize;
        int keepStart = mStart;
        int keepSelected = resetView ? -1 : mSelected;

        mData = sanitize(quotes);
        // 无成交量（如部分外汇源）时默认展示 MACD，而不是空面板（与脚本口径一致）；
        // 手动切过的副图保持锁定；锁了量但该源无量则回落 MACD
        if (resetView) {
            computeLayout();
            mScrollOffsetX = 0f;
        }
        mDataVersion++;
        mIndicatorVersion = -1;
        ensureIndicatorCache();
        mMarks = MarkEngine.compute(mData, mEnabledMarks);
        mMarksMask = mEnabledMarks;
        mPendingTail = atTail;
        if (mPanelLocked >= 0) {
            mPanelMode = (mPanelLocked == PANEL_VOLUME && !mHasVolume) ? PANEL_MACD : mPanelLocked;
        } else {
            mPanelMode = mHasVolume ? PANEL_VOLUME : PANEL_MACD;
        }
        if (!atTail) {
            mStart = Math.max(0, Math.min(keepStart, Math.max(0, mData.size() - 1)));
        }
        mSelected = (keepSelected >= 0 && keepSelected < mData.size()) ? keepSelected : -1;
        if (mSelected < 0) cancelTooltipHide();
        computeVisible();
        clampStart();
        publishSelection();
        invalidate();
    }

    /** 按数据版本缓存指标，绘制时复用 */
    private void ensureIndicatorCache() {
        if (mIndicatorVersion == mDataVersion && mCloses != null) return;
        mIndicatorVersion = mDataVersion;
        int n = mData.size();
        mCloses = new float[n];
        mHighs = new float[n];
        mLows = new float[n];
        mVolumes = new float[n];
        mClosePrefix = new float[n + 1];
        boolean hasVolume = false;
        for (int i = 0; i < n; i++) {
            Quote q = mData.get(i);
            mCloses[i] = q.close;
            mHighs[i] = q.high;
            mLows[i] = q.low;
            mVolumes[i] = q.volume;
            mClosePrefix[i + 1] = mClosePrefix[i] + q.close;
            if (q.volume > 0f) hasVolume = true;
        }
        mCloseSum = mClosePrefix[n];
        mHasVolume = hasVolume;
        mMa5 = Indicators.sma(mCloses, 5);
        mMa10 = Indicators.sma(mCloses, 10);
        mMa20 = Indicators.sma(mCloses, 20);
        mBoll = Indicators.boll(mCloses, 20, 2f);
        mMacd = Indicators.macd(mCloses, 12, 26, 9);
        mRsiValues = Indicators.rsi(mCloses, 14);
        mKdj = Indicators.kdj(mHighs, mLows, mCloses, 9, 3, 3);
        mCci = Indicators.cci(mHighs, mLows, mCloses, 14);
        mDmi = Indicators.dmi(mHighs, mLows, mCloses, 14);
        mObv = Indicators.obv(mCloses, mVolumes);
    }

    /** 按 2 倍分辨率导出当前图表，未测量好返回 null */
    public Bitmap exportBitmap() {
        if (getWidth() <= 0 || getHeight() <= 0) return null;
        Bitmap bitmap = Bitmap.createBitmap(getWidth() * 2, getHeight() * 2, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        canvas.scale(2f, 2f);
        draw(canvas);
        return bitmap;
    }

    /** 滤掉无时间戳、四价非有限或全为 0 的行 */
    private static List<Quote> sanitize(List<Quote> quotes) {
        List<Quote> out = new ArrayList<>();
        if (quotes == null) return out;
        for (Quote q : quotes) {
            if (q == null || q.time == null) continue;
            if (!isFinite(q.open) || !isFinite(q.high) || !isFinite(q.low) || !isFinite(q.close)) continue;
            if (q.open == 0f && q.high == 0f && q.low == 0f && q.close == 0f) continue;
            float volume = isFinite(q.volume) && q.volume >= 0f ? q.volume : 0f;
            float amount = isFinite(q.amount) && q.amount >= 0f ? q.amount : 0f;
            if (volume == q.volume && amount == q.amount) out.add(q);
            else out.add(new Quote(q.time, q.open, q.high, q.low, q.close,
                    volume, amount, q.turnoverRate));
        }
        return out;
    }

    private static boolean isFinite(float value) {
        return !Float.isNaN(value) && !Float.isInfinite(value);
    }

    /** 循环切换底部副图，返回当前副图名；手动切过之后记下来，刷新不再被重置 */
    public String cyclePanel() {
        mPanelMode = (mPanelMode + 1) % PANEL_NAMES.length;
        mPanelLocked = mPanelMode;
        invalidate();
        return PANEL_NAMES[mPanelMode];
    }

    /** 数据不够时用到的指标回退到成交量，避免整屏 NaN */
    private int effectivePanelMode() {
        if (mPanelMode == PANEL_RSI && mData.size() <= 14) return PANEL_VOLUME;
        if (mPanelMode == PANEL_CCI && mData.size() <= 14) return PANEL_VOLUME;
        if (mPanelMode == PANEL_DMI && mData.size() <= 28) return PANEL_VOLUME;
        return mPanelMode;
    }

    /** 换数据源时清掉手动选择，重新按该源的默认副图显示 */
    public void resetPanelChoice() {
        mPanelLocked = -1;
        mPanelMode = hasVolume() ? PANEL_VOLUME : PANEL_MACD;
        invalidate();
    }

    public String getPanelName() {
        return PANEL_NAMES[mPanelMode];
    }
    // ===== 布局 =====
    @Override
    protected void onDetachedFromWindow() {
        cancelTooltipHide();
        super.onDetachedFromWindow();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        mDensity = getResources().getDisplayMetrics().density;
        mScaledDensity = getResources().getDisplayMetrics().scaledDensity;
        float oldMainW = mMainRect.width();
        int oldVisible = mVisible;
        computeLayout();
        float newMainW = mMainRect.width();
        // 旋转/尺寸变化保持可见根数，而不是保持槽宽：横屏更宽时同步放大槽宽，
        // 否则原有槽宽会把 K 线挤在左侧、右边留一大片空白。
        if (oldMainW > 0 && newMainW > 0 && oldVisible > 0
                && Math.abs(newMainW - oldMainW) > 1f) {
            mSlot = clamp(mSlot * newMainW / oldMainW, minSlot(), maxSlot());
        }
        computeVisible();
        clampStart();
    }

    private void computeLayout() {
        float w = getWidth();
        float h = getHeight();
        if (w <= 0 || h <= 0) return;
        float padL = dp(4);
        float padR = dp(44);
        if (!mData.isEmpty()) {
            float lo = Float.MAX_VALUE;
            float hi = -Float.MAX_VALUE;
            for (Quote q : mData) {
                lo = Math.min(lo, Math.min(q.low, q.close));
                hi = Math.max(hi, Math.max(q.high, q.close));
            }
            if (lo != Float.MAX_VALUE) {
                mTextPaint.setTextSize(sp(9));
                String probe = fmt(hi);
                String lowProbe = fmt(lo);
                if (lowProbe.length() > probe.length()) probe = lowProbe;
                padR = Math.max(dp(40), Math.min(dp(64), mTextPaint.measureText(probe) + dp(8)));
            }
        }
        boolean landscape = w > h;
        float padB = dp(landscape ? 2 : 4);
        // 横屏压缩顶部信息区、主副图间距和时间轴，给图表内容更多可用高度。
        float gap = dp(landscape ? 2 : 3);
        mHeaderHeight = dp(landscape ? 32 : 40);
        float axisH = landscape ? Math.max(dp(14), sp(11)) : Math.max(dp(18), sp(14));
        mAxisHeight = axisH;
        float top = mHeaderHeight;
        float rest = h - top - axisH - gap - padB;
        if (rest < dp(60)) {
            mMainRect.set(padL, top, w - padR, Math.max(top + dp(30), h - padB - axisH));
            mPanelRect.setEmpty();
            mAxisTop = mMainRect.bottom;
            return;
        }
        // 副图只做紧凑参考，把更多高度让给主图 K 线
        float mainRatio = landscape ? 0.76f : 0.83f;
        float mainH = Math.max(dp(landscape ? 48 : 70), rest * mainRatio);
        float panelH = Math.max(dp(landscape ? 22 : 26), rest - mainH);
        if (mainH + panelH > rest) mainH = rest - panelH;
        mMainRect.set(padL, top, w - padR, top + mainH);
        mPanelRect.set(padL, top + mainH + gap, w - padR, top + mainH + gap + panelH);
        mAxisTop = mPanelRect.bottom;
    }

    private void computeVisible() {
        float width = Math.max(0f, mMainRect.width());
        int count = mData.size();
        // 全部 K 线都放进视窗还填不满时（横屏常见），把槽宽放大到铺满宽度，
        // 避免右侧留一大片空白。
        if (count > 0 && width > 0) {
            float fit = width / count;
            if (fit > mSlot && fit <= maxSlot()) mSlot = fit;
        }
        float slot = Math.max(mSlot, 1f);
        float delta = Math.max(0f, -mScrollOffsetX / slot);   // 首根被左边缘切掉的比例，0~1
        int visible = mSlot <= 0 ? count
                : (int) Math.floor(delta + width / slot - 0.5f) + 1;
        visible = Math.min(count, Math.max(1, visible));
        mVisible = visible;
        if (mPendingTail) {
            mStart = Math.max(0, count - visible);
            mScrollOffsetX = 0f;
            mPendingTail = false;
        }
    }

    private void clampStart() {
        int maxStart = Math.max(0, mData.size() - mVisible);
        int clamped = Math.max(0, Math.min(mStart, maxStart));
        if (clamped != mStart) mScrollOffsetX = 0f;
        mStart = clamped;
    }

    /** 缩放下限：蜡烛可缩到亚像素，分时允许整日缩进同屏 */
    private float minSlot() {
        if (!mLineMode) return dp(MIN_SLOT_DP);
        float fitAll = mData.isEmpty() ? dp(1) : mMainRect.width() / mData.size();
        return Math.min(dp(1), Math.max(fitAll, dp(0.2f)));
    }

    /** 缩放上限：屏幕宽度的 3/4 */
    private float maxSlot() {
        float w = getWidth() > 0 ? getWidth() : mMainRect.width();
        return Math.max(dp(40f), w * MAX_SLOT_RATIO);
    }

    // ===== 绘制 =====
    /** 标记随 K 线槽宽缩放：缩小时收紧、放大时放大，限制在可读范围内 */
    private float markScale() {
        return clamp(mSlot / dp(DEFAULT_SLOT_DP), 0.5f, 1.6f);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        computeVisible();
        clampStart();
        if (getWidth() <= 0 || getHeight() <= 0) return;

        drawHeader(canvas);
        if (mData.isEmpty() || mVisible <= 0) {
            drawEmpty(canvas);
            return;
        }
        ensureIndicatorCache();
        float[] range = visibleRange();
        updateDecimals(range[0], range[1]);
        drawGrid(canvas, range);
        canvas.save();
        canvas.clipRect(mMainRect);
        drawBoll(canvas, range);
        drawCandles(canvas, range);
        drawMovingAverages(canvas, range);
        drawMainLegends(canvas);
        canvas.restore();
        drawLastPrice(canvas, range);
        drawPanel(canvas);
        drawTimeAxis(canvas);
        drawSelection(canvas, range);
        // 标记允许溢出主图区域；绘制在图表内容层上方。
        drawMarks(canvas, range);
        // 详情浮窗最后绘制，始终覆盖指标文字、箭头及其他图层，保证内容可读。
        drawTooltip(canvas, range);
    }

    private void drawHeader(Canvas canvas) {
        boolean landscape = getWidth() > getHeight();
        float left = dp(landscape ? 7 : 10);
        // 总市值挂在代码行：它是「这只票有多大」的口径，K 线本身没有这个字段，
        // 只有 A股 / 港股那类标的拿得到（见 Snapshot），拿不到就不占位
        float right = getWidth() - dp(landscape ? 7 : 10);
        String cap = mSnapshot != null && mSnapshot.totalCap > 0d
        // 第一行：标的名称（股票名 / 商品中文名）；没解析到名称时第一行就用代码行
                ? "  市值 " + Snapshot.cap(mSnapshot.totalCap) : "";
        String label = mName.isEmpty() ? mTitle + cap : mName;
        mTextPaint.setColor(mText);
        mTextPaint.setTextSize(sp(landscape ? 13 : 15));
        mTextPaint.setTypeface(BOLD_TYPEFACE);
        mTextPaint.setTextAlign(Paint.Align.LEFT);
        canvas.drawText(fit(label, right - left), left, sp(landscape ? 14 : 17), mTextPaint);
        mTextPaint.setTypeface(NORMAL_TYPEFACE);
        // 第二行：代码/周期 + 市值 + 区间涨跌 + 最新价
        mTextPaint.setTextSize(sp(landscape ? 9 : 11));
        mTextPaint.setTextAlign(Paint.Align.LEFT);
        String code = mName.isEmpty() ? "" : mTitle + cap;
        float secondRowY = sp(landscape ? 27 : 32);
        if (!mData.isEmpty()) {
            Quote last = mData.get(mData.size() - 1);
            float base = mData.size() > 1 ? mData.get(mData.size() - 2).close : last.open;
            float percent = last.changePercent(base);
            String price = String.format(Locale.US, "%s  %+.2f%%", fmt(last.close), percent);
            float priceWidth = mTextPaint.measureText(price);
            if (!code.isEmpty()) {
                // 右侧价格为右对齐，代码行仅使用其左侧空间，避免与市值重叠
                mTextPaint.setColor(mTextDim);
                String fitted = fit(code, right - left - priceWidth - dp(8));
                canvas.drawText(fitted, left, secondRowY, mTextPaint);
                drawRangeChange(canvas, left + mTextPaint.measureText(fitted) + dp(8),
                        right - priceWidth - dp(8), secondRowY);
            } else {
                drawRangeChange(canvas, left, right - priceWidth - dp(8), secondRowY);
            }
            mTextPaint.setColor(changeColor(percent));
            mTextPaint.setTextAlign(Paint.Align.RIGHT);
            canvas.drawText(price, right, secondRowY, mTextPaint);
        } else if (!code.isEmpty()) {
            mTextPaint.setColor(mTextDim);
            canvas.drawText(fit(code, right - left), left, secondRowY, mTextPaint);
        }
    }

    /**
     * 可见区域区间涨跌幅：可见首尾两根K线的收盘价之比，颜色随涨跌。
     * 平移 / 缩放都会走到 onDraw，因此始终跟随当前视窗实时刷新。
     */
    private void drawRangeChange(Canvas canvas, float x, float limitRight, float y) {
        if (mData.size() < 2 || mVisible <= 0 || x >= limitRight) return;
        int start = indexOfX(mMainRect.left);
        int end = indexOfX(mMainRect.right);
        if (start < 0 || end < 0) return;
        if (end < start) {
            int swap = start;
            start = end;
            end = swap;
        }
        if (end <= start) return;
        float pct = mData.get(end).changePercent(mData.get(start).close);
        String text = String.format(Locale.US, "区间 %+.2f%%", pct);
        if (mTextPaint.measureText(text) > limitRight - x) return;   // 放不下就不出，别压到价格
        mTextPaint.setColor(changeColor(pct));
        canvas.drawText(text, x, y, mTextPaint);
    }

    /** 超宽时截断并补省略号 */
    private String fit(String text, float availPx) {
        if (text.isEmpty() || availPx <= 0f) return "";
        if (mTextPaint.measureText(text) <= availPx) return text;
        String ell = "…";
        float ellWidth = mTextPaint.measureText(ell);
        int end = text.length();
        while (end > 1 && mTextPaint.measureText(text.substring(0, end)) + ellWidth > availPx) {
            end--;
        }
        return end > 1 ? text.substring(0, end) + ell : "";
    }

    private void drawEmpty(Canvas canvas) {
        mTextPaint.setColor(mTextDim);
        mTextPaint.setTextSize(sp(13));
        mTextPaint.setTextAlign(Paint.Align.CENTER);
        canvas.drawText("暂无行情数据", getWidth() / 2f, getHeight() / 2f, mTextPaint);
    }

    /** 视窗 [最低, 最高]：对称留白 + 收窄迟滞 */
    private float[] visibleRange() {
        float min = Float.MAX_VALUE;
        float max = -Float.MAX_VALUE;
        for (int i = mStart; i < mStart + mVisible && i < mData.size(); i++) {
            Quote q = mData.get(i);
            if (q.low < min) min = q.low;
            if (q.high > max) max = q.high;
        }
        if (min == Float.MAX_VALUE) {
            if (mRange == null) mRange = new float[2];
            mRange[0] = 0f;
            mRange[1] = 1f;
            return mRange;
        }
            // 分时图要保证昨收这条基准线落在可视范围内，否则它会被画到框外
        if (mLineMode) {
            float base = prevClose();
            if (base > 0f) {
                min = Math.min(min, base);
                max = Math.max(max, base);
            }
        }
        float pad = (max - min) * 0.06f;
        if (pad <= 0) pad = Math.max(Math.abs(max) * 0.01f, 0.5f);
        float lo = min - pad;
        float hi = max + pad;
        if (mRange != null) {
            float cLo = mRange[0];
            float cHi = mRange[1];
            // 量程迟滞（双向）：新极值落在旧量程内一个死区内就不动，避免每个 Tick 整幅图上下抖
            float oldSpan = Math.max(1e-6f, cHi - cLo);
            float oldCenter = (cLo + cHi) * 0.5f;
            float wantSpan = hi - lo;
            float wantCenter = (lo + hi) * 0.5f;
            float centerDelta = Math.abs(wantCenter - oldCenter);
            float span = centerDelta > oldSpan * RANGE_DEAD_BAND
                    ? wantSpan
                    : Math.max(wantSpan, oldSpan * (1f - RANGE_DEAD_BAND));
            float slack = (span - wantSpan) * 0.5f;
            float centerDead = Math.min(slack, oldSpan * RANGE_DEAD_BAND * 0.5f);
            float center = centerDelta < centerDead ? oldCenter : wantCenter;
            lo = center - span * 0.5f;
            hi = center + span * 0.5f;
        }
        if (mRange == null) mRange = new float[2];
        mRange[0] = lo;
        mRange[1] = hi;
        return mRange;
    }

    private void drawGrid(Canvas canvas, float[] range) {
        mLinePaint.setStyle(Paint.Style.STROKE);
        mLinePaint.setStrokeWidth(1f);
        mLinePaint.setColor(mGrid);
        mLinePaint.setPathEffect(null);
        if (!mPanelRect.isEmpty()) {
            canvas.drawLine(mMainRect.left, mMainRect.bottom, mMainRect.right, mMainRect.bottom, mLinePaint);
        // 5 条水平线 + 右侧价格刻度
        }
        mTextPaint.setColor(mTextDim);
        mTextPaint.setTextSize(sp(9));
        mTextPaint.setTextAlign(Paint.Align.LEFT);
        float lastPriceY = Float.NaN;
        if (!mData.isEmpty()) lastPriceY = yOf(mData.get(mData.size() - 1).close, range);
        float tickLabelHalfHeight = sp(6f);
        for (int i = 0; i <= 4; i++) {
            float y = mMainRect.top + mMainRect.height() * i / 4f;
            drawDashedLine(canvas, mMainRect.left, y, mMainRect.right, y, mGrid);
            // 最新价色块占据右侧价格轴；隐藏其覆盖范围内的刻度文字，避免两种价格叠印。
            boolean coveredByLastPrice = !Float.isNaN(lastPriceY)
                    && Math.abs(y - lastPriceY) < sp(7f) + tickLabelHalfHeight;
            if (!coveredByLastPrice) {
                canvas.drawText(fmt(priceAt(y, range)), mMainRect.right + dp(4), y + sp(3), mTextPaint);
            }
        // 垂直网格线：与时间轴刻度同位（参考 PhoneStock 的经线），首条贴左边框不画
        }
        int step = Math.max(1, mVisible / 6);
        int first = indexOfX(mMainRect.left);
        int last = indexOfX(mMainRect.right);
        float gridBottom = mPanelRect.isEmpty() ? mMainRect.bottom : mPanelRect.bottom;
        canvas.save();
        canvas.clipRect(mMainRect.left, mMainRect.top, mMainRect.right, gridBottom);
        for (int i = first + step; i <= last; i += step) {
            float x = xOf(i);
            drawDashedLine(canvas, x, mMainRect.top, x, gridBottom, mGrid);
        }
        canvas.restore();
    }

        // 四价同值时画折线，蜡烛会是一串断横杠
    private void drawCandles(Canvas canvas, float[] range) {
        if (mLineMode || !hasIntradayRange()) {
            drawTrendLine(canvas, range);
            return;
        // 与脚本一致：K线越密实体越宽，避免密集处连成整片
        }
        float body = mVisible <= 240 ? 0.62f : (mVisible <= 600 ? 0.76f : 0.9f);
        float halfWidth = Math.max(0.6f, mSlot * body / 2f);
        // 槽宽小于约 1.6dp 时实体会互相糊成一片，只画高低线（常见行情软件做法）
        boolean thin = mSlot < dp(1.6f);
        mPaint.setStyle(Paint.Style.FILL);
        mLinePaint.setStrokeWidth(thin ? 1f : Math.max(1f, halfWidth * 0.28f));
        mLinePaint.setPathEffect(null);
        for (int i = mStart; i < mStart + mVisible && i < mData.size(); i++) {
            Quote q = mData.get(i);
            int color = q.isUp() ? mUp : mDown;
            float cx = xOf(i);
            mLinePaint.setColor(color);
            canvas.drawLine(cx, yOf(q.high, range), cx, yOf(q.low, range), mLinePaint);
            if (thin) continue;
            float top = yOf(Math.max(q.open, q.close), range);
            float bottom = yOf(Math.min(q.open, q.close), range);
            mPaint.setColor(color);
            canvas.drawRect(cx - halfWidth, top, cx + halfWidth, Math.max(bottom, top + 1f), mPaint);
        }
    }

    /** 视窗内有没有任何一根带真实振幅：全都没有就说明这份数据没有 OHLC */
    private boolean hasIntradayRange() {
        for (int i = mStart; i < mStart + mVisible && i < mData.size(); i++) {
            Quote q = mData.get(i);
            if (q.high > q.low) return true;
        }
        return false;
    }

    /** 分时曲线 + 面积；点密时直连 */
    private void drawTrendLine(Canvas canvas, float[] range) {
        int first = Math.max(0, mStart);
        int last = Math.min(mData.size() - 1, mStart + mVisible - 1);
        int n = last - first + 1;
        // 只有一笔最新价（美元指数分时源挂掉、只剩实时快照时就是这样）：画一条水平线，
        // 别让绘图区空着——空的折线区会被当成「加载失败」
        if (n < 1) return;
        if (n == 1) {
            float y = yOf(mData.get(first).close, range);
            mLinePaint.setStyle(Paint.Style.STROKE);
            mLinePaint.setStrokeWidth(dp(1.4f));
            mLinePaint.setPathEffect(null);
            mLinePaint.setColor(mTrend);
            canvas.drawLine(mMainRect.left, y, mMainRect.right, y, mLinePaint);
            mPaint.setStyle(Paint.Style.FILL);
            mPaint.setColor(mTrend);
            canvas.drawCircle(mMainRect.right, y, dp(2.2f), mPaint);
            drawPrevCloseAxis(canvas, range);
            return;
        }
        float[] xs = new float[n];
        float[] ys = new float[n];
        for (int i = 0; i < n; i++) {
            xs[i] = xOf(first + i);
            ys[i] = yOf(mData.get(first + i).close, range);
        }
        boolean dense = n > 2 && (xs[1] - xs[0]) < dp(1.5f);
        float[] tangents = dense ? null : ChartMath.monotoneTangents(xs, ys, n);

        mPaint.setStyle(Paint.Style.FILL);
        mPaint.setColor(mTrendFill);
        canvas.drawPath(buildCurvePath(xs, ys, tangents, dense, mMainRect.bottom), mPaint);

        mLinePaint.setStyle(Paint.Style.STROKE);
        mLinePaint.setStrokeWidth(dp(1.4f));
        mLinePaint.setPathEffect(null);
        mLinePaint.setColor(mTrend);
        canvas.drawPath(buildCurvePath(xs, ys, tangents, dense, -1f), mLinePaint);

        mPaint.setColor(mTrend);
        canvas.drawCircle(xs[n - 1], ys[n - 1], dp(2.2f), mPaint);
        drawAverageLine(canvas, range, first, n, xs);
        drawPrevCloseAxis(canvas, range);
    }

    /** 分时曲线路径：baseY >= 0 时闭合成面积 */
    private Path buildCurvePath(float[] xs, float[] ys, float[] tangents, boolean dense, float baseY) {
        Path path = new Path();
        int n = xs.length;
        if (baseY >= 0f) {
            path.moveTo(xs[0], baseY);
            path.lineTo(xs[0], ys[0]);
        } else {
            path.moveTo(xs[0], ys[0]);
        }
        for (int i = 0; i < n - 1; i++) {
            if (dense) {
                path.lineTo(xs[i + 1], ys[i + 1]);
                continue;
            }
            float dx = xs[i + 1] - xs[i];
            float c1x = xs[i] + dx / 3f;
            float c1y = ys[i] + tangents[i] * dx / 3f;
            float c2x = xs[i + 1] - dx / 3f;
            float c2y = ys[i + 1] - tangents[i + 1] * dx / 3f;
            path.cubicTo(c1x, c1y, c2x, c2y, xs[i + 1], ys[i + 1]);
        }
        if (baseY >= 0f) {
            path.lineTo(xs[n - 1], baseY);
            path.close();
        }
        return path;
    }

    /** 分时均价线：从当日首根累计均价，平移后读数仍正确；仅在真分时（有昨收）时画 */
    private void drawAverageLine(Canvas canvas, float[] range, int first, int n, float[] xs) {
        if (mPrevClose <= 0f) return;
        float[] ys = new float[n];
        for (int i = 0; i < n; i++) {
            int index = first + i;
            ys[i] = yOf(mClosePrefix[index + 1] / (index + 1), range);
        }
        boolean dense = n > 2 && (xs[1] - xs[0]) < dp(1.5f);
        float[] tangents = dense ? null : ChartMath.monotoneTangents(xs, ys, n);
        mLinePaint.setStyle(Paint.Style.STROKE);
        mLinePaint.setStrokeWidth(dp(1));
        mLinePaint.setPathEffect(null);
        mLinePaint.setColor(mAvg);
        // 图例跟 MA 一行排：均价值画在最后
        canvas.drawPath(buildCurvePath(xs, ys, tangents, dense, -1f), mLinePaint);
    }

    /** 分时骨架：昨收基准虚线 + 区内上/中/下三档百分比刻度 */
    private void drawPrevCloseAxis(Canvas canvas, float[] range) {
        float base = prevClose();
        if (base <= 0f) return;
        float y = yOf(base, range);
        drawDashedLine(canvas, mMainRect.left, y, mMainRect.right, y, mGrid);
        mTextPaint.setTextSize(sp(8));
        mTextPaint.setTextAlign(Paint.Align.RIGHT);
        mTextPaint.setColor(mTextDim);
        float right = mMainRect.right - dp(2);
        canvas.drawText(percentAt(base, base), right, y - dp(2), mTextPaint);
        canvas.drawText(percentAt(priceAt(mMainRect.top, range), base),
                right, mMainRect.top + sp(9), mTextPaint);
        canvas.drawText(percentAt(priceAt(mMainRect.bottom, range), base),
                right, mMainRect.bottom - dp(2), mTextPaint);
    }

    /** 相对昨收的涨跌幅文本 */
    private static String percentAt(float price, float base) {
        if (base <= 0f) return "";
        return String.format(Locale.US, "%+.2f%%", (price - base) / base * 100f);
    }

    /** 昨收：优先外部值，否则回溯前一根收盘 */
    private float prevClose() {
        if (mPrevClose > 0f) return mPrevClose;
        if (mData.isEmpty()) return 0f;
        String lastDay = ChartTime.dayOf(mData.get(mData.size() - 1).time);
        if (lastDay == null) return 0f;
        int i = mData.size() - 1;
        while (i > 0 && lastDay.equals(ChartTime.dayOf(mData.get(i - 1).time))) i--;
        return i > 0 ? mData.get(i - 1).close : mData.get(i).open;
    }

    /** 布林带：勾选的轨道画在蜡烛下方，并裁剪在主图区域内 */
    private void drawBoll(Canvas canvas, float[] range) {
        if (mData.size() < 20 || mBoll == null) return;
        canvas.save();
        canvas.clipRect(mMainRect);
        if ((mEnabledMarks & (1 << OVERLAY_BOLL_UPPER)) != 0) {
            drawBollLine(canvas, mBoll.upper, range, mBollUpper);
        }
        if ((mEnabledMarks & (1 << OVERLAY_BOLL_LOWER)) != 0) {
            drawBollLine(canvas, mBoll.lower, range, mBollLower);
        }
        canvas.restore();
    }

    /** 主图图例：MA 与勾选的 BOLL 轨道同一行，按实际文字宽度紧凑排列 */
    private void drawMainLegends(Canvas canvas) {
        if (mData.isEmpty()) return;
        int last = mData.size() - 1;
        float x = mMainRect.left + dp(2);
        float y = mMainRect.top + sp(10);
        float gap = dp(6);
        mTextPaint.setTextSize(mMainRect.width() < dp(420) ? sp(8) : sp(9));
        mTextPaint.setTextAlign(Paint.Align.LEFT);

        for (int m = 0; m < MA_WINDOWS.length; m++) {
            float[] ma = m == 0 ? mMa5 : (m == 1 ? mMa10 : mMa20);
            float value = ma[last];
            String text = "MA" + MA_WINDOWS[m] + " " + (Float.isNaN(value) ? "-" : fmt(value));
            if (!drawLegendItem(canvas, text, mMaColors[m], x, y)) break;
            x += mTextPaint.measureText(text) + gap;
        }

        if (mData.size() < 20 || mBoll == null) return;
        int[] bits = {1 << OVERLAY_BOLL_UPPER, 1 << OVERLAY_BOLL_LOWER};
        String[] names = {"B上", "B下"};
        float[] values = {mBoll.upper[last], mBoll.lower[last]};
        int[] colors = {mBollUpper, mBollLower};
        for (int i = 0; i < bits.length; i++) {
            if ((mEnabledMarks & bits[i]) == 0) continue;
            String text = names[i] + " " + (Float.isNaN(values[i]) ? "-" : fmt(values[i]));
            if (!drawLegendItem(canvas, text, colors[i], x, y)) break;
            x += mTextPaint.measureText(text) + gap;
        }

        if (mLineMode && mPrevClose > 0f) {
            drawLegendItem(canvas, "均价 " + fmt(mCloseSum / mCloses.length), mAvg, x, y);
        }
    }

    /** 画一条图例文字；放不下返回 false，让后续项自动让位 */
    private boolean drawLegendItem(Canvas canvas, String text, int color, float x, float y) {
        if (x + mTextPaint.measureText(text) > mMainRect.right - dp(2)) return false;
        mTextPaint.setColor(color);
        canvas.drawText(text, x, y, mTextPaint);
        return true;
    }

    private void drawBollLine(Canvas canvas, float[] values, float[] range, int color) {
        mLinePaint.setColor(color);
        mLinePaint.setStrokeWidth(dp(1));
        mLinePaint.setPathEffect(null);
        boolean first = true;
        float lastX = 0f;
        float lastY = 0f;
        for (int i = mStart; i < mStart + mVisible && i < mData.size(); i++) {
            float value = values[i];
            if (Float.isNaN(value)) {
                first = true;
                continue;
            }
            float x = xOf(i);
            float y = yOf(value, range);
            if (!first) canvas.drawLine(lastX, lastY, x, y, mLinePaint);
            lastX = x;
            lastY = y;
            first = false;
        }
    }

    private void drawMovingAverages(Canvas canvas, float[] range) {
        for (int m = 0; m < MA_WINDOWS.length; m++) {
            float[] ma = m == 0 ? mMa5 : (m == 1 ? mMa10 : mMa20);
            mLinePaint.setColor(mMaColors[m]);
            mLinePaint.setStrokeWidth(dp(1));
            mLinePaint.setPathEffect(null);
            float lastX = 0f;
            float lastY = 0f;
            boolean hasLast = false;
            for (int i = mStart; i < mStart + mVisible && i < mData.size(); i++) {
                float value = ma[i];
                if (Float.isNaN(value)) continue;
                float x = xOf(i);
                float y = yOf(value, range);
                if (hasLast) canvas.drawLine(lastX, lastY, x, y, mLinePaint);
                lastX = x;
                lastY = y;
                hasLast = true;
            // 图例：MA5/10/20 最新值
            }
        }
    }

    private void drawLastPrice(Canvas canvas, float[] range) {
        if (mData.isEmpty()) return;
        Quote last = mData.get(mData.size() - 1);
        float y = yOf(last.close, range);
        if (y < mMainRect.top || y > mMainRect.bottom) return;
        float base = mData.size() > 1 ? mData.get(mData.size() - 2).close : last.open;
        int color = changeColor(last.changePercent(base));
        // 最新价签统一钉在右侧价格轴上：分时不再跟着曲线末端浮动，蜡烛/分时口径一致
        drawDashedLine(canvas, mMainRect.left, y, mMainRect.right, y, color);
        float tagLeft = mMainRect.right + dp(2);
        float tagRight = getWidth() - dp(2);
        String text = fmt(last.close);
        mPaint.setStyle(Paint.Style.FILL);
        mPaint.setColor(color);
        canvas.drawRect(tagLeft, y - sp(7), tagRight, y + sp(7), mPaint);
        mTextPaint.setColor(mBg);
        mTextPaint.setTextSize(sp(9));
        mTextPaint.setTextAlign(Paint.Align.LEFT);
        canvas.drawText(fit(text, tagRight - tagLeft - dp(4)),
                tagLeft + dp(2), y + sp(3), mTextPaint);
    }

    /** 多空标记：先保持同列并做上下避让，竖向无位时才横向寻找空间。 */
    private void drawMarks(Canvas canvas, float[] range) {
        // 折线模式画的是收盘价曲线（含四价同值退化的情况），标记必须锚在曲线上；
        // 蜡烛模式才锚在影线 low/high 外侧，否则看起来像「不在线上」。
        if (mMarks == null || mEnabledMarks == 0) return;
        float scale = markScale();
        // 文字下限保底，避免小槽宽/高密度屏上缩到看不清；行距与间距按真实字高算
        mTextPaint.setTextSize(sp(clamp(9f * scale, 8f, 12f)));
        mTextPaint.setTextAlign(Paint.Align.LEFT);
        mTextPaint.setTypeface(MARK_TYPEFACE);
        for (int k = 0; k < MarkEngine.MK_COUNT; k++) {
            mMarkTextWidths[k] = mTextPaint.measureText(MarkEngine.MK_TEXT[k]);
        }
        Paint.FontMetrics fm = mTextPaint.getFontMetrics();
        float textAscent = fm.ascent;
        float textDescent = fm.descent;
        float textH = textDescent - textAscent;
        // 字号和三角仍随槽宽缩放，保证放大后可读；但“位置间距”只在缩小时收紧，
        // 放大后固定在 1x，不让标记随缩放被越推越远。
        float gapScale = Math.min(scale, 1f);
        // 同列相邻三角留足一个文本位置：文字落在两三角之间，无需再横向挪开
        float triH = sp(4.5f * scale);
        float step = Math.max(textH + triH + dp(3f * gapScale), sp(14f * gapScale));
        // 同一根 K 线上多个同向标记的堆叠间距：比跨列 step 更紧凑，让它们紧贴各自价格锚点，
        // 避免连续堆叠把标记推离行情曲线；真正的重叠仍交给 resolveMarkGroup 避让。
        float stackStep = Math.max(textH + dp(2f * gapScale), triH + dp(1f));
        float gapX = Math.max(mSlot * 1.4f, sp(14f * scale));
        float candleGap = dp(6f * gapScale);
        // 分时锚点带实心圆点（半径随字形缩放）：三角尖端须越过圆点边缘再留间隙，
        // 额外的空隙用 gapScale，放大后不再线性增大。
        float curveDotRadius = dp(2f * scale);
        float curveGap = triH + curveDotRadius + dp(1.5f * gapScale);
        // 分时九转是纯数字，既无三角也无圆点：不该沿用上面的“三角+圆点”间距，
        // 否则数字离曲线太远；单独给一个紧凑间距，仅留出文字与曲线的空隙。
        float curveDigitGap = Math.max(dp(2f * gapScale), textH * 0.3f);
        float candleKeepOut = dp(3f * gapScale);
        float curveKeepOut = curveDotRadius + dp(1f * gapScale);
        float curveDigitKeepOut = dp(1f * gapScale);
        // 九转 1~8 的抽稀步长：槽宽不足一个数字宽时，隔几个点画一个，避免缩放到同屏后堆成数字墙。
        // 步长 1=全画；2=1/3/5/7/9；3=3/6/9；最多 8=只留 1/9，放大后自动恢复更多数字。
        int nineStride = 1;
        if (mLineMode || !hasIntradayRange()) {
            float digitW = mMarkTextWidths[MarkEngine.MK_NINE_BUY];
            float needDx = digitW + dp(2f);
            nineStride = Math.max(1, Math.min(8,
                    (int) Math.ceil(needDx / Math.max(mSlot, 0.5f))));
        }
        float textLeftLimit = dp(3f);
        float textRightLimit = getWidth() - dp(3f);
        boolean curveMode = mLineMode || !hasIntradayRange();
        int visibleCount = Math.max(0, Math.min(mVisible, mData.size() - mStart));
        // 蜡烛模式下预取可见实体范围：只避让实体，影线细，文字贴着它不算遮挡
        float[] candleBodyTop = null;
        float[] candleBodyBottom = null;
        if (!curveMode) {
            candleBodyTop = new float[visibleCount];
            candleBodyBottom = new float[visibleCount];
            for (int n = 0; n < visibleCount; n++) {
                Quote q = mData.get(mStart + n);
                float openY = yOf(q.open, range);
                float closeY = yOf(q.close, range);
                candleBodyTop[n] = Math.min(openY, closeY);
                candleBodyBottom[n] = Math.max(openY, closeY);
            }
        }
        // 分时图九转用纯数字 1~9 表示（无圆点）；K线蜡烛图保留原样式：第9根及之前8根各画一个圆点，
        // 其他标记须完全绕开这些圆点。九转自身的「9」不把圆点当障碍，用空列表跳过碰撞。
        boolean[] nineBullDots = null;
        boolean[] nineBearDots = null;
        float nineDotRadius = Math.max(dp(0.8f), dp(1.6f * scale));
        float nineDotOffset = sp(3f * scale);
        float nineDotGap = nineDotOffset + nineDotRadius + sp(2f * scale);
        List<float[]> nineDots = new ArrayList<>();   // {cx, y, radius}
        List<float[]> noDots = new ArrayList<>();
        if (!curveMode) {
            nineBullDots = new boolean[visibleCount];
            nineBearDots = new boolean[visibleCount];
            for (int n = 0; n < visibleCount; n++) {
                int bits = mMarks[mStart + n] & mEnabledMarks;
                if ((bits & (1 << MarkEngine.MK_NINE_BUY)) != 0) {
                    for (int j = Math.max(0, n - 8); j <= n; j++) nineBullDots[j] = true;
                }
                if ((bits & (1 << MarkEngine.MK_NINE_SELL)) != 0) {
                    for (int j = Math.max(0, n - 8); j <= n; j++) nineBearDots[j] = true;
                }
            }
            for (int n = 0; n < visibleCount; n++) {
                Quote q = mData.get(mStart + n);
                if (nineBullDots[n]) {
                    nineDots.add(new float[]{xOf(mStart + n),
                            yOf(q.low, range) + nineDotOffset, nineDotRadius});
                }
                if (nineBearDots[n]) {
                    nineDots.add(new float[]{xOf(mStart + n),
                            yOf(q.high, range) - nineDotOffset, nineDotRadius});
                }
            }
        }
        // 先在主图范围内避让；空间用尽后，允许组合延伸到副图/时间轴上方，绘制时由 drawMarks 最后置顶。
        float pairGap = dp(1.5f);
        float overflowTop = Math.max(dp(2f), mHeaderHeight + dp(2f));
        float minY = overflowTop + textH + triH + pairGap + dp(2f);
        float maxY = getHeight() - textH - triH - pairGap - dp(2f);
        if (maxY < minY) {
            minY = Math.max(dp(2f), mHeaderHeight);
            maxY = Math.max(minY, getHeight() - dp(2f));
        }
        // 分时图九转改用纯数字 1~9：MarkEngine 只在第9根打标记位，这里向前查——
        // 某根后面 1~8 根内若出现九转第9根，它就是该序列第 (9-距离) 根，显示对应数字；
        // 第9根本身由标记流程画「9」。K线蜡烛图不显示这些数字，沿用圆点表示。
        int[] nineDigit = null;
        boolean[] nineDigitBull = null;
        if (curveMode) {
            nineDigit = new int[visibleCount];
            nineDigitBull = new boolean[visibleCount];
            for (int n = 0; n < visibleCount; n++) {
                int i = mStart + n;
                for (int d = 1; d <= 8 && i + d < mMarks.length; d++) {
                    int b = mMarks[i + d] & mEnabledMarks;
                    boolean buy = (b & (1 << MarkEngine.MK_NINE_BUY)) != 0;
                    boolean sell = (b & (1 << MarkEngine.MK_NINE_SELL)) != 0;
                    if (!buy && !sell) continue;
                    // 密集缩放时按步长抽稀：步长 2 显示 7/5/3/1，步长 8 只显示 1，
                    // 第 9 根本身由标记流程始终绘制。
                    if (d % nineStride != 0) break;
                    nineDigit[n] = 9 - d;
                    nineDigitBull[n] = buy;
                    break;
                }
            }
        }
        // 普通多空标记按缩放抽稀：同类信号横向距离不足一个标签宽时只留较新的；
        // 缩得越远 keepSpan 越大、标记越少，放大后自动恢复。九转走各自规则。
        boolean[][] thinOrdinary = null;
        if (visibleCount > 0) {
            thinOrdinary = new boolean[MarkEngine.MK_COUNT][visibleCount];
            float slotForThin = Math.max(mSlot, 0.5f);
            for (int k = 2; k < MarkEngine.MK_COUNT; k++) {
                float needDx = mMarkTextWidths[k] + dp(2f);
                int keepSpan = Math.max(1, (int) Math.ceil(needDx / slotForThin));
                int lastKept = Integer.MAX_VALUE;
                // 从新到旧扫描，保证距离过近时留下较新的信号。
                for (int n = visibleCount - 1; n >= 0; n--) {
                    int i = mStart + n;
                    if ((mMarks[i] & (1 << k)) == 0) continue;
                    if (lastKept != Integer.MAX_VALUE && i + keepSpan > lastKept) {
                        thinOrdinary[k][n] = true;
                    } else {
                        lastKept = i;
                    }
                }
            }
        }
        // 密集视图：K 线旁只保留三角/圆点，文字放到选中 K 线的详情浮窗里。
        // 全图只留一个小三角，锚在可见范围内最新的普通信号上，紧贴该根 K 线走势
        // （随缩放、滚动、价格高低点实时移动，不被文字避让推离对应 K 线）。
        boolean denseMarks = mSlot < dp(4f);
        int denseTriIndex = -1;
        if (denseMarks) {
            for (int i = mStart + mVisible - 1; i >= mStart && i < mData.size(); i--) {
                int n = i - mStart;
                int bits = mMarks[i] & mEnabledMarks;
                for (int k = 2; k < MarkEngine.MK_COUNT; k++) {
                    if ((bits & (1 << k)) != 0
                            && (thinOrdinary == null || !thinOrdinary[k][n])) {
                        denseTriIndex = i;
                        break;
                    }
                }
                if (denseTriIndex >= 0) break;
            }
        }
        // 密集时九转数字只保留最新一个「9」，1~8 仍隐藏，避免数字墙
        int denseNineIndex = -1;
        if (denseMarks) {
            int nineBits = (1 << MarkEngine.MK_NINE_BUY) | (1 << MarkEngine.MK_NINE_SELL);
            for (int i = mStart + mVisible - 1; i >= mStart && i < mData.size(); i--) {
                if ((mMarks[i] & mEnabledMarks & nineBits) != 0) {
                    denseNineIndex = i;
                    break;
                }
            }
        }
        boolean denseTriDrawn = false;
        List<float[]> allPlaced = new ArrayList<>();    // 每项同时保存三角与文字框，作为整体避让
        for (int i = mStart; i < mStart + mVisible && i < mData.size(); i++) {
            int n = i - mStart;
            int bits = mMarks[i] & mEnabledMarks;
            Quote q = mData.get(i);
            float cx = xOf(i);
            int bullSlot = 0, bearSlot = 0;
            // 普通多空标记先占位，九转「9」和 1~8 后放：按用户选择，普通标记优先保留。
            for (int pass = 0; pass < 2; pass++) {
                int kStart = pass == 0 ? 2 : 0;
                int kEnd = pass == 0 ? MarkEngine.MK_COUNT : 2;
                for (int k = kStart; k < kEnd; k++) {
                    if ((bits & (1 << k)) == 0) continue;
                    if (thinOrdinary != null && thinOrdinary[k][n]) continue;
                boolean bull = MarkEngine.MK_BULL[k];
                boolean nineMark = k == MarkEngine.MK_NINE_BUY || k == MarkEngine.MK_NINE_SELL;
                float anchorY = yOf(curveMode ? q.close : (bull ? q.low : q.high), range);
                // 分时九转是纯数字：用更近的间距、纯文字碰撞盒；K线九转保留原样：
                // 「9」紧贴自身圆点外侧，避让时排除自身圆点冲突（传空列表），避免被误推远。
                boolean curveDigit = curveMode && nineMark;
                float gap = curveDigit ? curveDigitGap
                        : (curveMode ? curveGap : candleGap);
                if (!curveMode && nineMark) {
                    gap = Math.max(dp(1f), nineDotOffset + nineDotRadius - pairGap);
                }
                boolean avoidNine = false;
                if (!curveMode && !nineMark) {
                    avoidNine = bull ? nineBullDots[n] : nineBearDots[n];
                    if (avoidNine) gap = Math.max(gap, nineDotGap);
                }
                float desired = bull
                        ? anchorY + gap + bullSlot * stackStep
                        : anchorY - gap - bearSlot * stackStep;
                float keepOut = curveDigit ? curveDigitKeepOut
                        : (curveMode ? curveKeepOut : candleKeepOut);
                float markMinY = bull ? Math.min(anchorY + keepOut, maxY) : minY;
                float markMaxY = bull ? maxY : Math.max(anchorY - keepOut, minY);
                if (avoidNine) {
                    if (bull) markMinY = Math.min(Math.max(markMinY, anchorY + nineDotGap), maxY);
                    else markMaxY = Math.max(Math.min(markMaxY, anchorY - nineDotGap), minY);
                }
                float triHalf = sp(3f * scale);
                // 分时九转不画三角，碰撞盒也按纯文字算；其余标记仍是文字+三角整体。
                float groupTriH = curveDigit ? 0f : triH;
                float groupTriHalf = curveDigit ? 0f : triHalf;
                float textWidth = mMarkTextWidths[k];
                float maxTextX = Math.max(textLeftLimit, textRightLimit - textWidth);
                float textX = clamp(cx - textWidth / 2f, textLeftLimit, maxTextX);
                // 文字与三角作为一个紧凑组合共同上下避让；无完全空位时仍绘制在图层上方。
                float[] group = resolveMarkGroup(desired, cx, bull, allPlaced,
                        step, markMinY, markMaxY,
                        groupTriH, groupTriHalf, (!curveMode && nineMark) ? noDots : nineDots,
                        textX, textWidth,
                        textAscent, textDescent, textH,
                        candleBodyTop, candleBodyBottom);
                float markX = group[0];
                float y = group[1];
                float textBaseline = group[2];
                textX = group[3];
                int color = markColor(k);
                if (!curveMode && nineMark) {
                    drawNineBarDots(canvas, i, bull, range, color, scale);
                }
                boolean drawTri = !denseMarks || (!denseTriDrawn && i == denseTriIndex);
                if (drawTri) denseTriDrawn = true;
                // 密集时三角直接贴着对应 K 线的锚点，走线随行情起伏，不受避让移列影响
                float triX = denseMarks ? cx : markX;
                float triY = denseMarks ? clamp(desired, minY, maxY) : y;
                String denseText = denseMarks
                        ? ((nineMark && i == denseNineIndex) ? "9" : "") : null;
                drawMarkGlyph(canvas, triX, cx, textX, anchorY, triY, textBaseline,
                        bull, k, color, curveMode, scale, denseText, drawTri);
                // 末两位保存实际三角尺寸，供后续标记避让时还原其碰撞盒。
                float[] placedMark = new float[]{markX, y, bull ? 1f : 0f,
                        textX, textX + textWidth, textBaseline, groupTriH, groupTriHalf};
                    allPlaced.add(placedMark);
                    pruneMarks(allPlaced, cx - gapX);
                    if (bull) bullSlot++; else bearSlot++;
                }
            }
            // 九转 1~8 纯数字（仅分时）：与标记走同一套上下/移列避让，但不画三角、不画锚点圆点。
            if (curveMode && nineDigit[n] > 0) {
                boolean bull = nineDigitBull[n];
                int kind = bull ? MarkEngine.MK_NINE_BUY : MarkEngine.MK_NINE_SELL;
                float anchorY = yOf(q.close, range);
                // 纯数字没有三角/圆点，走紧凑间距与纯文字碰撞盒。
                float gap = curveDigitGap;
                float desired = bull
                        ? anchorY + gap + bullSlot * stackStep
                        : anchorY - gap - bearSlot * stackStep;
                float keepOut = curveDigitKeepOut;
                float markMinY = bull ? Math.min(anchorY + keepOut, maxY) : minY;
                float markMaxY = bull ? maxY : Math.max(anchorY - keepOut, minY);
                // 等宽字体下所有单个数字等宽，直接用「9」的实测宽度
                float textWidth = mMarkTextWidths[kind];
                float maxTextX = Math.max(textLeftLimit, textRightLimit - textWidth);
                float textX = clamp(cx - textWidth / 2f, textLeftLimit, maxTextX);
                float[] group = resolveMarkGroup(desired, cx, bull, allPlaced,
                        step, markMinY, markMaxY,
                        0f, 0f, nineDots, textX, textWidth,
                        textAscent, textDescent, textH,
                        candleBodyTop, candleBodyBottom);
                float markX = group[0];
                float y = group[1];
                float textBaseline = group[2];
                textX = group[3];
                drawMarkGlyph(canvas, markX, cx, textX, anchorY, y, textBaseline,
                        bull, kind, markColor(kind), curveMode, scale,
                        denseMarks ? "" : String.valueOf(nineDigit[n]), false);
                allPlaced.add(new float[]{markX, y, bull ? 1f : 0f,
                        textX, textX + textWidth, textBaseline, 0f, 0f});
                pruneMarks(allPlaced, cx - gapX);
                if (bull) bullSlot++; else bearSlot++;
            }
        }
        mTextPaint.setTypeface(NORMAL_TYPEFACE);
    }

    /**
     * 先在原列按常规位、半行上下避让直到主图区外；空间仍不足时再换相邻列整组找位。
     * 组合内部的文字与三角始终紧凑，返回 {三角 x，三角 y，文字 baseline，文字 left}。
     */
    private float[] resolveMarkGroup(float desired, float anchorX, boolean bull,
                                     List<float[]> allPlaced, float step,
                                     float minY, float maxY, float triH, float triHalf,
                                     List<float[]> nineDots, float initialTextLeft, float textWidth,
                                     float textAscent, float textDescent, float textH,
                                     float[] candleBodyTop, float[] candleBodyBottom) {
        float minMarkX = dp(3f) + textWidth * 0.5f;
        float maxMarkX = Math.max(minMarkX, getWidth() - dp(3f) - textWidth * 0.5f);
        float markX = clamp(initialTextLeft + textWidth * 0.5f, minMarkX, maxMarkX);
        float textLeft = markX - textWidth * 0.5f;
        float[] best = searchMarkGroupAtX(desired, markX, bull, allPlaced, step,
                minY, maxY, triH, triHalf, nineDots, textLeft, textWidth,
                textAscent, textDescent, textH, candleBodyTop, candleBodyBottom);
        if (best[4] == 0f) return new float[]{best[0], best[1], best[2], best[3]};

        // 同列上下候选已搜索完仍有标记冲突，再向相邻列逐列扩展；文字和三角一起移动。
        // 移列步长随缩放封顶到标签宽度附近，避免放大后一挪就是很远的一段空白。
        float xStep = Math.min(Math.max(dp(2f), mSlot),
                Math.max(dp(6f), textWidth + dp(6f)));
        int maxColumns = Math.min(64,
                Math.max(2, (int) Math.ceil((maxMarkX - minMarkX) / xStep)));
        for (int n = 1; n <= maxColumns; n++) {
            float rightX = clamp(markX + n * xStep, minMarkX, maxMarkX);
            if (Math.abs(rightX - markX) > 0.01f) {
                float[] right = searchMarkGroupAtX(desired, rightX, bull, allPlaced, step,
                        minY, maxY, triH, triHalf, nineDots, rightX - textWidth * 0.5f,
                        textWidth, textAscent, textDescent, textH,
                        candleBodyTop, candleBodyBottom);
                if (right[4] == 0f) return new float[]{right[0], right[1], right[2], right[3]};
                if (right[4] < best[4]) best = right;
            }
            float leftX = clamp(markX - n * xStep, minMarkX, maxMarkX);
            if (Math.abs(leftX - markX) > 0.01f) {
                float[] left = searchMarkGroupAtX(desired, leftX, bull, allPlaced, step,
                        minY, maxY, triH, triHalf, nineDots, leftX - textWidth * 0.5f,
                        textWidth, textAscent, textDescent, textH,
                        candleBodyTop, candleBodyBottom);
                if (left[4] == 0f) return new float[]{left[0], left[1], left[2], left[3]};
                if (left[4] < best[4]) best = left;
            }
            if (rightX >= maxMarkX - 0.01f && leftX <= minMarkX + 0.01f) break;
        }
        // 即使所有图内候选都被占用，也保留分值最低的整组标记，不压缩回冲突原位或隐藏文字。
        return new float[]{best[0], best[1], best[2], best[3]};
    }

    /** 在给定列内从原位开始，同列优先外侧/内侧按半行交替上下搜索。 */
    private float[] searchMarkGroupAtX(float desired, float markX, boolean bull,
                                       List<float[]> allPlaced, float step,
                                       float minY, float maxY, float triH, float triHalf,
                                       List<float[]> nineDots, float textLeft, float textWidth,
                                       float textAscent, float textDescent, float textH,
                                       float[] candleBodyTop, float[] candleBodyBottom) {
        float normal = clampMarkY(desired, minY, maxY);
        float pairGap = dp(1.5f);
        float baseline = groupTextBaseline(normal, bull, pairGap, textAscent, textDescent);
        float bestScore = markGroupScore(normal, baseline, markX, bull, allPlaced,
                triH, triHalf, nineDots, textLeft, textWidth,
                textAscent, textDescent, textH, candleBodyTop, candleBodyBottom);
        float bestY = normal;
        float bestBaseline = baseline;
        if (bestScore == 0f) return new float[]{markX, bestY, bestBaseline, textLeft, 0f};

        float halfRow = Math.max(dp(2f), Math.min(textH * 0.55f, step * 0.5f));
        int maxSteps = Math.max(2, (int) Math.ceil((maxY - minY) / halfRow));
        float lastOut = normal;
        float lastIn = normal;
        for (int n = 1; n <= maxSteps; n++) {
            float delta = n * halfRow;
            // 先朝价格锚点方向（内侧）找位：标记尽量贴合曲线，只有内侧才有空位时才留在近处；
            // 往外推作为次选，避免一冲突就把标记推离行情很远。
            float inward = clampMarkY(normal + (bull ? -delta : delta), minY, maxY);
            if (Math.abs(inward - lastIn) > 0.01f) {
                lastIn = inward;
                float inBaseline = groupTextBaseline(inward, bull, pairGap, textAscent, textDescent);
                float score = markGroupScore(inward, inBaseline, markX, bull, allPlaced,
                        triH, triHalf, nineDots, textLeft, textWidth,
                        textAscent, textDescent, textH, candleBodyTop, candleBodyBottom);
                if (score < bestScore) {
                    bestScore = score;
                    bestY = inward;
                    bestBaseline = inBaseline;
                }
                if (score == 0f) return new float[]{markX, inward, inBaseline, textLeft, 0f};
            }

            float outward = clampMarkY(normal + (bull ? delta : -delta), minY, maxY);
            if (Math.abs(outward - lastOut) > 0.01f) {
                lastOut = outward;
                float outBaseline = groupTextBaseline(outward, bull, pairGap, textAscent, textDescent);
                float score = markGroupScore(outward, outBaseline, markX, bull, allPlaced,
                        triH, triHalf, nineDots, textLeft, textWidth,
                        textAscent, textDescent, textH, candleBodyTop, candleBodyBottom);
                if (score < bestScore) {
                    bestScore = score;
                    bestY = outward;
                    bestBaseline = outBaseline;
                }
                if (score == 0f) return new float[]{markX, outward, outBaseline, textLeft, 0f};
            }
            if (lastOut <= minY + 0.01f && lastIn >= maxY - 0.01f) break;
        }
        return new float[]{markX, bestY, bestBaseline, textLeft, bestScore};
    }

    private float groupTextBaseline(float triY, boolean bull, float pairGap,
                                    float textAscent, float textDescent) {
        return bull ? triY + pairGap - textAscent : triY - pairGap - textDescent;
    }

    private float markGroupScore(float triY, float baseline, float cx, boolean bull,
                                 List<float[]> allPlaced, float triH, float triHalf,
                                 List<float[]> nineDots, float textLeft, float textWidth,
                                 float textAscent, float textDescent, float textH,
                                 float[] candleBodyTop, float[] candleBodyBottom) {
        float score = 0f;
        float textRight = textLeft + textWidth;
        float textTop = baseline + textAscent;
        float textBottom = baseline + textDescent;
        if (triangleHitsDots(cx, triY, triH, triHalf, nineDots)) score += 100f;
        // 主冲突先让开其他标记；K线实体和圆点仅作为次级避让项，绝不因此隐藏标签。
        if (textHitsDots(textLeft, textRight, textTop, textBottom, nineDots)) score += 20f;
        if (textHitsCandles(textLeft, textRight, baseline, textAscent, textDescent,
                candleBodyTop, candleBodyBottom)) score += 2f;
        for (float[] p : allPlaced) {
            boolean previousBull = p.length > 2 && p[2] > 0.5f;
            // 已放置标记保留自己的三角尺寸：纯数字没有三角，不能让后续标记按零尺寸避让它。
            float prevTriH = p.length > 6 ? p[6] : triH;
            float prevTriHalf = p.length > 7 ? p[7] : triHalf;
            if (groupBoxesOverlap(cx, triY, bull, textLeft, textRight, textTop, textBottom,
                    p[0], p[1], previousBull, p[3], p[4],
                    p[5] + textAscent, p[5] + textDescent,
                    triH, triHalf, prevTriH, prevTriHalf, dp(1f))) {
                score += 100f;
            }
        }
        return score;
    }

    private boolean groupBoxesOverlap(float cx, float triY, boolean bull,
                                      float textLeft, float textRight, float textTop, float textBottom,
                                      float otherCx, float otherTriY, boolean otherBull,
                                      float otherTextLeft, float otherTextRight,
                                      float otherTextTop, float otherTextBottom,
                                      float triH, float triHalf,
                                      float otherTriH, float otherTriHalf, float gap) {
        float triTop = bull ? triY - triH : triY;
        float triBottom = bull ? triY : triY + triH;
        float otherTriTop = otherBull ? otherTriY - otherTriH : otherTriY;
        float otherTriBottom = otherBull ? otherTriY : otherTriY + otherTriH;
        boolean triangleTriangle = cx - triHalf - gap < otherCx + otherTriHalf
                && cx + triHalf + gap > otherCx - otherTriHalf
                && triTop - gap < otherTriBottom && triBottom + gap > otherTriTop;
        boolean labelLabel = textLeft - gap < otherTextRight && textRight + gap > otherTextLeft
                && textTop - gap < otherTextBottom && textBottom + gap > otherTextTop;
        boolean triangleLabel = cx - triHalf - gap < otherTextRight
                && cx + triHalf + gap > otherTextLeft
                && triTop - gap < otherTextBottom && triBottom + gap > otherTextTop;
        boolean labelTriangle = textLeft < otherCx + otherTriHalf + gap
                && textRight > otherCx - otherTriHalf - gap
                && textTop - gap < otherTriBottom && textBottom + gap > otherTriTop;
        return triangleTriangle || labelLabel || triangleLabel || labelTriangle;
    }

    private float clampMarkY(float y, float minY, float maxY) {
        return Math.max(minY, Math.min(y, maxY));
    }

    /** 三角也必须与九转圆点完全分开 */
    private boolean triangleHitsDots(float cx, float y, float triH, float triHalf,
                                     List<float[]> nineDots) {
        if (nineDots == null || nineDots.isEmpty()) return false;
        float guard = dp(1f);
        for (float[] d : nineDots) {
            float r = d[2] + guard;
            if (Math.abs(d[0] - cx) < triHalf + r && Math.abs(d[1] - y) < triH + r) return true;
        }
        return false;
    }

    /** 文字压到蜡烛实体才算冲突：影线细，贴着它不影响阅读，也避免无谓横移 */
    private boolean textHitsCandles(float left, float right, float baseline,
                                    float textAscent, float textDescent,
                                    float[] candleBodyTop, float[] candleBodyBottom) {
        if (candleBodyTop == null || candleBodyTop.length == 0) return false;
        float top = baseline + textAscent;
        float bottom = baseline + textDescent;
        float guard = Math.max(dp(1f), (textDescent - textAscent) * 0.12f);
        int from = Math.max(0, visibleCandleIndex(left) - 1);
        int to = Math.min(candleBodyTop.length - 1, visibleCandleIndex(right) + 1);
        for (int i = from; i <= to; i++) {
            if (top < candleBodyBottom[i] + guard && bottom > candleBodyTop[i] - guard) return true;
        }
        return false;
    }

    /** 文字框与九转圆点相交也算冲突，保证完全避让 */
    private boolean textHitsDots(float left, float right, float top, float bottom,
                                 List<float[]> nineDots) {
        if (nineDots == null || nineDots.isEmpty()) return false;
        float guard = dp(1f);
        for (float[] d : nineDots) {
            float r = d[2] + guard;
            if (left < d[0] + r && right > d[0] - r && top < d[1] + r && bottom > d[1] - r) {
                return true;
            }
        }
        return false;
    }

    /** 屏幕 x → 可见蜡烛下标（xOf 的逆运算），文字只跟附近几根比 */
    private int visibleCandleIndex(float x) {
        return Math.round((x - mMainRect.left - mScrollOffsetX) / Math.max(mSlot, 1f) - 0.5f);
    }

    private void pruneMarks(List<float[]> placed, float minX) {
        // 整组可换列，按文字框最右边裁剪，不能再假设候选 x 与 K 线索引单调一致。
        for (int i = placed.size() - 1; i >= 0; i--) {
            float[] mark = placed.get(i);
            float right = mark.length > 4 ? mark[4] : mark[0];
            if (right < minX) placed.remove(i);
        }
    }

    /** 红/绿各按指标做小幅色相偏移：暖色系=看涨、冷色系=看跌，同色系内再分指标 */
    private static final float[] MARK_HUE_OFFSETS = {0f, 14f, -14f, 28f, -28f, 42f, -42f, 56f, -56f};

    /** 0 九转 / 1 RSI / 2 MACD / 3 KDJ / 4 均线 / 5 布林 / 6 CCI / 7 放量 / 8 星线 */
    public static int indicatorGroup(int kind) {
        switch (kind) {
            case MarkEngine.MK_NINE_BUY:
            case MarkEngine.MK_NINE_SELL:
                return 0;
            case MarkEngine.MK_REBOUND:
            case MarkEngine.MK_FALLBACK:
                return 1;
            case MarkEngine.MK_MACD_GOLD:
            case MarkEngine.MK_MACD_DEAD:
            case MarkEngine.MK_MACD_BULL_DIV:
            case MarkEngine.MK_MACD_BEAR_DIV:
                return 2;
            case MarkEngine.MK_KDJ_GOLD:
            case MarkEngine.MK_KDJ_DEAD:
                return 3;
            case MarkEngine.MK_MA_GOLD:
            case MarkEngine.MK_MA_DEAD:
            case MarkEngine.MK_MA_BULL_ALIGN:
            case MarkEngine.MK_MA_BEAR_ALIGN:
                return 4;
            case MarkEngine.MK_BOLL_BREAK:
            case MarkEngine.MK_BOLL_DROP:
                return 5;
            case MarkEngine.MK_CCI_HIGH:
            case MarkEngine.MK_CCI_LOW:
                return 6;
            case MarkEngine.MK_VOL_UP:
            case MarkEngine.MK_VOL_DOWN:
                return 7;
            case MarkEngine.MK_STAR_BUY:
            case MarkEngine.MK_STAR_SELL:
                return 8;
            default:
                return 0;
        }
    }

    /** 涨跌定冷暖色调，指标定色相；对话框与图表共用 */
    public static int signalColor(int kind, int upColor, int downColor) {
        if (kind < 0 || kind >= MarkEngine.MK_COUNT) return downColor;
        int base;
        if (kind == MarkEngine.MK_NINE_BUY) base = downColor;
        else if (kind == MarkEngine.MK_NINE_SELL) base = upColor;
        else base = MarkEngine.MK_BULL[kind] ? upColor : downColor;
        float[] hsv = new float[3];
        Color.colorToHSV(base, hsv);
        hsv[0] = (hsv[0] + MARK_HUE_OFFSETS[indicatorGroup(kind)] + 360f) % 360f;
        return Color.HSVToColor(Color.alpha(base), hsv);
    }

    /** K线九转序列：在第 9 根及它之前 8 根 K 线旁各点一个小圆点 */
    private void drawNineBarDots(Canvas canvas, int end, boolean bull, float[] range, int color,
                                 float scale) {
        canvas.save();
        canvas.clipRect(mMainRect);
        mPaint.setStyle(Paint.Style.FILL);
        mPaint.setColor(color);
        float radius = Math.max(dp(0.8f), dp(1.6f * scale));
        float offset = sp(3f * scale);
        for (int i = Math.max(0, end - 8); i <= end; i++) {
            Quote q = mData.get(i);
            float price = bull ? q.low : q.high;
            float y = yOf(price, range) + (bull ? offset : -offset);
            canvas.drawCircle(xOf(i), y, radius, mPaint);
        }
        canvas.restore();
    }

    private int markColor(int kind) {
        return signalColor(kind, mUp, mDown);
    }

    /** 对话框给同类涨跌上色用 */
    public static boolean isBullMark(int index) {
        return index >= 0 && index < MarkEngine.MK_COUNT && MarkEngine.MK_BULL[index];
    }

    /** 整组移列时以指向原 K 线锚点的箭头代替三角和淡连接线；未移列时沿用三角标记。 */
    private void drawMarkGlyph(Canvas canvas, float markX, float anchorX, float textX,
                               float anchorY, float y, float textBaseline,
                               boolean bull, int kind, int color, boolean curveMode, float scale,
                               String textOverride, boolean drawTriangle) {
        mPaint.setPathEffect(null);
        mPaint.setStrokeWidth(dp(1.2f));
        mPaint.setColor(color);
        // 九转已用 9 个圆点表达，不再画三角；但整组移列时仍保留指回原锚点的箭头。
        boolean nineMark = kind == MarkEngine.MK_NINE_BUY || kind == MarkEngine.MK_NINE_SELL;
        // 折线模式的实心点固定在真实曲线锚点，整组移列时箭头准确指向该点。
        // 九转改为纯数字表达，不再画锚点圆点。
        if (curveMode && !nineMark) {
            mPaint.setStyle(Paint.Style.FILL);
            canvas.drawCircle(anchorX, anchorY, dp(2f * scale), mPaint);
        }
        boolean movedColumn = Math.abs(markX - anchorX) > dp(1f);
        if (movedColumn) {
            drawAnchorArrow(canvas, markX, y, anchorX, anchorY, color);
        } else if (!nineMark && drawTriangle) {
            mPaint.setStyle(Paint.Style.FILL);
            Path tri = new Path();
            float h = sp(4.5f * scale);
            float half = sp(3f * scale);
            if (bull) {
                tri.moveTo(markX, y - h);
                tri.lineTo(markX - half, y);
                tri.lineTo(markX + half, y);
            } else {
                tri.moveTo(markX, y + h);
                tri.lineTo(markX - half, y);
                tri.lineTo(markX + half, y);
            }
            tri.close();
            canvas.drawPath(tri, mPaint);
        }
        mTextPaint.setColor(color);
        canvas.drawText(textOverride != null ? textOverride : MarkEngine.MK_TEXT[kind],
                textX, textBaseline, mTextPaint);
    }

    /** 从移列后的标记位置画实线箭头，箭头尖端落在原 K 线锚点。 */
    private void drawAnchorArrow(Canvas canvas, float fromX, float fromY,
                                 float toX, float toY, int color) {
        float dx = toX - fromX;
        float dy = toY - fromY;
        float length = (float) Math.hypot(dx, dy);
        if (length < dp(2f)) return;
        float ux = dx / length;
        float uy = dy / length;
        // 箭头尖端与原锚点留出间隙；折线锚点有圆点时约留出圆点半径再加少许空白。
        float tipGap = Math.min(dp(4f), length * 0.25f);
        float tipX = toX - ux * tipGap;
        float tipY = toY - uy * tipGap;
        float arrowLength = Math.max(0f, length - tipGap);
        if (arrowLength < dp(1f)) return;
        float headLength = Math.min(dp(6f), arrowLength * 0.45f);
        float headHalfWidth = headLength * 0.55f;
        float baseX = tipX - ux * headLength;
        float baseY = tipY - uy * headLength;
        float perpX = -uy * headHalfWidth;
        float perpY = ux * headHalfWidth;

        mPaint.setStyle(Paint.Style.STROKE);
        mPaint.setStrokeWidth(dp(1.2f));
        mPaint.setStrokeCap(Paint.Cap.ROUND);
        mPaint.setStrokeJoin(Paint.Join.ROUND);
        mPaint.setPathEffect(null);
        mPaint.setColor(color);
        canvas.drawLine(fromX, fromY, tipX, tipY, mPaint);
        canvas.drawLine(tipX, tipY, baseX - perpX, baseY - perpY, mPaint);
        canvas.drawLine(tipX, tipY, baseX + perpX, baseY + perpY, mPaint);
        mPaint.setStrokeCap(Paint.Cap.BUTT);
        mPaint.setStrokeJoin(Paint.Join.MITER);
        mPaint.setStyle(Paint.Style.FILL);
    }

    private void drawPanel(Canvas canvas) {
        if (mPanelRect.isEmpty() || mPanelRect.height() <= 0) return;
        float left = mPanelRect.left;
        float top = mPanelRect.top;
        float bottom = mPanelRect.bottom;

        // 指标数据不足时回退到成交量面板（脚本 _draw_panel 口径）
        final int mode = effectivePanelMode();
        if (mode == PANEL_MACD) {
            Indicators.Macd macd = mMacd;
            float max = 0f;
            for (int i = mStart; i < mStart + mVisible && i < mData.size(); i++) {
                max = Math.max(max, Math.abs(macd.hist[i]));
                max = Math.max(max, Math.abs(macd.dif[i]));
                max = Math.max(max, Math.abs(macd.dea[i]));
            }
            if (!isFinite(max) || max <= 0f) max = 1f;
            float mid = top + mPanelRect.height() / 2f;
            float half = mPanelRect.height() / 2f * 0.92f;
            float barWidth = Math.max(1f, mSlot * 0.3f);
            mPaint.setStyle(Paint.Style.FILL);
            for (int i = mStart; i < mStart + mVisible && i < mData.size(); i++) {
                float x = xOf(i);
                float value = macd.hist[i];
                mPaint.setColor(value >= 0 ? mUp : mDown);
                float y0 = mid - value / max * half;
                canvas.drawRect(x - barWidth, Math.min(y0, mid), x + barWidth, Math.max(y0, mid), mPaint);
            }
            drawSeries(canvas, macd.dif, mDif, max, true);
            drawSeries(canvas, macd.dea, mDea, max, true);
            mLinePaint.setColor(mGrid);
            mLinePaint.setPathEffect(null);
            mLinePaint.setStrokeWidth(1f);
            canvas.drawLine(left, mid, mPanelRect.right, mid, mLinePaint);
            drawPanelScale(canvas, String.format(Locale.US, "%.2f", max), top);
            drawPanelLegend(canvas, new String[]{"DIF", "DEA"}, new int[]{mDif, mDea});
        } else if (mode == PANEL_RSI) {
            float[] rsi = mRsiValues;
            drawLevels(canvas, new float[]{30f, 50f, 70f});
            drawSeries(canvas, rsi, mRsi, 100f, false);
            drawPanelScale(canvas, "100", top);
            drawPanelScale(canvas, "0", bottom);
        } else if (mode == PANEL_KDJ) {
            Indicators.Kdj kdj = mKdj;
            drawLevelsScaled(canvas, new float[]{20f, 50f, 80f}, -20f, 120f);
            drawSeriesScaled(canvas, kdj.k, mDea, -20f, 120f);   // K
            drawSeriesScaled(canvas, kdj.d, mDif, -20f, 120f);   // D
            drawSeriesScaled(canvas, kdj.j, mRsi, -20f, 120f);   // J
            drawPanelScale(canvas, "100", panelY(100f, -20f, 120f));
            drawPanelScale(canvas, "0", panelY(0f, -20f, 120f));
            drawPanelLegend(canvas, new String[]{"K", "D", "J"},
                    new int[]{mDea, mDif, mRsi});
        } else if (mode == PANEL_CCI) {
            float[] cci = mCci;
            drawLevelsScaled(canvas, new float[]{-100f, 0f, 100f}, -200f, 200f);
            drawSeriesScaled(canvas, cci, mRsi, -200f, 200f);
            drawPanelScale(canvas, "100", panelY(100f, -200f, 200f));
            drawPanelScale(canvas, "0", panelY(0f, -200f, 200f));
            drawPanelScale(canvas, "-100", panelY(-100f, -200f, 200f));
            drawPanelLegend(canvas, new String[]{"CCI"}, new int[]{mRsi});
        } else if (mode == PANEL_DMI) {
            Indicators.Dmi dmi = mDmi;
            drawLevelsScaled(canvas, new float[]{20f, 50f, 80f}, 0f, 100f);
            drawSeriesScaled(canvas, dmi.plusDi, mUp, 0f, 100f);
            drawSeriesScaled(canvas, dmi.minusDi, mDown, 0f, 100f);
            drawSeriesScaled(canvas, dmi.adx, mDif, 0f, 100f);
            drawPanelScale(canvas, "100", top);
            drawPanelScale(canvas, "0", bottom);
            drawPanelLegend(canvas, new String[]{"+DI", "-DI", "ADX"},
                    new int[]{mUp, mDown, mDif});
        } else if (mode == PANEL_OBV) {
            float[] obv = mObv;
            float min = Float.MAX_VALUE;
            float max = -Float.MAX_VALUE;
            for (int i = mStart; i < mStart + mVisible && i < mData.size(); i++) {
                min = Math.min(min, obv[i]);
                max = Math.max(max, obv[i]);
            }
            if (!isFinite(min) || !isFinite(max)
                    || min == Float.MAX_VALUE || max == -Float.MAX_VALUE) {
                min = 0f;
                max = 1f;
            } else if (min == max) {
                min -= 1f;
                max += 1f;
            }
            drawSeriesScaled(canvas, obv, mDea, min, max);
            drawPanelScale(canvas, compact(max), top);
            drawPanelScale(canvas, compact(min), bottom);
            drawPanelLegend(canvas, new String[]{"OBV"}, new int[]{mDea});
        } else {
            float max = 0f;
            for (int i = mStart; i < mStart + mVisible && i < mData.size(); i++) {
                max = Math.max(max, mData.get(i).volume);
            }
            if (!isFinite(max) || max <= 0f) {
                max = 1f;
                mTextPaint.setColor(mTextDim);
                mTextPaint.setTextSize(sp(10));
                mTextPaint.setTextAlign(Paint.Align.CENTER);
                canvas.drawText("该数据源无成交量", (left + mPanelRect.right) / 2f,
                        (top + bottom) / 2f, mTextPaint);
            }
            float barWidth = Math.max(1f, mSlot * 0.3f);
            mPaint.setStyle(Paint.Style.FILL);
            for (int i = mStart; i < mStart + mVisible && i < mData.size(); i++) {
                Quote q = mData.get(i);
                float x = xOf(i);
                float barTop = bottom - q.volume / (max * 1.15f) * mPanelRect.height();
                mPaint.setColor(q.isUp() ? mUp : mDown);
                canvas.drawRect(x - barWidth, barTop, x + barWidth, bottom, mPaint);
            }
            drawPanelScale(canvas, compact(max), top);
        }

        mTextPaint.setColor(mTextDim);
        mTextPaint.setTextSize(sp(9));
        mTextPaint.setTextAlign(Paint.Align.LEFT);
        canvas.drawText(PANEL_NAMES[mode], left + dp(2), top + sp(10), mTextPaint);
    }

    /** 副图纵轴：数值映射到 [min, max] */
    private float panelY(float value, float min, float max) {
        return mPanelRect.bottom - (value - min) / (max - min) * mPanelRect.height();
    }

    private void drawLevelsScaled(Canvas canvas, float[] levels, float min, float max) {
        mLinePaint.setColor(mGrid);
        mLinePaint.setStrokeWidth(1f);
        mLinePaint.setPathEffect(new DashPathEffect(new float[]{dp(3), dp(3)}, 0f));
        for (float level : levels) {
            float y = panelY(level, min, max);
            canvas.drawLine(mPanelRect.left, y, mPanelRect.right, y, mLinePaint);
        }
        mLinePaint.setPathEffect(null);
    }

    private void drawSeriesScaled(Canvas canvas, float[] values, int color, float min, float max) {
        mLinePaint.setColor(color);
        mLinePaint.setStrokeWidth(dp(1));
        mLinePaint.setPathEffect(null);
        boolean first = true;
        float lastX = 0f;
        float lastY = 0f;
        for (int i = mStart; i < mStart + mVisible && i < mData.size(); i++) {
            float value = values[i];
            if (Float.isNaN(value)) continue;
            float x = xOf(i);
            float y = panelY(value, min, max);
            if (!first) canvas.drawLine(lastX, lastY, x, y, mLinePaint);
            lastX = x;
            lastY = y;
            first = false;
        }
    }

    /** 画一条曲线，y 由 max 决定 */
    private void drawSeries(Canvas canvas, float[] values, int color, float max, boolean centered) {
        mLinePaint.setColor(color);
        mLinePaint.setStrokeWidth(dp(1));
        mLinePaint.setPathEffect(null);
        boolean first = true;
        for (int i = mStart; i < mStart + mVisible && i < mData.size(); i++) {
            float v = values[i];
            if (Float.isNaN(v)) continue;
            float x = xOf(i);
            float y;
            if (centered) {
                y = mPanelRect.top + mPanelRect.height() / 2f - v / max * (mPanelRect.height() / 2f * 0.92f);
            } else {
                y = mPanelRect.bottom - v / max * mPanelRect.height();
            }
            if (!first) {
                float prevValue = values[i - 1];
                float prevX = xOf(i - 1);
                float prevY;
                if (centered) {
                    prevY = mPanelRect.top + mPanelRect.height() / 2f
                            - prevValue / max * (mPanelRect.height() / 2f * 0.92f);
                } else {
                    prevY = mPanelRect.bottom - prevValue / max * mPanelRect.height();
                }
                if (!Float.isNaN(prevValue)) canvas.drawLine(prevX, prevY, x, y, mLinePaint);
            }
            first = false;
        }
    }

    private void drawLevels(Canvas canvas, float[] levels) {
        mLinePaint.setColor(mGrid);
        mLinePaint.setStrokeWidth(1f);
        mLinePaint.setPathEffect(new DashPathEffect(new float[]{dp(3), dp(3)}, 0f));
        for (float level : levels) {
            float y = mPanelRect.bottom - level / 100f * mPanelRect.height();
            canvas.drawLine(mPanelRect.left, y, mPanelRect.right, y, mLinePaint);
        }
        mLinePaint.setPathEffect(null);
    }

    /** 副图右上角的曲线图例（脚本 legend） */
    private void drawPanelLegend(Canvas canvas, String[] labels, int[] colors) {
        mTextPaint.setTextSize(sp(9));
        mTextPaint.setTextAlign(Paint.Align.RIGHT);
        float x = mPanelRect.right - dp(2);
        for (int i = labels.length - 1; i >= 0; i--) {
            mTextPaint.setColor(colors[i]);
            canvas.drawText(labels[i], x, mPanelRect.top + sp(10), mTextPaint);
            x -= mTextPaint.measureText(labels[i]) + dp(6);
        }
    }

    private void drawPanelScale(Canvas canvas, String text, float y) {
        mTextPaint.setColor(mTextDim);
        mTextPaint.setTextSize(sp(9));
        mTextPaint.setTextAlign(Paint.Align.LEFT);
        canvas.drawText(text, mPanelRect.right + dp(4), Math.min(mPanelRect.bottom, y + sp(9)), mTextPaint);
    }

    /** 底部时间轴：按间距抽稀 + 贴边内移 + 与前标签防重叠 */
        // 基线在时间轴高度里垂直居中（写死 sp(12) 时，字体放大后会顶出画布底部）
    private void drawTimeAxis(Canvas canvas) {
        Paint.FontMetrics fm = mTextPaint.getFontMetrics();
        float height = mAxisHeight > 0 ? mAxisHeight : sp(14);
        float y = mAxisTop + height / 2f - (fm.ascent + fm.descent) / 2f;
        mTextPaint.setColor(mTextDim);
        mTextPaint.setTextSize(sp(9));
        mTextPaint.setTextAlign(Paint.Align.CENTER);
        int step = Math.max(1, mVisible / 6);
        SimpleDateFormat fmt = axisFormatter();
        float minGap = dp(8);                       // 两个标签之间至少留这么多空隙
        float left = dp(2);
        float right = getWidth() - dp(4);
        float lastRight = Float.NEGATIVE_INFINITY;  // 上一个已画标签的右边界
        int first = indexOfX(mMainRect.left);
        int last = indexOfX(mMainRect.right);
        if (first < 0 || last < 0) return;
        for (int i = first; i <= last; i += step) {
            String label = formatTime(mData.get(i).time, fmt);
            float half = mTextPaint.measureText(label) / 2f;
            if (half <= 0f) continue;
            // 首尾两个标签贴边时向内收，保证整串文字都在画布内
            float x = xOf(i);
            x = Math.max(x, left + half);
            x = Math.min(x, right - half);
            if (x - half < lastRight + minGap) continue;   // 会和前一个标签叠上，跳过
            canvas.drawText(label, x, y, mTextPaint);
            lastRight = x + half;
        }
    }

    /** 选中的蜡烛是否仍在当前视窗内；滚出屏幕后十字光标与浮窗一并隐藏。 */
    private boolean isSelectedVisible() {
        if (mSelected < 0 || mSelected >= mData.size()) return false;
        if (mSelected < mStart || mSelected >= mStart + mVisible) return false;
        float x = xOf(mSelected);
        return x >= mMainRect.left - mSlot && x <= mMainRect.right + mSlot;
    }

    private void drawSelection(Canvas canvas, float[] range) {
        if (!isSelectedVisible()) return;
        Quote q = mData.get(mSelected);
        float x = xOf(mSelected);
        float y = yOf(q.close, range);
        float bottom = mPanelRect.isEmpty() ? mMainRect.bottom : mPanelRect.bottom;
        drawDashedLine(canvas, x, mMainRect.top, x, bottom, mCursor);
        drawDashedLine(canvas, mMainRect.left, y, x, y, mCursor);
        mPaint.setStyle(Paint.Style.FILL);
        mPaint.setColor(q.isUp() ? mUp : mDown);
        // 光标读数钉在轴上（参考 PhoneStock）：右侧价格签 + 底部时间签
        canvas.drawCircle(x, y, Math.max(2.5f, dp(2.5f)), mPaint);
        drawAxisTag(canvas, fmt(q.close), mMainRect.right + dp(1), y - sp(7), y + sp(7), true);
        String label = formatTime(q.time, axisFormatter());
        float cx = clamp(x, mMainRect.left + dp(20), mMainRect.right - dp(20));
        drawAxisTag(canvas, label, cx - dp(20), mAxisTop, mAxisTop + mAxisHeight, false);
    }

    /** 轴上标签块：价格轴左对齐，时间轴居中 */
    private void drawAxisTag(Canvas canvas, String text, float left, float top, float bottom, boolean isPrice) {
        if (text == null || text.isEmpty()) return;
        mTextPaint.setTextSize(sp(9));
        mPaint.setStyle(Paint.Style.FILL);
        mPaint.setColor(mCursor);
        if (isPrice) {
            float width = mTextPaint.measureText(text) + dp(6);
            canvas.drawRect(left, top, left + width, bottom, mPaint);
            mTextPaint.setTextAlign(Paint.Align.LEFT);
            mTextPaint.setColor(mBg);
            canvas.drawText(text, left + dp(3), (top + bottom) / 2f + sp(3), mTextPaint);
        } else {
            mTextPaint.setTextAlign(Paint.Align.CENTER);
            canvas.drawRect(left, top, left + dp(40), bottom, mPaint);
            mTextPaint.setColor(mBg);
            canvas.drawText(text, left + dp(20), (top + bottom) / 2f + sp(3), mTextPaint);
        }
    }

    /** 详情浮窗：行情 + 指标读数，自动避让光标 */
    private void drawTooltip(Canvas canvas, float[] range) {
        if (!isSelectedVisible()) return;
        Quote q = mData.get(mSelected);
        float base = mSelected > 0 ? mData.get(mSelected - 1).close : q.open;
        List<String> rows = new ArrayList<>();
        rows.add(ChartTime.briefTime(q.time));
        rows.add("开 " + fmt(q.open) + "   高 " + fmt(q.high));
        rows.add("低 " + fmt(q.low) + "   收 " + fmt(q.close));
        rows.add("量 " + (hasVolume() ? compact(q.volume) : "-")
                + "   额 " + (q.amount > 0 ? compact(q.amount) : "-"));
        rows.add("振幅 " + String.format(Locale.US, "%.2f%%", q.amplitude(base)));
        // 副图指标联动（参考 PhoneStock：光标浮窗里带出指标读数），与当前副图模式对应
        // 分时模式下带出该时刻的均价（当日累计均值）
        List<ValueSpan> indicatorSpans = panelValuesAt(mSelected);
        int indicatorRow = -1;
        if (indicatorSpans != null && !indicatorSpans.isEmpty()) {
            StringBuilder indicator = new StringBuilder();
            for (ValueSpan span : indicatorSpans) indicator.append(span.text);
            indicatorRow = rows.size();
            rows.add(indicator.toString());
        }
        // 密集视图：图上只画三角/圆点，详情浮窗右上角竖排给出完整名称与多/空方向（不新增行），最多 6 条
        List<ValueSpan> markSpans = null;
        if (mSlot < dp(4f) && mMarks != null && mSelected < mMarks.length) {
            int bits = mMarks[mSelected] & mEnabledMarks;
            for (int k = 0; k < MarkEngine.MK_COUNT && (markSpans == null || markSpans.size() < 6); k++) {
                if ((bits & (1 << k)) == 0) continue;
                if (markSpans == null) markSpans = new ArrayList<>();
                String direction = MarkEngine.MK_BULL[k] ? "多" : "空";
                // 「多/空」放在描述后面，阅读顺序与信号一致：先看是什么信号，再看方向
                markSpans.add(new ValueSpan(MarkEngine.MK_LABELS[k] + " · " + direction, markColor(k)));
            }
        }
        // 市值/流通/市盈/换手按选中根换算，取不到的项显示 -
        if (mLineMode && mPrevClose > 0f && mSelected < mData.size()) {
            rows.add("均价 " + fmt(mClosePrefix[mSelected + 1] / (mSelected + 1)));
        }
        DayStats stats = statsAt(mSelected);
        if (stats.hasAny()) {
            rows.add("市值 " + capOrDash(stats.totalCap)
                    + "   流通 " + capOrDash(stats.floatCap));
            rows.add("换手 " + pctOrDash(stats.turnover)
                    + "   市盈 " + numOrDash(stats.pe));
        }
        float pct = q.changePercent(base);
        rows.add("涨跌 " + String.format(Locale.US, "%+.2f%%", pct));
        String[] lines = rows.toArray(new String[0]);

        float textSize = sp(11);
        float pad = dp(7);
        float lineH = sp(15);
        mTextPaint.setTextSize(textSize);
        // 右上角标签只叠加在已有行内，不新增行、不撑高浮窗
        int markCount = markSpans == null ? 0 : Math.min(markSpans.size(), lines.length);
        float textW = 0f;
        for (String line : lines) textW = Math.max(textW, mTextPaint.measureText(line));
        float markTextSize = sp(10);
        float marksW = 0f;
        if (markCount > 0) {
            mTextPaint.setTextSize(markTextSize);
            for (int i = 0; i < markCount; i++) {
                marksW = Math.max(marksW, mTextPaint.measureText(markSpans.get(i).text));
            }
            mTextPaint.setTextSize(textSize);
            textW += dp(6) + Math.min(marksW, dp(88));
        }
        float boxW = Math.min(textW + pad * 2, Math.min(getWidth() - dp(16), dp(240)));
        float boxH = pad * 2 + lineH * lines.length;

        float x = xOf(mSelected);
        float y = yOf(q.close, range);
        boolean toLeft = x > (mMainRect.left + mMainRect.right) / 2f;
        float boxX = clamp(toLeft ? x - dp(14) - boxW : x + dp(14),
                dp(4), Math.max(dp(4), getWidth() - dp(4) - boxW));
        boolean above = y > (mMainRect.top + mMainRect.bottom) / 2f;
        float boxY = clamp(above ? y - dp(16) - boxH : y + dp(16),
                mHeaderHeight, Math.max(mHeaderHeight, getHeight() - dp(4) - boxH));

        mPaint.setStyle(Paint.Style.FILL);
        mPaint.setColor(mTooltipBg);
        canvas.drawRoundRect(new RectF(boxX, boxY, boxX + boxW, boxY + boxH), dp(6), dp(6), mPaint);
        mPaint.setStyle(Paint.Style.STROKE);
        mPaint.setStrokeWidth(1f);
        mPaint.setColor(mTooltipStroke);
        canvas.drawRoundRect(new RectF(boxX, boxY, boxX + boxW, boxY + boxH), dp(6), dp(6), mPaint);

        int save = canvas.save();
        canvas.clipRect(boxX, boxY, boxX + boxW, boxY + boxH);
        mTextPaint.setTextAlign(Paint.Align.LEFT);
        for (int i = 0; i < lines.length; i++) {
            // 浮窗底随深浅模式切换：文字用浮窗专用色，涨跌行沿用红涨绿跌
            float baseline = boxY + pad + lineH * i + sp(11);
            if (i == indicatorRow && indicatorSpans != null) {
                drawValueSpans(canvas, indicatorSpans, boxX + pad, baseline);
                continue;
            }
            mTextPaint.setColor(i == 0 ? mTooltipTextDim : (i == lines.length - 1
                    ? changeColor(pct) : mTooltipText));
            canvas.drawText(lines[i], boxX + pad, baseline, mTextPaint);
        }
        if (markCount > 0) {
            float right = boxX + boxW - pad;
            mTextPaint.setTextSize(markTextSize);
            for (int i = 0; i < markCount; i++) {
                ValueSpan span = markSpans.get(i);
                float labelW = mTextPaint.measureText(span.text);
                mTextPaint.setTextSize(textSize);
                float leftLimit = boxX + pad + mTextPaint.measureText(lines[i]) + dp(4);
                mTextPaint.setTextSize(markTextSize);
                int labelSave = canvas.save();
                canvas.clipRect(Math.min(leftLimit, right), boxY, right, boxY + boxH);
                mTextPaint.setColor(span.color);
                canvas.drawText(span.text, right - labelW,
                        boxY + pad + lineH * i + sp(11), mTextPaint);
                canvas.restoreToCount(labelSave);
            }
            mTextPaint.setTextSize(textSize);
        }
        canvas.restoreToCount(save);
    }

    /** 选中那根的盘口口径：NaN = 这个字段取不到，浮窗里显示 - */
    private static final class DayStats {
        double totalCap = Double.NaN;
        double floatCap = Double.NaN;
        double pe = Double.NaN;
        double turnover = Double.NaN;

        boolean hasAny() {
            return !Double.isNaN(totalCap) || !Double.isNaN(floatCap)
                    || !Double.isNaN(pe) || !Double.isNaN(turnover);
        }
    }

    /** 按最新一根的收盘价比，把实时盘口换算到选中根 */
    private DayStats statsAt(int index) {
        DayStats stats = new DayStats();
        if (index < 0 || index >= mData.size()) return stats;
        Quote q = mData.get(index);
        Quote last = mData.get(mData.size() - 1);
        double ratio = last.close > 0f ? q.close / last.close : 1d;
        if (mSnapshot != null) {
            if (mSnapshot.totalCap > 0d) stats.totalCap = mSnapshot.totalCap * ratio;
            if (mSnapshot.floatCap > 0d) stats.floatCap = mSnapshot.floatCap * ratio;
            if (mSnapshot.pe > 0d) stats.pe = mSnapshot.pe * ratio;
        }
        if (q.turnoverRate > 0f) {
            stats.turnover = q.turnoverRate;
            // 其它源按成交量比折算，周期口径不符则留空
        } else if (mSnapshot != null && mSnapshot.turnoverRate > 0d) {
            if (mLineMode) {
                double total = 0d;
                double until = 0d;
                for (int i = 0; i < mData.size(); i++) {
                    double v = Math.max(0d, mData.get(i).volume);
                    total += v;
                    if (i <= index) until += v;
                }
                if (total > 0d) stats.turnover = mSnapshot.turnoverRate * until / total;
            } else if ("1d".equals(mInterval) && last.volume > 0f && q.volume > 0f) {
                stats.turnover = mSnapshot.turnoverRate * q.volume / last.volume;
            }
        }
        return stats;
    }

    private static String capOrDash(double value) {
        return Double.isNaN(value) || value <= 0d ? "-" : Snapshot.cap(value);
    }

    private static String pctOrDash(double value) {
        return Double.isNaN(value) ? "-" : String.format(Locale.US, "%.2f%%", value);
    }

    private static String numOrDash(double value) {
        return Double.isNaN(value) ? "-" : String.format(Locale.US, "%.2f", value);
    }

    /** 浮窗里一段带颜色的指标读数：颜色与副图对应曲线一致 */
    private static final class ValueSpan {
        final String text;
        final int color;

        ValueSpan(String text, int color) {
            this.text = text;
            this.color = color;
        }
    }

    /** 选中根对应的副图指标读数（无成交量面板返回 null；NaN 显示 -） */
    private List<ValueSpan> panelValuesAt(int index) {
        if (index < 0 || index >= mData.size()) return null;
        int mode = effectivePanelMode();
        List<ValueSpan> spans = new ArrayList<>();
        switch (mode) {
            case PANEL_MACD: {
                float hist = mMacd.hist[index];
                int histColor = Float.isNaN(hist) ? mTextDim : (hist >= 0f ? mUp : mDown);
                spans.add(new ValueSpan("DIF " + num2(mMacd.dif[index]) + "  ", mDif));
                spans.add(new ValueSpan("DEA " + num2(mMacd.dea[index]) + "  ", mDea));
                spans.add(new ValueSpan("MACD " + num2(hist), histColor));
                return spans;
            }
            case PANEL_RSI: {
                spans.add(new ValueSpan("RSI " + num2(mRsiValues[index]), mRsi));
                return spans;
            }
            case PANEL_KDJ: {
                spans.add(new ValueSpan("K " + num2(mKdj.k[index]) + "  ", mDea));
                spans.add(new ValueSpan("D " + num2(mKdj.d[index]) + "  ", mDif));
                spans.add(new ValueSpan("J " + num2(mKdj.j[index]), mRsi));
                return spans;
            }
            case PANEL_CCI: {
                spans.add(new ValueSpan("CCI " + num2(mCci[index]), mRsi));
                return spans;
            }
            case PANEL_DMI: {
                spans.add(new ValueSpan("+DI " + num2(mDmi.plusDi[index]) + "  ", mUp));
                spans.add(new ValueSpan("-DI " + num2(mDmi.minusDi[index]) + "  ", mDown));
                spans.add(new ValueSpan("ADX " + num2(mDmi.adx[index]), mDif));
                return spans;
            }
            case PANEL_OBV: {
                spans.add(new ValueSpan("OBV " + compact(mObv[index]), mDea));
                return spans;
            }
            default:
                return null;    // 成交量面板：量/额已在上面单独一行
        }
    }

    /** 按段绘制指标读数，每段用对应曲线的颜色 */
    private void drawValueSpans(Canvas canvas, List<ValueSpan> spans, float x, float y) {
        for (ValueSpan span : spans) {
            mTextPaint.setColor(span.color);
            canvas.drawText(span.text, x, y, mTextPaint);
            x += mTextPaint.measureText(span.text);
        }
    }

    /** 两位小数；NaN（窗口不足）显示 - */
    private static String num2(float value) {
        return Float.isNaN(value) ? "-" : String.format(Locale.US, "%.2f", value);
    }

    private void drawDashedLine(Canvas canvas, float x0, float y0, float x1, float y1, int color) {
        mLinePaint.setColor(color);
        mLinePaint.setStrokeWidth(1f);
        mLinePaint.setPathEffect(new DashPathEffect(new float[]{dp(3), dp(3)}, 0f));
        canvas.drawLine(x0, y0, x1, y1, mLinePaint);
        mLinePaint.setPathEffect(null);
    }
    // ===== 坐标换算 =====
    private float xOf(int index) {
        return mMainRect.left + mSlot * (index - mStart + 0.5f) + mScrollOffsetX;
    }

    private float yOf(float price, float[] range) {
        float ratio = (range[1] - price) / Math.max(range[1] - range[0], 1e-9f);
        return mMainRect.top + ratio * mMainRect.height();
    }

    private float priceAt(float y, float[] range) {
        float ratio = (y - mMainRect.top) / Math.max(mMainRect.height(), 1e-9f);
        return range[1] - ratio * (range[1] - range[0]);
    }

    private int indexOfX(float x) {
        if (mSlot <= 0) return -1;
        int index = mStart + (int) Math.floor((x - mMainRect.left - mScrollOffsetX) / mSlot);
        if (index < mStart) index = mStart;
        if (index >= mStart + mVisible) index = mStart + mVisible - 1;
        if (index < 0 || index >= mData.size()) return -1;
        return index;
    }
    // ===== 交互 =====
    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (mData.isEmpty()) return true;
        mScaleDetector.onTouchEvent(event);
        mGestureDetector.onTouchEvent(event);
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                mActivePointerId = event.getPointerId(0);
                mLastX = event.getX(0);
                mMoved = false;
                if (mVelocityTracker == null) {
                    mVelocityTracker = VelocityTracker.obtain();
                } else {
                    mVelocityTracker.clear();
                }
                mVelocityTracker.addMovement(event);
                mScroller.forceFinished(true);          // 落手即停住惯性
                if (mSelected >= 0) scheduleTooltipHide();
                return true;
            case MotionEvent.ACTION_POINTER_DOWN:
                mActivePointerId = event.getPointerId(event.getActionIndex());
                mLastX = event.getX(event.getActionIndex());
                if (mVelocityTracker != null) mVelocityTracker.addMovement(event);
                return true;
            case MotionEvent.ACTION_MOVE:
                if (mVelocityTracker != null) mVelocityTracker.addMovement(event);
                int pointerIndex = event.findPointerIndex(mActivePointerId);
                if (pointerIndex < 0) {
                    pointerIndex = 0;
                    mActivePointerId = event.getPointerId(0);
                }
                float activeX = event.getX(pointerIndex);
                if (mCrosshair) {
                    // 长按跟随：光标吸附到最近的K线，滚动被挂起
                    int hit = indexOfX(activeX);
                    if (hit >= 0 && hit != mSelected) {
                        mSelected = hit;
                        publishSelection();
                        invalidate();
                        scheduleTooltipHide();
                    }
                    return true;
                }
                if (mScaling || event.getPointerCount() > 1) return true;
                float dx = activeX - mLastX;
                mLastX = activeX;
                if (Math.abs(dx) > 1f) mMoved = true;
                float slot = Math.max(mSlot, 1f);
                float wantOffset = mScrollOffsetX + dx;
                int wantStart = mStart;
                while (wantOffset > 0f) {
                    wantStart--;
                    wantOffset -= slot;
                }
                while (wantOffset < -slot) {
                    wantStart++;
                    wantOffset += slot;
                }
                mPendingTail = false;
                int oldStart = mStart;
                float oldOffset = mScrollOffsetX;
                mScrollOffsetX = wantOffset;
                computeVisible();
                int maxStart = Math.max(0, mData.size() - mVisible);
                if (wantStart < 0 || wantStart > maxStart) {
                    mStart = oldStart;
                    mScrollOffsetX = oldOffset;
                    computeVisible();
                } else {
                    mStart = wantStart;
                }
                boolean changed = mStart != oldStart || Math.abs(mScrollOffsetX - oldOffset) > 0.01f;
                if (changed) invalidate();
                return true;
            case MotionEvent.ACTION_UP:
                if (mVelocityTracker != null) mVelocityTracker.addMovement(event);
                mActivePointerId = -1;
                if (mCrosshair) {
                    mCrosshair = false;
                    recycleVelocity();
                    scheduleTooltipHide();
                    return true;
                }
                if (!mMoved && !mScaling) {
                    handleTap(event.getX(), event.getY());
                } else if (!mScaling && mVelocityTracker != null) {
                    mVelocityTracker.computeCurrentVelocity(1000);
                    float vx = mVelocityTracker.getXVelocity();
                    if (Math.abs(vx) > dp(50)) startFling(vx);
                }
                recycleVelocity();
                return true;
            case MotionEvent.ACTION_CANCEL:
                mCrosshair = false;
                mActivePointerId = -1;
                recycleVelocity();
                return true;
            case MotionEvent.ACTION_POINTER_UP:
                if (event.getPointerId(event.getActionIndex()) == mActivePointerId) {
                    int next = event.getActionIndex() == 0 ? 1 : 0;
                    if (next < event.getPointerCount()) {
                        mActivePointerId = event.getPointerId(next);
                        mLastX = event.getX(next);
                    }
                }
                return true;
            default:
                return true;
        }
    }

    private void recycleVelocity() {
        if (mVelocityTracker != null) {
            mVelocityTracker.recycle();
            mVelocityTracker = null;
        }
    }

    /** fling：小数视窗起点换算到像素域交给 OverScroller */
    private void startFling(float vx) {
        int maxStart = Math.max(0, mData.size() - mVisible);
        if (maxStart <= 0) return;
        mScroller.fling((int) (mStart * mSlot + mScrollOffsetX), 0, (int) -vx, 0,
                0, (int) (maxStart * mSlot), 0, 0);
        postInvalidateOnAnimation();
    }

    @Override
    public void computeScroll() {
        if (mScroller.computeScrollOffset()) {
            float slot = Math.max(mSlot, 1f);
            float fraction = mScroller.getCurrX() / slot;
            int newStart = (int) Math.floor(fraction);
            float newOffset = (newStart - fraction) * slot;
            int maxStart = Math.max(0, mData.size() - mVisible);
            if (newStart < 0) {
                newStart = 0;
                newOffset = mScrollOffsetX;
            } else if (newStart > maxStart) {
                newStart = maxStart;
                newOffset = mScrollOffsetX;
            }
            if (newStart != mStart || Math.abs(newOffset - mScrollOffsetX) > 0.5f) {
                mStart = newStart;
                mScrollOffsetX = newOffset;
                mPendingTail = false;
                invalidate();
            }
        }
    }

    private void handleTap(float x, float y) {
        if (!mPanelRect.isEmpty() && y >= mPanelRect.top && y <= mPanelRect.bottom) {
            String name = cyclePanel();
            if (mListener != null) mListener.onQuoteInfo("副图切换为 " + name);
            return;
        }
        select(indexOfX(x));
    }

    private void select(int index) {
        mSelected = index;
        publishSelection();
        invalidate();
        scheduleTooltipHide();
    }

    /** 收起选中详情（浮窗 + 十字光标）：点标题栏 / 底部信息栏，或静置超时时调用 */
    public void clearSelection() {
        cancelTooltipHide();
        if (mSelected < 0) return;
        mSelected = -1;
        publishSelection();
        invalidate();
    }

    /** 每次交互重排一次：主线程队列里始终只留一个自动收起任务 */
    private void scheduleTooltipHide() {
        cancelTooltipHide();
        if (mSelected >= 0) postDelayed(mHideTooltip, TOOLTIP_IDLE_MS);
    }

    private void cancelTooltipHide() {
        removeCallbacks(mHideTooltip);
    }

    private void publishSelection() {
        if (mListener == null) return;
        if (mSelected < 0 || mSelected >= mData.size()) {
            mListener.onQuoteInfo("");
            return;
        }
        Quote q = mData.get(mSelected);
        float base = mSelected > 0 ? mData.get(mSelected - 1).close : q.open;
        String volume = hasVolume() ? ("  量 " + compact(q.volume)) : "";
        String amount = q.amount > 0 ? ("  额 " + compact(q.amount)) : "";
        double capValue = statsAt(mSelected).totalCap;
        String cap = Double.isNaN(capValue) ? "" : "  市值 " + Snapshot.cap(capValue);
        mListener.onQuoteInfo(String.format(Locale.US,
                "%s  开 %s 高 %s 低 %s 收 %s%s%s%s  涨跌 %+.2f%%",
                ChartTime.briefTime(q.time), fmt(q.open), fmt(q.high), fmt(q.low), fmt(q.close),
                volume, amount, cap, q.changePercent(base)));
    }
    // ===== 工具 =====
    private boolean hasVolume() {
        if (mIndicatorVersion != mDataVersion) ensureIndicatorCache();
        return mHasVolume;
    }

    /** 由价格跨度决定小数位（与脚本 price_decimals 同阈值） */
    private void updateDecimals(float low, float high) {
        float span = Math.abs(high - low);
        if (span >= 500f) mDecimals = 0;
        else if (span >= 20f) mDecimals = 1;
        else if (span >= 1f) mDecimals = 2;
        else if (span >= 0.05f) mDecimals = 3;
        else mDecimals = 4;
    }

    private String fmt(float value) {
        return String.format(Locale.US, "%." + mDecimals + "f", value);
    }

    /** 大数字压缩显示(亿/万)，避免成交量轴出现长串数字 */
    private static String compact(float value) {
        float abs = Math.abs(value);
        if (abs >= 1e8f) return String.format(Locale.US, "%.2f亿", value / 1e8f);
        if (abs >= 1e4f) {
            float scaled = value / 1e4f;
            return String.format(Locale.US, Math.abs(scaled) < 100f ? "%.2f万" : "%.0f万", scaled);
        }
        return String.format(Locale.US, "%.0f", value);
    }

    /** 时间轴格式按周期与跨度降级 */
    private String timePattern() {
        int end = Math.min(mData.size(), mStart + mVisible) - 1;
        return ChartTime.pattern(mInterval, mData, mStart, end);
    }

    private SimpleDateFormat axisFormatter() {
        String pattern = timePattern();
        if (mAxisFormatter == null || !mAxisPattern.equals(pattern)) {
            mAxisFormatter = new SimpleDateFormat(pattern, Locale.US);
            mAxisPattern = pattern;
        }
        return mAxisFormatter;
    }

    private String formatTime(String time, SimpleDateFormat fmt) {
        return ChartTime.format(mInterval, time, fmt);
    }

    private float dp(float value) {
        return value * mDensity;
    }

    private float sp(float value) {
        return value * mScaledDensity;
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }
}
