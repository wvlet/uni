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

import com.google.gson.Gson
import org.scalajs.jsenv.Input

import java.net.URL
import scala.jdk.CollectionConverters.*

/**
  * The browser-side glue: a JS shim that buffers console output, errors, and com-messages into
  * `window` arrays, plus the HTML launcher page that loads the shim and the linked Scala.js inputs.
  *
  * The Java side polls these buffers through [[PageBridge]]. See [[PlaywrightEngine]].
  */
private[playwright] object JsBridge:

  /**
    * Name of the control object the Java side polls (must match the calls in [[PageBridge]]).
    */
  val controlInterface: String = "globalThis.__uniPlaywrightControl"

  /**
    * Version of the page-command protocol exposed as `globalThis.__uniPlaywright`. Bump it when a
    * command or its result shape changes incompatibly, so a client can detect an older JSEnv.
    */
  val protocolVersion: Int = 1

  /**
    * The shim, injected as the first script so it installs `scalajsCom` and the control interface
    * before any application code runs.
    *
    * @param enableCom
    *   when true, defines the global `scalajsCom` that the Scala.js test runtime talks to.
    * @param env
    *   environment variables that test code can read as `globalThis.__uniPlaywright.env`
    */
  def setupScript(enableCom: Boolean, env: Map[String, String]): String =
    val comSetup =
      if enableCom then
        """  globalThis.scalajsCom = {
          |    init: function(onMsg) {
          |      onMessage = onMsg;
          |      // Flush any messages that arrived from the JVM before init ran.
          |      setTimeout(function() {
          |        if (inMessages !== null) {
          |          inMessages.forEach(function(m) { onMessage(m); });
          |          inMessages = null;
          |        }
          |      }, 0);
          |    },
          |    send: function(msg) { outMessages.push(msg); },
          |    close: function() {}
          |  };
          |""".stripMargin
      else
        ""

    s"""(function() {
       |  var consoleLog = [];
       |  var consoleError = [];
       |  var errors = [];
       |  var outMessages = [];   // JS -> JVM, drained by the control interface's fetch()
       |  var inMessages = [];    // JVM -> JS, buffered until scalajsCom.init() flushes them
       |  var onMessage = null;
       |  var commands = [];       // page commands (test code -> JVM Playwright), drained by fetch()
       |  var pending = {};        // command id -> {resolve, reject}, settled by resolveBatch()
       |  var nextId = 0;
       |
       |  var origLog = console.log.bind(console);
       |  var origErr = console.error.bind(console);
       |  console.log = function() {
       |    consoleLog.push(Array.prototype.join.call(arguments, ' '));
       |    origLog.apply(console, arguments);
       |  };
       |  console.error = function() {
       |    consoleError.push(Array.prototype.join.call(arguments, ' '));
       |    origErr.apply(console, arguments);
       |  };
       |  window.addEventListener('error', function(e) {
       |    errors.push(e.message || String(e));
       |  });
       |  window.addEventListener('unhandledrejection', function(e) {
       |    errors.push('Unhandled rejection: ' + ((e.reason && e.reason.message) || e.reason));
       |  });
       |
       |$comSetup
       |  // Lets test code in the page call JVM-side Playwright Page APIs (see PageCommands).
       |  globalThis.__uniPlaywright = {
       |    version: ${protocolVersion},
       |    env: ${Gson().toJson(env.asJava)},
       |    call: function(cmd, args) {
       |      return new Promise(function(resolve, reject) {
       |        var id = nextId++;
       |        pending[id] = { resolve: resolve, reject: reject };
       |        commands.push({ id: id, cmd: String(cmd), args: args || {} });
       |      });
       |    }
       |  };
       |
       |  ${controlInterface} = {
       |    fetch: function() {
       |      var r = {
       |        consoleLog: consoleLog.slice(),
       |        consoleError: consoleError.slice(),
       |        errors: errors.slice(),
       |        msgs: outMessages.slice(),
       |        commands: commands.slice()
       |      };
       |      consoleLog.length = 0;
       |      consoleError.length = 0;
       |      errors.length = 0;
       |      outMessages.length = 0;
       |      commands.length = 0;
       |      return r;
       |    },
       |    send: function(msg) {
       |      if (inMessages !== null) { inMessages.push(msg); } else if (onMessage) { onMessage(msg); }
       |    },
       |    // Batched form of send(), so the JVM can deliver a whole poll cycle's messages in one
       |    // round-trip instead of one per message.
       |    sendBatch: function(msgs) {
       |      for (var i = 0; i < msgs.length; i++) { this.send(msgs[i]); }
       |    },
       |    // Settle page commands with {id, value} or {id, error}.
       |    resolveBatch: function(results) {
       |      for (var i = 0; i < results.length; i++) {
       |        var r = results[i];
       |        var p = pending[r.id];
       |        if (!p) { continue; }
       |        delete pending[r.id];
       |        if (r.error !== undefined && r.error !== null) { p.reject(new Error(r.error)); }
       |        else { p.resolve(r.value); }
       |      }
       |    }
       |  };
       |})();
       |""".stripMargin
  end setupScript

  /**
    * Build the launcher HTML referencing the shim followed by each linked input, in order. `defer`
    * preserves execution order; ESModules are loaded as `type="module"`.
    */
  def htmlPage(shimUrl: URL, inputs: Seq[Input]): String =
    val tags = inputs.map(scriptTag).mkString("\n    ")
    s"""<!DOCTYPE html>
       |<html>
       |  <head><meta charset="UTF-8"></head>
       |  <body>
       |    <script defer type="text/javascript" src="${attr(shimUrl.toString)}"></script>
       |    $tags
       |  </body>
       |</html>
       |""".stripMargin

  private def scriptTag(input: Input): String =
    input match
      case Input.Script(path) =>
        classicTag(path)
      case Input.CommonJSModule(path) =>
        classicTag(path)
      case Input.ESModule(path) =>
        s"""<script defer type="module" src="${srcOf(path)}"></script>"""
      case other =>
        throw UnsupportedInputException(other)

  private def classicTag(path: java.nio.file.Path): String =
    s"""<script defer type="text/javascript" src="${srcOf(path)}"></script>"""

  private def srcOf(path: java.nio.file.Path): String = attr(path.toUri.toURL.toString)

  // toURI/toURL percent-encode most unsafe characters but NOT `&`, which the HTML parser would read
  // as the start of an entity reference inside an attribute. Escape what matters for an attribute.
  private def attr(url: String): String = url.replace("&", "&amp;").replace("\"", "&quot;")

end JsBridge

private[playwright] class UnsupportedInputException(input: Input)
    extends Exception(s"Unsupported Scala.js input for the Playwright JSEnv: ${input}")
