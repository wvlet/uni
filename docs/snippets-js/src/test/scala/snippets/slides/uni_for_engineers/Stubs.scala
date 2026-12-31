/* Names the browser code of slides/uni-for-engineers uses without defining them. */
package snippets.slides.uni_for_engineers

import org.scalajs.dom
import wvlet.uni.rx.Rx
import wvlet.uni.weaver.Weaver
import scala.scalajs.js

case class Event(id: Long, name: String) derives Weaver
def file: dom.File = ???

def ipcMain: js.Dynamic = ???
def impl: Api           = ???
trait Api:
  def hello(name: String): Rx[String]

val zones                    = Seq("America/New_York", "Asia/Tokyo")
val region                   = Rx.variable("tokyo")
val apiKey                   = Rx.variable("secret")
def run(query: String): Unit = ()
