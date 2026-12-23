/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package wvlet.uni.http

import wvlet.uni.http.rpc.{RPCDispatcher, RPCRouter}
import wvlet.uni.surface.{secret, Surface}
import wvlet.uni.test.UniTest
import wvlet.uni.util.ULID

object HttpAccessLogRPCArgsTest:
  case class Message(
      role: String,
      @secret
      text: String
  )

  case class ChatRequest(
      model: String,
      maxTokens: Int,
      @secret
      messages: Seq[Message],
      history: Seq[Message] = Seq.empty,
      last: Option[Message] = None,
      byName: Map[String, Message] = Map.empty
  )

  case class Region(cloud: String, zone: Int)

  case class Account(
      id: Int,
      @secret
      token: String
  )

  trait MapKeys:
    def maps(
        byRegion: Map[Region, Int],
        byAccount: Map[Account, String],
        byBlock: Map[Block, Int],
        byId: Map[Int, String]
    ): Unit

  sealed trait Block
  case class TextBlock(
      @secret
      text: String
  ) extends Block

  case class ImageBlock(url: String, size: Option[Int]) extends Block
  case class GroupBlock(children: Seq[Block])           extends Block
  case object Divider                                   extends Block

  sealed trait MediaBlock extends Block
  case class VideoBlock(
      url: String,
      @secret
      key: String
  ) extends MediaBlock

  private[http] case class InternalBlock(note: String) extends Block

  sealed trait Step
  case class Done(id: Int) extends Step

  // Step has no subtype list here, since it is reached through Any
  case class Opaque(value: Any)

  sealed trait Login:
    @secret
    def key: String

  case class ApiKey(user: String, key: String)                            extends Login
  case class FromEnv(user: String, key: String = sys.error("no default")) extends Login

  // Its message types need an instance of the trait
  trait Protocol:
    sealed trait Msg
    case class Ping(id: Int) extends Msg

  object Protocol extends Protocol

  case class Node(login: Login, next: Option[Node])

  trait NestedValues:
    def nested(login: Login, direct: ApiKey, msg: Protocol.Msg, node: Node): Unit

  trait SealedValues:
    def blocks(blocks: Seq[Block], byName: Map[String, Block], opaque: Opaque): Unit

  enum Color:
    case Red

  enum Credential:
    case Token(
        @secret
        value: String
    )

  trait ChatApi:
    def chat(req: ChatRequest): String
    def login(
        user: String,
        @secret
        password: String
    ): String

    def fail(model: String): String

  class ChatApiImpl extends ChatApi:
    def chat(req: ChatRequest): String = "ok"
    def login(
        user: String,
        @secret
        password: String
    ): String = "ok"

    def fail(model: String): String = throw IllegalStateException("boom")

  trait Values:
    def values(
        id: ULID,
        block: Block,
        color: Color,
        credential: Credential,
        arr: Array[Message],
        bytes: Array[Byte],
        request: Request
    ): Unit

end HttpAccessLogRPCArgsTest

