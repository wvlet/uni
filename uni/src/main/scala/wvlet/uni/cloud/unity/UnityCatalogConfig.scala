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
package wvlet.uni.cloud.unity

import wvlet.uni.http.Http
import wvlet.uni.http.HttpClientConfig

/** How a [[UnityCatalog]] authenticates. `toString` never shows a token or secret. */
sealed trait UnityCatalogAuth

object UnityCatalogAuth:
  /** Unauthenticated requests, for a local open-source Unity Catalog server */
  case object Anonymous extends UnityCatalogAuth

  /** A fixed `Authorization: Bearer` token, such as a Databricks personal access token */
  case class Bearer(token: String) extends UnityCatalogAuth:
    override def toString: String = "Bearer(****)"

  /**
    * Databricks OAuth machine-to-machine: a service principal's client credentials, exchanged at
    * `tokenUri` (default `{uri}/oidc/v1/token`) for a token that is fetched again before it expires
    */
  case class OAuthM2M(
      clientId: String,
      clientSecret: String,
      tokenUri: Option[String] = None,
      scope: String = "all-apis"
  ) extends UnityCatalogAuth:
    override def toString: String = s"OAuthM2M(clientId=${clientId}, clientSecret=****)"

end UnityCatalogAuth

/**
  * Settings for a [[UnityCatalog]].
  *
  * @param uri
  *   the server, such as `https://dbc-1234.cloud.databricks.com` for a Databricks workspace or
  *   `http://localhost:8080` for open-source Unity Catalog. The API lives under
  *   `/api/2.1/unity-catalog`.
  * @param headers
  *   extra headers sent with every catalog request
  * @param pageSize
  *   `max_results` for listings; all pages are read either way
  * @param s3Region
  *   the region of the S3 buckets that tables are in. Vended AWS credentials carry no region, so
  *   without this Uni starts with the default chain (`AWS_REGION`, profiles) and changes to the
  *   region that S3 names when it's another one.
  * @param s3ConditionalWrites
  *   whether the S3-compatible storage that the catalog vends (MinIO, Ceph, and other gateways)
  *   refuses a put with `If-None-Match: *` when the object exists. Delta commits to such storage
  *   need it; AWS S3, GCS, and Azure need nothing.
  * @param icebergPath
  *   the path of the Iceberg REST endpoint under `/api/2.1/unity-catalog`: `iceberg-rest` on
  *   Databricks, `iceberg` on open-source Unity Catalog
  * @param httpClient
  *   the client for catalog requests and for the stores made from temporary credentials
  */
case class UnityCatalogConfig(
    uri: String = "",
    auth: UnityCatalogAuth = UnityCatalogAuth.Anonymous,
    headers: Map[String, String] = Map.empty,
    pageSize: Option[Int] = None,
    s3Region: Option[String] = None,
    s3ConditionalWrites: Boolean = false,
    icebergPath: String = "iceberg-rest",
    httpClient: HttpClientConfig = Http.client
):
  /** The server URI; a trailing `/api/2.1/unity-catalog` is dropped */
  def withUri(uri: String): UnityCatalogConfig = copy(uri =
    uri.stripSuffix("/").stripSuffix(UnityCatalog.ApiPath)
  )

  def withAuth(auth: UnityCatalogAuth): UnityCatalogConfig = copy(auth = auth)
  def noAuth: UnityCatalogConfig                           = withAuth(UnityCatalogAuth.Anonymous)

  /** A bearer token, such as a Databricks personal access token */
  def withToken(token: String): UnityCatalogConfig = withAuth(UnityCatalogAuth.Bearer(token))

  /** Databricks OAuth M2M with a service principal's client id and secret */
  def withOAuthM2M(clientId: String, clientSecret: String): UnityCatalogConfig = withAuth(
    UnityCatalogAuth.OAuthM2M(clientId, clientSecret)
  )

  /** The token endpoint for [[withOAuthM2M]], when it isn't `{uri}/oidc/v1/token` */
  def withOAuthTokenUri(uri: String): UnityCatalogConfig = updateOAuth(_.copy(tokenUri = Some(uri)))

  /** The scope for [[withOAuthM2M]], default `all-apis` */
  def withOAuthScope(scope: String): UnityCatalogConfig = updateOAuth(_.copy(scope = scope))

  def withHeader(name: String, value: String): UnityCatalogConfig = copy(headers =
    headers + (name -> value)
  )

  def withPageSize(size: Int): UnityCatalogConfig =
    require(size > 0, s"pageSize must be positive: ${size}")
    copy(pageSize = Some(size))

  def noPageSize: UnityCatalogConfig = copy(pageSize = None)

  def withS3Region(region: String): UnityCatalogConfig = copy(s3Region = Some(region))
  def noS3Region: UnityCatalogConfig                   = copy(s3Region = None)

  /** Declares that the vended S3-compatible storage honors `If-None-Match`, for Delta commits */
  def withS3ConditionalWrites(enabled: Boolean): UnityCatalogConfig = copy(s3ConditionalWrites =
    enabled
  )

  /** `iceberg` for open-source Unity Catalog; the default `iceberg-rest` is Databricks' path */
  def withIcebergPath(path: String): UnityCatalogConfig = copy(icebergPath =
    path.stripPrefix("/").stripSuffix("/")
  )

  def withHttpClient(config: HttpClientConfig): UnityCatalogConfig = copy(httpClient = config)

  private def updateOAuth(
      f: UnityCatalogAuth.OAuthM2M => UnityCatalogAuth.OAuthM2M
  ): UnityCatalogConfig =
    auth match
      case o: UnityCatalogAuth.OAuthM2M =>
        withAuth(f(o))
      case _ =>
        throw IllegalStateException("Call withOAuthM2M(clientId, clientSecret) first")

  override def toString: String = s"UnityCatalogConfig(uri=${uri}, auth=${auth})"

end UnityCatalogConfig
