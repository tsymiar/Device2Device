package com.tsymiar.device2device.utils;

import android.content.Context;
import android.media.MediaPlayer;
import android.media.MediaRecorder;
import android.util.Base64;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * LAN 聊天的语音备忘录：录音成 AAC(m4a) 并转 base64 上线，收到的 base64 落到临时 m4a 再播放。
 *
 * 与 Mac/Transfer 对齐：AAC 16kHz 单声道 32kbps（约 4000 字节/秒），
 * 上限 30 秒 / 256KB base64（与图片共用 LAN_MAX_IMAGE_CHARS）。
 * 线上只传 base64，不传时长；接收端按字节数估算时长（与 Mac 的 audioDurationEstimate 一致）。
 */
public class LanVoiceMemo {
    private static final String TAG = "LanVoiceMemo";
    /** probe 临时文件序号，避免多条语音同一毫秒到达时文件名撞车 */
    private static final AtomicLong sProbeSeq = new AtomicLong();

    /** 30 秒上限，与 Mac VoiceMemoRecorder.maxLength 一致 */
    public static final long MAX_LENGTH_MS = 30_000;
    /** 短于 0.7 秒按误触丢弃，与 Mac 端一致 */
    private static final long MIN_LENGTH_MS = 700;
    /** AAC 32kbps = 4000 字节/秒；接收端据此估算时长 */
    private static final double BYTES_PER_SECOND = 4000.0;

    private MediaRecorder mRecorder;
    private MediaPlayer mPlayer;
    private File mRecordFile;
    private long mRecordStartMs;
    /** 最近一次 finish() 的真实录音时长（毫秒） */
    private long mRecordDurationMs;

    /** 正在播放的气泡 tag（用于 UI 上 ▶/⏸ 切换）；由调用方读写 */
    private Object playingTag = null;

    public boolean isRecording() {
        return mRecorder != null;
    }

    public boolean isPlaying() {
        return mPlayer != null;
    }

    public Object getPlayingTag() {
        return playingTag;
    }

    public void setPlayingTag(Object tag) {
        playingTag = tag;
    }

    /** 按字节数估算时长（秒），与 Mac 的 audioDurationEstimate 一致：max(0.5, bytes/4000) */
    public static double durationSeconds(byte[] pcm) {
        if (pcm == null || pcm.length == 0) return 0.5;
        return Math.max(0.5, pcm.length / BYTES_PER_SECOND);
    }

    /**
     * 开始录音，AAC/m4a 16kHz 单声道 32kbps，写到应用私有缓存目录。
     * 调用前须已拿到 RECORD_AUDIO 运行时权限。
     */
    public boolean start(Context ctx) {
        if (mRecorder != null) return false;
        stopPlay();
        File dir = new File(ctx.getCacheDir(), "lan_voice");
        if (!dir.exists() && !dir.mkdirs()) {
            Log.e(TAG, "create cache dir failed");
            return false;
        }
        File out = new File(dir, "record-" + System.currentTimeMillis() + ".m4a");
        MediaRecorder recorder = new MediaRecorder();
        try {
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            recorder.setAudioSamplingRate(16000);
            recorder.setAudioChannels(1);
            recorder.setAudioEncodingBitRate(32000);
            recorder.setOutputFile(out.getAbsolutePath());
            recorder.prepare();
            recorder.start();
            mRecorder = recorder;
            mRecordFile = out;
            mRecordStartMs = System.currentTimeMillis();
            return true;
        } catch (Exception e) {
            Log.e(TAG, "start record failed: " + e.getMessage());
            try { recorder.release(); } catch (Exception ignored) {}
            return false;
        }
    }

    /**
     * 结束录音，返回 m4a 字节（调用方再转 base64）；太短或读不到则返回 null。
     */
    public byte[] finish() {
        if (mRecorder == null) return null;
        MediaRecorder recorder = mRecorder;
        mRecorder = null;
        long elapsed = System.currentTimeMillis() - mRecordStartMs;
        mRecordDurationMs = elapsed;
        try {
            recorder.stop();
        } catch (Exception e) {
            Log.e(TAG, "recorder.stop failed: " + e.getMessage());
        }
        try { recorder.release(); } catch (Exception ignored) {}

        File file = mRecordFile;
        mRecordFile = null;
        if (file == null) return null;
        byte[] data = readAll(file);
        if (!file.delete()) {
            // 缓存目录里的临时文件，删不掉也无妨
        }
        if (elapsed < MIN_LENGTH_MS || data == null || data.length == 0) {
            return null;
        }
        return data;
    }

