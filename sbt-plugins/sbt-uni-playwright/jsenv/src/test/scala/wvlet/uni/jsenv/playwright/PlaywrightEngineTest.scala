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
package wvlet.uni.jsenv.playwright

import org.scalajs.jsenv.{Input, RunConfig}

import java.nio.file.{Files, Path}
import java.util.concurrent.{ConcurrentLinkedQueue, TimeUnit}
import scala.concurrent.{Await, Future}
import scala.concurrent.duration.FiniteDuration
import scala.jdk.CollectionConverters.*
import scala.util.Try

/** Runs plain scripts through [[PlaywrightJSEnv]] in headless Chromium. */
class PlaywrightEngineTest extends munit.FunSuite:

  override val munitTimeout = FiniteDuration(90, TimeUnit.SECONDS)

  private val dir = FunFixture[Path](
    setup = _ => Files.createTempDirectory("uni-playwright-engine"),
    teardown =
      dir =>
        val files = Files.list(dir)
        try files.forEach(Files.delete(_))
        finally files.close()
        Files.delete(dir)
  )

  private def config = PlaywrightConfig().noArtifactCapture

  // Runs `script` until it sends "done" or the run ends, and returns the outcome and the messages
  private def run(
      dir: Path,
      script: String,
      send: Seq[String] = Nil,
      config: PlaywrightConfig = config,
      onMessage: String => Unit = _ => ()
  ): (Try[Unit], Seq[String]) =
    val file     = Files.writeString(dir.resolve("main.js"), script)
    val received = ConcurrentLinkedQueue[String]()
    val done     = scala.concurrent.Promise[Unit]()
    val com      = PlaywrightJSEnv(config).startWithCom(
      Seq(Input.Script(file)),
      RunConfig(),
      msg =>
        received.add(msg)
        onMessage(msg)
        if msg == "done" then
          done.trySuccess(())
    )
    try
      send.foreach(com.send)
      val limit = FiniteDuration(60, TimeUnit.SECONDS)
      Await.ready(
        Future.firstCompletedOf(Seq(done.future, com.future))(using munitExecutionContext),
        limit
      )
      com.close()
      (Try(Await.result(com.future, limit)), received.asScala.toSeq)
    finally
      com.close()

  end run

  dir.test("messages keep their text in both directions") { dir =>
    val texts              = Seq("plain", "\"quoted\" \\ \n", "\u0000\u0007\u2028", "日本語 😀")
    val (result, messages) = run(
      dir,
      s"""var n = 0;
         |scalajsCom.init(function(m) {
         |  scalajsCom.send(m);
         |  if (++n === ${texts.size}) { scalajsCom.send("done"); }
         |});""".stripMargin,
      send = texts
    )
    assert(result.isSuccess, result)
    assertEquals(messages, texts :+ "done")
  }

  dir.test("the page sees CI of this process, and no other variable") { dir =>
    val (result, messages) = run(
      dir,
      """scalajsCom.init(function() {});
        |scalajsCom.send(JSON.stringify(globalThis.__uniPlaywright.env));
        |scalajsCom.send("done");""".stripMargin
    )
    assert(result.isSuccess, result)
    val expected = sys.env.get("CI").map(v => s"""{"CI":"${v}"}""").getOrElse("{}")
    assertEquals(messages, Seq(expected, "done"))
  }

  // window.open blocks the page while Playwright attaches to the new window. With Playwright 1.49,
  // polls through page.evaluate failed here within a few seconds, and lost messages.
  dir.test("no message is lost or repeated while windows open and close") { dir =>
    val windows            = 600
    val (result, messages) = run(
      dir,
      s"""scalajsCom.init(function() {});
         |function garbage() { var g = []; for (var i = 0; i < 20000; i++) { g.push([i]); } }
         |(async function() {
         |  for (var n = 0; n < ${windows}; n++) {
         |    var w = window.open("", "w" + n % 3, "popup,width=400,height=300");
         |    w.document.body.innerHTML = "<b>hi</b>";
         |    scalajsCom.send(String(n));
         |    garbage();
         |    await null;
         |    w.close();
         |    if (n % 4 === 3) { await new Promise(function(r) { setTimeout(r, 5); }); }
         |  }
         |  scalajsCom.send("done");
         |})();""".stripMargin,
      config = config.withLaunchArgs(List("--js-flags=--gc-interval=2000"))
    )
    assert(result.isSuccess, result)
    assertEquals(messages, (0 until windows).map(_.toString) :+ "done")
  }

  private def assertFailure(result: Try[Unit], message: String): Unit =
    val error = result.failed.map(_.toString).getOrElse("no error")
    assert(error.contains(message), error)

  dir.test("a navigation fails the run") { dir =>
    val (result, _) = run(dir, "setTimeout(function() { location.href = 'about:blank'; }, 300);")
    assertFailure(result, "failed to run the Scala.js bridge")
  }

  // Chromium rewrites a renderer's arguments on Linux in a form that ProcessHandle doesn't show
  private def commandLine(p: ProcessHandle): String =
    val proc = Path.of(s"/proc/${p.pid}/cmdline")
    if Files.exists(proc) then
      Try(Files.readString(proc)).getOrElse("")
    else
      p.info().commandLine().orElse("")

  // Kills the browser processes that `run` started and `select` accepts once the page is polled
  private def runAndKill(dir: Path)(select: String => Boolean): Try[Unit] =
    def processes   = ProcessHandle.current().descendants().iterator().asScala.toList
    val before      = processes.map(_.pid).toSet
    val (result, _) = run(
      dir,
      "scalajsCom.init(function() {}); scalajsCom.send('polled');",
      onMessage =
        _ =>
          val targets = processes.filter(p => !before.contains(p.pid) && select(commandLine(p)))
          assert(targets.nonEmpty)
          targets.foreach(_.destroyForcibly())
    )
    result

  dir.test("a crashed page fails the run") { dir =>
    assertFailure(runAndKill(dir)(_.contains("--type=renderer")), "page crashed")
  }

  dir.test("a dead browser fails the run") { dir =>
    val result =
      runAndKill(dir)(c => c.contains("--remote-debugging-pipe") && !c.contains("--type="))
    assertFailure(result, "closed")
  }

  test("a crash seen outside a poll fails the next poll") {
    val session = BrowserSession.launch("chromium", headless = true, Nil, tracingEnabled = false)
    try
      val bridge = PageBridge(session.page)
      assertEquals(bridge.isReady, false)
      intercept[Exception](session.page.navigate("chrome://crash"))
      val e = intercept[RuntimeException](bridge.fetch())
      assert(e.getMessage.contains("page crashed"), e)
    finally
      session.close()
  }

end PlaywrightEngineTest
