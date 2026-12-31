/* The client that sbt-uni generates for the UserService of rpc.md. */
package com.example.client

import snippets.http.rpc.User
import wvlet.uni.http.{HttpAsyncClient, HttpSyncClient}
import wvlet.uni.rx.Rx

object UserServiceClient:
  class SyncClient(client: HttpSyncClient):
    def getUser(id: Long): User = ???

  class AsyncClient(client: HttpAsyncClient):
    def getUser(id: Long): Rx[User] = ???
