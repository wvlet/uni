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
package wvlet.uni.text.syntax

import wvlet.uni.log.Platform

import java.util.regex.Matcher
import java.util.regex.Pattern
import scala.collection.mutable.ArrayBuffer

/**
  * What a matched rule does to the state stack
  */
enum StateChange:
  case Stay
  case Push(state: String)
  case Pop
  case Switch(state: String)

/**
  * A regular expression that colors the text it matches at the current position. `classify` maps
  * the matched text to a kind, so one rule can tell keywords from identifiers.
  */
case class SyntaxRule(
    pattern: String,
    classify: String => TokenKind,
    change: StateChange,
    groupKinds: Seq[TokenKind] = Seq.empty,
    lookAhead: Boolean = false
):
  private[syntax] val compiled: Pattern = SyntaxRule.compile(pattern)

  /** Enter `state` after the match; [[pop]] returns to the current state */
  def push(state: String): SyntaxRule = copy(change = StateChange.Push(state))

  /** Return to the state that pushed the current one */
  def pop: SyntaxRule = copy(change = StateChange.Pop)

  /**
    * Change the state without taking the matched text, so the rules of the new state color it. Use
    * it with [[push]], [[pop]], or [[switchTo]] where the meaning of a word depends on what follows
    * it on the line.
    */
  def ahead: SyntaxRule = copy(lookAhead = true)

  /** Replace the current state with `state` */
  def switchTo(state: String): SyntaxRule = copy(change = StateChange.Switch(state))

object SyntaxRule:
  private val leadingFlags = "\\(\\?[A-Za-z-]+\\)".r

  // `Matcher.lookingAt` of Scala.js searches the rest of the line when a rule doesn't match at the
  // current position, which takes quadratic time on a long line. `^` ends that search at once.
  private def compile(pattern: String): Pattern =
    if Platform.isScalaJS then
      val flags = leadingFlags.findPrefixOf(pattern).getOrElse("")
      Pattern.compile(s"${flags}^(?:${pattern.substring(flags.length)})")
    else
      Pattern.compile(pattern)

  /**
    * A rule that colors each capturing group with its own kind, such as a JSON key and its colon:
    * `SyntaxRule.groups("("[^"]*")(\s*)(:)", TokenKind.Property, TokenKind.Text,
    * TokenKind.Punctuation)`. Text outside the groups gets the state's default kind.
    */
  def groups(pattern: String, kinds: TokenKind*): SyntaxRule = SyntaxRule(
    pattern,
    _ => TokenKind.Text,
    StateChange.Stay,
    kinds
  )

  def apply(pattern: String, kind: TokenKind): SyntaxRule = SyntaxRule(
    pattern,
    _ => kind,
    StateChange.Stay
  )

  /**
    * A rule whose kind depends on the matched text, such as keywords among identifiers:
    *
    * {{{
    *   SyntaxRule.classify("[A-Za-z_]\\w*") { w =>
    *     if keywords(w.toLowerCase) then TokenKind.Keyword else TokenKind.Identifier
    *   }
    * }}}
    */
  def classify(pattern: String)(f: String => TokenKind): SyntaxRule = SyntaxRule(
    pattern,
    f,
    StateChange.Stay
  )

end SyntaxRule

/**
  * A named tokenizer state: its rules, tried in order at each position, and the kind of text no
  * rule matches (such as `TokenKind.String` inside a string)
  */
case class SyntaxState(name: String, rules: Seq[SyntaxRule], default: TokenKind = TokenKind.Text)

