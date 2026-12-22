import sbt.*

/**
  * Writes a CSS file and the `--uni-*` variables it declares into a generated Scala object, so the
  * ui-gallery's tests can load the real styles (the browser cannot read the CSS from a jar) and
  * check that the Colors page shows every color variable uni-ui.css defines.
  */
object CssTokens:
  private val Decl = """--uni-([a-z0-9-]+)\s*:""".r

  /** The variable names declared in `css`, in order of first appearance, without `--uni-`. */
  def parse(css: String): Seq[String] = Decl.findAllMatchIn(css).map(_.group(1)).toSeq.distinct

  /**
    * `css` as a Scala expression. It joins several string literals, since the compiler rejects one
    * over 64 KB.
    */
  def literal(css: String): String =
    val q = "\"\"\""
    require(!css.contains(q), "the CSS must not contain triple quotes")
    css.grouped(16000).map(part => s"${q}${part}${q}").mkString("Seq(", ",\n", ").mkString")

  /** Write `<pkg>/<name>.scala` under `outDir` from `cssFile`. */
  def generate(cssFile: File, outDir: File, pkg: String, name: String): Seq[File] =
    val css   = IO.read(cssFile)
    val names = parse(css)
    val out   = outDir / pkg.replace('.', '/') / s"${name}.scala"
    IO.write(
      out,
      s"""package ${pkg}
         |
         |/** ${cssFile
          .getName} and the `--uni-*` variables it declares, without the prefix (generated). */
         |object ${name}:
         |  val declared: Seq[String] = Seq(${names.map(n => s"\"${n}\"").mkString(", ")})
         |""".stripMargin + s"  val text: String = ${literal(css)}\n"
    )
    Seq(out)

end CssTokens
