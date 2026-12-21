package com.lightcable.receiver;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * LightCable 协议 v2 的接收端实现：Base32 解码 → 帧头校验 → CRC32 → 分块收集
 * → Reed-Solomon 纠删解码（每组 12% 冗余）→ 还原原始文件。
 * 丢帧时只要每组可用块数不少于数据块数即可恢复，因此收到约 90% 帧就能出文件。
 */
final class FrameAssembler {

    static final int MAGIC = 0x4c;
    static final int VERSION = 2;
    static final int HEADER = 16;
    static final int MAX_CHUNKS = 65535;
    static final int GROUP_SIZE = 100;
    static final int PARITY_PERCENT = 15;

    static final int IGNORE = 0;
    static final int ACCEPTED = 1;
    static final int DUPLICATE = 2;
    static final int COMPLETED = 3;

    private static final char[] B32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567".toCharArray();
    private static final int[] B32_INDEX = new int[128];

    static {
        for (int i = 0; i < B32_INDEX.length; i++) B32_INDEX[i] = -1;
        for (int i = 0; i < B32.length; i++) B32_INDEX[B32[i]] = i;
    }

    /* ---------------- CRC32 ---------------- */
    private static final int[] CRC_TABLE = new int[256];

    static {
        for (int i = 0; i < 256; i++) {
            int c = i;
            for (int k = 0; k < 8; k++) c = ((c & 1) != 0) ? (0xEDB88320 ^ (c >>> 1)) : (c >>> 1);
            CRC_TABLE[i] = c;
        }
    }

    static int crc32(byte[] data, int offset, int length) {
        int c = -1;
        for (int i = offset; i < offset + length; i++) {
            c = CRC_TABLE[(c ^ data[i]) & 0xff] ^ (c >>> 8);
        }
        return (c ^ -1);
    }

    /* ---------------- GF(256) ---------------- */
    private static final int[] EXP = new int[512];
    private static final int[] LOG = new int[256];

    static {
        int x = 1;
        for (int i = 0; i < 255; i++) {
            EXP[i] = x;
            LOG[x] = i;
            x <<= 1;
            if ((x & 0x100) != 0) x ^= 0x11d;
        }
        for (int j = 255; j < 512; j++) EXP[j] = EXP[j - 255];
    }

    static int gfMul(int a, int b) {
        if (a == 0 || b == 0) return 0;
        return EXP[LOG[a] + LOG[b]];
    }

    static int gfInv(int a) {
        return EXP[255 - LOG[a]];
    }

    /** 柯西矩阵系数：数据坐标 y=i，校验坐标 x=k+j，C(j,i)=1/(x^y)，与发送端一致。 */
    static int cauchyCoeff(int k, int j, int i) {
        return gfInv((k + j) ^ i);
    }

    /* ---------------- Base32 ---------------- */
    static byte[] base32Decode(String text) {
        int n = text.length();
        byte[] out = new byte[n * 5 / 8];
        int bits = 0, value = 0, pos = 0;
        for (int i = 0; i < n; i++) {
            char ch = text.charAt(i);
            if (ch >= 128) continue;
            int idx = B32_INDEX[ch];
            if (idx < 0) {
                if (ch >= 'a' && ch <= 'z') idx = ch - 'a';
                else continue;
            }
            value = (value << 5) | idx;
            bits += 5;
            if (bits >= 8) {
                if (pos < out.length) out[pos++] = (byte) ((value >>> (bits - 8)) & 0xff);
                bits -= 8;
            }
        }
        if (pos == out.length) return out;
        byte[] trimmed = new byte[pos];
        System.arraycopy(out, 0, trimmed, 0, pos);
        return trimmed;
    }

    /* ---------------- 帧解析 ---------------- */
    static final class Frame {
        int fileId;
        int dataCount;
        int parityCount;
        int total;
        int index;
        byte[] payload;
    }

    static Frame parse(String text) {
        if (text == null || text.length() < 26) return null;
        byte[] bin = base32Decode(text.trim());
        if (bin.length < HEADER) return null;
        if ((bin[0] & 0xff) != MAGIC || (bin[1] & 0xff) != VERSION) return null;

        int fileId = ((bin[2] & 0xff) << 24) | ((bin[3] & 0xff) << 16) | ((bin[4] & 0xff) << 8) | (bin[5] & 0xff);
        int dataCount = ((bin[6] & 0xff) << 8) | (bin[7] & 0xff);
        int parityCount = ((bin[8] & 0xff) << 8) | (bin[9] & 0xff);
        int index = ((bin[10] & 0xff) << 8) | (bin[11] & 0xff);
        int crc = ((bin[12] & 0xff) << 24) | ((bin[13] & 0xff) << 16) | ((bin[14] & 0xff) << 8) | (bin[15] & 0xff);
        int total = dataCount + parityCount;
        if (dataCount < 1 || total < 1 || total > MAX_CHUNKS || index >= total) return null;

        int len = bin.length - HEADER;
        if (len < 1) return null;
        byte[] payload = new byte[len];
        System.arraycopy(bin, HEADER, payload, 0, len);
        if (crc32(payload, 0, len) != crc) return null;

        Frame f = new Frame();
        f.fileId = fileId;
        f.dataCount = dataCount;
        f.parityCount = parityCount;
        f.total = total;
        f.index = index;
        f.payload = payload;
        return f;
    }

