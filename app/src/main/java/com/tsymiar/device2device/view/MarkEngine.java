package com.tsymiar.device2device.view;

import com.tsymiar.device2device.market.Indicators;
import com.tsymiar.device2device.market.Quote;

import java.util.List;

/**
 * 多空标记计算：从 {@code KLineView} 拆出的纯函数部分。
 *
 * 同一根 K 线可能同时命中好几个标记（比如 MACD 金叉和 KDJ 低位金叉经常撞在一起），
 * 所以按位存进 int；绘制时同侧按顺序往下 / 往上错开，别叠成一坨。
 */
final class MarkEngine {

    static final int MK_NINE_BUY = 0;    // 神奇九转 买入九转（底）
    static final int MK_NINE_SELL = 1;   // 神奇九转 卖出九转（顶）
    static final int MK_REBOUND = 2;     // RSI 超卖回升
    static final int MK_FALLBACK = 3;    // RSI 超买走弱
    static final int MK_MACD_GOLD = 4;   // MACD 金叉
    static final int MK_MACD_DEAD = 5;   // MACD 死叉
    static final int MK_KDJ_GOLD = 6;    // KDJ 低位金叉
    static final int MK_KDJ_DEAD = 7;    // KDJ 高位死叉
    /** 标记文字，下标即 MK_* */
    static final int MK_MA_GOLD = 8;     // MA5 上穿 MA10
    static final int MK_MA_DEAD = 9;     // MA5 下穿 MA10
    static final int MK_BOLL_BREAK = 10; // 收盘突破布林上轨
    static final int MK_BOLL_DROP = 11;  // 收盘跌破布林下轨
    static final int MK_CCI_HIGH = 12;   // CCI 上穿 100（超买）
    static final int MK_CCI_LOW = 13;    // CCI 下穿 -100（超卖）
    static final int MK_VOL_UP = 14;     // 放量突破近 5 根高点
    static final int MK_VOL_DOWN = 15;   // 放量跌破近 5 根低点
    static final int MK_MACD_BULL_DIV = 16; // MACD 底背离
    static final int MK_MACD_BEAR_DIV = 17; // MACD 顶背离
    static final int MK_STAR_BUY = 18;    // 早晨之星
    static final int MK_STAR_SELL = 19;   // 黄昏之星
    static final int MK_MA_BULL_ALIGN = 20; // 均线多头排列
    static final int MK_MA_BEAR_ALIGN = 21; // 均线空头排列
    public static final int MK_COUNT = 22;
    /** 图表上的简短文字提示，下标即 MK_* */
    static final String[] MK_TEXT = {"9", "9", "弹", "落", "金", "死", "金", "死",
            "金", "死", "破", "破", "超买", "超卖", "量", "量",
            "背", "背", "晨星", "昏星", "多排", "空排"};
    /** 开关对话框里显示的完整名称，下标即 MK_* */
    public static final String[] MK_LABELS = {"买入九转", "卖出九转", "RSI反弹", "RSI回落",
            "MACD金叉", "MACD死叉", "KDJ金叉", "KDJ死叉",
            "均线金叉", "均线死叉", "布林突破", "布林跌破",
            "CCI超买", "CCI超卖", "放量突破", "放量下跌",
            "MACD底背离", "MACD顶背离", "早晨之星", "黄昏之星", "均线多头排列", "均线空头排列"};
    /** true=多头（画在 K 线下方），false=空头（画在上方） */
    static final boolean[] MK_BULL = {true, false, true, false, true, false, true, false,
            true, false, true, false, false, true, true, false,
            true, false, true, false, true, false};

    private MarkEngine() {
    }

    /** 多空标记：按位写进 marks[i]，只取上/下穿的那一根 */
    static int[] compute(List<Quote> data) {
        return compute(data, (1 << MK_COUNT) - 1);
    }

