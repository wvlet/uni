package wvlet.uni.io.codec;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;

/**
 * The JVM's fast loop for {@link Snappy}: it decodes the common tags of a stream and returns at
 * the first tag it leaves to the caller's checked decoder, or near the end of the input or the
 * output.
 *
 * <p>The next 16 input bytes sit in two registers, {@code lo} and {@code hi}. Over 90% of tags in
 * columnar data are 2 or 3 input bytes (1- to 2-byte literals, 1-byte-offset copies, and
 * 2-byte-offset copies of up to 16 bytes). The inner loop decodes two such tags per iteration out
 * of {@code lo} before merging {@code hi} once, which halves {@code hi} loads, limit checks, and
 * safepoint polls and cuts the tag-to-tag shift chain in half. For those four tag forms, {@code
 * Integer.rotateRight(0xa2a2a2a2, tag) & 8} yields 0 for a 2-byte tag and 8 for a 3-byte tag in
 * two cycles without waiting on {@link #TAGS}.
 *
 * <p>Literals of 1 to 2 bytes and copies of up to 16 bytes with an offset of 8 or more share one
 * body with no branch on the tag kind, which C2 would otherwise mispredict on most tags of
 * columnar data:
 *
 * <ul>
 *   <li>A 16-byte move from {@code op - offset} to {@code op}. For a literal the table gives an
 *       offset of 8, so the move writes bytes that the next step and later tags overwrite.
 *   <li>An 8-byte store of the literal's bytes, which are bytes 1 to 7 of the tag's window. For a
 *       copy the store goes 16 bytes ahead, where later tags overwrite it.
 * </ul>
 *
 * <p>Two tags can advance {@code op} by up to 16 bytes on the first tag and write up to 24 bytes
 * from the second tag's {@code op} (up to 40 bytes total), so the loop runs only while that stays
 * below the output limit. When the inner loop breaks at a 3- to 16-byte literal or a 17- to
 * 32-byte copy with offset 8 or more, the outer loop decodes it inline before calling {@link
 * #rareTag}. Written in Java for the same reason as {@link Word8}: Scala boxes the result of
 * VarHandle.get.
 */
final class SnappyLoop {
  /** Tells the shared decoder that this platform has the loop */
  static final boolean enabled = true;

  private static final VarHandle LONGS =
      MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

  /** Input bytes the loop may read from a tag's first byte: two 8-byte loads after up to 6 bytes */
  private static final int INPUT_MARGIN = 24;

  /** Output bytes two inner-loop tags may write from the first tag's output byte (16 + 24) */
  private static final int OUTPUT_MARGIN = 40;

  /**
   * Bit 3 of {@code Integer.rotateRight(TAG_SHIFT_MASK, tag)} is 1 for 3-byte tags (lit-2 and
   * copy-2) and 0 for 2-byte tags (lit-1 and copy-1). The 8-bit pattern {@code 0xa2} repeats four
   * times so any tag byte rotates into the right bit.
   */
  private static final int TAG_SHIFT_MASK = 0xa2a2a2a2;

  /** Smallest multiple of each offset below 8 that is at least 8 */
  private static final int[] PATTERN_DISTANCE = {0, 8, 8, 9, 8, 10, 12, 14};

  /**
   * One entry per tag byte, 0 for tags the inner loop leaves to the outer loop / {@link #rareTag}:
   *
   * <ul>
   *   <li>bits 16-31: the mask for the two bytes after the tag, which hold a copy's offset
   *   <li>bits 8-10: the high offset bits of a copy with a 1-byte offset
   *   <li>bit 3: set for a literal, which makes its offset 8
   *   <li>bit 4: set for a copy, the distance ahead of {@code op} of the literal store
   *   <li>bits 11-15: the number of output bytes
   * </ul>
   *
   * An entry of 0 gives an offset of 0, which fails the offset check, so the loop needs no
   * separate test for these tags.
   */
  private static final int[] TAGS = new int[256];

