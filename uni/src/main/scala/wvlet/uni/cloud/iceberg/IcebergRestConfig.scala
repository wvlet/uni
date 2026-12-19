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

import wvlet.uni.cloud.AwsCredentialsProvider
import wvlet.uni.http.Http
import wvlet.uni.http.HttpClientConfig

/** How an [[IcebergRestCatalog]] authenticates. `toString` never shows a token or secret. */
sealed trait IcebergRestAuth

object IcebergRestAuth:
  /** Unauthenticated requests, for a local catalog */
  case object Anonymous extends IcebergRestAuth

  /** A fixed `Authorization: Bearer` token */
  case class Bearer(token: String) extends IcebergRestAuth:
    override def toString: String = "Bearer(****)"

  /**
    * The OAuth2 client-credentials grant. The token comes from `serverUri`, else the catalog's
    * `oauth2-server-uri` property, else `{uri}/v1/oauth/tokens`.
    */
  case class OAuth2(
      clientId: String,
      clientSecret: String,
      serverUri: Option[String] = None,
      scope: String = "catalog"
  ) extends IcebergRestAuth:
    override def toString: String = s"OAuth2(clientId=${clientId}, clientSecret=****)"

  /** AWS Signature Version 4, for AWS Glue (`glue`) and S3 Tables (`s3tables`) */
  case class SigV4(region: String, service: String, credentials: AwsCredentialsProvider)
      extends IcebergRestAuth:
    override def toString: String =
      s"SigV4(region=${region}, service=${service}, credentials=${credentials.name})"

end IcebergRestAuth

/**
  * Settings for an [[IcebergRestCatalog]].
  *
  * @param uri
  *   the catalog's base URI, before `/v1`, such as `https://glue.us-east-1.amazonaws.com/iceberg`
  * @param warehouse
  *   the warehouse to ask `/v1/config` for (an AWS account id for Glue, a table bucket ARN for S3
  *   Tables, a catalog name for Polaris and Unity Catalog)
  * @param properties
  *   client properties: the server's `defaults` are overridden by these, and these by its
  *   `overrides`
  * @param headers
  *   extra headers sent with every catalog request
  * @param vendedCredentials
  *   ask the catalog for short-lived storage credentials (`X-Iceberg-Access-Delegation:
  *   vended-credentials`) and read tables with them
  * @param vendedWritesOnly
  *   refuse a write when the catalog vends no credentials for the table, instead of writing with
  *   the scheme's default store (the user's own credentials). Reads are unchanged.
  * @param pageSize
  *   the page size for listings; all pages are read either way
  * @param httpClient
  *   the client for catalog requests and for the stores made from vended credentials
  */
case class IcebergRestConfig(
    uri: String = "",
    warehouse: Option[String] = None,
    auth: IcebergRestAuth = IcebergRestAuth.Anonymous,
    properties: Map[String, String] = Map.empty,
    headers: Map[String, String] = Map.empty,
    vendedCredentials: Boolean = false,
    vendedWritesOnly: Boolean = false,
    pageSize: Option[Int] = None,
    httpClient: HttpClientConfig = Http.client
):
  def withUri(uri: String): IcebergRestConfig             = copy(uri = uri.stripSuffix("/"))
  def withWarehouse(warehouse: String): IcebergRestConfig = copy(warehouse = Some(warehouse))
  def noWarehouse: IcebergRestConfig                      = copy(warehouse = None)

  def withAuth(auth: IcebergRestAuth): IcebergRestConfig = copy(auth = auth)
  def noAuth: IcebergRestConfig                          = withAuth(IcebergRestAuth.Anonymous)

  def withBearerToken(token: String): IcebergRestConfig = withAuth(IcebergRestAuth.Bearer(token))

  /** OAuth2 client credentials, as Polaris and Snowflake Open Catalog use */
  def withOAuth2(clientId: String, clientSecret: String): IcebergRestConfig = withAuth(
    IcebergRestAuth.OAuth2(clientId, clientSecret)
  )

  /** The token endpoint for [[withOAuth2]] */
  def withOAuth2ServerUri(uri: String): IcebergRestConfig = updateOAuth2(
    _.copy(serverUri = Some(uri))
  )

  /** The scope for [[withOAuth2]], such as `PRINCIPAL_ROLE:ALL` for Polaris */
  def withOAuth2Scope(scope: String): IcebergRestConfig = updateOAuth2(_.copy(scope = scope))

  /** SigV4 with the default AWS credential chain */
  def withSigV4(region: String, service: String = "glue"): IcebergRestConfig = withSigV4(
    region,
    service,
    AwsCredentialsProvider.default
  )

  def withSigV4(
      region: String,
      service: String,
      credentials: AwsCredentialsProvider
  ): IcebergRestConfig = withAuth(IcebergRestAuth.SigV4(region, service, credentials))

  def withProperty(key: String, value: String): IcebergRestConfig = copy(properties =
    properties + (key -> value)
  )

  def withProperties(props: Map[String, String]): IcebergRestConfig = copy(properties =
    properties ++ props
  )

  def withHeader(name: String, value: String): IcebergRestConfig = copy(headers =
    headers + (name -> value)
  )

  def withVendedCredentials: IcebergRestConfig = copy(vendedCredentials = true)
  def noVendedCredentials: IcebergRestConfig   = copy(vendedCredentials = false)

  def withVendedWritesOnly: IcebergRestConfig = copy(vendedWritesOnly = true)
  def noVendedWritesOnly: IcebergRestConfig   = copy(vendedWritesOnly = false)

  def withPageSize(size: Int): IcebergRestConfig =
    require(size > 0, s"pageSize must be positive: ${size}")
    copy(pageSize = Some(size))

  def noPageSize: IcebergRestConfig = copy(pageSize = None)

  def withHttpClient(config: HttpClientConfig): IcebergRestConfig = copy(httpClient = config)

  private def updateOAuth2(f: IcebergRestAuth.OAuth2 => IcebergRestAuth.OAuth2): IcebergRestConfig =
    auth match
      case o: IcebergRestAuth.OAuth2 =>
        withAuth(f(o))
      case _ =>
        throw IllegalStateException("Call withOAuth2(clientId, clientSecret) first")

  override def toString: String =
    s"IcebergRestConfig(uri=${uri}, warehouse=${warehouse.getOrElse("-")}, auth=${auth}, " +
      s"vendedCredentials=${vendedCredentials})"

end IcebergRestConfig
