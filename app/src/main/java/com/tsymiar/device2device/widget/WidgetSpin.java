package com.tsymiar.device2device.widget;

import android.appwidget.AppWidgetManager;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.RemoteViews;

import com.tsymiar.device2device.R;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 点「刷新」时的等待动画：图标换成与 ChatBox「思考中…」同一个路子的 indeterminate
 * ProgressBar，由系统自己转，不逐帧推角度。
 * 点「刷新」时的等待动画：图标换成 indeterminate ProgressBar，由系统自己转。
 *
 * 部件视图位于启动器进程内，无法直接对其 View 使用动画；这里改用 setViewVisibility
 * 在两个视图之间切换。数据回灌时会整张重画，两个视图回到 XML 默认（图标可见、转圈隐藏），
 * 所以动画中途被真实刷新打断也无害。
 * 部件视图位于启动器进程内，无法直接对其 View 使用动画；这里用 setViewVisibility 切换。
 * 每轮转圈带一个 token：连续刷新时旧轮次的「收起」回调不会关掉新轮次的转圈；
 * 部件被删除后 partiallyUpdate 抛异常直接吞掉，不影响刷新主流程。
 */
final class WidgetSpin {
    /** 转圈露出多久：取数回来整张重画会把它收掉，这里只是取数迟迟不回来时的兜底 */
    private static final long SPIN_MS = 3000;

    private static final Map<Integer, Long> sTokens = new ConcurrentHashMap<>();

    private WidgetSpin() {
    }

    static void spin(Context context, AppWidgetManager manager, int widgetId, int layoutId) {
        Long previous = sTokens.get(widgetId);
        long token = (previous == null ? 0L : previous) + 1L;
        sTokens.put(widgetId, token);
        Handler handler = new Handler(Looper.getMainLooper());
        handler.post(() -> setSpinning(context, manager, widgetId, layoutId, true, token));
        handler.postDelayed(() -> setSpinning(context, manager, widgetId, layoutId, false, token),
                SPIN_MS);
    }

    private static void setSpinning(Context context, AppWidgetManager manager, int widgetId,
                                    int layoutId, boolean spinning, long token) {
        Long current = sTokens.get(widgetId);
        if (current == null || current.longValue() != token) return;
        try {
            RemoteViews rv = new RemoteViews(context.getPackageName(), layoutId);
            rv.setViewVisibility(R.id.widget_refresh, spinning ? View.GONE : View.VISIBLE);
            rv.setViewVisibility(R.id.widget_refresh_spin, spinning ? View.VISIBLE : View.GONE);
            manager.partiallyUpdateAppWidget(widgetId, rv);
        } catch (Throwable ignored) {
        }
    }
}
