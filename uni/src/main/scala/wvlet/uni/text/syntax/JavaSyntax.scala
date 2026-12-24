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

/** Rules shared by Java and Kotlin */
private[syntax] object JvmRules:
  val ident = "[A-Za-z_$][A-Za-z0-9_$]*"

  val number: SyntaxRule = SyntaxRule(
    "(?:0[xX][0-9a-fA-F_]+|0[bB][01_]+|(?:[0-9][0-9_]*(?:\\.[0-9][0-9_]*)?|\\.[0-9][0-9_]*)(?:[eE][-+]?[0-9]+)?)[uU]?[lLfFdD]?",
    Number
  )

  val annotation: SyntaxRule = SyntaxRule(s"@${ident}(?:\\.${ident})${Loops.any}", Tag)
  val char: SyntaxRule       = SyntaxRule(s"${Loops.quoted('\'')}'", String)

  // One character at a time, so a comment right after an operator (`a+// x`) still starts
  val operators: Seq[SyntaxRule] = Seq(
    SyntaxRule("[-+*/%<>=!|&^~:?]", Operator),
    SyntaxRule("[(),.;\\[\\]{}]", Punctuation)
  )

  def word(keywords: Set[String], types: Set[String])(w: String): TokenKind =
    if keywords(w) then
      Keyword
    else if w == "true" || w == "false" || w == "null" then
      Constant
    else if types(w) || w.charAt(0).isUpper then
      Type
    else
      Identifier

  def blockComment(nested: Boolean): SyntaxState = SyntaxState(
    "comment",
    (
      if nested then
        Seq(SyntaxRule("/\\*", Comment).push("comment"))
      else
        Seq.empty
    ) ++ Seq(SyntaxRule("\\*/", Comment).pop, SyntaxRule("[^*/]+", Comment)),
    Comment
  )

end JvmRules

/** Java, with text blocks (`"""`) */
private[syntax] object JavaSyntax:
  import JvmRules.*

  private val keywords: Set[String] =
    """abstract assert break case catch class continue default do else enum extends final
      |finally for if implements import instanceof interface new non-sealed package permits
      |private protected public return sealed static strictfp super switch
      |synchronized this throw throws transient try var void volatile while yield"""
      .stripMargin
      .split("\\s+")
      .toSet

  private val types: Set[String] = Set(
    "boolean",
    "byte",
    "char",
    "double",
    "float",
    "int",
    "long",
    "short"
  )

  private val code: Seq[SyntaxRule] =
    Seq(
      SyntaxRule("//.*", Comment),
      SyntaxRule("/\\*", Comment).push("comment"),
      SyntaxRule("\"\"\"", String).push("textblock"),
      SyntaxRule(s"${Loops.quoted('"')}\"?", String),
      char,
      number,
      annotation,
      SyntaxRule.groups(s"(class|interface|enum|record)(\\s+)(${ident})", Keyword, Text, Type),
      SyntaxRule.groups(s"(\\.)(${ident})", Punctuation, Identifier),
      SyntaxRule.classify(s"non-sealed|${ident}")(word(keywords, types))
    ) ++ operators

  val language: Language = Language(
    "java",
    RuleTokenizer(
      SyntaxState("root", code),
      SyntaxState(
        "textblock",
        Seq(
          SyntaxRule("\"\"\"", String).pop,
          SyntaxRule("\\\\.", String),
          SyntaxRule("[^\"\\\\]+", String)
        ),
        String
      ),
      blockComment(nested = false)
    ),
    lineComment = Some("//"),
    closingPairs = Language.defaultClosingPairs('"')
  )

end JavaSyntax

/** Kotlin, with string templates (`$x`, `${...}`) and nested block comments */
private[syntax] object KotlinSyntax:
  import JvmRules.*

  // Soft keywords that often name variables, such as `data`, `value`, and `field`, stay identifiers
  private val keywords: Set[String] =
    """abstract actual annotation as break catch class companion const constructor continue
      |crossinline do else enum expect external final finally for fun if import in infix
      |inline inner interface internal is lateinit noinline object open operator override
      |package private protected public reified return sealed super suspend tailrec this throw try
      |typealias typeof val var vararg when where while""".stripMargin.split("\\s+").toSet

  private val code: Seq[SyntaxRule] =
    Seq(
      SyntaxRule("//.*", Comment),
      SyntaxRule("/\\*", Comment).push("comment"),
      SyntaxRule("\"\"\"", String).push("triple"),
      SyntaxRule("\"", String).push("string"),
      char,
      number,
      annotation,
      SyntaxRule.groups(
        s"(fun)(\\s+)(${ident})(\\.)(${ident})",
        Keyword,
        Text,
        Type,
        Punctuation,
        Function
      ),
      SyntaxRule.groups(s"(fun)(\\s+)(${ident})", Keyword, Text, Function),
      SyntaxRule.groups("(data|value)(\\s+)(class)", Keyword, Text, Keyword),
      SyntaxRule.groups(s"(class|interface|object|typealias)(\\s+)(${ident})", Keyword, Text, Type),
      SyntaxRule.groups(s"(\\.)(${ident})", Punctuation, Identifier),
      SyntaxRule.classify(ident)(word(keywords, Set.empty)),
      SyntaxRule("`[^`]+`", Identifier)
    ) ++ operators

  private val templates: Seq[SyntaxRule] = Seq(
    SyntaxRule("\\$\\{", Punctuation).push("splice"),
    SyntaxRule(s"\\$$${ident}", Variable)
  )

  val language: Language = Language(
    "kotlin",
    LineScopedTokenizer(
      RuleTokenizer(
        SyntaxState("root", code),
        SyntaxState(
          "splice",
          Seq(SyntaxRule("\\{", Punctuation).push("splice"), SyntaxRule("\\}", Punctuation).pop) ++
            code
        ),
        SyntaxState(
          "string",
          Seq(SyntaxRule("\"", String).pop, SyntaxRule("\\\\.", String)) ++ templates ++
            Seq(SyntaxRule("[^\"\\\\$]+", String)),
          String
        ),
        SyntaxState(
          "triple",
          Seq(SyntaxRule("\"{3,}", String).pop) ++ templates ++ Seq(SyntaxRule("[^\"$]+", String)),
          String
        ),
        blockComment(nested = true)
      ),
      Set("string")
    ),
    lineComment = Some("//"),
    closingPairs = Language.defaultClosingPairs('"')
  )

end KotlinSyntax