    /* ---------------- 分组布局 ---------------- */
    private static List<int[]> groupLayout(int dataCount) {
        List<int[]> groups = new ArrayList<>();
        int start = 0, parityOffset = 0;
        while (start < dataCount) {
            int k = Math.min(GROUP_SIZE, dataCount - start);
            int m = Math.max(1, (k * PARITY_PERCENT + 99) / 100);
            groups.add(new int[]{start, k, m, parityOffset});
            start += k;
            parityOffset += m;
        }
        return groups;
    }

    /* ---------------- 重组状态 ---------------- */
    private int fileId = -1;
    private int dataCount;
    private int parityCount;
    private int total;
    private byte[][] blocks;
    private int blockLen;
    private int have;
    private String name;
    private String mime = "";
    private long size = -1;
    private byte[] assembled;

    synchronized void reset() {
        fileId = -1;
        dataCount = 0;
        parityCount = 0;
        total = 0;
        blocks = null;
        blockLen = 0;
        have = 0;
        name = null;
        mime = "";
        size = -1;
        assembled = null;
    }

    synchronized boolean hasFile() {
        return fileId != -1;
    }

    synchronized int push(Frame f) {
        if (fileId == -1) {
            fileId = f.fileId;
            dataCount = f.dataCount;
            parityCount = f.parityCount;
            total = f.total;
            blocks = new byte[total][];
            blockLen = 0;
            have = 0;
            assembled = null;
        } else if (f.fileId != fileId) {
            return IGNORE;
        }
        if (f.dataCount != dataCount || f.parityCount != parityCount) return IGNORE;
        if (blocks[f.index] != null) return DUPLICATE;
        if (blockLen == 0) blockLen = f.payload.length;
        else if (f.payload.length != blockLen) return IGNORE;

        blocks[f.index] = f.payload;
        have++;
        if (assembled == null && have >= dataCount) {
            if (tryDecode()) return COMPLETED;
        }
        return ACCEPTED;
    }

    /** 已有足够数据块时进行 RS 纠删还原；任一分组块数不足返回 false 继续等帧。 */
    private boolean tryDecode() {
        int d = dataCount;
        List<int[]> groups = groupLayout(d);

        // 先做便宜的可用性检查
        for (int g = 0; g < groups.size(); g++) {
            int[] grp = groups.get(g);
            int avail = 0;
            for (int i = 0; i < grp[1]; i++) if (blocks[grp[0] + i] != null) avail++;
            for (int j = 0; j < grp[2]; j++) if (blocks[d + grp[3] + j] != null) avail++;
            if (avail < grp[1]) return false;
        }

        byte[][] data = new byte[d][];
        for (int g = 0; g < groups.size(); g++) {
            int[] grp = groups.get(g);
            int start = grp[0], k = grp[1], m = grp[2], parityOffset = grp[3];
            byte[][] local = new byte[k][];
            int missing = 0;
            for (int i = 0; i < k; i++) {
                local[i] = blocks[start + i];
                if (local[i] == null) missing++;
            }
            if (missing == 0) {
                for (int i = 0; i < k; i++) data[start + i] = local[i];
                continue;
            }

            // 选 k 个可用块：全部可用数据块 + 若干校验块
            int[] rowDataIdx = new int[k];
            int[] rowParityJ = new int[k];
            byte[][] rowBlock = new byte[k][];
            int rows = 0;
            for (int i = 0; i < k && rows < k; i++) {
                if (local[i] != null) {
                    rowDataIdx[rows] = i;
                    rowParityJ[rows] = -1;
                    rowBlock[rows] = local[i];
                    rows++;
                }
            }
            for (int j = 0; j < m && rows < k; j++) {
                byte[] pb = blocks[d + parityOffset + j];
                if (pb != null) {
                    rowDataIdx[rows] = -1;
                    rowParityJ[rows] = j;
                    rowBlock[rows] = pb;
                    rows++;
                }
            }
            if (rows < k) return false;

            int[][] mat = new int[k][k];
            for (int r = 0; r < k; r++) {
                if (rowDataIdx[r] >= 0) {
                    mat[r][rowDataIdx[r]] = 1;
                } else {
                    int pj = rowParityJ[r];
                    for (int c = 0; c < k; c++) mat[r][c] = cauchyCoeff(k, pj, c);
                }
            }
            int[][] inv = invertMatrix(mat, k);
            if (inv == null) return false;

            for (int i = 0; i < k; i++) {
                if (local[i] != null) continue;
                byte[] out = new byte[blockLen];
                for (int q = 0; q < k; q++) {
                    int coeff = inv[i][q];
                    if (coeff == 0) continue;
                    byte[] src = rowBlock[q];
                    int lc = LOG[coeff];
                    for (int pos = 0; pos < blockLen; pos++) {
                        int v = src[pos] & 0xff;
                        if (v != 0) out[pos] ^= (byte) EXP[lc + LOG[v]];
                    }
                }
                local[i] = out;
            }
            for (int i = 0; i < k; i++) data[start + i] = local[i];
        }

        // 解析元数据块（尾部补 0 需去掉）
        if (!parseMeta(data[0])) return false;
        if (size < 0 || size > Integer.MAX_VALUE) return false;

        byte[] out = new byte[(int) size];
        int off = 0;
        for (int i = 1; i < d; i++) {
            int take = (int) Math.min(blockLen, size - off);
            if (take <= 0) break;
            System.arraycopy(data[i], 0, out, off, take);
            off += take;
        }
        if (off != size) return false;

        assembled = out;
        return true;
    }

