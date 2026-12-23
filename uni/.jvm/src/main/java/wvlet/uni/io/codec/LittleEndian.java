package wvlet.uni.io.codec;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Bulk reads and writes of little-endian values in byte arrays, for PLAIN Parquet pages, Arrow
 * buffers, and heap canvases. The same-width copies go through a little-endian ByteBuffer view,
 * whose bulk get and put copy memory when the platform is little-endian; widening ints to longs
 * goes through a byte-array view VarHandle. Written in Java for the same reason as {@link Word8}:
 * Scala boxes VarHandle.get. Callers check the ranges.
 *
 * <p>Internal to Uni: public only because Java has no package-qualified access.
 */
public final class LittleEndian {
  private static final VarHandle INTS =
      MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);

  private LittleEndian() {}

  private static ByteBuffer view(byte[] src, int off, int len) {
    return ByteBuffer.wrap(src, off, len).order(ByteOrder.LITTLE_ENDIAN);
  }

  public static void shorts(byte[] src, int off, short[] dst, int dstOff, int n) {
    view(src, off, n * 2).asShortBuffer().get(dst, dstOff, n);
  }

  public static void ints(byte[] src, int off, int[] dst, int dstOff, int n) {
    view(src, off, n * 4).asIntBuffer().get(dst, dstOff, n);
  }

  public static void intsAsLongs(byte[] src, int off, long[] dst, int dstOff, int n) {
    for (int i = 0; i < n; i++) {
      dst[dstOff + i] = (int) INTS.get(src, off + i * 4);
    }
  }

  public static void longs(byte[] src, int off, long[] dst, int dstOff, int n) {
    view(src, off, n * 8).asLongBuffer().get(dst, dstOff, n);
  }

  public static void floats(byte[] src, int off, float[] dst, int dstOff, int n) {
    view(src, off, n * 4).asFloatBuffer().get(dst, dstOff, n);
  }

  public static void doubles(byte[] src, int off, double[] dst, int dstOff, int n) {
    view(src, off, n * 8).asDoubleBuffer().get(dst, dstOff, n);
  }

  public static void putShorts(byte[] dst, int off, short[] src, int srcOff, int n) {
    view(dst, off, n * 2).asShortBuffer().put(src, srcOff, n);
  }

  public static void putInts(byte[] dst, int off, int[] src, int srcOff, int n) {
    view(dst, off, n * 4).asIntBuffer().put(src, srcOff, n);
  }

  public static void putLongs(byte[] dst, int off, long[] src, int srcOff, int n) {
    view(dst, off, n * 8).asLongBuffer().put(src, srcOff, n);
  }

  public static void putFloats(byte[] dst, int off, float[] src, int srcOff, int n) {
    view(dst, off, n * 4).asFloatBuffer().put(src, srcOff, n);
  }

  public static void putDoubles(byte[] dst, int off, double[] src, int srcOff, int n) {
    view(dst, off, n * 8).asDoubleBuffer().put(src, srcOff, n);
  }
}
