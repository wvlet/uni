package wvlet.uni.dom

import wvlet.uni.cloud.parquet.*
import wvlet.uni.io.*
import wvlet.uni.rx.OnNext
import wvlet.uni.rx.Rx
import wvlet.uni.rx.RxRunner

import scala.concurrent.ExecutionContext
import scala.concurrent.Promise
import scala.scalajs.js

/** Cases that need a dedicated worker */
object OpfsSyncCases extends OpfsCaseList:
  private given ExecutionContext = scala.scalajs.concurrent.JSExecutionContext.queue

  private def bytes(s: String): Array[Byte] = s.getBytes("UTF-8")
  private def text(b: Array[Byte]): String  = String(b, "UTF-8")

  private def sleep(millis: Int): Rx[Unit] =
    val p = Promise[Unit]()
    js.timers.setTimeout(millis.toDouble)(p.success(()))
    Rx.future(p.future)

  private def refused(e: Option[Throwable]): Unit =
    e shouldMatch { case Some(_: IOOperationException) =>
    }

  test("read and write synchronously") {
    Opfs.isSyncSupported shouldBe true
    withDir { d =>
      Opfs
        .openSync(s"${d}/a/f")
        .flatMap { f =>
          f.write(0, bytes("hello"))
          f.append(bytes(" world"))
          f.size shouldBe 11L
          text(f.read(6, 100)) shouldBe "world"
          f.read(50, 10).length shouldBe 0
          f.write(0, bytes("xxJy"), 2, 1)
          val buf = Array.fill[Byte](4)('.')
          f.readInto(0, buf, 1, 2) shouldBe 2
          text(buf) shouldBe ".Je."
          f.readInto(10, buf, 0, 4) shouldBe 1
          f.truncate(4)
          f.write(6, bytes("z"))
          f.flush()
          f.read(0, 10).toSeq shouldBe (bytes("Jell") ++ Array[Byte](0, 0) ++ bytes("z")).toSeq
          intercept[IllegalArgumentException](f.read(-1, 1))
          intercept[IllegalArgumentException](f.truncate(-1))
          intercept[IndexOutOfBoundsException](f.readInto(0, buf, 3, 2))
          intercept[IndexOutOfBoundsException](f.write(0, buf, 3, 2))
          f.closeAsync
        }
        .flatMap(_ => Opfs.readBytes(s"${d}/a/f"))
        .map(_.length shouldBe 7)
    }
  }

  test("a closed file fails, and closing twice is fine") {
    withDir { d =>
      for
        f <- Opfs.openSync(s"${d}/f")
        _ <- f.closeAsync
        _ <- f.closeAsync
      yield
        f.close()
        intercept[IOOperationException](f.size)
        intercept[IOOperationException](f.read(0, 1))
        intercept[IOOperationException](f.write(0, bytes("x")))
    }
  }

  test("open for reading only") {
    withDir { d =>
      for
        missing <- failure(Opfs.openSyncForRead(s"${d}/f"))
        made    <- Opfs.exists(s"${d}/f")
        _       <- Opfs.writeString(s"${d}/f", "abc")
        a       <- Opfs.openSyncForRead(s"${d}/f")
        b       <- Opfs.openSyncForRead(s"${d}/f")
        async   <- Opfs.readString(s"${d}/f")
        write   <- failure(Opfs.writeString(s"${d}/f", "x"))
        open    <- failure(Opfs.openSync(s"${d}/f"))
        _       <- a.closeAsync
        _       <- b.closeAsync
        _       <- Opfs.writeString(s"${d}/f", "next")
      yield
        missing shouldMatch { case Some(_: NoSuchFileException) =>
        }
        made shouldBe false
        async shouldBe "abc"
        refused(write)
        refused(open)
        intercept[IOOperationException](a.write(0, bytes("x")))
    }
  }

  test("a file open for reading rejects writes through it") {
    withDir { d =>
      for
        _ <- Opfs.writeString(s"${d}/f", "abc")
        f <- Opfs.openSyncForRead(s"${d}/f")
        _ =
          text(f.read(0, 3)) shouldBe "abc"
          intercept[IOOperationException](f.write(0, bytes("x")))
          intercept[IOOperationException](f.append(bytes("x")))
          intercept[IOOperationException](f.truncate(0))
          f.flush()
        _ <- f.closeAsync
        s <- Opfs.readString(s"${d}/f")
      yield s shouldBe "abc"
    }
  }

  test("while a file is open, other uses fail at once") {
    withDir { d =>
      val p = s"${d}/s/f"
      for
        f      <- Opfs.openSync(p)
        read   <- failure(Opfs.readBytes(p))
        range  <- failure(Opfs.readRange(p, 0, 1))
        file   <- failure(Opfs.file(p))
        write  <- failure(Opfs.writeString(p, "x"))
        append <- failure(Opfs.appendString(p, "x"))
        open   <- failure(Opfs.openSync(p))
        ro     <- failure(Opfs.openSyncForRead(p))
        delete <- failure(Opfs.delete(p))
        tree   <- failure(Opfs.deleteRecursively(s"${d}/s"))
        info   <- Opfs.info(p)
        exists <- Opfs.exists(p)
        list   <- Opfs.list(s"${d}/s")
        other  <- Opfs.writeString(s"${d}/s/g", "x").flatMap(_ => Opfs.readString(s"${d}/s/g"))
        _ = f.write(0, bytes("still open"))
        _ <- f.closeAsync
        s <- Opfs.readString(p)
      yield
        Seq(read, range, file, write, append, open, ro, delete, tree).foreach(refused)
        info.isFile shouldBe true
        exists shouldBe true
        list.map(_.fileName) shouldBe Seq("f")
        other shouldBe "x"
        s shouldBe "still open"
    }
  }

  test("hand a file over with closeAsync") {
    withDir { d =>
      (1 to 100).foldLeft(Rx.single(()): Rx[Unit]) { (prev, i) =>
        prev.flatMap { _ =>
          for
            f <- Opfs.openSync(s"${d}/f")
            _ = f.write(0, bytes(f"${i}%03d"))
            _ <- f.closeAsync
            s <- Opfs.readString(s"${d}/f")
          yield s shouldBe f"${i}%03d"
        }
      }
    }
  }

  test("cancelling an open releases the file") {
    withDir { d =>
      val delivered = js.Array[OpfsFile]()
      val run       =
        RxRunner.run(Opfs.openSync(s"${d}/f")) {
          case OnNext(f) =>
            delivered.push(f.asInstanceOf[OpfsFile])
          case _ =>
        }
      run.cancel
      for
        _ <- sleep(200)
        f <- Opfs.openSync(s"${d}/f")
        _ <- f.closeAsync
      yield delivered.length shouldBe 0
    }
  }

  test("opening waits for a write in progress") {
    withDir { d =>
      val data = Array.ofDim[Byte](8 * 1024 * 1024)
      for
        r <- Rx.zip(Opfs.writeBytes(s"${d}/f", data), Opfs.openSync(s"${d}/f"))
        size = r._2.size
        _ <- r._2.closeAsync
      yield size shouldBe data.length.toLong
    }
  }

  test("a failed open leaves no file, and releases the lock") {
    withDir { d =>
      val proto    = js.Dynamic.global.FileSystemFileHandle.prototype
      val original = proto.createSyncAccessHandle
      val fail: js.Function1[js.Any, js.Promise[Unit]] = _ => js.Promise.reject(js.Error("no"))
      proto.createSyncAccessHandle = fail
      for
        e <- failure(Opfs.openSync(s"${d}/f"))
        _ = proto.createSyncAccessHandle = original
        made <- Opfs.exists(s"${d}/f")
        f    <- Opfs.openSync(s"${d}/f")
        _    <- f.closeAsync
      yield
        refused(e)
        made shouldBe false
    }
  }

  test("opening a folder fails, and releases the lock") {
    withDir { d =>
      for
        _      <- Opfs.writeString(s"${d}/s/f", "x")
        root   <- failure(Opfs.openSync("/"))
        folder <- failure(Opfs.openSync(s"${d}/s"))
        ro     <- failure(Opfs.openSyncForRead(s"${d}/s"))
        again  <- failure(Opfs.openSync("/"))
        read   <- failure(Opfs.readBytes("/"))
      yield Seq(root, folder, ro, again, read).foreach { e =>
        refused(e)
        e.get.getMessage.contains("synchronous access") shouldBe false
      }
    }
  }

  test("handles with asynchronous methods are unsupported") {
    withDir { d =>
      val proto    = js.Dynamic.global.FileSystemSyncAccessHandle.prototype
      val original = proto.getSize
      val async: js.Function0[js.Promise[Int]] = () => js.Promise.resolve[Int](0)
      for
        _ <- Opfs.writeString(s"${d}/f", "x")
        _ = proto.getSize = async
        e <- failure(Opfs.openSync(s"${d}/f"))
        _ = proto.getSize = original
        s <- Opfs.readString(s"${d}/f")
      yield
        e shouldMatch { case Some(_: UnsupportedOperationException) =>
        }
        s shouldBe "x"
    }
  }

  test("without createWritable, everything but async writes works") {
    withDir { d =>
      val proto    = js.Dynamic.global.FileSystemFileHandle.prototype
      val original = proto.createWritable
      proto.createWritable = js.undefined
      val checks =
        for
          f <- Opfs.openSync(s"${d}/f")
          _ = f.write(0, bytes("abc"))
          _     <- f.closeAsync
          write <- failure(Opfs.writeString(s"${d}/f", "x"))
          s     <- Opfs.readString(s"${d}/f")
          list  <- Opfs.list(d)
          gone  <- Opfs.delete(s"${d}/f")
        yield (write, s, list.size, gone, Opfs.isSupported, Opfs.isSyncSupported)
      checks
        .transform { r =>
          proto.createWritable = original
          r.get
        }
        .map { (write, s, size, gone, supported, sync) =>
          write shouldMatch { case Some(_: UnsupportedOperationException) =>
          }
          (s, size, gone, supported, sync) shouldBe ("abc", 1, true, false, true)
        }
    }
  }

  test("read a byte source synchronously") {
    withDir { d =>
      for
        missing <- failure(BlobSource.ofOpfsSync(s"${d}/f"))
        _       <- Opfs.writeString(s"${d}/f", "0123456789")
        source  <- BlobSource.ofOpfsSync(s"${d}/f")
        busy    <- failure(Opfs.writeString(s"${d}/f", "x"))
        _ =
          source.size shouldBe 10L
          text(source.read(2, 3)) shouldBe "234"
          text(source.readTail(4)._1) shouldBe "6789"
          intercept[ParquetException](source.read(8, 3))
          source.close()
          intercept[ParquetException](source.read(0, 1))
        _ <- sleep(50)
        _ <- Opfs.writeString(s"${d}/f", "next")
      yield
        missing shouldMatch { case Some(_: NoSuchFileException) =>
        }
        refused(busy)
    }
  }

end OpfsSyncCases
