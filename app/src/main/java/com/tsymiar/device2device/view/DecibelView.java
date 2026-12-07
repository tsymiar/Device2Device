package com.tsymiar.device2device.view;

import android.content.Context;
import android.content.res.TypedArray;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;

import androidx.annotation.Nullable;

import java.util.Locale;

/**
 * 录音时的实时分贝图：上方是当前分贝数字，下方是滚动的历史曲线，虚线标出峰值。
 *
 * 输入是标准声压级 dB SPL（安静 ≈ 30 dB，正常说话 60 dB 上下，满刻度约 115 dB），
 * 30 dB 贴底、115 dB 到顶，越响的部分按绿 → 黄 → 红上色。
 *
 * 历史区有三种画法（柱状 / 折线 / 面积），点一下卡片就循环切换。
 *
 * 外观跟页面里其它卡片保持一致：直角（不画圆角）、背景/文字取主题色，
 * 所以深色/浅色主题下都不会突兀。峰值是「本次录音」的全程峰值，只在 reset() 时清零。
 */
public class DecibelView extends View {

    /** 历史柱数：72 → 120，时间轴更细，短促的声响也看得出来 */
    private static final int MAX_BARS = 120;
    /** 显示下限：30 dB 约等于安静的室内，低于该值时贴底边绘制，否则安静环境下整片为空 */
    private static final float MIN_DB = 30f;
    /** 显示上限：0 dBFS（满刻度）按手机麦克风经验值约 115 dB SPL 换算 */
    private static final float MAX_DB = 115f;
    private static final float WARN_DB = 85f;
    private static final float HOT_DB = 100f;

    /**
     * 折线的平滑强度：Catmull-Rom 的张力，1 = 标准。
     * 取 0.85 留一点余地：电平陡变处（突然一声响）标准值会过冲，
     * 曲线会高出真实峰值，读数偏大。
     */
    private static final float SMOOTH = 0.85f;

    /** 实时曲线的绘制形态：点一下卡片循环切换（面积填充在快速跳动时太闪，不再提供） */
    public enum Style {
        BAR("柱状"), LINE("折线");
        public final String label;

        Style(String label) {
            this.label = label;
        }
    }

    private final Paint mPanelPaint;
    private final Paint mPanelStroke;
    private final Paint mTitlePaint;
    private final Paint mValuePaint;
    private final Paint mBarPaint;
    private final Paint mLinePaint;
    private final Paint mPeakPaint;
    private final Paint mPeakTextPaint;
    private final Paint mGridPaint;
    private final Paint mGridTextPaint;
    private final Paint mInstTextPaint;
    private final RectF mRect = new RectF();
    private final Path mPath = new Path();
    private final float mDensity;

    private Style mStyle = Style.BAR;
    private final float[] mHistory = new float[MAX_BARS];
    private int mCount;
    private float mCurrent = MIN_DB;
    private float mPeak = MIN_DB;
    /** 当前 20ms 音频块的瞬时峰值，和 RMS 分开显示 */
    private float mInstPeak = MIN_DB;

    public DecibelView(Context context) {
        this(context, null);
    }

