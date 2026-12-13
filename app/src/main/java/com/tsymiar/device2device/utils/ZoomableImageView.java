package com.tsymiar.device2device.utils;

import android.content.Context;
import android.graphics.Matrix;
import android.graphics.drawable.Drawable;
import android.util.AttributeSet;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.widget.ImageView;

/**
 * 支持缩放/平移的图片控件，用于聊天图片预览。
 *
 * - 双指捏合缩放（以捏合中心为焦点）
 * - 双击在 1x 与 {@link #MAX_SCALE} 间切换（以点击点为焦点）
 * - 放大后单指拖动平移，且限制图片不会整体拖出屏幕
 * - 未放大时把单击交给外部（点一下关闭预览）；放大后吃掉单击避免误关
 *
 * 用 Matrix 直接操纵图片变换，不走 ImageView 的 ScaleType，所以 scaleType 固定为 MATRIX。
 */
public class ZoomableImageView extends ImageView {
    private static final float MIN_SCALE = 1f;
    private static final float MAX_SCALE = 4f;
    private static final float DOUBLE_TAP_SCALE = 2.5f;

    private final Matrix mMatrix = new Matrix();
    private final float[] mMatrixValues = new float[9];

    private ScaleGestureDetector mScaleDetector;
    private GestureDetector mGestureDetector;

    private float mLastX;
    private float mLastY;
    private boolean mIsDragging;
    /** 外部单击监听：未缩放时点击回调（用于关闭预览） */
    private OnClickListener mTapCloser;

    public ZoomableImageView(Context context) {
        super(context);
        init(context);
    }

    public ZoomableImageView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init(context);
    }

    private void init(Context context) {
        setScaleType(ScaleType.MATRIX);
        mScaleDetector = new ScaleGestureDetector(context,
                new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    @Override
                    public boolean onScale(ScaleGestureDetector detector) {
                        float factor = detector.getScaleFactor();
                        scaleAt(factor, detector.getFocusX(), detector.getFocusY());
                        return true;
                    }
                });
        mGestureDetector = new GestureDetector(context,
                new GestureDetector.SimpleOnGestureListener() {
                    @Override
                    public boolean onDoubleTap(MotionEvent e) {
                        if (getScale() < MIN_SCALE + 0.01f) {
                            scaleAt(DOUBLE_TAP_SCALE, e.getX(), e.getY());
                        } else {
                            reset();
                        }
                        return true;
                    }

                    @Override
                    public boolean onSingleTapConfirmed(MotionEvent e) {
                        // 放大状态下单击不当作“关闭”，避免平移时误触
                        if (mTapCloser != null && getScale() <= MIN_SCALE + 0.01f) {
                            mTapCloser.onClick(ZoomableImageView.this);
                        }
                        return true;
                    }
                });
    }

    /** 外部注入“未缩放时点击”的回调 */
    public void setTapCloser(OnClickListener closer) {
        mTapCloser = closer;
    }

    @Override
    public void setImageDrawable(Drawable drawable) {
        super.setImageDrawable(drawable);
        // 图片就绪后重新居中（drawable 尺寸此时才确定）
        post(this::reset);
    }

    /** 是否处于放大状态（供外部判断是否拦截返回/点击） */
    public boolean isZoomed() {
        return getScale() > MIN_SCALE + 0.01f;
    }

    /** 复位到 1x 并居中 */
    public void reset() {
        mMatrix.reset();
        centerAndFit();
        setImageMatrix(mMatrix);
    }

    private void centerAndFit() {
        Drawable d = getDrawable();
        if (d == null) return;
        int dw = d.getIntrinsicWidth();
        int dh = d.getIntrinsicHeight();
        if (dw <= 0 || dh <= 0 || getWidth() <= 0 || getHeight() <= 0) return;

        // 1x 时把整张图放进视图（居中 + 必要时缩小），和 FIT_CENTER 效果一致
        float scale = Math.min((float) getWidth() / dw, (float) getHeight() / dh);
        if (scale > 1f) scale = 1f;   // 小图不放大，保持原始尺寸
        mMatrix.setScale(scale, scale);
        float dx = (getWidth() - dw * scale) / 2f;
        float dy = (getHeight() - dh * scale) / 2f;
        mMatrix.postTranslate(dx, dy);
    }

    /** 以 (px,py) 为锚点缩放：缩放后该点对应的图片内容位置保持不变 */
    private void scaleAt(float factor, float px, float py) {
        float old = getScale();
        float target = clampScale(old * factor);
        factor = target / old;   // 夹到允许区间后再算实际比例
        if (Math.abs(factor - 1f) < 0.001f) return;
        mMatrix.postScale(factor, factor, px, py);
        constrainTranslation();
        setImageMatrix(mMatrix);
    }

    private float clampScale(float scale) {
        if (scale < MIN_SCALE) return MIN_SCALE;
        if (scale > MAX_SCALE) return MAX_SCALE;
        return scale;
    }

    private float getScale() {
        mMatrix.getValues(mMatrixValues);
        return mMatrixValues[Matrix.MSCALE_X];
    }

    /** 限制平移：图片始终至少有一部分留在视图内，1x 时不能拖动 */
    private void constrainTranslation() {
        Drawable d = getDrawable();
        if (d == null) return;
        int dw = d.getIntrinsicWidth();
        int dh = d.getIntrinsicHeight();
        float scale = getScale();
        float imgW = dw * scale;
        float imgH = dh * scale;
        float viewW = getWidth();
        float viewH = getHeight();

        mMatrix.getValues(mMatrixValues);
        float tx = mMatrixValues[Matrix.MTRANS_X];
        float ty = mMatrixValues[Matrix.MTRANS_Y];

        if (imgW <= viewW) {
            // 图片比视图窄：水平居中，不许左右拖
            mMatrixValues[Matrix.MTRANS_X] = (viewW - imgW) / 2f;
        } else {
            float minX = viewW - imgW;
            mMatrixValues[Matrix.MTRANS_X] = clamp(tx, minX, 0f);
        }
        if (imgH <= viewH) {
            mMatrixValues[Matrix.MTRANS_Y] = (viewH - imgH) / 2f;
        } else {
            float minY = viewH - imgH;
            mMatrixValues[Matrix.MTRANS_Y] = clamp(ty, minY, 0f);
        }
        mMatrix.setValues(mMatrixValues);
    }

    private static float clamp(float v, float lo, float hi) {
        if (v < lo) return lo;
        if (v > hi) return hi;
        return v;
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        mScaleDetector.onTouchEvent(event);
        mGestureDetector.onTouchEvent(event);

        int action = event.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                mLastX = event.getX();
                mLastY = event.getY();
                mIsDragging = false;
                break;
            case MotionEvent.ACTION_MOVE:
                // 双指缩放中不平移，避免和捏合打架
                if (mScaleDetector.isInProgress()) break;
                if (isZoomed()) {
                    float dx = event.getX() - mLastX;
                    float dy = event.getY() - mLastY;
                    mMatrix.postTranslate(dx, dy);
                    constrainTranslation();
                    setImageMatrix(mMatrix);
                    mIsDragging = true;
                }
                mLastX = event.getX();
                mLastY = event.getY();
                break;
            case MotionEvent.ACTION_UP:
                // 拖动过就不触发单击关闭（onSingleTapConfirmed 本就不会在拖动后回调，这里兜底）
                if (mIsDragging) mIsDragging = false;
                break;
            default:
                break;
        }
        return true;
    }
}