    /** 放弃当前录音，不产出任何数据 */
    public void cancel() {
        if (mRecorder != null) {
            MediaRecorder recorder = mRecorder;
            mRecorder = null;
            try { recorder.stop(); } catch (Exception ignored) {}
            try { recorder.release(); } catch (Exception ignored) {}
        }
        if (mRecordFile != null) {
            if (!mRecordFile.delete()) {
                // ignore
            }
            mRecordFile = null;
        }
    }

    /** 最近一次 finish() 的真实录音时长（毫秒），用它替代按字节估算 */
    public long getRecordDurationMs() {
        return mRecordDurationMs;
    }

    /**
     * 精确读取一段 m4a 的真实时长（毫秒）。
     *
     * 线上只传 base64、不传时长，按字节数 / 4000 估算会因 m4a 容器头部开销而偏大；
     * 这里用 MediaPlayer 解码元数据拿到真实时长。prepare() 会阻塞，调用方须放到后台线程。
     *
     * @return 真实时长毫秒；读不出来返回 -1，调用方回退到按字节估算
     */
    public static long probeDurationMs(Context ctx, byte[] data) {
        if (data == null || data.length == 0) return -1;
        File dir = new File(ctx.getCacheDir(), "lan_voice");
        if (!dir.exists() && !dir.mkdirs()) return -1;
        File file = new File(dir, "probe-" + System.currentTimeMillis() + "-" + sProbeSeq.incrementAndGet() + ".m4a");
        if (!writeAll(file, data)) return -1;
        MediaPlayer player = new MediaPlayer();
        try {
            player.setDataSource(file.getAbsolutePath());
            player.prepare();
            return player.getDuration();
        } catch (Exception e) {
            Log.e(TAG, "probe duration failed: " + e.getMessage());
            return -1;
        } finally {
            try { player.release(); } catch (Exception ignored) {}
            if (!file.delete()) {
                // ignore
            }
        }
    }

    /** 播放一段 m4a；tag 标识是哪条气泡，onDone 在自然播完时回调 */
    public boolean play(Context ctx, byte[] data, Object tag, Runnable onDone) {
        stopPlay();
        if (data == null || data.length == 0) return false;
        File dir = new File(ctx.getCacheDir(), "lan_voice");
        if (!dir.exists() && !dir.mkdirs()) return false;
        File file = new File(dir, "play-" + System.currentTimeMillis() + ".m4a");
        if (!writeAll(file, data)) return false;

        MediaPlayer player = new MediaPlayer();
        try {
            player.setDataSource(file.getAbsolutePath());
            player.setOnCompletionListener(mp -> {
                stopPlay();
                if (onDone != null) onDone.run();
            });
            player.setOnErrorListener((mp, what, extra) -> {
                stopPlay();
                return true;
            });
            player.prepare();
            player.start();
            mPlayer = player;
            playingTag = tag;
            return true;
        } catch (Exception e) {
            Log.e(TAG, "play failed: " + e.getMessage());
            try { player.release(); } catch (Exception ignored) {}
            if (!file.delete()) {
                // ignore
            }
            return false;
        }
    }

    /** 停止播放（点⏸ 或播放下一条时） */
    public void stopPlay() {
        if (mPlayer != null) {
            MediaPlayer player = mPlayer;
            mPlayer = null;
            try { player.stop(); } catch (Exception ignored) {}
            try { player.release(); } catch (Exception ignored) {}
        }
        playingTag = null;
    }

    /** 对话框销毁/停止时释放全部资源 */
    public void release() {
        cancel();
        stopPlay();
    }

    /** m4a 字节 → base64（NO_WRAP，base64 字符集里没有分隔符，可直接上线） */
    public static String toBase64(byte[] data) {
        return data == null ? null : Base64.encodeToString(data, Base64.NO_WRAP);
    }

    /** base64 → m4a 字节 */
    public static byte[] fromBase64(String base64) {
        if (base64 == null || base64.isEmpty()) return null;
        try {
            return Base64.decode(base64, Base64.DEFAULT);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static byte[] readAll(File file) {
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] data = new byte[(int) file.length()];
            int off = 0;
            int n;
            while (off < data.length && (n = in.read(data, off, data.length - off)) > 0) {
                off += n;
            }
            return data;
        } catch (IOException e) {
            Log.e(TAG, "read file failed: " + e.getMessage());
            return null;
        }
    }

    private static boolean writeAll(File file, byte[] data) {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(data);
            out.flush();
            return true;
        } catch (IOException e) {
            Log.e(TAG, "write file failed: " + e.getMessage());
            return false;
        }
    }
}
