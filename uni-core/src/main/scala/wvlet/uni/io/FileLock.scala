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
package wvlet.uni.io

import java.util.concurrent.atomic.AtomicBoolean

/**
  * An exclusive lock on a file, held by this process until [[close]]. Returned by
  * [[FileSystem.tryLock]].
  *
  * The lock is advisory: it keeps out other callers of `tryLock` (in this or another process, JVM
  * or Scala Native), not plain reads and writes of the file.
  */
class FileLock private[io] (val path: IOPath, release: () => Unit) extends AutoCloseable:
  private val closed = AtomicBoolean(false)

  /** True until [[close]] is called */
  def isHeld: Boolean = !closed.get()

  /** Releases the lock and closes the file. Calling it again does nothing. */
  override def close(): Unit =
    if closed.compareAndSet(false, true) then
      release()

  override def toString: String = s"FileLock(${path.path})"
