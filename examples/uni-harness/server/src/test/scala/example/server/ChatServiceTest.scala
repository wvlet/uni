package example.server

import example.api.{ChatEvent, ChatReply}
import wvlet.uni.util.settings.InMemoryStoreBackend
import wvlet.uni.rx.Rx
import wvlet.uni.test.UniTest

import scala.scalajs.js

class ChatServiceTest extends UniTest:
  // An instant model and a fixed clock keep the tests fast and deterministic
  private def service(): ChatService = ChatService(
    respond = prompt => Rx.single(s"echo: ${prompt}"),
    now = () => 1000L
  )

  /** Send a prompt and keep only the stored reply at the end of the stream. */
  private def send(s: ChatService, id: String, text: String): Rx[ChatReply] = s
    .streamMessage(id, text)
    .flatMap {
      case ChatEvent.Done(reply) =>
        Rx.single(reply)
      case _ =>
        Rx.empty
    }

  test("streams the reply as Started, its parts, then Done with the whole reply") {
    val s = ChatService(respond = p => Rx.fromSeq(Seq("Hello ", "from ", p)), now = () => 1000L)
    s.createConversation()
      .flatMap(c => s.streamMessage(c.id, "Uni").scan(Seq.empty[ChatEvent])(_ :+ _).lastOption)
      .map { events =>
        events shouldMatch {
          case Some(
                Seq(
                  ChatEvent.Started(user),
                  ChatEvent.Delta("Hello "),
                  ChatEvent.Delta("from "),
                  ChatEvent.Delta("Uni"),
                  ChatEvent.Done(reply)
                )
              ) =>
            user.text shouldBe "Uni"
            reply.user shouldBe user
            reply.assistant.text shouldBe "Hello from Uni"
        }
      }
  }

  test("splits a reply into words with their spacing") {
    ChatService.parts("a b\n\nc") shouldBe Seq("a ", "b\n", "\n", "c")
    ChatService.parts("") shouldBe Seq.empty
  }

  test("starts with one empty conversation") {
    val s = service()
    s.listConversations()
      .map { cs =>
        cs.map(_.title) shouldBe Seq(ChatService.untitled)
      }
  }

  test("stores the prompt and the reply, and names the conversation after the prompt") {
    val s = service()
    s.createConversation()
      .flatMap { c =>
        send(s, c.id, "Hello\nsecond line").flatMap { (reply: ChatReply) =>
          reply.assistant.text shouldBe "echo: Hello\nsecond line"
          reply.conversation.title shouldBe "Hello"
          s.listMessages(c.id)
        }
      }
      .map { ms =>
        ms.map(_.role) shouldBe Seq("user", "assistant")
      }
  }

  test("keeps the first title on later prompts") {
    val s = service()
    s.createConversation()
      .flatMap(c => send(s, c.id, "first").flatMap(_ => send(s, c.id, "second")))
      .map(reply => reply.conversation.title shouldBe "first")
  }

  test("names a conversation only after a non-blank prompt") {
    ChatService.titleFor(ChatService.untitled, "") shouldBe ChatService.untitled
    ChatService.titleFor(ChatService.untitled, "\n  \n  hi there") shouldBe "hi there"
    ChatService.titleFor(ChatService.untitled, "x" * 100).length shouldBe 40
  }

  test("lists the most recently updated conversation first") {
    var t = 0L
    val s = ChatService(
      respond = p => Rx.single(p),
      now =
        () =>
          t += 1;
          t
    )
    s.createConversation()
      .flatMap(c => send(s, c.id, "newest").map(_ => c.id))
      .flatMap(id => s.listConversations().map(cs => cs.head.id shouldBe id))
  }

  test("a restarted service keeps the conversations, their messages, and new ids") {
    val backend = InMemoryStoreBackend()
    val first   = ChatService(
      respond = p => Rx.single(s"echo: ${p}"),
      now = () => 1000L,
      backend = backend
    )
    first
      .listConversations()
      .flatMap(cs => send(first, cs.head.id, "Hello Uni"))
      .flatMap { reply =>
        val second = ChatService(respond = p => Rx.single(p), now = () => 2000L, backend = backend)
        second
          .listConversations()
          .flatMap { cs =>
            // The used chat is kept, and an empty one with a new id opens for the next prompt
            cs.map(_.title) shouldBe Seq("New chat", "Hello Uni")
            Seq(reply.conversation.id, reply.user.id, reply.assistant.id).contains(
              cs.head.id
            ) shouldBe false
            second.listMessages(reply.conversation.id)
          }
          .map { ms =>
            ms.map(m => (m.role, m.text)) shouldBe
              Seq("user" -> "Hello Uni", "assistant" -> "echo: Hello Uni")
          }
      }
  }

  test("a restart reuses an empty chat that is not the most recent one") {
    val backend = InMemoryStoreBackend()
    var clock   = 1000L
    val first   = ChatService(respond = p => Rx.single(p), now = () => clock, backend = backend)
    first
      .listConversations()
      .flatMap { cs =>
        val used = cs.head.id
        clock = 2000L
        // A blank chat, then a newer prompt in the first one
        first
          .createConversation()
          .flatMap { blank =>
            clock = 3000L
            send(first, used, "later").map(_ => blank.id)
          }
      }
      .flatMap { blank =>
        clock = 4000L
        val again = ChatService(backend = backend, now = () => clock)
        again.listConversations().map(cs => cs.map(_.id) shouldBe Seq(blank, "c-1"))
      }
  }

  /** Each message's role and text in the only named chat, as a restarted service has them. */
  private def afterRestart(backend: InMemoryStoreBackend): Rx[Seq[(String, String)]] =
    val again = ChatService(backend = backend)
    again
      .listConversations()
      .flatMap(cs => again.listMessages(cs.find(_.title == "Hi").get.id))
      .map(_.map(m => (m.role, m.text)))

  test("a reply that is cancelled keeps the parts that arrived") {
    val backend = InMemoryStoreBackend()
    val model   = Rx.variable("")
    val s       = ChatService(respond = _ => model, now = () => 1000L, backend = backend)
    val run     = s.streamMessage("c-1", "Hi").run(_ => ())
    model := "Hello "
    model := "the"
    // The client shows the reply while it streams in, so it is not in the thread yet
    s.listMessages("c-1")
      .flatMap { ms =>
        ms.map(_.role) shouldBe Seq("user")
        run.cancel
        s.listMessages("c-1")
      }
      .flatMap { ms =>
        ms.map(_.text) shouldBe Seq("Hi", "Hello the")
        afterRestart(backend)
      }
      .map(_ shouldBe Seq("user" -> "Hi", "assistant" -> "Hello the"))
  }

  test("a reply that fails keeps the parts that arrived") {
    val backend = InMemoryStoreBackend()
    val s       = ChatService(
      respond = _ => Rx.single("Hello ").concat(Rx.exception(IllegalStateException("model down"))),
      now = () => 1000L,
      backend = backend
    )
    s.streamMessage("c-1", "Hi")
      .lastOption
      .recover { case e: IllegalStateException =>
        None
      }
      .flatMap(_ => afterRestart(backend))
      .map(_ shouldBe Seq("user" -> "Hi", "assistant" -> "Hello "))
  }

  test("a reply is saved about once a second while it streams in") {
    val backend = InMemoryStoreBackend()
    val model   = Rx.variable("")
    var clock   = 1000L
    val s       = ChatService(respond = _ => model, now = () => clock, backend = backend)
    val run     = s.streamMessage("c-1", "Hi").run(_ => ())
    model := "one "
    clock = 2000L
    model := "two "
    model := "three"
    // No cancel: the process was killed
    afterRestart(backend).map { ms =>
      ms shouldBe Seq("user" -> "Hi", "assistant" -> "one two ")
      run.cancel
    }
  }

  test("a restart reuses the empty chat left from the last run") {
    val backend = InMemoryStoreBackend()
    ChatService(backend = backend)
    val again = ChatService(backend = backend)
    again.listConversations().map(_.size shouldBe 1)
  }

  test("a deleted conversation stays deleted after a restart") {
    val backend = InMemoryStoreBackend()
    val s       = ChatService(respond = p => Rx.single(p), backend = backend)
    s.createConversation()
      .flatMap(c => send(s, c.id, "hello").map(_ => c.id))
      .flatMap { id =>
        s.deleteConversation(id)
          .flatMap { deleted =>
            deleted shouldBe true
            s.deleteConversation(id)
          }
          .flatMap { again =>
            again shouldBe false
            s.listMessages(id)
          }
          .flatMap { ms =>
            ms shouldBe Seq.empty
            ChatService(backend = backend).listConversations()
          }
          .map(_.exists(_.id == id) shouldBe false)
      }
  }

  test("a chat deleted while its reply streams in stays deleted") {
    val backend = InMemoryStoreBackend()
    val model   = Rx.variable("")
    var clock   = 1000L
    val s       = ChatService(respond = _ => model, now = () => clock, backend = backend)
    val run     = s.streamMessage("c-1", "Hi").run(_ => ())
    model := "one "
    s.deleteConversation("c-1")
      .flatMap { _ =>
        // Saves the reply so far, then keeps the part that arrived
        clock = 3000L
        model := "two"
        run.cancel
        s.listConversations()
      }
      .flatMap { cs =>
        cs.map(_.id) shouldBe Seq.empty
        ChatService(backend = backend).listConversations()
      }
      .map(_.map(_.title) shouldBe Seq(ChatService.untitled))
  }

  test("saves conversations to conversations.json in a directory") {
    val fs  = js.Dynamic.global.require("fs")
    val os  = js.Dynamic.global.require("os")
    val dir = fs.mkdtempSync(s"${os.tmpdir()}/uni-harness-").toString
    try
      ChatService(backend = ChatService.inDirectory(s"${dir}/data"))
      val saved = fs.readFileSync(s"${dir}/data/${ChatService.fileName}", "utf8").toString
      saved shouldContain "\"conversations\""
      ChatService(backend = ChatService.inDirectory(s"${dir}/data"))
        .listConversations()
        .map(_.size shouldBe 1)
    finally
      fs.rmSync(dir, js.Dynamic.literal(recursive = true, force = true))
  }

end ChatServiceTest
