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
package wvlet.uni.cloud.storage

import wvlet.uni.cloud.AwsCredentials
import wvlet.uni.cloud.AwsCredentialsProvider
import wvlet.uni.cloud.AzureCredentials
import wvlet.uni.cloud.AzureCredentialsProvider
import wvlet.uni.cloud.CloudErrorCode
import wvlet.uni.cloud.CloudException
import wvlet.uni.cloud.GoogleAccessToken
import wvlet.uni.cloud.GoogleCredentialsProvider
import wvlet.uni.http.HttpClientConfig

/** Short-lived storage credentials that a catalog vended for one table. `toString` hides them. */
private[uni] case class VendedCredentials(
    aws: Option[AwsCredentials] = None,
    gcs: Option[GoogleAccessToken] = None,
    azureSas: Option[VendedSas] = None
):
  def isEmpty: Boolean = aws.isEmpty && gcs.isEmpty && azureSas.isEmpty

  override def toString: String =
    val kinds = aws.map(_ => "aws") ++ gcs.map(_ => "gcs") ++ azureSas.map(_ => "azure-sas")
    s"VendedCredentials(${kinds.mkString(",")})"

/** An Azure SAS token and when it expires */
private[uni] case class VendedSas(token: String, expiresAtMillis: Option[Long] = None):
  override def toString: String = AzureCredentials.Sas(token).toString

/** Store settings that come with vended credentials or from the catalog */
private[uni] case class VendedStoreSettings(
    s3Region: Option[String] = None,
    s3Endpoint: Option[String] = None,
    s3PathStyle: Option[Boolean] = None,
    gcsEndpoint: Option[String] = None
)

/** A store for a table, and the table's location as that store reads it */
private[uni] case class VendedStore(store: ObjectStore, root: String)

/**
  * Object stores made from vended credentials, shared by the catalog clients (Iceberg REST, Unity
  * Catalog). The credentials are fetched again through `refresh` 5 minutes before they expire; a
  * refresh that returns none throws `NoCredentials` and never falls back to ambient credentials.
  */
