package com.tsymiar.device2device.market;

import java.util.List;

/**
 * 技术指标：SMA(简单均线) / EMA / MACD(12,26,9) / RSI(14, Wilder平滑)。
 * 技术指标：SMA / EMA / MACD / RSI / KDJ / BOLL / CCI / DMI(ADX) / OBV。
 *
 * 口径与 MyAutomatic/toolset/matkline.py 保持一致（MACD 柱 = 2*(DIF-DEA)），
 * 这样同一段行情在脚本与手机上画出的形态可以互相对照。
 *
 * 前 (window-1) 根不足窗口的均线值填 Float.NaN，绘图时跳过。
 */
public final class Indicators {

    private Indicators() {
    }

    /** 收盘价序列 */
    public static float[] closes(List<Quote> quotes) {
        float[] out = new float[quotes.size()];
        for (int i = 0; i < out.length; i++) out[i] = quotes.get(i).close;
        return out;
    }

    /** 最高价序列（KDJ 用） */
    public static float[] highs(List<Quote> quotes) {
        float[] out = new float[quotes.size()];
        for (int i = 0; i < out.length; i++) out[i] = quotes.get(i).high;
        return out;
    }

    /** 最低价序列（KDJ 用） */
    public static float[] lows(List<Quote> quotes) {
        float[] out = new float[quotes.size()];
        for (int i = 0; i < out.length; i++) out[i] = quotes.get(i).low;
        return out;
    }

    /** 简单移动平均（前 window-1 个为 NaN） */
    public static float[] sma(float[] values, int window) {
        float[] out = new float[values.length];
        if (window <= 0 || values.length < window) {
            fillNaN(out);
            return out;
        }
        double sum = 0.0;
        for (int i = 0; i < values.length; i++) {
            sum += values[i];
            if (i >= window) sum -= values[i - window];
            out[i] = (i >= window - 1) ? (float) (sum / window) : Float.NaN;
        }
        return out;
    }

    /** 指数移动平均 */
    public static float[] ema(float[] values, int span) {
        float[] out = new float[values.length];
        if (values.length == 0) return out;
        float alpha = 2.0f / (span + 1.0f);
        out[0] = values[0];
        for (int i = 1; i < values.length; i++) {
            out[i] = alpha * values[i] + (1.0f - alpha) * out[i - 1];
        }
        return out;
    }

    /** MACD 三件套 */
    public static final class Macd {
        public final float[] dif;
        public final float[] dea;
        /** 柱 = 2*(DIF-DEA)，与行情软件口径一致 */
        public final float[] hist;

        Macd(float[] dif, float[] dea, float[] hist) {
            this.dif = dif;
            this.dea = dea;
            this.hist = hist;
        }
    }

    public static Macd macd(float[] values, int fast, int slow, int signal) {
        if (values.length == 0) {
            float[] empty = new float[0];
            return new Macd(empty, empty, empty);
        }
        float[] fastEma = ema(values, fast);
        float[] slowEma = ema(values, slow);
        float[] dif = new float[values.length];
        for (int i = 0; i < values.length; i++) dif[i] = fastEma[i] - slowEma[i];
        float[] dea = ema(dif, signal);
        float[] hist = new float[values.length];
        for (int i = 0; i < values.length; i++) hist[i] = 2.0f * (dif[i] - dea[i]);
        return new Macd(dif, dea, hist);
    }

    /** RSI(Wilder平滑)；数据不足 period+1 根时返回全 NaN */
    public static float[] rsi(float[] values, int period) {
        float[] out = new float[values.length];
        if (values.length <= period) {
            fillNaN(out);
            return out;
        }
        for (int i = 0; i <= period; i++) out[i] = Float.NaN;
        double avgGain = 0.0;
        double avgLoss = 0.0;
        for (int i = 1; i <= period; i++) {
            float delta = values[i] - values[i - 1];
            if (delta > 0) avgGain += delta;
            else avgLoss -= delta;
        }
        avgGain /= period;
        avgLoss /= period;
        for (int i = period; i < values.length; i++) {
            if (i > period) {
                float delta = values[i] - values[i - 1];
                double gain = delta > 0 ? delta : 0.0;
                double loss = delta < 0 ? -delta : 0.0;
                avgGain = (avgGain * (period - 1) + gain) / period;
                avgLoss = (avgLoss * (period - 1) + loss) / period;
            }
            out[i] = avgLoss == 0 ? 100f : (float) (100.0 - 100.0 / (1.0 + avgGain / avgLoss));
        }
        return out;
    }

    /** KDJ 三件套（默认 9,3,3） */
    public static final class Kdj {
        public final float[] k;
        public final float[] d;
        public final float[] j;

