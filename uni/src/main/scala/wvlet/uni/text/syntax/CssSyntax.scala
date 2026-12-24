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
  * CSS. Selectors color as tags (elements) and types (classes and ids); inside a `{...}` block,
  * property names color as properties. `@media`, `@supports`, and similar at-rules hold rules;
  * other at-rules, such as `@font-face`, hold declarations.
  */
private[syntax] object CssSyntax:
  private val name = "-?[A-Za-z_][A-Za-z0-9_-]*"

  private val common: Seq[SyntaxRule] = Seq(
    SyntaxRule("/\\*", Comment).push("comment"),
    SyntaxRule(s"${Loops.quoted('"')}\"?", String),
    SyntaxRule(s"${Loops.quoted('\'')}'?", String)
  )

  // `@media` and similar hold what their parent holds: rules at the top, declarations in a block
  private def atRules(nested: String): Seq[SyntaxRule] = Seq(
    SyntaxRule("@(?:media|supports|container|layer|document|scope|starting-style)", Keyword).push(
      nested
    ),
    SyntaxRule("@[A-Za-z-]+", Keyword).push("atdecls")
  )

  private val mediaWords: Set[String] = Set("and", "or", "not", "only")

  private val selectors: Seq[SyntaxRule] =
    common ++ atRules("atrules") ++
      Seq(
        SyntaxRule("\\{", Punctuation).push("block"),
        SyntaxRule(s"[.#]${name}", Type),
        SyntaxRule(s"::?${name}", Keyword),
        SyntaxRule("\\[[^\\]]*\\]?", Property),
        SyntaxRule(s"${name}|\\*", Tag),
        SyntaxRule("[>+~&]", Operator),
        SyntaxRule("[(),]", Punctuation)
      )

  private def values(word: String => TokenKind): Seq[SyntaxRule] = Seq(
    SyntaxRule("!\\s*important", Keyword),
    SyntaxRule("#[0-9a-fA-F]{3,8}", Number),
    SyntaxRule(
      "[-+]?(?:[0-9]+(?:\\.[0-9]+)?|\\.[0-9]+)(?:[eE][-+]?[0-9]+)?(?:[A-Za-z]+|%)?",
      Number
    ),
    SyntaxRule.groups("(url)(\\()([^)\"']*)(\\)?)", Function, Punctuation, String, Punctuation),
    SyntaxRule.groups(s"(${name})(\\()", Function, Punctuation),
    SyntaxRule("--[A-Za-z0-9_-]+", Variable),
    SyntaxRule.classify(name)(word),
    SyntaxRule("[-+*/=]", Operator),
    SyntaxRule("[(),;:]", Punctuation)
  )

  // A declaration's name and colon, as in `color:` or `--accent:`
  private val declarations: Seq[SyntaxRule] = Seq(
    SyntaxRule.groups("(--[A-Za-z0-9_-]+)(\\s*)(:)", Variable, Text, Punctuation),
    SyntaxRule.groups(s"(${name})(\\s*)(:)", Property, Text, Punctuation)
  )

  // The selector of a nested rule, up to its `{` on the same line. A declaration ends before one.
  private val nestedRule =
    SyntaxRule(s"[A-Za-z.#:>+~*&\\[](?:[^{};\"'\\[/]|\\[[^\\]]*\\])${Loops.any}\\{", Text)
      .push("nested")
      .ahead

  private def mediaPrelude(state: String, body: String): SyntaxState = SyntaxState(
    state,
    common ++
      Seq(SyntaxRule("\\{", Punctuation).switchTo(body), SyntaxRule(";", Punctuation).pop) ++
      values(w =>
        if mediaWords(w) then
          Keyword
        else
          Identifier
      )
  )

  val language: Language = Language(
    "css",
    RuleTokenizer(
      SyntaxState("root", selectors),
      SyntaxState("rules", Seq(SyntaxRule("\\}", Punctuation).pop) ++ selectors),
      // A block holds declarations, and nested rules such as `&:hover { ... }`
      SyntaxState(
        "block",
        common ++ atRules("blockat") ++
          Seq(
            SyntaxRule("\\{", Punctuation).push("block"),
            SyntaxRule("\\}", Punctuation).pop,
            nestedRule,
            SyntaxRule("&", Operator)
          ) ++ declarations ++ values(_ => Identifier)
      ),
      SyntaxState("nested", Seq(SyntaxRule("\\{", Punctuation).switchTo("block")) ++ selectors),
      // The prelude of `@media (...)`, then its rules, or its declarations inside a block
      mediaPrelude("atrules", "rules"),
      mediaPrelude("blockat", "block"),
      // The prelude of `@font-face` or `@import url(...);`
      SyntaxState(
        "atdecls",
        common ++
          Seq(SyntaxRule("\\{", Punctuation).switchTo("block"), SyntaxRule(";", Punctuation).pop) ++
          values(_ => Identifier)
      ),
      SyntaxState(
        "comment",
        Seq(SyntaxRule("\\*/", Comment).pop, SyntaxRule("[^*]+", Comment)),
        Comment
      )
    ),
    closingPairs = Language.defaultClosingPairs('"', '\''),
    blockComment = Some(BlockComment("/*", "*/"))
  )

end CssSyntax
