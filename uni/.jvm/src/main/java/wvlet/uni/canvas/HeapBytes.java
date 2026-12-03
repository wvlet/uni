/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package wvlet.uni.canvas;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Little-endian access to byte arrays for HeapCanvas: one load or store per value through
 * byte-array view VarHandles, and bulk copies through ByteBuffer views, which copy memory when the
 * platform is little-endian. Written in Java because Scala boxes VarHandle.get. Callers check the
 * ranges.
 */
final class HeapBytes {
  private HeapBytes() {}

  private static final VarHandle SHORTS =
      MethodHandles.byteArrayViewVarHandle(short[].class, ByteOrder.LITTLE_ENDIAN);
  private static final VarHandle INTS =
      MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
  private static final VarHandle LONGS =
      MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

  static short getShort(byte[] b, int i) {
    return (short) SHORTS.get(b, i);
  }

  static int getInt(byte[] b, int i) {
    return (int) INTS.get(b, i);
  }

  static long getLong(byte[] b, int i) {
    return (long) LONGS.get(b, i);
  }

  static void putShort(byte[] b, int i, short v) {
    SHORTS.set(b, i, v);
  }

  static void putInt(byte[] b, int i, int v) {
    INTS.set(b, i, v);
  }

  static void putLong(byte[] b, int i, long v) {
    LONGS.set(b, i, v);
  }

  private static ByteBuffer view(byte[] b, int i, int len) {
    return ByteBuffer.wrap(b, i, len).order(ByteOrder.LITTLE_ENDIAN);
  }

  static void getShorts(byte[] b, int i, short[] dst, int dstOff, int n) {
    view(b, i, n * 2).asShortBuffer().get(dst, dstOff, n);
  }

  static void getInts(byte[] b, int i, int[] dst, int dstOff, int n) {
    view(b, i, n * 4).asIntBuffer().get(dst, dstOff, n);
  }

  static void getLongs(byte[] b, int i, long[] dst, int dstOff, int n) {
    view(b, i, n * 8).asLongBuffer().get(dst, dstOff, n);
  }

  static void getFloats(byte[] b, int i, float[] dst, int dstOff, int n) {
    view(b, i, n * 4).asFloatBuffer().get(dst, dstOff, n);
  }

  static void getDoubles(byte[] b, int i, double[] dst, int dstOff, int n) {
    view(b, i, n * 8).asDoubleBuffer().get(dst, dstOff, n);
  }

  static void putShorts(byte[] b, int i, short[] src, int srcOff, int n) {
    view(b, i, n * 2).asShortBuffer().put(src, srcOff, n);
  }

  static void putInts(byte[] b, int i, int[] src, int srcOff, int n) {
    view(b, i, n * 4).asIntBuffer().put(src, srcOff, n);
  }

  static void putLongs(byte[] b, int i, long[] src, int srcOff, int n) {
    view(b, i, n * 8).asLongBuffer().put(src, srcOff, n);
  }

  static void putFloats(byte[] b, int i, float[] src, int srcOff, int n) {
    view(b, i, n * 4).asFloatBuffer().put(src, srcOff, n);
  }

  static void putDoubles(byte[] b, int i, double[] src, int srcOff, int n) {
    view(b, i, n * 8).asDoubleBuffer().put(src, srcOff, n);
  }
}
