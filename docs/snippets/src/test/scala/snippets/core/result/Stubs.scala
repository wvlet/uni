/* Names the result.md snippets use without defining them. */
package snippets.core.result

import wvlet.uni.util.Result

val result: Result[Int] = Result.success(1)
val boom: Throwable     = RuntimeException("boom")
