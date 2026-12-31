/* Names the rate-limiter.md snippets use without defining them. */
package snippets.control.rate_limiter

export wvlet.uni.control.RateLimiter

case class Batch(items: Seq[String])
val batch: Batch                   = Batch(Nil)
def bulkUpload(batch: Batch): Unit = ()
def callExternalService(): String  = "ok"
