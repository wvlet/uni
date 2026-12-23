import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer

import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors

/**
  * A local HTTP server for the tests that run in a browser, which can't start one. It lives as long
  * as the build does, on a free port.
  */
object BrowserTestServer:

  private lazy val server: HttpServer =
    val s = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
    s.setExecutor(
      Executors.newCachedThreadPool { r =>
        val t = Thread(r, "browser-test-server")
        t.setDaemon(true)
        t
      }
    )
    s.createContext("/", ex => handle(ex))
    s.start()
    s

  def writePortScript(file: Path): Unit =
    Files.createDirectories(file.getParent)
    Files.writeString(file, s"globalThis.uniTestHttpPort = ${server.getAddress.getPort};\n")

  private def handle(ex: HttpExchange): Unit =
    try
      val body = String(ex.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)
      // The page is a file, so every request is cross-origin
      val headers = ex.getResponseHeaders
      headers.set("Access-Control-Allow-Origin", "*")
      headers.set("Access-Control-Allow-Methods", "GET, POST, PUT")
      Option(ex.getRequestHeaders.getFirst("Access-Control-Request-Headers")).foreach(
        headers.set("Access-Control-Allow-Headers", _)
      )
      def redirect(status: Int, location: String): Unit =
        headers.set("Location", location)
        ex.sendResponseHeaders(status, -1)

      if ex.getRequestMethod == "OPTIONS" then
        ex.sendResponseHeaders(204, -1)
      else
        ex.getRequestURI.getPath match
          case "/found" =>
            redirect(302, "/echo")
          case "/see-other" =>
            redirect(303, "/echo")
          case "/temporary" =>
            redirect(307, "/echo")
          case "/loop" =>
            redirect(302, "/loop")
          case "/cross" =>
            redirect(302, s"http://127.0.0.1:${ex.getLocalAddress.getPort}/echo")
          case path =>
            val auth  = Option(ex.getRequestHeaders.getFirst("Authorization")).getOrElse("-")
            val reply = s"${ex.getRequestMethod}|${path}|${body}|${auth}".getBytes(
              StandardCharsets.UTF_8
            )
            headers.set("Content-Type", "text/plain")
            ex.sendResponseHeaders(200, reply.length)
            ex.getResponseBody.write(reply)
    finally
      ex.close()

end BrowserTestServer
