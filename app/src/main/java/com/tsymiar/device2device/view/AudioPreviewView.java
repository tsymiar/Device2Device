package com.tsymiar.device2device.view;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.View;

import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import com.tsymiar.device2device.R;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;

/** 音频处理对话框里的处理前/后对比波形（上下两条轨道）。 */
public class AudioPreviewView extends View {
    private final Paint mBeforePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mAfterPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mLabelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mCenterPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mPlayProgressPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    /** 0~1，<0 表示不显示播放进度 */
    private float mPlayProgress = -1f;

    private short[] mBeforeMin = new short[0];
    private short[] mBeforeMax = new short[0];
    private short[] mAfterMin = new short[0];
    private short[] mAfterMax = new short[0];

    public AudioPreviewView(Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        mBeforePaint.setColor(ContextCompat.getColor(context, R.color.ui_text_hint));
        mBeforePaint.setStrokeWidth(1f);
        mAfterPaint.setColor(ContextCompat.getColor(context, R.color.wave_preview));
        mAfterPaint.setStrokeWidth(1f);
        mLabelPaint.setColor(ContextCompat.getColor(context, R.color.ui_text_dim));
        mLabelPaint.setTextSize(20f);
        mCenterPaint.setColor(ContextCompat.getColor(context, R.color.wave_stroke));
        mCenterPaint.setStrokeWidth(1f);
        mPlayProgressPaint.setColor(Color.rgb(246, 131, 126));
        mPlayProgressPaint.setStrokeWidth(1f);
    }

    /** 设置预览播放进度（0~1），负数隐藏标记 */
    public void setPlayProgress(float progress) {
        mPlayProgress = progress;
        invalidate();
    }

    public void setData(short[] beforeMin, short[] beforeMax,
                        short[] afterMin, short[] afterMax) {
        mBeforeMin = beforeMin;
        mBeforeMax = beforeMax;
        mAfterMin = afterMin;
        mAfterMax = afterMax;
        invalidate();
    }

    /** 从 PCM 文件生成等宽 min/max 包络，四个数组分别为 min/max/min/max。 */
    public static short[][] buildEnvelope(File pcm, int buckets) throws IOException {
        if (buckets < 1) buckets = 1;
        short[] min = new short[buckets];
        short[] max = new short[buckets];
        try (RandomAccessFile raf = new RandomAccessFile(pcm, "r");
             FileChannel channel = raf.getChannel()) {
            long size = channel.size();
            if (size < 2) return new short[][]{min, max};
            ByteBuffer bytes = channel.map(FileChannel.MapMode.READ_ONLY, 0, size)
                    .order(ByteOrder.LITTLE_ENDIAN);
            int samples = (int) (size / 2);
            for (int i = 0; i < samples; i++) {
                int value = bytes.getShort();
                int abs = value < 0 ? -value : value;
                if (abs > 32767) abs = 32767;
                int bucket = (int) Math.min(buckets - 1L, (long) i * buckets / samples);
                if (abs > max[bucket]) max[bucket] = (short) abs;
            }
        }
        return new short[][]{min, max};
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        float lane = h / 2f;
        canvas.drawLine(0, lane, w, lane, mCenterPaint);
        canvas.drawText("原波形 + 处理后（蓝）", 8, 30f, mLabelPaint);

        int peak = 1;
        peak = Math.max(peak, peakOf(mBeforeMax));
        peak = Math.max(peak, peakOf(mAfterMax));
        float waveTop = 42f;
        float waveHeight = Math.max(1f, h - waveTop - 4f);
        drawLane(canvas, mBeforeMin, mBeforeMax, peak, waveTop, waveHeight, mBeforePaint, w);
        drawLane(canvas, mAfterMin, mAfterMax, peak, waveTop, waveHeight, mAfterPaint, w);

        if (mPlayProgress >= 0f) {
            float x = Math.max(0f, Math.min(w, mPlayProgress * w));
            canvas.drawLine(x, waveTop, x, waveTop + waveHeight, mPlayProgressPaint);
        }
    }

    private static int peakOf(short[] values) {
        int peak = 1;
        for (short v : values) if (v > peak) peak = v;
        return peak;
    }

    private static void drawLane(Canvas canvas, short[] min, short[] max, int peak,
                                 float top, float height, Paint paint, int width) {
        if (min.length == 0) return;
        float mid = top + height / 2f;
        float scale = (height / 2f - 6f) / peak;
        int count = Math.min(min.length, width);
        for (int i = 0; i < count; i++) {
            float x = i * width / (float) count;
            canvas.drawLine(x, mid - max[i] * scale, x, mid + max[i] * scale, paint);
        }
    }
}
