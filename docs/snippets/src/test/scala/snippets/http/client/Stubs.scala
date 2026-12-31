/* Names the client.md snippets use without defining them. */
package snippets.http.client

import wvlet.uni.http.{HttpChannelFactory, HttpSyncClient}

export wvlet.uni.http.{Http, Request}

def client: HttpSyncClient                 = Http.client.newSyncClient
def request: Request                       = Request.get("https://api.example.com/users")
def myChannelFactory: HttpChannelFactory   = ???
def readBytes(path: String): Array[Byte]   = Array.emptyByteArray
def processChunk(chunk: Array[Byte]): Unit = ()
