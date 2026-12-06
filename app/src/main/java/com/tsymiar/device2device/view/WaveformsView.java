/*
 * Copyright (C) 2008 Google Inc. Licensed under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with the
 * License. You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0 Unless required by applicable law
 * or agreed to in writing, software distributed under the License is
 * distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the specific language
 * governing permissions and limitations under the License.
 */

package com.tsymiar.device2device.view;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;

import androidx.core.content.ContextCompat;

import com.tsymiar.device2device.R;
import com.tsymiar.device2device.utils.SoundRecord;

import java.nio.ShortBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Locale;

/**
 * 文件波形视图。
 *
 * 数据来源不是按帧平滑过的 frameGains，而是解码后的原始采样：加载时建一套
 * min/max 包络金字塔（块大小 32、128、512……），绘制时每个屏幕像素列取
 * 覆盖采样的 min/max 画竖线 —— 缩小不漏峰值、放大能看到真实采样细节。
 *
 * 交互：单指左右拖动平移；双指捏合连续缩放；双击放大；长按后左右拖动框选区域，
 * 松手放大到该区域。
 */
public class WaveformsView extends View {
    // Colors
    /** 波形缩放变化时通知外部同步时基/幅度标签 */
    public interface OnViewChangeListener {
        void onZoomChanged(float amplitudeZoom, float timebaseZoom);
    }

    /** 单击波形区域跳转播放位置 */
    public interface OnSeekListener {
        void onSeek(int msecs);
    }

    private OnViewChangeListener mViewChangeListener;
    private OnSeekListener mSeekListener;

    private final Paint mSelectedLinePaint;
    private final Paint mUnselectedLinePaint;
    private final Paint mTimeValuePaint;
    private final Paint circlePaint;
    private final Paint mCenterLinePaint;
    private final Paint mBorderLinePaint;
    private final Paint mRegionFillPaint;
    private final Paint mRegionBorderPaint;
    /** 处理后预览叠层 */
    private final Paint mPreviewPaint;
    /** 播放指示线：固定 1 像素，不随缩放变粗 */
    private final Paint mPlayLinePaint;
    /** 长按浮动提示 */
    private final Paint mTooltipBgPaint;
    private final Paint mTooltipTextPaint;
    private boolean mTooltipVisible;
    private float mTooltipX;
    private float mTooltipY;
    private int mTooltipMs;
    private int mTooltipLo;
    private int mTooltipHi;
    private int mLineOffset;
    private int mPlayFinish;

    private SoundRecord mSoundRecord;
    private int[] mLenByZoomLevel;
    private double[] mZoomFactorByZoomLevel;
    private int mZoomLevel;
    private int mNumZoomLevels;
    private int mSampleRate;
    private int mSamplesPerFrame;
    private int mOffset;
    private int mSelectionStart;
    private int mSelectionEnd;
    /** 播放位置（毫秒），-1 表示无播放指示线 */
    private float mPlaybackMs = -1f;
    private boolean mInitialized;
    private float mDensity;
    private int state = 0;

    /** 连续缩放倍率：1 = 整条波形刚好铺满一屏；双指捏合逐帧更新，画面跟手 */
    private float mZoomFactor = 1f;
    private static final float MIN_ZOOM = 0.25f;
    /** 硬上限只兜底；实际上限按采样点密度动态算，避免放大到无意义的虚空 */
    private static final float HARD_MAX_ZOOM = 65536f;
    private float mMaxZoom = HARD_MAX_ZOOM;
    private final ScaleGestureDetector mScaleDetector;
    private final GestureDetector mGestureDetector;

    /** 原始采样（只读副本）与 min/max 包络金字塔 */
    private ShortBuffer mRawSamples;
    private int mNumSamples;
    private int mChannels = 1;
    private int mEnvMaxAbs = 1;
    private final ArrayList<short[]> mEnvMin = new ArrayList<>();
    private final ArrayList<short[]> mEnvMax = new ArrayList<>();
    private int[] mEnvBlocks = new int[0];

    /** 显示增益：和文件卡片的音量/增益滑杆联动，直接改变波形高度 */
    private float mDisplayGain = 1f;
    /** 幅度缩放：由缩放条的 +/- 控制，与播放音量滑杆互不干扰 */
    private float mDisplayZoom = 1f;

    /** 单指平移 / 长按框选 */
    private float mLastTouchX = -1f;
    /** 平移不足一帧的位移留到下一次事件，避免整数截断导致拖动一顿一顿 */
    private float mPanRemainder;
    private boolean mRegionSelecting;
    private int mRegionStartX;
    private int mRegionEndX;
    /** 框选开始时锁定变换，拖动过程中按同一坐标系换算帧，避免边放大边漂移 */
    private float mRegionBasePxf;
    private int mRegionBaseOffset;
    private int mRegionAnchorFrame;

    /** 处理后预览：包络按时间区间映射到当前视口 */
    private short[] mPreviewMin = new short[0];
    private short[] mPreviewMax = new short[0];
    private int mPreviewStartMs;
    private int mPreviewEndMs;
    private float mPreviewStartFrame;
    private float mPreviewEndFrame;
    private short[] mPreviewPcm = new short[0];
    private int mPreviewPcmStartSample;
    private int mPreviewPcmChannels;

