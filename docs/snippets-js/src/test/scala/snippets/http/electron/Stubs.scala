/* Names the electron.md snippets use without defining them. */
package snippets.http.electron

import scala.scalajs.js
import wvlet.uni.rx.Rx

def ipcMain: js.Dynamic     = js.Dynamic.literal()
def webContents: js.Dynamic = js.Dynamic.literal()

trait PageApi:
  def title(): Rx[String]

class PageApiImpl extends PageApi:
  def title(): Rx[String] = Rx.single("Uni")
