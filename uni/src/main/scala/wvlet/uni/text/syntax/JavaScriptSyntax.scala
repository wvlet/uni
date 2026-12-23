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
  * JavaScript and TypeScript, with JSX. Template literals span lines and color `${...}` as code.
  *
  * Without the previous token, two constructs are guessed from what comes right before them: a
  * regular expression literal follows an operator, an opening bracket, a comma, `return`, or the
  * `)` that ends the condition of `if`, `while`, `for`, or `with`; after any other `)`, and after
  * `]`, a slash divides. A JSX tag starts a line or follows whitespace, an opening bracket, or an
  * operator. A JSX tag's attributes color only on the tag's first line.
  */
private[syntax] object JavaScriptSyntax:
  private val keywords: Set[String] =
    """async await break case catch class const continue debugger default delete do else export
      |extends finally for from function if import in instanceof let new of return static super
      |switch this throw try typeof var void while with yield
      |abstract as declare enum implements infer interface keyof namespace override private
      |protected public readonly satisfies type""".stripMargin.split("\\s+").toSet

  private val constants: Set[String] = Set("true", "false", "null", "undefined", "NaN", "Infinity")

  private val types: Set[String] =
    """any bigint boolean never number object string symbol unknown""".split("\\s+").toSet

  private val ident = "[A-Za-z_$][A-Za-z0-9_$]*"

  private def word(w: String): TokenKind =
    if keywords(w) then
      Keyword
    else if constants(w) then
      Constant
    else if types(w) then
      Type
    else if w.charAt(0).isUpper then
      Type
    else
      Identifier

  // A regular expression literal: its body can't start with `*` or `/`, which start comments
  private val regex =
    "(/(?:[^/\\\\\\[*\\n]|\\\\.|\\[(?:[^\\]\\\\]|\\\\.)*\\])(?:[^/\\\\\\[\\n]|\\\\.|\\[(?:[^\\]\\\\]|\\\\.)*\\])*/[A-Za-z]*)"

  private val jsxName = "[A-Za-z][A-Za-z0-9_$.:-]*"

  // `body` right after an operator, an opening bracket, a comma, or `return`
  private def afterPrefix(body: String, kinds: TokenKind*): Seq[SyntaxRule] = Seq(
    SyntaxRule.groups(s"(return|typeof)(\\s*)${body}", Seq(Keyword, Text) ++ kinds*),
    SyntaxRule.groups(s"([=:!&|?>])(\\s*)${body}", Seq(Operator, Text) ++ kinds*),
    SyntaxRule.groups(s"([(\\[{,;])(\\s*)${body}", Seq(Punctuation, Text) ++ kinds*)
  )

  // The `(` of a condition, whose `)` a statement follows and not an operator
  private val condition: SyntaxRule = SyntaxRule
    .groups("(if|while|with|for(?:\\s+await)?)(\\s*)(\\()", Keyword, Text, Punctuation)
    .push("conditionstart")

  // Right after a `(`, where an expression starts. A JSX tag comes back here when it ends.
  private def startOf(state: String): SyntaxState = SyntaxState(
    s"${state}start",
    Seq(
      SyntaxRule.groups(s"(\\s*)${regex}", Text, String).switchTo(state),
      SyntaxRule.groups(s"(\\s*)(<)(${jsxName})", Text, Tag, Tag).push("jsxtag"),
      SyntaxRule.groups("(\\s*)(<>)", Text, Tag).switchTo(state),
      SyntaxRule("", Text).switchTo(state)
    )
  )

  // What a condition holds: its own brackets, so that only its `)` ends it. An unmatched `}` ends
  // one that is still being typed.
  private val inCondition: Seq[SyntaxRule] = Seq(
    SyntaxRule("\\(", Punctuation).push("nestedstart"),
    SyntaxRule("\\{", Punctuation).push("splice"),
    SyntaxRule("[)}]", Punctuation).pop
  )

  private val code: Seq[SyntaxRule] =
    Seq(
      SyntaxRule("//.*", Comment),
      SyntaxRule("/\\*", Comment).push("comment"),
      SyntaxRule("\"(?:[^\"\\\\]|\\\\.)*\"?", String),
      SyntaxRule("'(?:[^'\\\\]|\\\\.)*'?", String),
      SyntaxRule("`", String).push("template")
    ) ++ Seq(condition) ++ afterPrefix(regex, String) ++
      afterPrefix(s"(<)(${jsxName})", Tag, Tag).map(_.push("jsxtag")) ++ afterPrefix("(<>)", Tag) ++
      Seq(
        SyntaxRule.groups(s"(\\s+)(<)(${jsxName})", Text, Tag, Tag).push("jsxtag"),
        SyntaxRule.groups("(\\s+)(<>)", Text, Tag),
        SyntaxRule.groups(s"(</(?:${jsxName})?\\s*>)(<)(${jsxName})", Tag, Tag, Tag).push("jsxtag"),
        SyntaxRule(s"</(?:${jsxName})?\\s*>", Tag),
        SyntaxRule(
          "(?:0[xX][0-9a-fA-F_]+|0[oO][0-7_]+|0[bB][01_]+|(?:[0-9][0-9_]*(?:\\.[0-9_]*)?|\\.[0-9][0-9_]*)(?:[eE][-+]?[0-9_]+)?)n?",
          Number
        ),
        SyntaxRule(s"@${ident}(?:\\.${ident})*", Tag),
        SyntaxRule.groups(s"(function\\*?)(\\s+)(${ident})", Keyword, Text, Function),
        SyntaxRule.groups(s"(\\??\\.)(#?${ident})", Punctuation, Identifier),
        SyntaxRule.classify(ident)(word),
        SyntaxRule(s"#${ident}", Identifier),
        // One character at a time, so a comment right after an operator (`a+// x`) still starts
        SyntaxRule("[-+*/%<>=!|&^~:?]", Operator),
        SyntaxRule("[(),.;\\[\\]{}]", Punctuation)
      )

  private val rules: Tokenizer = LineScopedTokenizer(
    RuleTokenizer(
      SyntaxState("root", code),
      startOf("condition"),
      SyntaxState(
        "condition",
        SyntaxRule.groups(s"(\\))(\\s*)${regex}", Punctuation, Text, String).pop +:
          (inCondition ++ code)
      ),
      startOf("nested"),
      SyntaxState("nested", inCondition ++ code),
      SyntaxState(
        "splice",
        Seq(SyntaxRule("\\{", Punctuation).push("splice"), SyntaxRule("\\}", Punctuation).pop) ++
          code
      ),
      SyntaxState(
        "template",
        Seq(
          SyntaxRule("`", String).pop,
          SyntaxRule("\\\\.", String),
          SyntaxRule("\\$\\{", Punctuation).push("splice"),
          SyntaxRule("[^`\\\\$]+", String)
        ),
        String
      ),
      SyntaxState(
        "jsxstart",
        Seq(
          SyntaxRule.groups(s"(<)(${jsxName})", Tag, Tag).switchTo("jsxtag"),
          SyntaxRule("<>", Tag).pop,
          SyntaxRule("", Text).pop
        )
      ),
      SyntaxState(
        "jsxtag",
        Seq(
          SyntaxRule.groups(s"(>)(<)(${jsxName})", Tag, Tag, Tag),
          SyntaxRule("/?>", Tag).pop,
          SyntaxRule("[A-Za-z_$][A-Za-z0-9_$:-]*", Property),
          SyntaxRule("=", Operator),
          SyntaxRule("\"[^\"]*\"?", String),
          SyntaxRule("'[^']*'?", String),
          SyntaxRule("\\{", Punctuation).push("splice")
        )
      ),
      SyntaxState(
        "comment",
        Seq(SyntaxRule("\\*/", Comment).pop, SyntaxRule("[^*]+", Comment)),
        Comment
      )
    ),
    Set("jsxtag")
  )

  // A JSX tag at the start of a line has nothing before it for the code rules to see
  private val tokenizer: Tokenizer =
    (line: String, state: LineState) =>
      if line.startsWith("<") && state.top == LineState.root then
        rules.tokenizeLine(line, state.push("jsxstart"))
      else
        rules.tokenizeLine(line, state)

  private def language(name: String): Language = Language(
    name,
    tokenizer,
    lineComment = Some("//"),
    closingPairs = Language.defaultClosingPairs('"', '\'', '`')
  )

  val javascript: Language = language("javascript")
  val typescript: Language = language("typescript")

end JavaScriptSyntax
