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
package wvlet.uni.http.netty

import io.netty.channel.{
  ChannelFutureListener,
  ChannelHandlerContext,
  ChannelOutboundHandlerAdapter,
  ChannelPromise
}
import io.netty.handler.timeout.WriteTimeoutException
import io.netty.util.concurrent.{PromiseNotifier, ScheduledFuture}

import java.util.concurrent.TimeUnit

/**
  * Closes a connection whose pending writes make no progress for the timeout, such as one whose
  * client stopped reading. Netty's WriteTimeoutHandler limits the total time of each write, so it
  * also cuts off a client that keeps reading a large body slowly.
  */
private[netty] class WriteProgressTimeoutHandler(timeoutMillis: Long)
    extends ChannelOutboundHandlerAdapter:
  private val timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
  // Look several times per timeout, so a stall is found soon after it exceeds the timeout
  private val tickMillis = math.max(10L, math.min(1000L, timeoutMillis / 4))

  // All of these are used only on the event loop
  private var tick: ScheduledFuture[?] = null
  private var pendingWrites            = 0L
  private var finishedWrites           = 0L
  private var seenFinished             = 0L
  private var seenSent                 = 0L
  private var lastProgressNanos        = 0L

  private val onWriteFinished: ChannelFutureListener =
    _ =>
      pendingWrites -= 1
      finishedWrites += 1

  override def write(ctx: ChannelHandlerContext, msg: Any, promise: ChannelPromise): Unit =
    // The caller's promise may notify on a handler thread, late or concurrently with the event
    // loop, so count with a promise of this handler. A void promise takes no listener
    val p = ctx.newPromise()
    PromiseNotifier.cascade(p, promise.unvoid())
    pendingWrites += 1
    p.addListener(onWriteFinished)
    if tick == null then
      seenFinished = finishedWrites
      seenSent = 0L
      lastProgressNanos = System.nanoTime()
      schedule(ctx)
    ctx.write(msg, p)

  private def schedule(ctx: ChannelHandlerContext): Unit =
    tick = ctx.executor().schedule((() => check(ctx)): Runnable, tickMillis, TimeUnit.MILLISECONDS)

  private def check(ctx: ChannelHandlerContext): Unit =
    tick = null
    if pendingWrites > 0 && ctx.channel().isOpen then
      val now = System.nanoTime()
      // Bytes sent of the write at the head of the queue
      val buffer = ctx.channel().unsafe().outboundBuffer()
      val sent   =
        if buffer == null then
          0L
        else
          buffer.currentProgress()
      if finishedWrites != seenFinished || sent != seenSent then
        seenFinished = finishedWrites
        seenSent = sent
        lastProgressNanos = now
      if now - lastProgressNanos >= timeoutNanos then
        ctx.fireExceptionCaught(WriteTimeoutException.INSTANCE)
        ctx.close()
      else
        schedule(ctx)

  override def handlerRemoved(ctx: ChannelHandlerContext): Unit =
    if tick != null then
      tick.cancel(false)
      tick = null

end WriteProgressTimeoutHandler
