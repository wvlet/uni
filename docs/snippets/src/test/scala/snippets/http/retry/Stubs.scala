/* Names the retry.md snippets use without defining them. */
package snippets.http.retry

import wvlet.uni.http.{HttpRequest, HttpSyncClient}

export wvlet.uni.http.Http

def client: HttpSyncClient = Http.client.newSyncClient
def request: HttpRequest   = HttpRequest.get("https://api.example.com/users")
def exception: Throwable   = java.io.EOFException()
