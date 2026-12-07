package com.tsymiar.device2device.utils;

import static android.media.AudioRecord.STATE_INITIALIZED;

import android.annotation.SuppressLint;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Paint.Style;
import android.graphics.Rect;
import android.media.AudioRecord;
import android.os.AsyncTask;
import android.os.Handler.Callback;
import android.os.Message;
import android.util.Log;
import android.view.SurfaceView;
import android.view.View;

import com.tsymiar.device2device.view.WaveSurface;
import com.tsymiar.device2device.wrapper.MediaWrapper;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;

/**
 * 波形和写入文件使用了两个不同的线程，以免造成卡机现象
 * 实时波形绘制
 *
 * @author cokus
 */
public class WaveCanvas {

    private static final String TAG = WaveCanvas.class.getSimpleName();
    private final ArrayList<Short> inBuf = new ArrayList<>();//缓冲区数据
    private final ArrayList<byte[]> mWriteData = new ArrayList<>();//写入文件数据
    private boolean mIsWriting = false;// 录音线程控制标记
    private boolean mIsRecording = false;// 录音线程控制标记
    private int mLineOff;//上下边距的距离
    private static final int RATE_X = 100;//控制多少帧取一帧
    /** 录音采样率：抽稀后每秒 RATE_X 分之一的点进波形，X 轴时间刻度也按它换算 */
    private int mSampleRate = 16000;
    /** 是否写文件：关闭时只画波形，不产生 pcm/wav */
    private boolean mSaveToFile = false;
    /** 录音声道数，写入 WAV 头 */
    private int mChannels = 1;
    /** 1× 时一屏铺满的音频时长（秒），X 轴放大后这个窗口变短 = 细节更多 */
    private static final double WINDOW_SECONDS = 20.0;
    /** Y 轴（幅度）缩放范围：上限给到 20×，小信号才放得出来 */
    /** X 轴（时基）缩放范围：1× = 20 秒一屏，8× = 2.5 秒一屏 */
    /** Y 轴（幅度）缩放范围：上限 100×，小信号也能拉出来看 */
    private static final float ZOOM_Y_MIN = 0.05f;
    private static final float ZOOM_Y_MAX = 100.0f;
    /** X 轴（时基）缩放范围：0.25× = 80 秒一屏，256× = 0.078 秒一屏 */
    private static final float ZOOM_X_MIN = 0.25f;
    private static final float ZOOM_X_MAX = 256.0f;
    /**
     * 满刻度（0 dBFS）对应的声压级。注意 94 dB SPL 只是 1 Pa 的物理参考，并不等于麦克风满刻度：
     * 手机麦克风灵敏度远低于测量话筒，要到 110~120 dB SPL 才会满刻度，按 94 换算读数会整体偏低，
     * 正常说话只有 40 出头。这里取工程经验值 115 dB，使读数贴近日常声级计的量级。
     */
    private static final double DB_SPL_AT_FULL_SCALE = 115.0;
    /** dBFS 下限：PCM 16bit 的动态范围到 -90 dBFS */
    private static final double DBFS_FLOOR = -90.0;
    /** 显示下限：手机底噪换算出来不到 30 dB，以「安静的室内」作为兜底，以免数值过低而失真 */
    private static final double DB_SPL_FLOOR = 30.0;
    private int mBaseLine = 0;
    private PaintingTask mAudioTask = null;
    private final int mMarginRight = 30;
    private float mDivider = 0.2f;
    private long mCurrentTime;
    private DecibelListener mDecibelListener;
    /**
     * 实时分贝，单位 dB SPL（日常看到的分贝数：安静 ≈ 30 dB，正常说话 60 dB 上下）。
     * 换算：先算 dBFS = 20·log10(rms / 满刻度)，再加满刻度校准偏移（约 115 dB SPL）。
     * 手机麦克风没有逐台校准，这里是工程经验值，读数贴近日常声级计的量级，看相对大小。
     */
    private volatile double mCurrentDb = DB_SPL_FLOOR;
    /** 当前缓冲块的瞬时峰值声压级，和 RMS 一起送到分贝卡片 */
    private volatile double mCurrentPeakDb = DB_SPL_FLOOR;
    /** 分贝卡片 10Hz 推送，波形仍 200Hz 绘制：减少数字/柱子闪烁 */
    private long mLastDbPush;
    private double mDisplayedDb = DB_SPL_FLOOR;
    private long mLastDbTextTime;
    private float mZoomY = 1.0f;// Y轴缩放倍率（幅度）
    private float mZoomX = 1.0f;// X轴缩放倍率（时基，越大时间窗口越短）
    private Paint mPaintDbBg;
    private Paint mPaintDbText;
    private String mSavePcmPath;
    private String mSaveWavPath;
    /** true=只留 wav（pcm 为中转，转完即删）；false=只留裸 pcm，不转 wav */
    private boolean mSaveWav = true;
    private Paint mCirclePaint;
    private Paint mCenter;
    private Paint mPaintLine;
    private Paint mPaint;

