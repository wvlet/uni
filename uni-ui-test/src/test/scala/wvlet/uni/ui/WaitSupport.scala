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
package wvlet.uni.ui

import org.scalajs.dom
import wvlet.uni.dom.testing.DomTestSupport
import wvlet.uni.rx.Rx

import java.util.concurrent.TimeUnit
import scala.concurrent.{ExecutionContext, Promise}

/**
  * Waits that count steps rather than time, so they last longer on a slow machine. Each fails
  * rather than waiting forever.
  */
trait WaitSupport extends DomTestSupport:

  // Runs after the frame callbacks that were already requested
  private def nextFrame(): Rx[Unit] =
    val p = Promise[Unit]()
    dom.window.requestAnimationFrame(_ => p.success(())): Unit
    Rx.future(p.future)(using ExecutionContext.parasitic)

  /** Two animation frames, after which resize observers have run */
  protected def frames(): Rx[Unit] = nextFrame().flatMap(_ => nextFrame())

  /** Waits for a window's timer, frame, or observer */
  protected def eventually(what: String, attempts: Int = 100)(cond: => Boolean): Rx[Unit] =
    retry(what, attempts)(cond)(Rx.delay(20, TimeUnit.MILLISECONDS))

  /** Waits for something that advances once per frame, such as a scroll during a drag */
  protected def eventuallyInFrames(what: String, frames: Int = 100)(cond: => Boolean): Rx[Unit] =
    retry(what, frames)(cond)(nextFrame())

  private def retry(what: String, attempts: Int)(cond: => Boolean)(step: => Rx[Any]): Rx[Unit] =
    if cond then
      Rx.single(())
    else if attempts == 0 then
      Rx.exception(AssertionError(s"${what} was not reported"))
    else
      step.flatMap(_ => retry(what, attempts - 1)(cond)(step))

end WaitSupport