  static {
    for (int tag = 0; tag < 256; tag++) {
      int x = tag >>> 2;
      int e = 0;
      switch (tag & 3) {
        case 0:
          // Literals of 1 or 2 bytes (2 or 3 input bytes including the tag)
          if (x + 1 <= 2) {
            e = 8 | ((x + 1) << 11);
          }
          break;
        case 1:
          e = (0xff << 16) | ((tag >>> 5) << 8) | 16 | ((4 + (x & 7)) << 11);
          break;
        case 2:
          if (x + 1 <= 16) {
            e = (0xffff << 16) | 16 | ((x + 1) << 11);
          }
          break;
        default:
          break;
      }
      TAGS[tag] = e;
    }
  }

  private SnappyLoop() {}

  /** The input and output positions as one value: ip in the high 32 bits, op in the low 32 */
  private static long state(int ip, int op) {
    return ((long) ip << 32) | op;
  }

  /**
   * Decodes tags from src[ip] on, writing from out[op] on and never at or past out[limit]. Returns
   * the new ip in the high 32 bits and the new op in the low 32. It stops, having consumed whole
   * tags only, at a tag it doesn't decode (a corrupt one included), within 24 bytes of {@code
   * end}, or within 40 bytes of {@code limit}; the caller decodes one tag and may call again.
   */
  static long run(byte[] src, int ip, int end, byte[] out, int op, int limit) {
    final int ipLimit = end - INPUT_MARGIN;
    final int opLimit = limit - OUTPUT_MARGIN;
    while (ip <= ipLimit && op <= opLimit) {
      long lo = (long) LONGS.get(src, ip);
      long hi = (long) LONGS.get(src, ip + 8);
      // The bytes of lo before hi's are merged in: enough for tag0, and ready a step earlier
      long t = lo;
      while (ip <= ipLimit && op <= opLimit) {
        int tag0 = (int) t;
        int e0 = TAGS[tag0 & 0xff];
        int off0 = ((int) (lo >>> 8) & (e0 >>> 16)) | (e0 & 0x708);
        // One test for an offset below 8, an offset before the output's start, and an entry of 0
        if (((off0 - 8) | (op - off0)) < 0) {
          break;
        }
        int from0 = op - off0;
        LONGS.set(out, op, (long) LONGS.get(out, from0));
        LONGS.set(out, op + 8, (long) LONGS.get(out, from0 + 8));
        LONGS.set(out, op + (e0 & 16), lo >>> 8);
        op += (e0 >>> 11) & 31;
        int s0 = Integer.rotateRight(TAG_SHIFT_MASK, tag0) & 8;
        ip += 2 + (s0 >>> 3);
        long lo1 = (lo >>> 16) >>> s0;

        int tag1 = (int) lo1;
        int e1 = TAGS[tag1 & 0xff];
        int off1 = ((int) (lo1 >>> 8) & (e1 >>> 16)) | (e1 & 0x708);
        if (((off1 - 8) | (op - off1)) < 0) {
          break;
        }
        int from1 = op - off1;
        LONGS.set(out, op, (long) LONGS.get(out, from1));
        LONGS.set(out, op + 8, (long) LONGS.get(out, from1 + 8));
        LONGS.set(out, op + (e1 & 16), lo1 >>> 8);
        op += (e1 >>> 11) & 31;
        int s1 = Integer.rotateRight(TAG_SHIFT_MASK, tag1) & 8;
        ip += 2 + (s1 >>> 3);
        t = (lo1 >>> 16) >>> s1;
        lo = t | (hi << (32 - s0 - s1));
        hi = (long) LONGS.get(src, ip + 8);
      }
      if (ip > ipLimit || op > opLimit) {
        break;
      }
      int rtag = src[ip] & 0xff;
      int rkind = rtag & 3;
      int rlen = (rtag >>> 2) + 1;
      if (rkind == 0 && rlen <= 16) {
        LONGS.set(out, op, (long) LONGS.get(src, ip + 1));
        LONGS.set(out, op + 8, (long) LONGS.get(src, ip + 9));
        ip += 1 + rlen;
        op += rlen;
        continue;
      }
      if (rkind == 2 && rlen <= 32) {
        int roff = (src[ip + 1] & 0xff) | ((src[ip + 2] & 0xff) << 8);
        if (roff >= 8 && roff <= op) {
          int rf = op - roff;
          LONGS.set(out, op, (long) LONGS.get(out, rf));
          LONGS.set(out, op + 8, (long) LONGS.get(out, rf + 8));
          LONGS.set(out, op + 16, (long) LONGS.get(out, rf + 16));
          LONGS.set(out, op + 24, (long) LONGS.get(out, rf + 24));
          ip += 3;
          op += rlen;
          continue;
        }
      }
      long st = rareTag(src, ip, end, out, op, limit);
      if (st < 0) {
        break;
      }
      ip = (int) (st >>> 32);
      op = (int) st;
    }
    return state(ip, op);
  }

