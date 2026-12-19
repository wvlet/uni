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
package wvlet.uni.cloud.iceberg

import wvlet.uni.cloud.AwsCredentials
import wvlet.uni.cloud.AwsCredentialsProvider
import wvlet.uni.cloud.CloudErrorCode
import wvlet.uni.cloud.CloudException
import wvlet.uni.cloud.GoogleAccessToken
import wvlet.uni.cloud.GoogleCredentialsProvider
import wvlet.uni.cloud.storage.GcsConfig
import wvlet.uni.cloud.storage.ObjectStore
import wvlet.uni.cloud.storage.S3Config
import wvlet.uni.http.HttpClientConfig
import wvlet.uni.json.JSON.*

/**
  * Turns the storage settings an Iceberg REST catalog sends (`config` keys or a
  * `storage-credentials` entry) into an object store. Vended credentials are fetched again through
  * `refresh` shortly before they expire.
  */
private[iceberg] object IcebergRestStorage:
  /** Vended credentials are fetched again this long before they expire, as for AWS profiles */
  val RefreshMarginMillis: Long = 5 * 60 * 1000L

  def storeFor(
      location: String,
      props: Map[String, String],
      http: HttpClientConfig,
      clock: () => Long,
      refresh: () => Map[String, String]
  ): Option[ObjectStore] =
    val scheme =
      location.indexOf("://") match
        case i if i > 0 =>
          location.substring(0, i).toLowerCase
        case _ =>
          ""
    scheme match
      case "s3" | "s3a" | "s3n" if hasS3Settings(props) =>
        Some(ObjectStore.s3(s3Config(props, http, clock, refresh)))
      case "gs" if props.contains(GcsToken) =>
        var c = GcsConfig().withHttpClient(http).withCredentials(VendedGcs(props, clock, refresh))
        props.get("gcs.service.host").foreach(h => c = c.withEndpoint(h))
        Some(ObjectStore.gcs(c))
      case _ =>
        None

  private[iceberg] def s3Config(
      props: Map[String, String],
      http: HttpClientConfig,
      clock: () => Long,
      refresh: () => Map[String, String]
  ): S3Config =
    var c = S3Config().withHttpClient(http)
    props.get("s3.region").orElse(props.get("client.region")).foreach(r => c = c.withRegion(r))
    props.get("s3.endpoint").foreach(e => c = c.withEndpoint(e))
    props.get("s3.path-style-access").foreach(p => c = c.withPathStyle(p.equalsIgnoreCase("true")))
    if awsOf(props).isDefined then
      c = c.withCredentials(VendedAws(props, clock, refresh))
    c

  private val GcsToken = "gcs.oauth2.token"

  private def hasS3Settings(props: Map[String, String]): Boolean = Seq(
    "s3.access-key-id",
    "s3.endpoint",
    "s3.region"
  ).exists(props.contains)

  def awsOf(props: Map[String, String]): Option[AwsCredentials] =
    for
      id     <- props.get("s3.access-key-id").filter(_.nonEmpty)
      secret <- props.get("s3.secret-access-key").filter(_.nonEmpty)
    yield AwsCredentials(
      id,
      secret,
      props.get("s3.session-token").filter(_.nonEmpty),
      props.get("s3.session-token-expires-at-ms").flatMap(_.toLongOption)
    )

  private def googleOf(props: Map[String, String]): Option[GoogleAccessToken] = props
    .get(GcsToken)
    .filter(_.nonEmpty)
    .map(t =>
      GoogleAccessToken(t, props.get("gcs.oauth2.token-expires-at").flatMap(_.toLongOption))
    )

  private def fresh(expiresAt: Option[Long], clock: () => Long): Boolean = expiresAt.forall(
    _ - RefreshMarginMillis > clock()
  )

  private def noCredentials(): Nothing =
    throw CloudException(
      CloudErrorCode.NoCredentials,
      "The Iceberg REST catalog vended no storage credentials when they were fetched again"
    )

  private final class VendedAws(
      initial: Map[String, String],
      clock: () => Long,
      refresh: () => Map[String, String]
  ) extends AwsCredentialsProvider:
    def name: String = "iceberg-vended"

    private var current: Option[AwsCredentials] = awsOf(initial)

    def credentials: Option[AwsCredentials] = synchronized {
      if !current.exists(c => fresh(c.expirationMillis, clock)) then
        current = Some(awsOf(refresh()).getOrElse(noCredentials()))
      current
    }

  private final class VendedGcs(
      initial: Map[String, String],
      clock: () => Long,
      refresh: () => Map[String, String]
  ) extends GoogleCredentialsProvider:
    def name: String = "iceberg-vended"

    private var current: Option[GoogleAccessToken] = googleOf(initial)

    def accessToken: Option[GoogleAccessToken] = synchronized {
      if !current.exists(t => fresh(t.expiresAtMillis, clock)) then
        current = Some(googleOf(refresh()).getOrElse(noCredentials()))
      current
    }

  def toLong(n: JSONNumber): Long =
    n match
      case JSONLong(v) =>
        v
      case JSONDouble(v) =>
        v.toLong

  /** String values of a JSON object; other values are written as JSON */
  def stringMap(o: JSONObject): Map[String, String] =
    o.v
      .collect {
        case (k, JSONString(s)) =>
          k -> s
        case (k, _: JSONNull) =>
          k -> ""
        case (k, v) =>
          k -> v.toJSON
      }
      .toMap

end IcebergRestStorage
