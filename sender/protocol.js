/* LightCable 光学传输协议 v2 —— 发送端与接收端共用的编解码逻辑
 * 帧 = 16 字节帧头 + 定长数据块；数据块按组做 Reed-Solomon 纠删码（每组 12% 冗余），
 * 因此丢失少量帧（如 5%）仍可还原出完整文件。 */
(function (root) {
  'use strict';

  var MAGIC = 0x4c;      // 'L'
  var VERSION = 2;
  var HEADER = 16;       // 头部字节数
  var MAX_CHUNKS = 65535;
  var B32 = 'ABCDEFGHIJKLMNOPQRSTUVWXYZ234567';

  /* 纠删码参数：每 GROUP_SIZE 个数据块生成 ceil(k*PARITY_PERCENT/100) 个校验块 */
  var GROUP_SIZE = 100;
  var PARITY_PERCENT = 15;   // 15% 冗余：收到约 95% 帧即可还原

  /* ---------------- CRC32 ---------------- */
  var CRC_TABLE = (function () {
    var t = new Int32Array(256), c, i, k;
    for (i = 0; i < 256; i++) {
      c = i;
      for (k = 0; k < 8; k++) c = (c & 1) ? (0xEDB88320 ^ (c >>> 1)) : (c >>> 1);
      t[i] = c;
    }
    return t;
  })();

  function crc32(bytes) {
    var c = -1;
    for (var i = 0; i < bytes.length; i++) {
      c = CRC_TABLE[(c ^ bytes[i]) & 0xff] ^ (c >>> 8);
    }
    return (c ^ -1) >>> 0;
  }

  /* ---------------- GF(256) 与柯西矩阵（与 Java 端保持一致） ---------------- */
  var EXP = new Uint8Array(512);
  var LOG = new Uint8Array(256);
  (function () {
    var x = 1;
    for (var i = 0; i < 255; i++) {
      EXP[i] = x;
      LOG[x] = i;
      x <<= 1;
      if (x & 0x100) x ^= 0x11d;
    }
    for (var j = 255; j < 512; j++) EXP[j] = EXP[j - 255];
  })();

  function gfMul(a, b) {
    if (a === 0 || b === 0) return 0;
    return EXP[LOG[a] + LOG[b]];
  }
  function gfInv(a) { return EXP[255 - LOG[a]]; }

  /* ---------------- Base32（只含 A-Z2-7，可直接用二维码字母数字模式） ---------------- */
  function base32Encode(bytes) {
    var out = '', bits = 0, value = 0;
    for (var i = 0; i < bytes.length; i++) {
      value = (value << 8) | bytes[i];
      bits += 8;
      while (bits >= 5) {
        out += B32[(value >>> (bits - 5)) & 31];
        bits -= 5;
      }
    }
    if (bits > 0) out += B32[(value << (5 - bits)) & 31];
    return out;
  }

  function base32Decode(text) {
    var clean = String(text).toUpperCase().replace(/[^A-Z2-7]/g, '');
    var out = [], bits = 0, value = 0, idx;
    for (var i = 0; i < clean.length; i++) {
      idx = B32.indexOf(clean[i]);
      if (idx < 0) continue;
      value = (value << 5) | idx;
      bits += 5;
      if (bits >= 8) {
        out.push((value >>> (bits - 8)) & 0xff);
        bits -= 8;
      }
    }
    return new Uint8Array(out);
  }

  /* ---------------- 工具 ---------------- */
  function utf8Encode(str) {
    var out = [];
    for (var i = 0; i < str.length; i++) {
      var c = str.charCodeAt(i);
      if (c < 0x80) out.push(c);
      else if (c < 0x800) {
        out.push(0xc0 | (c >> 6), 0x80 | (c & 0x3f));
      } else if (c >= 0xd800 && c <= 0xdbff && i + 1 < str.length) {
        var c2 = str.charCodeAt(i + 1);
        var cp = 0x10000 + ((c - 0xd800) << 10) + (c2 - 0xdc00);
        out.push(0xf0 | (cp >> 18), 0x80 | ((cp >> 12) & 0x3f), 0x80 | ((cp >> 6) & 0x3f), 0x80 | (cp & 0x3f));
        i++;
      } else {
        out.push(0xe0 | (c >> 12), 0x80 | ((c >> 6) & 0x3f), 0x80 | (c & 0x3f));
      }
    }
    return new Uint8Array(out);
  }

  function utf8Decode(bytes) {
    var out = '', i = 0;
    while (i < bytes.length) {
      var b = bytes[i++];
      if (b < 0x80) out += String.fromCharCode(b);
      else if (b >= 0xc0 && b < 0xe0) out += String.fromCharCode(((b & 0x1f) << 6) | (bytes[i++] & 0x3f));
      else if (b >= 0xe0 && b < 0xf0) out += String.fromCharCode(((b & 0x0f) << 12) | ((bytes[i++] & 0x3f) << 6) | (bytes[i++] & 0x3f));
      else {
        var cp = ((b & 0x07) << 18) | ((bytes[i++] & 0x3f) << 12) | ((bytes[i++] & 0x3f) << 6) | (bytes[i++] & 0x3f);
        cp -= 0x10000;
        out += String.fromCharCode(0xd800 + (cp >> 10), 0xdc00 + (cp & 0x3ff));
      }
    }
    return out;
  }

  /* ---------------- 分组布局（两端必须完全一致） ---------------- */
  function groupLayout(dataCount) {
    var groups = [];
    var start = 0, parityOffset = 0;
    while (start < dataCount) {
      var k = Math.min(GROUP_SIZE, dataCount - start);
      var m = Math.max(1, Math.ceil(k * PARITY_PERCENT / 100));
      groups.push({ start: start, k: k, m: m, parityOffset: parityOffset });
      start += k;
      parityOffset += m;
    }
    return groups;
  }

  function parityCountFor(dataCount) {
    var groups = groupLayout(dataCount), p = 0;
    for (var i = 0; i < groups.length; i++) p += groups[i].m;
    return p;
  }

  /* 柯西矩阵系数：数据坐标 y=i，校验坐标 x=k+j，C(j,i)=1/(x^y) */
  function cauchyCoeff(k, j, i) {
    return gfInv((k + j) ^ i);
  }

  /* ---------------- 组帧 ---------------- */
  function newFileId() {
    return (Math.floor(Math.random() * 0xffffffff) >>> 0) || 0x1a2b3c4d;
  }

  /* 把文件编码成带纠删码的帧载荷：返回 { payloads, dataCount, parityCount, total, chunkSize } */
  function encodeFile(bytes, chunkSize, meta) {
    chunkSize = Math.max(64, Math.min(2000, chunkSize | 0));

    // 元数据块（索引 0），不足 chunkSize 用 0 补齐；名称过长时逐步缩短
    var metaBytes;
    var name = meta.name || 'file.bin';
    var type = meta.type || '';
    while (true) {
      metaBytes = utf8Encode(JSON.stringify({ n: name, s: bytes.length, t: type }));
      if (metaBytes.length <= chunkSize || name.length <= 1) break;
      name = name.slice(0, Math.max(1, Math.floor(name.length * 0.7)));
      type = '';
    }
    if (metaBytes.length > chunkSize) throw new Error('文件名为空');

    var fileChunks = Math.ceil(bytes.length / chunkSize);
    var dataBlocks = [];
    var metaBlock = new Uint8Array(chunkSize);
    metaBlock.set(metaBytes);
    dataBlocks.push(metaBlock);
    for (var ci = 0; ci < fileChunks; ci++) {
      var b = new Uint8Array(chunkSize);
      var s = ci * chunkSize;
      b.set(bytes.subarray(s, Math.min(s + chunkSize, bytes.length)));
      dataBlocks.push(b);
    }

    var dataCount = dataBlocks.length;
    var groups = groupLayout(dataCount);
    var parityCount = 0;
    for (var gi = 0; gi < groups.length; gi++) parityCount += groups[gi].m;
    var total = dataCount + parityCount;

    var payloads = new Array(total);
    for (var di = 0; di < dataCount; di++) payloads[di] = dataBlocks[di];

    // 计算校验块
    var pIndex = dataCount;
    for (var g = 0; g < groups.length; g++) {
      var grp = groups[g], k = grp.k, m = grp.m;
      // 校验系数矩阵 m x k
      var coeffs = [];
      for (var j = 0; j < m; j++) {
        var row = new Uint8Array(k);
        for (var i = 0; i < k; i++) row[i] = cauchyCoeff(k, j, i);
        coeffs.push(row);
      }
      for (var pj = 0; pj < m; pj++) {
        var par = new Uint8Array(chunkSize);
        var crow = coeffs[pj];
        for (var pi = 0; pi < k; pi++) {
          var coeff = crow[pi];
          var src = dataBlocks[grp.start + pi];
          var logc = LOG[coeff];
          for (var pos = 0; pos < chunkSize; pos++) {
            var v = src[pos];
            if (v !== 0) par[pos] ^= EXP[logc + LOG[v]];
          }
        }
        payloads[pIndex++] = par;
      }
    }

    if (total > MAX_CHUNKS) throw new Error('文件过大（帧数超过上限）');
    return { payloads: payloads, dataCount: dataCount, parityCount: parityCount, total: total, chunkSize: chunkSize };
  }

  // 单帧文本：全大写 Base32，可直接放进二维码字母数字模式
  function frameText(fileId, dataCount, parityCount, index, payload) {
    var buf = new Uint8Array(HEADER + payload.length);
    buf[0] = MAGIC;
    buf[1] = VERSION;
    buf[2] = (fileId >>> 24) & 0xff;
    buf[3] = (fileId >>> 16) & 0xff;
    buf[4] = (fileId >>> 8) & 0xff;
    buf[5] = fileId & 0xff;
    buf[6] = (dataCount >>> 8) & 0xff;
    buf[7] = dataCount & 0xff;
    buf[8] = (parityCount >>> 8) & 0xff;
    buf[9] = parityCount & 0xff;
    buf[10] = (index >>> 8) & 0xff;
    buf[11] = index & 0xff;
    var c = crc32(payload);
    buf[12] = (c >>> 24) & 0xff;
    buf[13] = (c >>> 16) & 0xff;
    buf[14] = (c >>> 8) & 0xff;
    buf[15] = c & 0xff;
    buf.set(payload, HEADER);
    return base32Encode(buf);
  }

  // 解析一帧文本，返回 {fileId,dataCount,parityCount,total,index,payload} 或 null
  function parseFrame(text) {
    var bin;
    try { bin = base32Decode(text); } catch (e) { return null; }
    if (bin.length < HEADER) return null;
    if (bin[0] !== MAGIC || bin[1] !== VERSION) return null;
    var fileId = ((bin[2] << 24) | (bin[3] << 16) | (bin[4] << 8) | bin[5]) >>> 0;
    var dataCount = (bin[6] << 8) | bin[7];
    var parityCount = (bin[8] << 8) | bin[9];
    var index = (bin[10] << 8) | bin[11];
    var crc = ((bin[12] << 24) | (bin[13] << 16) | (bin[14] << 8) | bin[15]) >>> 0;
    var total = dataCount + parityCount;
    if (dataCount < 1 || total < 1 || total > MAX_CHUNKS || index >= total) return null;
    var payload = bin.subarray(HEADER);
    if (payload.length < 1) return null;
    if (crc32(payload) !== crc) return null;
    return { fileId: fileId, dataCount: dataCount, parityCount: parityCount, total: total, index: index, payload: payload };
  }

  function parseMeta(payload) {
    var len = payload.length;
    while (len > 0 && payload[len - 1] === 0) len--;
    try {
      var o = JSON.parse(utf8Decode(payload.subarray(0, len)));
      if (typeof o.s !== 'number' || typeof o.n !== 'string') return null;
      return { name: o.n, size: o.s, type: typeof o.t === 'string' ? o.t : '' };
    } catch (e) { return null; }
  }

  /* ---------------- 重组器（发送端自测 / 逻辑校验用；与 Java 的 FrameAssembler 等价） ---------------- */
  function Assembler() {
    this.fileId = null; this.dataCount = 0; this.parityCount = 0; this.total = 0;
    this.blocks = []; this.have = 0; this.meta = null; this.result = null;
  }
  Assembler.prototype.reset = function () {
    this.fileId = null; this.dataCount = 0; this.parityCount = 0; this.total = 0;
    this.blocks = []; this.have = 0; this.meta = null; this.result = null;
  };
  Assembler.prototype.push = function (frame) {
    if (this.fileId === null) {
      this.fileId = frame.fileId;
      this.dataCount = frame.dataCount;
      this.parityCount = frame.parityCount;
      this.total = frame.total;
      this.blocks = new Array(this.total);
      this.have = 0;
    } else if (frame.fileId !== this.fileId) {
      return 'ignore';
    }
    if (frame.dataCount !== this.dataCount || frame.parityCount !== this.parityCount) return 'ignore';
    if (this.blocks[frame.index]) return 'dup';
    this.blocks[frame.index] = new Uint8Array(frame.payload);
    this.have++;
    if (this.have >= this.dataCount && !this.result) {
      this.tryDecode();
    }
    return this.result ? 'done' : 'ok';
  };
  Assembler.prototype.progress = function () {
    return this.total ? this.have / this.total : 0;
  };

  Assembler.prototype.tryDecode = function () {
    var d = this.dataCount, k = d, groups = groupLayout(d), i, g;
    // 每个组都有足够多的块才能解码
    for (g = 0; g < groups.length; g++) {
      var grp = groups[g], avail = 0;
      for (i = 0; i < grp.k; i++) if (this.blocks[grp.start + i]) avail++;
      for (i = 0; i < grp.m; i++) if (this.blocks[d + grp.parityOffset + i]) avail++;
      if (avail < grp.k) return false;
    }
    var data = new Array(d);
    var blockLen = this.blocks[0] ? this.blocks[0].length : 0;
    if (!blockLen) {
      for (i = 0; i < this.total; i++) if (this.blocks[i]) { blockLen = this.blocks[i].length; break; }
    }
    for (g = 0; g < groups.length; g++) {
      var group = groups[g], kk = group.k, mm = group.m;
      var local = new Array(kk), missing = 0;
      for (i = 0; i < kk; i++) {
        var b = this.blocks[group.start + i];
        if (b) local[i] = b; else missing++;
      }
      if (missing === 0) {
        for (i = 0; i < kk; i++) data[group.start + i] = local[i];
        continue;
      }
      // 选出 k 个可用块：全部可用数据块 + 若干校验块
      var rows = []; // {type:'data', idx:i} or {type:'parity', j:j, block}
      for (i = 0; i < kk; i++) if (local[i]) rows.push({ dataIdx: i, block: local[i] });
      for (var j = 0; j < mm && rows.length < kk; j++) {
        var pb = this.blocks[d + group.parityOffset + j];
        if (pb) rows.push({ parityJ: j, block: pb });
      }
      if (rows.length < kk) return false;
      // 构造 k x k 矩阵
      var M = [];
      for (var r = 0; r < kk; r++) {
        var row = new Uint8Array(kk);
        if (rows[r].dataIdx !== undefined) row[rows[r].dataIdx] = 1;
        else for (var c = 0; c < kk; c++) row[c] = cauchyCoeff(kk, rows[r].parityJ, c);
        M.push(row);
      }
      var inv = invertMatrix(M, kk);
      if (!inv) return false;
      // 只计算缺失的数据块
      for (i = 0; i < kk; i++) {
        if (local[i]) continue;
        var out = new Uint8Array(blockLen);
        for (var q = 0; q < kk; q++) {
          var coeff = inv[i][q];
          if (!coeff) continue;
          var srcBlock = rows[q].block;
          var lc = LOG[coeff];
          for (var pos = 0; pos < blockLen; pos++) {
            var v = srcBlock[pos];
            if (v !== 0) out[pos] ^= EXP[lc + LOG[v]];
          }
        }
        local[i] = out;
      }
      for (i = 0; i < kk; i++) data[group.start + i] = local[i];
    }

    // 解析元数据块
    var meta = parseMeta(data[0]);
    if (!meta) return false;
    var size = meta.size;
    if (size < 0) return false;
    var outBytes = new Uint8Array(size);
    var off = 0;
    for (i = 1; i < d; i++) {
      var blk = data[i];
      var take = Math.min(blockLen, size - off);
      if (take > 0) { outBytes.set(blk.subarray(0, take), off); off += take; }
    }
    if (off !== size) return false;

    this.meta = meta;
    this.result = outBytes;
    return true;
  };

  function invertMatrix(a, n) {
    var m = [];
    for (var i = 0; i < n; i++) {
      var row = new Uint8Array(n * 2);
      for (var j = 0; j < n; j++) row[j] = a[i][j];
      row[n + i] = 1;
      m.push(row);
    }
    for (var col = 0; col < n; col++) {
      var piv = -1;
      for (var r = col; r < n; r++) if (m[r][col] !== 0) { piv = r; break; }
      if (piv < 0) return null;
      if (piv !== col) { var tmp = m[piv]; m[piv] = m[col]; m[col] = tmp; }
      var invP = gfInv(m[col][col]);
      for (var c = 0; c < n * 2; c++) m[col][c] = gfMul(m[col][c], invP);
      for (var r2 = 0; r2 < n; r2++) {
        if (r2 === col) continue;
        var f = m[r2][col];
        if (!f) continue;
        for (var c2 = 0; c2 < n * 2; c2++) m[r2][c2] ^= gfMul(f, m[col][c2]);
      }
    }
    var inv = [];
    for (var i2 = 0; i2 < n; i2++) {
      var outRow = new Uint8Array(n);
      for (var j2 = 0; j2 < n; j2++) outRow[j2] = m[i2][n + j2];
      inv.push(outRow);
    }
    return inv;
  }

  Assembler.prototype.assemble = function () {
    return this.result ? new Uint8Array(this.result) : null;
  };

  root.LC = {
    MAGIC: MAGIC, VERSION: VERSION, HEADER: HEADER, MAX_CHUNKS: MAX_CHUNKS,
    GROUP_SIZE: GROUP_SIZE, PARITY_PERCENT: PARITY_PERCENT,
    crc32: crc32,
    gfMul: gfMul,
    base32Encode: base32Encode,
    base32Decode: base32Decode,
    utf8Encode: utf8Encode,
    utf8Decode: utf8Decode,
    groupLayout: groupLayout,
    parityCountFor: parityCountFor,
    newFileId: newFileId,
    encodeFile: encodeFile,
    frameText: frameText,
    parseFrame: parseFrame,
    parseMeta: parseMeta,
    Assembler: Assembler
  };
})(typeof window !== 'undefined' ? window : globalThis);
