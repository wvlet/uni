package wvlet.uni.cloud.iceberg

import wvlet.uni.cloud.parquet.*
import wvlet.uni.cloud.storage.ObjectInfo
import wvlet.uni.cloud.storage.ObjectUri
import wvlet.uni.cloud.storage.StorageErrorCode
import wvlet.uni.cloud.storage.StorageException
import wvlet.uni.io.FileSystem
import wvlet.uni.io.FileSystemInit
import wvlet.uni.io.IOPath
import wvlet.uni.rx.Rx
import wvlet.uni.test.UniTest

import java.time.LocalDate

/** Reads a table whose version hint another writer is replacing */
class IcebergVersionHintTest extends UniTest with IcebergTableFixtures:
  FileSystemInit.init()

  private val bucketRoot = "s3://bucket/sales"
  private val hint       = s"${bucketRoot}/metadata/version-hint.text"
  private val append     = ParquetDatasetWriteOptions
    .default
    .withTableFormat(ParquetTableFormat.Iceberg)
    .withMode(ParquetWriteMode.Append)

  private def sale(id: Long) = Seq(IcebergSale(id, s"item${id}", LocalDate.of(2026, 11, 20), None))

  /** A store that runs `afterList` once after a listing, as when a writer commits right then */
  private class RacingStore extends MemoryObjectStore():
    var afterList: () => Unit = () => ()
    var lists                 = 0

    override def listAsync(uri: ObjectUri, recursive: Boolean): Rx[Seq[ObjectInfo]] = super
      .listAsync(uri, recursive)
      .map { listed =>
        lists += 1
        val race = afterList
        afterList = () => ()
        race()
        listed
      }

    override def getAsync(uri: ObjectUri): Rx[Array[Byte]] =
      if getObject(uri.toString).isEmpty then
        Rx.exception(StorageException(StorageErrorCode.NoSuchKey, s"No ${uri}", Some(404)))
      else
        super.getAsync(uri)

  private def idsAsync(store: MemoryObjectStore): Rx[Seq[Long]] = Parquet
    .datasetAsync(store, bucketRoot)
    .flatMap(_.readAllAsync[IcebergSale]())
    .map(_.map(_.id).sorted)

  /** A table at version 1, and a store with the same table at version 2 */
  private def twoVersions(): Rx[(RacingStore, MemoryObjectStore)] =
    val store = RacingStore()
    val later = MemoryObjectStore()
    Parquet
      .writeDatasetAsync(store, bucketRoot, sale(1), append)
      .flatMap { _ =>
        copy(store, later)
        Parquet.writeDatasetAsync(later, bucketRoot, sale(2), append)
      }
      .map { _ =>
        store.lists = 0
        store -> later
      }

  private def copy(from: MemoryObjectStore, to: MemoryObjectStore): Unit = from
    .keys(s"${bucketRoot}/")
    .foreach(k => to.putObject(k, from.getObject(k).get))

  test("read a version that is committed after the listing") {
    twoVersions().flatMap { (store, later) =>
      store.afterList = () => copy(later, store)
      idsAsync(store).map { ids =>
        ids shouldBe Seq(1L, 2L)
        store.lists shouldBe 2
      }
    }
  }

  test("list only once more when the hinted version doesn't exist") {
    twoVersions().flatMap { (store, _) =>
      store.putObject(hint, "7".getBytes)
      idsAsync(store)
        .map(_ => fail("the read should fail"))
        .recover { case e: ParquetException =>
          e.getMessage shouldContain "names version 7"
          store.lists shouldBe 2
        }
    }
  }

  test("read the newest listed version when the hint is deleted after the listing") {
    twoVersions().flatMap { (store, _) =>
      store.afterList = () => store.removeObject(hint)
      idsAsync(store).map(_ shouldBe Seq(1L))
    }
  }

  test("fail when the store refuses to read the hint") {
    val store =
      new MemoryObjectStore():
        override def getAsync(uri: ObjectUri): Rx[Array[Byte]] =
          if uri.toString == hint then
            Rx.exception(StorageException("AccessDenied", "denied", Some(403)))
          else
            super.getAsync(uri)
    Parquet
      .writeDatasetAsync(store, bucketRoot, sale(1), append)
      .flatMap(_ => idsAsync(store))
      .map(_ => fail("the read should fail"))
      .recover { case e: StorageException =>
        e.code shouldBe "AccessDenied"
      }
  }

  test("read the newest version when the hint is empty") {
    val root = newRoot()
    (1 to 3).foreach(i => Parquet.writeDataset(root, sale(i), append))
    FileSystem.writeString(IOPath.parse(s"${root}/metadata/version-hint.text"), "")
    ids(root) shouldBe Seq(1L, 2L, 3L)
    // The next commit writes the hint again, and leaves no temporary file
    Parquet.writeDataset(root, sale(4), append)
    newestVersion(root) shouldBe 4
    ParquetDataset
      .listLocal(IOPath.parse(root))
      .map(_.segments.last)
      .filter(_.endsWith(".tmp")) shouldBe Nil
  }

end IcebergVersionHintTest
