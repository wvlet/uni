package wvlet.uni.cloud.iceberg

import wvlet.uni.cloud.parquet.*
import wvlet.uni.cloud.parquet.format.Repetition
import wvlet.uni.io.FileSystem
import wvlet.uni.io.FileSystemInit
import wvlet.uni.io.IOPath
import wvlet.uni.json.JSON
import wvlet.uni.json.JSON.*
import wvlet.uni.test.UniTest
import wvlet.uni.weaver.Weaver

case class OrderAddress(city: String, zip: Option[Int]) derives Weaver
case class OrderItem(sku: String, qty: Int) derives Weaver
case class OrderPrice(amount: Float) derives Weaver

case class NestedOrder(
    id: Long,
    address: OrderAddress,
    items: Seq[OrderItem],
    prices: Map[String, OrderPrice],
    scores: Seq[Int]
) derives Weaver

case class OrderAddress2(town: String, country: Option[String]) derives Weaver
case class OrderItem2(sku: String, qty: Long, note: Option[String]) derives Weaver
case class OrderPrice2(amount: Double, currency: Option[String]) derives Weaver

case class NestedOrder2(
    id: Long,
    address: OrderAddress2,
    items: Seq[OrderItem2],
    prices: Map[String, OrderPrice2],
    scores: Seq[Long]
) derives Weaver

