/* Names the line-reader.md snippets use without defining them. */
package snippets.cli.line_reader

import wvlet.uni.control.BackgroundTask
import wvlet.uni.io.FileInfo

val task: BackgroundTask[Unit, Unit]         = BackgroundTask.start[Unit, Unit](_ => ())
def listFiles(prefix: String): Seq[FileInfo] = Nil