class HttpAccessLogRPCArgsTest extends UniTest:
  import HttpAccessLogRPCArgsTest.*

  private val router     = RPCRouter.of[ChatApi](ChatApiImpl())
  private val dispatcher = RPCDispatcher(router)
  private val service    = router.serviceName

  private def call(
      method: String,
      json: String,
      config: HttpAccessLogConfig = HttpAccessLogConfig()
  ): Map[String, Any] =
    val w      = HttpAccessLogWriter.inMemory()
    val filter = HttpAccessLogFilter(w, config)
    val req    = Request.post(s"/${service}/${method}").withJsonContent(s"""{"request":${json}}""")
    filter(req, RxHttpHandler(dispatcher.dispatch)).run(_ => ())
    w.entries.size shouldBe 1
    w.entries.head

  private def rpcArgs(entry: Map[String, Any]): Map[String, Any] = entry("rpc_args").asInstanceOf[
    Map[String, Any]
  ]

  test("log RPC method arguments without @secret values") {
    val e = call("login", """{"user":"leo","password":"p@ss"}""")
    e("rpc_interface") shouldBe service
    e("rpc_class") shouldBe classOf[ChatApiImpl].getName
    e("rpc_method") shouldBe "login"
    rpcArgs(e) shouldBe Map("user" -> "leo")
    HttpAccessLogWriter.toJson(e).contains("p@ss") shouldBe false
  }

  test("drop @secret fields inside case classes, Seq, Option, and Map") {
    val e = call(
      "chat",
      """{"req":{"model":"m1","maxTokens":10,
        |"messages":[{"role":"user","text":"hidden1"}],
        |"history":[{"role":"user","text":"hidden2"}],
        |"last":{"role":"assistant","text":"hidden3"},
        |"byName":{"a":{"role":"user","text":"hidden4"}}}}""".stripMargin
    )
    rpcArgs(e) shouldBe
      Map(
        "req" ->
          Map(
            "model"     -> "m1",
            "maxTokens" -> 10,
            "history"   -> Seq(Map("role" -> "user")),
            "last"      -> Some(Map("role" -> "assistant")),
            "byName"    -> Map("a" -> Map("role" -> "user"))
          )
      )
    HttpAccessLogWriter.toJson(e).contains("hidden") shouldBe false
  }

  test("log the arguments when the method throws") {
    var e: Map[String, Any] = Map.empty
    val logs                = captureLogs {
      e = call("fail", """{"model":"m1"}""")
    }
    logs.warnings shouldContain "Unexpected error in RPC handler: boom"
    e("rpc_method") shouldBe "fail"
    rpcArgs(e) shouldBe Map("model" -> "m1")
  }

  test("log the method without arguments when decoding fails") {
    val e = call("login", """[1]""")
    e("rpc_method") shouldBe "login"
    e.contains("rpc_args") shouldBe false
  }

  test("noRpcArgs keeps the method fields but leaves out the arguments") {
    val e = call("login", """{"user":"leo","password":"p"}""", HttpAccessLogConfig().noRpcArgs())
    e("rpc_method") shouldBe "login"
    e.contains("rpc_args") shouldBe false
  }

  test("keep Map entries with different keys apart") {
    val method = Surface.methodsOf[MapKeys].find(_.name == "maps").get
    val entry  = RPCArgsLog.entries(
      HttpAccessLogFilter.RPCCall(
        "api",
        "impl",
        method,
        Seq(
          Map(Region("aws", 1) -> 10, Region("gcp", 2) -> 20),
          // The first two keys differ only in the @secret field
          Map(
            Account(1, "hidden1") -> "a",
            Account(1, "hidden2") -> "b",
            Account(2, "hidden3") -> "c"
          ),
          Map(TextBlock("hidden4") -> 1, TextBlock("hidden5") -> 2, Divider -> 3),
          Map(1                    -> "x", 2                  -> "y")
        )
      ),
      withArgs = true
    )
    val args = entry("rpc_args").asInstanceOf[Map[String, Any]]
    args("byRegion") shouldBe
      Map("""{"cloud":"aws","zone":1}""" -> 10, """{"cloud":"gcp","zone":2}""" -> 20)
    args("byAccount") shouldBe
      Map("""{"id":1}""" -> "a", """{"id":1} #2""" -> "b", """{"id":2}""" -> "c")
    val block = """{"@type":"TextBlock"}"""
    args("byBlock") shouldBe Map(block -> 1, s"${block} #2" -> 2, "Divider" -> 3)
    args("byId") shouldBe Map(1 -> "x", 2 -> "y")
    HttpAccessLogWriter.toJson(entry).contains("hidden") shouldBe false
  }

  test("keep every entry of a large Map whose keys look the same") {
    val method   = Surface.methodsOf[MapKeys].find(_.name == "maps").get
    val n        = 20000
    val accounts = (1 to n).map(i => Account(1, s"hidden${i}") -> "a").toMap
    val entry    = RPCArgsLog.entries(
      HttpAccessLogFilter.RPCCall("api", "impl", method, Seq(Map.empty, accounts)),
      withArgs = true
    )
    val args = entry("rpc_args").asInstanceOf[Map[String, Any]]
    args("byAccount").asInstanceOf[Map[?, ?]].size shouldBe n
    HttpAccessLogWriter.toJson(entry).contains("hidden") shouldBe false
  }

  test("log the fields of sealed-trait values without @secret fields") {
    val method = Surface.methodsOf[SealedValues].find(_.name == "blocks").get
    val entry  = RPCArgsLog.entries(
      HttpAccessLogFilter.RPCCall(
        "api",
        "impl",
        method,
        Seq(
          Seq(
            ImageBlock("a.png", Some(10)),
            GroupBlock(Seq(TextBlock("hidden1"), GroupBlock(Seq(Divider)))),
            VideoBlock("v.mp4", "hidden2"),
            InternalBlock("hidden3")
          ),
          Map("x" -> TextBlock("hidden4")),
          Opaque(Done(1))
        )
      ),
      withArgs = true
    )
    val args = entry("rpc_args").asInstanceOf[Map[String, Any]]
    args("blocks") shouldBe
      Seq(
        Map("@type" -> "ImageBlock", "url" -> "a.png", "size" -> Some(10)),
        Map(
          "@type"    -> "GroupBlock",
          "children" ->
            Seq(
              Map("@type" -> "TextBlock"),
              Map("@type" -> "GroupBlock", "children" -> Seq("Divider"))
            )
        ),
        Map("@type" -> "VideoBlock", "url" -> "v.mp4"),
        // Not public, so its fields are unknown
        classOf[InternalBlock].getName
      )
    args("byName") shouldBe Map("x" -> Map("@type" -> "TextBlock"))
    args("opaque") shouldBe Map("value" -> classOf[Done].getName)
    HttpAccessLogWriter.toJson(entry).contains("hidden") shouldBe false
  }

  test("follow sealed types with inherited @secret members, nested owners, and recursion") {
    // Caches the recursive type without its subtypes first
    Surface.of[Node].params.size shouldBe 2
    val method = Surface.methodsOf[NestedValues].find(_.name == "nested").get
    val login  = ApiKey("leo", "hidden1")
    val entry  = RPCArgsLog.entries(
      HttpAccessLogFilter.RPCCall(
        "api",
        "impl",
        method,
        Seq(
          FromEnv("ann", "hidden2"),
          login,
          Protocol.Ping(1),
          Node(login, Some(Node(FromEnv("bob", "hidden3"), None)))
        )
      ),
      withArgs = true
    )
    val args   = entry("rpc_args").asInstanceOf[Map[String, Any]]
    val apiKey = Map("@type" -> "ApiKey", "user" -> "leo")
    args("login") shouldBe Map("@type" -> "FromEnv", "user" -> "ann")
    args("direct") shouldBe Map("user" -> "leo")
    args("msg") shouldBe Protocol.Ping(1).getClass.getName
    args("node") shouldBe
      Map(
        "login" -> apiKey,
        "next"  -> Some(Map("login" -> Map("@type" -> "FromEnv", "user" -> "bob"), "next" -> None))
      )
    HttpAccessLogWriter.toJson(entry).contains("hidden") shouldBe false
  }

  test("log values of enums, arrays, and bytes") {
    val method = Surface.methodsOf[Values].find(_.name == "values").get
    val id     = ULID.newULID
    val entry  = RPCArgsLog.entries(
      HttpAccessLogFilter.RPCCall(
        "api",
        "impl",
        method,
        Seq(
          id,
          TextBlock("hidden1"),
          Color.Red,
          Credential.Token("hidden2"),
          Array(Message("user", "hidden3")),
          Array[Byte](1, 2, 3),
          Request.get("/")
        )
      ),
      withArgs = true
    )
    val args = entry("rpc_args").asInstanceOf[Map[String, Any]]
    args("id") shouldBe id
    args("block") shouldBe Map("@type" -> "TextBlock")
    args("color") shouldBe Color.Red
    args("credential") shouldBe Map("@type" -> "Token")
    args("arr") shouldBe Seq(Map("role" -> "user"))
    args("bytes") shouldBe "[3 bytes]"
    args.contains("request") shouldBe false
    HttpAccessLogWriter.toJson(entry).contains("hidden") shouldBe false
  }

end HttpAccessLogRPCArgsTest
