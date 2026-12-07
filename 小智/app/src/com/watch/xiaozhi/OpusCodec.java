package com.watch.xiaozhi;

/** libopus JNI 包装（手表小智版）：上行 16k mono voip 编码，下行 24k mono 解码。
 *  so = libopus 1.5.2 定点版（armeabi-v7a，与 DeepSeek 手表版同一构建树重编，
 *  增加解码器 JNI）。加载失败返回 false（调用方降级）。 */
final class OpusCodec {

    public static final int APPLICATION_VOIP = 2048;

    private static boolean loaded = false;

    private long enc, dec;

    /** 加载 so（幂等）。失败返回 false。 */
    static boolean loadLib() {
        if (loaded) return true;
        try {
            System.loadLibrary("opusjni");
            loaded = true;
        } catch (Throwable t) {
            android.util.Log.e("OpusCodec", "loadLibrary 失败", t);
            loaded = false;
        }
        return loaded;
    }

    /** 初始化编码器（录音上行）。sampleRate 通常 16000。 */
    synchronized boolean initEncoder(int sampleRate, int channels,
                                     int bitrate, int complexity) {
        if (!loaded) return false;
        if (enc != 0) { nativeEncDestroy(enc); enc = 0; }
        enc = nativeEncInit(sampleRate, channels, bitrate, complexity);
        return enc != 0;
    }

    /** 编码一帧。返回字节数，负数=失败。frameSamples = sampleRate*frameMs/1000 */
    synchronized int encode(short[] pcm, int frameSamples, byte[] out, int outCap) {
        if (enc == 0) return -1;
        return nativeEncode(enc, pcm, frameSamples, out, outCap);
    }

    /** 初始化解码器（TTS 下行）。sampleRate 通常 24000。 */
    synchronized boolean initDecoder(int sampleRate, int channels) {
        if (!loaded) return false;
        if (dec != 0) { nativeDecDestroy(dec); dec = 0; }
        dec = nativeDecInit(sampleRate, channels);
        return dec != 0;
    }

    /** 解码一包。返回每通道样本数，负数=失败。data 为 null 时做 PLC。 */
    synchronized int decode(byte[] data, int dataLen, short[] pcm, int pcmCap) {
        if (dec == 0) return -1;
        return nativeDecode(dec, data, dataLen, pcm, pcmCap);
    }

    synchronized void release() {
        if (enc != 0) { nativeEncDestroy(enc); enc = 0; }
        if (dec != 0) { nativeDecDestroy(dec); dec = 0; }
    }

    // ---------------------------------------------------------------- native
    private static native long nativeEncInit(int sampleRate, int channels,
                                             int bitrate, int complexity);
    private native int nativeEncode(long h, short[] pcm, int frameSamples,
                                    byte[] out, int outCap);
    private static native void nativeEncDestroy(long h);

    private static native long nativeDecInit(int sampleRate, int channels);
    private native int nativeDecode(long h, byte[] data, int dataLen,
                                    short[] pcm, int pcmCap);
    private static native void nativeDecDestroy(long h);
}
