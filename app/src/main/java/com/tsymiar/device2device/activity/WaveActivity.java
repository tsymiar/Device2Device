package com.tsymiar.device2device.activity;

import static com.tsymiar.device2device.activity.SelectActivity.RequestAudio;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.PixelFormat;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.content.SharedPreferences;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.speech.RecognizerIntent;
import android.text.Editable;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.method.LinkMovementMethod;
import android.text.style.ClickableSpan;
import android.text.style.ForegroundColorSpan;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.widget.Toolbar;
import androidx.constraintlayout.widget.ConstraintLayout;
import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.switchmaterial.SwitchMaterial;
import com.tsymiar.device2device.R;
import com.tsymiar.device2device.utils.AudioProcessor;
import com.tsymiar.device2device.utils.AppDataPaths;
import com.tsymiar.device2device.utils.LocalFile;
import com.tsymiar.device2device.utils.SamplePlayer;
import com.tsymiar.device2device.utils.SoundRecord;
import com.tsymiar.device2device.utils.WaveCanvas;
import com.tsymiar.device2device.view.AudioPreviewView;
import com.tsymiar.device2device.view.DecibelView;
import com.tsymiar.device2device.view.WaveSurface;
import com.tsymiar.device2device.view.WaveformsView;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Locale;

public class WaveActivity extends AppCompatActivity {

    private static final String TAG = "WaveActivity";

    private static final int FREQUENCY = 16000;
    private static final int CHANNEL_CONFIGURATION = AudioFormat.CHANNEL_IN_MONO;
    private static final int AUDIO_ENCODING = AudioFormat.ENCODING_PCM_16BIT;
    static final int AUDIO_SOURCE = MediaRecorder.AudioSource.MIC;
    private static final String FILE_NAME = "audio";
    /** 录音保存配置（开关/路径/采样率/声道/文件格式），退出再进自动恢复 */
    private static final String SAVE_PREFS = "wave_prefs";
    private static final String K_SAVE_ENABLED = "save_enabled";
    private static final String K_SAVE_PATH = "save_path";
    private static final String K_SAVE_TREE = "save_tree";
    private static final String K_SAMPLE_RATE = "sample_rate";
    private static final String K_CHANNELS = "channels";
    private static final String K_SAVE_FORMAT = "save_format";
    private static final String K_FILE_NAME = "file_name";
    private static final String SAVE_FMT_WAV = "wav";
    private static final String SAVE_FMT_PCM = "pcm";
    private static final int[] SAMPLE_RATES = {8000, 16000, 44100, 48000};

    private static final int REQUEST_CODE_SPEECH_INPUT = 100;
    private static final int REQUEST_CODE_PICK_AUDIO = 102;
    private static final int MSG_UPDATE_WAV = 100;
    private static final int MSG_UPDATE_STATUS = 101;
    private static final int MSG_TASK_PROGRESS = 102;
    private static final int MSG_TASK_DONE = 103;

    /** 状态栏中的一类可取消进度任务 */
    private static class ProgressTask {
        final String key;
        final String label;
        int percent = -1;
        Runnable cancel;

        ProgressTask(String key, String label) {
            this.key = key;
            this.label = label;
        }
    }

    private final java.util.LinkedHashMap<String, ProgressTask> mProgressTasks =
            new java.util.LinkedHashMap<>();
    /** 无进度任务时状态栏显示的普通文本 */
    private String mStatusText = "";

    private WaveSurface mWaveView;
    private WaveformsView mWaveform;
    private DecibelView mDecibelView;
    private View mResultCard;
    private TextView mStatView;
    private TextView mTvResult;
    private MaterialButton mRecordBtn;
    private LinearLayout mZoomBar;
    private TextView mZoomLabel;
    private MaterialButton mZoomInBtn;
    private MaterialButton mZoomOutBtn;
    private MaterialButton mTimeInBtn;
    private MaterialButton mTimeOutBtn;
    private MaterialButton mFullscreenBtn;
    private Toolbar mToolbar;
    private boolean mFullscreen;
    private TextView mTimeLabel;
    /** 文件模式信息区：格式、时长、采样率与手势提示 */
    private View mFileInfoCard;
    private TextView mFileInfoTitle;
    private TextView mFileInfoDetail;
    private TextView mFileInfoHint;
    private MaterialButton mPlayToggleBtn;
    private MaterialButton mSpeedBtn;
    private MaterialButton mCancelLoadBtn;
    private SeekBar mSeekProgress;
    private SeekBar mSeekGain;
    private TextView mTimeCurrent;
    private TextView mTimeTotal;
    private TextView mGainLabel;
    private MaterialButton mProcessBtn;
    private MaterialButton mExportBtn;
    private boolean mExportWav = true;
    private Thread mProcessThread;
    private volatile boolean mProcessingKeepGoing;
    private Thread mExportThread;
    private volatile boolean mExportingKeepGoing;
    private View mProcessCard;
    private View mProcessPanel;
    private File mPreviewSource;
    private File mPreviewProcessed;
    private Runnable mPreviewRunnable;
    private Runnable mPendingPreview;
    private Thread mPreviewThread;
    private int mPreviewSeq;
    private int mPreviewGen;
    private short[][] mPreviewBeforeEnv;
    private int mPreviewStartMs;
    private int mPreviewEndMs;
    private short[] mPreviewPlayPcm;
    private int mPreviewPlaySampleRate;
    private int mPreviewPlayChannels;
    private SamplePlayer mPreviewPlayer;
    private MaterialButton mPreviewPlayBtn;
    private final Runnable mPreviewProgressRunnable = new Runnable() {
        @Override
        public void run() {
            if (mPreviewPlayer == null || !mPreviewPlayer.isPlaying()) return;
            AudioPreviewView preview = mProcessPanel != null
                    ? mProcessPanel.findViewById(R.id.audio_preview) : null;
            if (preview != null && mPreviewPlayPcm != null && mPreviewPlayPcm.length > 0) {
                int frames = mPreviewPlayPcm.length / Math.max(1, mPreviewPlayChannels);
                int totalMs = (int) ((long) frames * 1000 / Math.max(1, mPreviewPlaySampleRate));
                int posMs = mPreviewPlayer.getCurrentPosition();
                preview.setPlayProgress(totalMs > 0
                        ? Math.max(0f, Math.min(1f, posMs / (float) totalMs)) : 0f);
            }
            handler.postDelayed(this, 50);
        }
    };
    /** 保存到本地：复选框 + 路径/采样率/声道配置面板 */
    private CheckBox mSaveChk;
    private View mSaveConfig;
    private TextView mSavePathText;
    private Spinner mRateSpin;
    private Spinner mChannelSpin;
    private Spinner mFormatSpin;
    private EditText mFileNameEdit;
    private boolean mPlaying;
    private boolean mSeeking;
    private float mPlaySpeed = 1f;

    private WaveCanvas mWaveCanvas;
    private File mFile;
    private Thread mLoadSoundFileThread;
    private SoundRecord mSoundRecord;
    private volatile boolean mLoadingKeepGoing;
    private static SamplePlayer mPlayer;
    private float mDensity;
    private int mPlayFullMillis;

