/* Names the concurrency.md snippets use without defining them. */
package snippets.rx.concurrency

import wvlet.uni.http.{Http, HttpAsyncClient}
import wvlet.uni.rx.RxScheduler

def scheduler: RxScheduler        = RxScheduler.default
def httpClient: HttpAsyncClient   = Http.client.newAsyncClient
val urls: Seq[String]             = Seq("https://example.com/")
def computeExpensiveResult(): Int = 1
def expensiveComputation(): Int   = 1
def heavyWork(): Int              = 1
def heavyOperation(): Int         = 1
def accessSharedResource(): Int   = 1

trait DbConnection:
  def query(sql: String): Seq[String]
  def close(): Unit

def openConnection(): DbConnection =
  new DbConnection:
    def query(sql: String): Seq[String] = Seq("1")
    def close(): Unit                   = ()
