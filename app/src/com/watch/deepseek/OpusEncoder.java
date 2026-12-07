package com.watch.deepseek;

/** libopus JNI 包装：手表端软编码 opus（16k mono voip）。
 *  so 来源：libopus 1.5.2 定点版交叉编译（armeabi-v7a，-nostdlib -static-libgcc），
 *  构建过程见 README「语音输入移植」一节。加载失败返回 false（调用方降级）。 */
final class OpusEncoder {

    public static final int APPLICATION_VOIP = 2048;

    private static boolean loaded = false;

    private long handle;

    /** 加载 so（幂等）。失败返回 false。 */
    static boolean loadLib() {
        if (loaded) return true;
        try {
            System.loadLibrary("opusjni");
            loaded = true;
        } catch (Throwable t) {
            android.util.Log.e("OpusEncoder", "loadLibrary 失败", t);
            loaded = false;
        }
        return loaded;
    }

    boolean init(int sampleRate, int channels, int application,
                 int bitrate, int complexity) {
        handle = nativeInit(sampleRate, channels, application, bitrate, complexity);
        return handle != 0;
    }

    /** 编码一帧，返回写入 out 的字节数；负数表示失败 */
    int encode(short[] pcm, int frameSamples, byte[] out, int outCap) {
        if (handle == 0) return -1;
        return nativeEncode(handle, pcm, frameSamples, out, outCap);
    }

    void release() {
        if (handle != 0) {
            nativeDestroy(handle);
            handle = 0;
        }
    }

    @Override protected void finalize() throws Throwable {
        try { release(); } finally { super.finalize(); }
    }

    // ---------------------------------------------------------------- native

    private static native long nativeInit(int sampleRate, int channels, int application,
                                          int bitrate, int complexity);
    private native int nativeEncode(long h, short[] pcm, int frameSamples,
                                    byte[] out, int outCap);
    private static native void nativeDestroy(long h);
}
