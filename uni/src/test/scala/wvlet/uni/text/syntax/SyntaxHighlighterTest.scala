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

import wvlet.uni.test.UniTest
import wvlet.uni.text.syntax.TokenKind.*

class SyntaxHighlighterTest extends UniTest:

  private def kinds(line: String, lang: Language, state: LineState = LineState.initial) = lang
    .tokenizer
    .tokenizeLine(line, state)
    .tokens
    .map(t => line.substring(t.start, t.end) -> t.kind)

  test("SQL keywords, types, and constants are colored case-insensitively") {
    kinds("SELECT cast(x AS varchar), null FROM t", Language.sql) shouldBe
      IndexedSeq(
        "SELECT"  -> Keyword,
        " "       -> Text,
        "cast"    -> Keyword,
        "("       -> Punctuation,
        "x"       -> Identifier,
        " "       -> Text,
        "AS"      -> Keyword,
        " "       -> Text,
        "varchar" -> Type,
        "),"      -> Punctuation,
        " "       -> Text,
        "null"    -> Constant,
        " "       -> Text,
        "FROM"    -> Keyword,
        " "       -> Text,
        "t"       -> Identifier
      )
  }

  test("a SQL string keeps its doubled quote and a line comment runs to the end") {
    kinds("'it''s' -- note", Language.sql) shouldBe
      IndexedSeq("'it''s'" -> String, " " -> Text, "-- note" -> Comment)
  }

  test("a SQL comment right after an operator is still a comment") {
    kinds("1+-- note", Language.sql) shouldBe
      IndexedSeq("1" -> Number, "+" -> Operator, "-- note" -> Comment)
    kinds("a<>/* x */", Language.sql) shouldBe
      IndexedSeq("a" -> Identifier, "<>" -> Operator, "/* x */" -> Comment)
  }

  test("a block comment carries its state to the next line and ends there") {
    val first = Language.sql.tokenizer.tokenizeLine("select /* start", LineState.initial)
    first.endState shouldBe LineState(List("comment", "root"))
    val second = Language.sql.tokenizer.tokenizeLine("end */ 1", first.endState)
    second.endState shouldBe LineState.initial
    kinds("end */ 1", Language.sql, first.endState) shouldBe
      IndexedSeq("end */" -> Comment, " " -> Text, "1" -> Number)
  }

  test("JSON keys are properties, apart from their colon") {
    kinds("""{"a": [1, true, "x"]}""", Language.json) shouldBe
      IndexedSeq(
        "{"     -> Punctuation,
        "\"a\"" -> Property,
        ":"     -> Punctuation,
        " "     -> Text,
        "["     -> Punctuation,
        "1"     -> Number,
        ","     -> Punctuation,
        " "     -> Text,
        "true"  -> Constant,
        ","     -> Punctuation,
        " "     -> Text,
        "\"x\"" -> String,
        "]}"    -> Punctuation
      )
  }

  test("a JSON string value with a colon stays a string") {
    kinds("""{"url": "https://x"}""", Language.json) shouldBe
      IndexedSeq(
        "{"             -> Punctuation,
        "\"url\""       -> Property,
        ":"             -> Punctuation,
        " "             -> Text,
        "\"https://x\"" -> String,
        "}"             -> Punctuation
      )
    kinds(""""open""", Language.json) shouldBe IndexedSeq("\"open" -> String)
  }

  private def endState(lines: Seq[String], lang: Language): LineState =
    lines.foldLeft(LineState.initial)((st, line) => lang.tokenizer.tokenizeLine(line, st).endState)

  test("Scala keywords, definitions, types, and annotations") {
    kinds("@main def run(xs: List[Int]) = 0x1F", Language.scala) shouldBe
      IndexedSeq(
        "@main" -> Tag,
        " "     -> Text,
        "def"   -> Keyword,
        " "     -> Text,
        "run"   -> Function,
        "("     -> Punctuation,
        "xs"    -> Identifier,
        ":"     -> Operator,
        " "     -> Text,
        "List"  -> Type,
        "["     -> Punctuation,
        "Int"   -> Type,
        "])"    -> Punctuation,
        " "     -> Text,
        "="     -> Operator,
        " "     -> Text,
        "0x1F"  -> Number
      )
    kinds("case class A(b: Boolean = true) // c", Language.scala) shouldBe
      IndexedSeq(
        "case"    -> Keyword,
        " "       -> Text,
        "class"   -> Keyword,
        " "       -> Text,
        "A"       -> Type,
        "("       -> Punctuation,
        "b"       -> Identifier,
        ":"       -> Operator,
        " "       -> Text,
        "Boolean" -> Type,
        " "       -> Text,
        "="       -> Operator,
        " "       -> Text,
        "true"    -> Constant,
        ")"       -> Punctuation,
        " "       -> Text,
        "// c"    -> Comment
      )
  }

  test("Scala interpolated strings color their splices, with nested braces") {
    kinds("s\"a $x ${f { y }} $$\"", Language.scala) shouldBe
      IndexedSeq(
        "s"     -> Function,
        "\"a "  -> String,
        "$x"    -> Variable,
        " "     -> String,
        "${"    -> Punctuation,
        "f"     -> Identifier,
        " "     -> Text,
        "{"     -> Punctuation,
        " "     -> Text,
        "y"     -> Identifier,
        " "     -> Text,
        "}}"    -> Punctuation,
        " $$\"" -> String
      )
  }

  test("a Scala single-line string still open ends with the line") {
    Language.scala.tokenizer.tokenizeLine("val a = s\"${b", LineState.initial).endState shouldBe
      LineState.initial
    kinds("\"open", Language.scala) shouldBe IndexedSeq("\"open" -> String)
  }

  test("Scala triple-quoted strings and nested block comments span lines") {
    val triple = Language
      .scala
      .tokenizer
      .tokenizeLine("val q = s\"\"\"select ${c}", LineState.initial)
    triple.endState shouldBe LineState(List("itriple", "root"))
    kinds("from t\"\"\".trim", Language.scala, triple.endState) shouldBe
      IndexedSeq("from t\"\"\"" -> String, "." -> Punctuation, "trim" -> Identifier)
    endState(Seq("/* a /* b */", "still */ x"), Language.scala) shouldBe LineState.initial
    endState(Seq("/* a /* b */"), Language.scala) shouldBe LineState(List("comment", "root"))
  }

  test("YAML keys, values, anchors, and comments") {
    kinds("- name: \"x\" # c", Language.yaml) shouldBe
      IndexedSeq(
        "-"     -> Punctuation,
        " "     -> Text,
        "name"  -> Property,
        ":"     -> Punctuation,
        " "     -> Text,
        "\"x\"" -> String,
        " "     -> Text,
        "# c"   -> Comment
      )
    kinds("port: 8080", Language.yaml) shouldBe
      IndexedSeq("port" -> Property, ":" -> Punctuation, " " -> Text, "8080" -> Number)
    kinds("url: http://a#b", Language.yaml) shouldBe
      IndexedSeq("url" -> Property, ":" -> Punctuation, " " -> Text, "http://a#b" -> String)
    kinds("on: &x [true, ~]", Language.yaml) shouldBe
      IndexedSeq(
        "on"   -> Property,
        ":"    -> Punctuation,
        " "    -> Text,
        "&x"   -> Variable,
        " "    -> Text,
        "["    -> Punctuation,
        "true" -> Constant,
        ","    -> Punctuation,
        " "    -> Text,
        "~"    -> Constant,
        "]"    -> Punctuation
      )
    kinds("---", Language.yaml) shouldBe IndexedSeq("---" -> Keyword)
  }

  test("a YAML block scalar runs while lines are indented deeper") {
    val lines  = Seq("  run: |", "    echo a: b", "", "    # not a comment", "  next: 1")
    val tokens = Language.yaml.tokenizer.tokenizeAll(lines.mkString("\n"))
    tokens(1) shouldBe IndexedSeq(Token(0, 13, String))
    tokens(3) shouldBe IndexedSeq(Token(0, 19, String))
    tokens(4).map(_.kind) shouldBe IndexedSeq(Text, Property, Punctuation, Text, Number)
    endState(lines.take(2), Language.yaml) shouldBe LineState(List("block:2", "root"))
    endState(lines, Language.yaml) shouldBe LineState(List("plain:2", "root"))
  }

  test("Markdown headings, lists, and inline spans") {
    kinds("## Title", Language.markdown) shouldBe IndexedSeq("## Title" -> Keyword)
    kinds("a # b", Language.markdown).map(_._2).contains(Keyword) shouldBe false
    kinds("- **bold** and _it_ `code` [x](http://y)", Language.markdown) shouldBe
      IndexedSeq(
        "-"        -> Punctuation,
        " "        -> Text,
        "**bold**" -> Keyword,
        " and "    -> Text,
        "_it_"     -> Variable,
        " "        -> Text,
        "`code`"   -> String,
        " "        -> Text,
        "["        -> Punctuation,
        "x"        -> String,
        "]("       -> Punctuation,
        "http://y" -> Tag,
        ")"        -> Punctuation
      )
    kinds("snake_case_name", Language.markdown) shouldBe IndexedSeq("snake_case_name" -> Text)
  }

  test("a Markdown fence keeps its code as a string until it closes") {
    val lines  = Seq("```unknown", "# not a heading", "```", "# heading")
    val tokens = Language.markdown.tokenizer.tokenizeAll(lines.mkString("\n"))
    tokens(0).map(_.kind) shouldBe IndexedSeq(Punctuation, Type)
    tokens(1) shouldBe IndexedSeq(Token(0, 15, String))
    tokens(2) shouldBe IndexedSeq(Token(0, 3, Punctuation))
    tokens(3) shouldBe IndexedSeq(Token(0, 9, Keyword))
    endState(lines.take(2), Language.markdown) shouldBe LineState(List("fence", "root"))
    endState(lines, Language.markdown) shouldBe LineState.initial
  }

  test("a Markdown fence colors its code with the fence's language") {
    val lines  = Seq("~~~Scala", "val x = /* a", "``` b */ 1", "~~~", "# heading")
    val tokens = Language.markdown.tokenizer.tokenizeAll(lines.mkString("\n"))
    tokens(0).map(_.kind) shouldBe IndexedSeq(Punctuation, Type)
    tokens(1).map(_.kind) shouldBe
      IndexedSeq(Keyword, Text, Identifier, Text, Operator, Text, Comment)
    tokens(2).map(_.kind) shouldBe IndexedSeq(Comment, Text, Number)
    tokens(3) shouldBe IndexedSeq(Token(0, 3, Punctuation))
    tokens(4) shouldBe IndexedSeq(Token(0, 9, Keyword))
    endState(lines.take(1), Language.markdown) shouldBe
      LineState(List("root", "embed:~~~:scala", "root"))
    endState(lines.take(2), Language.markdown) shouldBe
      LineState(List("comment", "root", "embed:~~~:scala", "root"))
    endState(lines.take(3), Language.markdown) shouldBe
      LineState(List("root", "embed:~~~:scala", "root"))
    endState(lines, Language.markdown) shouldBe LineState.initial
  }

  test("a Markdown fence ends at its closing fence even inside an open inner state") {
    val lines = Seq("```sh", "echo \"open", "```", "- x")
    endState(lines.take(2), Language.markdown) shouldBe
      LineState(List("dquote", "root", "embed:```:shell", "root"))
    endState(lines.take(3), Language.markdown) shouldBe LineState.initial
    Language.markdown.tokenizer.tokenizeAll(lines.mkString("\n"))(3).map(_.kind) shouldBe
      IndexedSeq(Punctuation, Text)
  }

  test("a Markdown fence holds a shorter fence of another language in a Markdown block") {
    val lines  = Seq("````md", "```bash", "echo $HOME", "```", "````", "text")
    val tokens = Language.markdown.tokenizer.tokenizeAll(lines.mkString("\n"))
    tokens(2).map(_.kind) shouldBe IndexedSeq(Function, Text, Variable)
    tokens(3) shouldBe IndexedSeq(Token(0, 3, Punctuation))
    tokens(4) shouldBe IndexedSeq(Token(0, 4, Punctuation))
    endState(lines.take(2), Language.markdown) shouldBe
      LineState(List("root", "embed:```:shell", "root", "embed:````:markdown", "root"))
    endState(lines.take(4), Language.markdown) shouldBe
      LineState(List("root", "embed:````:markdown", "root"))
    endState(lines, Language.markdown) shouldBe LineState.initial
  }

  test("shell keywords, builtins, variables, and strings") {
    kinds("if [ -n \"$HOME\" ]; then echo 'a b' # c", Language.shell) shouldBe
      IndexedSeq(
        "if"     -> Keyword,
        " [ -n " -> Text,
        "\""     -> String,
        "$HOME"  -> Variable,
        "\""     -> String,
        " ]"     -> Text,
        ";"      -> Operator,
        " "      -> Text,
        "then"   -> Keyword,
        " "      -> Text,
        "echo"   -> Function,
        " "      -> Text,
        "'a b'"  -> String,
        " "      -> Text,
        "# c"    -> Comment
      )
    kinds("X=$(ls a#b) 2>&1", Language.shell) shouldBe
      IndexedSeq(
        "X"      -> Variable,
        "="      -> Operator,
        "$("     -> Variable,
        "ls a#b" -> Text,
        ")"      -> Variable,
        " "      -> Text,
        "2>&1"   -> Operator
      )
  }

  test("a shell here-document runs until its delimiter") {
    val lines  = Seq("cat <<-EOF | sort", "if x", "\tEOF", "echo")
    val tokens = Language.shell.tokenizer.tokenizeAll(lines.mkString("\n"))
    tokens(0).map(_.kind) shouldBe IndexedSeq(Text, Operator, Keyword, Text, Operator, Text)
    tokens(1) shouldBe IndexedSeq(Token(0, 4, String))
    tokens(2) shouldBe IndexedSeq(Token(1, 4, Keyword))
    tokens(3) shouldBe IndexedSeq(Token(0, 4, Function))
    endState(lines.take(1), Language.shell) shouldBe LineState(List("heredoc-:EOF", "root"))
    endState(lines, Language.shell) shouldBe LineState.initial
  }

  test("shell here-strings, shifts, and quoted `<<` don't start a here-document") {
    endState(Seq("grep x <<< 'a b'"), Language.shell) shouldBe LineState.initial
    endState(Seq("echo $((1<<n))"), Language.shell) shouldBe LineState.initial
    endState(Seq("cat <<EOF # was <<OLD"), Language.shell) shouldBe
      LineState(List("heredoc:EOF", "root"))
  }

  test("a YAML block scalar in a sequence item ends at the item's next key") {
    val lines  = Seq("  - run: |", "      echo hi", "    shell: bash", "- |", "  text")
    val tokens = Language.yaml.tokenizer.tokenizeAll(lines.mkString("\n"))
    tokens(1) shouldBe IndexedSeq(Token(0, 13, String))
    tokens(2).map(_.kind) shouldBe IndexedSeq(Text, Property, Punctuation, Text, String)
    tokens(4) shouldBe IndexedSeq(Token(0, 6, String))
  }

  test("a YAML quoted string still open continues on the next lines") {
    val lines  = Seq("msg: \"a: b", "  c \\\" # d", "  e\" # f", "k: 'it''s", "  x'", "n: 1")
    val tokens = Language.yaml.tokenizer.tokenizeAll(lines.mkString("\n"))
    tokens(0).map(_.kind) shouldBe IndexedSeq(Property, Punctuation, Text, String)
    tokens(1) shouldBe IndexedSeq(Token(0, 10, String))
    tokens(2) shouldBe IndexedSeq(Token(0, 4, String), Token(4, 5, Text), Token(5, 8, Comment))
    tokens(4) shouldBe IndexedSeq(Token(0, 4, String))
    tokens(5).map(_.kind) shouldBe IndexedSeq(Property, Punctuation, Text, Number)
    endState(lines.take(2), Language.yaml) shouldBe LineState(List("dquote", "root"))
    endState(lines.take(4), Language.yaml) shouldBe LineState(List("squote", "root"))
    endState(lines, Language.yaml) shouldBe LineState(List("plain:0", "root"))
  }

  test("a case pattern's `)` inside a shell command substitution doesn't end it") {
    kinds("x=$(case $a in (y) z;; cases) esac) w", Language.shell) shouldBe
      IndexedSeq(
        "x"      -> Variable,
        "="      -> Operator,
        "$("     -> Variable,
        "case"   -> Keyword,
        " "      -> Text,
        "$a"     -> Variable,
        " "      -> Text,
        "in"     -> Keyword,
        " "      -> Text,
        "("      -> Punctuation,
        "y"      -> Text,
        ")"      -> Punctuation,
        " z"     -> Text,
        ";;"     -> Operator,
        " cases" -> Text,
        ")"      -> Punctuation,
        " "      -> Text,
        "esac"   -> Keyword,
        ")"      -> Variable,
        " w"     -> Text
      )
    endState(Seq("x=$(case $a in", "y) z;;", "esac)"), Language.shell) shouldBe LineState.initial
  }

  // The text of each line's tokens with their kinds, without white space
  private def yamlLines(lines: String*): Seq[Seq[(String, TokenKind)]] = lines
    .zip(Language.yaml.tokenizer.tokenizeAll(lines.mkString("\n")))
    .map { (line, tokens) =>
      tokens.map(t => line.substring(t.start, t.end).trim -> t.kind).filter(_._1.nonEmpty)
    }

  test("a YAML plain scalar over several lines is one string") {
    yamlLines("note: see the", "  42 true", "", "  - \"both\" [x]", "next: 1") shouldBe
      Seq(
        Seq("note"    -> Property, ":" -> Punctuation, "see" -> String, "the" -> String),
        Seq("42 true" -> String),
        Seq(),
        Seq("- \"both\" [x]" -> String),
        Seq("next"           -> Property, ":" -> Punctuation, "1" -> Number)
      )
    // Under a key on its own line, and at the top level, it goes on at its own column
    yamlLines("a:", "  one", "  2").last shouldBe Seq("2" -> String)
    yamlLines("--- one", "2", "---", "3").map(_.map(_._2)) shouldBe
      Seq(Seq(Keyword, String), Seq(String), Seq(Keyword), Seq(Number))
  }

  test("a YAML plain scalar ends at a sibling, a comment, and in a flow") {
    yamlLines("- a", "- 1").last shouldBe Seq("-" -> Punctuation, "1" -> Number)
    yamlLines("- a", "  1", "- 2").map(_.last) shouldBe
      Seq("a" -> String, "1" -> String, "2" -> Number)
    yamlLines("- k: a", "  j: 1").last shouldBe
      Seq("j" -> Property, ":" -> Punctuation, "1" -> Number)
    yamlLines("k: a", "  b c # note", "  1") shouldBe
      Seq(
        Seq("k"   -> Property, ":"    -> Punctuation, "a" -> String),
        Seq("b c" -> String, "# note" -> Comment),
        Seq("1"   -> Number)
      )
    yamlLines("k: a # note", "  1").last shouldBe Seq("1" -> Number)
    // An open bracket, and one that is closed
    yamlLines("k: [a", "  , 1]").last shouldBe
      Seq("," -> Punctuation, "1" -> Number, "]" -> Punctuation)
    yamlLines("k: [a]", "  1").last shouldBe Seq("1" -> Number)
    // A nested key still being typed
    yamlLines("k: a", "  b: 1").last shouldBe
      Seq("b" -> Property, ":" -> Punctuation, "1" -> Number)
  }

  test("a top-level YAML block scalar runs at column 0 up to a document marker") {
    yamlLines("--- |", "key: 1", "", "  # text", "...", "key: 1") shouldBe
      Seq(
        Seq("---"    -> Keyword, "|" -> Operator),
        Seq("key: 1" -> String),
        Seq(),
        Seq("# text" -> String),
        Seq("..."    -> Keyword),
        Seq("key"    -> Property, ":" -> Punctuation, "1" -> Number)
      )
    yamlLines("--- !!str >-", "- 1", "--- 1").map(_.last._2) shouldBe Seq(Operator, String, Number)
    // Under a key on its own line, and after a tag in a sequence
    yamlLines("a:", "  |", "  1", "b: 1").map(_.last._2) shouldBe
      Seq(Punctuation, Operator, String, Number)
    yamlLines("- !!str |", "  1", "- 1").map(_.last._2) shouldBe Seq(Operator, String, Number)
  }

  test("a YAML scalar under a `?` or `:` indicator ends at the next one") {
    yamlLines("? |", "  a: 1", ": - one", "next: 1").map(_.map(_._2)) shouldBe
      Seq(
        Seq(Punctuation, Operator),
        Seq(String),
        Seq(Punctuation, Punctuation, String),
        Seq(Property, Punctuation, Number)
      )
    yamlLines("? a", ": 1").last shouldBe Seq(":" -> Punctuation, "1" -> Number)
  }

  test("a YAML key may contain colons, and an unknown key starts no scalar") {
    yamlLines("Fn::If:", "  - !Ref A", "  - 10").map(_.map(_._2)) shouldBe
      Seq(Seq(Property, Punctuation), Seq(Punctuation, Tag, String), Seq(Punctuation, Number))
    yamlLines("a#b:", "  - 1").last shouldBe Seq("-" -> Punctuation, "1" -> Number)
  }

  test("a YAML flow over several lines keeps its brackets and values") {
    yamlLines("needs: [", "  build,", "  1", "  ]").drop(2) shouldBe
      Seq(Seq("1" -> Number), Seq("]" -> Punctuation))
    yamlLines("[", "a", "]").last shouldBe Seq("]" -> Punctuation)
  }

  test("a YAML plain scalar goes on after a comma or a bracket in its text") {
    yamlLines("d: Fast, simple,", "  true to 1").last shouldBe Seq("true to 1" -> String)
    yamlLines("- deploy ${{ x }}", "  --retries 3").last shouldBe Seq("--retries 3" -> String)
  }

  test("a YAML document marker with CRLF ends a block scalar") {
    yamlLines("--- |\r", "text\r", "--- # next\r", "a: 1\r").map(_.last._2) shouldBe
      Seq(Operator, String, Comment, Number)
  }

  test("a YAML quote after a plain word is part of the scalar") {
    val plain = LineState(List("plain:0", "root"))
    endState(Seq("msg: he said \"no"), Language.yaml) shouldBe plain
    endState(Seq("note: rock 'n roll"), Language.yaml) shouldBe plain
    kinds("[a, 'b]", Language.yaml).map(_._2) shouldBe
      IndexedSeq(Punctuation, String, Punctuation, Text, String)
  }

  test("`case` as a plain word in a shell command substitution doesn't start patterns") {
    endState(Seq("x=$(grep case f)"), Language.shell) shouldBe LineState.initial
    endState(Seq("y=$(echo a=case)"), Language.shell) shouldBe LineState.initial
    kinds("x=$(grep case f) z", Language.shell).last shouldBe (" z" -> Text)
  }

  test("several shell here-documents on one line end in order") {
    val lines = Seq("cat <<A <<-'B'", "a", "A", "\tb", "\tB", "echo")
    endState(lines.take(1), Language.shell) shouldBe
      LineState(List("heredoc:A", "heredoc-:B", "root"))
    endState(lines.take(3), Language.shell) shouldBe LineState(List("heredoc-:B", "root"))
    val tokens = Language.shell.tokenizer.tokenizeAll(lines.mkString("\n"))
    tokens(2) shouldBe IndexedSeq(Token(0, 1, Keyword))
    tokens(3) shouldBe IndexedSeq(Token(0, 2, String))
    tokens(5) shouldBe IndexedSeq(Token(0, 4, Function))
    endState(lines, Language.shell) shouldBe LineState.initial
  }

  test("a slash after a JavaScript condition starts a regular expression") {
    def strings(line: String) = kinds(line, Language.javascript).collect { case (s, String) =>
      s
    }
    strings("if (/x/.test(f(a))) /b\"/.exec(c)") shouldBe Seq("/x/", "/b\"/")
    strings("while ((a) / 2 > (/y/).z) /b/.exec(c)") shouldBe Seq("/y/", "/b/")
    strings("for await (const x of y) /b/.exec(x)") shouldBe Seq("/b/")
    // After other brackets, a slash divides
    strings("(a) / b / c") shouldBe Seq()
    strings("f(a) / b / c") shouldBe Seq()
    strings("x[0] / b / c") shouldBe Seq()
    strings("x.if(a) / b / c") shouldBe Seq()
    // JSX right after a parenthesis
    kinds("if (<A/>)", Language.javascript).map(_._2) shouldBe
      IndexedSeq(Keyword, Text, Punctuation, Tag, Punctuation)
    kinds("if (f(<A b=\"/\" />) && (<></>)) /c/.d", Language.javascript).filter(t =>
      Set(Tag, Property, String)(t._2)
    ) shouldBe
      IndexedSeq(
        "<A"    -> Tag,
        "b"     -> Property,
        "\"/\"" -> String,
        "/>"    -> Tag,
        "<></>" -> Tag,
        "/c/"   -> String
      )
    // One still being typed ends at an unmatched brace
    endState(Seq("if (a({}) {", "}", "}"), Language.javascript) shouldBe LineState.initial
    // A condition over several lines, and one in a template
    endState(Seq("if (a &&", "  f(b)"), Language.javascript) shouldBe
      LineState(List("condition", "root"))
    endState(Seq("if (a &&", "  f(b)) {"), Language.javascript) shouldBe LineState.initial
    endState(Seq("`${() => { if (a) { f(b) } }}`"), Language.javascript) shouldBe LineState.initial
  }

  test("code in an indented Markdown fence drops the fence's indentation") {
    val lines  = Seq("  ```yaml", "  %TAG", "    a: 1", " b: 2", "", "  ```", "text")
    val tokens = Language.markdown.tokenizer.tokenizeAll(lines.mkString("\n"))
    tokens(1) shouldBe IndexedSeq(Token(0, 2, Text), Token(2, 6, Keyword))
    tokens(2).map(_.kind) shouldBe IndexedSeq(Text, Text, Property, Punctuation, Text, Number)
    tokens(3).map(_.kind) shouldBe IndexedSeq(Text, Property, Punctuation, Text, Number)
    tokens(4) shouldBe IndexedSeq()
    tokens(5).map(_.kind) shouldBe IndexedSeq(Punctuation)
    endState(lines, Language.markdown) shouldBe LineState.initial
  }

  test("a line-start Markdown code span with three backticks is not a fence") {
    endState(Seq("```x``` is code"), Language.markdown) shouldBe LineState.initial
  }

  test("Python definitions, decorators, builtins, and comments") {
    kinds("@cache def f(x: int) -> None: # c", Language.python) shouldBe
      IndexedSeq(
        "@cache" -> Tag,
        " "      -> Text,
        "def"    -> Keyword,
        " "      -> Text,
        "f"      -> Function,
        "("      -> Punctuation,
        "x"      -> Identifier,
        ":"      -> Operator,
        " "      -> Text,
        "int"    -> Type,
        ")"      -> Punctuation,
        " "      -> Text,
        "->"     -> Operator,
        " "      -> Text,
        "None"   -> Constant,
        ":"      -> Operator,
        " "      -> Text,
        "# c"    -> Comment
      )
    // An attribute named like a keyword stays an identifier; a raw string keeps its backslashes
    kinds("re.match(r\"\\d+\", s)", Language.python) shouldBe
      IndexedSeq(
        "re"        -> Identifier,
        "."         -> Punctuation,
        "match"     -> Identifier,
        "("         -> Punctuation,
        "r\"\\d+\"" -> String,
        ","         -> Punctuation,
        " "         -> Text,
        "s"         -> Identifier,
        ")"         -> Punctuation
      )
  }

  test("Python f-strings color their fields as code") {
    kinds("f\"a {x + 1:>3} {{b}}\"", Language.python) shouldBe
      IndexedSeq(
        "f\"a "    -> String,
        "{"        -> Punctuation,
        "x"        -> Identifier,
        " "        -> Text,
        "+"        -> Operator,
        " "        -> Text,
        "1"        -> Number,
        ":>"       -> Operator,
        "3"        -> Number,
        "}"        -> Punctuation,
        " {{b}}\"" -> String
      )
    Language.python.tokenizer.tokenizeLine("f'{open", LineState.initial).endState shouldBe
      LineState.initial
  }

  test("Python triple-quoted strings span lines") {
    endState(Seq("x = \"\"\"doc"), Language.python) shouldBe LineState(List("dtriple", "root"))
    kinds("end\"\"\" + y", Language.python, LineState(List("dtriple", "root"))) shouldBe
      IndexedSeq(
        "end\"\"\"" -> String,
        " "         -> Text,
        "+"         -> Operator,
        " "         -> Text,
        "y"         -> Identifier
      )
    endState(Seq("s = f'''{", "a}'''"), Language.python) shouldBe LineState.initial
  }

  test("JavaScript regular expressions follow an operator; division doesn't") {
    kinds("const re = /a\\/b[/]/g; // c", Language.javascript) shouldBe
      IndexedSeq(
        "const"       -> Keyword,
        " "           -> Text,
        "re"          -> Identifier,
        " "           -> Text,
        "="           -> Operator,
        " "           -> Text,
        "/a\\/b[/]/g" -> String,
        ";"           -> Punctuation,
        " "           -> Text,
        "// c"        -> Comment
      )
    kinds("a / b / c", Language.javascript) shouldBe
      IndexedSeq(
        "a" -> Identifier,
        " " -> Text,
        "/" -> Operator,
        " " -> Text,
        "b" -> Identifier,
        " " -> Text,
        "/" -> Operator,
        " " -> Text,
        "c" -> Identifier
      )
  }

  test("JavaScript template literals color splices and span lines") {
    kinds("`a ${b + `c`}`", Language.javascript) shouldBe
      IndexedSeq(
        "`a " -> String,
        "${"  -> Punctuation,
        "b"   -> Identifier,
        " "   -> Text,
        "+"   -> Operator,
        " "   -> Text,
        "`c`" -> String,
        "}"   -> Punctuation,
        "`"   -> String
      )
    endState(Seq("const q = `select ${x}"), Language.javascript) shouldBe
      LineState(List("template", "root"))
    endState(Seq("const q = `a", "b`;"), Language.javascript) shouldBe LineState.initial
    endState(Seq("/* a", "b */"), Language.javascript) shouldBe LineState.initial
  }

  test("TypeScript keywords and types; a property named like a keyword stays an identifier") {
    kinds("interface User { readonly name: string }", Language.typescript) shouldBe
      IndexedSeq(
        "interface" -> Keyword,
        " "         -> Text,
        "User"      -> Type,
        " "         -> Text,
        "{"         -> Punctuation,
        " "         -> Text,
        "readonly"  -> Keyword,
        " "         -> Text,
        "name"      -> Identifier,
        ":"         -> Operator,
        " "         -> Text,
        "string"    -> Type,
        " "         -> Text,
        "}"         -> Punctuation
      )
    kinds("event.type", Language.typescript) shouldBe
      IndexedSeq("event" -> Identifier, "." -> Punctuation, "type" -> Identifier)
  }

  test("JSX tags color as tags, apart from TypeScript generics") {
    kinds("return <div className=\"a\">{n}</div>", Language.typescript) shouldBe
      IndexedSeq(
        "return"    -> Keyword,
        " "         -> Text,
        "<div"      -> Tag,
        " "         -> Text,
        "className" -> Property,
        "="         -> Operator,
        "\"a\""     -> String,
        ">"         -> Tag,
        "{"         -> Punctuation,
        "n"         -> Identifier,
        "}"         -> Punctuation,
        "</div>"    -> Tag
      )
    kinds("useState<number>(0)", Language.typescript) shouldBe
      IndexedSeq(
        "useState" -> Identifier,
        "<"        -> Operator,
        "number"   -> Type,
        ">"        -> Operator,
        "("        -> Punctuation,
        "0"        -> Number,
        ")"        -> Punctuation
      )
    kinds("(<a><b></b></a><c/>", Language.javascript) shouldBe
      IndexedSeq("(" -> Punctuation, "<a><b></b></a><c/>" -> Tag)
  }

  test("Java annotations, primitive types, numbers, and text blocks") {
    kinds("@Override public int size() { return 0x1FL; }", Language.java) shouldBe
      IndexedSeq(
        "@Override" -> Tag,
        " "         -> Text,
        "public"    -> Keyword,
        " "         -> Text,
        "int"       -> Type,
        " "         -> Text,
        "size"      -> Identifier,
        "()"        -> Punctuation,
        " "         -> Text,
        "{"         -> Punctuation,
        " "         -> Text,
        "return"    -> Keyword,
        " "         -> Text,
        "0x1FL"     -> Number,
        ";"         -> Punctuation,
        " "         -> Text,
        "}"         -> Punctuation
      )
    endState(Seq("String s = \"\"\""), Language.java) shouldBe LineState(List("textblock", "root"))
    endState(Seq("String s = \"\"\"", "  a \"quoted\" b", "  \"\"\";"), Language.java) shouldBe
      LineState.initial
    // Java block comments don't nest
    endState(Seq("/* a /* b */"), Language.java) shouldBe LineState.initial
  }

  test("Kotlin functions and string templates") {
    kinds("fun greet(name: String) = \"Hi, $name ${name.length}\"", Language.kotlin) shouldBe
      IndexedSeq(
        "fun"    -> Keyword,
        " "      -> Text,
        "greet"  -> Function,
        "("      -> Punctuation,
        "name"   -> Identifier,
        ":"      -> Operator,
        " "      -> Text,
        "String" -> Type,
        ")"      -> Punctuation,
        " "      -> Text,
        "="      -> Operator,
        " "      -> Text,
        "\"Hi, " -> String,
        "$name"  -> Variable,
        " "      -> String,
        "${"     -> Punctuation,
        "name"   -> Identifier,
        "."      -> Punctuation,
        "length" -> Identifier,
        "}"      -> Punctuation,
        "\""     -> String
      )
    endState(Seq("val s = \"open ${x"), Language.kotlin) shouldBe LineState.initial
    endState(Seq("val s = \"\"\"a $x"), Language.kotlin) shouldBe LineState(List("triple", "root"))
    endState(Seq("/* a /* b */"), Language.kotlin) shouldBe LineState(List("comment", "root"))
  }

  test("names that look like soft keywords stay identifiers") {
    def words(line: String, lang: Language) = kinds(line, lang).filterNot(_._2 == Text)
    words("from . import views", Language.python) shouldBe
      IndexedSeq("from" -> Keyword, "." -> Punctuation, "import" -> Keyword, "views" -> Identifier)
    words("match = re.search(p, s)", Language.python).take(2) shouldBe
      IndexedSeq("match" -> Identifier, "=" -> Operator)
    words("if match:", Language.python) shouldBe
      IndexedSeq("if" -> Keyword, "match" -> Identifier, ":" -> Operator)
    words("match x:", Language.python).head shouldBe ("match" -> Keyword)
    words("for (const type of types)", Language.typescript) shouldBe
      IndexedSeq(
        "for"   -> Keyword,
        "("     -> Punctuation,
        "const" -> Keyword,
        "type"  -> Keyword,
        "of"    -> Keyword,
        "types" -> Identifier,
        ")"     -> Punctuation
      )
    words("val data = record", Language.kotlin) shouldBe
      IndexedSeq("val" -> Keyword, "data" -> Identifier, "=" -> Operator, "record" -> Identifier)
    words("data class A", Language.kotlin) shouldBe
      IndexedSeq("data" -> Keyword, "class" -> Keyword, "A" -> Type)
    words("fun String.isEmail()", Language.kotlin) shouldBe
      IndexedSeq(
        "fun"     -> Keyword,
        "String"  -> Type,
        "."       -> Punctuation,
        "isEmail" -> Function,
        "()"      -> Punctuation
      )
    words("Record record = find();", Language.java).take(2) shouldBe
      IndexedSeq("Record" -> Type, "record" -> Identifier)
    words("record Point(int x)", Language.java).take(2) shouldBe
      IndexedSeq("record" -> Keyword, "Point" -> Type)
  }

  test("a JSX tag at the start of a line is a tag") {
    kinds("<App title=\"a\" />", Language.javascript) shouldBe
      IndexedSeq(
        "<App"  -> Tag,
        " "     -> Text,
        "title" -> Property,
        "="     -> Operator,
        "\"a\"" -> String,
        " "     -> Text,
        "/>"    -> Tag
      )
    kinds("<>", Language.javascript) shouldBe IndexedSeq("<>" -> Tag)
    endState(Seq("const q = `a", "<b>`;"), Language.javascript) shouldBe LineState.initial
  }

  // The tokens of each line, without whitespace
  private def colored(lines: Seq[String]): Seq[Seq[(String, TokenKind)]] =
    val text = lines.mkString("\n")
    Language
      .typescript
      .tokenizer
      .tokenizeAll(text)
      .zip(lines)
      .map((ts, line) =>
        ts.map(t => line.substring(t.start, t.end) -> t.kind).filterNot(_._1.isBlank)
      )

  test("text between JSX tags is text, up to the closing tag") {
    kinds("return <p>Don't stop for {name}, ok&nbsp;?</p>;", Language.javascript).drop(2) shouldBe
      IndexedSeq(
        "<p>"             -> Tag,
        "Don't stop for " -> Text,
        "{"               -> Punctuation,
        "name"            -> Identifier,
        "}"               -> Punctuation,
        ", ok"            -> Text,
        "&nbsp;"          -> Constant,
        "?"               -> Text,
        "</p>"            -> Tag,
        ";"               -> Punctuation
      )
    colored(
      Seq(
        "return (",
        "  <div>",
        "    Read this if new",
        "    <Button",
        "      kind=\"a\"",
        "    >",
        "      for you",
        "    </Button>",
        "    {items.map(i => (",
        "      <li>",
        "        import {i}",
        "      </li>",
        "    ))}",
        "    <br /> return",
        "  </div>",
        ");"
      )
    ).map(_.map((s, k) => s"${s.trim}:${k}").mkString(" ")) shouldBe
      Seq(
        "return:Keyword (:Punctuation",
        "<div>:Tag",
        "Read this if new:Text",
        "<Button:Tag",
        "kind:Property =:Operator \"a\":String",
        ">:Tag",
        "for you:Text",
        "</Button>:Tag",
        "{:Punctuation items:Identifier .:Punctuation map:Identifier (:Punctuation i:Identifier " +
          "=>:Operator (:Punctuation",
        "<li>:Tag",
        "import:Text {:Punctuation i:Identifier }:Punctuation",
        "</li>:Tag",
        "))}:Punctuation",
        "<br:Tag />:Tag return:Text",
        "</div>:Tag",
        ");:Punctuation"
      )
    endState(Seq("const a = <>", "  if", "</>"), Language.javascript) shouldBe LineState.initial
  }

  test("an outermost JSX tag colors its attributes and text across lines") {
    val tag = Seq("onClick={() => {", "f(1)", "}}", "// a > b", "kind='a'", "disabled")
    Seq(
      Seq("return (", "  <Button"),
      Seq("<Button"),
      Seq("  <Button"),
      Seq("const a = <Button size={1}"),
      Seq("const a = b ? c : <Button"),
      Seq("f(<Button"),
      Seq("if (x) {", "  <Button")
    ).foreach { open =>
      val lines = open ++ tag ++ Seq(">", "Save if new", "</Button>", "return")
      val ts    = colored(lines).drop(open.size)
      ts shouldBe
        Seq(
          Seq(
            "onClick" -> Property,
            "="       -> Operator,
            "{()"     -> Punctuation,
            "=>"      -> Operator,
            "{"       -> Punctuation
          ),
          Seq("f"           -> Identifier, "(" -> Punctuation, "1" -> Number, ")" -> Punctuation),
          Seq("}}"          -> Punctuation),
          Seq("// a > b"    -> Comment),
          Seq("kind"        -> Property, "="   -> Operator, "'a'"  -> String),
          Seq("disabled"    -> Property),
          Seq(">"           -> Tag),
          Seq("Save if new" -> Text),
          Seq("</Button>"   -> Tag),
          Seq("return"      -> Keyword)
        )
      // Text on the line that ends the tag
      colored(open ++ Seq("kind='a'>Save", "if", "</Button>", "return")).drop(open.size) shouldBe
        Seq(
          Seq("kind" -> Property, "=" -> Operator, "'a'" -> String, ">" -> Tag, "Save" -> Text),
          Seq("if"   -> Text),
          Seq("</Button>" -> Tag),
          Seq("return"    -> Keyword)
        )
      colored(open ++ Seq("kind='a'", "/>", "return")).takeRight(2) shouldBe
        Seq(Seq("/>" -> Tag), Seq("return" -> Keyword))
    }
  }

  test("a template literal in an outermost JSX tag spans lines") {
    val lines = Seq("return <span className={`a ${", "  b ? 'x' : 'y'", "}`}>", "Hi", "</span>;")
    colored(lines :+ "return").takeRight(4) shouldBe
      Seq(
        Seq("}"       -> Punctuation, "`" -> String, "}" -> Punctuation, ">" -> Tag),
        Seq("Hi"      -> Text),
        Seq("</span>" -> Tag, ";"         -> Punctuation),
        Seq("return"  -> Keyword)
      )
  }

  test("text follows a multi-line JSX tag whose last attribute has a parenthesis") {
    Seq(
      "onClick={() => (open ? close() : show())}>",
      "onClick={x => (x)}>",
      "disabled={n > (max)}>",
      "className='list'>{items.map((item) => (item))}"
    ).foreach { last =>
      colored(Seq("return (", "<Button", last, "Don't save if new", "</Button>", "return"))
        .takeRight(3) shouldBe
        Seq(Seq("Don't save if new" -> Text), Seq("</Button>" -> Tag), Seq("return" -> Keyword))
    }
  }

  test("a cast in an attribute of a multi-line JSX tag doesn't start text") {
    val lines = Seq("return (", "<Button", "onClick={() => {", "const w = <any>window;")
    colored(lines :+ "return").last shouldBe Seq("return" -> Keyword)
    colored(lines ++ Seq("}}>Save", "if", "</Button>")).takeRight(3) shouldBe
      Seq(
        Seq("}}"        -> Punctuation, ">" -> Tag, "Save" -> Text),
        Seq("if"        -> Text),
        Seq("</Button>" -> Tag)
      )
  }

  test("a comparison or type parameter that looks like an open JSX tag ends soon") {
    // The state after each, and the line that follows, are plain code
    Seq(
      Seq("if (a <b"),
      Seq("while (i <n && j <m"),
      Seq("const ok = a <b"),
      Seq("const c = a", "  <b;"),
      Seq("const c = a", "  <b", "const d = 1;"),
      Seq("const c = a", "  <b", "f()"),
      Seq("const c = a", "  <b", "x => 1"),
      Seq("const c = a", "  <b", "const d = e > f"),
      Seq("const f = <T extends {", "  a: string", "}>(x: T) => x"),
      Seq("const f = <T extends A", "  = Map<A, B>>(x: T) => x"),
      Seq("const f = <T extends Item", ">(x: T) => x"),
      Seq("const f = <", "  T,", ">(x: T) => x"),
      Seq("const f = <T,", "  U>(x: T) => x")
    ).foreach { lines =>
      val stack = endState(lines, Language.typescript).stack
      stack.exists(_.startsWith("jsx")) shouldBe false
      colored(lines :+ "return").last shouldBe Seq("return" -> Keyword)
    }
    // At worst, names up to the next punctuation have the wrong color
    colored(Seq("{", "  a", "  <b", "c", "}", "return")).takeRight(2) shouldBe
      Seq(Seq("}" -> Punctuation), Seq("return" -> Keyword))
  }

  test("a TypeScript cast or type parameter doesn't start JSX text") {
    Seq(
      "const w = <any>window;",
      "const w = <Options>{",
      "const id = <T>(x: T) => x;",
      "const id = <T>(x: T) =>",
      "  <T>(x: T): Box<T>",
      "const f = <T extends Item>(x: T): Array<T>",
      "const f = <T,>(x: T): Array<T>",
      "type F = <T = unknown>(url: string) => Promise<T>",
      "  <const T>(x: T): Box<T>",
      "if (a <b && b> c)"
    ).foreach { line =>
      endState(Seq(line), Language.typescript).stack.contains("jsxtext") shouldBe false
      // The next line is still code
      colored(Seq(line, "return")).last shouldBe Seq("return" -> Keyword)
    }
    kinds("const w = <any>window;", Language.typescript).takeRight(2) shouldBe
      IndexedSeq("window" -> Identifier, ";" -> Punctuation)
  }

  test("a JSX tag inside an element keeps its state across lines") {
    // Each ends with the text of the outer element, then code
    Seq(
      Seq("{items.map((i) => (", "  <li", "key={i.id}", ">", "Don't stop", "</li>", "))}"),
      Seq("{items.map((i) => (", "  <li onClick={() => {", "select(i)", "}}>", "x</li>", "))}"),
      Seq("<b>x</b><a", "href='u'", ">", "y", "</a>"),
      Seq("<Table<Row> rows={rows} />"),
      Seq("<Table<Map<string, Row>> rows={rows} />"),
      Seq("<Foo", "// map a -> b", "/* x > y */", "a='b'", "/>"),
      Seq("<path d=\"M10 10", "L20 20\" />")
    ).foreach { lines =>
      val ts = colored(Seq("return <div>") ++ lines ++ Seq("read if new", "</div>", "return"))
      ts.takeRight(3) shouldBe
        Seq(Seq("read if new" -> Text), Seq("</div>" -> Tag), Seq("return" -> Keyword))
    }
    colored(Seq("<div>", "{items.map((i) => (", "  <li", "key={i.id}", ">", "Don't stop"))
      .last shouldBe
      Seq("Don't stop" -> Text)
    colored(Seq("<div>", "<Foo", "// map a -> b")).last shouldBe Seq("// map a -> b" -> Comment)
    endState(Seq("const a = <Select<Option> options={opts} />"), Language.typescript) shouldBe
      LineState.initial
  }

  test("code after an unclosed JSX tag recovers at the next closing brace") {
    endState(Seq("function f() {", "  return <b>", "}", "return"), Language.javascript) shouldBe
      LineState.initial
  }

  test("XML tags, attributes, entities, and comments") {
    kinds("<?xml version=\"1.0\"?><a b='c'>x &amp; y</a><!-- n -->", Language.xml) shouldBe
      IndexedSeq(
        "<?xml"      -> Tag,
        " "          -> Text,
        "version"    -> Property,
        "="          -> Operator,
        "\"1.0\""    -> String,
        "?><a"       -> Tag,
        " "          -> Text,
        "b"          -> Property,
        "="          -> Operator,
        "'c'"        -> String,
        ">"          -> Tag,
        "x "         -> Text,
        "&amp;"      -> Constant,
        " y"         -> Text,
        "</a>"       -> Tag,
        "<!-- n -->" -> Comment
      )
    endState(Seq("<a", "  b=\"1\""), Language.xml) shouldBe LineState(List("tag", "root"))
    endState(Seq("<a", "  b=\"1\">"), Language.xml) shouldBe LineState.initial
    endState(Seq("<![CDATA[ <x>"), Language.xml) shouldBe LineState(List("cdata", "root"))
    endState(Seq("<!-- a", "b -->"), Language.xml) shouldBe LineState.initial
  }

  test("HTML colors <script> as JavaScript and <style> as CSS") {
    kinds("<script>let a = 1</script><b>", Language.html) shouldBe
      IndexedSeq(
        "<script>"     -> Tag,
        "let"          -> Keyword,
        " "            -> Text,
        "a"            -> Identifier,
        " "            -> Text,
        "="            -> Operator,
        " "            -> Text,
        "1"            -> Number,
        "</script><b>" -> Tag
      )
    kinds("<STYLE type=\"text/css\">p { color: red }</STYLE>", Language.html) shouldBe
      IndexedSeq(
        "<STYLE"       -> Tag,
        " "            -> Text,
        "type"         -> Property,
        "="            -> Operator,
        "\"text/css\"" -> String,
        ">"            -> Tag,
        "p"            -> Tag,
        " "            -> Text,
        "{"            -> Punctuation,
        " "            -> Text,
        "color"        -> Property,
        ":"            -> Punctuation,
        " "            -> Text,
        "red"          -> Identifier,
        " "            -> Text,
        "}"            -> Punctuation,
        "</STYLE>"     -> Tag
      )
    // The embedded language's state stays on the stack across lines
    val open = Seq("<script>", "/* note")
    endState(open, Language.html) shouldBe LineState(
      List("comment", "root", "embed:script", "root")
    )
    endState(open ++ Seq("*/ f()", "</script>"), Language.html) shouldBe LineState.initial
    // `<scripts>` is an ordinary tag
    endState(Seq("<scripts>"), Language.html) shouldBe LineState.initial
  }

  test("CSS selectors, declarations, and at-rules") {
    kinds(".btn:hover > a { margin: -2px 0 !important; }", Language.css) shouldBe
      IndexedSeq(
        ".btn"       -> Type,
        ":hover"     -> Keyword,
        " "          -> Text,
        ">"          -> Operator,
        " "          -> Text,
        "a"          -> Tag,
        " "          -> Text,
        "{"          -> Punctuation,
        " "          -> Text,
        "margin"     -> Property,
        ":"          -> Punctuation,
        " "          -> Text,
        "-2px"       -> Number,
        " "          -> Text,
        "0"          -> Number,
        " "          -> Text,
        "!important" -> Keyword,
        ";"          -> Punctuation,
        " "          -> Text,
        "}"          -> Punctuation
      )
    kinds(
      "--accent: var(--uni-blue, #0b6bcb);",
      Language.css,
      LineState(List("block", "root"))
    ) shouldBe
      IndexedSeq(
        "--accent"   -> Variable,
        ":"          -> Punctuation,
        " "          -> Text,
        "var"        -> Function,
        "("          -> Punctuation,
        "--uni-blue" -> Variable,
        ","          -> Punctuation,
        " "          -> Text,
        "#0b6bcb"    -> Number,
        ");"         -> Punctuation
      )
    // `@media` holds rules; `@font-face` holds declarations
    endState(Seq("@media (max-width: 600px) {", "  p {"), Language.css) shouldBe
      LineState(List("block", "rules", "root"))
    endState(Seq("@media print {", "  p { color: red }", "}"), Language.css) shouldBe
      LineState.initial
    endState(Seq("@font-face {"), Language.css) shouldBe LineState(List("block", "root"))
  }

  test("HTML unquoted attribute values and closing tags after wide characters") {
    kinds("<input type=text>", Language.html) shouldBe
      IndexedSeq(
        "<input" -> Tag,
        " "      -> Text,
        "type"   -> Property,
        "="      -> Operator,
        "text"   -> String,
        ">"      -> Tag
      )
    kinds("<a href=/docs/>", Language.html).map(_._1) shouldBe
      IndexedSeq("<a", " ", "href", "=", "/docs/", ">")
    // `İ` lowercases to two characters; the closing tag must still be found at its own index
    val line = "<script>x=\"İİİİ\"</SCRIPT>"
    val lt   = Language.html.tokenizer.tokenizeLine(line, LineState.initial)
    lt.endState shouldBe LineState.initial
    line.substring(lt.tokens.last.start, lt.tokens.last.end) shouldBe "</SCRIPT>"
  }

  test("CSS media words are whole words, and @media nested in a block holds declarations") {
    kinds("@media (orientation: landscape) and (x) {", Language.css)
      .filter(_._2 == Keyword)
      .map(_._1) shouldBe IndexedSeq("@media", "and")
    val nested = Seq(".a {", "  @media (x) {")
    endState(nested, Language.css) shouldBe LineState(List("block", "block", "root"))
    kinds("color: red;", Language.css, LineState(List("block", "block", "root"))).take(
      2
    ) shouldBe IndexedSeq("color" -> Property, ":" -> Punctuation)
    endState(nested ++ Seq("    color: red;", "  }", "}"), Language.css) shouldBe LineState.initial
  }

  test("CSS nested selectors color as selectors") {
    val block                                  = LineState(List("block", "root"))
    def colored(line: String, kind: TokenKind) = kinds(line, Language.css, block)
      .filter(_._2 == kind)
      .map(_._1)
    kinds("  a:hover { color: red }", Language.css, block) shouldBe
      IndexedSeq(
        "  "     -> Text,
        "a"      -> Tag,
        ":hover" -> Keyword,
        " "      -> Text,
        "{"      -> Punctuation,
        " "      -> Text,
        "color"  -> Property,
        ":"      -> Punctuation,
        " "      -> Text,
        "red"    -> Identifier,
        " "      -> Text,
        "}"      -> Punctuation
      )
    colored("  &:hover > a, .b[href^=\"x{\"] li {", Tag) shouldBe IndexedSeq("a", "li")
    colored("  &:hover > a, .b[href^=\"x{\"] li {", Type) shouldBe IndexedSeq(".b")
    colored("  color: red; p:hover { top: 0 } margin: 0", Tag) shouldBe IndexedSeq("p")
    colored("  color: red; p:hover { top: 0 } margin: 0", Property) shouldBe
      IndexedSeq("color", "top", "margin")
    // Declarations stay declarations
    colored("  a: b; content: \"{\"; --x: {", Tag) shouldBe IndexedSeq.empty
    colored("  color: red } a {", Property) shouldBe IndexedSeq("color")
    // The nested block closes like any other
    endState(Seq(".x {", "  a:hover {", "    top: 0", "  }"), Language.css) shouldBe block
    endState(Seq(".x {", "  a { b { top: 0 } }", "}"), Language.css) shouldBe LineState.initial
  }

  test("TOML tables, keys, values, and multi-line arrays and strings") {
    kinds("[server.http]", Language.toml) shouldBe IndexedSeq("[server.http]" -> Tag)
    kinds("a.\"b c\" = 1979-05-27T07:32:00Z # d", Language.toml) shouldBe
      IndexedSeq(
        "a.\"b c\""            -> Property,
        " "                    -> Text,
        "="                    -> Operator,
        " "                    -> Text,
        "1979-05-27T07:32:00Z" -> Number,
        " "                    -> Text,
        "# d"                  -> Comment
      )
    kinds("p = { x = 1, y = true }", Language.toml) shouldBe
      IndexedSeq(
        "p"    -> Property,
        " "    -> Text,
        "="    -> Operator,
        " "    -> Text,
        "{"    -> Punctuation,
        " "    -> Text,
        "x"    -> Property,
        " "    -> Text,
        "="    -> Operator,
        " "    -> Text,
        "1"    -> Number,
        ","    -> Punctuation,
        " "    -> Text,
        "y"    -> Property,
        " "    -> Text,
        "="    -> Operator,
        " "    -> Text,
        "true" -> Constant,
        " "    -> Text,
        "}"    -> Punctuation
      )
    // A line inside a multi-line array is not a table header
    val array = Seq("xs = [", "  [1, 2],")
    endState(array, Language.toml) shouldBe LineState(List("array", "root"))
    kinds("  [1, 2],", Language.toml, LineState(List("array", "root")))
      .map(_._2)
      .contains(Tag) shouldBe
      false
    endState(array :+ "]", Language.toml) shouldBe LineState.initial
    endState(Seq("s = \"\"\"", "a", "\"\"\""), Language.toml) shouldBe LineState.initial
  }

  test("INI sections, keys, values, and comments") {
    kinds("[core]", Language.ini) shouldBe IndexedSeq("[core]" -> Tag)
    kinds("name = x ; c", Language.ini) shouldBe
      IndexedSeq(
        "name" -> Property,
        " "    -> Text,
        "="    -> Operator,
        " "    -> Text,
        "x"    -> String,
        " "    -> Text,
        "; c"  -> Comment
      )
    kinds("debug: on", Language.ini).last shouldBe ("on" -> Constant)
    kinds("# c", Language.ini) shouldBe IndexedSeq("# c" -> Comment)
  }

  test("built-in languages are found by name and alias") {
    Seq(
      "scala",
      "yaml",
      "yml",
      "markdown",
      "md",
      "shell",
      "sh",
      "bash",
      "python",
      "py",
      "javascript",
      "js",
      "jsx",
      "typescript",
      "ts",
      "tsx",
      "java",
      "kotlin",
      "kt",
      "html",
      "htm",
      "xml",
      "svg",
      "css",
      "toml",
      "ini",
      "cfg"
    ).foreach { name =>
      Language.builtIn.contains(name) shouldBe true
    }
    Language.builtIn("md") shouldBe Language.markdown
    Language.builtIn("tsx") shouldBe Language.typescript
  }

  test("a custom language defined by rules colors its own syntax") {
    val dotenv = Language("dotenv")
      .withTokenizer(
        RuleTokenizer(
          SyntaxState(
            "root",
            Seq(
              SyntaxRule("#.*", Comment),
              SyntaxRule.groups("([A-Za-z_][A-Za-z0-9_]*)(=)", Property, Operator),
              SyntaxRule("\"[^\"]*\"", String)
            )
          )
        )
      )
      .withLineComment("#")
    kinds("PORT=\"8080\" # c", dotenv) shouldBe
      IndexedSeq(
        "PORT"     -> Property,
        "="        -> Operator,
        "\"8080\"" -> String,
        " "        -> Text,
        "# c"      -> Comment
      )
  }

  test("a rule's pattern may start with a flag and hold alternatives") {
    val lang = Language("flags").withTokenizer(
      RuleTokenizer(SyntaxState("root", Seq(SyntaxRule("(?i)on|off", Constant))))
    )
    kinds("a ON Off", lang) shouldBe
      IndexedSeq("a " -> Text, "ON" -> Constant, " " -> Text, "Off" -> Constant)
  }

  test("toHtml wraps tokens in uni-code classes and escapes HTML") {
    SyntaxHighlighter.toHtml("select '<b>'\n-- &", Language.sql) shouldBe
      "<span class=\"uni-code-keyword\">select</span> <span class=\"uni-code-string\">'&lt;b&gt;'</span>\n" +
      "<span class=\"uni-code-comment\">-- &amp;</span>"
  }

  test("plain text is one text token per line") {
    Tokenizer.plain.tokenizeAll("a\n\nb") shouldBe
      IndexedSeq(IndexedSeq(Token(0, 1, Text)), IndexedSeq.empty, IndexedSeq(Token(0, 1, Text)))
  }

end SyntaxHighlighterTest
