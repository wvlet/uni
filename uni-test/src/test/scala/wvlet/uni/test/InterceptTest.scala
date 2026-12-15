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
package wvlet.uni.test

class InterceptTest extends UniTest:
  private def failsWith(body: => Any): String =
    try
      body
      throw IllegalStateException("intercept passed")
    catch
      case e: AssertionFailure =>
        e.getMessage

  test("fail when nothing is thrown, also for a broad exception type") {
    failsWith(intercept[Exception](1 + 1)) shouldContain "no exception was thrown"
    failsWith(intercept[Throwable](1 + 1)) shouldContain "no exception was thrown"
    failsWith(intercept[IllegalStateException](1 + 1)) shouldContain "no exception was thrown"
  }

  test("return the exception of the expected type") {
    intercept[Exception](throw IllegalArgumentException("x")).getMessage shouldBe "x"
  }

  test("fail on an exception of another type") {
    failsWith(intercept[IllegalStateException](throw IllegalArgumentException("x"))) shouldContain
      "but got java.lang.IllegalArgumentException"
  }

  test("let an assertion failure in the body through") {
    failsWith(intercept[IllegalStateException](1 shouldBe 2)) shouldContain "Expected <2>"
  }

end InterceptTest
