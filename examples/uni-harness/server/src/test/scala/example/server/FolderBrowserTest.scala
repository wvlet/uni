package example.server

import wvlet.uni.rx.Rx
import wvlet.uni.test.UniTest

import scala.concurrent.ExecutionContext.Implicits.global
import scala.scalajs.js

class FolderBrowserTest extends UniTest:
  private def module(name: String) = js.Dynamic.global.process.getBuiltinModule(s"node:${name}")

  test("list folders and links to folders, but no files or broken links") {
    val fs   = module("fs")
    val root = fs.mkdtempSync(s"${module("os").tmpdir()}/folders-").toString
    Seq("beta", "Alpha", ".hidden").foreach(n => fs.mkdirSync(s"${root}/${n}"))
    fs.writeFileSync(s"${root}/file.txt", "")
    fs.symlinkSync(s"${root}/beta", s"${root}/link", "junction")
    fs.symlinkSync(s"${root}/none", s"${root}/broken", "junction")
    Rx.future(FolderBrowser.list(s"${root}/beta/.."))
      .map { l =>
        l.folder shouldBe root
        l.names shouldBe Seq("Alpha", "beta", "link", ".hidden")
        l.error shouldBe None
      }
  }

  test("a missing folder gives a reason") {
    Rx.future(FolderBrowser.list("/no/such/folder")).map(_.error shouldBe Some("No such folder"))
  }

  test("~ is the home folder") {
    val home = HostShell.homeDir.get
    FolderBrowser.resolve("~") shouldBe home
    FolderBrowser.resolve("~/a/") shouldBe s"${home}/a"
    FolderBrowser.resolve("/a/b/..") shouldBe "/a"
    // A name may end with a space
    FolderBrowser.resolve("/a/b ") shouldBe "/a/b "
  }

end FolderBrowserTest
