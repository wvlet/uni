package wvlet.uni.cloud.parquet

import wvlet.uni.test.UniTest

class VariantStackTest extends UniTest:
  import VariantTest.*

  test("toString of the deepest object needs little stack") {
    val value = decodeFirst(bytes(1, 1, 0, 1, 'a') -> nestedObjects(Variant.MaxDepth))
    val names = "a -> Map(" * (Variant.MaxDepth - 1)
    // Scala's own maps need 0.8 MB here, and 1.4 MB before the JIT compiles them
    var result: Either[Throwable, String] = Right("")
    val thread                            = Thread(
      null,
      () =>
        result =
          try
            Right(value.toString)
          catch
            case e: StackOverflowError =>
              Left(e)
      ,
      "small-stack",
      256 * 1024
    )
    thread.start()
    thread.join()
    result shouldBe Right(s"Map(${names}a -> null${")" * Variant.MaxDepth}")
  }

end VariantStackTest
