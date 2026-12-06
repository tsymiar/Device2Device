package com.tsymiar.device2device.wrapper;

public class MediaWrapper {
    static {
        System.loadLibrary("jniComm");
    }
    // 音频转换：WAV 头按录音时的采样率/声道生成
    public static native int convertAudioFiles(String from, String save, int sampleRate, int channels);

    /** C++ 音频处理进度回调，返回 false 可取消。 */
    public interface DspProgress {
        boolean onProgress(double fraction);
    }

    public static native boolean processPcm(String path, int sampleRate, int channels,
                                            boolean denoise, float strength,
                                            boolean removeRepeat, float repeatStrength,
                                            int filterType, int cutoffHz,
                                            boolean enhanceVoice, float voiceStrength,
                                            boolean removeHighFreqRepeat,
                                            float highFreqRepeatStrength,
                                            boolean adjustGain, float gainFactor,
                                            DspProgress progress);
}
