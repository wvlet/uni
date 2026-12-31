/* Names the index.md snippets use without defining them. */
package snippets.rx.index

class NetworkError extends Exception("disconnected")

def riskyOperation(): Int      = 1
val fallbackValue: Int         = 0
def handleResult(v: Any): Unit = ()
