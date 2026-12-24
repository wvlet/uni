package wvlet.uni.cloud.parquet

import wvlet.uni.test.UniTest
import wvlet.uni.util.CollisionSafeMapTest

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import java.io.ObjectStreamClass

class VariantObjectTest extends UniTest:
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

  test("serialize an object whose names share a hash code") {
    // Takes over 10 seconds when each pair of names is compared
    val value = decodeFirst(nullFields((0 until 30000).map(CollisionSafeMapTest.colliding)))
    val out   = ByteArrayOutputStream()
    ObjectOutputStream(out).writeObject(value)
    // Under sbt, the default loader doesn't see the classes of this project
    val in =
      new ObjectInputStream(ByteArrayInputStream(out.toByteArray)):
        override def resolveClass(c: ObjectStreamClass): Class[?] = Class.forName(
          c.getName,
          false,
          classOf[VariantObject[?]].getClassLoader
        )
    (in.readObject() == value) shouldBe true
  }

end VariantObjectTest