/** Schema changes to the fields of structs, lists, and maps of Iceberg tables */
class IcebergNestedSchemaTest extends UniTest with IcebergTableFixtures:
  import IcebergTableChange.*
  FileSystemInit.init()

  private val orders = Seq(
    NestedOrder(
      1,
      OrderAddress("Tokyo", Some(100)),
      Seq(OrderItem("a", 1), OrderItem("b", 2)),
      Map("usd" -> OrderPrice(1.5f)),
      Seq(1, 2)
    ),
    NestedOrder(2, OrderAddress("Kyoto", None), Nil, Map.empty, Nil)
  )

  private val iceberg = ParquetDatasetWriteOptions
    .default
    .withTableFormat(ParquetTableFormat.Iceberg)

  private val append = ParquetDatasetWriteOptions.default.withMode(ParquetWriteMode.Append)

  private def optional(name: String, tpe: ParquetType) = ParquetColumn(
    name,
    tpe,
    Repetition.OPTIONAL
  )

  private def table(): String =
    val root = newRoot()
    Parquet.writeDataset(root, orders, iceberg)
    root

  private def read[A: Weaver](root: String): Seq[A] =
    val ds = Parquet.dataset(root)
    try ds.readAs[A]().toSeq
    finally ds.close()

  test("add, rename, drop, and widen nested fields") {
    val root = table()
    Iceberg.alterTable(
      root,
      RenameColumn("address.city", "town"),
      DropColumn("address.zip"),
      AddColumn(optional("country", ParquetType.STRING), parent = Some("address")),
      WidenColumn("items.element.qty", ParquetType.INT64),
      // Without `element`, and to the structs of a list
      AddColumn(optional("note", ParquetType.STRING), parent = Some("items")),
      WidenColumn("prices.value.amount", ParquetType.DOUBLE),
      AddColumn(optional("currency", ParquetType.STRING), parent = Some("prices.value")),
      WidenColumn("scores.element", ParquetType.INT64)
    )
    val altered = Seq(
      NestedOrder2(
        1,
        OrderAddress2("Tokyo", None),
        Seq(OrderItem2("a", 1, None), OrderItem2("b", 2, None)),
        Map("usd" -> OrderPrice2(1.5, None)),
        Seq(1, 2)
      ),
      NestedOrder2(2, OrderAddress2("Kyoto", None), Nil, Map.empty, Nil)
    )
    read[NestedOrder2](root) shouldBe altered

    // Writes, updates, and compaction use the new schema
    val added = NestedOrder2(
      3,
      OrderAddress2("Osaka", Some("JP")),
      Seq(OrderItem2("c", 5000000000L, Some("big"))),
      Map("jpy" -> OrderPrice2(0.1, Some("JPY"))),
      Seq(5000000000L)
    )
    Parquet.writeDataset(root, Seq(added), append)
    read[NestedOrder2](root).sortBy(_.id) shouldBe altered :+ added
    Iceberg.updateRows[NestedOrder2](root, col("id") === 2L)(o =>
      o.copy(address = o.address.copy(country = Some("JP")))
    ) shouldBe 1L
    Iceberg.compactTable(root, IcebergCompactionOptions.default.withMinInputFiles(1))
    read[NestedOrder2](root).sortBy(_.id) shouldBe
      Seq(altered(0), altered(1).copy(address = OrderAddress2("Kyoto", Some("JP"))), added)
  }

  test("a nested field added back under a dropped name has no old values") {
    val root = table()
    Iceberg.alterTable(root, DropColumn("address.zip"))
    Iceberg.alterTable(
      root,
      AddColumn(optional("zip", ParquetType.INT32), parent = Some("address"))
    )
    read[NestedOrder](root) shouldBe orders.map(o => o.copy(address = o.address.copy(zip = None)))
    // Every ID of the schema is used once
    val ids =
      "\"(?:id|element-id|key-id|value-id)\":(\\d+)"
        .r
        .findAllMatchIn(currentSchema(root))
        .map(_.group(1))
        .toSeq
    ids.distinct shouldBe ids
  }

  private def currentSchema(root: String): String =
    val m = metadata(root, newestVersion(root))
    m.get("schemas") match
      case Some(JSONArray(vs)) =>
        vs.collectFirst {
            case o: JSONObject if o.get("schema-id") == m.get("current-schema-id") =>
              o.toJSON
          }
          .get
      case _ =>
        fail("no schemas")

  test("make nested fields, list elements, and map values optional") {
    val root = table()
    currentSchema(root) shouldContain "\"element-required\":true"
    Iceberg.alterTable(
      root,
      MakeOptional("address.city"),
      MakeOptional("scores.element"),
      MakeOptional("prices.value")
    )
    val schema = currentSchema(root)
    schema shouldContain "\"value-required\":false"
    schema shouldContain "\"element-required\":false"
    read[NestedOrder](root) shouldBe orders
  }

  test("refuse nested changes that Iceberg can't make") {
    val root                                        = table()
    def failure(change: IcebergTableChange): String =
      intercept[ParquetException](Iceberg.alterTable(root, change)).getMessage
    failure(DropColumn("address.street")) shouldContain "has no column address.street"
    failure(RenameColumn("address.city", "zip")) shouldContain "already has a column zip"
    failure(DropColumn("prices.value.amount")) shouldContain "the last field of its struct"
    failure(DropColumn("scores.element")) shouldContain "the element of a list"
    failure(RenameColumn("prices.value", "v")) shouldContain "the value of a map"
    failure(WidenColumn("prices.key", ParquetType.STRING)) shouldContain "map keys"
    failure(WidenColumn("address", ParquetType.INT64)) shouldContain "not a primitive column"
    failure(AddColumn(optional("address.city", ParquetType.INT32))) shouldContain
      "would have the name address.city"
    failure(AddColumn(optional("x", ParquetType.INT32), parent = Some("scores"))) shouldContain
      "is not a struct"
    failure(AddColumn(optional("city", ParquetType.INT32), parent = Some("address"))) shouldContain
      "already has a column city"
    failure(
      AddColumn(
        ParquetColumn("x", ParquetType.INT32, Repetition.REQUIRED),
        parent = Some("address")
      )
    ) shouldContain "required"
    newestVersion(root) shouldBe 1
  }

  test("refuse to drop a column that the sort order or the identifier fields use") {
    val root = table()
    val path = IOPath.parse(s"${root}/metadata/v1.metadata.json")
    val json = metadata(root, 1).toJSON
    def withMetadata(edit: String => String): Unit =
      val out = edit(json)
      out shouldNotBe json
      FileSystem.writeString(path, out)
    def failure(change: IcebergTableChange): String =
      intercept[ParquetException](Iceberg.alterTable(root, change)).getMessage
    val cityId = "\"id\":(\\d+),\"name\":\"city\"".r.findFirstMatchIn(json).get.group(1)
    withMetadata(
      _.replace("\"default-sort-order-id\":0", "\"default-sort-order-id\":1")
        .replace(
          "\"sort-orders\":[",
          s""""sort-orders":[{"order-id":1,"fields":[{"transform":"identity","source-id":${cityId},"direction":"asc","null-order":"nulls-first"}]},"""
        )
    )
    failure(DropColumn("address.city")) shouldContain "sort order uses it"
    failure(DropColumn("address")) shouldContain "sort order uses it"
    withMetadata(
      _.replace("\"identifier-field-ids\":[]", s""""identifier-field-ids":[${cityId}]""")
    )
    failure(DropColumn("address.city")) shouldContain "identifier field"
    failure(MakeOptional("address")) shouldContain "identifier field"
  }

  private def jsonFields(json: String): IndexedSeq[JSONObject] =
    JSON.parse(json) match
      case JSONArray(vs) =>
        vs.collect { case o: JSONObject =>
          o
        }
      case _ =>
        fail("not an array")

  test("a column whose name has dots matches before a nested one") {
    val fields = jsonFields(
      """[{"id":1,"name":"a","required":false,"type":{"type":"struct","fields":[
        |{"id":3,"name":"b","required":false,"type":"int"},{"id":4,"name":"c","required":false,"type":"int"}]}},
        |{"id":2,"name":"a.b","required":false,"type":"int"},
        |{"id":5,"name":"l","required":false,"type":{"type":"list","element-id":6,"element-required":false,
        |"element":{"type":"struct","fields":[{"id":7,"name":"element","required":false,"type":"int"}]}}},
        |{"id":8,"name":"m","required":false,"type":{"type":"map","key-id":9,"key":"string","value-id":10,"value-required":false,
        |"value":{"type":"struct","fields":[{"id":11,"name":"key","required":false,"type":"int"}]}}}]"""
        .stripMargin
    )
    def idAt(name: String): Option[String] = IcebergColumnPath
      .find(fields, name)
      .flatMap(p => IcebergColumnPath.get(fields, p).get("id"))
      .map(_.toJSON)
    idAt("a.b") shouldBe Some("2")
    idAt("a.c") shouldBe Some("4")
    idAt("l.element") shouldBe Some("6")
    idAt("l.element.element") shouldBe Some("7")
    idAt("m.value.key") shouldBe Some("11")
    intercept[ParquetException](idAt("m.key")).getMessage shouldContain "map keys"
    idAt("a.x") shouldBe None
    idAt("l.x") shouldBe None
  }

end IcebergNestedSchemaTest
