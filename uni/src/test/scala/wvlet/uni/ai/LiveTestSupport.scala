package wvlet.uni.ai

import wvlet.uni.cloud.CloudEnv
import wvlet.uni.http.HttpAsyncClient
import wvlet.uni.http.HttpClientConfig
import wvlet.uni.http.HttpRequest
import wvlet.uni.http.HttpResponse
import wvlet.uni.http.ServerSentEvent
import wvlet.uni.io.FileSystem
import wvlet.uni.io.FileSystemInit
import wvlet.uni.json.JSON
import wvlet.uni.json.JSON.*
import wvlet.uni.rx.Rx

/** Settings of a live LLM API suite, read from `<prefix>_*` environment variables */
class LiveTestEnv(prefix: String):
  def get(name: String): Option[String] = CloudEnv
    .get(s"${prefix}_${name}")
    .map(_.trim)
    .filter(_.nonEmpty)

  /** A comma-separated list */
  def list(name: String): Seq[String] = get(name)
    .toSeq
    .flatMap(_.split(',').map(_.trim).filter(_.nonEmpty).toSeq)

  /**
    * `_API_KEY`, or the content of the file `_API_KEY_FILE`, read now since such a key may rotate
    */
  def apiKey: Option[String] = get("API_KEY").orElse(
    get("API_KEY_FILE").map { path =>
      FileSystemInit.init()
      FileSystem.readString(path).trim
    }
  )

/** Passes requests through and keeps the raw reply, to compare it with what a client decoded */
class RecordingHttpClient(http: HttpAsyncClient) extends HttpAsyncClient:
  @volatile
  var body: String = ""

  @volatile
  var events: Vector[ServerSentEvent] = Vector.empty

  override def config: HttpClientConfig                              = http.config
  override def noRetry: HttpAsyncClient                              = this
  override def withMaxRetry(maxRetries: Int): HttpAsyncClient        = this
  override def withConfig(config: HttpClientConfig): HttpAsyncClient = this
  override def sendStreaming(request: HttpRequest): Rx[Array[Byte]]  = http.sendStreaming(request)

  override def send(request: HttpRequest): Rx[HttpResponse] = http
    .send(request)
    .tap(r => body = r.contentAsString.getOrElse(""))

  override def sendSSE(request: HttpRequest): Rx[ServerSentEvent] = http
    .sendSSE(request)
    .tap(e => events = events :+ e)

end RecordingHttpClient

object JsonLoss:
  /**
    * Paths of the values in `original` that are missing or different in `copy`. Only paths are
    * listed, so a failure message shows no reply content.
    */
  def paths(original: JSONValue, copy: JSONValue, at: String = "$"): Seq[String] =
    (original, copy) match
      case (JSONObject(xs), c: JSONObject) =>
        xs.flatMap { (k, v) =>
          c.get(k) match
            case Some(w) =>
              paths(v, w, s"${at}.${k}")
            case None =>
              Seq(s"${at}.${k} (missing)")
        }
      case (JSONArray(xs), JSONArray(ys)) if xs.size == ys.size =>
        xs.zip(ys)
          .zipWithIndex
          .flatMap { case ((x, y), i) =>
            paths(x, y, s"${at}[${i}]")
          }
      case (x, y) if x == y =>
        Nil
      case _ =>
        Seq(s"${at} (changed)")

  /** The paths that decoding and encoding with `codec` loses or changes */
  def ofRoundTrip[A](json: String)(using codec: JsonCodec[A]): Seq[String] =
    val v = JSON.parseAny(json)
    paths(v, codec.encode(codec.decode(v)))

end JsonLoss
