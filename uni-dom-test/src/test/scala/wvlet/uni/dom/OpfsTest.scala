package wvlet.uni.dom

import wvlet.uni.cloud.parquet.*
import wvlet.uni.io.*
import wvlet.uni.rx.Rx
import wvlet.uni.test.Assertions
import wvlet.uni.test.UniTest

import scala.collection.mutable.ListBuffer
import scala.scalajs.js

/** A list of test cases, so the same cases can run on the page and in a worker */
trait OpfsCaseList extends Assertions:
  private val cases = ListBuffer.empty[(String, () => Any)]
  private var count = 0

  def all: Seq[(String, () => Any)] = cases.toSeq

  protected def test(name: String)(body: => Any): Unit = cases += ((name, () => body))

  /** A fresh folder for each test, deleted afterwards */
  protected def withDir[A](body: String => Rx[A]): Rx[A] =
    count += 1
    val dir = s"uni-opfs-test-${js.Date.now().toLong}-${count}"
    body(dir).transformRx { r =>
      // Report the failure of the body, not that of the cleanup it may cause
      Opfs
        .deleteRecursively(dir)
        .transformRx { cleanup =>
          Rx.fromTry(r.flatMap(v => cleanup.map(_ => v)))
        }
    }

  protected def failure[A](rx: Rx[A]): Rx[Option[Throwable]] = rx.transform(_.failed.toOption)

end OpfsCaseList

