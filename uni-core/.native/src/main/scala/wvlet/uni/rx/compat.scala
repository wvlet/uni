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

import wvlet.uni.util.SchedulerUtil
import wvlet.uni.util.ThreadUtil
import scala.util.Try
import scala.concurrent.ExecutionContext
import scala.concurrent.duration.Duration
import scala.concurrent.Await
import scala.concurrent.Promise
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
  */
object compat:

  private lazy val defaultExecutor = ExecutionContext.fromExecutorService(
    Executors.newCachedThreadPool(ThreadUtil.newDaemonThreadFactory("airframe-rx"))
  )

  def defaultExecutionContext: scala.concurrent.ExecutionContext = defaultExecutor

  private[rx] lazy val scheduledThreadManager = SchedulerUtil.newScheduledThreadPool(
    1,
    ThreadUtil.newDaemonThreadFactory("rx-timer")
  )

  /** Run a body that may block, on a pool thread */
  private[rx] def runBlocking(body: => Unit): Unit = defaultExecutionContext.execute(() =>
    scala.concurrent.blocking(body)
  )

  def scheduleOnce[U](delayMills: Long)(body: => U): Cancelable =
    val schedule = scheduledThreadManager.schedule(
      new Runnable:
        override def run(): Unit = body
      ,
      delayMills,
      TimeUnit.MILLISECONDS
    )
    Cancelable { () =>
      schedule.cancel(false)
    }

  /**
    * Run `body` after `initialDelayMillis`, then every `periodMillis` after the previous run ends.
    */
  def schedulePeriodically(initialDelayMillis: Long, periodMillis: Long)(
      body: => Unit
  ): Cancelable =
    val schedule = scheduledThreadManager.scheduleWithFixedDelay(
      new Runnable:
        override def run(): Unit = body
      ,
      initialDelayMillis.max(0L),
      periodMillis.max(1L),
      TimeUnit.MILLISECONDS
    )
    Cancelable { () =>
      schedule.cancel(false)
    }

  lazy val defaultFrameProvider: RxFrameProvider =
    RxFrameProvider.fromTime(16L)(using RxTimeProvider.system)

  def toSeq[A](rx: Rx[A]): Seq[A] =
    val s = Seq.newBuilder[A]
    // Holds the failure as a value, since a failed Promise wraps an Error in an ExecutionException
    val end = Promise[Option[Throwable]]()
    val c   =
      RxRunner.run(rx) {
        case OnNext(v) =>
          s.synchronized {
            s += v.asInstanceOf[A]
          }
        case OnFailure(e) =>
          end.trySuccess(Some(e))
        case OnCompletion =>
          end.trySuccess(None)
      }
    try Await.result(end.future, Duration.Inf).foreach(e => throw e)
    finally c.cancel
    s.synchronized {
      s.result()
    }

  private[rx] def await[A](rx: RxOps[A]): A =
    val p = Promise[A]()
    val c =
      RxRunner.runOnce(rx) {
        case OnNext(v) =>
          p.trySuccess(v.asInstanceOf[A])
        case OnFailure(e) =>
          p.tryFailure(e)
        case OnCompletion =>
          // If promise not yet completed, complete with Unit (for Rx[Unit] tests)
          p.trySuccess(().asInstanceOf[A])
      }
    try Await.result(p.future, Duration.Inf)
    finally c.cancel

end compat
