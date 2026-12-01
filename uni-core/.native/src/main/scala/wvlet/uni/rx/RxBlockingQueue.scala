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
package wvlet.uni.rx

import java.util.ArrayDeque

/**
  * Blocking queue implementation for supporting gRPC streaming with Rx
  */
class RxBlockingQueue[A] extends RxSource[A]:
  override def parents: Seq[Rx[?]] = Seq.empty

  // Guarded by itself
  private val events = ArrayDeque[RxEvent]()

  override def add(event: RxEvent): Unit = events.synchronized {
    events.add(event)
    // A waiting reader may have been cancelled, so wake them all
    events.notifyAll()
  }

  // Final, as RxRunner reads with nextUnless and would bypass an override
  final override def next: Rx[RxEvent] = nextUnless(() => false)

  private[rx] override def nextUnless(cancelled: () => Boolean): Rx[RxEvent] = Rx.const(
    take(cancelled)
  )

  // Wake the readers, so that the cancelled one returns. Nothing is added to the queue, where
  // another reader could take it
  override def cancelNext(): Unit = events.synchronized {
    events.notifyAll()
  }

  // Wait for an event. A cancelled reader takes none, and its OnCompletion is dropped
  private def take(cancelled: () => Boolean): RxEvent = events.synchronized {
    while events.isEmpty && !cancelled() do
      events.wait()
    if cancelled() then
      OnCompletion
    else
      events.poll()
  }

end RxBlockingQueue