    /** 批量绘制波形线的顶点缓冲（{@code x0,y0,x1,y1} × N），避免逐像素 drawLine */
    private float[] mLines = new float[0];
    private float[] mSelectedLines = new float[0];
    private float[] mPreviewLines = new float[0];

    public int getPlayFinish() {
        return mPlayFinish;
    }

    public void setPlayFinish(int playFinish) {
        this.mPlayFinish = playFinish;
    }

    public int getState() {
        return state;
    }

    public void setState(int state) {
        this.state = state;
    }

    public int getLineOffset() {
        return mLineOffset;
    }

    public void setLineOffset(int lineOffset) {
        this.mLineOffset = lineOffset;
    }

    public WaveformsView(Context context, AttributeSet attrs) {
        super(context, attrs);
        setFocusable(false);

        circlePaint = new Paint();
        circlePaint.setColor(Color.rgb(246, 131, 126));
        circlePaint.setAntiAlias(true);
        mPlayLinePaint = new Paint();
        mPlayLinePaint.setColor(Color.rgb(246, 131, 126));
        mPlayLinePaint.setStrokeWidth(1f);
        int waveColor = ContextCompat.getColor(getContext(), R.color.wave_accent);
        mSelectedLinePaint = new Paint();
        mSelectedLinePaint.setAntiAlias(false);
        mSelectedLinePaint.setColor(waveColor);
        mUnselectedLinePaint = new Paint();
        mUnselectedLinePaint.setAntiAlias(false);
        mUnselectedLinePaint.setColor(waveColor);
        mCenterLinePaint = new Paint();
        mCenterLinePaint.setColor(waveColor);
        mBorderLinePaint = new Paint();
        mBorderLinePaint.setColor(Color.rgb(169, 169, 169));
        mPreviewPaint = new Paint();
        mPreviewPaint.setAntiAlias(false);
        mPreviewPaint.setColor(ContextCompat.getColor(getContext(), R.color.wave_preview));
        mPreviewPaint.setStrokeWidth(0f);
        mTimeValuePaint = new Paint();
        mTimeValuePaint.setTextSize(12);
        mTimeValuePaint.setAntiAlias(true);
        mTimeValuePaint.setColor(ContextCompat.getColor(getContext(), R.color.time_value));
        mTimeValuePaint.setShadowLayer(2, 1, 1,
                ContextCompat.getColor(getContext(), R.color.time_value_shadow));
        mTooltipBgPaint = new Paint();
        mTooltipBgPaint.setColor(Color.argb(224, 48, 48, 48));
        mTooltipTextPaint = new Paint(mTimeValuePaint);
        mTooltipTextPaint.setColor(Color.WHITE);
        mTooltipTextPaint.setShadowLayer(0, 0, 0, 0);
        mRegionFillPaint = new Paint();
        mRegionFillPaint.setColor(Color.argb(56,
                Color.red(waveColor), Color.green(waveColor), Color.blue(waveColor)));
        mRegionFillPaint.setStyle(Paint.Style.FILL);
        mRegionBorderPaint = new Paint();
        mRegionBorderPaint.setColor(waveColor);
        mRegionBorderPaint.setStrokeWidth(1.5f);
        mRegionBorderPaint.setPathEffect(new DashPathEffect(new float[]{4f, 3f}, 0f));

        mSoundRecord = null;
        mLenByZoomLevel = null;
        mOffset = 0;
        mPlaybackMs = -1f;
        mTooltipVisible = false;
        mDensity = 1.0f;
        mInitialized = false;

        mScaleDetector = new ScaleGestureDetector(context,
                new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    @Override
                        // 捏合焦点锁在两指中心，画面实时跟手
                    public boolean onScale(ScaleGestureDetector detector) {
                        setZoomFactor(mZoomFactor * detector.getScaleFactor(),
                                detector.getFocusX());
                        return true;
                    }
                });
        mGestureDetector = new GestureDetector(context,
                new GestureDetector.SimpleOnGestureListener() {
                    @Override
                    public void onLongPress(MotionEvent e) {
                        mRegionSelecting = true;
                        mRegionStartX = mRegionEndX = (int) e.getX();
                        mRegionBasePxf = Math.max(0.0001f, pixelsPerFrame());
                        mRegionBaseOffset = mOffset;
                        mRegionAnchorFrame = Math.round(mOffset + e.getX() / mRegionBasePxf);
                        mSelectionStart = mSelectionEnd = mRegionAnchorFrame;
                        showTooltip(e.getX(), e.getY());
                        notifyZoomChanged();
                        invalidate();
                    }

                    @Override
                    public boolean onSingleTapConfirmed(MotionEvent e) {
                        if (mSoundRecord == null || mSeekListener == null) return false;
                        int msecs = pixelsToAbsoluteMillisecs((int) e.getX());
                        mSeekListener.onSeek(Math.max(0, msecs));
                        return true;
                    }

                    @Override
                        // 双击就地放大一档
                    public boolean onDoubleTap(MotionEvent e) {
                        setZoomFactor(mZoomFactor * 2f, e.getX());
                        return true;
                    }
                });
    }

    public boolean hasSoundFile() {
        return mSoundRecord != null;
    }

    public void setSoundFile(SoundRecord soundRecord) {
        mSoundRecord = soundRecord;
        mSampleRate = mSoundRecord.getSampleRate();
        mSamplesPerFrame = mSoundRecord.getSamplesPerFrame();
        computeZoomBase();
        buildEnvelope();
        // 换文件时从"整条铺满一屏"开始，别把上一首的缩放/偏移带过来
        updateMaxZoom();
        mZoomFactor = 1f;
        mDisplayZoom = 1f;
        mOffset = 0;
        mRegionSelecting = false;
        hideTooltip();
        mSelectionStart = mSelectionEnd = 0;
        mPreviewMin = new short[0];
        mPreviewMax = new short[0];
        notifyZoomChanged();
    }

    public boolean isInitialized() {
        return mInitialized;
    }

    public int getZoomLevel() {
        return mZoomLevel;
    }

    /** level 0..4 映射到连续倍率 2×/1×/0.5×/0.25×/0.125×（兼容外部按级设置的调用） */
    public void setZoomLevel(int zoomLevel) {
        setZoomFactor((float) Math.pow(2, 1 - zoomLevel), getMeasuredWidth() / 2f);
    }

    public float getZoomFactor() {
        return mZoomFactor;
    }

    public float getDisplayZoom() {
        return mDisplayZoom;
    }

    public void setOnViewChangeListener(OnViewChangeListener listener) {
        mViewChangeListener = listener;
    }

    public void setOnSeekListener(OnSeekListener listener) {
        mSeekListener = listener;
    }

    private void notifyZoomChanged() {
        if (mViewChangeListener != null) {
            mViewChangeListener.onZoomChanged(mDisplayZoom, mZoomFactor);
        }
    }

    public void zoomAmplitudeIn() {
        mDisplayZoom = Math.min(20f, mDisplayZoom * 1.5f);
        notifyZoomChanged();
        invalidate();
    }

    public void zoomAmplitudeOut() {
        mDisplayZoom = Math.max(0.5f, mDisplayZoom / 1.5f);
        notifyZoomChanged();
        invalidate();
    }

    public boolean canZoomIn() {
        return mZoomFactor < mMaxZoom;
    }

    public boolean canZoomOut() {
        return mZoomFactor > MIN_ZOOM;
    }

    public void zoomIn() {
        setZoomFactor(mZoomFactor * 2f, getMeasuredWidth() / 2f);
    }

    public void zoomOut() {
        setZoomFactor(mZoomFactor / 2f, getMeasuredWidth() / 2f);
    }

    /** 一键全览：整条波形铺满一屏，并回到起点 */
    public void fitToView() {
        mZoomFactor = 1f;
        mOffset = 0;
        clampOffset();
        notifyZoomChanged();
        invalidate();
    }

    /** 连续设置缩放倍率，并把 (focusX, 焦点帧) 保持在原来的屏幕位置 */
    private void setZoomFactor(float target, float focusX) {
        target = Math.max(MIN_ZOOM, Math.min(mMaxZoom, target));
        if (Math.abs(target - mZoomFactor) < 0.0005f) return;
        float oldPxf = pixelsPerFrame();
        float focusFrame = mOffset + focusX / oldPxf;
        mZoomFactor = target;
        float newPxf = pixelsPerFrame();
        if (oldPxf > 0 && newPxf > 0) {
            mOffset = Math.round(focusFrame - focusX / newPxf);
            clampOffset();
        }
        notifyZoomChanged();
        invalidate();
    }

    /** 让 [startFrame, endFrame] 尽量铺满当前视口，并同步选区与缩放标签 */
    private void fitFrames(int startFrame, int endFrame) {
        if (mSoundRecord == null || endFrame <= startFrame) return;
        int span = endFrame - startFrame;
        float target = (float) Math.max(1, maxPos()) / span * 0.95f;
        mZoomFactor = Math.max(MIN_ZOOM, Math.min(mMaxZoom, target));
        int visible = visibleFrames();
        mOffset = Math.round(startFrame - Math.max(0, visible - span) / 2f);
        clampOffset();
        mSelectionStart = startFrame;
        mSelectionEnd = endFrame;
        notifyZoomChanged();
        invalidate();
    }

    /** 把屏幕 [x0, x1] 这段区域放大到整屏显示 */
    private void zoomToRegion(int x0, int x1) {
        if (x1 - x0 < 12) return;
        float pxf = pixelsPerFrame();
        fitFrames(Math.round(mOffset + x0 / pxf), Math.round(mOffset + x1 / pxf));
    }

    /** 每帧占多少像素：level-1 整条铺满一屏为基准，再乘用户缩放倍率 */
    private float pixelsPerFrame() {
        if (mLenByZoomLevel == null || mLenByZoomLevel.length < 2) return 1f;
        int normal = Math.max(1, mLenByZoomLevel[1]);
        return (float) getMeasuredWidth() / normal * mZoomFactor;
    }

    /** 当前倍率下一屏能显示的帧数 */
    private int visibleFrames() {
        return Math.max(1, (int) (getMeasuredWidth() / pixelsPerFrame()));
    }

    /** 偏移量约束在有效范围内：最多滚到"最后一屏"，最小 0 */
    private void clampOffset() {
        if (mLenByZoomLevel == null) return;
        int maxOffset = Math.max(0, maxPos() - visibleFrames());
        if (mOffset > maxOffset) mOffset = maxOffset;
        if (mOffset < 0) mOffset = 0;
    }

    public int maxPos() {
        return mLenByZoomLevel[mZoomLevel];
    }

    public int secondsToFrames(double seconds) {
        return (int) (1.0 * seconds * mSampleRate / mSamplesPerFrame + 0.5);
    }

    /** 时间→像素：沿用当前连续缩放倍率，和绘制用的 pixelsPerFrame() 保持一致 */
    public int secondsToPixels(double seconds) {
        double frames = seconds * mSampleRate / Math.max(1, mSamplesPerFrame);
        return (int) (frames * pixelsPerFrame() + 0.5);
    }

    public double pixelsToSeconds(int pixels) {
        double frames = pixels / Math.max(0.0001f, pixelsPerFrame());
        return frames * mSamplesPerFrame / Math.max(1, mSampleRate);
    }

    public int millisecsToPixels(int msecs) {
        return secondsToPixels(msecs / 1000.0);
    }

    public int pixelsToMillisecs(int pixels) {
        return (int) (pixelsToSeconds(pixels) * 1000 + 0.5);
    }

    public int pixelsToAbsoluteMillisecs(int pixels) {
        double frames = mOffset + pixels / Math.max(0.0001f, pixelsPerFrame());
        return (int) (frames * mSamplesPerFrame * 1000.0 / Math.max(1, mSampleRate) + 0.5);
    }

    public int pixelsToMillisecsTotal() {
        return (int) (mSoundRecord.getNumFramesFloat() * 1000.0 * mSamplesPerFrame / mSampleRate + 0.5);
    }

    /** 当前视口对应的绝对毫秒范围，至少保证 20ms 有效跨度 */
    public int[] getVisibleRangeMs() {
        int total = pixelsToMillisecsTotal();
        int width = getMeasuredWidth() > 0 ? getMeasuredWidth() : getWidth();
        int start = Math.max(0, Math.min(pixelsToAbsoluteMillisecs(0), total));
        int end = Math.max(start, Math.min(pixelsToAbsoluteMillisecs(width), total));
        if (end - start < 20) {
            int center = (start + end) / 2;
            start = Math.max(0, center - 10);
            end = Math.min(total, start + 20);
            if (end <= start) {
                start = 0;
                end = total;
            }
        }
        return new int[]{start, end};
    }

    /** 把指定时间移到当前视口中央；进度条拖动时用它改变波形显示范围。 */
    public void centerOnMillis(int msecs) {
        if (mSoundRecord == null || mSampleRate <= 0 || mSamplesPerFrame <= 0) return;
        int frame = secondsToFrames(msecs / 1000.0);
        mOffset = frame - visibleFrames() / 2;
        clampOffset();
        notifyZoomChanged();
        invalidate();
    }

    public void setParameters(int start, int end, int offset) {
        mSelectionStart = start;
        mSelectionEnd = end;
        mOffset = offset;
    }

    public int getStart() {
        return mSelectionStart;
    }

    public int getEnd() {
        return mSelectionEnd;
    }

    public int getOffset() {
        return mOffset;
    }

    /** 在主波形上叠加另一颜色的处理后包络，[startMs,endMs] 对应包络数组覆盖的时间范围 */
    public void setPreviewEnvelope(short[] min, short[] max, int startMs, int endMs) {
        mPreviewMin = min;
        mPreviewMax = max;
        mPreviewStartMs = startMs;
        mPreviewEndMs = endMs;
        double framesPerMs = mSampleRate / (1000.0 * Math.max(1, mSamplesPerFrame));
        mPreviewStartFrame = (float) (startMs * framesPerMs);
        mPreviewEndFrame = (float) (endMs * framesPerMs);
        invalidate();
    }

    public void setPreviewPcm(short[] pcm, int startSample, int channels) {
        mPreviewPcm = pcm;
        mPreviewPcmStartSample = startSample;
        mPreviewPcmChannels = Math.max(1, channels);
        invalidate();
    }

    public void clearPreviewEnvelope() {
        mPreviewMin = new short[0];
        mPreviewMax = new short[0];
        mPreviewStartFrame = 0f;
        mPreviewEndFrame = 0f;
        mPreviewPcm = new short[0];
        invalidate();
    }

    /** 设置播放位置（毫秒），-1 清除播放指示线 */
    public void setPlayback(float msecs) {
        mPlaybackMs = msecs;
        invalidate();
    }

    /** 波形显示增益（0.1× ~ 3×），与文件卡片的音量滑杆联动 */
    public void setDisplayGain(float gain) {
        mDisplayGain = Math.max(0.1f, Math.min(3f, gain));
        invalidate();
    }

    public void recomputeHeights(float density) {
        mDensity = density;
        mTimeValuePaint.setTextSize((int) (12 * density));
        mTooltipTextPaint.setTextSize((int) (12 * density));
        invalidate();
    }
    // ---------- 交互 ----------

    /** 长按/框选拖动时更新浮动提示：触点对应的绝对时间与采样幅度范围 */
    private void showTooltip(float x, float y) {
        if (mSoundRecord == null || mSampleRate <= 0 || mSamplesPerFrame <= 0) return;
        mTooltipVisible = true;
        mTooltipX = x;
        mTooltipY = y;
        int px = Math.max(0, Math.min(getMeasuredWidth() - 1, (int) x));
        float pxf = Math.max(0.0001f, pixelsPerFrame());
        int limit = Math.min(mNumSamples, mSoundRecord.getNumSamples());
        float pxPerSample = pxf / Math.max(1, mSamplesPerFrame);
        int s0;
        int s1;
        if (pxPerSample >= 1.5f && mRawSamples != null) {
            float samplePos = mOffset * mSamplesPerFrame + px / pxPerSample;
            s0 = Math.max(0, Math.round(samplePos));
            s1 = Math.min(limit, s0 + 1);
        } else {
            double frameStart = mOffset + px / pxf;
            s0 = Math.max(0, (int) (frameStart * mSamplesPerFrame));
            s1 = Math.min(limit, (int) Math.ceil((frameStart + 1 / pxf) * mSamplesPerFrame));
        }
        if (s1 <= s0) s1 = Math.min(limit, s0 + 1);
        int[] env = new int[2];
        envelopeOf(s0, s1, env);
        mTooltipLo = env[0];
        mTooltipHi = env[1];
        mTooltipMs = pixelsToAbsoluteMillisecs(px);
    }

    private void hideTooltip() {
        mTooltipVisible = false;
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        mScaleDetector.onTouchEvent(event);
        mGestureDetector.onTouchEvent(event);

        int action = event.getActionMasked();
        int x = (int) event.getX();
        if (mRegionSelecting) {
            if (action == MotionEvent.ACTION_MOVE) {
                mRegionEndX = x;
                int endFrame = Math.round(mRegionBaseOffset + x / mRegionBasePxf);
                mSelectionStart = Math.min(mRegionAnchorFrame, endFrame);
                mSelectionEnd = Math.max(mRegionAnchorFrame, endFrame);
                showTooltip(event.getX(), event.getY());
                notifyZoomChanged();
                invalidate();
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                if (action == MotionEvent.ACTION_UP && mSelectionEnd > mSelectionStart) {
                    fitFrames(mSelectionStart, mSelectionEnd);
                }
                mRegionSelecting = false;
                hideTooltip();
                invalidate();
            }
            mLastTouchX = -1;
            return true;
        }

        if (action == MotionEvent.ACTION_DOWN) {
            mLastTouchX = event.getX();
            mPanRemainder = 0;
            getParent().requestDisallowInterceptTouchEvent(true);
        } else if (action == MotionEvent.ACTION_MOVE) {
            if (!mScaleDetector.isInProgress() && event.getPointerCount() == 1
                // 单指拖动：用浮点 X 位移换算帧偏移，不足一帧的部分留到下次事件，
                // 放大后也不会因为每次位移 <1 帧而完全不动
                    && mLastTouchX >= 0) {
                float dx = event.getX() - mLastTouchX;
                mLastTouchX = event.getX();
                mPanRemainder -= dx / pixelsPerFrame();
                int whole = (int) mPanRemainder;
                if (whole != 0) {
                    int before = mOffset;
                    mOffset += whole;
                    mPanRemainder -= whole;
                    clampOffset();
                    if (mOffset != before + whole) mPanRemainder = 0; // 到边界了，别攒着回弹
                    notifyZoomChanged();
                    invalidate();
                }
            }
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL
                || event.getPointerCount() > 1) {
            mLastTouchX = -1;
            mPanRemainder = 0;
        }
        return true;
    }
    // ---------- 波形数据 ----------

    /** 时间/帧换算用的级别表；绘制已不再依赖分级高度数组 */
    private void computeZoomBase() {
        int numFrames = Math.max(1, mSoundRecord.getNumFrames());
        mNumZoomLevels = 5;
        mLenByZoomLevel = new int[5];
        mZoomFactorByZoomLevel = new double[5];
        mLenByZoomLevel[0] = numFrames * 2;
        mZoomFactorByZoomLevel[0] = 2.0;
        mLenByZoomLevel[1] = numFrames;
        mZoomFactorByZoomLevel[1] = 1.0;
        for (int j = 2; j < 5; j++) {
            mLenByZoomLevel[j] = Math.max(1, mLenByZoomLevel[j - 1] / 2);
            mZoomFactorByZoomLevel[j] = mZoomFactorByZoomLevel[j - 1] / 2.0;
        }
        mZoomLevel = 1;
        mInitialized = true;
    }

    /** 最大倍率控制在“一个采样点最多 2px”，再放大只会看到同样的像素块 */
    private void updateMaxZoom() {
        int width = Math.max(1, getWidth());
        int samples = Math.max(1, mNumSamples);
        mMaxZoom = Math.max(1f, Math.min(HARD_MAX_ZOOM, 2f * samples / width));
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        updateMaxZoom();
        mZoomFactor = Math.min(mZoomFactor, mMaxZoom);
        invalidate();
    }

    /**
     * 一次性从解码采样建 min/max 包络金字塔：
     * 块大小 32、128、512……每级 4 合 1，直到剩不到 512 块。
     * 绘制时按每像素覆盖的采样数选层级，只读 4 个块就得到该列的峰值范围。
     */
    private void buildEnvelope() {
        mEnvMin.clear();
        mEnvMax.clear();
        mEnvBlocks = new int[0];
        ShortBuffer src = mSoundRecord.getSamples();
        mNumSamples = mSoundRecord.getNumSamples();
        mChannels = Math.max(1, mSoundRecord.getChannels());
        mRawSamples = src != null ? src.duplicate() : null;
        if (mRawSamples == null || mNumSamples <= 0) return;

        final int base = 32;
        int len = (mNumSamples + base - 1) / base;
        short[] min = new short[len];
        short[] max = new short[len];
        int actualPeak = 1;
        for (int b = 0; b < len; b++) {
            int from = b * base;
            int to = Math.min(mNumSamples, from + base);
            int lo = Short.MAX_VALUE;
            int hi = 0;
            for (int s = from; s < to; s++) {
                int v = sampleAbs(s);
                if (v < lo) lo = v;
                if (v > hi) hi = v;
            }
            min[b] = (short) lo;
            max[b] = (short) hi;
            if (hi > actualPeak) actualPeak = hi;
        }
        short[] sortedMax = max.clone();
        Arrays.sort(sortedMax);
        int percentile = sortedMax[Math.min(sortedMax.length - 1,
                (int) (sortedMax.length * 0.98))];
        mEnvMaxAbs = Math.max(1, percentile > 0 ? percentile : actualPeak);
        mEnvMin.add(min);
        mEnvMax.add(max);

        ArrayList<Integer> blocks = new ArrayList<>();
        blocks.add(base);
        while (min.length > 512) {
            int prevLen = min.length;
            int nextLen = (prevLen + 3) / 4;
            short[] nextMin = new short[nextLen];
            short[] nextMax = new short[nextLen];
            for (int i = 0; i < nextLen; i++) {
                int lo = Short.MAX_VALUE;
                int hi = 0;
                for (int j = i * 4; j < Math.min(prevLen, i * 4 + 4); j++) {
                    if (min[j] < lo) lo = min[j];
                    if (max[j] > hi) hi = max[j];
                }
                nextMin[i] = (short) lo;
                nextMax[i] = (short) hi;
            }
            min = nextMin;
            max = nextMax;
            mEnvMin.add(min);
            mEnvMax.add(max);
            blocks.add(blocks.get(blocks.size() - 1) * 4);
        }
        mEnvBlocks = new int[blocks.size()];
        for (int i = 0; i < blocks.size(); i++) {
            mEnvBlocks[i] = blocks.get(i);
        }
    }

    /** 第 s 个采样（单声道）的绝对振幅；Short.MIN_VALUE 取绝对值要特判 */
    private int sampleAbs(int s) {
        int v = mRawSamples.get(s * mChannels) & 0xFFFF;
        if (v >= 0x8000) v = 0x10000 - v;
        return Math.min(32767, v);
    }

    /** 查询 [s0, s1) 采样的振幅范围：lo = 最小绝对值，hi = 峰值 */
    private void envelopeOf(int s0, int s1, int[] out) {
        int span = s1 - s0;
        int lo = Short.MAX_VALUE;
        int hi = 0;
        if (span <= 64 && mRawSamples != null) {
            for (int s = s0; s < s1; s++) {
                int v = sampleAbs(s);
                if (v < lo) lo = v;
                if (v > hi) hi = v;
            }
        } else if (mEnvBlocks.length > 0) {
            int level = 0;
            while (level + 1 < mEnvBlocks.length && mEnvBlocks[level + 1] <= span / 4) {
                level++;
            }
            int block = mEnvBlocks[level];
            short[] mins = mEnvMin.get(level);
            short[] maxs = mEnvMax.get(level);
            int b0 = s0 / block;
            int b1 = Math.min(mins.length - 1, (s1 - 1) / block);
            for (int b = b0; b <= b1; b++) {
                if (mins[b] < lo) lo = mins[b];
                if (maxs[b] > hi) hi = maxs[b];
            }
        }
        out[0] = lo == Short.MAX_VALUE ? 0 : lo;
        out[1] = hi;
    }

    // ---------- 绘制 ----------
    private static String formatTimeMs(int ms) {
        int value = Math.max(0, ms);
        int secs = value / 1000;
        return String.format(Locale.US, "%02d:%02d.%03d",
                secs / 60, secs % 60, value % 1000);
    }

    /** 与录音分贝卡一致的 dBFS 下限 */
    private static final double DBFS_FLOOR = -90.0;

    /** PCM 绝对振幅 → 相对满刻度增益（dBFS，0 dB 为满刻度） */
    private static String formatGainDb(int abs) {
        double db = abs <= 0 ? DBFS_FLOOR
                : Math.max(DBFS_FLOOR, 20.0 * Math.log10(abs / 32768.0));
        return String.format(Locale.US, "%.1f", db);
    }


    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int measuredWidth = getMeasuredWidth();
        int measuredHeight = getMeasuredHeight();
        int height = measuredHeight - mLineOffset;
        float ctr = measuredHeight / 2f;

        canvas.drawARGB(255, 239, 239, 239);
        canvas.drawLine(0, height * 0.5f + mLineOffset / 2, measuredWidth,
                height * 0.5f + mLineOffset / 2, mCenterLinePaint);
        canvas.drawLine(0, mLineOffset / 2, measuredWidth, mLineOffset / 2, mBorderLinePaint);
        canvas.drawLine(0, measuredHeight - mLineOffset / 2 - 1, measuredWidth,
                measuredHeight - mLineOffset / 2 - 1, mBorderLinePaint);

        if (state == 1) {
            mSoundRecord = null;
            state = 0;
        }
        if (mSoundRecord == null) return;

        int need = measuredWidth * 8;
        if (mLines.length < need) {
            mLines = new float[need];
            mSelectedLines = new float[need];
        }
        float pxf = pixelsPerFrame();
        int totalFrames = maxPos();
        int samples = Math.min(mNumSamples, mSoundRecord.getNumSamples());
        float scale = (height / 2f - 2f) / mEnvMaxAbs * mDisplayGain * mDisplayZoom;
        float pxPerSample = pxf / Math.max(1, mSamplesPerFrame);
        boolean sampleMode = pxPerSample >= 1.5f && mRawSamples != null;
        int[] env = new int[2];
        int n = 0;
        int ns = 0;
        float prevX = -1f;
        float prevY = 0f;
        int minY = mLineOffset / 2;
        int maxY = measuredHeight - minY - 1;
        for (int x = 0; x < measuredWidth; x++) {
            if (sampleMode) {
                float samplePos = mOffset * mSamplesPerFrame + x / pxPerSample;
                int s = Math.round(samplePos);
                if (s < 0 || s >= samples) continue;
                int value = mRawSamples.get(s * mChannels) & 0xFFFF;
                if (value >= 0x8000) value -= 0x10000;
                float y = ctr - value * scale;
                if (y < minY) y = minY;
                if (y > maxY) y = maxY;
                boolean selected = s / mSamplesPerFrame >= mSelectionStart
                        && s / mSamplesPerFrame < mSelectionEnd;
                float[] dst = selected ? mSelectedLines : mLines;
                int idx = selected ? ns : n;
                if (prevX >= 0) {
                    dst[idx] = prevX; dst[idx + 1] = prevY;
                    dst[idx + 2] = x;   dst[idx + 3] = y;
                    if (selected) ns = idx + 4; else n = idx + 4;
                }
                prevX = x;
                prevY = y;
                continue;
            }

            double frameStart = mOffset + x / pxf;
            if (frameStart >= totalFrames) break;
            int frame = (int) frameStart;
            int s0 = (int) (frameStart * mSamplesPerFrame);
            int s1 = Math.min(samples, (int) Math.ceil((frameStart + 1 / pxf) * mSamplesPerFrame));
            if (s0 >= s1) continue;
            envelopeOf(s0, s1, env);
            int maxH = (int) (height / 2f - 1);
            int hi = Math.min(maxH, (int) (env[1] * scale));
            int lo = Math.min(hi, (int) (env[0] * scale));
            if (hi <= 0) continue;

            boolean selected = frame >= mSelectionStart && frame < mSelectionEnd;
            float[] dst = selected ? mSelectedLines : mLines;
            // 上、下各一段：保留该像素列内的峰值范围，缩小也不丢尖峰
            int idx = selected ? ns : n;
            dst[idx] = x; dst[idx + 1] = ctr - hi; dst[idx + 2] = x; dst[idx + 3] = ctr - lo;
            dst[idx + 4] = x; dst[idx + 5] = ctr + lo; dst[idx + 6] = x; dst[idx + 7] = ctr + hi;
            if (selected) ns = idx + 8; else n = idx + 8;
        }
        if (n > 0) canvas.drawLines(mLines, 0, n, mUnselectedLinePaint);
        if (ns > 0) canvas.drawLines(mSelectedLines, 0, ns, mSelectedLinePaint);

        // 播放指示线：按帧→像素的反变换画一次。放大后一个帧可能占多个像素列，
        // 放在循环里会画出一排相邻竖线（看起来变粗）；独立绘制始终 1px，
        // 并且随 mOffset / pxf 一起移动，缩放/平移后仍对齐同一时间点。
        int pn = 0;
        if (mPreviewLines.length < need) mPreviewLines = new float[need];
        if (mPreviewPcm.length > 0 && mSamplesPerFrame > 0) {
            int prevPx = -1;
            float prevUpper = 0f;
            float prevLower = 0f;
            int previewFrames = mPreviewPcm.length / Math.max(1, mPreviewPcmChannels);
            for (int x = 0; x < measuredWidth; x++) {
                double frameStart = mOffset + x / Math.max(0.0001f, pxf);
                int s0 = (int) (frameStart * mSamplesPerFrame) - mPreviewPcmStartSample;
                int s1 = (int) Math.ceil((frameStart + 1 / pxf) * mSamplesPerFrame)
                        - mPreviewPcmStartSample;
                s0 = Math.max(0, s0);
                s1 = Math.min(previewFrames, s1);
                if (s0 >= s1) {
                    prevPx = -1;
                    continue;
                }
                int peak = 0;
                for (int s = s0; s < s1; s++) {
                    int value = mPreviewPcm[s * mPreviewPcmChannels] & 0xFFFF;
                    if (value >= 0x8000) value -= 0x10000;
                    int abs = Math.abs(value);
                    if (abs > peak) peak = abs;
                }
                float y = ctr - peak * scale;
                if (y < minY) y = minY;
                float y2 = 2 * ctr - y;
                if (y2 > maxY) y2 = maxY;
                if (prevPx >= 0) {
                    mPreviewLines[pn++] = prevPx;
                    mPreviewLines[pn++] = prevUpper;
                    mPreviewLines[pn++] = x;
                    mPreviewLines[pn++] = y;
                    mPreviewLines[pn++] = prevPx;
                    mPreviewLines[pn++] = prevLower;
                    mPreviewLines[pn++] = x;
                    mPreviewLines[pn++] = y2;
                }
                prevPx = x;
                prevUpper = y;
                prevLower = y2;
            }
            if (pn > 0) canvas.drawLines(mPreviewLines, 0, pn, mPreviewPaint);
        }
        if (pn == 0 && mPreviewMax.length > 0 && mPreviewEndFrame > mPreviewStartFrame) {
            int prevPx = -1;
            float prevUpper = 0f;
            float prevLower = 0f;
            int last = mPreviewMax.length - 1;
            for (int x = 0; x < measuredWidth; x++) {
                double frame = mOffset + x / Math.max(0.0001f, pxf);
                if (frame < mPreviewStartFrame || frame > mPreviewEndFrame) {
                    prevPx = -1;
                    continue;
                }
                float ratio = (float) ((frame - mPreviewStartFrame)
                        / (mPreviewEndFrame - mPreviewStartFrame));
                float pos = Math.max(0f, ratio * mPreviewMax.length - 0.5f);
                int base = (int) pos;
                int b0 = Math.min(last, base);
                int b1 = Math.min(last, b0 + 1);
                float t = Math.max(0f, Math.min(1f, pos - base));
                float lo = mPreviewMin[b0] + (mPreviewMin[b1] - mPreviewMin[b0]) * t;
                float hi = mPreviewMax[b0] + (mPreviewMax[b1] - mPreviewMax[b0]) * t;
                float value = Math.max(Math.abs(lo), Math.abs(hi));
                float y = ctr - value * scale;
                if (y < minY) y = minY;
                float y2 = 2 * ctr - y;
                if (y2 > maxY) y2 = maxY;
                if (prevPx >= 0) {
                    mPreviewLines[pn++] = prevPx;
                    mPreviewLines[pn++] = prevUpper;
                    mPreviewLines[pn++] = x;
                    mPreviewLines[pn++] = y;
                    mPreviewLines[pn++] = prevPx;
                    mPreviewLines[pn++] = prevLower;
                    mPreviewLines[pn++] = x;
                    mPreviewLines[pn++] = y2;
                }
                prevPx = x;
                prevUpper = y;
                prevLower = y2;
            }
            if (pn > 0) canvas.drawLines(mPreviewLines, 0, pn, mPreviewPaint);
        }

        if (mPlaybackMs >= 0 && mPlayFinish != 1 && pxf > 0) {
            double playFrame = mPlaybackMs / 1000.0 * mSampleRate
                    / Math.max(1, mSamplesPerFrame);
            float playX = (float) ((playFrame - mOffset) * pxf);
            if (playX >= 0 && playX <= measuredWidth) {
                canvas.drawLine(playX, 0, playX, measuredHeight, mPlayLinePaint);
                canvas.drawCircle(playX, mLineOffset / 4, mLineOffset / 4, circlePaint);
                canvas.drawCircle(playX, measuredHeight - mLineOffset / 4,
                        mLineOffset / 4, circlePaint);
            }
        }

        if (mRegionSelecting) {
            float x0 = (mSelectionStart - mOffset) * pxf;
            float x1 = (mSelectionEnd - mOffset) * pxf;
            canvas.drawRect(x0, mLineOffset / 2f, x1, measuredHeight - mLineOffset / 2f,
                    mRegionFillPaint);
            canvas.drawLine(x0, 0, x0, measuredHeight, mRegionBorderPaint);
            canvas.drawLine(x1, 0, x1, measuredHeight, mRegionBorderPaint);
        }

        int visS0 = Math.max(0, (int) (mOffset * mSamplesPerFrame));
        int visS1 = Math.min(samples, (int) Math.ceil(
                (mOffset + measuredWidth / Math.max(0.0001f, pxf)) * mSamplesPerFrame));
        int[] visEnv = new int[2];
        if (visS1 > visS0) {
            envelopeOf(visS0, visS1, visEnv);
        } else {
            visEnv[0] = 0;
            visEnv[1] = 0;
        }
        String range = formatTimeMs(pixelsToAbsoluteMillisecs(0)) + " ~ "
                + formatTimeMs(pixelsToAbsoluteMillisecs(measuredWidth)) + " / "
                + formatTimeMs(pixelsToMillisecsTotal());
        range += String.format(Locale.US, ", %s ~ %s dB",
                formatGainDb(visEnv[0]), formatGainDb(visEnv[1]));
        canvas.drawText(range, 8, Math.max(24, mLineOffset - 6), mTimeValuePaint);

        if (mTooltipVisible) {
            String text = formatTimeMs(mTooltipMs)
                    + String.format(Locale.US, ", %s ~ %s dB",
                    formatGainDb(mTooltipLo), formatGainDb(mTooltipHi));
            float tw = mTooltipTextPaint.measureText(text);
            float th = mTooltipTextPaint.getTextSize() + 10f;
            float bx = Math.max(2f, Math.min(measuredWidth - tw - 10f,
                    mTooltipX - tw / 2f - 4f));
            float clearance = 56f * getResources().getDisplayMetrics().density;
            float by = mTooltipY - th - clearance;
            if (by < 0f) {
                by = mTooltipY + clearance;
            }
            by = Math.max(0f, Math.min(measuredHeight - th, by));
            canvas.drawRect(bx, by, bx + tw + 8f, by + th, mTooltipBgPaint);
            canvas.drawText(text, bx + 4f, by + th - 5f, mTooltipTextPaint);
        }
    }
}
