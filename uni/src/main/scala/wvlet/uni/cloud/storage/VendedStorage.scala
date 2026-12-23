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

/**
  * Store settings that come with vended credentials or from the catalog. An S3 store without vended
  * keys signs with ambient credentials, so its `s3Endpoint` must be one the user chose.
  */
private[uni] case class VendedStoreSettings(
    s3Region: Option[String] = None,
    s3Endpoint: Option[String] = None,
    s3PathStyle: Option[Boolean] = None,
    s3ConditionalWrites: Boolean = false,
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
    *   who vended the credentials, for errors, such as `Unity Catalog`
    * @param providerName
    *   the name of the credential providers, such as `unity-catalog-vended`
    */
  def open(
      location: String,
      settings: VendedStoreSettings,
      initial: VendedCredentials,
      refresh: () => VendedCredentials,
      http: HttpClientConfig,
      clock: () => Long,
      source: String,
      providerName: String
  ): Option[VendedStore] =
    val vended = Vended(clock, refresh, source, providerName)
    schemeOf(location) match
      case "s3" | "s3a" | "s3n"
          if initial.aws.isDefined || settings.s3Endpoint.isDefined ||
            settings.s3Region.isDefined =>
        var c = S3Config().withHttpClient(http)
        settings.s3Region.foreach(r => c = c.withRegion(r))
        settings.s3Endpoint.foreach(e => c = c.withEndpoint(e))
        settings.s3PathStyle.foreach(p => c = c.withPathStyle(p))
        // Catalogs don't say which region the bucket of vended keys is in
        c = c.withDetectRegion(settings.s3Region.isEmpty)
        c = c.withConditionalWrites(settings.s3ConditionalWrites)
        if initial.aws.isDefined then
          c = c.withCredentials(VendedAws(initial.aws, vended))
        Some(VendedStore(ObjectStore.s3(c), location))
      case "gs" if initial.gcs.isDefined =>
        var c = GcsConfig().withHttpClient(http).withCredentials(VendedGcs(initial.gcs, vended))
        settings.gcsEndpoint.foreach(e => c = c.withEndpoint(e))
        Some(VendedStore(ObjectStore.gcs(c), location))
      case "abfss" | "abfs" | "wasbs" | "wasb" if initial.azureSas.isDefined =>
        azureLocation(location).map { loc =>
          val c = AzureConfig()
            .withHttpClient(http)
            .withAccount(loc.account)
            .withEndpoint(loc.endpoint)
            .withCredentials(VendedAzure(initial.azureSas, vended))
          VendedStore(ObjectStore.azure(c), loc.root)
        }
      case _ =>
        None

  end open

  /** The lowercase scheme of a URI, or "" */
  def schemeOf(location: String): String =
    location.indexOf("://") match
      case i if i > 0 =>
        location.substring(0, i).toLowerCase
      case _ =>
        ""

  /**
    * An ADLS Gen2 or Blob location (`abfss://container@account.dfs.core.windows.net/path`) as Uni's
    * `az://container/path` on the account's Blob endpoint. The endpoint is always HTTPS, since the
    * vended SAS goes in every request.
    */
  case class AzureLocation(account: String, host: String, endpoint: String, root: String)

  private val AzurePattern = """(?i)(abfss?|wasbs?)://([^@/]+)@([^/?#]+)(/[^?#]*)?""".r

  def azureLocation(location: String): Option[AzureLocation] =
    location match
      case AzurePattern(_, container, host, path) =>
        Some(
          AzureLocation(
            host.takeWhile(_ != '.'),
            host,
            s"https://${host.replaceFirst("(?i)\\.dfs\\.", ".blob.")}",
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

  /** Where refreshed credentials come from, shared by one store's providers */
  private case class Vended(
      clock: () => Long,
      refresh: () => VendedCredentials,
      source: String,
      providerName: String
  ):
    /** The current value, fetched again when it is close to expiry */
    def refreshing[A](
        initial: Option[A],
        expiresAt: A => Option[Long],
        pick: VendedCredentials => Option[A]
    ): () => Option[A] =
      var current = initial
      () =>
        synchronized {
          if !current.exists(c => fresh(expiresAt(c), clock)) then
            current = Some(pick(refresh()).getOrElse(noCredentials(source)))
          current
        }

  private final class VendedAws(initial: Option[AwsCredentials], v: Vended)
      extends AwsCredentialsProvider:
    def name: String                        = v.providerName
    private val get                         = v.refreshing(initial, _.expirationMillis, _.aws)
    def credentials: Option[AwsCredentials] = get()

  private final class VendedGcs(initial: Option[GoogleAccessToken], v: Vended)
      extends GoogleCredentialsProvider:
    def name: String                           = v.providerName
    private val get                            = v.refreshing(initial, _.expiresAtMillis, _.gcs)
    def accessToken: Option[GoogleAccessToken] = get()

  private final class VendedAzure(initial: Option[VendedSas], v: Vended)
      extends AzureCredentialsProvider:
    def name: String                          = v.providerName
    private val get                           = v.refreshing(initial, _.expiresAtMillis, _.azureSas)
    def credentials: Option[AzureCredentials] = get().map(s => AzureCredentials.Sas(s.token))

end VendedStorage
