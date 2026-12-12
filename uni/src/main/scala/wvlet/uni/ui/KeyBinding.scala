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

/**
  * A key press as a browser reports it in a `keydown` event
  *
  * @param key
  *   `KeyboardEvent.key`, such as `Enter`, `a`, or `/`
  * @param code
  *   `KeyboardEvent.code`, such as `KeyA`, which doesn't change with Alt or the keyboard layout
  */
case class KeyPress(
    key: String,
    code: String = "",
    meta: Boolean = false,
    ctrl: Boolean = false,
    shift: Boolean = false,
    alt: Boolean = false
)

/**
  * One key with modifiers, such as `Mod-Enter`. `Mod` is ⌘ on macOS and Ctrl elsewhere; `Ctrl` is
  * Ctrl on every platform.
  */
case class KeyStroke(
    key: String,
    mod: Boolean = false,
    ctrl: Boolean = false,
    shift: Boolean = false,
    alt: Boolean = false,
    meta: Boolean = false
):
  def matches(p: KeyPress, mac: Boolean): Boolean =
    val wantMeta = (mod && mac) || meta
    val wantCtrl = ctrl || (mod && !mac)
    p.meta == wantMeta && p.ctrl == wantCtrl && p.shift == shift && p.alt == alt && sameKey(p)

  private def sameKey(p: KeyPress): Boolean =
    if key.length == 1 && key.head.isLetter then
      p.code == s"Key${key.toUpperCase}" || p.key.equalsIgnoreCase(key)
    else if key.length == 1 && key.head.isDigit then
      p.code == s"Digit${key}" || p.key == key
    else
      p.key.equalsIgnoreCase(key)

/**
  * A key binding of one stroke, or a chord of strokes pressed one after another:
  *
  * {{{
  *   KeyBinding.parse("Mod-Enter")        // ⌘↵ on macOS, Ctrl+Enter elsewhere
  *   KeyBinding.parse("Shift-Mod-Enter")
  *   KeyBinding.parse("Ctrl-J Ctrl-R")    // Ctrl+J, then Ctrl+R
  * }}}
  *
  * Modifier names: `Mod`, `Ctrl`, `Shift`, `Alt`, and `Cmd` (the ⌘ or Meta key, on every platform).
  * Key names are `KeyboardEvent.key` values, with the aliases `Esc`, `Space`, `Up`, `Down`, `Left`,
  * `Right`.
  */
case class KeyBinding(strokes: Seq[KeyStroke]):
  require(strokes.nonEmpty, "A key binding needs a key")

object KeyBinding:
  private val aliases: Map[String, String] = Map(
    "esc"    -> "Escape",
    "space"  -> " ",
    "up"     -> "ArrowUp",
    "down"   -> "ArrowDown",
    "left"   -> "ArrowLeft",
    "right"  -> "ArrowRight",
    "del"    -> "Delete",
    "return" -> "Enter"
  )

  def parse(spec: String): KeyBinding = KeyBinding(spec.trim.split("\\s+").toSeq.map(parseStroke))

  private def parseStroke(s: String): KeyStroke =
    // The key itself may be '-', as in "Mod--"
    val (mods, key) =
      if s.endsWith("--") then
        (s.dropRight(2).split("-").toSeq.filter(_.nonEmpty), "-")
      else
        val parts = s.split("-").toSeq
        (parts.init, parts.last)
    require(key.nonEmpty, s"No key in '${s}'")
    var stroke = KeyStroke(aliases.getOrElse(key.toLowerCase, key))
    mods.foreach { m =>
      stroke =
        m.toLowerCase match
          case "mod" =>
            stroke.copy(mod = true)
          case "cmd" | "meta" =>
            stroke.copy(meta = true)
          case "ctrl" | "control" =>
            stroke.copy(ctrl = true)
          case "shift" =>
            stroke.copy(shift = true)
          case "alt" | "option" =>
            stroke.copy(alt = true)
          case other =>
            throw IllegalArgumentException(s"Unknown modifier '${other}' in '${s}'")
    }
    stroke

end KeyBinding

/**
  * Matches key presses against bindings, following chords across presses. Feed every `keydown` to
  * [[press]]; it returns what to do with the event.
  */
class KeyMatcher[A](bindings: Seq[(KeyBinding, A)], mac: Boolean):
  // The presses of a chord in progress
  private var pending: Seq[KeyPress] = Seq.empty

  /** True while the first strokes of a chord were pressed and the next is awaited */
  def inChord: Boolean = pending.nonEmpty

  def reset(): Unit = pending = Seq.empty

  /**
    * `Some(Right(a))` when the press completes the binding of `a`, `Some(Left(()))` when it starts
    * or continues a chord (the caller should swallow the key), or `None` when no binding uses it
    */
  def press(p: KeyPress): Option[Either[Unit, A]] =
    if isModifierOnly(p) then
      None
    else
      val presses    = pending :+ p
      val n          = presses.size
      val candidates = bindings.filter { (b, _) =>
        b.strokes.size >= n && presses.indices.forall(i => b.strokes(i).matches(presses(i), mac))
      }
      candidates.find(_._1.strokes.size == n) match
        case Some((_, a)) =>
          pending = Seq.empty
          Some(Right(a))
        case None if candidates.nonEmpty =>
          pending = presses
          Some(Left(()))
        case None =>
          val inChord = pending.nonEmpty
          pending = Seq.empty
          // A chord that broke off swallows its last key, as in VS Code
          if inChord then
            Some(Left(()))
          else
            None

  private def isModifierOnly(p: KeyPress): Boolean =
    p.key match
      case "Shift" | "Control" | "Alt" | "Meta" =>
        true
      case _ =>
        false

end KeyMatcher
