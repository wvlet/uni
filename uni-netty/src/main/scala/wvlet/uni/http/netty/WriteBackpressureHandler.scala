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

import io.netty.channel.{ChannelHandlerContext, ChannelInboundHandlerAdapter}

import scala.jdk.CollectionConverters.*

/**
  * Lets a thread that streams a response wait while the channel's send buffer is full. Netty queues
  * every write, so without this a slow client makes the server hold the rest of the stream in
  * memory.
  */
private[netty] class WriteBackpressureHandler extends ChannelInboundHandlerAdapter:
  private val lock = Object()

  @volatile
  private var context: ChannelHandlerContext = null

  override def handlerAdded(ctx: ChannelHandlerContext): Unit = context = ctx

  /**
    * Wait until the channel has room for another write or is closed. An event loop thread returns
    * at once: it also serves other connections, possibly the one it would wait for.
    */
  def awaitWritable(): Unit =
    val channel = context.channel()
    if !channel.isWritable && channel.isActive && !onEventLoop then
      lock.synchronized {
        while !channel.isWritable && channel.isActive do
          lock.wait()
      }

  private def onEventLoop: Boolean =
    val loop = context.channel().eventLoop()
    loop.inEventLoop() || loop.parent().iterator().asScala.exists(_.inEventLoop())

  private def wake(): Unit = lock.synchronized(lock.notifyAll())

  override def channelWritabilityChanged(ctx: ChannelHandlerContext): Unit =
    wake()
    ctx.fireChannelWritabilityChanged()

  override def channelInactive(ctx: ChannelHandlerContext): Unit =
    wake()
    ctx.fireChannelInactive()

end WriteBackpressureHandler
