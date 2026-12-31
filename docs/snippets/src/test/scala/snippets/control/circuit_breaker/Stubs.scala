/* Names the circuit-breaker.md snippets use without defining them. */
package snippets.control.circuit_breaker

export wvlet.uni.control.CircuitBreaker

object externalService:
  def call(): String = "ok"

def externalServiceCall(): String = externalService.call()
def fallbackResponse(): String    = "fallback"