/**
  * A [[Tokenizer]] defined by regular-expression rules per state, in the style of Monarch and
  * TextMate grammars. Tokenizing starts in the `root` state.
  *
  * {{{
  *   RuleTokenizer(
  *     SyntaxState("root", Seq(
  *       SyntaxRule("#.*", TokenKind.Comment),
  *       SyntaxRule("\"", TokenKind.String).push("string"),
  *       SyntaxRule("[0-9]+", TokenKind.Number)
  *     )),
  *     SyntaxState("string", Seq(SyntaxRule("\"", TokenKind.String).pop), TokenKind.String)
  *   )
  * }}}
  *
  * Patterns are Java regular expressions. To work on Scala.js and Scala Native too, avoid
  * look-around, back-references, and possessive quantifiers; use [[SyntaxRule.groups]] to color a
  * match's parts differently, and [[SyntaxRule.ahead]] to look ahead.
  *
  * Color a string with escapes in a state of its own. On the JVM, one pattern that repeats a group
  * of varying length, such as `(?:[^"\\]|\\.)*`, recurses once per repetition and overflows the
  * stack within a few thousand characters. A state has no such limit on any platform:
  *
  * {{{
  *   SyntaxState(
  *     "string",
  *     Seq(
  *       SyntaxRule("\"", TokenKind.String).pop,
  *       SyntaxRule("[^\"\\\\]+", TokenKind.String),
  *       SyntaxRule("\\\\.", TokenKind.Constant)
  *     ),
  *     TokenKind.String
  *   )
  * }}}
  */
class RuleTokenizer(states: SyntaxState*) extends Tokenizer:
  private val byName: Map[String, SyntaxState] = states.map(s => s.name -> s).toMap
  require(byName.contains(LineState.root), "A RuleTokenizer needs a 'root' state")

  override def tokenizeLine(line: String, state: LineState): LineTokens =
    val tokens   = ArrayBuffer.empty[Token]
    var current  = state
    var pos      = 0
    var emptyRun = 0
    // One matcher per rule and line, created on first use, by state and rule position
    val matchers  = scala.collection.mutable.HashMap.empty[String, Array[Matcher]]
    var lastState = ""
    var stateMatchers: Array[Matcher] = Array.empty

    def add(start: Int, end: Int, kind: TokenKind): Unit =
      if end > start then
        tokens.lastOption match
          case Some(last) if last.kind == kind && last.end == start =>
            tokens(tokens.length - 1) = last.copy(end = end)
          case _ =>
            tokens += Token(start, end, kind)

    while pos < line.length do
      val st = byName.getOrElse(current.top, byName(LineState.root))
      if st.name != lastState then
        lastState = st.name
        stateMatchers = matchers.getOrElseUpdate(st.name, Array.ofDim[Matcher](st.rules.size))
      var matched = false
      var r       = 0
      while !matched && r < st.rules.size do
        val rule = st.rules(r)
        if stateMatchers(r) == null then
          stateMatchers(r) = rule.compiled.matcher(line)
        val m = stateMatchers(r)
        r += 1
        m.region(pos, line.length)
        // An empty match must change the state, and only a few times in a row, or it would loop
        if m.lookingAt() &&
          ((m.end() > pos && !rule.lookAhead) || (rule.change != StateChange.Stay && emptyRun < 8))
        then
          matched = true
          val end =
            if rule.lookAhead then
              pos
            else
              m.end()
          if rule.groupKinds.isEmpty then
            add(pos, end, rule.classify(line.substring(pos, end)))
          else
            var at = pos
            for i <- 1 to math.min(m.groupCount(), rule.groupKinds.size) do
              if m.start(i) >= at then
                add(at, m.start(i), st.default)
                add(m.start(i), m.end(i), rule.groupKinds(i - 1))
                at = m.end(i)
            add(at, end, st.default)
          emptyRun =
            if end == pos then
              emptyRun + 1
            else
              0
          pos = end
          current =
            rule.change match
              case StateChange.Stay =>
                current
              case StateChange.Push(s) =>
                current.push(s)
              case StateChange.Pop =>
                current.pop
              case StateChange.Switch(s) =>
                LineState(s :: current.stack.drop(1))
        end if
      end while
      if !matched then
        add(pos, pos + 1, st.default)
        pos += 1
        emptyRun = 0
    end while
    LineTokens(tokens.toIndexedSeq, current)

  end tokenizeLine

end RuleTokenizer