        Kdj(float[] k, float[] d, float[] j) {
            this.k = k;
            this.d = d;
            this.j = j;
        }
    }

    /**
     * KDJ：RSV 取 period 日内最高最低，K/D 各做一次平滑，J = 3K - 2D。
     * 与脚本一致：K/D 从 50 起算，区间内高低点相等时 RSV 记 50。
     */
    public static Kdj kdj(float[] high, float[] low, float[] close,
                          int period, int kPeriod, int dPeriod) {
        int count = close.length;
        float[] kOut = new float[count];
        float[] dOut = new float[count];
        float[] jOut = new float[count];
        float kPrev = 50f;
        float dPrev = 50f;
        for (int i = 0; i < count; i++) {
            int start = Math.max(0, i - period + 1);
            float highest = high[start];
            float lowest = low[start];
            for (int m = start + 1; m <= i; m++) {
                if (high[m] > highest) highest = high[m];
                if (low[m] < lowest) lowest = low[m];
            }
            float rsv = highest == lowest ? 50f : (close[i] - lowest) / (highest - lowest) * 100f;
            kPrev = (kPrev * (kPeriod - 1) + rsv) / kPeriod;
            dPrev = (dPrev * (dPeriod - 1) + kPrev) / dPeriod;
            kOut[i] = kPrev;
            dOut[i] = dPrev;
            jOut[i] = 3f * kPrev - 2f * dPrev;
        }
        return new Kdj(kOut, dOut, jOut);
    }

    /** 布林带：中轨 SMA(window)，上下轨 = 中轨 ± mult×总体标准差 */
    public static final class Boll {
        public final float[] mid;
        public final float[] upper;
        public final float[] lower;

        Boll(float[] mid, float[] upper, float[] lower) {
            this.mid = mid;
            this.upper = upper;
            this.lower = lower;
        }
    }

    public static Boll boll(float[] values, int window, float mult) {
        int n = values.length;
        float[] mid = new float[n];
        float[] upper = new float[n];
        float[] lower = new float[n];
        if (window <= 0 || n < window) {
            fillNaN(mid);
            fillNaN(upper);
            fillNaN(lower);
            return new Boll(mid, upper, lower);
        }
        double sum = 0.0;
        double sumSq = 0.0;
        for (int i = 0; i < n; i++) {
            sum += values[i];
            sumSq += (double) values[i] * values[i];
            if (i >= window) {
                sum -= values[i - window];
                sumSq -= (double) values[i - window] * values[i - window];
            }
            if (i < window - 1) {
                mid[i] = Float.NaN;
                upper[i] = Float.NaN;
                lower[i] = Float.NaN;
                continue;
            }
            double mean = sum / window;
            double variance = Math.max(0.0, sumSq / window - mean * mean);
            double sd = Math.sqrt(variance);
            mid[i] = (float) mean;
            upper[i] = (float) (mean + mult * sd);
            lower[i] = (float) (mean - mult * sd);
        }
        return new Boll(mid, upper, lower);
    }

    /** 成交量序列 */
    public static float[] volumes(List<Quote> quotes) {
        float[] out = new float[quotes.size()];
        for (int i = 0; i < out.length; i++) out[i] = quotes.get(i).volume;
        return out;
    }

    /** CCI：典型价相对 N 日均价的偏离，除以 0.015×平均绝对偏差 */
    public static float[] cci(float[] high, float[] low, float[] close, int period) {
        int n = close.length;
        float[] out = new float[n];
        if (period <= 0 || n < period) {
            fillNaN(out);
            return out;
        }
        float[] tp = new float[n];
        for (int i = 0; i < n; i++) tp[i] = (high[i] + low[i] + close[i]) / 3f;
        double sum = 0.0;
        for (int i = 0; i < n; i++) {
            sum += tp[i];
            if (i >= period) sum -= tp[i - period];
            if (i < period - 1) {
                out[i] = Float.NaN;
                continue;
            }
            double mean = sum / period;
            double deviation = 0.0;
            for (int m = i - period + 1; m <= i; m++) deviation += Math.abs(tp[m] - mean);
            deviation /= period;
            out[i] = deviation == 0.0 ? 0f : (float) ((tp[i] - mean) / (0.015 * deviation));
        }
        return out;
    }

    /** DMI/ADX：Wilder 平滑的 +DI / -DI / 趋势强度 ADX */
    public static final class Dmi {
        public final float[] plusDi;
        public final float[] minusDi;
        public final float[] adx;

        Dmi(float[] plusDi, float[] minusDi, float[] adx) {
            this.plusDi = plusDi;
            this.minusDi = minusDi;
            this.adx = adx;
        }
    }