    public DecibelView(Context context, @Nullable AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public DecibelView(Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        mDensity = context.getResources().getDisplayMetrics().density;
        // 颜色全从主题里取：页面是深色主题时卡片跟着变深，不用在这里写死白底
        int bg = resolveColor(context, android.R.attr.colorBackground, 0xFFFFFFFF);
        int titleColor = resolveColor(context, android.R.attr.textColorSecondary, 0xFF90A4AE);
        int valueColor = resolveColor(context, android.R.attr.textColorPrimary, 0xFF37474F);
        int strokeColor = (titleColor & 0x00FFFFFF) | 0x55000000;

        mPanelPaint = fill(bg);
        mPanelStroke = stroke(strokeColor, dp(1));
        mTitlePaint = paint(dp(11f), titleColor, false);
        mValuePaint = paint(dp(20f), valueColor, true);
        mBarPaint = fill(0xFF43A047);
        mLinePaint = stroke(0xFF43A047, dp(1.6f));
        mLinePaint.setStrokeCap(Paint.Cap.ROUND);
        // 折线改曲线之后拐角变多，尖角接合（MITER）在急弯处会支出来一小截
        mLinePaint.setStrokeJoin(Paint.Join.ROUND);
        mPeakPaint = stroke(0xFFE53935, dp(1));
        mPeakPaint.setPathEffect(new DashPathEffect(new float[]{dp(4), dp(3)}, 0));
        mPeakTextPaint = paint(dp(10f), 0xFFE53935, false);
        mGridPaint = stroke((strokeColor & 0x00FFFFFF) | 0x22000000, dp(1));
        mGridPaint.setPathEffect(new DashPathEffect(new float[]{dp(2), dp(3)}, 0));
        mGridTextPaint = paint(dp(9f), titleColor, false);
        mInstTextPaint = paint(dp(10f), 0xFFFFA726, false);
        // 点卡片切图形：柱状 ↔ 折线
        setOnClickListener(v -> cycleStyle());
    }

    /** 循环切换绘制形态（点卡片用） */
    public void cycleStyle() {
        Style[] all = Style.values();
        mStyle = all[(mStyle.ordinal() + 1) % all.length];
        invalidate();
    }

    public Style getStyle() {
        return mStyle;
    }

    public void setStyle(Style style) {
        if (style == null) return;
        mStyle = style;
        invalidate();
    }

    /** 当前分贝值（标准声压级 dB SPL：安静 ≈ 30 dB，正常说话 60 dB 上下） */
    public void setLevel(double dbSpl) {
        setLevel(dbSpl, dbSpl);
    }

    /**
     * @param dbSpl RMS 电平
     * @param peakDbSpl 当前音频块的瞬时峰值
     */
    public void setLevel(double dbSpl, double peakDbSpl) {
        float instant = (float) dbSpl;
        // 平滑 RMS：读数仍精确到 0.1 dB，但不跟着每个音频块乱跳
        mCurrent = mCount == 0 ? instant : mCurrent * 0.7f + instant * 0.3f;
        // 瞬时峰值：跳变立即跟上，回落时慢慢衰减，避免数字闪烁
        float peak = (float) Math.max(instant, peakDbSpl);
        mInstPeak = mCount == 0 ? peak : Math.max(peak, mInstPeak - 0.8f);
        System.arraycopy(mHistory, 1, mHistory, 0, MAX_BARS - 1);
        mHistory[MAX_BARS - 1] = mCurrent;
        if (mCount < MAX_BARS) mCount++;
        // 全程峰值：整个过程只涨不落，重新开始录音时由 reset() 清零
        if (mCurrent > mPeak) {
            mPeak = mCurrent;
        }
        invalidate();
    }

    /** 开一次新录音（或停止录音）时清干净：数字回到空闲态，峰值从这一轮重新算 */
    public void reset() {
        mCurrent = MIN_DB;
        mPeak = MIN_DB;
        mInstPeak = MIN_DB;
        mCount = 0;
        for (int i = 0; i < mHistory.length; i++) {
            mHistory[i] = MIN_DB;
        }
        invalidate();
    }

    /** 全程峰值（dB SPL），没开始录音时是显示下限 30 dB */
    public float getPeak() {
        return mPeak;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        // 卡片铺满自身区域，直角：和页面里 MaterialCardView 那张结果卡片一个路子
        mRect.set(0, 0, w, h);
        canvas.drawRect(mRect, mPanelPaint);
        float inset = dp(1) / 2f;                 // 描边压在边界上会被裁掉一半，往里收半个线宽
        mRect.set(inset, inset, w - inset, h - inset);
        canvas.drawRect(mRect, mPanelStroke);

        float pad = dp(12);
        // 左侧给刻度数字留一条独立沟槽，避免贴着卡片边缘被裁掉
        float left = pad + dp(22);
        float right = w - pad;
        mTitlePaint.setTextAlign(Paint.Align.LEFT);
        canvas.drawText("实时分贝 (dB SPL) · " + mStyle.label + "（点击切换）",
                pad, pad + dp(12), mTitlePaint);

        mValuePaint.setTextAlign(Paint.Align.RIGHT);
        canvas.drawText(mCurrent <= MIN_DB + 0.5f ? "静音"
                        : String.format(Locale.getDefault(), "%.1f dB", mCurrent),
                right, pad + dp(22), mValuePaint);
        mInstTextPaint.setTextAlign(Paint.Align.RIGHT);
        canvas.drawText(mInstPeak <= MIN_DB + 0.5f ? ""
                        : String.format(Locale.getDefault(), "瞬时 %.1f dB", mInstPeak),
                right, pad + dp(34), mInstTextPaint);

        float top = pad + dp(42);
        float bottom = h - pad - dp(6);
        float areaH = Math.max(dp(10), bottom - top);
        float slot = (right - left) / MAX_BARS;

        // 10 dB 一格的刻度线 + 数字，读图时不用猜当前柱有多高
        float[] ticks = {45f, 65f, 85f, 105f};
        mGridTextPaint.setTextAlign(Paint.Align.RIGHT);
        for (float db : ticks) {
            float y = bottom - areaH * ratioOf(db);
            if (y < top - dp(2) || y > bottom + dp(2)) continue;
            canvas.drawLine(left, y, right, y, mGridPaint);
            // 数字右对齐画在沟槽里，并把基线钳在绘图区内，靠边的刻度也不会被裁切
            float labelY = Math.max(top + dp(8), Math.min(bottom - dp(2), y + dp(3)));
            canvas.drawText(String.format(Locale.getDefault(), "%.0f", db),
                    left - dp(5), labelY, mGridTextPaint);
        }

        // 同一种历史数据、三种画法：右边是最新的一点
        switch (mStyle) {
            case LINE:
                drawHistoryLine(canvas, left, bottom, slot, areaH);
                break;
            case BAR:
            default:
                drawHistoryBars(canvas, left, bottom, slot, areaH);
                break;
        }

        // 全程峰值线：一直在，不再 1.5 秒就过期
        if (mPeak > MIN_DB) {
            float y = bottom - areaH * ratioOf(mPeak);
            canvas.drawLine(left, y, right, y, mPeakPaint);
            mPeakTextPaint.setTextAlign(Paint.Align.LEFT);
            canvas.drawText(String.format(Locale.getDefault(), "全程峰值 %.1f dB", mPeak),
                    left, Math.max(top + dp(10), y - dp(4)), mPeakTextPaint);
        }
    }

    /** 柱状：一根一个采样点，按当前电平上色 */
    private void drawHistoryBars(Canvas canvas, float left, float bottom, float slot, float areaH) {
        float barW = Math.max(dp(1.5f), slot * 0.62f);
        for (int i = 0; i < mCount; i++) {
            float db = mHistory[i];
            float barH = areaH * ratioOf(db);
            mBarPaint.setColor(barColor(db));
            float cx = left + slot * (i + 0.5f);
            canvas.drawRect(cx - barW / 2f, bottom - barH, cx + barW / 2f, bottom, mBarPaint);
        }
    }

    /** 折线：把各点连起来，长时间趋势比柱状更好读 */
    private void drawHistoryLine(Canvas canvas, float left, float bottom, float slot, float areaH) {
        buildHistoryPath(left, bottom, slot, areaH, false);
        mLinePaint.setColor(barColor(mCurrent));
        canvas.drawPath(mPath, mLinePaint);
    }

    /**
     * 折线 / 面积共用的路径。
     *
     * 用 Catmull-Rom 转三次贝塞尔 —— 曲线仍然穿过每一个采样点（峰值不会被抹平），
     * 只在点与点之间补一段平滑过渡。逐点 lineTo 时，采样点之间只有几像素，
     * 相邻两点电平一跳就是一个尖角，整条线看着是锯齿。
     */
    private void buildHistoryPath(float left, float bottom, float slot, float areaH, boolean closed) {
        mPath.reset();
        if (mCount <= 0) return;

        float firstX = xAt(left, slot, 0);
        float firstY = yAt(bottom, areaH, 0);
        if (closed) {
            mPath.moveTo(firstX, bottom);
            mPath.lineTo(firstX, firstY);
        } else {
            mPath.moveTo(firstX, firstY);
        }

        for (int i = 0; i < mCount - 1; i++) {
            float x0 = xAt(left, slot, i);
            float y0 = yAt(bottom, areaH, i);
            float x1 = xAt(left, slot, i + 1);
            float y1 = yAt(bottom, areaH, i + 1);
            // 切线用前后各一个点算；首末两段缺少对应一侧的点，复用自己，曲线就不会翘出去
            float prevY = yAt(bottom, areaH, Math.max(i - 1, 0));
            float nextY = yAt(bottom, areaH, Math.min(i + 2, mCount - 1));
            float c1x = x0 + (x1 - x0) / 3f;
            float c1y = clampY(y0 + (y1 - prevY) / 6f * SMOOTH, bottom, areaH);
            float c2x = x1 - (x1 - x0) / 3f;
            float c2y = clampY(y1 - (nextY - y0) / 6f * SMOOTH, bottom, areaH);
            mPath.cubicTo(c1x, c1y, c2x, c2y, x1, y1);
        }

        if (closed) {
            mPath.lineTo(xAt(left, slot, mCount - 1), bottom);
            mPath.close();
        }
    }

    private float xAt(float left, float slot, int i) {
        return left + slot * (i + 0.5f);
    }

    private float yAt(float bottom, float areaH, int i) {
        return bottom - areaH * ratioOf(mHistory[i]);
    }

    /** 控制点不得超出绘图区：否则陡变处的过冲会使曲线画出卡片并压到标题 */
    private static float clampY(float y, float bottom, float areaH) {
        return Math.max(bottom - areaH, Math.min(bottom, y));
    }

    /** 电平 -> 高度比例：MIN_DB 贴底，MAX_DB 到顶 */
    private static float ratioOf(float db) {
        float ratio = (db - MIN_DB) / (MAX_DB - MIN_DB);
        return Math.max(0.02f, Math.min(1f, ratio));
    }

    private static int barColor(float db) {
        if (db >= HOT_DB) return 0xFFE53935;
        if (db >= WARN_DB) return 0xFFFBC02D;
        return 0xFF43A047;
    }

    /** 取主题里的颜色，取不到就用 fallback */
    private static int resolveColor(Context context, int attr, int fallback) {
        TypedArray a = context.obtainStyledAttributes(new int[]{attr});
        try {
            return a.getColor(0, fallback);
        } finally {
            a.recycle();
        }
    }

    private float dp(float value) {
        return value * mDensity;
    }

    private static Paint fill(int color) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(color);
        p.setStyle(Paint.Style.FILL);
        return p;
    }

    private static Paint stroke(int color, float width) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(color);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(width);
        return p;
    }

    private static Paint paint(float size, int color, boolean bold) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(color);
        p.setTextSize(size);
        p.setFakeBoldText(bold);
        p.setTextAlign(Paint.Align.LEFT);
        return p;
    }
}