    private final WaveHandler handler = new WaveHandler(this);
    private final ActivityResultLauncher<Intent> exportLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(), result -> {
                Intent data = result.getData();
                if (result.getResultCode() == RESULT_OK && data != null && data.getData() != null) {
                    exportAudioTo(data.getData(), mExportWav);
                }
            });

    /**
     * 静态内部类 Handler 避免内存泄漏
     */
    private static class WaveHandler extends Handler {
        private final WeakReference<WaveActivity> ref;

        WaveHandler(WaveActivity activity) {
            super(Looper.getMainLooper());
            this.ref = new WeakReference<>(activity);
        }

        @Override
        public void handleMessage(@NonNull Message msg) {
            WaveActivity activity = ref.get();
            if (activity == null || activity.isFinishing()) return;

            switch (msg.what) {
                case MSG_UPDATE_STATUS:
                    if (msg.obj != null) {
                        activity.mStatusText = String.valueOf(msg.obj);
                        if (activity.mProgressTasks.isEmpty()) {
                            activity.mStatView.setText(activity.mStatusText);
                        }
                    }
                    break;
                case MSG_TASK_PROGRESS: {
                    String key = (String) msg.obj;
                    ProgressTask task = activity.mProgressTasks.get(key);
                    if (task != null) {
                        task.percent = msg.arg1;
                        activity.renderStatusBar();
                    }
                    break;
                }
                case MSG_TASK_DONE:
                    activity.mProgressTasks.remove((String) msg.obj);
                    activity.renderStatusBar();
                    break;
                case MSG_UPDATE_WAV:
                    activity.updatePlaybackProgress();
                    sendEmptyMessageDelayed(MSG_UPDATE_WAV, 10);
                    break;
            }
        }
    }

    /** 注册并显示一个可取消的进度任务，cancel 在 UI 线程调用 */
    private void beginTask(String key, String label, int percent, Runnable cancel) {
        ProgressTask task = new ProgressTask(key, label);
        task.percent = percent;
        task.cancel = cancel;
        mProgressTasks.put(key, task);
        renderStatusBar();
    }

    private void updateTask(String key, int percent) {
        Message msg = handler.obtainMessage(MSG_TASK_PROGRESS, percent, 0, key);
        handler.sendMessage(msg);
    }

    private void endTask(String key) {
        handler.sendMessage(handler.obtainMessage(MSG_TASK_DONE, key));
    }

    /** 把所有活跃进度拼到一行，每项后跟可点击的 [取消] */
    @SuppressLint("SetTextI18n")
    private void renderStatusBar() {
        if (mStatView == null) return;
        if (mProgressTasks.isEmpty()) {
            mStatView.setText(mStatusText);
            return;
        }
        android.text.SpannableStringBuilder builder = new android.text.SpannableStringBuilder();
        boolean first = true;
        for (ProgressTask task : mProgressTasks.values()) {
            if (task.percent < 0) continue;
            if (!first) builder.append("   ");
            first = false;
            int start = builder.length();
            builder.append(task.label).append(" ").append(String.valueOf(task.percent))
                    .append("%  ");
            builder.setSpan(new ForegroundColorSpan(
                            androidx.core.content.ContextCompat.getColor(this, R.color.wave_preview)),
                    start, builder.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            final String key = task.key;
            int cancelStart = builder.length();
            builder.append("[取消]");
            int cancelEnd = builder.length();
            builder.setSpan(new ClickableSpan() {
                @Override
                public void onClick(View widget) {
                    ProgressTask t = mProgressTasks.get(key);
                    if (t != null && t.cancel != null) t.cancel.run();
                }
            }, cancelStart, cancelEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            builder.setSpan(new ForegroundColorSpan(
                            androidx.core.content.ContextCompat.getColor(this,
                                    android.R.color.holo_red_dark)),
                    cancelStart, cancelEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        if (first) {
            mStatView.setText(mStatusText);
            return;
        }
        mStatView.setText(builder);
        mStatView.setMovementMethod(LinkMovementMethod.getInstance());
    }

    @SuppressLint("SetTextI18n")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_wave);

        initViews();
        initVoiceInput();
    }

    private void initViews() {
        mToolbar = findViewById(R.id.wave_toolbar);
        if (mToolbar != null) setSupportActionBar(mToolbar);
        mWaveView = findViewById(R.id.wave_surface);
        if (mWaveView != null) {
            mWaveView.setLineOff(42);
            mWaveView.setZOrderOnTop(true);
            mWaveView.getHolder().setFormat(PixelFormat.TRANSLUCENT);
        }

        mWaveform = findViewById(R.id.wave_form);
        mWaveform.setLineOffset(42);

        mStatView = findViewById(R.id.wave_status);
        mDecibelView = findViewById(R.id.db_meter);
        mResultCard = findViewById(R.id.result_card);
        mZoomBar = findViewById(R.id.wave_zoom_bar);
        mZoomLabel = findViewById(R.id.wave_zoom_label);
        mZoomInBtn = findViewById(R.id.wave_zoom_in);
        mZoomOutBtn = findViewById(R.id.wave_zoom_out);
        mTimeInBtn = findViewById(R.id.wave_time_in);
        mTimeOutBtn = findViewById(R.id.wave_time_out);
        mTimeLabel = findViewById(R.id.wave_time_label);
        mWaveform.setOnViewChangeListener((amplitude, timebase) -> {
            updateZoomLabels();
            if (mProcessCard != null && mProcessCard.getVisibility() == View.VISIBLE
                    && mPreviewRunnable != null) {
                requestProcessPreview();
            }
        });
        mWaveform.setOnSeekListener(msecs -> {
            int target = Math.max(0, Math.min(mPlayFullMillis, msecs));
            mWaveform.setPlayback(target);
            if (mSeekProgress != null) mSeekProgress.setProgress(target);
            setTimeText(mTimeCurrent, target);
            if (mPlayer == null) return;
            mPlayer.seekTo(target);
            handler.removeMessages(MSG_UPDATE_WAV);
            handler.sendEmptyMessage(MSG_UPDATE_WAV);
        });
        mFileInfoCard = findViewById(R.id.file_info_card);
        mFileInfoTitle = findViewById(R.id.file_info_title);
        mFileInfoDetail = findViewById(R.id.file_info_detail);
        mFileInfoHint = findViewById(R.id.file_info_hint);
        mPlayToggleBtn = findViewById(R.id.btn_play_toggle);
        mSpeedBtn = findViewById(R.id.btn_speed);

        mSeekProgress = findViewById(R.id.seek_progress);
        mSeekGain = findViewById(R.id.seek_gain);
        mTimeCurrent = findViewById(R.id.tv_time_current);
        mTimeTotal = findViewById(R.id.tv_time_total);
        mGainLabel = findViewById(R.id.tv_gain);
        mProcessBtn = findViewById(R.id.btn_audio_process);
        if (mProcessBtn != null) {
            mProcessBtn.setOnClickListener(v -> toggleAudioProcessPanel());
        }
        setupAudioProcessPanel();
        mExportBtn = findViewById(R.id.btn_export_audio);
        if (mExportBtn != null) {
            mExportBtn.setOnClickListener(v -> showExportFormatDialog());
        }
        mSaveChk = findViewById(R.id.chk_save_local);
        mSaveConfig = findViewById(R.id.wave_save_config);
        mSavePathText = findViewById(R.id.tv_save_path);
        mRateSpin = findViewById(R.id.sp_sample_rate);
        mChannelSpin = findViewById(R.id.sp_channels);
        mFormatSpin = findViewById(R.id.sp_format);
        mFileNameEdit = findViewById(R.id.et_file_name);
        setupSaveOptions();

        if (mPlayToggleBtn != null) {
            mPlayToggleBtn.setOnClickListener(v -> togglePlayback());
        }
        if (mSpeedBtn != null) {
            mSpeedBtn.setOnClickListener(v -> cycleSpeed());
        }
        if (mSeekProgress != null) {
            mSeekProgress.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override
                public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                    if (!mSeeking) return;
                    setTimeText(mTimeCurrent, progress);
                    // 拖动时波形上的播放指示线跟着走
                    mWaveform.centerOnMillis(progress);
                    mWaveform.setPlayback(progress);
                }

                @Override
                public void onStartTrackingTouch(SeekBar seekBar) {
                    mSeeking = true;
                }

                @Override
                public void onStopTrackingTouch(SeekBar seekBar) {
                    mSeeking = false;
                    mWaveform.centerOnMillis(seekBar.getProgress());
                    mWaveform.setPlayback(seekBar.getProgress());
                    if (mPlayer == null) return;
                    mPlayer.seekTo(seekBar.getProgress());
                    handler.removeMessages(MSG_UPDATE_WAV);
                    handler.sendEmptyMessage(MSG_UPDATE_WAV);
                }
            });
        }
        if (mSeekGain != null) {
            mSeekGain.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override
                public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                    applyGain(progress);
                }

                @Override
                public void onStartTrackingTouch(SeekBar seekBar) { }

                @Override
                public void onStopTrackingTouch(SeekBar seekBar) { }
            });
        }
        // 幅度（Y 轴）缩放：最大 20×
        mZoomInBtn.setOnClickListener(v -> {
            if (mWaveCanvas != null && mWaveCanvas.mIsRecording()) {
                mWaveCanvas.zoomIn(0.25f);
            } else {
                mWaveform.zoomAmplitudeIn();
            }
            updateZoomLabels();
        });
        mZoomOutBtn.setOnClickListener(v -> {
            if (mWaveCanvas != null && mWaveCanvas.mIsRecording()) {
                mWaveCanvas.zoomOut(0.25f);
            } else {
                mWaveform.zoomAmplitudeOut();
            }
        // 时基（X 轴）缩放：一屏时间越短，波形细节越多
            updateZoomLabels();
        });
        mTimeInBtn.setOnClickListener(v -> {
            if (mWaveCanvas != null && mWaveCanvas.mIsRecording()) {
                mWaveCanvas.zoomTimeIn(0.5f);
            } else {
                mWaveform.zoomIn();
            }
            updateZoomLabels();
        });
        mTimeOutBtn.setOnClickListener(v -> {
            if (mWaveCanvas != null && mWaveCanvas.mIsRecording()) {
                mWaveCanvas.zoomTimeOut(0.5f);
            } else {
                mWaveform.zoomOut();
            }
            updateZoomLabels();
        });
        View fitBtn = findViewById(R.id.wave_fit);
        if (fitBtn != null) fitBtn.setOnClickListener(v -> mWaveform.fitToView());
        mFullscreenBtn = findViewById(R.id.wave_fullscreen);
        if (mFullscreenBtn != null) {
            mFullscreenBtn.setOnClickListener(v -> setFullscreenMode(!mFullscreen));
        }

        findViewById(R.id.wave_read).setOnClickListener(view -> {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            // 裸 PCM 常被标成 application/octet-stream，不能只收 audio/*
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            intent.putExtra(Intent.EXTRA_MIME_TYPES,
                    new String[]{"audio/*", "application/octet-stream"});
            pickAudioLauncher.launch(intent);
        });

        mRecordBtn = findViewById(R.id.wave_record);
        mRecordBtn.setOnClickListener(view -> {
            mWaveView.setVisibility(View.VISIBLE);
            mWaveform.setVisibility(View.VISIBLE);
            if (mWaveCanvas != null && mWaveCanvas.mIsRecording()) {
                mRecordBtn.setText(R.string.record);
                mWaveCanvas.setDecibelListener(null);
                mWaveCanvas.stopRecording();
                mWaveCanvas = null;
                if (mDecibelView != null) {
                    // 分贝卡片只在录音中露脸，停下来就收回
                    mDecibelView.reset();
                    mDecibelView.setVisibility(View.GONE);
                }
                mStatView.setVisibility(View.VISIBLE);
                mStatView.setText("");
                mZoomBar.setVisibility(View.GONE);
            } else {
                if (checkAudioPermissions()) {
                    mStatView.setVisibility(View.GONE);
                    mZoomBar.setVisibility(View.VISIBLE);
                    if (mFileInfoCard != null) mFileInfoCard.setVisibility(View.GONE);
                    if (mPlaying && mPlayer != null) {
                        mPlayer.pause();
                        mPlaying = false;
                        handler.removeMessages(MSG_UPDATE_WAV);
                        setPlayButtonText();
                    // 分贝卡片只在录音中露脸（startDrawWave 里会 reset 历史与峰值）
                    }
                    if (mDecibelView != null) mDecibelView.setVisibility(View.VISIBLE);
                    startDrawWave();
                }
            }
        });
    }

    private void setupSaveOptions() {
        SharedPreferences sp = getSharedPreferences(SAVE_PREFS, MODE_PRIVATE);

        ArrayAdapter<String> rateAdapter = new ArrayAdapter<>(this,
                R.layout.item_spinner_wave_selected, rateLabels());
        rateAdapter.setDropDownViewResource(R.layout.item_spinner_dropdown);
        mRateSpin.setAdapter(rateAdapter);
        int rate = sp.getInt(K_SAMPLE_RATE, FREQUENCY);
        for (int i = 0; i < SAMPLE_RATES.length; i++) {
            if (SAMPLE_RATES[i] == rate) mRateSpin.setSelection(i);
        }
        mRateSpin.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(android.widget.AdapterView<?> parent, View view,
                                       int position, long id) {
                getSharedPreferences(SAVE_PREFS, MODE_PRIVATE).edit()
                        .putInt(K_SAMPLE_RATE, SAMPLE_RATES[position]).apply();
            }

            @Override
            public void onNothingSelected(android.widget.AdapterView<?> parent) { }
        });

        ArrayAdapter<String> channelAdapter = new ArrayAdapter<>(this,
                R.layout.item_spinner_wave_selected,
                new String[]{getString(R.string.channel_mono), getString(R.string.channel_stereo)});
        channelAdapter.setDropDownViewResource(R.layout.item_spinner_dropdown);
        mChannelSpin.setAdapter(channelAdapter);
        int channels = sp.getInt(K_CHANNELS, 1);
        mChannelSpin.setSelection(channels == 2 ? 1 : 0);
        mChannelSpin.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(android.widget.AdapterView<?> parent, View view,
                                       int position, long id) {
                getSharedPreferences(SAVE_PREFS, MODE_PRIVATE).edit()
                        .putInt(K_CHANNELS, position == 1 ? 2 : 1).apply();
            }

            @Override
            public void onNothingSelected(android.widget.AdapterView<?> parent) { }
        });
        // 文件格式：WAV（默认）只留一个 wav；PCM 只留裸流。配置后录音不再同时落两个文件
        ArrayAdapter<String> formatAdapter = new ArrayAdapter<>(this,
                R.layout.item_spinner_wave_selected,
                new String[]{getString(R.string.format_wav), getString(R.string.format_pcm)});
        formatAdapter.setDropDownViewResource(R.layout.item_spinner_dropdown);
        mFormatSpin.setAdapter(formatAdapter);
        String fmt = sp.getString(K_SAVE_FORMAT, SAVE_FMT_WAV);
        mFormatSpin.setSelection(SAVE_FMT_PCM.equals(fmt) ? 1 : 0);
        mFormatSpin.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(android.widget.AdapterView<?> parent, View view,
                                       int position, long id) {
                getSharedPreferences(SAVE_PREFS, MODE_PRIVATE).edit()
                        .putString(K_SAVE_FORMAT, position == 1 ? SAVE_FMT_PCM : SAVE_FMT_WAV).apply();
            }

            @Override
            public void onNothingSelected(android.widget.AdapterView<?> parent) { }
        });

        mFileNameEdit.setText(sp.getString(K_FILE_NAME, ""));
        mFileNameEdit.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
            @Override public void afterTextChanged(Editable s) {
                getSharedPreferences(SAVE_PREFS, MODE_PRIVATE).edit()
                        .putString(K_FILE_NAME, s.toString()).apply();
            }
        });

        findViewById(R.id.btn_pick_dir).setOnClickListener(v -> treeLauncher.launch(null));
        findViewById(R.id.btn_dir_default).setOnClickListener(v -> {
            sp.edit().remove(K_SAVE_TREE).putString(K_SAVE_PATH, "").apply();
            updateSavePathText(true);
        });
        updateSavePathText(false);

        boolean enabled = sp.getBoolean(K_SAVE_ENABLED, false);
        mSaveChk.setChecked(enabled);
        mSaveConfig.setVisibility(enabled ? View.VISIBLE : View.GONE);
        mSaveChk.setOnCheckedChangeListener((buttonView, isChecked) -> {
            mSaveConfig.setVisibility(isChecked ? View.VISIBLE : View.GONE);
            getSharedPreferences(SAVE_PREFS, MODE_PRIVATE).edit()
                    .putBoolean(K_SAVE_ENABLED, isChecked).apply();
        });
    }

    /** 去掉非法字符与首尾空白；允许用户输入扩展名，但由格式选项统一决定后缀 */
    private static String safeBaseName(String raw) {
        if (raw == null) return FILE_NAME;
        StringBuilder sb = new StringBuilder();
        for (char ch : raw.trim().toCharArray()) {
            if (ch < 0x20 || ch == '/' || ch == '\\' || ch == ':' || ch == '*'
                    || ch == '?' || ch == '"' || ch == '<' || ch == '>' || ch == '|') continue;
            sb.append(ch);
        }
        String name = sb.toString().trim();
        while (name.startsWith(".")) name = name.substring(1);
        while (name.endsWith(".")) name = name.substring(0, name.length() - 1);
        String lower = name.toLowerCase(Locale.US);
        if (lower.endsWith(".wav") || lower.endsWith(".pcm")) {
            name = name.substring(0, name.length() - 4);
        }
        return name.isEmpty() ? FILE_NAME : name;
    }

    /** 同目录重名时按 -1、-2 顺延，不覆盖已有录音 */
    private static String uniqueFileName(String dir, String base, String ext) {
        File dirFile = new File(dir);
        if (!new File(dirFile, base + ext).exists()) return base;
        for (int i = 1; i < 10000; i++) {
            String candidate = base + "-" + i;
            if (!new File(dirFile, candidate + ext).exists()) return candidate;
        }
        return base + "-" + System.currentTimeMillis();
    }

    private static String[] rateLabels() {
        String[] labels = new String[SAMPLE_RATES.length];
        for (int i = 0; i < SAMPLE_RATES.length; i++) {
            labels[i] = SAMPLE_RATES[i] >= 1000
                    ? SAMPLE_RATES[i] / 1000 + " kHz"
                    : SAMPLE_RATES[i] + " Hz";
        }
        return labels;
    }

    private void initVoiceInput() {
        Button btnSpeak = findViewById(R.id.btn_speak);
        mTvResult = findViewById(R.id.tv_result);

        if (!isSpeechRecognizerAvailable()) {
            if (btnSpeak != null) {
                btnSpeak.setEnabled(false);
            }
            Toast.makeText(this, R.string.speech_not_supported, Toast.LENGTH_SHORT).show();
            return;
        }

        btnSpeak.setOnClickListener(v -> startVoiceInput());
    }

    private boolean checkAudioPermissions() {
        boolean hasRecord = ActivityCompat.checkSelfPermission(this,
                Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        boolean hasStorage = ActivityCompat.checkSelfPermission(this,
                Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;

        if (!hasRecord || !hasStorage) {
            new AlertDialog.Builder(this)
                    .setMessage(R.string.permission_audio_storage)
                    .setPositiveButton(android.R.string.yes, (dialog, which) -> {
                        dialog.dismiss();
                        Toast.makeText(this, R.string.enable_storage_record_permission, Toast.LENGTH_SHORT).show();
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            settingsLauncher.launch(new Intent(
                                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    Uri.parse("package:" + getPackageName())));
                        }
                    })
                    .setNegativeButton(android.R.string.no, (dialog, which) -> dialog.dismiss())
                    .show();
            return false;
        }
        return true;
    }
    // ---------- 音频文件加载 & 播放 ----------

    /** 解码器抽象：容器走 MediaExtractor，裸 PCM 走 createPcm */
    private interface SoundLoader {
        SoundRecord load() throws Exception;
    }

    private void loadWaveFile(String filePath) {
        // 裸 PCM 没有文件头，必须问清采样率/声道；其余格式按魔数识别的扩展名交给 MediaExtractor
        Log.i(TAG, "loadWaveFile path=" + filePath);
        if (filePath.toLowerCase(Locale.ROOT).endsWith(".pcm")) {
            showPcmFormatPicker(filePath);
            return;
        }
        startAudioLoad(() -> SoundRecord.create(filePath, fraction -> {
            updateTask("load", (int) (fraction * 100));
            return mLoadingKeepGoing;
        }));
    }

    private void loadPcmFile(String path, int sampleRate, int channels) {
        Log.i(TAG, "loadPcmFile path=" + path + " rate=" + sampleRate + " ch=" + channels);
        startAudioLoad(() -> SoundRecord.createPcm(path, sampleRate, channels, fraction -> {
            updateTask("load", (int) (fraction * 100));
            return mLoadingKeepGoing;
        }));
    }

    /** 选择裸 PCM 的采样率/声道（文件里没有这些信息，选错了只会音高/速度不对） */
    private void showPcmFormatPicker(String path) {
        final int[] rates = {16000, 44100, 48000, 8000};
        final int[] channels = {1, 1, 2, 1};
        String[] items = {
                "16 kHz · 单声道（录音默认）",
                "44.1 kHz · 单声道（CD）",
                "48 kHz · 立体声（视频音轨）",
                "8 kHz · 单声道（电话音质）"
        };
        final int[] picked = {0};
        new AlertDialog.Builder(this)
                .setTitle(R.string.pcm_format_title)
                .setMessage(R.string.pcm_format_message)
                .setSingleChoiceItems(items, 0, (dialog, which) -> picked[0] = which)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton("加载", (dialog, which) ->
                        loadPcmFile(path, rates[picked[0]], channels[picked[0]]))
                .show();
    }

    /** 容器与 PCM 共用的后台加载 + UI 落地 */
    private void startAudioLoad(SoundLoader loader) {
        Log.i(TAG, "startAudioLoad begin");
        mLoadingKeepGoing = true;
        beginTask("load", "加载", 0, this::cancelAudioLoad);
        mLoadSoundFileThread = new Thread(() -> {
            try {
                SoundRecord record = loader.load();
                if (!mLoadingKeepGoing) return;
                if (record == null) {
                    Log.e(TAG, "startAudioLoad: decode returned null");
                    handler.sendMessage(handler.obtainMessage(MSG_UPDATE_STATUS,
                            "unsupported audio format"));
                    return;
                }
                Log.i(TAG, "decoded type=" + record.getFiletype() + " samples="
                        + record.getNumSamples() + " rate=" + record.getSampleRate()
                        + " ch=" + record.getChannels());
                SamplePlayer player = new SamplePlayer(record);
                if (!mLoadingKeepGoing) {
                    player.release();
                    return;
                }
                mPlayer = player;
                runOnUiThread(() -> {
                    mSoundRecord = record;
                    mWaveform.setSoundFile(record);
                    DisplayMetrics metrics = new DisplayMetrics();
                    getWindowManager().getDefaultDisplay().getMetrics(metrics);
                    mDensity = metrics.density;
                    mWaveform.recomputeHeights(mDensity);
                    mWaveView.setVisibility(View.INVISIBLE);
                    mWaveform.setVisibility(View.VISIBLE);
                    showFileInfo(record);
                    applyGain(mSeekGain != null ? mSeekGain.getProgress() : 100);
                    if (mPlayer != null) mPlayer.setSpeed(mPlaySpeed);
                    playWaveAudio(0);
                });
            } catch (final Exception e) {
                if (mLoadingKeepGoing) {
                    Log.e(TAG, "startAudioLoad failed", e);
                    handler.sendMessage(handler.obtainMessage(MSG_UPDATE_STATUS, e.toString()));
                }
            } finally {
                endTask("load");
            }
        });
        mLoadSoundFileThread.start();
    }

    /** 取消正在进行的音频加载 */
    private void cancelAudioLoad() {
        if (!mLoadingKeepGoing) return;
        mLoadingKeepGoing = false;
        if (mLoadSoundFileThread != null) mLoadSoundFileThread.interrupt();
        endTask("load");
    }

    /** 显示文件信息与播放控制 */
    @SuppressLint("SetTextI18n")
    private void showFileInfo(SoundRecord record) {
        if (mFileInfoCard == null) return;
        mFileInfoCard.setVisibility(View.VISIBLE);
        if (mProcessCard != null) mProcessCard.setVisibility(View.GONE);
        View voiceArea = findViewById(R.id.voice_area);
        View saveBox = findViewById(R.id.wave_save_box);
        if (voiceArea != null) voiceArea.setVisibility(View.VISIBLE);
        if (saveBox != null) saveBox.setVisibility(View.VISIBLE);
        if (mProcessBtn != null) mProcessBtn.setText(R.string.audio_process_title);
        if (mPreviewRunnable != null) mWaveform.removeCallbacks(mPreviewRunnable);
        mPreviewSeq++;
        mWaveform.clearPreviewEnvelope();
        if (mZoomBar != null) mZoomBar.setVisibility(View.VISIBLE);
        if (mSeekGain != null && mSeekGain.getProgress() == 0) {
            mSeekGain.setProgress(100);
        }
        if (mProcessBtn != null) mProcessBtn.setEnabled(true);
        if (mExportBtn != null) mExportBtn.setEnabled(true);
        if (mFileInfoTitle != null) {
            mFileInfoTitle.setText(getString(R.string.audio_file_title,
                    record.getFiletype().toUpperCase(Locale.ROOT)));
        }
        if (mFileInfoDetail != null) {
            float seconds = record.getSampleRate() > 0
                    ? (float) record.getNumSamples() / record.getSampleRate() : 0f;
            int total = Math.round(seconds);
            String duration = String.format(Locale.getDefault(), "%02d:%02d", total / 60, total % 60);
            mFileInfoDetail.setText(String.format(Locale.getDefault(),
                    "时长 %s · %d Hz · %d 声道 · %d 采样",
                    duration, record.getSampleRate(), record.getChannels(), record.getNumSamples()));
        }
        if (mFileInfoHint != null) {
            mFileInfoHint.setText(R.string.wave_hint);
        }
        int totalMs = mWaveform.pixelsToMillisecsTotal();
        if (mSeekProgress != null) {
            mSeekProgress.setMax(Math.max(1, totalMs));
            mSeekProgress.setProgress(0);
        }
        setTimeText(mTimeCurrent, 0);
        setTimeText(mTimeTotal, totalMs);
        mPlaying = false;
        mSeeking = false;
        setPlayButtonText();
    }

    private static void setTimeText(TextView view, int msecs) {
        if (view == null) return;
        int secs = Math.max(0, msecs) / 1000;
        view.setText(String.format(Locale.getDefault(), "%02d:%02d", secs / 60, secs % 60));
    }

    private void setPlayButtonText() {
        if (mPlayToggleBtn != null) {
            mPlayToggleBtn.setText(mPlaying ? "⏸ 暂停" : "▶ 播放");
        }
    }

    /** 播放 / 暂停切换；拖动进度条不影响这里的状态 */
    private void togglePlayback() {
        if (mPlayer == null || mFileInfoCard == null
                || mFileInfoCard.getVisibility() != View.VISIBLE) return;
        if (mPlaying) {
            mPlayer.pause();
            mPlaying = false;
            handler.removeMessages(MSG_UPDATE_WAV);
        } else {
            mPlayer.start();
            mPlaying = true;
            handler.removeMessages(MSG_UPDATE_WAV);
            handler.sendEmptyMessage(MSG_UPDATE_WAV);
        }
        setPlayButtonText();
    }

    /** 倍速循环 1× → 2× → 0.5×，播放指示线由 SamplePlayer 的进度自然反映 */
    private void cycleSpeed() {
        float[] speeds = {1f, 2f, 0.5f};
        int current = 0;
        for (int i = 0; i < speeds.length; i++) {
            if (Math.abs(speeds[i] - mPlaySpeed) < 0.01f) {
                current = i;
                break;
            }
        }
        mPlaySpeed = speeds[(current + 1) % speeds.length];
        if (mPlayer != null) mPlayer.setSpeed(mPlaySpeed);
        if (mSpeedBtn != null) {
            mSpeedBtn.setText(getString(R.string.audio_speed_format, mPlaySpeed));
        }
    }

    /**
     * 音量 0~100% 控制播放增益；波形显示增益允许放大到 200%，
     * 所以波形高度会直接跟着滑杆变化，方便看安静片段。
     * 音量 0~100% 控制播放增益；波形显示增益可放大到 1000%，
     * 方便查看降噪/滤波后变小的片段，超过画布高度的部分会被裁切。
     */
    private void applyGain(int percent) {
        float gain = percent / 100f;
        if (mPlayer != null) mPlayer.setVolume(Math.min(1f, gain));
        mWaveform.setDisplayGain(gain);
        if (mGainLabel != null) {
            mGainLabel.setText(String.format(Locale.getDefault(), "%d%%", percent));
        }
    }

    /** 滤波类型顺序与 dialog_audio_process.xml 的 entries 保持一致 */
    private static final AudioProcessor.FilterType[] FILTER_TYPES = {
            AudioProcessor.FilterType.NONE,
            AudioProcessor.FilterType.LOW_PASS,
            AudioProcessor.FilterType.HIGH_PASS,
            AudioProcessor.FilterType.BAND_PASS
    };

    /** 处理面板内嵌在文件卡片里，只初始化一次控制器 */
    private void setupAudioProcessPanel() {
        mProcessCard = findViewById(R.id.audio_process_card);
        mProcessPanel = findViewById(R.id.audio_process_panel);
        if (mProcessPanel == null) return;

        final AudioPreviewView previewView = mProcessPanel.findViewById(R.id.audio_preview);
        mPreviewPlayBtn = mProcessPanel.findViewById(R.id.btn_audio_preview_play);
        if (mPreviewPlayBtn != null) {
            mPreviewPlayBtn.setOnClickListener(v -> togglePreviewPlayback());
        }
        final Spinner filterSpin = mProcessPanel.findViewById(R.id.sp_audio_filter);
        final SeekBar cutoffBar = mProcessPanel.findViewById(R.id.seek_audio_cutoff);
        final TextView cutoffLabel = mProcessPanel.findViewById(R.id.tv_audio_cutoff);
        final SwitchMaterial denoiseSwitch = mProcessPanel.findViewById(R.id.switch_audio_denoise);
        final SeekBar strengthBar = mProcessPanel.findViewById(R.id.seek_audio_strength);
        final TextView strengthLabel = mProcessPanel.findViewById(R.id.tv_audio_strength);
        final SwitchMaterial voiceSwitch = mProcessPanel.findViewById(R.id.switch_audio_voice);
        final SeekBar voiceStrengthBar = mProcessPanel.findViewById(R.id.seek_audio_voice_strength);
        final TextView voiceStrengthLabel = mProcessPanel.findViewById(R.id.tv_audio_voice_strength);
        final SwitchMaterial repeatSwitch = mProcessPanel.findViewById(R.id.switch_audio_repeat);
        final SeekBar repeatStrengthBar = mProcessPanel.findViewById(R.id.seek_audio_repeat_strength);
        final TextView repeatStrengthLabel = mProcessPanel.findViewById(R.id.tv_audio_repeat_strength);
        final SwitchMaterial highFreqSwitch = mProcessPanel.findViewById(R.id.switch_audio_high_freq);
        final SeekBar highFreqStrengthBar =
                mProcessPanel.findViewById(R.id.seek_audio_high_freq_strength);
        final TextView highFreqStrengthLabel =
                mProcessPanel.findViewById(R.id.tv_audio_high_freq_strength);
        final SwitchMaterial gainSwitch = mProcessPanel.findViewById(R.id.switch_audio_gain);
        final SeekBar gainBar = mProcessPanel.findViewById(R.id.seek_audio_gain);
        final TextView gainLabel = mProcessPanel.findViewById(R.id.tv_audio_gain_value);
        MaterialButton applyBtn = mProcessPanel.findViewById(R.id.btn_audio_process_apply);
        MaterialButton closeBtn = mProcessPanel.findViewById(R.id.btn_audio_process_close);

        filterSpin.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(android.widget.AdapterView<?> parent, View itemView,
                                       int position, long id) {
                requestProcessPreview();
            }

            @Override
            public void onNothingSelected(android.widget.AdapterView<?> parent) { }
        });
        denoiseSwitch.setOnCheckedChangeListener(
                (CompoundButton buttonView, boolean isChecked) -> requestProcessPreview());
        voiceSwitch.setOnCheckedChangeListener(
                (CompoundButton buttonView, boolean isChecked) -> requestProcessPreview());
        repeatSwitch.setOnCheckedChangeListener(
                (CompoundButton buttonView, boolean isChecked) -> requestProcessPreview());
        highFreqSwitch.setOnCheckedChangeListener(
                (CompoundButton buttonView, boolean isChecked) -> requestProcessPreview());
        gainSwitch.setOnCheckedChangeListener(
                (CompoundButton buttonView, boolean isChecked) -> requestProcessPreview());

        gainLabel.setText(getString(R.string.audio_process_gain_value,
                gainBar.getProgress() / 100f));
        voiceStrengthLabel.setText(getString(R.string.audio_process_strength_value,
                voiceStrengthBar.getProgress()));
        repeatStrengthLabel.setText(getString(R.string.audio_process_strength_value,
                repeatStrengthBar.getProgress()));
        highFreqStrengthLabel.setText(getString(R.string.audio_process_strength_value,
                highFreqStrengthBar.getProgress()));

        SeekBar.OnSeekBarChangeListener previewListener = new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (seekBar == cutoffBar) {
                    cutoffLabel.setText(getString(R.string.audio_process_cutoff_value,
                            cutoffFromProgress(progress, mSoundRecord.getSampleRate())));
                } else if (seekBar == repeatStrengthBar) {
                    repeatStrengthLabel.setText(getString(R.string.audio_process_strength_value,
                            progress));
                } else if (seekBar == voiceStrengthBar) {
                    voiceStrengthLabel.setText(getString(R.string.audio_process_strength_value,
                            progress));
                } else if (seekBar == highFreqStrengthBar) {
                    highFreqStrengthLabel.setText(getString(R.string.audio_process_strength_value,
                            progress));
                } else if (seekBar == gainBar) {
                    gainLabel.setText(getString(R.string.audio_process_gain_value,
                            progress / 100f));
                } else {
                    strengthLabel.setText(getString(R.string.audio_process_strength_value,
                            progress));
                }
                requestProcessPreview();
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) { }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) { }
        };
        cutoffBar.setOnSeekBarChangeListener(previewListener);
        strengthBar.setOnSeekBarChangeListener(previewListener);
        voiceStrengthBar.setOnSeekBarChangeListener(previewListener);
        repeatStrengthBar.setOnSeekBarChangeListener(previewListener);
        highFreqStrengthBar.setOnSeekBarChangeListener(previewListener);
        gainBar.setOnSeekBarChangeListener(previewListener);

        if (applyBtn != null) {
            applyBtn.setOnClickListener(v -> applyAudioProcessing(
                    buildProcessOptions(filterSpin, cutoffBar, denoiseSwitch, strengthBar,
                    voiceSwitch, voiceStrengthBar, repeatSwitch, repeatStrengthBar,
                    highFreqSwitch, highFreqStrengthBar, gainSwitch, gainBar)));
        }
        if (closeBtn != null) closeBtn.setOnClickListener(v -> toggleAudioProcessPanel());

        mPreviewRunnable = () -> {
            if (mPreviewBeforeEnv == null) {
                prepareProcessPreviewAsync(this::runPendingPreview);
            } else {
                runPendingPreview();
            }
        };
        mPendingPreview = () -> refreshProcessPreview(previewView, mPreviewBeforeEnv,
                buildProcessOptions(filterSpin, cutoffBar, denoiseSwitch, strengthBar,
                voiceSwitch, voiceStrengthBar, repeatSwitch, repeatStrengthBar,
                highFreqSwitch, highFreqStrengthBar, gainSwitch, gainBar),
                mPreviewStartMs, mPreviewEndMs);
    }

    private void toggleAudioProcessPanel() {
        if (mProcessCard == null || mSoundRecord == null) return;
        boolean show = mProcessCard.getVisibility() != View.VISIBLE;
        if (show && mPlayer != null && mPlayer.isPlaying()) {
            mPlayer.pause();
            mPlaying = false;
            handler.removeMessages(MSG_UPDATE_WAV);
            setPlayButtonText();
        }
        mProcessCard.setVisibility(show ? View.VISIBLE : View.GONE);
        if (mFileInfoCard != null) mFileInfoCard.setVisibility(show ? View.GONE : View.VISIBLE);
        View voiceArea = findViewById(R.id.voice_area);
        View saveBox = findViewById(R.id.wave_save_box);
        View readBtn = findViewById(R.id.wave_read);
        View recordBtn = findViewById(R.id.wave_record);
        View saveLocal = findViewById(R.id.chk_save_local);
        if (voiceArea != null) voiceArea.setVisibility(show ? View.GONE : View.VISIBLE);
        if (saveBox != null) saveBox.setVisibility(show ? View.GONE : View.VISIBLE);
        if (readBtn != null) readBtn.setVisibility(show ? View.GONE : View.VISIBLE);
        if (recordBtn != null) recordBtn.setVisibility(show ? View.GONE : View.VISIBLE);
        if (saveLocal != null) saveLocal.setVisibility(show ? View.GONE : View.VISIBLE);
        if (mProcessBtn != null) {
            mProcessBtn.setText(show ? R.string.audio_process_close : R.string.audio_process_title);
        }
        if (show) {
            mWaveform.post(() -> {
                if (mProcessCard == null || mProcessCard.getVisibility() != View.VISIBLE) return;
                mPreviewBeforeEnv = null;
                prepareProcessPreviewAsync(this::runPendingPreview);
            });
        } else {
            stopPreviewPlayback();
            mWaveform.removeCallbacks(mPreviewRunnable);
            mPreviewSeq++;
            mWaveform.clearPreviewEnvelope();
        }
    }

    /** 主线程只取范围并派发，拷贝片段与建包络放到后台线程，避免 ANR */
    private void prepareProcessPreviewAsync(Runnable onReady) {
        if (mSoundRecord == null || mProcessPanel == null) {
            Log.w(TAG, "prepare preview skipped: record=" + (mSoundRecord != null)
                    + " panel=" + (mProcessPanel != null));
            handler.sendMessage(handler.obtainMessage(MSG_UPDATE_STATUS, "预览面板未就绪"));
            return;
        }
        int[] range = mWaveform.getVisibleRangeMs();
        final int startMs = range[0];
        final int endMs = range[1];
        Log.i(TAG, "prepare preview range=" + startMs + "~" + endMs
                + " width=" + mWaveform.getMeasuredWidth());
        if (endMs <= startMs) return;
        final SoundRecord record = mSoundRecord;
        final int gen = ++mPreviewGen;
        final File src = new File(getCacheDir(), "wave_preview_src_" + gen + ".pcm");
        final File dst = new File(getCacheDir(), "wave_preview_proc_" + gen + ".pcm");

        new Thread(() -> {
            try {
                try (OutputStream out = new FileOutputStream(src)) {
                    record.writePcmRangeTo(out, startMs, endMs);
                }
                short[][] beforeEnv = AudioPreviewView.buildEnvelope(src, 512);
                runOnUiThread(() -> {
                    if (isFinishing() || gen != mPreviewGen) {
                        src.delete();
                        dst.delete();
                        return;
                    }
                    mPreviewStartMs = startMs;
                    mPreviewEndMs = endMs;
                    mPreviewSource = src;
                    mPreviewProcessed = dst;
                    mPreviewBeforeEnv = beforeEnv;
                    AudioPreviewView previewView = mProcessPanel.findViewById(R.id.audio_preview);
                    if (previewView != null) {
                        previewView.setData(beforeEnv[0], beforeEnv[1],
                                beforeEnv[0], beforeEnv[1]);
                    }
                    if (onReady != null) onReady.run();
                });
            } catch (Throwable t) {
                Log.w(TAG, "prepare preview failed", t);
                src.delete();
                dst.delete();
                String msg = t.getMessage() == null ? t.toString() : t.getMessage();
                handler.sendMessage(handler.obtainMessage(MSG_UPDATE_STATUS, "预览失败：" + msg));
            }
        }, "audio-preview-prepare").start();
    }

    private AudioProcessor.Options buildProcessOptions(Spinner filterSpin, SeekBar cutoffBar,
                                                       SwitchMaterial denoiseSwitch,
                                                       SeekBar strengthBar,
                                                       SwitchMaterial voiceSwitch,
                                                       SeekBar voiceStrengthBar,
                                                       SwitchMaterial repeatSwitch,
                                                       SeekBar repeatStrengthBar,
                                                       SwitchMaterial highFreqSwitch,
                                                       SeekBar highFreqStrengthBar,
                                                       SwitchMaterial gainSwitch,
                                                       SeekBar gainBar) {
        AudioProcessor.Options options = new AudioProcessor.Options();
        options.denoise = denoiseSwitch.isChecked();
        options.denoiseStrength = strengthBar.getProgress() / 100f;
        options.enhanceVoice = voiceSwitch != null && voiceSwitch.isChecked();
        options.voiceStrength = voiceStrengthBar != null
                ? voiceStrengthBar.getProgress() / 100f : 0.6f;
        options.removeRepeat = repeatSwitch.isChecked();
        options.repeatStrength = repeatStrengthBar.getProgress() / 100f;
        options.removeHighFreqRepeat = highFreqSwitch != null && highFreqSwitch.isChecked();
        options.highFreqRepeatStrength = highFreqStrengthBar != null
                ? highFreqStrengthBar.getProgress() / 100f : 0.6f;
        options.adjustGain = gainSwitch != null && gainSwitch.isChecked();
        options.gainFactor = gainBar != null
                ? Math.max(0.1f, gainBar.getProgress() / 100f) : 1.0f;
        options.filterType = FILTER_TYPES[Math.max(0, Math.min(FILTER_TYPES.length - 1,
                filterSpin.getSelectedItemPosition()))];
        options.cutoffHz = cutoffFromProgress(cutoffBar.getProgress(),
                mSoundRecord.getSampleRate());
        return options;
    }

    private void requestProcessPreview() {
        if (mPreviewRunnable == null) return;
        mWaveform.removeCallbacks(mPreviewRunnable);
        mWaveform.postDelayed(mPreviewRunnable, 180);
    }

    /** 块拷贝/建包络完成后在主线程触发的预览处理 */
    private void runPendingPreview() {
        if (mPendingPreview != null) mPendingPreview.run();
    }

    private void stopPreviewPlayback() {
        handler.removeCallbacks(mPreviewProgressRunnable);
        if (mProcessPanel != null) {
            AudioPreviewView preview = mProcessPanel.findViewById(R.id.audio_preview);
            if (preview != null) preview.setPlayProgress(-1f);
        }
        if (mPreviewPlayer != null) {
            mPreviewPlayer.setOnCompletionListener(null);
            mPreviewPlayer.release();
            mPreviewPlayer = null;
        }
        if (mPreviewPlayBtn != null) {
            mPreviewPlayBtn.setText(R.string.audio_preview_play);
            mPreviewPlayBtn.setEnabled(mPreviewPlayPcm != null && mPreviewPlayPcm.length > 0);
        }
    }

    private void togglePreviewPlayback() {
        if (mPreviewPlayer != null && mPreviewPlayer.isPlaying()) {
            stopPreviewPlayback();
            return;
        }
        if (mPreviewPlayPcm == null || mPreviewPlayPcm.length == 0) return;
        stopPreviewPlayback();
        mPreviewPlayer = new SamplePlayer(mPreviewPlayPcm,
                mPreviewPlaySampleRate, mPreviewPlayChannels);
        mPreviewPlayer.setOnCompletionListener(() -> runOnUiThread(this::stopPreviewPlayback));
        mPreviewPlayer.start();
        handler.removeCallbacks(mPreviewProgressRunnable);
        handler.post(mPreviewProgressRunnable);
        if (mPreviewPlayBtn != null) {
            mPreviewPlayBtn.setText(R.string.audio_preview_stop);
            mPreviewPlayBtn.setEnabled(true);
        }
    }

    /** 在后台用当前参数处理预览片段，只更新对话框里的对比波形。 */
    private void refreshProcessPreview(AudioPreviewView previewView, short[][] beforeEnv,
                                       AudioProcessor.Options options,
                                       int startMs, int endMs) {
        stopPreviewPlayback();
        mPreviewPlayPcm = null;
        if (mPreviewSource == null || mPreviewProcessed == null || mSoundRecord == null) return;
        final File src = mPreviewSource;
        final File dst = mPreviewProcessed;
        final int seq = ++mPreviewSeq;
        final File taskSrc = new File(getCacheDir(), "wave_task_src_" + seq + ".pcm");
        final File taskDst = new File(getCacheDir(), "wave_task_proc_" + seq + ".pcm");
        final int sampleRate = mSoundRecord.getSampleRate();
        final int channels = mSoundRecord.getChannels();
        final int startSample = (int) ((long) startMs * sampleRate / 1000);
        beginTask("preview", getString(R.string.audio_preview_working_name), 0,
                () -> {
                    mPreviewSeq++;
                    endTask("preview");
                });
        mPreviewThread = new Thread(() -> {
            try {
                try (InputStream in = new FileInputStream(src);
                     OutputStream out = new FileOutputStream(taskSrc)) {
                    byte[] buf = new byte[64 * 1024];
                    int len;
                    while ((len = in.read(buf)) > 0) out.write(buf, 0, len);
                }
                try (InputStream in = new FileInputStream(taskSrc);
                     OutputStream out = new FileOutputStream(taskDst)) {
                    byte[] buf = new byte[64 * 1024];
                    int len;
                    while ((len = in.read(buf)) > 0) out.write(buf, 0, len);
                }
                boolean ok = AudioProcessor.process(taskDst.getAbsolutePath(),
                        sampleRate, channels, options,                         fraction -> {
                            if (seq != mPreviewSeq || isFinishing()) return false;
                            updateTask("preview", (int) (fraction * 100));
                            return true;
                        });
                Log.i(TAG, "preview process ok=" + ok + " seq=" + seq
                        + " current=" + mPreviewSeq + " bytes=" + taskDst.length());
                if (!ok || seq != mPreviewSeq || isFinishing()) return;
                short[][] afterEnv = AudioPreviewView.buildEnvelope(taskDst, 512);
                byte[] bytes = new byte[(int) taskDst.length()];
                try (InputStream in = new FileInputStream(taskDst)) {
                    int off = 0;
                    int len;
                    while (off < bytes.length && (len = in.read(bytes, off, bytes.length - off)) > 0) {
                        off += len;
                    }
                }
                ByteBuffer buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
                short[] pcm = new short[bytes.length / 2];
                buffer.asShortBuffer().get(pcm);
                runOnUiThread(() -> {
                    Log.i(TAG, "preview ui update seq=" + seq + " current=" + mPreviewSeq);
                    if (seq == mPreviewSeq && !isFinishing()) {
                        previewView.setData(beforeEnv[0], beforeEnv[1],
                                afterEnv[0], afterEnv[1]);
                        mWaveform.setPreviewEnvelope(afterEnv[0], afterEnv[1],
                                startMs, endMs);
                        mWaveform.setPreviewPcm(pcm, startSample, channels);
                        mPreviewPlayPcm = pcm;
                        mPreviewPlaySampleRate = sampleRate;
                        mPreviewPlayChannels = channels;
                        if (mPreviewPlayBtn != null) mPreviewPlayBtn.setEnabled(true);
                        endTask("preview");
                    }
                });
            } catch (Throwable t) {
                Log.w(TAG, "process preview failed", t);
            } finally {
                endTask("preview");
                if (taskSrc.exists()) taskSrc.delete();
                if (taskDst.exists()) taskDst.delete();
            }
        }, "audio-preview");
        mPreviewThread.start();
    }

    /** 100Hz ~ min(12kHz, Nyquist-100Hz)，按指数映射，低频端更好调 */
    private static int cutoffFromProgress(int progress, int sampleRate) {
        double maxHz = Math.max(200.0, Math.min(12000.0, sampleRate / 2.0 - 100.0));
        double hz = 100.0 * Math.pow(maxHz / 100.0, progress / 100.0);
        return Math.max(100, Math.min((int) Math.round(hz), (int) maxHz));
    }

    /** 后台处理样本；处理期间停掉旧播放器，结束后重建播放器与波形。 */
    private void applyAudioProcessing(AudioProcessor.Options options) {
        final SoundRecord record = mSoundRecord;
        if (record == null) return;

        if (mPlayer != null) {
            mPlayer.release();
            mPlayer = null;
        }
        mPlaying = false;
        handler.removeMessages(MSG_UPDATE_WAV);
        setPlayButtonText();
        if (mProcessBtn != null) mProcessBtn.setEnabled(false);
        if (mExportBtn != null) mExportBtn.setEnabled(false);
        mProcessingKeepGoing = true;
        beginTask("process", getString(R.string.audio_process_title), 0,
                this::cancelAudioProcessing);

        mProcessThread = new Thread(() -> {
            boolean done = false;
            String failure = null;
            try {
                done = record.processAudio(options, fraction -> {
                    if (!mProcessingKeepGoing) return false;
                    updateTask("process", (int) (fraction * 100));
                    return true;
                }, getCacheDir());
            } catch (Throwable t) {
                if (!mProcessingKeepGoing) {
                    Log.i(TAG, "process audio cancelled", t);
                } else {
                    Log.e(TAG, "process audio failed", t);
                    failure = getString(R.string.audio_process_failed, t.toString());
                }
            }

            final boolean finished = done;
            final String error = failure;
            runOnUiThread(() -> {
                if (isFinishing()) return;
                rebuildAudioViews(record);
                endTask("process");
                String status = error != null ? error : getString(finished
                        ? R.string.audio_process_done
                        : R.string.audio_process_cancelled);
                handler.sendMessage(handler.obtainMessage(MSG_UPDATE_STATUS, status));
            });
        }, "audio-process");
        mProcessThread.start();
    }

    /** 取消正在进行的音频处理：native 回调下次检查标志时终止，不 interrupt 线程以免打断 NIO 通道 */
    private void cancelAudioProcessing() {
        if (!mProcessingKeepGoing) return;
        mProcessingKeepGoing = false;
        endTask("process");
    }

    private void rebuildAudioViews(SoundRecord record) {
        mPlayer = new SamplePlayer(record);
        mPlayer.setSpeed(mPlaySpeed);
        applyGain(mSeekGain != null ? mSeekGain.getProgress() : 100);
        mWaveform.setSoundFile(record);
        mWaveform.recomputeHeights(mDensity);
        showFileInfo(record);
        playWaveAudio(0);
    }

    private void showExportFormatDialog() {
        if (mSoundRecord == null || isFinishing()) return;
        final int[] picked = {0};
        new AlertDialog.Builder(this)
                .setTitle(R.string.audio_export_format_title)
                .setSingleChoiceItems(R.array.audio_export_formats, 0,
                        (dialog, which) -> picked[0] = which)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.audio_export_title, (dialog, which) -> {
                    mExportWav = picked[0] == 0;
                    Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType(mExportWav ? "audio/wav" : "application/octet-stream");
                    intent.putExtra(Intent.EXTRA_TITLE,
                            mExportWav ? "audio_processed.wav" : "audio_processed.pcm");
                    exportLauncher.launch(intent);
                })
                .show();
    }

    /** 把当前（可能已处理的）样本导出到用户选择的文档位置。 */
    private void exportAudioTo(Uri uri, boolean wav) {
        final SoundRecord record = mSoundRecord;
        if (record == null) return;
        if (mExportBtn != null) mExportBtn.setEnabled(false);
        if (mProcessBtn != null) mProcessBtn.setEnabled(false);
        mExportingKeepGoing = true;
        beginTask("export", getString(R.string.audio_export_title), 0,
                this::cancelAudioExport);

        mExportThread = new Thread(() -> {
            try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                if (out == null) throw new java.io.IOException("无法打开目标文件");
                SoundRecord.ProgressListener progress = fraction -> {
                    if (!mExportingKeepGoing) return false;
                    updateTask("export", (int) (fraction * 100));
                    return true;
                };
                if (wav) {
                    record.writeWavTo(out, progress);
                } else {
                    record.writePcmTo(out, progress);
                }
                runOnUiThread(() -> {
                    if (isFinishing()) return;
                    endTask("export");
                    handler.sendMessage(handler.obtainMessage(MSG_UPDATE_STATUS,
                            getString(R.string.audio_export_done)));
                });
            } catch (Throwable t) {
                Log.e(TAG, "export audio failed", t);
                runOnUiThread(() -> {
                    endTask("export");
                    handler.sendMessage(handler.obtainMessage(MSG_UPDATE_STATUS,
                            getString(R.string.audio_export_failed, t.toString())));
                });
            } finally {
                endTask("export");
                runOnUiThread(() -> {
                    if (isFinishing()) return;
                    if (mExportBtn != null) mExportBtn.setEnabled(true);
                    if (mProcessBtn != null) mProcessBtn.setEnabled(true);
                });
            }
        }, "audio-export");
        mExportThread.start();
    }

    /** 取消正在进行的导出：progress 回调下次检查标志时终止写入 */
    private void cancelAudioExport() {
        if (!mExportingKeepGoing) return;
        mExportingKeepGoing = false;
        endTask("export");
    }

    /**
     * 取 SAF 文档的真实文件名。
     *
     * uri.getLastPathSegment() 在 DocumentsProvider 下往往是 "audio:1234" 这种文档 id，
     * 不含 ".pcm"，裸 PCM 就会被误判成 wav 走 MediaExtractor 而失败。
     */
    private String queryDisplayName(Uri uri) {
        String name = null;
        try {
            Cursor c = getContentResolver().query(uri,
                    new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null);
            if (c != null) {
                try {
                    if (c.moveToFirst()) {
                        int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                        if (idx >= 0) name = c.getString(idx);
                    }
                } finally {
                    c.close();
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "queryDisplayName failed", e);
        }
        if (TextUtils.isEmpty(name)) {
            String last = uri.getLastPathSegment();
            if (last != null) {
                try {
                    name = java.net.URLDecoder.decode(last, "UTF-8");
                } catch (Exception ignored) {
                    name = last;
                }
            }
        }
        Log.i(TAG, "queryDisplayName=" + name + " uri=" + uri);
        return name;
    }

    /** 从 content URI 复制音频文件到缓存目录，返回绝对路径。优先用文件名后缀，其次靠魔数 */
    /** 从 content URI 流式复制音频文件到缓存目录，返回绝对路径。优先用文件名后缀，其次靠魔数 */
    private String copyUriToFile(Uri uri, String displayName) {
            // 读取所有数据到内存
        try (InputStream is = getContentResolver().openInputStream(uri)) {
            if (is == null) return null;

            byte[] header = new byte[8];
            int headerLen = 0;
            while (headerLen < header.length) {
                int n = is.read(header, headerLen, header.length - headerLen);
                if (n < 0 || n == 0) break;
                headerLen += n;
            }
            if (headerLen == 0) return null;
            // 裸 PCM 没有魔数，只能看文件名；其余类型靠文件头识别
            String lowerName = displayName == null ? "" : displayName.toLowerCase(Locale.ROOT);
            String ext = lowerName.contains(".pcm") ? ".pcm" : detectAudioExtension(header, headerLen);
            File tempFile = new File(getCacheDir(), "picked_audio_"
                    + System.currentTimeMillis() + ext);

            long total = 0;
            try (FileOutputStream fos = new FileOutputStream(tempFile)) {
                fos.write(header, 0, headerLen);
                total += headerLen;
                byte[] buf = new byte[64 * 1024];
                int len;
                while ((len = is.read(buf)) > 0) {
                    fos.write(buf, 0, len);
                    total += len;
                }
            }
            Log.i(TAG, "copyUriToFile name=" + displayName + " ext=" + ext
                    + " bytes=" + total);
            return tempFile.getAbsolutePath();
        } catch (Exception e) {
            Log.w(TAG, "copyUriToFile failed", e);
            return null;
        }
    }

    /** 根据文件头魔数检测音频类型，返回带 . 的扩展名 */
        // WAV: "RIFF"
    private static String detectAudioExtension(byte[] data, int length) {
        if (length < 4) return ".wav";
        if (data[0] == 'R' && data[1] == 'I' && data[2] == 'F' && data[3] == 'F') {
            return ".wav";
        // OGG: "OggS"
        }
        if (data[0] == 'O' && data[1] == 'g' && data[2] == 'g' && data[3] == 'S') {
            return ".ogg";
        // FLAC: "fLaC"
        }
        if (data[0] == 'f' && data[1] == 'L' && data[2] == 'a' && data[3] == 'C') {
            return ".flac";
        // WebM / Matroska: EBML 头 1A 45 DF A3
        }
        if ((data[0] & 0xFF) == 0x1A && (data[1] & 0xFF) == 0x45
                && (data[2] & 0xFF) == 0xDF && (data[3] & 0xFF) == 0xA3) {
            return ".webm";
        }
        // AMR: "#!AMR"
        if (length >= 6 && data[0] == '#' && data[1] == '!' && data[2] == 'A'
                && data[3] == 'M' && data[4] == 'R') {
            return ".amr";
        // MP3: ID3 tag
        }
        if (data[0] == 'I' && data[1] == 'D' && data[2] == '3') {
            return ".mp3";
        }
            // AAC ADTS: 0xFF 0xF1（MPEG-4）/ 0xFF 0xF9（MPEG-2）
        if (data[0] == (byte) 0xFF) {
            if (data[1] == (byte) 0xF1 || data[1] == (byte) 0xF9) {
                return ".aac";
            // MPEG 音频帧（0xFB / 0xFA / 0xF3 / 0xF2 等，同步字高 3 位为 111）
            }
            if ((data[1] & 0xE0) == 0xE0) {
                return ".mp3";
            }
        }
        // MP4/M4A/3GP: "ftyp" at offset 4
        if (length >= 8 && data[4] == 'f' && data[5] == 't'
                && data[6] == 'y' && data[7] == 'p') {
            return ".m4a";
        // 无法识别时返回 wav 让 MediaExtractor 尝试解码
        }
        return ".wav";
    }

    private synchronized void playWaveAudio(int startPosition) {
        if (mPlayer == null) return;
        if (mPlayer.isPlaying()) {
            mPlayer.pause();
            handler.removeMessages(MSG_UPDATE_WAV);
        }
        mPlayFullMillis = mWaveform.pixelsToMillisecsTotal();
        int playStartMillis = mWaveform.pixelsToMillisecs(startPosition);

        mPlayer.setOnCompletionListener(() -> {
            mWaveform.setPlayback(-1);
            updatePlaybackProgress();
            handler.removeMessages(MSG_UPDATE_WAV);
            mPlaying = false;
            runOnUiThread(this::setPlayButtonText);
        });
        mPlayer.seekTo(playStartMillis);
        mPlayer.start();
        mPlaying = true;
        setPlayButtonText();
        handler.sendEmptyMessage(MSG_UPDATE_WAV);
    }

    private void updatePlaybackProgress() {
        int current = mPlayer.getCurrentPosition();
        mWaveform.setPlayback(current);
        if (!mSeeking) {
            if (mSeekProgress != null) {
                mSeekProgress.setProgress(Math.min(mPlayFullMillis, current));
            }
            setTimeText(mTimeCurrent, current);
        }
        if (current >= mPlayFullMillis) {
            mWaveform.setPlayFinish(1);
            if (mPlayer.isPlaying()) {
                mPlayer.pause();
                handler.removeMessages(MSG_UPDATE_WAV);
            }
            mPlaying = false;
            setPlayButtonText();
        } else {
            // 文件模式显示的是 mWaveform，mWaveView 仅用于录音预览
            mWaveform.setPlayFinish(0);
            mWaveform.invalidate();
        }
    }
    // ---------- 语音识别 ----------

    private boolean isSpeechRecognizerAvailable() {
        return RecognizerIntent.getVoiceDetailsIntent(this) != null;
    }

    private void startVoiceInput() {
        Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        intent.putExtra(RecognizerIntent.EXTRA_PROMPT, getString(R.string.speak_prompt));

        try {
            speechLauncher.launch(intent);
        } catch (Exception e) {
            Toast.makeText(this, getString(R.string.speech_error, e.getMessage()), Toast.LENGTH_SHORT).show();
        }
    }
    // ---------- 录音 & 波形绘制 ----------

    @SuppressLint({"SetTextI18n", "MissingPermission"})
    public void startDrawWave() {
        android.content.SharedPreferences sp = getSharedPreferences(SAVE_PREFS, MODE_PRIVATE);
        boolean saveToFile = sp.getBoolean(K_SAVE_ENABLED, false);
        int sampleRate = sp.getInt(K_SAMPLE_RATE, FREQUENCY);
        int channels = sp.getInt(K_CHANNELS, 1);
        int channelCfg = channels == 2
                ? AudioFormat.CHANNEL_IN_STEREO : AudioFormat.CHANNEL_IN_MONO;

        int bufSize = AudioRecord.getMinBufferSize(sampleRate, channelCfg, AUDIO_ENCODING);
            // 参数组合不被设备支持时回落默认 16 kHz 单声道
        if (bufSize <= 0) {
            sampleRate = FREQUENCY;
            channels = 1;
            channelCfg = CHANNEL_CONFIGURATION;
            bufSize = AudioRecord.getMinBufferSize(sampleRate, channelCfg, AUDIO_ENCODING);
        }
        AudioRecord audioRecord = new AudioRecord(AUDIO_SOURCE, sampleRate,
                channelCfg, AUDIO_ENCODING, bufSize);

        String customPath = sp.getString(K_SAVE_PATH, "").trim();
        String dataDirectory = customPath.isEmpty()
                ? AppDataPaths.getRecordDir(this).getAbsolutePath() + File.separator
                : (customPath.endsWith("/") || customPath.endsWith(File.separator)
                ? customPath : customPath + File.separator);
        // 文件格式：WAV 只留一个 wav（pcm 中转后删除）；PCM 只留裸流
        // 用户配置的文件名，不带时间戳；重名自动加 -1/-2，避免覆盖旧录音
        LocalFile.createDirectory(dataDirectory);
        boolean saveWav = !SAVE_FMT_PCM.equals(sp.getString(K_SAVE_FORMAT, SAVE_FMT_WAV));
        String fileName = uniqueFileName(dataDirectory,
                safeBaseName(sp.getString(K_FILE_NAME, "")), saveWav ? ".wav" : ".pcm");
        mWaveCanvas = new WaveCanvas();
        // bufSize 为字节数，PCM_16BIT 下需转为 short 数量
        mWaveCanvas.setBaseLine(mWaveView);
        mWaveCanvas.startRecording(audioRecord, bufSize / 2, mWaveView, fileName, dataDirectory,
                msg -> true, saveToFile, sampleRate, channels, saveWav);
        if (saveToFile) {
            Toast.makeText(this, getString(R.string.wave_save_toast,
                    dataDirectory + fileName + (saveWav ? ".wav" : ".pcm")),
                    Toast.LENGTH_SHORT).show();
        // 实时分贝：WaveCanvas 已经换算成标准声压级（dB SPL），直接交给分贝卡片
        }
        mWaveCanvas.setDecibelListener((db, peak) -> runOnUiThread(() -> {
            if (mDecibelView != null) mDecibelView.setLevel(db, peak);
        }));

        mRecordBtn.setText(getString(R.string.recording_state));
        mWaveCanvas.resetZoom();
        // 新的一轮录音：分贝的历史和「全程峰值」都从零开始算
        updateZoomLabels();
        if (mDecibelView != null) {
            mDecibelView.reset();
        }
    }

    /** 把幅度/时基倍率写到缩放条上 */
    @SuppressLint("SetTextI18n")
    private void updateZoomLabels() {
        boolean recording = mWaveCanvas != null && mWaveCanvas.mIsRecording();
        float amp = recording && mWaveCanvas != null
                ? mWaveCanvas.getZoomY()
                : mWaveform.getDisplayZoom();
        float time = recording && mWaveCanvas != null
                ? mWaveCanvas.getZoomX()
                : mWaveform.getZoomFactor();
        if (mZoomLabel != null) mZoomLabel.setText(String.format(Locale.US, "%.1f×", amp));
        if (mTimeLabel != null) mTimeLabel.setText(String.format(Locale.US, "%.1f×", time));
    }
    // ---------- ActivityResult ----------

    /** 目录选择器：授权持久化后把 tree URI 换算成物理路径供保存使用 */
    private final ActivityResultLauncher<Uri> treeLauncher = registerForActivityResult(
            new ActivityResultContracts.OpenDocumentTree(), uri -> {
                if (uri == null) return;
                String path = treeUriToPath(uri);
                if (path == null) {
                    Toast.makeText(this, R.string.wave_dir_unsupported, Toast.LENGTH_SHORT).show();
                    return;
                }
                getContentResolver().takePersistableUriPermission(uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                getSharedPreferences(SAVE_PREFS, MODE_PRIVATE).edit()
                        .putString(K_SAVE_TREE, uri.toString())
                        .putString(K_SAVE_PATH, path)
                        .apply();
                updateSavePathText(false);
            });

    /** primary:Music/Rec → /storage/emulated/0/Music/Rec；其余卷暂不支持（native 写文件需要真实路径） */
    private static String treeUriToPath(Uri uri) {
        String docId = DocumentsContract.getTreeDocumentId(uri);
        if (docId == null) return null;
        if ("primary".equals(docId)) return "/storage/emulated/0";
        if (docId.startsWith("primary:")) {
            return "/storage/emulated/0/" + docId.substring("primary:".length());
        }
        return null;
    }

    /** revealDefault=true 时展示默认目录的具体路径 */
    private void updateSavePathText(boolean revealDefault) {
        String path = getSharedPreferences(SAVE_PREFS, MODE_PRIVATE)
                .getString(K_SAVE_PATH, "");
        if (!TextUtils.isEmpty(path)) {
            mSavePathText.setText(path);
        } else if (revealDefault) {
            mSavePathText.setText(AppDataPaths.getRecordDir(this).getAbsolutePath());
        } else {
            mSavePathText.setText(getString(R.string.wave_save_path_hint));
        }
    }

    private final ActivityResultLauncher<Intent> settingsLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(),
            result -> {
                if (result.getResultCode() == RESULT_OK) startDrawWave();
            });

    private final ActivityResultLauncher<Intent> pickAudioLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(),
            result -> {
                Intent data = result.getData();
                if (result.getResultCode() != RESULT_OK || data == null) return;
                Uri uri = data.getData();
                Log.i(TAG, "pick audio result uri=" + uri);
                if (uri == null) return;
                String path = copyUriToFile(uri, queryDisplayName(uri));
                if (path != null) {
                    mWaveView.setVisibility(View.VISIBLE);
                    mWaveform.setVisibility(View.INVISIBLE);
                    mStatView.setVisibility(View.VISIBLE);
                    mZoomBar.setVisibility(View.VISIBLE);
                    handler.sendMessage(handler.obtainMessage(MSG_UPDATE_STATUS, ""));
                    loadWaveFile(path);
                } else {
                    handler.sendMessage(handler.obtainMessage(MSG_UPDATE_STATUS, "Failed to read audio file"));
                }
            });

    private final ActivityResultLauncher<Intent> speechLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(),
            result -> {
                Intent data = result.getData();
                if (result.getResultCode() != RESULT_OK || data == null) return;
                ArrayList<String> recognized = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
                if (recognized != null && !recognized.isEmpty()) {
                    // 有结果才占位：空着的时候把下面那块让给分贝图
                    mTvResult.setText(recognized.get(0));
                    if (mResultCard != null) mResultCard.setVisibility(View.VISIBLE);
                }
            });

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions,
                                           @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == RequestAudio) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startDrawWave();
            } else {
                Toast.makeText(this, R.string.permission_denied_record, Toast.LENGTH_SHORT).show();
            }
        }
    }

    // ---------- 生命周期 ----------
    /** 横屏全屏：隐藏底部语音区和文件卡片，把可用高度尽量留给波形 */
    private void setFullscreenMode(boolean on) {
        mFullscreen = on;
        setRequestedOrientation(on
                ? ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                : ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        applySystemBars(on);
        applyFullscreenVisibility();
        if (mZoomBar != null) mZoomBar.setVisibility(View.VISIBLE);
        applyZoomBarLayout(on);
        applyWaveSurfaceSize();
        if (mFullscreenBtn != null) {
            mFullscreenBtn.setText(on ? R.string.wave_exit_fullscreen : R.string.wave_fullscreen);
        }
        mWaveView.post(this::refreshWaveMetrics);
    }

    /** 普通模式固定高度保证波形可见；全屏模式让波形撑满到控制条。 */
    private void applyWaveSurfaceSize() {
        if (mWaveView == null) return;
        ConstraintLayout.LayoutParams lp =
                (ConstraintLayout.LayoutParams) mWaveView.getLayoutParams();
        if (lp == null) return;
        if (mFullscreen) {
            lp.height = 0;
            lp.bottomToTop = R.id.wave_zoom_bar;
        } else {
            lp.height = (int) (300 * getResources().getDisplayMetrics().density);
            lp.bottomToTop = ConstraintLayout.LayoutParams.UNSET;
        }
        mWaveView.setLayoutParams(lp);
    }

    /** 全屏时把控制条锚到屏幕底部，波形才能从上沿一直撑到控制条。 */
    private void applyZoomBarLayout(boolean fullscreen) {
        if (mZoomBar == null) return;
        ConstraintLayout.LayoutParams lp =
                (ConstraintLayout.LayoutParams) mZoomBar.getLayoutParams();
        if (lp == null) return;
        if (fullscreen) {
            lp.topToBottom = ConstraintLayout.LayoutParams.UNSET;
            lp.bottomToBottom = ConstraintLayout.LayoutParams.PARENT_ID;
            lp.bottomMargin = (int) (8 * getResources().getDisplayMetrics().density);
        } else {
            lp.topToBottom = R.id.wave_surface;
            lp.bottomToBottom = ConstraintLayout.LayoutParams.UNSET;
            lp.bottomMargin = 0;
        }
        mZoomBar.setLayoutParams(lp);
    }

    private void applySystemBars(boolean hide) {
        View decor = getWindow().getDecorView();
        if (hide) {
            decor.setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        } else {
            decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
        }
    }

    private void applyFullscreenVisibility() {
        int visibility = mFullscreen ? View.GONE : View.VISIBLE;
        View voiceArea = findViewById(R.id.voice_area);
        View saveBox = findViewById(R.id.wave_save_box);
        if (voiceArea != null) voiceArea.setVisibility(visibility);
        if (saveBox != null) saveBox.setVisibility(visibility);
        if (mStatView != null) mStatView.setVisibility(visibility);
        if (mToolbar != null) mToolbar.setVisibility(visibility);
        if (mFullscreen && mProcessCard != null) mProcessCard.setVisibility(View.GONE);

        boolean recording = mWaveCanvas != null && mWaveCanvas.mIsRecording();
        if (mDecibelView != null) {
            mDecibelView.setVisibility(!mFullscreen && recording ? View.VISIBLE : View.GONE);
        }
        if (mFileInfoCard != null) {
            mFileInfoCard.setVisibility(!mFullscreen && !recording && mSoundRecord != null
                    ? View.VISIBLE : View.GONE);
        }
    }

    private void refreshWaveMetrics() {
        mWaveform.recomputeHeights(mDensity);
        if (mWaveCanvas != null) mWaveCanvas.setBaseLine(mWaveView);
    }

    @Override
    public void onConfigurationChanged(@NonNull Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applySystemBars(mFullscreen);
        mWaveView.post(this::refreshWaveMetrics);
    }


    @Override
    protected void onStop() {
        super.onStop();
        if (mPlayer != null) {
            mPlayer.stop();
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        handler.removeCallbacksAndMessages(null);
        stopPreviewPlayback();

        if (mWaveCanvas != null) {
            mWaveCanvas.setDecibelListener(null);
            if (mWaveCanvas.mIsRecording()) {
                mWaveCanvas.stopRecording();
            }
            mWaveCanvas = null;
        }
        // 中断文件加载线程
        mLoadingKeepGoing = false;
        mProcessingKeepGoing = false;
        if (mLoadSoundFileThread != null && mLoadSoundFileThread.isAlive()) {
            mLoadSoundFileThread.interrupt();
        }
        if (mProcessThread != null && mProcessThread.isAlive()) {
            mProcessThread.interrupt();
        }

        if (mPlayer != null) {
            mPlayer.stop();
            mPlayer = null;
        }
    }
}
