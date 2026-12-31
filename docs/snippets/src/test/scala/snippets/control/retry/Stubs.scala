/* Names the retry.md snippets use without defining them. */
package snippets.control.retry

export wvlet.uni.control.{ResultClass, Retry}

val logger       = wvlet.uni.log.Logger("snippets")
val e: Throwable = Exception("failed")

def warn(message: Any): Unit      = ()
def callExternalService(): String = "ok"
def operation(): String           = "ok"
def failingOperation(): String    = throw e
def fallbackBehavior(): String    = "fallback"