    public WaveCanvas() {
        init();
    }

    /**
     * 开始绘制
     *
     * @param audioRecord AudioRecord object
     * @param recBufSize  buffer size
     * @param sfv         surface
     * @param audioName   name
     */
    public void startRecording(AudioRecord audioRecord, int recBufSize, SurfaceView sfv, String audioName,
                               String path, Callback callback, boolean saveToFile,
                               int sampleRate, int channels, boolean saveWav) {
        mSaveToFile = saveToFile;
        mSampleRate = sampleRate > 0 ? sampleRate : 16000;
        mSaveWav = saveWav;
        mSavePcmPath = path + audioName + ".pcm";
        mSaveWavPath = path + audioName + ".wav";
            // 先置写线程的存活标记再启动，否则线程首查时队列为空会直接退出
        if (saveToFile) {
            mIsWriting = true;
            new Thread(new WriteRunnable()).start();
        }
        mAudioTask = new PaintingTask(audioRecord, recBufSize, sfv, mPaint, channels, callback);
        mAudioTask.execute();
    }

    private void init() {
        mCirclePaint = new Paint();
        mCirclePaint.setColor(Color.rgb(246, 131, 126));

        mCenter = new Paint();
        mCenter.setColor(Color.rgb(39, 199, 175));
        mCenter.setStrokeWidth(1);
        mCenter.setAntiAlias(true);
        mCenter.setFilterBitmap(true);
        mCenter.setStyle(Style.FILL);

        mPaintLine = new Paint();
        mPaintLine.setColor(Color.rgb(221, 221, 221));
        Paint paintText = new Paint();
        paintText.setColor(Color.rgb(255, 255, 255));
        paintText.setStrokeWidth(3);
        paintText.setTextSize(22);

        Paint paintRect = new Paint();
        paintRect.setColor(Color.rgb(39, 199, 175));

        mPaint = new Paint();
        mPaint.setColor(Color.rgb(39, 199, 175));
        mPaint.setStrokeWidth(1);
        mPaint.setAntiAlias(true);
        mPaint.setFilterBitmap(true);
        mPaint.setStyle(Paint.Style.FILL);

        mPaintDbBg = new Paint();
        mPaintDbBg.setColor(0xcc_000000);
        mPaintDbBg.setAntiAlias(true);

        mPaintDbText = new Paint();
        mPaintDbText.setColor(Color.rgb(0, 255, 0));
        mPaintDbText.setTextSize(36);
        mPaintDbText.setAntiAlias(true);
        mPaintDbText.setFakeBoldText(true);
    }

    /**
     * 停止绘制
     */
    public void stopRecording() {
        mIsRecording = false;
        if (mAudioTask != null) {
            mAudioTask.stopRecord();
        }
        clear();
    }

    /**
     * 清除数据
     */
    public void clear() {
        inBuf.clear();
    }

    /**
     * 异步绘制程序
     *
     * @author cokus
     */
    @SuppressLint("StaticFieldLeak")
    class PaintingTask extends AsyncTask<Object, Object, Object> {
        private final int recBufSize;
        private final AudioRecord audioRecord;
        private final SurfaceView sfv;
        private final Paint mPaint;
        private final int mChannels;
        private final Callback callback;
        private float[] mDrawLines = new float[0];

        PaintingTask(AudioRecord audioRecord, int recBufSize,
                     SurfaceView sfv, Paint mPaint, int channels, Callback callback) {
            this.audioRecord = audioRecord;
            this.recBufSize = recBufSize;
            this.sfv = sfv;
            mLineOff = ((WaveSurface) sfv).getLineOff();
            this.mPaint = mPaint;
            this.mChannels = channels;
            this.callback = callback;
            inBuf.clear();
            mIsRecording = true;
        }

