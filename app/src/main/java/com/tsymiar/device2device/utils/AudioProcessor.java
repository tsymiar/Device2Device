package com.tsymiar.device2device.utils;

import com.tsymiar.device2device.wrapper.MediaWrapper;

/** 音频处理参数与 C++ DSP 入口；实际 FFT 降噪/滤波在 libjniComm 中实现。 */
public final class AudioProcessor {

    public enum FilterType {
        NONE, LOW_PASS, HIGH_PASS, BAND_PASS
    }

    public static class Options {
        public boolean denoise = true;
        /** 0 ~ 1，越大过减因子越高，抑制越强 */
        public float denoiseStrength = 0.35f;
        /** 是否抑制 80ms~1s 内能量模式高度相似的重复声音 */
        public boolean removeRepeat = false;
        /** 0 ~ 1，重复段的最大衰减强度 */
        public float repeatStrength = 0.6f;
        /** 是否识别并增强人声（300~3400Hz 语音带） */
        public boolean enhanceVoice = false;
        /** 0 ~ 1，人声增强强度 */
        public float voiceStrength = 0.6f;
        /** 是否去除高频重复波形（2kHz 以上窄带啸叫/周期性干扰） */
        public boolean removeHighFreqRepeat = false;
        /** 0 ~ 1，高频重复去除强度 */
        public float highFreqRepeatStrength = 0.6f;
        /** 是否对 PCM 应用线性增益（与播放音量区分，会写入导出文件） */
        public boolean adjustGain = false;
        /** 线性增益倍数，0.1 ~ 3.0 */
        public float gainFactor = 1.0f;
        public FilterType filterType = FilterType.NONE;
        public int cutoffHz = 2000;
    }

    private AudioProcessor() {
    }

    /** 对临时 PCM 文件原地处理；进度回调返回 false 时 native 会提前结束。 */
    public static boolean process(String pcmPath, int sampleRate, int channels,
                                  Options options, SoundRecord.ProgressListener listener) {
        if (options == null) return false;
        MediaWrapper.DspProgress progress = listener == null ? null : listener::reportProgress;
        return MediaWrapper.processPcm(pcmPath, sampleRate, channels,
                options.denoise, options.denoiseStrength,
                options.removeRepeat, options.repeatStrength,
                options.filterType.ordinal(), options.cutoffHz,
                options.enhanceVoice, options.voiceStrength,
                options.removeHighFreqRepeat, options.highFreqRepeatStrength,
                options.adjustGain, options.gainFactor, progress);
    }
}
