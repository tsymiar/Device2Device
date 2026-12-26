package com.tsymiar.device2device.view;

import android.content.Context;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.core.widget.NestedScrollView;

public class FileMsgPageScrollView extends NestedScrollView {
    private boolean blockScroll;

    public FileMsgPageScrollView(@NonNull Context context) {
        super(context);
    }

    public FileMsgPageScrollView(@NonNull Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    public void setBlockScroll(boolean block) {
        blockScroll = block;
        if (block) {
            requestDisallowInterceptTouchEvent(true);
        }
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent ev) {
        return blockScroll && ev.getActionMasked() != MotionEvent.ACTION_DOWN
                ? false : super.onInterceptTouchEvent(ev);
    }

    @Override
    public void onNestedPreScroll(@NonNull View target, int dx, int dy,
                                  @NonNull int[] consumed, int type) {
        if (blockScroll) return;
        super.onNestedPreScroll(target, dx, dy, consumed, type);
    }

    @Override
    public void onNestedScroll(@NonNull View target, int dxConsumed, int dyConsumed,
                               int dxUnconsumed, int dyUnconsumed, int type) {
        if (blockScroll) return;
        super.onNestedScroll(target, dxConsumed, dyConsumed, dxUnconsumed, dyUnconsumed, type);
    }

    @Override
    public boolean onNestedPreFling(@NonNull View target, float velocityX, float velocityY) {
        return !blockScroll && super.onNestedPreFling(target, velocityX, velocityY);
    }
}
