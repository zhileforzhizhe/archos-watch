package com.watch.deepseek;

/** DeepSeekHashV1 —— chat.deepseek.com 的 PoW 哈希（社区逆向）。
 *  本质是 SHA3-256 变体：Keccak-f[1600] 跳过第 0 轮，仅执行第 1..23 轮
 *  （标准 SHA3-256 为 24 轮）。输入吸收、padding、输出与 SHA3-256 相同。
 *  已用社区捕获的官方 WASM 测试向量验证（见 tools/powtest）。 */
public final class Pow {

    private Pow() { }

    private static final int RATE = 136;          // SHA3-256 rate（1088 bit）
    private static final int ROUNDS_FIRST = 1;    // 跳过第 0 轮
    private static final int ROUNDS_LAST = 23;    // 共 23 轮

    /** Keccak-f[1600] 轮常量 RC[0..23] */
    private static final long[] RC = {
            0x0000000000000001L, 0x0000000000008082L, 0x800000000000808AL, 0x8000000080008000L,
            0x000000000000808BL, 0x0000000080000001L, 0x8000000080008081L, 0x8000000000008009L,
            0x000000000000008AL, 0x0000000000000088L, 0x0000000080008009L, 0x000000008000000AL,
            0x000000008000808BL, 0x800000000000008BL, 0x8000000000008089L, 0x8000000000008003L,
            0x8000000000008002L, 0x8000000000000080L, 0x000000000000800AL, 0x800000008000000AL,
            0x8000000080008081L, 0x8000000000008080L, 0x0000000080000001L, 0x8000000080008008L,
    };

    /** ρ 旋转量，按 lane 线性索引 i = x + 5*y */
    private static final int[] ROT = {
            0, 1, 62, 28, 27,
            36, 44, 6, 55, 20,
            3, 10, 43, 25, 39,
            41, 45, 15, 21, 8,
            18, 2, 61, 56, 14,
    };

    /** 计算 DeepSeekHashV1(input)，返回 32 字节摘要 */
    public static byte[] hash(byte[] input) {
        long[] s = new long[25];
        byte[] buf = new byte[RATE];
        int len = input.length;
        if (len > RATE) throw new IllegalArgumentException("input too long");
        System.arraycopy(input, 0, buf, 0, len);
        buf[len] = 0x06;
        buf[RATE - 1] |= 0x80;
        absorbBlock(s, buf);
        byte[] out = new byte[32];
        for (int i = 0; i < 4; i++) {
            long v = s[i];
            for (int b = 0; b < 8; b++) { out[i * 8 + b] = (byte) (v >>> (b * 8)); }
        }
        return out;
    }

    /** 解 PoW：在 [0, difficulty) 内找 n 使 DeepSeekHashV1(salt_expireAt_n) == challenge。
     *  prefix 固定，内部复用缓冲、只跑一次吸收置换，低端手表上约 1~3 秒。 */
    public static long solve(String challengeHex, String salt, long expireAt, long difficulty) {
        if (challengeHex == null || challengeHex.length() != 64) return -1;
        // 解析 challenge（小端字节序进 lane，与 hash 输出格式一致）
        long[] target = new long[4];
        try {
            for (int i = 0; i < 4; i++) {
                long v = 0;
                for (int b = 0; b < 8; b++) {
                    int pair = Integer.parseInt(
                            challengeHex.substring((i * 8 + b) * 2, (i * 8 + b) * 2 + 2), 16);
                    v |= ((long) pair) << (b * 8);
                }
                target[i] = v;
            }
        } catch (Exception e) {
            return -1;
        }
        long t0 = target[0], t1 = target[1], t2 = target[2], t3 = target[3];

        byte[] prefix;
        try {
            prefix = (salt + "_" + expireAt + "_").getBytes("UTF-8");
        } catch (Exception e) {
            return -1;
        }
        if (prefix.length + 10 > RATE - 1) return -1;   // nonce 最多 10 位数字

        byte[] buf = new byte[RATE];
        System.arraycopy(prefix, 0, buf, 0, prefix.length);
        buf[RATE - 1] = (byte) 0x80;
        long[] s = new long[25];
        byte[] nb = new byte[12];
        long diff = difficulty > 0 ? difficulty : 144000;
        for (long n = 0; n < diff; n++) {
            int nl = 0;
            long v = n;
            do { nb[nl++] = (byte) ('0' + (v % 10)); v /= 10; } while (v > 0);
            int pos = prefix.length;
            for (int i = nl - 1; i >= 0; i--) buf[pos++] = nb[i];
            buf[pos] = 0x06;
            // 吸收该块
            java.util.Arrays.fill(s, 0L);
            absorbBlock(s, buf);
            if (s[0] == t0 && s[1] == t1 && s[2] == t2 && s[3] == t3) {
                return n;
            }
        }
        return -1;
    }

    // ---------------------------------------------------------------- 内部

    private static void absorbBlock(long[] s, byte[] buf) {
        for (int i = 0; i < RATE / 8; i++) {
            long v = 0;
            int p = i * 8;
            for (int b = 7; b >= 0; b--) v = (v << 8) | (buf[p + b] & 0xFFL);
            s[i] ^= v;
        }
        keccakF(s);
    }

    private static void keccakF(long[] s) {
        long[] b = new long[25];
        long[] c = new long[5];
        for (int round = ROUNDS_FIRST; round <= ROUNDS_LAST; round++) {
            // theta
            for (int x = 0; x < 5; x++) {
                c[x] = s[x] ^ s[x + 5] ^ s[x + 10] ^ s[x + 15] ^ s[x + 20];
            }
            for (int x = 0; x < 5; x++) {
                long d = c[(x + 4) % 5] ^ Long.rotateLeft(c[(x + 1) % 5], 1);
                for (int y = 0; y < 5; y++) s[x + 5 * y] ^= d;
            }
            // rho + pi
            for (int x = 0; x < 5; x++) {
                for (int y = 0; y < 5; y++) {
                    int idx = x + 5 * y;
                    b[y + 5 * ((2 * x + 3 * y) % 5)] = Long.rotateLeft(s[idx], ROT[idx]);
                }
            }
            // chi
            for (int y = 0; y < 5; y++) {
                for (int x = 0; x < 5; x++) {
                    s[x + 5 * y] = b[x + 5 * y]
                            ^ ((~b[(x + 1) % 5 + 5 * y]) & b[(x + 2) % 5 + 5 * y]);
                }
            }
            // iota
            s[0] ^= RC[round];
        }
    }
}
