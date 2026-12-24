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

import wvlet.uni.text.syntax.TokenKind.*

/**
  * TOML. The `root` state sees only the start of a line, for `[table]` headers; the rest of the
  * line is in the `line` state. Multi-line strings and arrays span lines: their states stay on the
  * stack with `root` below, so the next line starts inside them.
  */
private[syntax] object TomlSyntax:
  private val bareKey = s"[A-Za-z0-9_-]+|${Loops.quoted('"')}\"|'[^']*'"
  private val key     = s"(?:${bareKey})(?:\\s*\\.\\s*(?:${bareKey}))${Loops.any}"

  private val values: Seq[SyntaxRule] = Seq(
    SyntaxRule("#.*", Comment),
    SyntaxRule("\"\"\"", String).push("mdquote"),
    SyntaxRule("'''", String).push("msquote"),
    SyntaxRule(s"${Loops.quoted('"')}\"?", String),
    SyntaxRule("'[^']*'?", String),
    // Dates and times before numbers, so `1979-05-27` stays one token
    SyntaxRule(
      "[0-9]{4}-[0-9]{2}-[0-9]{2}(?:[Tt ][0-9]{2}:[0-9]{2}(?::[0-9]{2}(?:\\.[0-9]+)?)?)?(?:[Zz]|[-+][0-9]{2}:[0-9]{2})?|[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\\.[0-9]+)?",
      Number
    ),
    SyntaxRule(
      "[-+]?(?:0x[0-9a-fA-F_]+|0o[0-7_]+|0b[01_]+|inf|nan|[0-9][0-9_]*(?:\\.[0-9][0-9_]*)?(?:[eE][-+]?[0-9_]+)?)",
      Number
    ),
    SyntaxRule("true|false", Constant),
    SyntaxRule("\\[", Punctuation).push("array"),
    SyntaxRule("\\{", Punctuation).push("table"),
    SyntaxRule("[,.]", Punctuation)
  )

  private val keyValue: SyntaxRule = SyntaxRule.groups(
    s"(${key})(\\s*)(=)",
    Property,
    Text,
    Operator
  )

  private val rules = RuleTokenizer(
    SyntaxState(
      "root",
      Seq(
        SyntaxRule.groups("(\\s*)(\\[\\[[^\\]]*\\]\\]|\\[[^\\]]*\\])", Text, Tag).switchTo("line"),
        SyntaxRule("", Text).switchTo("line")
      )
    ),
    SyntaxState("line", Seq(keyValue) ++ values),
    SyntaxState("array", Seq(SyntaxRule("\\]", Punctuation).pop) ++ values),
    SyntaxState("table", Seq(SyntaxRule("\\}", Punctuation).pop, keyValue) ++ values),
    SyntaxState(
      "mdquote",
      Seq(
        SyntaxRule("\"\"\"\"{0,2}", String).pop,
        SyntaxRule("\\\\.", String),
        SyntaxRule("[^\"\\\\]+", String)
      ),
      String
    ),
    SyntaxState(
      "msquote",
      Seq(SyntaxRule("''''{0,2}", String).pop, SyntaxRule("[^']+", String)),
      String
    )
  )

  // The next line starts at a line start, inside whatever is still open
  private val tokenizer: Tokenizer =
    (line: String, state: LineState) =>
      val lt = rules.tokenizeLine(line, state)
      lt.copy(endState =
        LineState(
          lt.endState
            .stack
            .map(s =>
              if s == "line" then
                LineState.root
              else
                s
            )
        )
      )

  val language: Language = Language(
    "toml",
    tokenizer,
    lineComment = Some("#"),
    closingPairs = Language.defaultClosingPairs('"', '\'')
  )

end TomlSyntax

/** INI files: `[section]` headers, `key = value` lines, and `;` or `#` comments */
private[syntax] object IniSyntax:
  private val constants: Set[String] = Set("true", "false", "yes", "no", "on", "off")

  private def value(w: String): TokenKind =
    if constants(w.toLowerCase) then
      Constant
    else if w.forall(c => c.isDigit || c == '.' || c == '-') && w.exists(_.isDigit) then
      Number
    else
      String

  val language: Language = Language(
    "ini",
    LineScopedTokenizer(
      RuleTokenizer(
        SyntaxState(
          "root",
          Seq(
            SyntaxRule.groups("(\\s*)([;#].*)", Text, Comment),
            SyntaxRule.groups("(\\s*)(\\[[^\\]]*\\]?)", Text, Tag),
            SyntaxRule
              .groups("(\\s*)([^=:\\s;#\\[][^=:]*?)(\\s*)([=:])", Text, Property, Text, Operator)
              .switchTo("value")
          )
        ),
        SyntaxState(
          "value",
          Seq(
            SyntaxRule.groups("(\\s)([;#].*)", Text, Comment),
            SyntaxRule("\"[^\"]*\"?", String),
            SyntaxRule.classify("[^\\s;#\"]+")(value)
          )
        )
      ),
      Set("value")
    ),
    lineComment = Some(";"),
    closingPairs = Language.defaultClosingPairs('"')
  )

end IniSyntax
