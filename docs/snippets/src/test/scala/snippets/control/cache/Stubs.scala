/* Names the cache.md snippets use without defining them. */
package snippets.control.cache

import wvlet.uni.rx.{Rx, RxCache}

case class Data(value: String)
class NetworkException extends Exception

def expensiveComputation(): Int   = 1
def fetchData(): Data             = Data("a")
def fetchLatestData(): Data       = Data("b")
def loadData(): Data              = Data("c")
def updateUI(data: Data): Unit    = ()
def fetchFromPrimary(): Data      = Data("d")
val defaultValue: Data            = Data("default")
val cachedFallback: RxCache[Data] = Rx.single(fetchData()).cache

case class User(name: String)

def loadUser(id: String): User = User(id)
val user: User                 = User("alice")
