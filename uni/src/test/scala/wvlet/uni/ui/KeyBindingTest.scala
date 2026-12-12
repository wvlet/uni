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
package wvlet.uni.ui

import wvlet.uni.test.UniTest

class KeyBindingTest extends UniTest:

  test("Mod is Cmd on macOS and Ctrl elsewhere") {
    val b = KeyBinding.parse("Mod-Enter").strokes.head
    b.matches(KeyPress("Enter", meta = true), mac = true) shouldBe true
    b.matches(KeyPress("Enter", ctrl = true), mac = true) shouldBe false
    b.matches(KeyPress("Enter", ctrl = true), mac = false) shouldBe true
  }

  test("Ctrl stays Ctrl on macOS, and extra modifiers don't match") {
    val b = KeyBinding.parse("Ctrl-Enter").strokes.head
    b.matches(KeyPress("Enter", ctrl = true), mac = true) shouldBe true
    b.matches(KeyPress("Enter", ctrl = true, shift = true), mac = true) shouldBe false
  }

  test("letters match by physical key, so Alt or Shift variants still match") {
    val b = KeyBinding.parse("Alt-J").strokes.head
    b.matches(KeyPress("∆", "KeyJ", alt = true), mac = true) shouldBe true
  }

  test("a chord fires on its last stroke and swallows the first") {
    val m = KeyMatcher(
      Seq(
        KeyBinding.parse("Ctrl-J Ctrl-R") -> "run",
        KeyBinding.parse("Ctrl-J Ctrl-D") -> "describe"
      ),
      mac = true
    )
    m.press(KeyPress("j", "KeyJ", ctrl = true)) shouldBe Some(Left(()))
    m.inChord shouldBe true
    m.press(KeyPress("Control")) shouldBe None
    m.press(KeyPress("d", "KeyD", ctrl = true)) shouldBe Some(Right("describe"))
    m.inChord shouldBe false
    m.press(KeyPress("x", "KeyX")) shouldBe None
  }

  test("a broken chord is swallowed and resets") {
    val m = KeyMatcher(Seq(KeyBinding.parse("Ctrl-J Ctrl-R") -> 1), mac = false)
    m.press(KeyPress("j", "KeyJ", ctrl = true)) shouldBe Some(Left(()))
    m.press(KeyPress("x", "KeyX")) shouldBe Some(Left(()))
    m.press(KeyPress("x", "KeyX")) shouldBe None
  }

  test("aliases and the minus key parse") {
    KeyBinding.parse("Shift-Esc").strokes shouldBe Seq(KeyStroke("Escape", shift = true))
    KeyBinding.parse("Mod--").strokes shouldBe Seq(KeyStroke("-", mod = true))
  }

  test("chords that share a first key on this platform both work") {
    val m = KeyMatcher(
      Seq(
        KeyBinding.parse("Mod-K Mod-C")   -> "comment",
        KeyBinding.parse("Ctrl-K Ctrl-U") -> "upper"
      ),
      mac = false
    )
    m.press(KeyPress("k", "KeyK", ctrl = true)) shouldBe Some(Left(()))
    m.press(KeyPress("u", "KeyU", ctrl = true)) shouldBe Some(Right("upper"))
  }

  test("Cmd is the Meta key on every platform") {
    val b = KeyBinding.parse("Cmd-K").strokes.head
    b.matches(KeyPress("k", "KeyK", meta = true), mac = false) shouldBe true
    b.matches(KeyPress("k", "KeyK", ctrl = true), mac = false) shouldBe false
  }

end KeyBindingTest
