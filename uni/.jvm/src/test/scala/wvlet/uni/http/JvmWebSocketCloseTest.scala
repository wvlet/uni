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
package wvlet.uni.http

import wvlet.uni.rx.{OnCompletion, OnFailure, OnNext, RxRunner}
import wvlet.uni.test.UniTest

import java.io.{BufferedReader, InputStreamReader}
import java.net.{ServerSocket, Socket}
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.{CountDownLatch, LinkedBlockingQueue, TimeUnit}

/**
  * Upgrade headers and close statuses between the JDK WebSocket client and the built-in server, and
  * the client's limit on sends queued for a server that stops reading.
  */
class JvmWebSocketCloseTest extends UniTest:

  private def connect(
      request: Request,
      handler: WebSocketHandler,
      pingIntervalMillis: Int = 0
  ): WebSocketContext =
    val ref   = AtomicReference[WebSocketContext]()
    val error = AtomicReference[Throwable]()
    val ready = CountDownLatch(1)
    RxRunner.runOnce(Http.webSocketClient.connect(request, handler, pingIntervalMillis)) {
      case OnNext(ctx) =>
        ref.set(ctx.asInstanceOf[WebSocketContext])
        ready.countDown()
      case OnFailure(e) =>
        error.set(e)
        ready.countDown()
      case _ =>
    }
    ready.await(10, TimeUnit.SECONDS) shouldBe true
    if error.get() != null then
      throw error.get()
    ref.get()

  /** Accept one client and answer its handshake */
  private def acceptWebSocket(listener: ServerSocket): Socket =
    val socket = listener.accept()
    val in   = BufferedReader(InputStreamReader(socket.getInputStream, StandardCharsets.ISO_8859_1))
    var key  = ""
    var line = in.readLine()
    while line != null && line.nonEmpty do
      if line.toLowerCase.startsWith("sec-websocket-key:") then
        key = line.substring(line.indexOf(':') + 1).trim
      line = in.readLine()
    val response =
      "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
        s"Sec-WebSocket-Accept: ${WebSocketFrame.acceptKey(key)}\r\n\r\n"
    socket.getOutputStream.write(response.getBytes(StandardCharsets.ISO_8859_1))
    socket.getOutputStream.flush()
    socket

  end acceptWebSocket

  private class CloseRecorder extends WebSocketHandler:
    val status   = LinkedBlockingQueue[(Int, String)]()
    val messages = LinkedBlockingQueue[String]()
    override def onTextMessage(ctx: WebSocketContext, message: String): Unit = messages.put(message)

    override def onClose(ctx: WebSocketContext, statusCode: Int, reason: String): Unit = status.put(
      (statusCode, reason)
    )

  private def withServer[A](config: HttpServerConfig)(body: HttpServer => A): A =
    val server = config.withPort(0).start()
    try
      server shouldMatch { case _: JvmHttpServer =>
      }
      body(server)
    finally
      server.stop()

  /** The opcodes of the short frames that the client sends within `millis` */
  private def opcodesReceived(socket: Socket, millis: Int): Seq[Int] =
    val deadline = System.nanoTime() + millis * 1000000L
    val in       = java.io.DataInputStream(socket.getInputStream)
    val opcodes  = List.newBuilder[Int]
    try
      while true do
        socket.setSoTimeout(((deadline - System.nanoTime()) / 1000000L).toInt.max(1))
        opcodes += in.readUnsignedByte() & 0x0f
        // The length, then a masking key of 4 bytes
        in.readFully(new Array[Byte]((in.readUnsignedByte() & 0x7f) + 4))
    catch
      case _: java.net.SocketTimeoutException | _: java.io.EOFException =>
        ()
    opcodes.result()

  test("pings of the server keep a connection open when its pongs don't arrive") {
    val listener = ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
    val accepted = AtomicReference[Socket]()
    // Never answers the client's pings
    val server = Thread(() =>
      try
        val socket = acceptWebSocket(listener)
        accepted.set(socket)
        val ping = Array[Byte](0x89.toByte, 0)
        while true do
          socket.getOutputStream.write(ping)
          socket.getOutputStream.flush()
          Thread.sleep(50)
      catch
        case _: java.io.IOException =>
          () // The test is over
    )
    server.setDaemon(true)
    server.start()
    try
      val client = CloseRecorder()
      connect(Request.get(s"ws://127.0.0.1:${listener.getLocalPort}/ws"), client, 500)
      // Without the pings, the heartbeat sends a close frame after two or three intervals. The
      // client's onClose would wait for the server's answer, so look at the frames instead
      opcodesReceived(accepted.get(), 2500).contains(0x8) shouldBe false
      client.status.isEmpty shouldBe true
    finally
      Option(accepted.get()).foreach(_.close())
      listener.close()
  }

  test("send request headers with the upgrade to the built-in server") {
    withServer(
      Http
        .server
        .withWebSocketRoute("/ws") { request =>
          new WebSocketHandler:
            override def onOpen(ctx: WebSocketContext): Unit = ctx.send(
              request.header("Authorization").getOrElse("none")
            )
        }
    ) { server =>
      val client = CloseRecorder()
      val ctx    = connect(
        Request
          .get(s"ws://localhost:${server.localPort}/ws")
          .addHeader("Authorization", "Bearer secret"),
        client
      )
      try client.messages.poll(10, TimeUnit.SECONDS) shouldBe "Bearer secret"
      finally ctx.close()
    }
  }

  test("report close codes in both directions, with long reasons cut") {
    val serverSide = CloseRecorder()
    withServer(
      Http
        .server
        .withWebSocketRoute("/ws") { _ =>
          new WebSocketHandler:
            override def onTextMessage(ctx: WebSocketContext, message: String): Unit = ctx.close(
              4001,
              "あ" * 100
            )

            override def onClose(ctx: WebSocketContext, statusCode: Int, reason: String): Unit =
              serverSide.onClose(ctx, statusCode, reason)
        }
    ) { server =>
      val client = CloseRecorder()
      val ctx    = connect(Request.get(s"ws://localhost:${server.localPort}/ws"), client)
      ctx.send("close me")
      client.status.poll(10, TimeUnit.SECONDS) shouldBe (4001, "あ" * 41)
      serverSide.status.poll(10, TimeUnit.SECONDS) shouldBe (4001, "あ" * 41)
    }
  }

  test("report the client's close code on the built-in server") {
    val serverSide = CloseRecorder()
    withServer(Http.server.withWebSocketRoute("/ws")(_ => serverSide)) { server =>
      val ctx = connect(Request.get(s"ws://localhost:${server.localPort}/ws"), CloseRecorder())
      ctx.close(4002, "done")
      serverSide.status.poll(10, TimeUnit.SECONDS) shouldBe (4002, "done")
    }
  }

  test("reject headers the handshake sets itself") {
    val error = LinkedBlockingQueue[Throwable]()
    RxRunner.runOnce(
      Http
        .webSocketClient
        .connect(
          Request.get("ws://localhost:1/ws").addHeader("Sec-WebSocket-Key", "x"),
          new WebSocketHandler {}
        )
    ) {
      case OnFailure(e) =>
        error.put(e)
      case _ =>
    }
    error.poll(10, TimeUnit.SECONDS) shouldMatch { case _: IllegalArgumentException =>
    }
  }

  test("close with 1013 a server that stops reading") {
    // A raw server that completes the handshake and then never reads
    val listener = ServerSocket(0)
    listener.setReceiveBufferSize(4096)
    // Java closes a socket that nothing refers to when it collects garbage
    val accepted = AtomicReference[Socket]()
    val server   = Thread(() => accepted.set(acceptWebSocket(listener)))
    server.setDaemon(true)
    server.start()
    try
      val client = CloseRecorder()
      val ctx    = connect(Request.get(s"ws://localhost:${listener.getLocalPort}/ws"), client)
      val chunk  = new Array[Byte](1024 * 1024)
      var i      = 0
      while i < 64 && client.status.isEmpty do
        ctx.send(chunk)
        i += 1
      client.status.poll(30, TimeUnit.SECONDS) shouldBe (1013, "send buffer full")
    finally
      Option(accepted.get()).foreach(_.close())
      listener.close()
  }

  test("wait a whole interval for a pong after the client's timer was held up") {
    val intervalMillis = 300

    // Whether the client sent a second ping, which it does only after the answer to the first
    def pingsTwice(): Boolean =
      val listener = ServerSocket(0)
      val events   = LinkedBlockingQueue[String]()
      val accepted = AtomicReference[Socket]()
      val server   = Thread { () =>
        try
          val socket = acceptWebSocket(listener)
          accepted.set(socket)
          val decoder = WebSocketFrameDecoder(1024, expectMasked = true)
          val buf     = new Array[Byte](1024)
          var open    = true
          while open do
            val n = socket.getInputStream.read(buf)
            open =
              n > 0 &&
                decoder.feed(java.util.Arrays.copyOf(buf, n)) {
                  case WsEvent.Ping(data) =>
                    events.add("ping")
                    Thread.sleep(50)
                    socket
                      .getOutputStream
                      .write(WebSocketFrame.encodeFrame(WebSocketFrame.OpPong, data))
                    socket.getOutputStream.flush()
                  case _ =>
                }
        catch
          case _: java.io.IOException =>
        finally
          events.add("closed")
      }
      server.setDaemon(true)
      server.start()
      val ready = CountDownLatch(1)
      RxRunner.runOnce(
        Http
          .webSocketClient
          .connect(
            s"ws://localhost:${listener.getLocalPort}/ws",
            new WebSocketHandler {},
            intervalMillis
          )
      )(_ => ready.countDown())
      ready.await(10, TimeUnit.SECONDS) shouldBe true
      // Several ticks fall due meanwhile
      JavaWebSocketClient.heartbeatScheduler.execute(() => Thread.sleep(intervalMillis * 4))
      try
        events.poll(10, TimeUnit.SECONDS) shouldBe "ping"
        events.poll(10, TimeUnit.SECONDS) == "ping"
      finally
        // Also ends the client's heartbeat
        Option(accepted.get()).foreach(_.close())
        listener.close()
    end pingsTwice

    // A machine that delays the pong for an interval closes one connection, but not each of them
    (1 to 10).exists(_ => pingsTwice()) shouldBe true
  }

end JvmWebSocketCloseTest