    /** 只算当前开启的标记：关闭的信号不再白跑 RSI/KDJ/CCI/BOLL 等整段指标 */
    static int[] compute(List<Quote> data, int enabled) {
        int n = data.size();
        int[] marks = new int[n];
        if (n == 0 || enabled == 0) return marks;
        float[] closes = Indicators.closes(data);

        // 神奇九转：只取第 9 根（从 <9 变到 9 的那根），1~8 和重复的 9 不算
        if ((enabled & ((1 << MK_NINE_BUY) | (1 << MK_NINE_SELL))) != 0) {
            Indicators.NineTurns nine = Indicators.nineTurns(closes);
            for (int i = 0; i < n; i++) {
                if (nine.buy[i] == 9 && (i == 0 || nine.buy[i - 1] < 9)) marks[i] |= 1 << MK_NINE_BUY;
                else if (nine.sell[i] == 9 && (i == 0 || nine.sell[i - 1] < 9)) marks[i] |= 1 << MK_NINE_SELL;
            }
        }

        if ((enabled & ((1 << MK_REBOUND) | (1 << MK_FALLBACK))) != 0) {
            float[] rsi = Indicators.rsi(closes, 14);
            for (int i = 1; i < n; i++) {
                if (Float.isNaN(rsi[i]) || Float.isNaN(rsi[i - 1])) continue;
                Quote q = data.get(i);
                if (rsi[i - 1] <= 30f && rsi[i] > 30f && q.close >= q.open) marks[i] |= 1 << MK_REBOUND;
                else if (rsi[i - 1] >= 70f && rsi[i] < 70f && q.close <= q.open) marks[i] |= 1 << MK_FALLBACK;
            }
        }

        boolean needMacd = (enabled & ((1 << MK_MACD_GOLD) | (1 << MK_MACD_DEAD)
                | (1 << MK_MACD_BULL_DIV) | (1 << MK_MACD_BEAR_DIV))) != 0;
        Indicators.Macd macd = needMacd ? Indicators.macd(closes, 12, 26, 9) : null;
        if (macd != null) {
            if ((enabled & ((1 << MK_MACD_GOLD) | (1 << MK_MACD_DEAD))) != 0) {
                for (int i = 1; i < n; i++) {
                    if (macd.dif[i - 1] <= macd.dea[i - 1] && macd.dif[i] > macd.dea[i]) marks[i] |= 1 << MK_MACD_GOLD;
                    else if (macd.dif[i - 1] >= macd.dea[i - 1] && macd.dif[i] < macd.dea[i]) marks[i] |= 1 << MK_MACD_DEAD;
                }
            }
            // 背离：价格创区间新低/新高而 DIF 未同步，且 DIF 站在 DEA 强侧
            if ((enabled & ((1 << MK_MACD_BULL_DIV) | (1 << MK_MACD_BEAR_DIV))) != 0) {
                int lookback = 60;
                for (int i = 1; i < n; i++) {
                    int from = Math.max(0, i - lookback);
                    if (i - 1 < from) continue;
                    if (closes[i] <= minRange(closes, from, i - 1)
                            && macd.dif[i] > minRange(macd.dif, from, i - 1)
                            && macd.dif[i] > macd.dea[i]) marks[i] |= 1 << MK_MACD_BULL_DIV;
                    if (closes[i] >= maxRange(closes, from, i - 1)
                            && macd.dif[i] < maxRange(macd.dif, from, i - 1)
                            && macd.dif[i] < macd.dea[i]) marks[i] |= 1 << MK_MACD_BEAR_DIV;
                }
            }
        }

        boolean needHighLow = (enabled & ((1 << MK_KDJ_GOLD) | (1 << MK_KDJ_DEAD)
                | (1 << MK_CCI_HIGH) | (1 << MK_CCI_LOW)
                | (1 << MK_VOL_UP) | (1 << MK_VOL_DOWN))) != 0;
        float[] highs = needHighLow ? Indicators.highs(data) : null;
        float[] lows = needHighLow ? Indicators.lows(data) : null;

        if ((enabled & ((1 << MK_KDJ_GOLD) | (1 << MK_KDJ_DEAD))) != 0) {
            Indicators.Kdj kdj = Indicators.kdj(highs, lows, closes, 9, 3, 3);
            for (int i = 1; i < n; i++) {
                if (kdj.k[i - 1] <= kdj.d[i - 1] && kdj.k[i] > kdj.d[i] && kdj.k[i] < 20f) marks[i] |= 1 << MK_KDJ_GOLD;
                else if (kdj.k[i - 1] >= kdj.d[i - 1] && kdj.k[i] < kdj.d[i] && kdj.k[i] > 80f) marks[i] |= 1 << MK_KDJ_DEAD;
            }
        }

        if ((enabled & ((1 << MK_MA_GOLD) | (1 << MK_MA_DEAD))) != 0) {
            float[] ma5 = Indicators.sma(closes, 5);
            float[] ma10 = Indicators.sma(closes, 10);
            for (int i = 1; i < n; i++) {
                if (Float.isNaN(ma5[i - 1]) || Float.isNaN(ma10[i - 1])
                        || Float.isNaN(ma5[i]) || Float.isNaN(ma10[i])) continue;
                if (ma5[i - 1] <= ma10[i - 1] && ma5[i] > ma10[i]) marks[i] |= 1 << MK_MA_GOLD;
                else if (ma5[i - 1] >= ma10[i - 1] && ma5[i] < ma10[i]) marks[i] |= 1 << MK_MA_DEAD;
            }
        }

        // RSI：超卖区上穿 30 且收阳 → 反弹；超买区下穿 70 且收阴 → 回落
        if ((enabled & ((1 << MK_BOLL_BREAK) | (1 << MK_BOLL_DROP))) != 0) {
            Indicators.Boll boll = Indicators.boll(closes, 20, 2f);
            for (int i = 1; i < n; i++) {
                if (Float.isNaN(boll.upper[i - 1]) || Float.isNaN(boll.upper[i])) continue;
                if (closes[i - 1] <= boll.upper[i - 1] && closes[i] > boll.upper[i]) marks[i] |= 1 << MK_BOLL_BREAK;
                else if (closes[i - 1] >= boll.lower[i - 1] && closes[i] < boll.lower[i]) marks[i] |= 1 << MK_BOLL_DROP;
            }
        }

        // CCI：上穿 100 / 下穿 -100
        if ((enabled & ((1 << MK_CCI_HIGH) | (1 << MK_CCI_LOW))) != 0) {
            float[] cci = Indicators.cci(highs, lows, closes, 14);
            for (int i = 1; i < n; i++) {
                if (Float.isNaN(cci[i - 1]) || Float.isNaN(cci[i])) continue;
                if (cci[i - 1] <= 100f && cci[i] > 100f) marks[i] |= 1 << MK_CCI_HIGH;
                else if (cci[i - 1] >= -100f && cci[i] < -100f) marks[i] |= 1 << MK_CCI_LOW;
            }
        }

        // 放量：量比 20 日均量放大且突破近 5 根高低点
        if ((enabled & ((1 << MK_VOL_UP) | (1 << MK_VOL_DOWN))) != 0) {
            float[] volumes = Indicators.volumes(data);
            float[] avgVol = Indicators.sma(volumes, 20);
            for (int i = 20; i < n; i++) {
                if (Float.isNaN(avgVol[i - 1]) || avgVol[i - 1] <= 0f) continue;
                if (volumes[i] <= avgVol[i - 1] * 1.8f) continue;
                float prevHigh = Float.NEGATIVE_INFINITY;
                float prevLow = Float.POSITIVE_INFINITY;
                for (int m = Math.max(0, i - 5); m < i; m++) {
                    prevHigh = Math.max(prevHigh, highs[m]);
                    prevLow = Math.min(prevLow, lows[m]);
                }
                Quote q = data.get(i);
                if (q.close > prevHigh && q.close > q.open) marks[i] |= 1 << MK_VOL_UP;
                else if (q.close < prevLow && q.close < q.open) marks[i] |= 1 << MK_VOL_DOWN;
            }
        }

        // 早晨/黄昏之星：长实体 + 小星线 + 反向长实体，第三根收盘进入第一根实体
        if ((enabled & ((1 << MK_STAR_BUY) | (1 << MK_STAR_SELL))) != 0) {
            for (int i = 2; i < n; i++) {
                Quote a = data.get(i - 2);
                Quote b = data.get(i - 1);
                Quote c = data.get(i);
                float body1 = Math.abs(a.open - a.close);
                float body2 = Math.abs(b.open - b.close);
                float body3 = Math.abs(c.open - c.close);
                if (body1 <= 0f || body2 > body1 * 0.35f) continue;
                float mid = (a.open + a.close) / 2f;
                if (a.close < a.open && body3 >= body1 * 0.8f && c.close > c.open && c.close > mid) {
                    marks[i] |= 1 << MK_STAR_BUY;
                } else if (a.open < a.close && body3 >= body1 * 0.8f && c.close < c.open && c.close < mid) {
                    marks[i] |= 1 << MK_STAR_SELL;
                }
            }
        }

        // 均线排列：只在刚进入多头/空头排列时标一次，避免连续每天打标
        if ((enabled & ((1 << MK_MA_BULL_ALIGN) | (1 << MK_MA_BEAR_ALIGN))) != 0) {
            float[] ma5 = Indicators.sma(closes, 5);
            float[] ma10 = Indicators.sma(closes, 10);
            float[] ma20 = Indicators.sma(closes, 20);
            for (int i = 20; i < n; i++) {
                if (Float.isNaN(ma5[i]) || Float.isNaN(ma10[i]) || Float.isNaN(ma20[i])
                        || Float.isNaN(ma5[i - 1]) || Float.isNaN(ma10[i - 1]) || Float.isNaN(ma20[i - 1])) continue;
                boolean bull = ma5[i] > ma10[i] && ma10[i] > ma20[i] && ma5[i] > ma5[i - 1];
                boolean bear = ma5[i] < ma10[i] && ma10[i] < ma20[i] && ma5[i] < ma5[i - 1];
                if (bull && !(ma5[i - 1] > ma10[i - 1] && ma10[i - 1] > ma20[i - 1])) {
                    marks[i] |= 1 << MK_MA_BULL_ALIGN;
                } else if (bear && !(ma5[i - 1] < ma10[i - 1] && ma10[i - 1] < ma20[i - 1])) {
                    marks[i] |= 1 << MK_MA_BEAR_ALIGN;
                }
            }
        }
        return marks;
    }

    private static float minRange(float[] values, int from, int to) {
        float min = Float.POSITIVE_INFINITY;
        for (int i = Math.max(0, from); i <= to; i++) {
            if (!Float.isNaN(values[i])) min = Math.min(min, values[i]);
        }
        return min;
    }

    private static float maxRange(float[] values, int from, int to) {
        float max = Float.NEGATIVE_INFINITY;
        for (int i = Math.max(0, from); i <= to; i++) {
            if (!Float.isNaN(values[i])) max = Math.max(max, values[i]);
        }
        return max;
    }
}
