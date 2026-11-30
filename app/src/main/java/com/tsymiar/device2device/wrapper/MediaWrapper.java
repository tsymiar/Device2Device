package com.tsymiar.device2device.wrapper;

public class MediaWrapper {
    static {
        System.loadLibrary("jniComm");
    }

    // 音频转换：WAV 头按录音时的采样率/声道生成
    public static native int convertAudioFiles(String from, String save, int sampleRate, int channels);
}
