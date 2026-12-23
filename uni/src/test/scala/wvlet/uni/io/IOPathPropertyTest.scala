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
package wvlet.uni.io

import wvlet.uni.test.UniTest
import wvlet.uni.test.check.Gen

class IOPathPropertyTest extends UniTest:

  private val name: Gen[String] = Gen.oneOf("a", "b", "c.txt", ".git")

  // Relative, absolute, on a drive, drive-relative, and on a UNC share
  private val prefix: Gen[String] = Gen.oneOf("", "/", "C:/", "C:", "\\\\server\\share\\")

  private def pathOf(segment: Gen[String]): Gen[IOPath] = prefix
    .zip(Gen.listOf(segment))
    .map((p, xs) => IOPath.parse(s"${p}${xs.mkString("/")}"))

  private val anyPath: Gen[IOPath] = pathOf(
    Gen.frequency(3 -> name, 1 -> Gen.const("."), 2 -> Gen.const(".."))
  )

  test("normalize leaves no step back, and normalizing again changes nothing") {
    forAll(anyPath) { p =>
      val n = p.normalize
      n.normalize shouldBe n
      n.isAbsolute shouldBe p.isAbsolute
      n.segments.contains(".") shouldBe false
      // `..` stays only at the start of a relative path
      val steps = n.segments.dropWhile(s => s == ".." || (!n.isAbsolute && s == "C:"))
      steps.contains("..") shouldBe false
    }
  }

  test("normalizing the parts first gives the same path") {
    forAll(anyPath, Gen.listOf(Gen.oneOf("a", "b", ".", ".."))) { (base, xs) =>
      val child = IOPath(xs, isAbsolute = false)
      base.normalize.resolve(child).normalize shouldBe base.resolve(child).normalize
    }
  }

  test("resolving a relative path against its base gives the path again") {
    val names = Gen.listOf(name)
    forAll(prefix, names, names) { (p, xs, ys) =>
      val path = IOPath.parse(s"${p}${xs.mkString("/")}")
      val base = IOPath.parse(s"${p}${ys.mkString("/")}")
      base.resolve(path.relativeTo(base)).normalize shouldBe path
    }
  }

  test("parsing a written path gives the same path") {
    forAll(anyPath) { p =>
      // `//server/share` reads as a UNC path only on Windows
      val written =
        if p.posixPath.startsWith("//") then
          p.posixPath.replace("/", "\\")
        else
          p.posixPath
      IOPath.parse(written) shouldBe p
    }
  }

end IOPathPropertyTest