  /**
   * Decodes the tag at src[ip], one the inner and outer fast paths don't take, when it is valid
   * and its bytes fit: a copy with a 1- or 2-byte offset, or a literal of up to 60 bytes. Returns
   * the new positions, or -1 for any other tag, which the caller's checked decoder then decodes or
   * rejects. The caller ensures ip <= end - 24 and op <= limit - 40.
   *
   * <p>Must stay above C2's FreqInlineSize (325 bytecodes) so C2 never inlines it into {@link
   * #run}.
   */
  private static long rareTag(byte[] src, int ip, int end, byte[] out, int op, int limit) {
    int tag = src[ip] & 0xff;
    int kind = tag & 3;
    int x = tag >>> 2;
    if (kind == 0) {
      int len = x + 1;
      if (len <= 16) {
        copy16(src, ip + 1, out, op);
      } else if (len <= 60 && len <= end - ip - 1 && len <= limit - op) {
        System.arraycopy(src, ip + 1, out, op, len);
      } else {
        return -1;
      }
      return state(ip + 1 + len, op + len);
    }
    int len;
    int off;
    if (kind == 1) {
      len = 4 + (x & 7);
      off = ((tag >>> 5) << 8) | (src[ip + 1] & 0xff);
    } else if (kind == 2) {
      len = x + 1;
      off = (src[ip + 1] & 0xff) | ((src[ip + 2] & 0xff) << 8);
    } else {
      return -1;
    }
    if (off <= 0 || off > op || len > limit - op) {
      return -1;
    }
    int from = op - off;
    if (off >= 8 && len <= limit - op - 8) {
      // 8 bytes at a time: each move reads bytes that are final or that an earlier move wrote
      for (int i = 0; i < len; i += 8) {
        LONGS.set(out, op + i, (long) LONGS.get(out, from + i));
      }
    } else if (off < 8 && len > 8 && len <= limit - op - 8) {
      // Repeat the short pattern for 8 bytes, then widen to a multiple of off that is at least 8
      for (int i = 0; i < 8; i++) {
        out[op + i] = out[from + i];
      }
      int dist = PATTERN_DISTANCE[off];
      for (int i = 8; i < len; i += 8) {
        LONGS.set(out, op + i, (long) LONGS.get(out, op + i - dist));
      }
    } else {
      // The ranges overlap closely, which repeats a pattern
      for (int i = 0; i < len; i++) {
        out[op + i] = out[from + i];
      }
    }
    return state(ip + kind + 1, op + len);
  }

  /** Copies 16 bytes as two 8-byte moves, the low one first */
  private static void copy16(byte[] src, int sp, byte[] dst, int dp) {
    LONGS.set(dst, dp, (long) LONGS.get(src, sp));
    LONGS.set(dst, dp + 8, (long) LONGS.get(src, sp + 8));
  }
}
