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
package wvlet.uni.http.rpc

import wvlet.uni.util.CollisionSafeMap
import wvlet.uni.http.{ServiceException, ServiceStatus}
import wvlet.uni.http.Request
import wvlet.uni.http.RequestAttributes
import wvlet.uni.json.JSON
import wvlet.uni.json.JSON.JSONObject
import wvlet.uni.json.JSON.JSONValue
import wvlet.uni.rx.Rx
import wvlet.uni.surface.CName
import wvlet.uni.surface.MethodParameter
import wvlet.uni.surface.MethodSurface
import wvlet.uni.surface.Surface
import wvlet.uni.weaver.Weaver
import wvlet.uni.weaver.WeaverConfig

/**
  * Codec for RPC method parameters and return values. Combines Weavers for each parameter to decode
  * JSON request bodies and encode response values.
  *
  * A [[RequestAttributes]] parameter is server-provided: the dispatcher fills it from the request,
  * e.g. with the identity an authentication filter stored. It has no weaver and no JSON field, so a
  * caller can never set it. A [[Request]] parameter is refused.
  *
  * @param method
  *   The method surface containing parameter metadata
  * @param weaverConfig
  *   How parameters and results are encoded and decoded, e.g. the discriminator field of sealed
  *   traits. Both sides of a call must use the same one. `packBytesAsBinary` has no effect: JSON
  *   has no binary type, and streams always send bytes as binary
  */