        @Override
        protected Object doInBackground(Object... params) {
            try {
                short[] buffer = new short[recBufSize];
                audioRecord.startRecording();
                while (mIsRecording) {
                    int readSize = audioRecord.read(buffer, 0,
                            recBufSize);
                    synchronized (inBuf) {
                        for (int i = 0; i < readSize; i += RATE_X) {
                            inBuf.add(buffer[i]);
                        }
                    // 在后台线程中基于原始 buffer 计算实时分贝
                    }
                    if (readSize > 0) {
                        double sum = 0;
                        int peakAbs = 0;
                        for (int i = 0; i < readSize; i++) {
                            int sample = buffer[i];
                            sum += (double) sample * sample;
                            int abs = sample < 0 ? -sample : sample;
                            if (abs > peakAbs) peakAbs = abs;
                        }
                        mCurrentPeakDb = peakAbs <= 0 ? DB_SPL_FLOOR
                                : Math.max(DB_SPL_FLOOR, DB_SPL_AT_FULL_SCALE
                                + 20.0 * Math.log10(peakAbs / 32768.0));
                        double rms = Math.sqrt(sum / readSize);
                        if (rms <= 0) {
                            mCurrentDb = DB_SPL_FLOOR;
                            // 标准算法：dBFS = 20·log10(rms / 满刻度)，再加满刻度声压级校准偏移
                        } else {
                            double dbfs = Math.max(DBFS_FLOOR, 20.0 * Math.log10(rms / 32768.0));
                            mCurrentDb = Math.max(DB_SPL_FLOOR, dbfs + DB_SPL_AT_FULL_SCALE);
                        }
                    }
                    publishProgress();
                    if (mSaveToFile && AudioRecord.ERROR_INVALID_OPERATION != readSize) {
                        synchronized (mWriteData) {
                            //因为arm字节序问题，所以需要高低位交换
                            byte[] bys = new byte[readSize * 2];
                            for (int i = 0; i < readSize; i++) {
                                byte[] ss = getBytes(buffer[i]);
                                bys[i * 2] = ss[0];
                                bys[i * 2 + 1] = ss[1];
                            }
                            mWriteData.add(bys);
                        }
                    }
                }
                mIsWriting = false;
            } catch (Throwable t) {
                mIsWriting = false;
                Message msg = new Message();
                msg.arg1 = -2;
                msg.obj = t.getMessage();
                callback.handleMessage(msg);
            }
            return null;
        }

        @Override
        @SuppressWarnings("unchecked")
        protected void onProgressUpdate(Object... values) {
            //两次绘图间隔的时间
            long time = new Date().getTime();
            int draw_time = 1000 / 200;
            if (time - mCurrentTime >= draw_time) {
                ArrayList<Short> arrBuf = null;
                synchronized (inBuf) {
                    if (inBuf.size() == 0)
                        return;
                    while (inBuf.size() > (sfv.getWidth() - mMarginRight) / mDivider) {
                        inBuf.remove(0);
                    }
                    Object object = inBuf.clone();
                    if (object instanceof ArrayList<?>) {
                        arrBuf = (ArrayList<Short>) object;// 缓存
                    }
                }
                if (arrBuf != null) {
                    long now = new Date().getTime();
                    if (mDecibelListener != null && now - mLastDbPush >= 90) {
                        mDecibelListener.onDecibelChanged(mCurrentDb, mCurrentPeakDb);
                        mLastDbPush = now;
                    }
                    simpleDraw(arrBuf, sfv.getHeight() / 2);// 把缓冲区数据画出来
                }
                mCurrentTime = new Date().getTime();
            }
            super.onProgressUpdate(values);
        }


        byte[] getBytes(short s) {
            byte[] buf = new byte[2];
            for (int i = 0; i < buf.length; i++) {
                buf[i] = (byte) (s & 0x00ff);
                s >>= 8;
            }
            return buf;
        }

