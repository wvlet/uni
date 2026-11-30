/* Stands in for the client that sbt-uni generates from greeting.GreetingService (docs/index.md). */
package greeting.client

import greeting.{Greeting, GreetingService}
import wvlet.uni.http.HttpSyncClient
import wvlet.uni.http.rpc.RPCClient

object GreetingServiceClient:
  class SyncClient(http: HttpSyncClient) extends GreetingService:
    private val rpc                   = RPCClient.of[GreetingService].newSyncClient(http)
    def hello(name: String): Greeting = rpc.call("hello", name)