    public static Dmi dmi(float[] high, float[] low, float[] close, int period) {
        int n = close.length;
        float[] plusDi = new float[n];
        float[] minusDi = new float[n];
        float[] adx = new float[n];
        fillNaN(plusDi);
        fillNaN(minusDi);
        fillNaN(adx);
        if (period <= 0 || n <= period) return new Dmi(plusDi, minusDi, adx);

        double tr = 0.0;
        double plusDm = 0.0;
        double minusDm = 0.0;
        for (int i = 1; i <= period; i++) {
            tr += trueRange(high[i], low[i], close[i - 1]);
            double up = high[i] - high[i - 1];
            double down = low[i - 1] - low[i];
            plusDm += (up > down && up > 0) ? up : 0.0;
            minusDm += (down > up && down > 0) ? down : 0.0;
        }
        double smoothTr = tr;
        double smoothPlus = plusDm;
        double smoothMinus = minusDm;
        double[] dx = new double[n];
        for (int i = period; i < n; i++) {
            if (i > period) {
                smoothTr = smoothTr - smoothTr / period
                        + trueRange(high[i], low[i], close[i - 1]);
                double up = high[i] - high[i - 1];
                double down = low[i - 1] - low[i];
                smoothPlus = smoothPlus - smoothPlus / period + ((up > down && up > 0) ? up : 0.0);
                smoothMinus = smoothMinus - smoothMinus / period + ((down > up && down > 0) ? down : 0.0);
            }
            float pdi = smoothTr == 0.0 ? 0f : (float) (100.0 * smoothPlus / smoothTr);
            float mdi = smoothTr == 0.0 ? 0f : (float) (100.0 * smoothMinus / smoothTr);
            plusDi[i] = pdi;
            minusDi[i] = mdi;
            double denom = pdi + mdi;
            dx[i] = denom == 0.0 ? 0.0 : 100.0 * Math.abs(pdi - mdi) / denom;
        }
        int adxStart = 2 * period - 1;
        if (adxStart < n) {
            double sum = 0.0;
            for (int i = period; i <= adxStart; i++) sum += dx[i];
            double prev = sum / period;
            adx[adxStart] = (float) prev;
            for (int i = adxStart + 1; i < n; i++) {
                prev = (prev * (period - 1) + dx[i]) / period;
                adx[i] = (float) prev;
            }
        }
        return new Dmi(plusDi, minusDi, adx);
    }

    private static double trueRange(float high, float low, float prevClose) {
        return Math.max(high - low,
                Math.max(Math.abs(high - prevClose), Math.abs(low - prevClose)));
    }

    /** 能量潮：涨相加成交量、跌相减、平盘不变，首根记 0 */
    public static float[] obv(float[] closes, float[] volumes) {
        int n = Math.min(closes.length, volumes.length);
        float[] out = new float[n];
        if (n == 0) return out;
        out[0] = 0f;
        for (int i = 1; i < n; i++) {
            if (closes[i] > closes[i - 1]) out[i] = out[i - 1] + volumes[i];
            else if (closes[i] < closes[i - 1]) out[i] = out[i - 1] - volumes[i];
            else out[i] = out[i - 1];
        }
        return out;
    }

    /**
     * 神奇九转（TD 序列简化版）：以「收盘价相对 4 根前的高低」为递推条件。
     *  - buy[i]：close[i] < close[i-4] 的连续计数（1..9），第 9 根即「买入九转」信号（底）；
     *  - sell[i]：close[i] > close[i-4] 的连续计数（1..9），第 9 根即「卖出九转」信号（顶）。
     * 条件中断（含相等）计数归零；计数封顶 9 便于绘制，真正的信号只看第 9 根。
     */
    public static final class NineTurns {
        public final int[] buy;   // 买入九转计数，0 表示无
        public final int[] sell;  // 卖出九转计数，0 表示无
        NineTurns(int[] buy, int[] sell) {
            this.buy = buy;
            this.sell = sell;
        }
    }

    public static NineTurns nineTurns(float[] closes) {
        int n = closes.length;
        int[] buy = new int[n];
        int[] sell = new int[n];
        int bc = 0, sc = 0;
        for (int i = 0; i < n; i++) {
            if (i >= 4) {
                if (closes[i] < closes[i - 4]) { bc = Math.min(bc + 1, 9); sc = 0; }
                else if (closes[i] > closes[i - 4]) { sc = Math.min(sc + 1, 9); bc = 0; }
                else { bc = 0; sc = 0; }
            }
            buy[i] = bc;
            sell[i] = sc;
        }
        return new NineTurns(buy, sell);
    }

    private static void fillNaN(float[] values) {
        for (int i = 0; i < values.length; i++) values[i] = Float.NaN;
    }
}