        /**
         * 绘制指定区域
         *
         * @param buf      缓冲区
         * @param mBaseLine Y轴基线
         */
        void simpleDraw(ArrayList<Short> buf, int mBaseLine) {
            // 每个采样点占多少像素：X 轴放大后一屏只画更短的一段音频，波形细节更多
            int marginLeft = 20;
            double samplesPerSecond = mSampleRate / (double) RATE_X;
            double windowSeconds = WINDOW_SECONDS / mZoomX;
            mDivider = (float) ((sfv.getWidth() - mMarginRight - marginLeft)
                    / (samplesPerSecond * windowSeconds));
            if (!mIsRecording)
            // Y 轴缩小比例，默认 1；放大至很高倍率时需避免其变为 0（除零将导致崩溃）
                return;
            int rateY = Math.max(1, (int) ((65535 / 2 / (sfv.getHeight() - mLineOff)) / mZoomY));

            Canvas canvas = sfv.getHolder().lockCanvas(
                    new Rect(0, 0, sfv.getWidth(), sfv.getHeight()));// 关键:获取画布
            if (canvas == null)
                return;
            canvas.drawARGB(255, 239, 239, 239);
            int start = (int) ((buf.size()) * mDivider);

            if (sfv.getWidth() - start <= mMarginRight) {//如果超过预留的右边距距离
                start = sfv.getWidth() - mMarginRight;//画的位置x坐标
            }
            canvas.drawLine(0, mLineOff >> 1, sfv.getWidth(), mLineOff >> 1, mPaintLine);//最上面的那根线
            canvas.drawLine(0, sfv.getHeight() - (mLineOff >> 1) - 1, sfv.getWidth(), sfv.getHeight() - (mLineOff >> 1) - 1, mPaintLine);//最下面的那根线
            canvas.drawCircle(start, mLineOff >> 1, mLineOff / 10.f, mCirclePaint);// 上圆
            canvas.drawCircle(start, sfv.getHeight() - (mLineOff >> 1) - 1, mLineOff / 10.f, mCirclePaint);// 下圆
            canvas.drawLine(start, mLineOff >> 1, start, sfv.getHeight() - (mLineOff >> 1), mCirclePaint);//垂直的线
            int height = sfv.getHeight() - mLineOff;
            canvas.drawLine(0, height * 0.5f + (mLineOff >> 1), sfv.getWidth(), height * 0.5f + (mLineOff >> 1), mCenter);//中心线

            canvas.drawLine(0, height*0.25f+20, sfv.getWidth(),height*0.25f+20, mPaintLine);//第二根线
            canvas.drawLine(0, height*0.75f+20, sfv.getWidth(),height*0.75f+20, mPaintLine);//第3根线
            int size = buf.size();
            if (mDrawLines.length < size * 12) mDrawLines = new float[size * 12];
            int count = 0;
            int minY = mLineOff >> 1;
            int maxY = sfv.getHeight() - minY - 1;
            float maxX = sfv.getWidth() - mMarginRight;
            float prevX = -1f;
            float prevTop = 0f;
            float prevBottom = 0f;
            for (int i = 0; i < size; i++) {
                float y = 1.f * buf.get(i) / rateY + mBaseLine;
                float x = Math.min(i * mDivider, maxX);
                float y1 = sfv.getHeight() - y;
                if (y < minY) y = minY;
                if (y > maxY) y = maxY;
                if (y1 < minY) y1 = minY;
                if (y1 > maxY) y1 = maxY;

                mDrawLines[count++] = x;
                mDrawLines[count++] = y;
                mDrawLines[count++] = x;
                mDrawLines[count++] = y1;
                if (prevX >= 0 && mDivider > 1.2f) {
                    // 时基放大后点与点之间拉开距离，补上连线波形才连得起来
                    mDrawLines[count++] = prevX;
                    mDrawLines[count++] = prevTop;
                    mDrawLines[count++] = x;
                    mDrawLines[count++] = y;
                    mDrawLines[count++] = prevX;
                    mDrawLines[count++] = prevBottom;
                    mDrawLines[count++] = x;
                    mDrawLines[count++] = y1;
                }
                prevX = x;
                prevTop = y;
                prevBottom = y1;
            }
            // 在画布右上角绘制实时分贝
            // 波形照常 200Hz 绘制，但数字只 10Hz 更新，不然数字一直闪
            if (count > 0) canvas.drawLines(mDrawLines, 0, count, mPaint);
            long now = new Date().getTime();
            if (now - mLastDbTextTime >= 90) {
                mDisplayedDb = mCurrentDb;
                mLastDbTextTime = now;
            }
            String dbText = String.format(Locale.getDefault(), "%.1f dB", mDisplayedDb);
            float textW = mPaintDbText.measureText(dbText);
            float textH = mPaintDbText.getTextSize();
            // 直角标签：页面里的卡片都不带圆角，这里也别例外
            float padX = 14, padY = 8;
            canvas.drawRect(
                    sfv.getWidth() - textW - padX * 2 - 6, 6,
                    sfv.getWidth() - 6, padY + textH + 8,
                    mPaintDbBg);
            canvas.drawText(dbText, sfv.getWidth() - textW - padX - 6, padY + textH, mPaintDbText);
            sfv.getHolder().unlockCanvasAndPost(canvas);// 解锁画布，提交画好的图像
        }