/** Cases for pages and workers */
object OpfsCases extends OpfsCaseList:

  test("support OPFS in Chromium") {
    Opfs.isSupported shouldBe true
  }

  test("write, read, and append") {
    withDir { d =>
      for
        _ <- Opfs.writeString(s"${d}/a/b.txt", "hello")
        _ <- Opfs.appendString(s"${d}/a/b.txt", " 世界")
        s <- Opfs.readString(s"/${d}/a/b.txt")
        _ <- Opfs.writeString(s"${d}/a/b.txt", "x")
        t <- Opfs.readString(s"${d}/./a/c/../b.txt")
        _ <- Opfs.appendBytes(s"${d}/new", Array[Byte](-1, 2))
        b <- Opfs.readBytes(s"${d}/new")
      yield
        s shouldBe "hello 世界"
        t shouldBe "x"
        b.toSeq shouldBe Seq[Byte](-1, 2)
    }
  }

  test("run a write each time the Rx runs") {
    withDir { d =>
      val append = Opfs.appendString(s"${d}/f", "x")
      for
        before <- Opfs.exists(s"${d}/f")
        _      <- append
        _      <- append
        s      <- Opfs.readString(s"${d}/f")
      yield
        before shouldBe false
        s shouldBe "xx"
    }
  }

  test("read a range") {
    withDir { d =>
      val f = s"${d}/f"
      for
        _    <- Opfs.writeString(f, "0123456789")
        mid  <- Opfs.readRange(f, 2, 3)
        tail <- Opfs.readRange(f, 8, Long.MaxValue)
        past <- Opfs.readRange(f, 20, 1)
        bad  <- failure(Opfs.readRange(f, -1, 1))
      yield
        String(mid, "UTF-8") shouldBe "234"
        String(tail, "UTF-8") shouldBe "89"
        past.length shouldBe 0
        bad shouldMatch { case Some(_: IllegalArgumentException) =>
        }
    }
  }

  test("CreateNew keeps an existing file") {
    withDir { d =>
      val f = s"${d}/f"
      for
        _ <- Opfs.writeString(f, "a", WriteMode.CreateNew)
        e <- failure(Opfs.writeString(f, "b", WriteMode.CreateNew))
        s <- Opfs.readString(f)
      yield
        e shouldMatch { case Some(_: FileAlreadyExistsException) =>
        }
        s shouldBe "a"
    }
  }

  test("keep every concurrent append") {
    withDir { d =>
      for
        _ <- Rx.zip(
          Rx.zip(Opfs.appendString(s"${d}/f", "aa"), Opfs.appendString(s"${d}/x/../f", "bb")),
          Rx.zip(Opfs.appendString(s"${d}/f", "cc"), Opfs.appendString(s"${d}/f", "dd"))
        )
        s <- Opfs.readString(s"${d}/f")
      yield s.grouped(2).toSeq.sorted shouldBe Seq("aa", "bb", "cc", "dd")
    }
  }

  test("only one concurrent CreateNew succeeds") {
    withDir { d =>
      def create(s: String) = failure(Opfs.writeString(s"${d}/f", s, WriteMode.CreateNew))
      Rx.zip(create("a"), create("b"))
        .map { (a, b) =>
          Seq(a, b).count(_.isEmpty) shouldBe 1
        }
    }
  }

  private def withFailingWrites[A](body: => Rx[A]): Rx[A] =
    val proto    = js.Dynamic.global.FileSystemWritableFileStream.prototype
    val original = proto.write
    val fail: js.Function1[js.Any, js.Promise[Unit]] = _ => js.Promise.reject(js.Error("no space"))
    proto.write = fail
    body.transform { r =>
      proto.write = original
      r.get
    }

  test("a failed write keeps the old content, or leaves no file") {
    withDir { d =>
      for
        _    <- Opfs.writeString(s"${d}/old", "old")
        e    <- withFailingWrites(failure(Opfs.writeString(s"${d}/old", "new")))
        e2   <- withFailingWrites(failure(Opfs.writeString(s"${d}/new", "new")))
        old  <- Opfs.readString(s"${d}/old")
        made <- Opfs.exists(s"${d}/new")
        // The locks are released
        _    <- Opfs.writeString(s"${d}/old", "next")
        next <- Opfs.readString(s"${d}/old")
      yield
        e shouldMatch { case Some(_: IOOperationException) =>
        }
        e2 shouldMatch { case Some(_: IOOperationException) =>
        }
        e2.get.getSuppressed.toSeq shouldBe Seq.empty
        old shouldBe "old"
        made shouldBe false
        next shouldBe "next"
    }
  }

  /** Makes the next `times` removals fail as Chromium's do while a file is locked */
  private def withLockedRemovals[A](times: Int, error: String)(body: => Rx[A]): Rx[(A, Int)] =
    val proto    = js.Dynamic.global.FileSystemDirectoryHandle.prototype
    val original = proto.removeEntry
    var calls    = 0
    val remove: js.ThisFunction1[js.Dynamic, js.Any, js.Any] =
      (dir, name) =>
        calls += 1
        if calls <= times then
          js.Promise.reject(js.Dynamic.newInstance(js.Dynamic.global.DOMException)("locked", error))
        else
          original.call(dir, name)
    proto.removeEntry = remove
    body.transform { r =>
      proto.removeEntry = original
      (r.get, calls)
    }

  test("a failed first write waits for the lock of the file to remove it") {
    withDir { d =>
      for
        (e, calls) <-
          withLockedRemovals(3, "NoModificationAllowedError") {
            withFailingWrites(failure(Opfs.writeString(s"${d}/f", "new")))
          }
        made <- Opfs.exists(s"${d}/f")
        _    <- Opfs.writeString(s"${d}/f", "next", WriteMode.CreateNew)
      yield
        e shouldMatch { case Some(_: IOOperationException) =>
        }
        // The browser may refuse a removal itself as well
        (calls >= 4) shouldBe true
        made shouldBe false
    }
  }

  test("a failed first write reports a file that can't be removed") {
    withDir { d =>
      def failed(name: String, error: String) =
        withLockedRemovals(Int.MaxValue, error) {
          withFailingWrites(failure(Opfs.writeString(s"${d}/${name}", "new")))
        }
      for
        // First, as the second one takes long enough for the browser to unlock both files
        (other, once)   <- failed("b", "InvalidStateError")
        (locked, tries) <- failed("a", "NoModificationAllowedError")
      yield
        // The write's error is the one reported
        Seq(locked, other).foreach { e =>
          e.get.getMessage shouldContain "no space"
          e.get.getSuppressed.length shouldBe 1
        }
        tries shouldBe 11
        // Other errors aren't retried
        once shouldBe 1
    }
  }

  /** The names of all files in the folder, asked from the browser itself */
  private def rawNames(dir: String): Rx[Seq[String]] =
    val names = js
      .Dynamic
      .global
      .eval("""(async d => {
        const names = []
        const root = await navigator.storage.getDirectory()
        for await (const n of (await root.getDirectoryHandle(d)).keys()) names.push(n)
        return names.sort()
      })""")
      .apply(dir)
      .asInstanceOf[js.Promise[js.Array[String]]]
    Rx.future(names.toFuture)(using scala.scalajs.concurrent.JSExecutionContext.queue).map(_.toSeq)

  /** Runs `body` while a first write of the file waits for its last step, like a slow write */
  private def duringFirstWrite[A](path: String)(body: => Rx[A]): Rx[A] =
    val proto    = js.Dynamic.global.FileSystemFileHandle.prototype
    val original = proto.move
    val reached  = scala.concurrent.Promise[Unit]()
    var finish   = () => ()
    // Both arguments are needed, as in Safari
    val move: js.ThisFunction2[js.Dynamic, js.Any, js.Any, js.Any] =
      (handle, dir, name) =>
        js.Promise[Any] { (resolve, reject) =>
          finish = () => resolve(original.call(handle, dir, name).asInstanceOf[js.Thenable[Any]])
          reached.trySuccess(())
        }
    proto.move = move
    val write  = Opfs.writeString(path, "new")
    val during = Rx
      .future(reached.future)(using scala.scalajs.concurrent.JSExecutionContext.queue)
      .flatMap(_ => body)
      .transform { r =>
        proto.move = original
        finish()
        r.get
      }
    Rx.zip(write, during).map(_._2)

  test("list leaves out a file whose first write is in progress") {
    withDir { d =>
      val options = ListOptions().withRecursive(true).withIncludeHidden(true)
      for
        _             <- Opfs.writeString(s"${d}/old", "old")
        (raw, during) <-
          duringFirstWrite(s"${d}/f") {
            Rx.zip(rawNames(d), Opfs.list(d, options))
          }
        after <- Opfs.list(d, options)
        text  <- Opfs.readString(s"${d}/f")
        left  <- rawNames(d)
      yield
        raw shouldBe Seq(".f.uni-new", "old")
        during.map(_.fileName) shouldBe Seq("old")
        after.map(_.fileName) shouldBe Seq("f", "old")
        text shouldBe "new"
        left shouldBe Seq("f", "old")
    }
  }

  test("an interrupted first write leaves no file under the name") {
    withDir { d =>
      for
        // What closing the page leaves behind
        _     <- Opfs.writeString(s"${d}/s/.f.uni-new", "a longer partial content")
        made  <- Opfs.exists(s"${d}/s/f")
        _     <- Opfs.appendString(s"${d}/s/f", "x")
        text  <- Opfs.readString(s"${d}/s/f")
        _     <- Opfs.delete(s"${d}/s/f")
        _     <- Opfs.writeString(s"${d}/s/.g.uni-new", "partial")
        empty <- Opfs.delete(s"${d}/s")
        // A folder with such a name is the user's own
        _    <- Opfs.writeString(s"${d}/t/.x.uni-new/data", "x")
        full <- failure(Opfs.delete(s"${d}/t"))
      yield
        full.isDefined shouldBe true
        made shouldBe false
        text shouldBe "x"
        empty shouldBe true
    }
  }

  test("write files with long names") {
    withDir { d =>
      val name = "n" * 250
      for
        _    <- Opfs.writeString(s"${d}/${name}", "x")
        text <- Opfs.readString(s"${d}/${name}")
      yield text shouldBe "x"
    }
  }

  test("list and info") {
    withDir { d =>
      for
        _     <- Opfs.writeString(s"${d}/a.txt", "abc")
        _     <- Opfs.writeString(s"${d}/.hidden", "")
        _     <- Opfs.writeString(s"${d}/s/t/b.csv", "")
        flat  <- Opfs.list(d)
        all   <- Opfs.list(d, ListOptions().withRecursive(true).withIncludeHidden(true))
        two   <- Opfs.list(d, ListOptions().withRecursive(true).withMaxDepth(2))
        csv   <- Opfs.list(d, ListOptions().withRecursive(true).withExtensions("csv"))
        glob  <- Opfs.list(d, ListOptions().withGlob("*.txt"))
        none  <- Opfs.list(s"${d}/none")
        file  <- Opfs.info(s"${d}/a.txt")
        dir   <- Opfs.info(s"${d}/s")
        miss  <- Opfs.info(s"${d}/none")
        under <- Opfs.info(s"${d}/a.txt/x")
      yield
        def rel(xs: Seq[IOPath]) = xs.map(_.posixPath.stripPrefix(s"/${d}/"))
        rel(flat) shouldBe Seq("a.txt", "s")
        rel(all) shouldBe Seq(".hidden", "a.txt", "s", "s/t", "s/t/b.csv")
        rel(two) shouldBe Seq("a.txt", "s", "s/t")
        rel(csv) shouldBe Seq("s/t/b.csv")
        rel(glob) shouldBe Seq("a.txt")
        none shouldBe Seq.empty
        file.isFile shouldBe true
        file.size shouldBe 3L
        file.lastModified.isDefined shouldBe true
        dir.isDirectory shouldBe true
        miss.exists shouldBe false
        under.exists shouldBe false
    }
  }

  test("delete") {
    withDir { d =>
      for
        _    <- Opfs.writeString(s"${d}/s/f", "")
        full <- failure(Opfs.delete(s"${d}/s"))
        one  <- Opfs.delete(s"${d}/s/f")
        two  <- Opfs.delete(s"${d}/s/f")
        dir  <- Opfs.delete(s"${d}/s")
        _    <- Opfs.writeString(s"${d}/t/u/f", "")
        tree <- Opfs.deleteRecursively(s"${d}/t")
        miss <- Opfs.deleteRecursively(s"${d}/t")
        root <- failure(Opfs.deleteRecursively("/"))
        read <- failure(Opfs.readString(s"${d}/t/u/f"))
      yield
        full shouldMatch { case Some(_: IOOperationException) =>
        }
        (one, two, dir, tree, miss) shouldBe (true, false, true, true, false)
        root shouldMatch { case Some(_: IOOperationException) =>
        }
        read shouldMatch { case Some(_: NoSuchFileException) =>
        }
    }
  }

  test("a folder delete waits for writes in it") {
    withDir { d =>
      for
        _ <- Opfs.writeString(s"${d}/t/a", "a")
        r <- Rx.zip(
          failure(Opfs.writeBytes(s"${d}/t/b", Array.ofDim[Byte](4 * 1024 * 1024))),
          failure(Opfs.deleteRecursively(s"${d}/t"))
        )
      yield r shouldBe (None, None)
    }
  }

  test("reject paths outside the root, drives, and folders used as files") {
    withDir { d =>
      for
        up     <- failure(Opfs.readString("/../x"))
        drive  <- failure(Opfs.readString("C:\\x"))
        unc    <- failure(Opfs.readString("\\\\server\\share\\x"))
        _      <- Opfs.writeString(s"${d}/s/f", "")
        folder <- failure(Opfs.readString(s"${d}/s"))
        over   <- failure(Opfs.writeString(s"${d}/s", "x"))
        under  <- failure(Opfs.writeString(s"${d}/s/f/x", "x"))
      yield
        Seq(up, drive, unc).foreach(
          _ shouldMatch { case Some(_: IllegalArgumentException) =>
          }
        )
        Seq(folder, over, under).foreach(
          _ shouldMatch { case Some(_: IOOperationException) =>
          }
        )
    }
  }

  test("reads never see a write in progress") {
    withDir { d =>
      val rounds = (1 to 20).map { i =>
        val f     = s"${d}/f${i}"
        val bytes = Array.ofDim[Byte](1024 * 1024)
        Rx.zip(
          Seq[Rx[Any]](
            Opfs.writeBytes(f, bytes),
            Opfs.exists(f),
            Opfs.info(f).map(_.size),
            Opfs
              .readBytes(f)
              .map(_.length)
              .recover { case _: NoSuchFileException =>
                -1
              },
            Opfs
              .file(f)
              .map(_.size.toInt)
              .recover { case _: NoSuchFileException =>
                -1
              },
            Opfs.appendBytes(f, bytes),
            Opfs
              .readBytes(f)
              .map(_.length)
              .recover { case _: NoSuchFileException =>
                -1
              },
            Opfs
              .readRange(f, 0, 1)
              .map(_.length)
              .recover { case _: NoSuchFileException =>
                -1
              }
          )
        )
      }
      Rx.zip(rounds)
        .map { results =>
          results.foreach { r =>
            // 0 would be the empty file that a first write starts from
            Seq(r(2), r(3), r(4), r(6), r(7)).contains(0) shouldBe false
          }
        }
    }
  }

  test("list and info while a folder is deleted") {
    withDir { d =>
      val rounds = (1 to 10).map { i =>
        val dir = s"${d}/r${i}"
        for
          _ <- Opfs.writeString(s"${dir}/a/b/c", "x")
          _ <- Rx.zip(
            Seq[Rx[Any]](
              Opfs.deleteRecursively(s"${dir}/a"),
              Opfs.list(dir, ListOptions().withRecursive(true)),
              Opfs.info(s"${dir}/a/b/c"),
              Opfs.exists(s"${dir}/a/b/c")
            )
          )
        yield ()
      }
      Rx.zip(rounds).map(_.size shouldBe 10)
    }
  }

  // Parquet itself needs a bundler in browsers (it refers to Node.js built-ins), which this
  // project doesn't use, so this reads through the source alone
  test("read a byte source by slices, and fail once the file is rewritten") {
    withDir { d =>
      val path = s"${d}/f.parquet"
      for
        missing <- failure(BlobSource.ofOpfs(path))
        _       <- Opfs.writeString(path, "0123456789")
        source  <- BlobSource.ofOpfs(path)
        mid     <- source.readAsync(2, 3)
        tail    <- source.readTailAsync(4)
        _       <- Opfs.writeString(path, "rewritten!")
        stale   <- failure(source.readAsync(2, 3))
      yield
        missing shouldMatch { case Some(_: NoSuchFileException) =>
        }
        String(mid, "UTF-8") shouldBe "234"
        String(tail._1, "UTF-8") shouldBe "6789"
        tail._2 shouldBe 10L
        stale shouldMatch { case Some(_: ParquetException) =>
        }
    }
  }

end OpfsCases

/** Runs against the real origin private file system of headless Chromium */
class OpfsTest extends UniTest:
  OpfsCases
    .all
    .foreach { (name, body) =>
      test(name) {
        body()
      }
    }

  test("synchronous access needs a worker") {
    Opfs.isSyncSupported shouldBe false
    Opfs
      .openSync("uni-opfs-page")
      .transform(_.failed.toOption)
      .map {
        _ shouldMatch { case Some(_: UnsupportedOperationException) =>
        }
      }
  }

end OpfsTest
