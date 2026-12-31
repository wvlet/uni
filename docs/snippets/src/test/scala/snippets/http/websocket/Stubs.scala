/* Names the websocket.md snippets use without defining them. */
package snippets.http.websocket

export wvlet.uni.http.{Http, WebSocketContext, WebSocketHandler}

val url: String           = "ws://localhost:8080/ws/echo"
val apiKey: String        = "key"
val token: String         = "token"
def ctx: WebSocketContext = ???
