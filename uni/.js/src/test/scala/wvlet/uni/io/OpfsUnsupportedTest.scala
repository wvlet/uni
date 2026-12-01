package wvlet.uni.io

import wvlet.uni.rx.Rx
import wvlet.uni.test.UniTest

/** Node.js has no origin private file system. The tests against a real one are in uni-dom-test. */
class OpfsUnsupportedTest extends UniTest:

  test("fail without OPFS, naming what is missing") {
    Opfs.isSupported shouldBe false
    Opfs
      .readString("f")
      .transform(_.failed.toOption)
      .map { e =>
        e shouldMatch { case Some(_: UnsupportedOperationException) =>
        }
        e.get.getMessage shouldContain "navigator"
      }
  }

  test("constructing an operation does nothing") {
    Opfs.writeString("f", "x") shouldMatch { case _: Rx[?] =>
    }
  }

end OpfsUnsupportedTest
