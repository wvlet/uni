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
package wvlet.uni.text.csv

import wvlet.uni.io.FileSystem
import wvlet.uni.json.JSON.JSONValue
import wvlet.uni.test.UniTest
import wvlet.uni.text.parser.TextParseException
import wvlet.uni.weaver.Weaver
import wvlet.uni.weaver.codec.JSONValueWeaver

import java.nio.charset.StandardCharsets

case class CSVPerson(name: String, age: Int, email: Option[String] = None) derives Weaver
case class CSVFlags(id: Long, active: Boolean = true, score: Double = 0.0) derives Weaver
case class CSVNested(id: Int, tags: Seq[String]) derives Weaver
case class CSVNote(name: String, note: Option[String]) derives Weaver
case class CSVRow(a: String, b: Option[String]) derives Weaver
case class CSVSingle(x: Option[String]) derives Weaver

class CSVTest extends UniTest:

  test("parse RFC 4180 fields") {
    CSV.parse("a,b,c\n1,\"x, y\",\"say \"\"hi\"\"\"\n") shouldBe
      Seq(IndexedSeq("a", "b", "c"), IndexedSeq("1", "x, y", "say \"hi\""))
  }

  test("keep line breaks inside quoted fields") {
    CSV.parse("a,b\n\"line1\nline2\",\"x\r\ny\"\n") shouldBe
      Seq(IndexedSeq("a", "b"), IndexedSeq("line1\nline2", "x\r\ny"))
  }

  test("accept CRLF, a lone CR, a BOM, and no final line break") {
    CSV.parse("﻿a,b\r\n1,2\r3,4") shouldBe
      Seq(IndexedSeq("a", "b"), IndexedSeq("1", "2"), IndexedSeq("3", "4"))
  }

  test("keep a BOM that starts the first field") {
    val records = Seq(IndexedSeq("\uFEFFa", "b"), IndexedSeq("\uFEFF1", "2"))
    for format <- Seq(CSV, TSV, TSV.quoted, CSV.noQuote()) do
      format.parse(format.writeRecords(records)) shouldBe records
      format.parse(format.writeRecords(Seq(Seq("\uFEFF")))) shouldBe Seq(IndexedSeq("\uFEFF"))
    // Only the start of the text needs the extra one
    TSV.writeRecords(records) shouldBe "\uFEFF\uFEFFa\tb\n\uFEFF1\t2\n"

    val people = Seq(CSVPerson("\uFEFFAlice", 30))
    CSV.noHeader().read[CSVPerson](CSV.noHeader().write(people)) shouldBe people
  }

  test("skip blank lines but keep empty fields") {
    CSV.parse("a,b\n\n1,\n\r\n,2\n") shouldBe
      Seq(IndexedSeq("a", "b"), IndexedSeq("1", ""), IndexedSeq("", "2"))
    CSV.parse("") shouldBe Seq.empty
  }

  test("keep spaces around fields") {
    CSV.parse(" a , b \n") shouldBe Seq(IndexedSeq(" a ", " b "))
  }

  test("decode rows into case classes by header name") {
    CSV.read[CSVPerson]("age,name,email\n30,Alice,a@example.com\n25,Bob,\n") shouldBe
      Seq(CSVPerson("Alice", 30, Some("a@example.com")), CSVPerson("Bob", 25))
  }

  test("treat an unquoted empty field as missing and a quoted one as an empty string") {
    CSV.read[CSVPerson]("name,age,email\nA,1,\"\"\nB,2,\n") shouldBe
      Seq(CSVPerson("A", 1, Some("")), CSVPerson("B", 2, None))
    CSV.read[CSVFlags]("id,active,score\n1,,\n2,false,1.5\n") shouldBe
      Seq(CSVFlags(1), CSVFlags(2, false, 1.5))
  }

  test("report a missing required value with its line") {
    val e = intercept[TextParseException] {
      CSV.read[CSVPerson]("name,age\nA,1\nB,\n")
    }
    e.getMessage shouldContain "line 3"
    e.getMessage shouldContain "age"
  }

  test("use a custom null string or none") {
    CSV.withNullString("NA").read[CSVPerson]("name,age,email\nA,1,NA\nB,2,\"NA\"\n") shouldBe
      Seq(CSVPerson("A", 1), CSVPerson("B", 2, Some("NA")))
    CSV.noNullString().read[CSVPerson]("name,age,email\nA,1,\n") shouldBe
      Seq(CSVPerson("A", 1, Some("")))
  }

  test("map columns by position without a header") {
    CSV.noHeader().read[CSVPerson]("Alice,30,\nBob,25,b@example.com\n") shouldBe
      Seq(CSVPerson("Alice", 30), CSVPerson("Bob", 25, Some("b@example.com")))
    CSV.noHeader().withColumns("age", "name").read[CSVPerson]("30,Alice\n") shouldBe
      Seq(CSVPerson("Alice", 30))
  }

  test("read rows as JSON objects") {
    CSV.read[JSONValue]("a,b\n1,\n")(using JSONValueWeaver).map(_.toJSON) shouldBe
      Seq("""{"a":"1"}""")
  }

  test("reject malformed input with the line and column") {
    val unclosed = intercept[TextParseException] {
      CSV.parse("a,b\n1,\"open\n2,3\n")
    }
    unclosed.getMessage shouldContain
      "Unclosed quote. Use withLenient to read it as text (line 2, column 3)"

    val stray = intercept[TextParseException] {
      CSV.parse("a,b\n1,x\"y\n")
    }
    stray.getMessage shouldContain "line 2, column 4"

    val after = intercept[TextParseException] {
      CSV.parse("a,b\n\"x\"y,1\n")
    }
    after.getMessage shouldContain "Use withLenient to read the field as text (line 2, column 4)"
  }

  test("name withLenient in quote errors") {
    val e = intercept[TextParseException] {
      CSV.parse("a\n1\"2\n")
    }
    e.getMessage shouldContain "withLenient"
  }

  test("keep a quote inside an unquoted field in lenient mode") {
    CSV.withLenient().parse("a,b\n1\"2\"3,x\n\"q\",y\n") shouldBe
      Seq(IndexedSeq("a", "b"), IndexedSeq("1\"2\"3", "x"), IndexedSeq("q", "y"))
  }

  test("read a quoted field with text after its closing quote as unquoted text") {
    val lenient = CSV.withLenient()
    lenient.parse("\"x\"y,1\n") shouldBe Seq(IndexedSeq("\"x\"y", "1"))
    lenient.parse("\"a\"\"b\"c,1\n") shouldBe Seq(IndexedSeq("\"a\"\"b\"c", "1"))
    lenient.parse("\"a,b\"c,1\n") shouldBe Seq(IndexedSeq("\"a", "b\"c", "1"))
    lenient.parse("\"\"x\n") shouldBe Seq(IndexedSeq("\"\"x"))
  }

  test("read an unclosed quote as text and keep reading the next rows") {
    val lenient = CSV.withLenient()
    lenient.parse("\"open,1\n2,3\n") shouldBe Seq(IndexedSeq("\"open", "1"), IndexedSeq("2", "3"))
    lenient.parse("\"open,1\n\"b\",2\n") shouldBe
      Seq(IndexedSeq("\"open", "1"), IndexedSeq("b", "2"))
    lenient.parse("a,\"") shouldBe Seq(IndexedSeq("a", "\""))
    lenient.read[CSVRow]("a,b\n\"x,\"\"y\n") shouldBe Seq(CSVRow("\"x", Some("\"\"y")))
  }

  test("report the right line after a field is read again") {
    val e = intercept[TextParseException] {
      CSV.withLenient().parse("a\n\"x\ny\"z\n1,2\n")
    }
    // The re-read splits line 2 at its line break, so `y"z` is line 3 and the long row is line 4
    e.getMessage shouldContain "(line 4, column 1)"
    CSV.withLenient().withRaggedRows().parse("a,b\n\"x\ny\"z,1\n1,2,3\n") shouldBe
      Seq(
        IndexedSeq("a", "b"),
        IndexedSeq("\"x"),
        IndexedSeq("y\"z", "1"),
        IndexedSeq("1", "2", "3")
      )
  }

  test("read lenient fields that span chunks") {
    val text     = "a,b\n\"x\"\"y\"z,1\n\"open,2\n\"q\"\r\n3,\"u\n"
    val lenient  = CSV.withLenient().withRaggedRows()
    val expected = lenient.parse(text)
    expected shouldBe
      Seq(
        IndexedSeq("a", "b"),
        IndexedSeq("\"x\"\"y\"z", "1"),
        IndexedSeq("\"open", "2"),
        IndexedSeq("q"),
        IndexedSeq("3", "\"u")
      )
    (1 until text.length).foreach { i =>
      lenient.recordReader(text.grouped(i)).toSeq shouldBe expected
      lenient.recordReader(Iterator(text.substring(0, i), "", text.substring(i))).toSeq shouldBe
        expected
    }
  }

  test("keep a backslash at the end of TSV input in lenient mode") {
    TSV.withLenient().parse("a\tb\\") shouldBe Seq(IndexedSeq("a", "b\\"))
  }

  test("read well-formed input the same in lenient mode") {
    val text = "name,age,email\n\"Al\"\"ice\",30,\"a\r\nb\"\r\nBob,25,\n"
    CSV.withLenient().parse(text) shouldBe CSV.parse(text)
    CSV.withLenient().read[CSVPerson](text) shouldBe CSV.read[CSVPerson](text)
    CSV.withLenient().noLenient().lenient shouldBe false
  }

  test("reject rows of a different length unless ragged rows are allowed") {
    val e = intercept[TextParseException] {
      CSV.parse("a,b\n1,2,3\n")
    }
    e.getMessage shouldContain "Expected 2 fields, but found 3"
    e.getMessage shouldContain "(line 2, column 1)"
    CSV.withRaggedRows().read[CSVPerson]("name,age,email\nA,1\nB,2,b,extra\n") shouldBe
      Seq(CSVPerson("A", 1), CSVPerson("B", 2, Some("b")))
  }

  test("reject empty or duplicate header names") {
    val dup = intercept[TextParseException] {
      CSV.read[CSVPerson]("name,name\nA,B\n")
    }
    dup.getMessage shouldContain "duplicate column name 'name' (line 1)"
    val empty = intercept[TextParseException] {
      CSV.read[CSVPerson]("name,,age\nA,x,1\n")
    }
    empty.getMessage shouldContain "empty name for column 2"
  }

  test("use other delimiters and quotes") {
    CSV.withDelimiter(';').withQuote('\'').parse("a;'b;c'\n") shouldBe Seq(IndexedSeq("a", "b;c"))
    CSV.noQuote().parse("a,\"b\n") shouldBe Seq(IndexedSeq("a", "\"b"))
  }

  test("read TSV with backslash escapes and \\N") {
    TSV.parse("name\tnote\nA\tx\\ty\\nz\\\\\nB\t\\N\n") shouldBe
      Seq(IndexedSeq("name", "note"), IndexedSeq("A", "x\ty\nz\\"), IndexedSeq("B", ""))
    TSV.read[CSVNote]("name\tnote\nA\t\nB\t\\N\nC\t\\\\N\n") shouldBe
      Seq(CSVNote("A", Some("")), CSVNote("B", None), CSVNote("C", Some("\\N")))
  }

  test("read quoted TSV") {
    TSV.quoted.parse("a\tb\n\"x\ty\"\t2\n") shouldBe
      Seq(IndexedSeq("a", "b"), IndexedSeq("x\ty", "2"))
  }

  test("reject a backslash at the end of TSV input") {
    val e = intercept[TextParseException] {
      TSV.parse("a\\")
    }
    e.getMessage shouldContain "backslash at the end"
  }

  test("write records with minimal quoting") {
    CSV.writeRecords(Seq(Seq("a", "b c", "x,y", "say \"hi\"", "line\nbreak", " pad", ""))) shouldBe
      "a,b c,\"x,y\",\"say \"\"hi\"\"\",\"line\nbreak\",\" pad\",\n"
  }

  test("write case classes with a header and read them back") {
    val people = Seq(
      CSVPerson("Alice", 30, Some("a,b")),
      CSVPerson("Bob", 25),
      CSVPerson("", 1, Some(""))
    )
    val text = CSV.write(people)
    text shouldBe "name,age,email\nAlice,30,\"a,b\"\nBob,25,\n\"\",1,\"\"\n"
    CSV.read[CSVPerson](text) shouldBe people
    CSV.noHeader().write(people.take(1)) shouldBe "Alice,30,\"a,b\"\n"
  }

  test("write nested values as JSON") {
    CSV.write(Seq(CSVNested(1, Seq("a", "b")))) shouldBe "id,tags\n1,\"[\"\"a\"\",\"\"b\"\"]\"\n"
  }

  test("write TSV with backslash escapes and read it back") {
    val rows = Seq(CSVRow("x\ty", Some("1\\2\nz")), CSVRow("\\N", None))
    val text = TSV.write(rows)
    text shouldBe "a\tb\nx\\ty\t1\\\\2\\nz\n\\\\N\t\\N\n"
    TSV.read[CSVRow](text) shouldBe rows
  }

  test("escape formulas when asked, but not numbers") {
    val f = CSV.withFormulaEscape()
    f.writeRecords(Seq(Seq("=SUM(A1)", "+1", "-5", "@x", "-", "1e3", "ok"))) shouldBe
      "'=SUM(A1),+1,-5,'@x,'-,1e3,ok\n"
    CSV.writeRecords(Seq(Seq("=SUM(A1)"))) shouldBe "=SUM(A1)\n"
  }

  test("refuse to write a field that plain mode can't hold") {
    intercept[IllegalArgumentException] {
      CSV.noQuote().writeRecords(Seq(Seq("a,b")))
    }
  }

  test("keep empty values in a one-column file") {
    val values = Seq(CSVSingle(Some("a")), CSVSingle(None), CSVSingle(Some("")))
    val text   = CSV.write(values)
    text shouldBe "x\na\n\n\"\"\n"
    CSV.read[CSVSingle](text) shouldBe values
    TSV.read[CSVSingle](TSV.write(values)) shouldBe values
    TSV.parse(TSV.writeRecords(Seq(Seq("a"), Seq("")))) shouldBe
      Seq(IndexedSeq("a"), IndexedSeq(""))
  }

  test("refuse to write a value that would read back as missing") {
    intercept[IllegalArgumentException] {
      TSV.withNullString("NULL").write(Seq(CSVSingle(Some("NULL"))))
    }
    intercept[IllegalArgumentException] {
      CSV.noQuote().write(Seq(CSVSingle(Some(""))))
    }
    CSV.noQuote().write(Seq(CSVSingle(None))) shouldBe "x\n\n"
  }

  test("write a header for no values and ignore replaced header names") {
    CSV.write(Seq.empty[CSVPerson]) shouldBe "name,age,email\n"
    CSV.withColumns("name", "age").read[CSVPerson]("x,\nA,1\n") shouldBe Seq(CSVPerson("A", 1))
  }

  test("parse fields and quotes that span chunks") {
    val text     = "name,age,email\n\"Al\"\"ice\",30,\"a\r\nb\"\r\nBob,25,\n"
    val expected = CSV.read[CSVPerson](text)
    // Every split point, including inside "" and \r\n
    (1 until text.length).foreach { i =>
      val r = CSV.reader[CSVPerson](Iterator(text.substring(0, i), "", text.substring(i)))
      r.toSeq shouldBe expected
    }
    (1 until text.length).foreach { i =>
      CSV.recordReader(text.grouped(i)).toSeq shouldBe CSV.parse(text)
    }
  }

  test("read every kind of field, and report errors, the same at any chunk boundary") {
    val lenient = CSV.withLenient().withRaggedRows()
    val cases   = Seq(
      CSV           -> "ab,\"cd\",\"e\"\"f\",\"g\nh\"\r\n,\"\",x,yz\r1,2,3,4",
      CSV.noQuote() -> "ab,\"cd\n,e\r\nfg,hi",
      TSV           -> "ab\tc\\td\\\\\n\\N\tef\r\ngh\t\n",
      TSV.quoted    -> "ab\t\"c\td\"\n\t\"\"\n",
      lenient       -> "a\"b,\"cd\"e,\"f\ng,\"h",
      CSV           -> "ab,cd\nef,g\"h\n",
      CSV           -> "ab,cd\n\"e\nf\"g,h\n",
      CSV           -> "ab,cd\nef,\"gh\n",
      CSV           -> "ab,cd\nef,gh,ij\n",
      TSV           -> "ab\tcd\nef\tgh\\"
    )
    def read(format: CSVFormat, chunks: Iterator[String]): Either[String, Seq[IndexedSeq[String]]] =
      try
        Right(format.recordReader(chunks).toSeq)
      catch
        case e: TextParseException =>
          Left(e.getMessage)
    cases.foreach { (format, text) =>
      val expected = read(format, Iterator(text))
      (1 until text.length).foreach { i =>
        read(format, text.grouped(i)) shouldBe expected
        read(format, Iterator(text.substring(0, i), "", text.substring(i))) shouldBe expected
      }
    }
  }

  test("keep missing values apart from empty ones in rows of different lengths") {
    CSV
      .withRaggedRows()
      .read[JSONValue]("a,b,c\n,\"\",\n1\n,2,\"\"\n")(using JSONValueWeaver)
      .map(_.toJSON) shouldBe Seq("""{"b":""}""", """{"a":"1"}""", """{"b":"2","c":""}""")
  }

  test("decode UTF-8 characters split across byte chunks") {
    val text  = "name,age\n日本,1\n🎉é,2\n"
    val bytes = text.getBytes(StandardCharsets.UTF_8)
    (1 to 5).foreach { size =>
      val chunks = bytes.grouped(size)
      CSV.reader[CSVPerson](CSVReader.decodeUTF8(chunks)).toSeq shouldBe
        Seq(CSVPerson("日本", 1), CSVPerson("🎉é", 2))
    }
  }

  test("close the source at the end, on an error, and on close") {
    class Source(chunks: String*) extends Iterator[String] with AutoCloseable:
      private val it      = chunks.iterator
      var closed: Boolean = false
      def hasNext         = it.hasNext
      def next()          = it.next()
      def close(): Unit   = closed = true

    val done = Source("a,b\n", "1,2\n")
    CSV.recordReader(done).toSeq
    done.closed shouldBe true

    val broken = Source("a,b\n", "1,\"x\n")
    intercept[TextParseException] {
      CSV.recordReader(broken).toSeq
    }
    broken.closed shouldBe true

    val early = Source("a,b\n", "1,2\n")
    val r     = CSV.recordReader(early)
    r.next()
    r.close()
    early.closed shouldBe true
    r.hasNext shouldBe false
  }

  test("detect the delimiter") {
    def detect(sample: String): Char = CSV.withDetectedDelimiter(sample).delimiter
    detect("a,b\n1,2\n") shouldBe ','
    detect("a;b\r\n1;2\r\n") shouldBe ';'
    detect("a\tb\n1\t2\n") shouldBe '\t'
    detect("a|b\n1|2\n") shouldBe '|'
    // Decimal commas, with and without a header
    detect("name;price\nTea;1,50\n") shouldBe ';'
    detect("1,5;2,5\n3,1;4,2\n") shouldBe ';'
    // Other delimiters inside values
    detect("a,b\n\"x;y\",1\nz,\"1|2\"\n") shouldBe ','
    detect("\"a,b\";\"c,d\"\n\"1,2\";\"3,4\"\n") shouldBe ';'
    detect("id,tags\n1,a;b\n2,c;d;e\n") shouldBe ','
    // A line break inside a field, and a sample cut in the middle of a record
    detect("a;b\n\"x\ny, z\";1\n\"p") shouldBe ';'
    detect("a;b;c\n1;2;3\n4") shouldBe ';'
  }

  test("detect the delimiter by the number of records it splits") {
    // A `;` or a comma in the header, and quoted fields that end the parse with the wrong delimiter
    CSV
      .withDetectedDelimiter("Name,Price (USD; excl. tax)\n\"Smith, John\",10\n\"Doe, Jane\",20\n")
      .delimiter shouldBe ','
    CSV
      .withDetectedDelimiter("Name;Price, EUR\n\"Tea\";1,50\n\"Coffee\";2,75\n\"Total: 2 rows\"\n")
      .delimiter shouldBe ';'
    CSV
      .withLenient()
      .noHeader()
      .withDetectedDelimiter("5\" pipe;10\n6\" pipe;12\n")
      .delimiter shouldBe ';'
    CSV
      .noHeader()
      .withColumns("id", "tags", "qty")
      .withDetectedDelimiter("1,red;blue,5\n2,green;black,3\n")
      .delimiter shouldBe ','
  }

  test("keep the delimiter when the input doesn't show one") {
    CSV.withDetectedDelimiter("").delimiter shouldBe ','
    CSV.withDetectedDelimiter("name\nSmith, John\n").delimiter shouldBe ','
    TSV.withDetectedDelimiter("name\nAlice\n").delimiter shouldBe '\t'
    CSV.withDelimiter(':').withDetectedDelimiter("a:b\n1:2\n").delimiter shouldBe ':'
    CSV.withQuote('|').withDetectedDelimiter("a|b\n").quote shouldBe '|'
  }

  test("detect the delimiter of a file") {
    if FileSystem.isBrowser then
      skip("Browsers can't read files")
    val dir  = FileSystem.createTempDirectory("csv-detect")
    val file = dir / "data.csv"
    try
      FileSystem.writeString(file, "name;age\n" + "Alice;30\n" * 20000)
      val r = CSV.withDetectedDelimiter(file).readFileRecords(file)
      try r.toSeq.size shouldBe 20001
      finally r.close()
    finally
      FileSystem.deleteRecursively(dir)
  }

end CSVTest