    private static int[][] invertMatrix(int[][] a, int n) {
        int[][] m = new int[n][2 * n];
        for (int i = 0; i < n; i++) {
            System.arraycopy(a[i], 0, m[i], 0, n);
            m[i][n + i] = 1;
        }
        for (int col = 0; col < n; col++) {
            int piv = -1;
            for (int r = col; r < n; r++) {
                if (m[r][col] != 0) { piv = r; break; }
            }
            if (piv < 0) return null;
            if (piv != col) {
                int[] tmp = m[piv]; m[piv] = m[col]; m[col] = tmp;
            }
            int invP = gfInv(m[col][col]);
            for (int c = 0; c < 2 * n; c++) m[col][c] = gfMul(m[col][c], invP);
            for (int r = 0; r < n; r++) {
                if (r == col) continue;
                int f = m[r][col];
                if (f == 0) continue;
                for (int c = 0; c < 2 * n; c++) m[r][c] ^= gfMul(f, m[col][c]);
            }
        }
        int[][] inv = new int[n][n];
        for (int i = 0; i < n; i++) {
            System.arraycopy(m[i], n, inv[i], 0, n);
        }
        return inv;
    }

    private boolean parseMeta(byte[] block) {
        int len = block.length;
        while (len > 0 && block[len - 1] == 0) len--;
        try {
            String json = new String(block, 0, len, StandardCharsets.UTF_8);
            org.json.JSONObject o = new org.json.JSONObject(json);
            String n = o.optString("n", "received.bin");
            if (n.trim().isEmpty()) n = "received.bin";
            name = sanitize(n);
            size = o.optLong("s", -1);
            mime = o.optString("t", "");
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static String sanitize(String n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n.length(); i++) {
            char c = n.charAt(i);
            if ("\\/:*?\"<>|".indexOf(c) >= 0 || c < 32) sb.append('_');
            else sb.append(c);
        }
        String s = sb.toString().trim();
        if (s.isEmpty()) s = "received.bin";
        if (s.length() > 120) {
            int dot = s.lastIndexOf('.');
            String ext = (dot > 0 && s.length() - dot <= 12) ? s.substring(dot) : "";
            s = s.substring(0, 110) + ext;
        }
        return s;
    }

    synchronized String fileName() { return name; }
    synchronized String mimeType() { return mime; }
    synchronized long fileSize() { return size; }
    synchronized int receivedCount() { return have; }
    synchronized int totalCount() { return total; }
    synchronized int fileId() { return fileId; }

    synchronized long receivedBytes() {
        long sum = 0;
        if (blocks == null) return 0;
        for (int i = 0; i < blocks.length; i++) if (blocks[i] != null) sum += blocks[i].length;
        return sum;
    }

    /** 返回尚未收到的帧序号（升序），用于界面提示与定向补帧。 */
    synchronized int[] missingIndices() {
        if (blocks == null || total <= 0) return new int[0];
        int count = 0;
        for (int i = 0; i < total; i++) if (blocks[i] == null) count++;
        int[] out = new int[count];
        int k = 0;
        for (int i = 0; i < total; i++) if (blocks[i] == null) out[k++] = i;
        return out;
    }

    synchronized byte[] assemble() {
        return assembled;
    }
}
