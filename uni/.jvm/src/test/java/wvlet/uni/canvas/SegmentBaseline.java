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

import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;

/** The upper bound for CanvasAccessBench: MemorySegment access with static final layouts */
final class SegmentBaseline {
  private SegmentBaseline() {}

  private static final ValueLayout.OfInt INT =
      ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
  private static final ValueLayout.OfLong LONG =
      ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

  static long sumInts(MemorySegment s, int n) {
    long sum = 0;
    for (int i = 0; i < n; i++) {
      sum += s.get(INT, (long) i * 4);
    }
    return sum;
  }

  static long sumLongs(MemorySegment s, int n) {
    long sum = 0;
    for (int i = 0; i < n; i++) {
      sum += s.get(LONG, (long) i * 8);
    }
    return sum;
  }

  static void writeLongs(MemorySegment s, int n) {
    for (int i = 0; i < n; i++) {
      s.set(LONG, (long) i * 8, i);
    }
  }

  private static final VarHandle LONGS =
      MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

  static void copyLongBatches(MemorySegment s, long[] dest, int n) {
    for (int i = 0; i < n; i += 1024) {
      MemorySegment.copy(s, LONG, (long) i * 8, dest, i, 1024);
    }
  }

  static void loopLongBatches(byte[] b, long[] dest, int n) {
    for (int i = 0; i < n; i += 1024) {
      for (int k = 0; k < 1024; k++) {
        dest[i + k] = (long) LONGS.get(b, (i + k) * 8);
      }
    }
  }
}
