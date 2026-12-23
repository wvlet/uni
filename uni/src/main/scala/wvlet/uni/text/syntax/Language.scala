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

/**
  * A pair of characters an editor closes for you: typing `open` inserts `close` after the cursor,
  * except inside tokens of the `notIn` kinds (such as a quote inside a string)
  */
case class ClosingPair(open: Char, close: Char, notIn: Set[TokenKind] = Set.empty)

/** The marks around a block comment, such as `<!--` and `-->` */
case class BlockComment(open: String, close: String)

/**
  * What an editor needs to know about a language: how to color it, how to comment a line out, which
  * characters to close in pairs, and where completion and hover come from.
  *
  * {{{
  *   Language("dotenv")
  *     .withTokenizer(RuleTokenizer(SyntaxState("root", Seq(SyntaxRule("#.*", TokenKind.Comment)))))
  *     .withLineComment("#")
  * }}}
  */
case class Language(
    name: String,
    tokenizer: Tokenizer = Tokenizer.plain,
    lineComment: Option[String] = None,
    closingPairs: Seq[ClosingPair] = Seq.empty,
    support: LanguageSupport = LanguageSupport.empty,
    blockComment: Option[BlockComment] = None
):
  def withName(n: String): Language             = copy(name = n)
  def withTokenizer(t: Tokenizer): Language     = copy(tokenizer = t)
  def withLineComment(prefix: String): Language = copy(lineComment = Some(prefix))
  def noLineComment(): Language                 = copy(lineComment = None)

  /** The marks an editor comments lines out with when the language has no line comment */
  def withBlockComment(open: String, close: String): Language = copy(blockComment =
    Some(BlockComment(open, close))
  )

  def noBlockComment(): Language = copy(blockComment = None)

  def withClosingPairs(pairs: ClosingPair*): Language = copy(closingPairs = pairs)
  def noClosingPairs(): Language                      = copy(closingPairs = Seq.empty)

  /** Completion and hover for editors showing this language */
  def withSupport(s: LanguageSupport): Language = copy(support = s)
  def noSupport(): Language                     = copy(support = LanguageSupport.empty)

object Language:
  /** Brackets closed everywhere, and quotes closed outside strings and comments */
  def defaultClosingPairs(quotes: Char*): Seq[ClosingPair] =
    Seq(ClosingPair('(', ')'), ClosingPair('[', ']'), ClosingPair('{', '}')) ++
      quotes.map(q => ClosingPair(q, q, Set(TokenKind.String, TokenKind.Comment)))

  /** Text without coloring */
  val plainText: Language = Language("plaintext")

  /** ANSI SQL with common keywords of Trino, DuckDB, Hive, and PostgreSQL */
  lazy val sql: Language = SqlSyntax.language

  /** JSON, with object keys colored as properties */
  lazy val json: Language = JsonSyntax.language

  /** Scala 3 and 2, with nested block comments and interpolated strings */
  lazy val scala: Language = ScalaSyntax.language

  /** YAML, with keys colored as properties and block scalars (`|`, `>`) as strings */
  lazy val yaml: Language = YamlSyntax.language

  /** Markdown (CommonMark and GitHub tables); a fence's code colors with the fence's language */
  lazy val markdown: Language = MarkdownSyntax.language

  /** POSIX shell and Bash, with here-documents */
  lazy val shell: Language = ShellSyntax.language

  /** Python 3, with triple-quoted strings and f-string fields */
  lazy val python: Language = PythonSyntax.language

  /** JavaScript and JSX, with template literals */
  lazy val javascript: Language = JavaScriptSyntax.javascript

  /** TypeScript and TSX; the same rules as [[javascript]], which include TypeScript keywords */
  lazy val typescript: Language = JavaScriptSyntax.typescript

  /** Java, with text blocks */
  lazy val java: Language = JavaSyntax.language

  /** Kotlin, with string templates and nested block comments */
  lazy val kotlin: Language = KotlinSyntax.language

  /** HTML, with `<script>` colored as JavaScript and `<style>` as CSS */
  lazy val html: Language = MarkupSyntax.html

  /** XML, with comments, CDATA sections, and processing instructions */
  lazy val xml: Language = MarkupSyntax.xml

  /** CSS, with selectors, property names, and at-rules such as `@media` */
  lazy val css: Language = CssSyntax.language

  /** TOML, with table headers, dotted keys, dates, and multi-line strings and arrays */
  lazy val toml: Language = TomlSyntax.language

  /** INI files, with sections, keys, and `;` or `#` comments */
  lazy val ini: Language = IniSyntax.language

  /**
    * The built-in languages by name, and by common aliases such as `md`, `yml`, `sh`, `py`, and
    * `ts`, so a Markdown fence's info string or a file extension finds its language
    */
  lazy val builtIn: Map[String, Language] =
    val byName = Seq(
      plainText,
      sql,
      json,
      scala,
      yaml,
      markdown,
      shell,
      python,
      javascript,
      typescript,
      java,
      kotlin,
      html,
      xml,
      css,
      toml,
      ini
    ).map(l => l.name -> l)
    val aliases = Seq(
      "yml"  -> yaml,
      "md"   -> markdown,
      "sh"   -> shell,
      "bash" -> shell,
      "py"   -> python,
      "js"   -> javascript,
      "jsx"  -> javascript,
      "mjs"  -> javascript,
      "cjs"  -> javascript,
      "ts"   -> typescript,
      "tsx"  -> typescript,
      "mts"  -> typescript,
      "kt"   -> kotlin,
      "kts"  -> kotlin,
      "htm"  -> html,
      "svg"  -> xml,
      "cfg"  -> ini
    )
    (byName ++ aliases).toMap

  end builtIn

end Language
