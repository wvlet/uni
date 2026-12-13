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
package wvlet.uni.auth

import wvlet.uni.http.HttpOrigin
import wvlet.uni.http.HttpRequest
import wvlet.uni.io.FileSystem
import wvlet.uni.io.IOPath
import wvlet.uni.io.PermSet
import wvlet.uni.log.LogSupport
import wvlet.uni.rx.OnCompletion
import wvlet.uni.rx.OnFailure
import wvlet.uni.rx.OnNext
import wvlet.uni.rx.Rx
import wvlet.uni.rx.RxRunner

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.Promise

/**
  * Keeps a user's tokens for one [[OAuthClient]] and refreshes the access token when it is about to
  * expire. Tokens are kept in memory, or also in a file with [[withFile]].
  *
  * Attach the token to an HTTP client with
  * `withAsyncRequestFilter(store.bearerFilter(apiBaseUri))`.
  */
class TokenStore private[auth] (
    val client: OAuthClient,
    storage: TokenStore.Storage = TokenStore.MemoryStorage,
    val refreshLeewaySeconds: Long = 60
) extends LogSupport:
  import TokenStore.*

  private var loaded: Boolean                       = false
  private var current: Option[OAuthTokens]          = None
  private var inFlight: Option[Future[OAuthTokens]] = None
  // Bumped by save and clear, so a refresh that finishes afterwards doesn't overwrite them
  private var generation: Long = 0

  /**
    * The same store, saving its tokens in the file `path` (JVM, Scala Native, and Node.js). Tokens
    * already in that file are loaded. The file is written to a temporary file that only the owner
    * can read (0600), then renamed into place; on Windows it relies on the folder's ACLs.
    */
  def withFile(path: String): TokenStore = TokenStore(
    client,
    FileStorage(IOPath.parse(path)),
    refreshLeewaySeconds
  )

  /** Refresh the access token when it expires within `seconds` (default 60) */
  def withRefreshLeewaySeconds(seconds: Long): TokenStore = TokenStore(client, storage, seconds)

  private def currentTokens: Option[OAuthTokens] =
    if !loaded then
      current = storage.load()
      loaded = true
    current

  def tokens: Option[OAuthTokens] = synchronized(currentTokens)
  def hasTokens: Boolean          = tokens.isDefined

  /** Keeps `tokens`, e.g. from a login, replacing any tokens kept before */
  def save(tokens: OAuthTokens): Unit = synchronized {
    loaded = true
    generation += 1
    current = Some(tokens)
    storage.save(tokens)
  }

  /** Forgets the tokens and deletes the saved copy: a logout on this device */
  def clear(): Unit = synchronized {
    loaded = true
    generation += 1
    current = None
    storage.clear()
  }

  private enum Step:
    case Use(token: String)
    case Fail(e: Throwable)
    case Wait(f: Future[OAuthTokens])
    case Start(p: Promise[OAuthTokens], refreshToken: String, generation: Long)

  /**
    * The access token, refreshed first when it expires within [[refreshLeewaySeconds]]. Concurrent
    * callers share one refresh. Fails with [[OAuthException.LoginRequired]] when there are no
    * tokens or the provider refused the refresh token (the tokens are then cleared); other failures
    * keep the tokens, so a provider outage doesn't log the user out.
    */
  def accessToken: Rx[String] = Rx.single(()).flatMap(_ => nextAccessToken())

  private def nextAccessToken(): Rx[String] =
    val step = synchronized {
      val now = client.clock()
      currentTokens match
        case None =>
          Step.Fail(OAuthException(OAuthException.LoginRequired, "Not logged in"))
        case Some(t) if !t.expiresWithin(refreshLeewaySeconds, now) =>
          Step.Use(t.accessToken)
        case Some(t) =>
          // Another process sharing the token file may have refreshed already
          val newer = storage
            .load()
            .filter(s => s != t && !s.expiresWithin(refreshLeewaySeconds, now))
          newer.foreach(n => current = Some(n))
          (t.refreshToken, inFlight) match
            case _ if newer.isDefined =>
              Step.Use(newer.get.accessToken)
            case (_, Some(f)) =>
              Step.Wait(f)
            case (Some(rt), None) =>
              val p = Promise[OAuthTokens]()
              inFlight = Some(p.future)
              Step.Start(p, rt, generation)
            case (None, None) if !t.expiresWithin(0, client.clock()) =>
              Step.Use(t.accessToken)
            case (None, None) =>
              Step.Fail(
                OAuthException(
                  OAuthException.LoginRequired,
                  "The access token expired and there is no refresh token"
                )
              )
    }
    step match
      case Step.Use(token) =>
        Rx.single(token)
      case Step.Fail(e) =>
        Rx.exception(e)
      case Step.Wait(f) =>
        Rx.future(f)(using ExecutionContext.parasitic).map(_.accessToken)
      case Step.Start(p, rt, gen) =>
        launch(p, rt, gen)
        Rx.future(p.future)(using ExecutionContext.parasitic).map(_.accessToken)

  end nextAccessToken

  private def launch(p: Promise[OAuthTokens], refreshToken: String, gen: Long): Unit =
    def complete(result: Either[Throwable, OAuthTokens]): Unit =
      val outcome =
        try
          synchronized {
            inFlight = None
            if generation != gen then
              // save or clear ran during the refresh: their tokens win
              current.toRight(OAuthException(OAuthException.LoginRequired, "Logged out"))
            else
              result match
                case Right(tokens) =>
                  current = Some(tokens)
                  try
                    storage.save(tokens)
                  catch
                    case e: Exception =>
                      warn(s"Failed to save the refreshed tokens: ${e.getClass.getSimpleName}")
                  Right(tokens)
                case Left(e: OAuthException) if e.error == "invalid_grant" =>
                  // Another process sharing the token file may have rotated the refresh token
                  val saved =
                    try
                      storage.load().filter(_.refreshToken.exists(_ != refreshToken))
                    catch
                      case _: Exception =>
                        None
                  saved match
                    case Some(newer) =>
                      current = saved
                      Right(newer)
                    case None =>
                      current = None
                      generation += 1
                      try
                        storage.clear()
                      catch
                        case e: Exception =>
                          warn(s"Failed to delete the refused tokens: ${e.getClass.getSimpleName}")
                      Left(
                        OAuthException(
                          OAuthException.LoginRequired,
                          "The provider refused the refresh token; log in again"
                        )
                      )
                case Left(e) =>
                  Left(e)
            end if
          }
        catch
          case e: Exception =>
            Left(e)
      outcome.fold(p.tryFailure, p.trySuccess)
    end complete

    try
      RxRunner.runOnce(client.refresh(refreshToken)) {
        case OnNext(v) =>
          complete(Right(v.asInstanceOf[OAuthTokens]))
        case OnFailure(e) =>
          complete(Left(e))
        case OnCompletion =>
          complete(Left(OAuthException(OAuthException.InvalidResponse, "No answer to the refresh")))
      }
    catch
      case e: Exception =>
        complete(Left(e))

  end launch

  /**
    * An async request filter that sets `Authorization: Bearer <access token>` on requests to the
    * origin (scheme, host, and port) of `apiBaseUri`, refreshing the token first when needed.
    * Requests to other origins pass unchanged, so the token never reaches another host.
    */
  def bearerFilter(apiBaseUri: String): HttpRequest => Rx[HttpRequest] =
    val origin = HttpOrigin
      .of(apiBaseUri)
      .getOrElse(throw IllegalArgumentException("apiBaseUri must be an http or https URI"))
    req =>
      if HttpOrigin.of(req.uri).contains(origin) then
        accessToken.map(t => req.withBearerToken(t))
      else
        Rx.single(req)

  override def toString: String = s"TokenStore(${client.clientId}, ${storage})"

