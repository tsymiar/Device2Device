package com.tsymiar.device2device.activity;

import static com.tsymiar.device2device.activity.SelectActivity.RequestAudio;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Intent;
import android.content.pm.PackageManager;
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
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;

import com.google.android.material.button.MaterialButton;
import com.tsymiar.device2device.R;
import com.tsymiar.device2device.utils.AppDataPaths;
import com.tsymiar.device2device.utils.LocalFile;
import com.tsymiar.device2device.utils.SamplePlayer;
import com.tsymiar.device2device.utils.SoundRecord;
import com.tsymiar.device2device.utils.WaveCanvas;
import com.tsymiar.device2device.view.DecibelView;
import com.tsymiar.device2device.view.WaveSurface;
import com.tsymiar.device2device.view.WaveformsView;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.ref.WeakReference;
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
    private TextView mTimeLabel;
    /** 文件模式信息区：格式、时长、采样率与手势提示 */
    private View mFileInfoCard;
    private TextView mFileInfoTitle;
    private TextView mFileInfoDetail;
    private TextView mFileInfoHint;
    private MaterialButton mPlayToggleBtn;
    private MaterialButton mSpeedBtn;
    private SeekBar mSeekProgress;
    private SeekBar mSeekGain;
    private TextView mTimeCurrent;
    private TextView mTimeTotal;
    private TextView mGainLabel;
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
    private boolean mLoadingKeepGoing;
    private static SamplePlayer mPlayer;
    private float mDensity;
    private int mPlayFullMillis;

    private final WaveHandler handler = new WaveHandler(this);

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
                        activity.mStatView.setText(String.valueOf(msg.obj));
                    }
                    break;
                case MSG_UPDATE_WAV:
                    activity.updatePlaybackProgress();
                    sendEmptyMessageDelayed(MSG_UPDATE_WAV, 10);
                    break;
            }
        }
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
                    mWaveform.setPlayback(mWaveform.millisecsToPixels(progress));
                }

                @Override
                public void onStartTrackingTouch(SeekBar seekBar) {
                    mSeeking = true;
                }

                @Override
                public void onStopTrackingTouch(SeekBar seekBar) {
                    mSeeking = false;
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
            if (mWaveCanvas != null) {
                mWaveCanvas.zoomIn(0.25f);
                updateZoomLabels();
            }
        });
        mZoomOutBtn.setOnClickListener(v -> {
            if (mWaveCanvas != null) {
                mWaveCanvas.zoomOut(0.25f);
                updateZoomLabels();
            }
        });
        // 时基（X 轴）缩放：一屏时间越短，波形细节越多
        mTimeInBtn.setOnClickListener(v -> {
            if (mWaveCanvas != null) {
                mWaveCanvas.zoomTimeIn(0.5f);
                updateZoomLabels();
            }
        });
        mTimeOutBtn.setOnClickListener(v -> {
            if (mWaveCanvas != null) {
                mWaveCanvas.zoomTimeOut(0.5f);
                updateZoomLabels();
            }
        });

        findViewById(R.id.wave_read).setOnClickListener(view -> {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            // 裸 PCM 常被标成 application/octet-stream，不能只收 audio/*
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
                    mDecibelView.reset();
                    // 分贝卡片只在录音中露脸，停下来就收回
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
                    }
                    // 分贝卡片只在录音中露脸（startDrawWave 里会 reset 历史与峰值）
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
        Log.i(TAG, "loadWaveFile path=" + filePath);
        // 裸 PCM 没有文件头，必须问清采样率/声道；其余格式按魔数识别的扩展名交给 MediaExtractor
        if (filePath.toLowerCase(Locale.ROOT).endsWith(".pcm")) {
            showPcmFormatPicker(filePath);
            return;
        }
        startAudioLoad(() -> SoundRecord.create(filePath, fraction -> {
            handler.sendMessage(handler.obtainMessage(MSG_UPDATE_STATUS,
                    String.format(Locale.getDefault(), "加载中 %d%%", (int) (fraction * 100))));
            return true;
        }));
    }

    private void loadPcmFile(String path, int sampleRate, int channels) {
        Log.i(TAG, "loadPcmFile path=" + path + " rate=" + sampleRate + " ch=" + channels);
        startAudioLoad(() -> SoundRecord.createPcm(path, sampleRate, channels, fraction -> {
            handler.sendMessage(handler.obtainMessage(MSG_UPDATE_STATUS,
                    String.format(Locale.getDefault(), "加载中 %d%%", (int) (fraction * 100))));
            return true;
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
        handler.sendMessage(handler.obtainMessage(MSG_UPDATE_STATUS, ""));
        mLoadSoundFileThread = new Thread(() -> {
            SoundRecord record;
            try {
                record = loader.load();
                if (record == null) {
                    Log.e(TAG, "startAudioLoad: decode returned null");
                    handler.sendMessage(handler.obtainMessage(MSG_UPDATE_STATUS,
                            "unsupported audio format"));
                    return;
                }
                Log.i(TAG, "decoded type=" + record.getFiletype() + " samples="
                        + record.getNumSamples() + " rate=" + record.getSampleRate()
                        + " ch=" + record.getChannels());
                mPlayer = new SamplePlayer(record);
                Log.i(TAG, "SamplePlayer created");
            } catch (final Exception e) {
                Log.e(TAG, "startAudioLoad failed", e);
                handler.sendMessage(handler.obtainMessage(MSG_UPDATE_STATUS, e.toString()));
                return;
            }

            if (mLoadingKeepGoing) {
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
            }
        });
        mLoadSoundFileThread.start();
    }

    /** 显示文件信息与播放控制 */
    @SuppressLint("SetTextI18n")
    private void showFileInfo(SoundRecord record) {
        if (mFileInfoCard == null) return;
        mFileInfoCard.setVisibility(View.VISIBLE);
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

    /** 倍速循环 0.5× → 1× → 2×，播放指示线由 SamplePlayer 的进度自然反映 */
    private void cycleSpeed() {
        float[] speeds = {0.5f, 1f, 2f};
        int next = 0;
        for (float s : speeds) {
            if (Math.abs(s - mPlaySpeed) < 0.01f) break;
            next++;
        }
        mPlaySpeed = speeds[next % speeds.length];
        if (mPlayer != null) mPlayer.setSpeed(mPlaySpeed);
        if (mSpeedBtn != null) {
            mSpeedBtn.setText(String.format(Locale.getDefault(), "速度 %.1f×", mPlaySpeed));
        }
    }

    /**
     * 音量 0~100% 控制播放增益；波形显示增益允许放大到 200%，
     * 所以波形高度会直接跟着滑杆变化，方便看安静片段。
     */
    private void applyGain(int percent) {
        float gain = percent / 100f;
        if (mPlayer != null) mPlayer.setVolume(Math.min(1f, gain));
        mWaveform.setDisplayGain(gain);
        if (mGainLabel != null) {
            mGainLabel.setText(String.format(Locale.getDefault(), "%d%%", percent));
        }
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
    private String copyUriToFile(Uri uri, String displayName) {
        try {
            // 读取所有数据到内存
            InputStream is = getContentResolver().openInputStream(uri);
            if (is == null) return null;
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int len;
            while ((len = is.read(buf)) > 0) {
                baos.write(buf, 0, len);
            }
            is.close();
            byte[] data = baos.toByteArray();
            if (data.length == 0) return null;

            // 裸 PCM 没有魔数，只能看文件名；其余类型靠文件头识别
            String lowerName = displayName == null ? "" : displayName.toLowerCase(Locale.ROOT);
            String ext = lowerName.contains(".pcm") ? ".pcm" : detectAudioExtension(data);
            Log.i(TAG, "copyUriToFile name=" + displayName + " ext=" + ext
                    + " bytes=" + data.length);
            File tempFile = new File(getCacheDir(), "picked_audio_"
                    + System.currentTimeMillis() + ext);
            try (FileOutputStream fos = new FileOutputStream(tempFile)) {
                fos.write(data);
            }
            return tempFile.getAbsolutePath();
        } catch (Exception e) {
            return null;
        }
    }

    /** 根据文件头魔数检测音频类型，返回带 . 的扩展名 */
    private static String detectAudioExtension(byte[] data) {
        if (data.length < 4) return ".wav";
        // WAV: "RIFF"
        if (data[0] == 'R' && data[1] == 'I' && data[2] == 'F' && data[3] == 'F') {
            return ".wav";
        }
        // OGG: "OggS"
        if (data[0] == 'O' && data[1] == 'g' && data[2] == 'g' && data[3] == 'S') {
            return ".ogg";
        }
        // FLAC: "fLaC"
        if (data[0] == 'f' && data[1] == 'L' && data[2] == 'a' && data[3] == 'C') {
            return ".flac";
        }
        // WebM / Matroska: EBML 头 1A 45 DF A3
        if ((data[0] & 0xFF) == 0x1A && (data[1] & 0xFF) == 0x45
                && (data[2] & 0xFF) == 0xDF && (data[3] & 0xFF) == 0xA3) {
            return ".webm";
        }
        // AMR: "#!AMR"
        if (data.length >= 6 && data[0] == '#' && data[1] == '!' && data[2] == 'A'
                && data[3] == 'M' && data[4] == 'R') {
            return ".amr";
        }
        // MP3: ID3 tag
        if (data[0] == 'I' && data[1] == 'D' && data[2] == '3') {
            return ".mp3";
        }
        if (data[0] == (byte) 0xFF) {
            // AAC ADTS: 0xFF 0xF1（MPEG-4）/ 0xFF 0xF9（MPEG-2）
            if (data[1] == (byte) 0xF1 || data[1] == (byte) 0xF9) {
                return ".aac";
            }
            // MPEG 音频帧（0xFB / 0xFA / 0xF3 / 0xF2 等，同步字高 3 位为 111）
            if ((data[1] & 0xE0) == 0xE0) {
                return ".mp3";
            }
        }
        // MP4/M4A/3GP: "ftyp" at offset 4
        if (data.length >= 8 && data[4] == 'f' && data[5] == 't'
                && data[6] == 'y' && data[7] == 'p') {
            return ".m4a";
        }
        // 无法识别时返回 wav 让 MediaExtractor 尝试解码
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
        int frames = mWaveform.millisecsToPixels(current);
        mWaveform.setPlayback(frames);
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
            mWaveform.setPlayFinish(0);
            // 文件模式显示的是 mWaveform，mWaveView 仅用于录音预览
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
        if (bufSize <= 0) {
            // 参数组合不被设备支持时回落默认 16 kHz 单声道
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
        LocalFile.createDirectory(dataDirectory);
        // 文件格式：WAV 只留一个 wav（pcm 中转后删除）；PCM 只留裸流
        boolean saveWav = !SAVE_FMT_PCM.equals(sp.getString(K_SAVE_FORMAT, SAVE_FMT_WAV));
        // 用户配置的文件名，不带时间戳；重名自动加 -1/-2，避免覆盖旧录音
        String fileName = uniqueFileName(dataDirectory,
                safeBaseName(sp.getString(K_FILE_NAME, "")), saveWav ? ".wav" : ".pcm");
        mWaveCanvas = new WaveCanvas();
        mWaveCanvas.setBaseLine(mWaveView);
        // bufSize 为字节数，PCM_16BIT 下需转为 short 数量
        mWaveCanvas.startRecording(audioRecord, bufSize / 2, mWaveView, fileName, dataDirectory,
                msg -> true, saveToFile, sampleRate, channels, saveWav);
        if (saveToFile) {
            Toast.makeText(this, getString(R.string.wave_save_toast,
                    dataDirectory + fileName + (saveWav ? ".wav" : ".pcm")),
                    Toast.LENGTH_SHORT).show();
        }
        // 实时分贝：WaveCanvas 已经换算成标准声压级（dB SPL），直接交给分贝卡片
        mWaveCanvas.setDecibelListener((db, peak) -> runOnUiThread(() -> {
            if (mDecibelView != null) mDecibelView.setLevel(db, peak);
        }));

        mRecordBtn.setText(getString(R.string.recording_state));
        mWaveCanvas.resetZoom();
        updateZoomLabels();
        // 新的一轮录音：分贝的历史和「全程峰值」都从零开始算
        if (mDecibelView != null) {
            mDecibelView.reset();
        }
    }

    /** 把幅度/时基倍率写到缩放条上 */
    @SuppressLint("SetTextI18n")
    private void updateZoomLabels() {
        if (mWaveCanvas == null) return;
        mZoomLabel.setText(String.format("%.1f×", mWaveCanvas.getZoomY()));
        mTimeLabel.setText(String.format("%.1f×", mWaveCanvas.getZoomX()));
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
                    mZoomBar.setVisibility(View.GONE);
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
                    mTvResult.setText(recognized.get(0));
                    // 有结果才占位：空着的时候把下面那块让给分贝图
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

        if (mWaveCanvas != null) {
            mWaveCanvas.setDecibelListener(null);
            if (mWaveCanvas.mIsRecording()) {
                mWaveCanvas.stopRecording();
            }
            mWaveCanvas = null;
        }

        // 中断文件加载线程
        mLoadingKeepGoing = false;
        if (mLoadSoundFileThread != null && mLoadSoundFileThread.isAlive()) {
            mLoadSoundFileThread.interrupt();
        }

        if (mPlayer != null) {
            mPlayer.stop();
            mPlayer = null;
        }
    }
}
