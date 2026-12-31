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
package wvlet.uni.cloud

import wvlet.uni.http.HttpException
import wvlet.uni.http.HttpMaxRetryException
import wvlet.uni.http.HttpSyncClient
import wvlet.uni.http.Request
import wvlet.uni.http.Response
import wvlet.uni.json.JSON
import wvlet.uni.json.JSON.*
import wvlet.uni.util.URLEncoder
import wvlet.uni.util.CollisionSafeMap

/** JSON-over-HTTP helpers shared by the catalog clients (Iceberg REST, Unity Catalog) */
private[uni] object CloudRest:

  /** Returns HTTP error responses instead of throwing; connection failures still throw */
  def exchange(client: HttpSyncClient, req: Request): Response = responseOf(client.send(req))

  /** As `exchange`, but stops reading a body that exceeds the client's `maxResponseBytes` */
  def exchangeCapped(client: HttpSyncClient, req: Request): Response = responseOf(
    client.sendCapped(req)
  )

  private def responseOf(send: => Response): Response =
    try
      send
    catch
      case e: HttpMaxRetryException if hasResponse(e.getCause) =>
        e.response
      case e: HttpException if e.response.isDefined =>
        e.response.get

  private def hasResponse(cause: Throwable): Boolean =
    cause match
      case e: HttpException =>
        e.response.isDefined
      case e: HttpMaxRetryException =>
        hasResponse(e.getCause)
      case _ =>
        false

  def parseObject(resp: Response): Option[JSONObject] =
    try
      resp.contentAsString.filter(_.nonEmpty).map(JSON.parse) match
        case Some(o: JSONObject) =>
          Some(o)
        case _ =>
          None
    catch
      case _: Exception =>
        None

  def str(o: JSONObject, key: String): Option[String] = o
    .get(key)
    .collect { case JSONString(s) =>
      s
    }

  def arr(o: JSONObject, key: String): IndexedSeq[JSONValue] =
    o.get(key) match
      case Some(JSONArray(v)) =>
        v
      case _ =>
        IndexedSeq.empty

  def long(o: JSONObject, key: String): Option[Long] = o
    .get(key)
    .collect {
      case n: JSONNumber =>
        toLong(n)
      case JSONString(s) if s.toLongOption.isDefined =>
        s.toLong
    }

  def toLong(n: JSONNumber): Long =
    n match
      case JSONLong(v) =>
        v
      case JSONDouble(v) =>
        v.toLong

  /** String values of a JSON object; nulls are dropped and other values written as JSON */
  def stringMap(o: JSONObject): Map[String, String] = CollisionSafeMap.from(
    o.v
      .collect {
        case (k, JSONString(s)) =>
          k -> s
        case (k, v) if !v.isInstanceOf[JSONNull] =>
          k -> v.toJSON
      }
  )

  def withQuery(uri: String, query: Seq[(String, String)]): String =
    if query.isEmpty then
      uri
    else
      s"${uri}?${query
          .map((k, v) => s"${URLEncoder.encode(k)}=${URLEncoder.encode(v)}")
          .mkString("&")}"

  /** One line of at most 300 characters, for messages from a server */
  def short(msg: String): String =
    val line = msg.linesIterator.nextOption().getOrElse("").trim
    if line.length > 300 then
      s"${line.take(300)}..."
    else
      line

  /** A server's error type or code, when it is a plain identifier */
  def identifier(s: String): Option[String] = Some(s).filter(_.matches("[A-Za-z0-9_.$-]{1,128}"))

end CloudRest
