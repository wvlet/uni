package wvlet.uni.dom

import org.scalajs.dom
import wvlet.uni.io.*
import wvlet.uni.rx.Rx
import wvlet.uni.rx.RxOps
import wvlet.uni.rx.RxRunner
import wvlet.uni.test.UniTest

import scala.collection.mutable
import scala.concurrent.ExecutionContext
import scala.concurrent.Promise
import scala.scalajs.js
import scala.scalajs.js.annotation.JSExportTopLevel
import scala.util.Failure
import scala.util.Success

/**
  * Runs the cases in a dedicated worker. The worker imports this test module itself, and calls
  * [[OpfsWorker.run]] by its exported name.
  */
class OpfsWorkerTest extends UniTest:
  import OpfsWorkerTest.*

  (OpfsCases.all ++ OpfsSyncCases.all).foreach { (name, _) =>
    test(name) {
      worker.call("case", name)
    }
  }

  test("a failing case is reported") {
    worker.call("case", "no such case").transform(_.failed.toOption).map(_.isDefined shouldBe true)
  }

  private def failure[A](rx: Rx[A]): Rx[Option[Throwable]] = rx.transform(_.failed.toOption)

  test("the page cannot read or write a file the worker has open") {
    val p = s"uni-opfs-handover-${js.Date.now().toLong}"
    for
      _     <- worker.call("open", p)
      read  <- failure(Opfs.readString(p))
      write <- failure(Opfs.writeString(p, "x"))
      _     <- worker.call("close", p)
      s     <- Opfs.readString(p)
      _     <- Opfs.delete(p)
    yield
      read shouldMatch { case Some(_: IOOperationException) =>
      }
      write shouldMatch { case Some(_: IOOperationException) =>
      }
      s shouldBe "from worker"
  }

  test("a worker that ends releases its files") {
    val p     = s"uni-opfs-terminate-${js.Date.now().toLong}"
    val other = WorkerClient()
    // The browser releases the handle and the lock some time after terminate()
    def retry(n: Int): Rx[String] = Opfs
      .readString(p)
      .transformRx {
        case Failure(_: IOOperationException) if n > 0 =>
          sleep(50).flatMap(_ => retry(n - 1))
        case r =>
          Rx.fromTry(r)
      }
    for
      _ <- other.call("open", p)
      _ = other.terminate()
      s <- retry(60)
      _ <- Opfs.delete(p)
    yield s shouldBe "from worker"
  }

end OpfsWorkerTest

object OpfsWorkerTest:
  private given ExecutionContext = scala.scalajs.concurrent.JSExecutionContext.queue

  private val timeoutMillis = 20000

  def sleep(millis: Int): Rx[Unit] =
    val p = Promise[Unit]()
    js.timers.setTimeout(millis.toDouble)(p.success(()))
    Rx.future(p.future)

  lazy val worker: WorkerClient = WorkerClient()

  class WorkerClient:
    private val pending = mutable.Map.empty[Int, Promise[Unit]]
    private var nextId  = 0

    private val underlying =
      // scalajsCom keeps the test bridge, which starts when the module loads, quiet. Messages that
      // arrive before the import is done wait for it
      val module = js.JSON.stringify(js.`import`.meta.url.asInstanceOf[js.Any])
      val source =
        s"""globalThis.scalajsCom = { init() {}, send() {}, close() {} };
           |const loaded = import(${module});
           |onmessage = e => loaded.then(
           |  m => m.uniOpfsWorkerRun(e.data.cmd, e.data.arg, error => postMessage({ id: e.data.id, error })),
           |  err => postMessage({ id: e.data.id, error: String(err) }));
           |""".stripMargin
      val url = dom
        .URL
        .createObjectURL(
          dom.Blob(
            js.Array(source),
            js.Dynamic.literal(`type` = "text/javascript").asInstanceOf[dom.BlobPropertyBag]
          )
        )
      js.Dynamic.newInstance(js.Dynamic.global.Worker)(url, js.Dynamic.literal(`type` = "module"))

    underlying.onmessage = { (e: js.Dynamic) =>
      pending
        .remove(e.data.id.asInstanceOf[Int])
        .foreach { p =>
          if e.data.error == null then
            p.trySuccess(())
          else
            p.tryFailure(Exception(e.data.error.asInstanceOf[String]))
        }
    }: js.Function1[js.Dynamic, Unit]

    underlying.onerror = { (e: js.Dynamic) =>
      pending.values.foreach(_.tryFailure(Exception(s"Worker error: ${e.message}")))
      pending.clear()
    }: js.Function1[js.Dynamic, Unit]

    def call(cmd: String, arg: String): Rx[Unit] = Rx
      .single(())
      .flatMap { _ =>
        val id = nextId
        nextId += 1
        val p = Promise[Unit]()
        pending(id) = p
        underlying.postMessage(js.Dynamic.literal(id = id, cmd = cmd, arg = arg))
        js.timers
          .setTimeout(timeoutMillis.toDouble) {
            p.tryFailure(
              Exception(s"The worker did not answer in ${timeoutMillis} ms: ${cmd} ${arg}")
            )
          }
        Rx.future(p.future)
      }

    def terminate(): Unit = underlying.terminate()

  end WorkerClient

end OpfsWorkerTest

/** The worker side */
object OpfsWorker:
  private val open = mutable.Map.empty[String, OpfsFile]

  @JSExportTopLevel("uniOpfsWorkerRun")
  def run(cmd: String, arg: String, done: js.Function1[String, Unit]): Unit =
    try
      command(cmd, arg) match
        case rx: RxOps[?] =>
          RxRunner.run(
            rx.toRx
              .transform {
                case Success(_) =>
                  done(null)
                  if cmd == "close" then
                    // A busy worker releases no lock, so the page sees whether closeAsync waited for it
                    val end = js.Date.now() + 200
                    while js.Date.now() < end do
                      (
                    )
                case Failure(e) =>
                  done(e.toString)
              }
          )(_ => ())
        case _ =>
          done(null)
    catch
      case e: Throwable =>
        done(e.toString)

  private def command(cmd: String, arg: String): Any =
    cmd match
      case "case" =>
        (OpfsCases.all ++ OpfsSyncCases.all)
          .find(_._1 == arg)
          .getOrElse(throw Exception(s"No such case: ${arg}"))
          ._2()
      case "open" =>
        Opfs
          .openSync(arg)
          .map { f =>
            f.write(0, "from worker".getBytes("UTF-8"))
            open(arg) = f
          }
      case "close" =>
        open.remove(arg).get.closeAsync

end OpfsWorker
