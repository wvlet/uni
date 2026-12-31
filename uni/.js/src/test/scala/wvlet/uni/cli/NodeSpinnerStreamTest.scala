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
package wvlet.uni.cli

import wvlet.uni.test.UniTest

import java.io.{ByteArrayOutputStream, PrintStream}

class NodeSpinnerStreamTest extends UniTest:

  private def written(body: PrintStream => Unit): String =
    val out = ByteArrayOutputStream()
    body(PrintStream(out))
    out.toString("UTF-8")

  test("an animated spinner writes to its stream") {
    written { out =>
      JsRunningSpinner(Spinner().withText("Loading").withStream(out)).succeed("Loaded")
    } shouldContain "Loaded"
  }

  test("an animated progress bar writes to its stream") {
    written { out =>
      JsRunningProgressBar(ProgressBar(total = 2).withStream(out)).finish()
    } shouldContain "100%"
  }

end NodeSpinnerStreamTest
