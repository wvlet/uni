package example.renderer

import example.api.{ChatApi, ChatEvent, ChatMessage, Conversation}
import wvlet.uni.rx.{OnCompletion, OnFailure, OnError, OnNext, Rx, RxComputed, RxRunner}

import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.{Future, Promise}
import scala.scalajs.js

/**
  * Chat data and the actions that change it, over any [[ChatApi]]: the typed RPC client in the app,
  * or a `ChatService` in tests. Each action returns a Future that completes once its result is
  * applied (or its failure is reported in [[error]]), so tests can await it; the UI ignores it.
  *
  * @param explain
  *   turns a failed call into the message shown in the UI
  */
class ChatStore(api: ChatApi, explain: (String, Throwable) => String = ChatStore.describe):
  // What changes together is one value: each action makes one update, so the UI never sees half of it
  private val state = Rx.variable(ChatState())

  val conversations: RxComputed[Seq[Conversation]] = Rx.computed(state)(_.conversations)
  val selected: RxComputed[Option[String]]         = Rx.computed(state)(_.selected)
  val messages: RxComputed[Seq[ChatMessage]]       = Rx.computed(state)(_.messages)

  /** Conversations waiting for a reply. Each one sends one prompt at a time. */
  val sending: RxComputed[Set[String]]  = Rx.computed(state)(_.sending)
  val error: RxComputed[Option[String]] = Rx.computed(state)(_.error)

  /** Conversations whose reply hasn't sent its first part yet. */
  val thinking: RxComputed[Set[String]] = Rx.computed(state)(_.thinking)

  /** True while the selected conversation waits for a reply. */
  val pending: RxComputed[Boolean] = Rx.computed(state)(s => s.selected.exists(s.sending))

  /** True while the selected conversation waits for the first part of its reply. */
  val waitingForFirstPart: RxComputed[Boolean] =
    Rx.computed(state)(s => s.selected.exists(s.thinking))

  val selectedConversation: RxComputed[Option[Conversation]] =
    Rx.computed(state)(s => s.conversations.find(c => s.selected.contains(c.id)))

  /** Messages stored on the server, without the draft shown while a send is in flight. */
  val messageCount: RxComputed[Int] = Rx.computed(messages)(_.count(m => !ChatStore.isDraft(m)))

  private var drafts = 0

  // The reply each conversation is receiving, as it stands: a draft that grows with every part.
  // Kept per conversation, so a thread opened again mid-stream shows the reply so far.
  private var live = Map.empty[String, ChatMessage]

  // The draft id of each prompt confirmed in this thread, by its stored id. The thread keys bubbles
  // with it, so a confirmed prompt keeps the draft's DOM node and doesn't play its entrance again.
  private var draftKeys = Map.empty[String, String]

  /** The key that renders `m` in the thread: its draft's id once confirmed, else its own id. */
  def keyOf(m: ChatMessage): String = draftKeys.getOrElse(m.id, m.id)

  /** Load the conversations and open the most recent one. */
  def load(): Future[Unit] = run("listConversations", api.listConversations()) { cs =>
    _.copy(conversations = cs)
  }.flatMap(_ => conversations.get.headOption.map(c => select(c.id)).getOrElse(Future.unit))

  def select(id: String): Future[Unit] =
    if !selected.get.contains(id) then
      draftKeys = Map.empty
    state.update(_.copy(selected = Some(id)))
    run("listMessages", api.listMessages(id)) { ms => s =>
      // Responses can arrive out of order; keep only the one for the current selection
      if s.selected.contains(id) then
        s.copy(messages = ms ++ live.get(id))
      else
        s
    }

  def newChat(): Future[Unit] =
    run("createConversation", api.createConversation()) { c =>
      draftKeys = Map.empty
      s => s.copy(conversations = c +: s.conversations, selected = Some(c.id), messages = Seq.empty)
    }

  /** Delete a conversation. When it was open, the next one in the list opens. */
  def delete(id: String): Future[Unit] =
    var next = Option.empty[String]
    run("deleteConversation", api.deleteConversation(id)) { _ => s =>
      val at   = s.conversations.indexWhere(_.id == id)
      val left = s.conversations.filterNot(_.id == id)
      if s.selected.contains(id) then
        next = left.lift(at).orElse(left.lastOption).map(_.id)
        s.copy(conversations = left, selected = None, messages = Seq.empty)
      else
        s.copy(conversations = left)
    }.flatMap(_ => next.map(select).getOrElse(Future.unit))

  /** Send a prompt in the selected conversation, or in a new one when none is selected. */
  def sendOrStart(text: String): Future[Unit] =
    if selected.get.isEmpty then
      newChat().flatMap(_ => send(text))
    else
      send(text)

  /**
    * Send a prompt in the selected conversation and show its reply as it streams in. Ignored while
    * that conversation waits for a reply.
    */
  def send(text: String): Future[Unit] =
    selected.get match
      case None =>
        Future.unit
      case Some(id) if sending.get(id) =>
        Future.unit
      case Some(id) =>
        // Show the prompt right away as a draft; `Started` replaces it with the stored message
        val draft = newDraft("user", text)
        state.update(s =>
          s.copy(
            messages = s.messages :+ draft,
            sending = s.sending + id,
            thinking = s.thinking + id
          )
        )
        var started = false

        def shown: Boolean = selected.get.contains(id)

        // Swap drafts for their stored messages in one update. A draft's key stays with the stored
        // message while the draft is shown, so its bubble isn't rebuilt; a thread reloaded
        // mid-stream already renders the stored message under its own id.
        def confirm(s: ChatState, stored: (String, ChatMessage)*): ChatState =
          val ms = s.messages
          stored.foreach { (draftId, m) =>
            if ms.exists(_.id == draftId) then
              draftKeys += m.id -> draftId
          }
          val replaced = stored.flatMap((draftId, m) => Seq(draftId, m.id)).toSet
          s.copy(messages = ms.filterNot(m => replaced(m.id)) ++ stored.map(_._2))

        def settle(s: ChatState): ChatState =
          live -= id
          s.copy(sending = s.sending - id, thinking = s.thinking - id)

        stream(
          "streamMessage",
          api.streamMessage(id, text),
          isLast = {
            case ChatEvent.Done(_) =>
              true
            case _ =>
              false
          },
          onFailure =
            s =>
              // Before `Started` the prompt never reached the server; after it, the partial
              // reply stays in view next to the error
              val kept =
                if started then
                  s.messages
                else
                  s.messages.filterNot(_.id == draft.id)
              settle(s.copy(messages = kept))
        ) {
          case ChatEvent.Started(user) =>
            started = true
            if shown then
              state.update(confirm(_, draft.id -> user))
          case ChatEvent.Delta(part) =>
            val reply =
              live.get(id) match
                case Some(r) =>
                  r.copy(text = r.text + part)
                case None =>
                  newDraft("assistant", part)
            live += id -> reply
            state.update { s =>
              val ms =
                if !s.selected.contains(id) then
                  s.messages
                else if s.messages.exists(_.id == reply.id) then
                  s.messages
                    .map(m =>
                      if m.id == reply.id then
                        reply
                      else
                        m
                    )
                else
                  s.messages :+ reply
              s.copy(messages = ms, thinking = s.thinking - id)
            }
          case ChatEvent.Done(reply) =>
            val growing = live.get(id).map(_.id)
            state.update { s =>
              // A conversation deleted in the meantime doesn't come back
              val (current, others) = s.conversations.partition(_.id == id)
              val settled           = settle(
                s.copy(conversations = current.headOption.map(_ => reply.conversation) ++: others)
              )
              if shown then
                confirm(settled, draft.id -> reply.user, growing.getOrElse("") -> reply.assistant)
              else
                settled
            }
        }

  private def newDraft(role: String, text: String): ChatMessage =
    drafts += 1
    ChatMessage(s"${ChatStore.draftPrefix}${drafts}", role, text, js.Date.now().toLong)

  /**
    * Run a streaming call, handing each event to `onEvent`. `isLast` tells the event that ends the
    * call; a stream that ends before it (a server restarted mid-reply, a closed connection) fails
    * like an error, so the conversation doesn't wait forever. The Future completes when the stream
    * ends or fails.
    */
  private def stream[A](
      method: String,
      rx: Rx[A],
      isLast: A => Boolean,
      onFailure: ChatState => ChatState
  )(onEvent: A => Unit): Future[Unit] =
    val done                     = Promise[Unit]()
    var finished                 = false
    def fail(e: Throwable): Unit =
      state.update(s => onFailure(s).copy(error = Some(explain(method, e))))
      done.trySuccess(())
    state.update(_.copy(error = None))
    RxRunner.run(rx) {
      case OnNext(a) =>
        val event = a.asInstanceOf[A]
        finished = finished || isLast(event)
        onEvent(event)
      case OnFailure(e) =>
        fail(e)
      case OnCompletion =>
        if finished then
          done.trySuccess(())
        else
          fail(IllegalStateException("the reply ended before it was complete"))
    }
    done.future

  /** Run a call. `onSuccess` turns its result into the change of the state. */
  private def run[A](method: String, rx: Rx[A])(
      onSuccess: A => ChatState => ChatState
  ): Future[Unit] =
    val done = Promise[Unit]()
    rx.map { a =>
        val change = onSuccess(a)
        state.update(s => change(s.copy(error = None)))
        done.trySuccess(())
      }
      .recover { case e: Throwable =>
        state.update(_.copy(error = Some(explain(method, e))))
        done.trySuccess(())
      }
      .run()
    done.future

end ChatStore

object ChatStore:
  val draftPrefix                      = "draft-"
  def isDraft(m: ChatMessage): Boolean = m.id.startsWith(draftPrefix)

  def describe(method: String, e: Throwable): String =
    s"${method} failed: ${Option(e.getMessage).getOrElse(e.getClass.getSimpleName)}"

/** Everything the UI shows of the chat, as one value */
private case class ChatState(
    conversations: Seq[Conversation] = Seq.empty,
    selected: Option[String] = None,
    messages: Seq[ChatMessage] = Seq.empty,
    sending: Set[String] = Set.empty,
    error: Option[String] = None,
    thinking: Set[String] = Set.empty
)