        void stopRecord() {
            if (audioRecord.getState() == STATE_INITIALIZED) {
                audioRecord.stop();
            }
        }
    }

    /**
     * 异步写文件
     *
     * @author cokus
     */
    class WriteRunnable implements Runnable {
        @Override
        public void run() {
            FileOutputStream fos2wav = null;
            try {
                File file2wav;
                try {
                    file2wav = new File(mSavePcmPath);
                    fos2wav = new FileOutputStream(file2wav);// 建立一个可存取字节的文件
                } catch (Exception e) {
                    e.printStackTrace();
                }
                while (mIsWriting || !mWriteData.isEmpty()) {
                    byte[] buffer = null;
                    synchronized (mWriteData) {
                        if (!mWriteData.isEmpty()) {
                            buffer = mWriteData.get(0);
                            mWriteData.remove(0);
                        }
                    }
                    try {
                        if (buffer != null && fos2wav != null) {
                            fos2wav.write(buffer);
                            fos2wav.flush();
                        }
                    } catch (IOException e) {
                        e.printStackTrace();
                    }
                }
                    // WAV 模式：pcm 只是转 wav 的中转，转成后删掉，目录里只留一个文件；
                    // 转换失败时保留 pcm 兜底（wav 没生成，它是唯一可用数据）
                if (mSaveWav) {
                    int ret = MediaWrapper.convertAudioFiles(mSavePcmPath, mSaveWavPath,
                            mSampleRate, mChannels);
                    Log.i(TAG, "convertAudioFiles ret=" + ret + " wav=" + mSaveWavPath);
                    if (ret == 0) {
                        new File(mSavePcmPath).delete();
                    }
                    // PCM 模式：裸流即最终文件，不做转换
                } else {
                    Log.i(TAG, "save raw pcm " + mSavePcmPath);
                }
            } catch (Throwable t) {
                Log.e(TAG, t.toString());
            } finally {
                try {
                    if (fos2wav != null)
                        fos2wav.close();
                } catch (IOException e) {
                    e.printStackTrace();
                }
            }
        }
    }

    public boolean mIsRecording() {
        return this.mIsRecording;
    }

    public int getBaseLine() {
        return this.mBaseLine;
    }

    public void setBaseLine(View view) {
        this.mBaseLine = view.getHeight() / 2;
    }

    /**
     * 实时分贝回调接口
     */
    public interface DecibelListener {
        /**
         * 回传标准声压级 dB SPL（安静 ≈ 30 dB，正常说话 60 dB 上下）
         *
         * @param dbSpl RMS 电平
         * @param peakDbSpl 当前块的瞬时峰值
         */
        void onDecibelChanged(double dbSpl, double peakDbSpl);
    }

    public void setDecibelListener(DecibelListener listener) {
        this.mDecibelListener = listener;
    }

    /** 波形 Y 轴（幅度）缩放：step 是每次点击的比例步长，按倍数缩放才够快爬到 20× */
    public float getZoomY() { return mZoomY; }
    public void zoomIn(float step) { mZoomY = Math.min(mZoomY * (1f + step), ZOOM_Y_MAX); }
    public void zoomOut(float step) { mZoomY = Math.max(mZoomY / (1f + step), ZOOM_Y_MIN); }

    /** 波形 X 轴（时基）缩放：倍率越大，一屏容纳的时间越短，细节越多 */
    public float getZoomX() { return mZoomX; }
    public void zoomTimeIn(float step) { mZoomX = Math.min(mZoomX * (1f + step), ZOOM_X_MAX); }
    public void zoomTimeOut(float step) { mZoomX = Math.max(mZoomX / (1f + step), ZOOM_X_MIN); }

    public void resetZoom() { mZoomY = 1.0f; mZoomX = 1.0f; }

}
