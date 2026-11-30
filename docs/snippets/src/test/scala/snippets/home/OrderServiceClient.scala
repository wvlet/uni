/* Stands in for the client that sbt-uni generates from shop.OrderService (docs/index.md). */
package shop.client

import shop.{Order, OrderService}
import wvlet.uni.http.HttpSyncClient
import wvlet.uni.http.rpc.RPCClient

object OrderServiceClient:
  class SyncClient(http: HttpSyncClient) extends OrderService:
    private val rpc              = RPCClient.of[OrderService].newSyncClient(http)
    def track(id: String): Order = rpc.call("track", id)