private[uni] object VendedStorage:
  /** Vended credentials are fetched again this long before they expire, as for AWS profiles */
  val RefreshMarginMillis: Long = 5 * 60 * 1000L

  /**
    * A store for `location` (s3://, gs://, or an Azure abfss:// / wasbs:// location, read as
    * `az://` on the account's Blob endpoint), or None when nothing usable for its scheme was
    * vended. S3 also gets a store with the default credentials when settings such as an endpoint
    * are given.
    *
    * @param source
    *   who vended the credentials, for the provider name and errors, such as `Unity Catalog`
    */
  def open(
      location: String,
      settings: VendedStoreSettings,
      initial: VendedCredentials,
      refresh: () => VendedCredentials,
      http: HttpClientConfig,
      clock: () => Long,
      source: String
  ): Option[VendedStore] =
    schemeOf(location) match
      case "s3" | "s3a" | "s3n"
          if initial.aws.isDefined || settings.s3Endpoint.isDefined ||
            settings.s3Region.isDefined =>
        var c = S3Config().withHttpClient(http)
        settings.s3Region.foreach(r => c = c.withRegion(r))
        settings.s3Endpoint.foreach(e => c = c.withEndpoint(e))
        settings.s3PathStyle.foreach(p => c = c.withPathStyle(p))
        if initial.aws.isDefined then
          c = c.withCredentials(VendedAws(initial.aws, clock, refresh, source))
        Some(VendedStore(ObjectStore.s3(c), location))
      case "gs" if initial.gcs.isDefined =>
        var c = GcsConfig()
          .withHttpClient(http)
          .withCredentials(VendedGcs(initial.gcs, clock, refresh, source))
        settings.gcsEndpoint.foreach(e => c = c.withEndpoint(e))
        Some(VendedStore(ObjectStore.gcs(c), location))
      case "abfss" | "abfs" | "wasbs" | "wasb" if initial.azureSas.isDefined =>
        azureLocation(location).map { loc =>
          val c = AzureConfig()
            .withHttpClient(http)
            .withAccount(loc.account)
            .withEndpoint(loc.endpoint)
            .withCredentials(VendedAzure(initial.azureSas, clock, refresh, source))
          VendedStore(ObjectStore.azure(c), loc.root)
        }
      case _ =>
        None

  /** The lowercase scheme of a URI, or "" */
  def schemeOf(location: String): String =
    location.indexOf("://") match
      case i if i > 0 =>
        location.substring(0, i).toLowerCase
      case _ =>
        ""

  /**
    * An ADLS Gen2 or Blob location (`abfss://container@account.dfs.core.windows.net/path`) as Uni's
    * `az://container/path` on the account's Blob endpoint
    */
  case class AzureLocation(account: String, endpoint: String, root: String)

  private val AzurePattern = """(?i)(abfss?|wasbs?)://([^@/]+)@([^/?#]+)(/[^?#]*)?""".r

  def azureLocation(location: String): Option[AzureLocation] =
    location match
      case AzurePattern(scheme, container, host, path) =>
        val account = host.takeWhile(_ != '.')
        val secure  = scheme.toLowerCase.endsWith("s")
        val blob    = host.replaceFirst("(?i)\\.dfs\\.", ".blob.")
        Some(
          AzureLocation(
            account,
            s"${
                if secure then
                  "https"
                else
                  "http"
              }://${blob}",
            s"az://${container}${Option(path).getOrElse("")}"
          )
        )
      case _ =>
        None

  private def fresh(expiresAt: Option[Long], clock: () => Long): Boolean = expiresAt.forall(
    _ - RefreshMarginMillis > clock()
  )

  private def noCredentials(source: String): Nothing =
    throw CloudException(
      CloudErrorCode.NoCredentials,
      s"The ${source} vended no storage credentials when they were fetched again"
    )

  /** Holds the current vended value and fetches a new one when it is close to expiry */
  private final class Refreshing[A](
      initial: Option[A],
      expiresAt: A => Option[Long],
      pick: VendedCredentials => Option[A],
      clock: () => Long,
      refresh: () => VendedCredentials,
      source: String
  ):
    private var current: Option[A] = initial

    def get: Option[A] = synchronized {
      if !current.exists(c => fresh(expiresAt(c), clock)) then
        current = Some(pick(refresh()).getOrElse(noCredentials(source)))
      current
    }

  private final class VendedAws(
      initial: Option[AwsCredentials],
      clock: () => Long,
      refresh: () => VendedCredentials,
      source: String
  ) extends AwsCredentialsProvider:
    def name: String = s"${source.toLowerCase.replace(' ', '-')}-vended"
    private val r    = Refreshing(initial, _.expirationMillis, _.aws, clock, refresh, source)
    def credentials: Option[AwsCredentials] = r.get

  private final class VendedGcs(
      initial: Option[GoogleAccessToken],
      clock: () => Long,
      refresh: () => VendedCredentials,
      source: String
  ) extends GoogleCredentialsProvider:
    def name: String = s"${source.toLowerCase.replace(' ', '-')}-vended"
    private val r    = Refreshing(initial, _.expiresAtMillis, _.gcs, clock, refresh, source)
    def accessToken: Option[GoogleAccessToken] = r.get

  private final class VendedAzure(
      initial: Option[VendedSas],
      clock: () => Long,
      refresh: () => VendedCredentials,
      source: String
  ) extends AzureCredentialsProvider:
    def name: String = s"${source.toLowerCase.replace(' ', '-')}-vended"
    private val r    = Refreshing(initial, _.expiresAtMillis, _.azureSas, clock, refresh, source)
    def credentials: Option[AzureCredentials] = r.get.map(s => AzureCredentials.Sas(s.token))

end VendedStorage