final class MethodCodec(val method: MethodSurface, val weaverConfig: WeaverConfig = WeaverConfig()):
  method
    .args
    .find(p => MethodCodec.containsRequest(p.surface, Set.empty))
    .foreach { p =>
      throw IllegalArgumentException(
        s"RPC method ${method.name} takes a Request in parameter '${p.name}', which RPC does not " +
          "support. Take RequestAttributes to read what a server filter stored"
      )
    }

  private val jsonConfig = weaverConfig.withPackBytesAsBinary(false)

  private val serverProvided: Array[Boolean] = method.args.map(MethodCodec.isServerProvided).toArray

  /** The parameters sent as JSON, with their positions in the method's argument list. */
  private val wireParams: IndexedSeq[(Int, MethodParameter, Weaver[?])] =
    method
      .args
      .zipWithIndex
      .collect {
        case (p, i) if !MethodCodec.isServerProvided(p) =>
          (i, p, Weaver.fromSurface(p.surface))
      }
      .toIndexedSeq

  /** The parameters a client sends, in declaration order. */
  def wireParameters: Seq[MethodParameter] = wireParams.map(_._2)

  /** Weaver for the return value, the element type for an `Rx[A]` method. */
  val returnWeaver: Weaver[?] =
    val r = method.returnType
    if classOf[Rx[?]].isAssignableFrom(r.rawType) && r.typeArgs.nonEmpty then
      Weaver.fromSurface(r.typeArgs.head)
    else
      Weaver.fromSurface(r)

  def withWeaverConfig(config: WeaverConfig): MethodCodec = MethodCodec(method, config)

  // Pre-compute canonical name lookup for flexible param matching
  // Allows userId, user_id, user-id to all match the same parameter
  private val paramsByCanonicalName: Map[String, (Int, MethodParameter, Weaver[?])] =
    wireParams.map(e => CName.toCanonicalName(e._2.name) -> e).toMap

  /**
    * Decode request body to method parameters.
    *
    * Expected format:
    * {{{
    * {
    *   "request": {
    *     "param1": value1,
    *     "param2": value2
    *   }
    * }
    * }}}
    *
    * Uses CName for flexible matching - userId, user_id, user-id all match.
    *
    * @param methodOwner
    *   the service instance, used to evaluate method-argument default values (e.g. `def f(x: Int =
    *   10)` on a trait), which are compiled as instance methods and unreachable without it
    * @param attributes
    *   the server-side attributes of the request, passed to [[RequestAttributes]] parameters
    */
  def decodeParams(
      json: String,
      methodOwner: Option[Any] = None,
      attributes: RequestAttributes = RequestAttributes.empty
  ): Seq[Any] =
    if json == null || json.isBlank then
      decodeFromMap(Map.empty, methodOwner, attributes)
    else
      try
        JSON.parse(json) match
          case obj: JSONObject =>
            obj.get("request") match
              case Some(req: JSONObject) =>
                decodeFromMap(CollisionSafeMap.from(req.v), methodOwner, attributes)
              case Some(_) =>
                throw ServiceStatus
                  .INVALID_REQUEST_U1
                  .newException("'request' field must be an object")
              case None =>
                throw ServiceStatus
                  .INVALID_REQUEST_U1
                  .newException("Missing 'request' field in request body")
          case _ =>
            throw ServiceStatus
              .INVALID_REQUEST_U1
              .newException("Request body must be a JSON object")
      catch
        case e: ServiceException =>
          throw e
        case e: Exception =>
          throw ServiceStatus.INVALID_REQUEST_U1.newException(s"Invalid JSON: ${e.getMessage}", e)

  /**
    * Encode method return value to JSON string.
    */
  def encodeResult(value: Any): String =
    if value == null then
      "null"
    else if value == () then
      // Unit return type
      "null"
    else
      returnWeaver.asInstanceOf[Weaver[Any]].toJson(value, jsonConfig)

  /** [[encodeResult]] as UTF-8 bytes, without the String in between */
  private[http] def encodeResultBytes(value: Any): Array[Byte] =
    if value == null || value == () then
      MethodCodec.NullJson.clone()
    else
      returnWeaver.asInstanceOf[Weaver[Any]].toJsonBytes(value, jsonConfig)

  /** Decode a result encoded with [[encodeResult]] */
  private[rpc] def decodeResult(json: String): Any = returnWeaver.fromJson(json, jsonConfig)

  /** Encode a value of a streamed result as a binary frame */
  private[rpc] def encodeResultFrame(value: Any): Array[Byte] = RPCFrame.encodeValue(
    returnWeaver.asInstanceOf[Weaver[Any]],
    value,
    weaverConfig
  )

  /**
    * Encode the client's arguments, given for [[wireParameters]] in order, as the RPC request body.
    */
  private[rpc] def encodeParams(args: Seq[Any]): JSONObject =
    if args.size != wireParams.size then
      throw IllegalArgumentException(
        s"RPC method ${method.name} takes ${wireParams.size} argument(s) " +
          s"(${wireParameters.map(_.name).mkString(", ")}), but got ${args.size}"
      )
    val fields = wireParams
      .zip(args)
      .map { case ((_, param, weaver), value) =>
        // Use parseAny so scalar parameters (String, Int, Boolean, ...) serialize correctly:
        // their JSON form is a bare value (e.g. "world", 42), which strict JSON.parse rejects.
        param.name -> JSON.parseAny(weaver.asInstanceOf[Weaver[Any]].toJson(value, jsonConfig))
      }
    JSONObject(Seq("request" -> JSONObject(fields)))

  private def decodeFromMap(
      map: Map[String, JSONValue],
      methodOwner: Option[Any],
      attributes: RequestAttributes
  ): Seq[Any] =
    val numParams = method.args.size
    val results   = Array.ofDim[Any](numParams)
    val found     = new Array[Boolean](numParams)

    // Match incoming keys using canonical names
    val entries = map.iterator
    while entries.hasNext do
      val (key, value) = entries.next()
      paramsByCanonicalName.get(CName.toCanonicalName(key)) match
        case Some((i, param, weaver)) =>
          try
            results(i) = weaver.asInstanceOf[Weaver[Any]].fromJSONValue(value, jsonConfig)
            found(i) = true
          catch
            case e: Exception =>
              throw ServiceStatus
                .INVALID_ARGUMENT_U2
                .newException(s"Failed to decode parameter '${param.name}': ${e.getMessage}", e)
        case None =>
        // Ignore unknown parameters

    // Fill missing with defaults or throw error
    var i = 0
    while i < numParams do
      if serverProvided(i) then
        results(i) = attributes
      else if !found(i) then
        val param = method.args(i)
        param.resolveDefaultValue(methodOwner) match
          case Some(default) =>
            results(i) = default
          case None =>
            // Check if it's an Option type - use None as default
            if param.surface.isOption then
              results(i) = None
            else
              throw ServiceStatus
                .INVALID_ARGUMENT_U2
                .newException(s"Missing required parameter: ${param.name}")
      i += 1

    // results is local, so wrapping it is safe and saves a copy
    scala.collection.immutable.ArraySeq.unsafeWrapArray(results)

  end decodeFromMap

end MethodCodec

object MethodCodec:
  /**
    * Whether the server fills this parameter from the request instead of the caller's JSON. Every
    * place that derives RPC parameters (clients, MCP tool schemas, code generation) must skip it.
    */
  def isServerProvided(p: MethodParameter): Boolean = isServerProvidedType(p.surface.rawType)

  def isServerProvidedType(cls: Class[?]): Boolean = cls == classOf[RequestAttributes]

  // A Request anywhere in a parameter type (Option[Request], a case class field) would be
  // decoded from caller JSON
  private def containsRequest(s: Surface, seen: Set[String]): Boolean =
    s.rawType == classOf[Request] || (
      !seen.contains(s.fullName) && {
        val next = seen + s.fullName
        s.typeArgs.exists(containsRequest(_, next)) ||
        s.params.exists(p => containsRequest(p.surface, next))
      }
    )

  private[http] val NullJson: Array[Byte] = Array('n'.toByte, 'u'.toByte, 'l'.toByte, 'l'.toByte)
