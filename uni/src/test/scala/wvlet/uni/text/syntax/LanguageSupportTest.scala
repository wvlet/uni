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

class LanguageSupportTest extends UniTest:

  test("completion kinds follow LSP numbers") {
    CompletionKind.fromLsp(3) shouldBe CompletionKind.Function
    CompletionKind.fromLsp(14) shouldBe CompletionKind.Keyword
    CompletionKind.fromLsp(22) shouldBe CompletionKind.Struct
    CompletionKind.fromLsp(999) shouldBe CompletionKind.Text
    CompletionKind.values.map(_.lsp).toSeq shouldBe (1 to 25)
    CompletionKind.TypeParameter.cssName shouldBe "type-parameter"
    CompletionKind.Method.tag shouldBe "fn"
    CompletionKind.Field.tag shouldBe "fi"
  }

  test("a snippet's $0 marks the cursor, and $$ is a literal dollar") {
    CompletionItem.expandSnippet("count($0)") shouldBe ("count()", 6)
    CompletionItem.expandSnippet("name") shouldBe ("name", 4)
    CompletionItem.expandSnippet("$$x$0") shouldBe ("$x", 2)
  }

  test("filtering keeps the given order and matches label prefixes, ignoring case") {
    val items = Seq("count", "Customers", "cast", "account").map(CompletionItem(_))
    CompletionItem.filter(items, "cu").map(_.label) shouldBe Seq("Customers")
    CompletionItem.filter(items, "C").map(_.label) shouldBe Seq("count", "Customers", "cast")
    CompletionItem.filter(items, "") shouldBe items
  }

  test("a language carries its support, and the default answers nothing") {
    val support =
      new LanguageSupport:
        override def triggerCharacters = Set('.')
    val l = Language.sql.withSupport(support)
    l.support.triggerCharacters shouldBe Set('.')
    l.noSupport().support shouldBe LanguageSupport.empty
    LanguageSupport.empty.triggerCharacters shouldBe Set.empty[Char]
  }

end LanguageSupportTest
