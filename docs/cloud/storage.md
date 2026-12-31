---
description: Read and write objects in AWS S3, S3-compatible stores (Cloudflare R2, MinIO), Google Cloud Storage, and Azure Blob Storage from Scala on the JVM, Scala.js, and Scala Native, with no AWS, Google, or Azure SDK. Covers credentials (including Google Application Default Credentials), ranged reads, listing, multipart and resumable uploads, presigned and signed URLs, and Parquet files in S3 and GCS.
---

# Object storage

`wvlet.uni.cloud.storage` reads and writes objects in [AWS S3](https://aws.amazon.com/s3/), in
services that speak the S3 API ([Cloudflare R2](https://developers.cloudflare.com/r2/) and
self-hosted servers such as [MinIO](https://min.io/) or the
[Versity S3 Gateway](https://github.com/versity/versitygw)), in
[Google Cloud Storage](#google-cloud-storage), and in [Azure Blob Storage](#azure-blob-storage).
It is part of the `uni` artifact and signs requests in pure Scala. The same code runs on the JVM,
Scala Native, and Scala.js, with no AWS, Google, or Azure SDK.

```scala
import wvlet.uni.cloud.storage.ObjectStore
import wvlet.uni.cloud.storage.ObjectUri

val store = ObjectStore.s3()

store.put("s3://my-bucket/hello.txt", "Hello".getBytes("UTF-8"))
val bytes: Array[Byte] = store.get("s3://my-bucket/hello.txt")
store.head("s3://my-bucket/hello.txt").map(_.size) // Some(5)
store.list("s3://my-bucket/logs/").foreach(o => println(o.uri))
store.delete("s3://my-bucket/hello.txt")
store.close()
```

Every method takes an `ObjectUri`, which `ObjectUri.parse` makes from an `s3://bucket/key`,
`gs://bucket/key`, or `az://container/key` string. The basic synchronous calls, such as `get(uri)`,
`put(uri, bytes)`, and `list(uri)`, also take the string itself. The S3, GCS, and Azure stores share the `ObjectStore` interface, so code written
against it works with any of them. `head` returns `None` for a missing object, and `delete`
succeeds. Reading a missing object raises `StorageException`, whose `code` is the store's error code, such as `NoSuchKey` or
`AccessDenied`. `e.isNotFound` checks for a missing object on every store. Credential failures
raise its parent, `wvlet.uni.cloud.CloudException`. Catch `CloudException` to handle both.

## Credentials and region

`ObjectStore.s3()` uses the first source that has credentials, in the order of the AWS Java SDK v2
default chain:

1. `AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY`, and `AWS_SESSION_TOKEN`
2. Web identity: `AWS_WEB_IDENTITY_TOKEN_FILE` and `AWS_ROLE_ARN`, as EKS IAM Roles for Service
   Accounts (IRSA) set them
3. The `AWS_PROFILE` profile, or `default`, in `~/.aws/credentials` or `~/.aws/config`
4. The ECS or EKS Pod Identity container endpoint (`AWS_CONTAINER_CREDENTIALS_*`)
5. The EC2 instance profile, through IMDSv2

A profile can get its credentials in several ways. Uni uses the first of these that the profile
sets:

| Profile settings | Source |
|------------------|--------|
| `role_arn` + `web_identity_token_file` | STS `AssumeRoleWithWebIdentity` |
| `sso_session` (or the legacy `sso_start_url` + `sso_region`), with `sso_account_id` and `sso_role_name` | IAM Identity Center: the token that `aws sso login` cached under `~/.aws/sso/cache` |
| `role_arn` + `source_profile` or `credential_source` (`Environment`, `Ec2InstanceMetadata`, `EcsContainer`) | STS `AssumeRole`, signed with the source's credentials |
| `credential_process` | The command's JSON output (JVM, Scala Native, and Node.js) |
| `aws_access_key_id` + `aws_secret_access_key` | Static keys |

Profiles with `mfa_serial` aren't supported, because Uni can't prompt for an MFA code. Pass
temporary credentials for those. Uni refreshes temporary credentials before they expire. When no
source has credentials, the `NoCredentials` error lists why each source failed.

The region comes from `AWS_REGION`, `AWS_DEFAULT_REGION`, or the profile's `region`, and defaults
to `us-east-1`. To set either one explicitly, use `S3Config`:

```scala
import wvlet.uni.cloud.storage.S3Config
import wvlet.uni.cloud.AwsCredentialsProvider

val tokyo = ObjectStore.s3(
  S3Config()
    .withRegion("ap-northeast-1")
    .withCredentials(AwsCredentialsProvider.profile("analytics"))
)

// A public bucket: send unsigned requests
val open = ObjectStore.s3(S3Config().withRegion("us-west-2").noCredentials)
```

A service that reads on behalf of its users can narrow a role to what one user may read. Pass a
session policy to `AwsCredentialsProvider.assumeRole`: the credentials allow only what both the role
and the policy do. Session tags identify the user in CloudTrail and in IAM policies, and need
`sts:TagSession` in the role's trust policy.

```scala
val policy =
  """{"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": "s3:GetObject",
    |"Resource": "arn:aws:s3:::my-bucket/sales/*"}]}""".stripMargin

val alice = AwsCredentialsProvider.assumeRole(
  source = AwsCredentialsProvider.default,
  roleArn = "arn:aws:iam::123456789012:role/reader",
  sessionName = "alice",
  sessionPolicy = Some(policy),
  sessionTags = Map("user" -> "alice")
)
```

A bucket in another region fails with the `WrongRegion` error code, and the message names the
bucket's region. With `S3Config().withDetectRegion(true)`, the store sends such a request again to
the bucket's region instead, and uses that region for the bucket from then on.

## S3-compatible stores

`S3Config` has presets for common services. They use path-style addressing
(`endpoint/bucket/key`) and the region that the service expects:

```scala
// Cloudflare R2: keys from an R2 API token
val r2 = ObjectStore.s3(S3Config.r2("<account-id>").withCredentials("<key-id>", "<secret>"))

// Google Cloud Storage through its S3 interoperability API, with HMAC keys
val gcsHmac = ObjectStore.s3(S3Config.gcs.withCredentials("<hmac-key-id>", "<hmac-secret>"))

// MinIO or another self-hosted server
val local = ObjectStore.s3(S3Config.minio("http://localhost:9000").withCredentials("admin", "secret"))
```

For any other service, set `withEndpoint(url)` and `withRegion(region)`. If the service doesn't
support `bucket.endpoint` host names, also set `withPathStyle(true)`.
`withConditionalWrites(true)` declares that the endpoint honors `If-None-Match` and `If-Match`, which
[Delta Lake](./delta#writing-a-table) and [Iceberg](./iceberg#writing-iceberg-tables) writes by path to a
custom endpoint require.

## Google Cloud Storage

`ObjectStore.gcs()` uses the Google Cloud Storage JSON API with OAuth 2.0 access tokens. It works
with the credentials that a Google Cloud project already has, so you don't need HMAC keys.

```scala
import wvlet.uni.cloud.storage.GcsConfig
import wvlet.uni.cloud.GoogleCredentialsProvider

val gcs = ObjectStore.gcs()

gcs.put("gs://my-bucket/hello.txt", "Hello".getBytes("UTF-8"))
val hello: Array[Byte] = gcs.get("gs://my-bucket/hello.txt")
gcs.list("gs://my-bucket/logs/").foreach(o => println(o.uri))
```

It finds credentials in [Application Default Credentials](https://cloud.google.com/docs/authentication/application-default-credentials)
order and uses the first source that exists:

1. The JSON file named by `GOOGLE_APPLICATION_CREDENTIALS`, usually a service-account key
2. The file that `gcloud auth application-default login` writes
3. The metadata server on Compute Engine, GKE, Cloud Run, and Cloud Functions

Workload identity federation (`external_account`) and `impersonated_service_account` credentials
aren't supported, and fail with the `InvalidCredentials` code. To pick credentials explicitly, use
`GcsConfig`:

```scala
val sa = ObjectStore.gcs(
  GcsConfig().withCredentials(
    GoogleCredentialsProvider.fromFile(
      "/secrets/key.json",
      scopes = Seq(GoogleCredentialsProvider.StorageReadOnly)
    )
  )
)

// A short-lived access token handed out by your server, for example in a browser
val withToken = ObjectStore.gcs(GcsConfig().withAccessToken("<access-token>"))

// A public bucket
val public = ObjectStore.gcs(GcsConfig().noCredentials)
```

The default scope is `devstorage.read_write`. For local tests, set `STORAGE_EMULATOR_HOST` to an
emulator such as [fake-gcs-server](https://github.com/fsouza/fake-gcs-server).

## Azure Blob Storage

`ObjectStore.azure()` reads and writes [Azure Blob Storage](https://learn.microsoft.com/azure/storage/blobs/)
with the same methods, addressed as `az://container/path/to/blob`. The storage account comes from
the store's `AzureConfig`:

```scala
import wvlet.uni.cloud.storage.AzureConfig

val azure = ObjectStore.azure(AzureConfig().withSharedKey("myaccount", "<account-key>"))

azure.put("az://my-container/hello.txt", "Hello".getBytes("UTF-8"))
val azureHello: Array[Byte] = azure.get("az://my-container/hello.txt")
azure.list("az://my-container/logs/").foreach(o => println(o.uri))
azure.close()
```

With no arguments, `ObjectStore.azure()` reads `AZURE_STORAGE_CONNECTION_STRING`. Otherwise it
takes the account from `AZURE_STORAGE_ACCOUNT` and uses the first credential source that answers,
in the order that Azure's SDKs use:

1. `AZURE_STORAGE_KEY` (Shared Key), or `AZURE_STORAGE_SAS_TOKEN`
2. A service principal's secret: `AZURE_TENANT_ID`, `AZURE_CLIENT_ID`, and `AZURE_CLIENT_SECRET`
3. Workload identity on AKS: `AZURE_FEDERATED_TOKEN_FILE` with `AZURE_TENANT_ID` and `AZURE_CLIENT_ID`
4. Managed identity: App Service and Functions, then the VM instance metadata service

Microsoft Entra ID tokens need a role such as *Storage Blob Data Contributor* on the account. Uni
doesn't read Azure CLI logins. Instead, pass a token from
`az account get-access-token --resource https://storage.azure.com/` with
`AzureCredentialsProvider.bearer(token)`.

```scala
import wvlet.uni.cloud.AzureCredentialsProvider

// A connection string from the Azure portal
val fromPortal = ObjectStore.azure(AzureConfig.fromConnectionString("<connection-string>"))

// A SAS token: requests carry it as is
val withSas = ObjectStore.azure(AzureConfig().withAccount("myaccount").withSasToken("<sas-token>"))

// A service principal
val app = ObjectStore.azure(
  AzureConfig()
    .withAccount("myaccount")
    .withCredentials(AzureCredentialsProvider.clientSecret("<tenant-id>", "<client-id>", "<secret>"))
)

// The Azurite emulator, with its well-known development account
val emulator = ObjectStore.azure(AzureConfig.azurite())
emulator.createContainer("my-container")
```

`newOutputStream` uploads blocks of 8 MiB. A blob holds at most 50,000 blocks, so for objects over
about 390 GiB, raise the block size with `withBlockSizeBytes`. `presign` returns a SAS URL. It needs
an account key or Entra ID credentials: a store with only a SAS token can't sign one. An
upload to a PUT URL must send the `x-ms-blob-type: BlockBlob` header. In browsers, use short-lived
SAS tokens from your server, and add a CORS rule to the storage account. Never put an account key
in a web page.

## Ranges and listings

`getRange(uri, offset, length)` reads part of an object with an HTTP Range request. A range that
runs past the end returns the bytes that exist.

```scala
val header: Array[Byte] = store.getRange("s3://my-bucket/data.bin", 0, 16)

// Every key under the prefix, following continuation tokens
val all = store.list("s3://my-bucket/logs/")

// One level: keys and "directories" (common prefixes) directly under the prefix
val top = store.list(ObjectUri.parse("s3://my-bucket/logs/"), recursive = false)
top.filter(_.isDirectory).foreach(d => println(d.uri))
```

## Creating an object only if absent

`putIfAbsent(uri, bytes)` creates the object only when nothing is stored at the key. It returns
`Some(version)` when this call created the object, and `None` when an object was already there.
Of several writers that race for the same key, at most one gets a version. Use it to commit a
version file, such as the `vN.metadata.json` of an
[Iceberg table](./iceberg#writing-iceberg-tables), or to take a lease.

```scala
val versionFile  = ObjectUri.parse("s3://my-bucket/table/metadata/v2.metadata.json")
val metadataJson = """{"format-version": 2}"""
if store.putIfAbsent(versionFile, metadataJson.getBytes("UTF-8")).isEmpty then
  println("another writer committed v2 first")
```

## Replacing an object only if unchanged

`putIfMatch(uri, bytes, version)` replaces the object only if it still has the version you read.
Two writers can't both win a read-modify-write. Use it to move a pointer to the current snapshot,
or to renew a lease held in one object.

- `ObjectInfo.version`, from `head` or `list`, is the token to pass back. Treat it as opaque.
- The call returns `Some(newVersion)` when it replaced the object. Pass that version to the next
  swap.
- The call returns `None` when the object changed or no longer exists. Read the object again and
  retry, or give up.
- Any other failure, such as a missing bucket or denied access, raises `StorageException`.

Call `head` before `get`. If another writer lands in between, the swap then fails instead of
committing changes made to stale bytes:

```scala
val pointer = ObjectUri.parse("s3://my-bucket/table/current.json")
store.put(pointer, "1".getBytes("UTF-8"))

def advance(): Option[String] =
  store.head(pointer).flatMap(_.version).flatMap { version =>
    val current = String(store.get(pointer), "UTF-8").toInt
    store.putIfMatch(pointer, (current + 1).toString.getBytes("UTF-8"), version)
  }

// Retry a lost race a few times
val committed = Iterator.continually(advance()).take(5).collectFirst { case Some(v) => v }
```

An S3 store configured with `S3Config.gcs` refuses `putIfMatch`. Use `ObjectStore.gcs()` for
`gs://` objects instead.

## Uploading large objects

`newOutputStream` uploads what you write to it with S3 multipart upload, in parts of 8 MiB
(`withPartSizeBytes`, at least 5 MiB). The object appears when the stream closes. If something goes
wrong, call `abort()` instead of `close()`, and the store discards the partial upload:

```scala
val out = store.newOutputStream("s3://my-bucket/big.bin")
try
  (0 until 100).foreach(i => out.write(Array.fill[Byte](1024 * 1024)(i.toByte)))
  out.close()
catch
  case e: Exception =>
    out.abort()
    throw e
```

On GCS, `newOutputStream` uses resumable uploads, and on Azure it uploads blocks.

## Presigned URLs

A presigned URL lets anyone who holds it send one kind of request to an object until it expires,
at most 7 days later. Use it to share a download, or to let a browser upload without keys:

```scala
import wvlet.uni.http.HttpMethod

val download: String = store.presign(ObjectUri.parse("s3://my-bucket/report.pdf"))
val upload: String = store.presign(
  ObjectUri.parse("s3://my-bucket/uploads/photo.jpg"),
  HttpMethod.PUT,
  expiresSeconds = 600
)
```

On GCS, `presign` makes a [V4 signed URL](https://cloud.google.com/storage/docs/access-control/signed-urls).
A service-account key signs it locally. With the metadata server's account, signing needs the
Service Account Token Creator role and the `cloud-platform` scope. User credentials from `gcloud`
can't sign URLs.

```scala
val shared: String = gcs.presign("gs://my-bucket/report.pdf")
```

## Caching immutable objects

Data files, index segments, and snapshots don't change once they are written, so a process can keep
what it has read. `ObjectStore.cached` wraps any store with a cache in memory, and works on every
platform. [A directory](#caching-in-a-directory) can hold more, on a local disk:

```scala
import wvlet.uni.cloud.storage.ObjectCacheConfig

// Objects that are replaced, so they must not be cached
val replaced = Seq("current.json", "version-hint.text", "_last_checkpoint")

val cachedStore = ObjectStore.cached(
  store,
  ObjectCacheConfig()
    .withMaxBytes(512L * 1024 * 1024)
    .withMaxEntryBytes(64L * 1024 * 1024)
    .withFilter(uri => !replaced.exists(uri.key.endsWith))
)
val segment: Array[Byte] = cachedStore.get("s3://my-bucket/segments/0001.seg") // one request
val sameBytes: Array[Byte] = cachedStore.get("s3://my-bucket/segments/0001.seg") // no request
val hits: Long = cachedStore.stats.hits
```

- `get`, `getRange`, and `head` answer from the cache. A range is cached as it was asked for, and is
  also read out of a cached whole object. A missing object is never cached.
- `withMaxBytes` limits the size (256 MiB by default). The least recently used entries are dropped
  first. `withMaxEntryBytes` keeps large reads out of the cache.
- `withFilter` chooses what to cache. Leave out every object that is replaced, such as a pointer to
  the current snapshot, because the cache doesn't notice changes made by other processes.
- Writing or deleting an object through the cached store drops it from the cache. `list` and
  `presign` always go to the underlying store.
- `stats` counts hits, misses, and evictions. Closing the cached store closes the underlying one.

The result is an `ObjectStore`, so [Parquet](./parquet) and table readers that take a store use the
cache too. For tables, leave out the files that each commit may replace, as above:
`version-hint.text` in Iceberg tables and `_last_checkpoint` in Delta tables. Otherwise a reader can
miss the commits of other processes.

### Caching in a directory

`withDirectory` keeps the objects in files instead of memory. Use it for data files that don't fit
in memory, and to start with a filled cache after a restart:

```scala
val onDisk = ObjectStore.cached(
  store,
  ObjectCacheConfig()
    .withDirectory("/var/cache/my-app/objects")
    .withMaxBytes(50L * 1024 * 1024 * 1024)
    .withFilter(uri => !replaced.exists(uri.key.endsWith))
)

// Small and recent objects in memory, the rest on disk. Each level needs the filter
val twoLevels = ObjectStore.cached(
  onDisk,
  ObjectCacheConfig().withFilter(uri => !replaced.exists(uri.key.endsWith))
)
```

- Give each cache a directory of its own. Two caches don't see each other's size limit, and the same
  URI can name different objects in two S3-compatible services.
- The cache creates the directory if it is missing, and on Linux and macOS makes it readable only by
  its owner. In an existing directory, it leaves files it didn't write alone.
- When the disk is full, or a file is gone or cut short, the object is read from the store instead.
- Closing the store keeps the files. `clear()` deletes them.
- It runs on the JVM, Scala Native, and Node.js.

## Async API and browsers

Each method except `newOutputStream` and `presign` has an `...Async` variant that returns an [Rx](../rx/) stream and works on every
platform, including browsers:

```scala
import wvlet.uni.rx.Rx

val text: Rx[String] = store
  .getAsync(ObjectUri.parse("s3://my-bucket/hello.txt"))
  .map(b => String(b, "UTF-8"))
```

Browsers have no environment variables, profile files, or instance metadata. Pass short-lived
credentials from your server, such as AWS STS credentials or a Google access token, or hand the
page presigned URLs. Never put long-lived access keys or service-account keys in a web page. The
bucket also needs a CORS rule that allows the page's origin.

## Parquet files in object storage

[Uni's Parquet reader](./parquet) reads Parquet files from S3, GCS, and Azure Blob with ranged
reads, and writes them through `newOutputStream`. See
[Reading and writing in S3, GCS, and Azure Blob](./parquet#reading-and-writing-in-s3-gcs-and-azure-blob).

## When to use another library

The [AWS SDK for Java](https://aws.amazon.com/sdk-for-java/) covers every S3 feature and every
credential source. It is a good choice for JVM applications that use S3 heavily or use other AWS
services. The [Google Cloud Storage client library for Java](https://cloud.google.com/java/docs/reference/google-cloud-storage/latest/overview)
does the same for GCS, including workload identity federation and parallel composite uploads. The
[Azure SDK for Java](https://learn.microsoft.com/azure/developer/java/sdk/) covers every Azure
Storage feature and every Entra ID credential type, including Azure CLI logins. Choose
`wvlet.uni.cloud.storage` for the common object operations on Scala.js or Scala Native, in
browsers, or with no dependencies beyond Uni.
