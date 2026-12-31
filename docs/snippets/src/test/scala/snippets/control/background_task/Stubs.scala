/* Names the background-task.md snippets use without defining them. */
package snippets.control.background_task

export wvlet.uni.control.BackgroundTask

case class QueryResult(rows: Seq[String])
class Handle

object nativeQuery:
  def start(): Handle                          = Handle()
  def interrupt(handle: Handle): Unit          = ()
  def awaitResult(handle: Handle): QueryResult = QueryResult(Nil)

def render(progress: Int): Unit = ()
def doOneStep(): Unit           = ()