end TokenStore

object TokenStore:
  /** Where a [[TokenStore]] keeps its tokens between runs */
  private[auth] trait Storage:
    def load(): Option[OAuthTokens]
    def save(tokens: OAuthTokens): Unit
    def clear(): Unit

  private[auth] object MemoryStorage extends Storage:
    def load(): Option[OAuthTokens]     = None
    def save(tokens: OAuthTokens): Unit = ()
    def clear(): Unit                   = ()
    override def toString: String       = "memory"

  private[auth] class FileStorage(path: IOPath) extends Storage with LogSupport:
    def load(): Option[OAuthTokens] =
      if !FileSystem.exists(path) then
        None
      else
        val tokens = OAuthTokens.fromJSON(FileSystem.readString(path))
        if tokens.isEmpty then
          warn(s"Ignoring ${path}: it does not hold saved tokens")
        tokens

    def save(tokens: OAuthTokens): Unit =
      val dir = path.parent.getOrElse(FileSystem.currentDirectory)
      FileSystem.createDirectoryIfNotExists(dir)
      val tmp = FileSystem.createTempFile(s".${path.fileName}.", ".tmp", Some(dir))
      try
        // Restrict the file before the token is written, so no one else can read it in between
        if !isWindows then
          FileSystem.setPermissions(tmp, PermSet.fromOctalString("600"))
        FileSystem.writeString(tmp, tokens.toJSON)
        FileSystem.atomicReplace(tmp, path)
      finally
        FileSystem.deleteIfExists(tmp)

    def clear(): Unit = FileSystem.deleteIfExists(path)

    private def isWindows: Boolean =
      IOPath.isWindows || System.getProperty("os.name", "").toLowerCase.contains("win")

    override def toString: String = s"file ${path}"

  end FileStorage

end TokenStore
