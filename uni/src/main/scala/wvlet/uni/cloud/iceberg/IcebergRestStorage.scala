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
import wvlet.uni.cloud.CloudRest
import wvlet.uni.cloud.GoogleAccessToken
import wvlet.uni.cloud.storage.VendedCredentials
import wvlet.uni.cloud.storage.VendedSas
import wvlet.uni.cloud.storage.VendedStorage
import wvlet.uni.cloud.storage.VendedStore
import wvlet.uni.cloud.storage.VendedStoreSettings
import wvlet.uni.http.HttpClientConfig
import wvlet.uni.json.JSON.*

/**
  * Reads the storage settings an Iceberg REST catalog sends (`config` keys or a
  * `storage-credentials` entry) as vended credentials for [[VendedStorage]].
  */
private[iceberg] object IcebergRestStorage:
  val Source: String = "Iceberg REST catalog"

  /**
    * @param props
    *   the merged catalog and table settings
    * @param ownProps
    *   the settings the user gave in `IcebergRestConfig.properties`
    */
  def storeFor(
      location: String,
      props: Map[String, String],
      ownProps: Map[String, String],
      http: HttpClientConfig,
      clock: () => Long,
      refresh: () => Map[String, String]
  ): Option[VendedStore] =
    VendedStorage.schemeOf(location) match
      case "s3" | "s3a" | "s3n" if !hasS3Settings(props) =>
        None
      case _ =>
        VendedStorage.open(
          location,
          settingsOf(props, ownProps),
          credentialsOf(location, props),
          () => credentialsOf(location, refresh()),
          http,
          clock,
          Source,
          "iceberg-vended"
        )

  private[iceberg] def settingsOf(
      props: Map[String, String],
      ownProps: Map[String, String]
  ): VendedStoreSettings = VendedStoreSettings(
    s3Region = props.get("s3.region").orElse(props.get("client.region")),
    // Without vended keys the store signs with the user's own credentials, so it may only talk to
    // an endpoint the user chose: a catalog-sent endpoint could collect those signed requests
    s3Endpoint =
      if awsOf(props).isDefined then
        props.get("s3.endpoint")
      else
        ownProps.get("s3.endpoint")
    ,
    s3PathStyle = props.get("s3.path-style-access").map(_.equalsIgnoreCase("true")),
    gcsEndpoint = props.get("gcs.service.host")
  )

  /** Whether `props` hold storage credentials for `location`, rather than only settings */
  def hasCredentials(location: String, props: Map[String, String]): Boolean =
    !credentialsOf(location, props).isEmpty

  private def credentialsOf(location: String, props: Map[String, String]): VendedCredentials =
    VendedCredentials(awsOf(props), googleOf(props), azureOf(location, props))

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
    .get("gcs.oauth2.token")
    .filter(_.nonEmpty)
    .map(t =>
      GoogleAccessToken(t, props.get("gcs.oauth2.token-expires-at").flatMap(_.toLongOption))
    )

  /**
    * Iceberg's ADLS SAS keys, `adls.sas-token.<host>` (such as `acct.dfs.core.windows.net`) or
    * `adls.sas-token.<account>`, with `adls.sas-token-expires-at-ms.<same>`
    */
  private def azureOf(location: String, props: Map[String, String]): Option[VendedSas] =
    for
      loc <- VendedStorage.azureLocation(location)
      key <- Seq(loc.host, loc.account).find(k =>
        props.get(s"adls.sas-token.${k}").exists(_.nonEmpty)
      )
      token <- props.get(s"adls.sas-token.${key}")
    yield VendedSas(
      token,
      props.get(s"adls.sas-token-expires-at-ms.${key}").flatMap(_.toLongOption)
    )

  def toLong(n: JSONNumber): Long = CloudRest.toLong(n)

  /** String values of a JSON object; nulls are dropped and other values written as JSON */
  def stringMap(o: JSONObject): Map[String, String] = CloudRest.stringMap(o)

end IcebergRestStorage
