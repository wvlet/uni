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
  * operator. A JSX tag's attributes color only on the tag's first line, unless the tag is inside
  * another element.
  *
  * The text of an element runs to its closing tag. As `<T>` can also be a TypeScript cast or type
  * parameter, the text of an outermost element spans lines only when its line ends with a tag.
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
    val escapeOrClass = s"\\\\.|\\[(?:[^\\]\\\\]|\\\\.)${Loops.any}\\]"
    s"(/(?:[^/\\\\\\[*\\n]|${escapeOrClass})(?:[^/\\\\\\[\\n]|${escapeOrClass})${Loops
        .any}/[A-Za-z]*)"

  private val jsxName = "[A-Za-z][A-Za-z0-9_$.:-]*"

  // `body` right after an operator, an opening bracket, a comma, or `return`
  private def afterPrefix(body: String, kinds: TokenKind*): Seq[SyntaxRule] = Seq(
    SyntaxRule.groups(s"(return|typeof)(\\s*)${body}", Seq(Keyword, Text) ++ kinds*),
    SyntaxRule.groups(s"([=:!&|?>])(\\s*)${body}", Seq(Operator, Text) ++ kinds*),
    SyntaxRule.groups(s"([(\\[{,;])(\\s*)${body}", Seq(Punctuation, Text) ++ kinds*)
  )

  private val jsxText = "jsxtext"

  // The rules inside a tag, whose attribute values open `splice`
  private def tagRules(withText: Boolean, splice: String): Seq[SyntaxRule] =
    val open = SyntaxRule(">", Tag)
    (
      if withText then
        Seq(open.switchTo(jsxText))
      else
        Seq(SyntaxRule.groups(s"(>)(<)(${jsxName})", Tag, Tag, Tag), open.pop)
    ) ++
      Seq(
        SyntaxRule("/>", Tag).pop,
        SyntaxRule("//.*", Comment),
        SyntaxRule("/\\*", Comment).push("comment"),
        // Type arguments, as in `<Select<Option> ...>`
        SyntaxRule(s"<[^<>]*(?:<[^<>]*>[^<>]*)${Loops.any}>", Type),
        SyntaxRule("[A-Za-z_$][A-Za-z0-9_$:-]*", Property),
        SyntaxRule("=", Operator),
        SyntaxRule("\"", String).push("jsxdouble"),
        SyntaxRule("'", String).push("jsxsingle"),
        SyntaxRule("\\{", Punctuation).push(splice)
      )

  // The `(` of a condition, whose `)` a statement follows and not an operator
  private val condition: SyntaxRule = SyntaxRule
    .groups("(if|while|with|for(?:\\s+await)?)(\\s*)(\\()", Keyword, Text, Punctuation)
    .push("conditionstart")

  // Right after a `(`, where an expression starts. A JSX tag comes back here when it ends.
  private def startOf(state: String, withText: Boolean): SyntaxState =
    val fragment = SyntaxRule.groups("(\\s*)(<>)", Text, Tag)
    SyntaxState(
      s"${state}start",
      Seq(
        SyntaxRule.groups(s"(\\s*)${regex}", Text, String).switchTo(state),
        SyntaxRule.groups(s"(\\s*)(<)(${jsxName})", Text, Tag, Tag).push("jsxtag"),
        if withText then
          fragment.push(jsxText)
        else
          fragment.switchTo(state)
        ,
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

  // Code whose JSX tags open the state `tag`
  private def code(withText: Boolean, tag: String): Seq[SyntaxRule] =
    def opensText(r: SyntaxRule): SyntaxRule =
      if withText then
        r.push(jsxText)
      else
        r
    Seq(
      SyntaxRule("//.*", Comment),
      SyntaxRule("/\\*", Comment).push("comment"),
      SyntaxRule(s"${Loops.quoted('"')}\"?", String),
      SyntaxRule(s"${Loops.quoted('\'')}'?", String),
      SyntaxRule("`", String).push("template")
    ) ++ Seq(condition) ++ afterPrefix(regex, String) ++
      afterPrefix(s"(<)(${jsxName})", Tag, Tag).map(_.push(tag)) ++
      afterPrefix("(<>)", Tag).map(opensText) ++
      Seq(
        SyntaxRule.groups(s"(\\s+)(<)(${jsxName})", Text, Tag, Tag).push(tag),
        opensText(SyntaxRule.groups("(\\s+)(<>)", Text, Tag)),
        SyntaxRule.groups(s"(</(?:${jsxName})?\\s*>)(<)(${jsxName})", Tag, Tag, Tag).push(tag),
        SyntaxRule(s"</(?:${jsxName})?\\s*>", Tag),
        SyntaxRule(
          "(?:0[xX][0-9a-fA-F_]+|0[oO][0-7_]+|0[bB][01_]+|(?:[0-9][0-9_]*(?:\\.[0-9_]*)?|\\.[0-9][0-9_]*)(?:[eE][-+]?[0-9_]+)?)n?",
          Number
        ),
        SyntaxRule(s"@${ident}(?:\\.${ident})${Loops.any}", Tag),
        SyntaxRule.groups(s"(function\\*?)(\\s+)(${ident})", Keyword, Text, Function),
        SyntaxRule.groups(s"(\\??\\.)(#?${ident})", Punctuation, Identifier),
        SyntaxRule.classify(ident)(word),
        SyntaxRule(s"#${ident}", Identifier),
        // One character at a time, so a comment right after an operator (`a+// x`) still starts
        SyntaxRule("[-+*/%<>=!|&^~:?]", Operator),
        SyntaxRule("[(),.;\\[\\]{}]", Punctuation)
      )

  end code

  private def spliceState(name: String, withText: Boolean, tag: String): SyntaxState = SyntaxState(
    name,
    Seq(SyntaxRule("\\{", Punctuation).push(name), SyntaxRule("\\}", Punctuation).pop) ++
      code(withText, tag)
  )

  // With `withText`, an opening tag starts the text of its element
  private def rules(withText: Boolean): Tokenizer = LineScopedTokenizer(
    RuleTokenizer(
      SyntaxState("root", code(withText, "jsxtag")),
      startOf("condition", withText),
      SyntaxState(
        "condition",
        SyntaxRule.groups(s"(\\))(\\s*)${regex}", Punctuation, Text, String).pop +:
          (inCondition ++ code(withText, "jsxtag"))
      ),
      startOf("nested", withText),
      SyntaxState("nested", inCondition ++ code(withText, "jsxtag")),
      spliceState("splice", withText, "jsxtag"),
      // Code inside an element, where a tag is surely a tag, so its attributes can span lines
      spliceState("jsxsplice", withText, "jsxinnertag"),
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
          if withText then
            SyntaxRule("<>", Tag).switchTo(jsxText)
          else
            SyntaxRule("<>", Tag).pop
          ,
          SyntaxRule("", Text).pop
        )
      ),
      SyntaxState("jsxtag", tagRules(withText, "splice")),
      SyntaxState("jsxinnertag", tagRules(withText, "jsxsplice")),
      // An attribute's string can span lines and has no escapes
      SyntaxState(
        "jsxdouble",
        Seq(SyntaxRule("\"", String).pop, SyntaxRule("[^\"]+", String)),
        String
      ),
      SyntaxState(
        "jsxsingle",
        Seq(SyntaxRule("'", String).pop, SyntaxRule("[^']+", String)),
        String
      ),
      SyntaxState(
        jsxText,
        Seq(
          SyntaxRule
            .groups(s"(</(?:${jsxName})?\\s*>)(<)(${jsxName})", Tag, Tag, Tag)
            .switchTo("jsxinnertag"),
          SyntaxRule(s"</(?:${jsxName})?\\s*>", Tag).pop,
          SyntaxRule("<>", Tag).push(jsxText),
          SyntaxRule(s"<${jsxName}", Tag).push("jsxinnertag"),
          SyntaxRule("\\{", Punctuation).push("jsxsplice"),
          // Text can't hold a brace, so this is code after a missing closing tag
          SyntaxRule("\\}", Punctuation).pop,
          SyntaxRule("&(?:[A-Za-z][A-Za-z0-9]*|#[0-9]+|#[xX][0-9a-fA-F]+);", Constant),
          SyntaxRule("[^<{}&]+", Text)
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

  private val codeRules: Tokenizer = rules(withText = false)
  private val textRules: Tokenizer = rules(withText = true)

  // A type parameter list, or a cast of something in parentheses
  private val typeParameter = java
    .util
    .regex
    .Pattern
    .compile("<(?:const\\s+)?[A-Z][A-Za-z0-9_$]*(?:\\s+extends\\s|\\s*[,=]|\\s*>\\()")

  private def tokenize(line: String, state: LineState, from: LineState): LineTokens =
    val lt = textRules.tokenizeLine(line, from)
    if state.stack.contains(jsxText) || !lt.endState.stack.contains(jsxText) then
      lt
    else
      val end = line.trim
      if lt.endState.top == jsxText && end.endsWith(">") && !end.endsWith("=>") &&
        !typeParameter.matcher(line).find()
      then
        lt
      else
        codeRules.tokenizeLine(line, from)

  // A JSX tag at the start of a line has nothing before it for the code rules to see
  private val tokenizer: Tokenizer =
    (line: String, state: LineState) =>
      if line.startsWith("<") && state.top == LineState.root then
        tokenize(line, state, state.push("jsxstart"))
      else
        tokenize(line, state, state)

  private def language(name: String): Language = Language(
    name,
    tokenizer,
    lineComment = Some("//"),
    closingPairs = Language.defaultClosingPairs('"', '\'', '`')
  )

  val javascript: Language = language("javascript")
  val typescript: Language = language("typescript")

end JavaScriptSyntax
