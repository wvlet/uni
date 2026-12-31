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
package wvlet.uni.cloud.iceberg

import wvlet.uni.cloud.parquet.ParquetException
import wvlet.uni.json.JSON.*
import wvlet.uni.util.CollisionSafeMap

/**
  * Turns a table's new metadata, as Uni's Iceberg writer builds it, into the requirements and
  * updates of a REST catalog commit (`CommitTableRequest`), as iceberg-java derives them
  */
private[iceberg] object IcebergRestCommit:

  /** The requirements and updates of one table commit */
  case class Change(requirements: IndexedSeq[JSONObject], updates: IndexedSeq[JSONObject]):
    def isEmpty: Boolean = updates.isEmpty

    def toJSON(identifier: Option[JSONObject] = None): JSONObject = JSONObject(
      identifier.map("identifier" -> _).toSeq ++
        Seq("requirements" -> JSONArray(requirements), "updates" -> JSONArray(updates))
    )

  /**
    * Keys the catalog maintains from the updates: the writer sets them in its metadata, but a
    * commit can't and needn't send them
    */
  private val Derived = Set(
    "last-updated-ms",
    "snapshot-log",
    "metadata-log",
    "last-sequence-number",
    "next-row-id",
    "last-column-id",
    "last-partition-id",
    "current-snapshot-id",
    "statistics",
    "partition-statistics",
    // Format version 1 copies of the current schema and spec
    "schema",
    "partition-spec"
  )

  /** Keys the change below covers */
  private val Covered = Set(
    "format-version",
    "table-uuid",
    "location",
    "schemas",
    "current-schema-id",
    "partition-specs",
    "default-spec-id",
    "sort-orders",
    "default-sort-order-id",
    "properties",
    "snapshots",
    "refs"
  )

  /** The change that creates a staged table with `metadata` (`assert-create`) */
  def create(metadata: JSONObject): Change =
    val m       = metadata
    val updates = IndexedSeq.newBuilder[JSONObject]
    str(m, "table-uuid").foreach(u => updates += update("assign-uuid", "uuid" -> JSONString(u)))
    num(m, "format-version").foreach(v =>
      updates += update("upgrade-format-version", "format-version" -> JSONLong(v))
    )
    val currentSchema = num(m, "current-schema-id")
    objects(m, "schemas")
      .filter(s => num(s, "schema-id") == currentSchema)
      .foreach(s => updates += addSchema(m, s))
    updates += update("set-current-schema", "schema-id" -> JSONLong(-1))
    val defaultSpec = num(m, "default-spec-id")
    objects(m, "partition-specs")
      .filter(s => num(s, "spec-id") == defaultSpec)
      .foreach(s => updates += update("add-spec", "spec" -> s))
    updates += update("set-default-spec", "spec-id" -> JSONLong(-1))
    val defaultOrder = num(m, "default-sort-order-id")
    objects(m, "sort-orders")
      .filter(o => num(o, "order-id") == defaultOrder)
      .foreach(o => updates += update("add-sort-order", "sort-order" -> o))
    updates += update("set-default-sort-order", "sort-order-id" -> JSONLong(-1))
    str(m, "location").foreach(l => updates += update("set-location", "location" -> JSONString(l)))
    val props = properties(m)
    if props.nonEmpty then
      updates += setProperties(props)
    objects(m, "snapshots").foreach(s => updates += update("add-snapshot", "snapshot" -> s))
    refs(m).foreach((name, r) => updates += setRef(name, r))
    Change(IndexedSeq(requirement("assert-create")), updates.result())

  end create

  /** The change from `base` to `next`, the same table's new metadata */
  def diff(base: JSONObject, next: JSONObject): Change =
    unsupported(base, next).foreach { key =>
      throw ParquetException(
        s"Can't commit a change of ${key} through an Iceberg REST catalog: the protocol has no update for it"
      )
    }
    val reqs    = IndexedSeq.newBuilder[JSONObject]
    val updates = IndexedSeq.newBuilder[JSONObject]
    val uuid    = str(base, "table-uuid")
    if uuid != str(next, "table-uuid") then
      throw ParquetException("Can't change the UUID of a table in its catalog")
    uuid.foreach(u => reqs += requirement("assert-table-uuid", "uuid" -> JSONString(u)))

    if num(base, "format-version") != num(next, "format-version") then
      num(next, "format-version").foreach(v =>
        updates += update("upgrade-format-version", "format-version" -> JSONLong(v))
      )

    // Schemas
    val schemaIds = objects(base, "schemas").flatMap(num(_, "schema-id")).toSet
    val added     = objects(next, "schemas").filterNot(s =>
      num(s, "schema-id").exists(schemaIds.contains)
    )
    if added.nonEmpty then
      reqs +=
        requirement(
          "assert-last-assigned-field-id",
          "last-assigned-field-id" -> JSONLong(num(base, "last-column-id").getOrElse(0L))
        )
      added.foreach(s => updates += addSchema(next, s))
    if num(base, "current-schema-id") != num(next, "current-schema-id") then
      reqs +=
        requirement(
          "assert-current-schema-id",
          "current-schema-id" -> JSONLong(num(base, "current-schema-id").getOrElse(0L))
        )
      updates +=
        update(
          "set-current-schema",
          "schema-id" -> lastAddedOr(next, "current-schema-id", added, "schema-id")
        )

    // Partition specs
    val specIds    = objects(base, "partition-specs").flatMap(num(_, "spec-id")).toSet
    val addedSpecs = objects(next, "partition-specs").filterNot(s =>
      num(s, "spec-id").exists(specIds.contains)
    )
    if addedSpecs.nonEmpty then
      reqs +=
        requirement(
          "assert-last-assigned-partition-id",
          "last-assigned-partition-id" -> JSONLong(num(base, "last-partition-id").getOrElse(999L))
        )
      addedSpecs.foreach(s => updates += update("add-spec", "spec" -> s))
    if num(base, "default-spec-id") != num(next, "default-spec-id") then
      reqs +=
        requirement(
          "assert-default-spec-id",
          "default-spec-id" -> JSONLong(num(base, "default-spec-id").getOrElse(0L))
        )
      updates +=
        update(
          "set-default-spec",
          "spec-id" -> lastAddedOr(next, "default-spec-id", addedSpecs, "spec-id")
        )

    // Sort orders
    val orderIds    = objects(base, "sort-orders").flatMap(num(_, "order-id")).toSet
    val addedOrders = objects(next, "sort-orders").filterNot(o =>
      num(o, "order-id").exists(orderIds.contains)
    )
    addedOrders.foreach(o => updates += update("add-sort-order", "sort-order" -> o))
    if num(base, "default-sort-order-id") != num(next, "default-sort-order-id") then
      reqs +=
        requirement(
          "assert-default-sort-order-id",
          "default-sort-order-id" -> JSONLong(num(base, "default-sort-order-id").getOrElse(0L))
        )
      updates +=
        update(
          "set-default-sort-order",
          "sort-order-id" -> lastAddedOr(next, "default-sort-order-id", addedOrders, "order-id")
        )

    if str(base, "location") != str(next, "location") then
      str(next, "location").foreach(l =>
        updates += update("set-location", "location" -> JSONString(l))
      )

    // Properties
    val oldProps = properties(base)
    val newProps = properties(next)
    val set      = newProps.filter((k, v) => !oldProps.get(k).contains(v))
    if set.nonEmpty then
      updates += setProperties(set)
    val removed = oldProps.keys.filterNot(newProps.contains).toIndexedSeq.sorted
    if removed.nonEmpty then
      updates += update("remove-properties", "removals" -> JSONArray(removed.map(JSONString(_))))

    // Snapshots and refs
    val oldSnapshots   = objects(base, "snapshots").flatMap(num(_, "snapshot-id")).toSet
    val newSnapshots   = objects(next, "snapshots")
    val newIds         = newSnapshots.flatMap(num(_, "snapshot-id")).toSet
    val addedSnapshots = newSnapshots.filterNot(s =>
      num(s, "snapshot-id").exists(oldSnapshots.contains)
    )
    val removedIds = oldSnapshots.filterNot(newIds.contains).toIndexedSeq.sorted
    addedSnapshots.foreach(s => updates += update("add-snapshot", "snapshot" -> s))
    val oldRefs = refs(base)
    val newRefs = refs(next)
    val changed = newRefs.filter((name, r) => !oldRefs.get(name).contains(r))
    // A snapshot change is checked against the branch it builds on, even when an expiry leaves
    // the branch where it is
    val asserted =
      if addedSnapshots.nonEmpty || removedIds.nonEmpty then
        (changed.keySet + "main").toSeq.sorted
      else
        changed.keySet.toSeq.sorted
    asserted.foreach { name =>
      reqs +=
        requirement(
          "assert-ref-snapshot-id",
          "ref"         -> JSONString(name),
          "snapshot-id" ->
            oldRefs.get(name).flatMap(num(_, "snapshot-id")).map(JSONLong(_)).getOrElse(JSONNull())
        )
    }
    changed.toSeq.sortBy(_._1).foreach((name, r) => updates += setRef(name, r))
    oldRefs
      .keys
      .filterNot(newRefs.contains)
      .toSeq
      .sorted
      .foreach { name =>
        updates += update("remove-snapshot-ref", "ref-name" -> JSONString(name))
      }
    if removedIds.nonEmpty then
      updates +=
        update("remove-snapshots", "snapshot-ids" -> JSONArray(removedIds.map(JSONLong(_))))

    Change(reqs.result().distinct, updates.result())

  end diff

  /** Top-level keys that differ but that no update can carry */
  private def unsupported(base: JSONObject, next: JSONObject): Seq[String] =
    val keys = (base.v.map(_._1) ++ next.v.map(_._1)).distinct
    keys
      .filterNot(k => Derived.contains(k) || Covered.contains(k))
      .filter(k => base.get(k) != next.get(k))

  // `-1` stands for the schema, spec, or order this commit added, which the catalog may renumber
  private def lastAddedOr(
      m: JSONObject,
      key: String,
      added: Seq[JSONObject],
      idKey: String
  ): JSONValue =
    val id = num(m, key)
    if added.lastOption.flatMap(num(_, idKey)) == id then
      JSONLong(-1)
    else
      JSONLong(id.getOrElse(0L))

  private def addSchema(m: JSONObject, s: JSONObject): JSONObject = update(
    "add-schema",
    Seq("schema" -> s) ++ num(m, "last-column-id").map(n => "last-column-id" -> JSONLong(n))*
  )

  private def setProperties(ps: Map[String, String]): JSONObject = update(
    "set-properties",
    "updates" -> JSONObject(ps.toSeq.sortBy(_._1).map((k, v) => k -> JSONString(v)))
  )

  private def setRef(name: String, r: JSONObject): JSONObject = JSONObject(
    Seq("action" -> JSONString("set-snapshot-ref"), "ref-name" -> JSONString(name)) ++
      Seq("type" -> r.get("type").getOrElse(JSONString("branch"))) ++
      r.v.filterNot((k, _) => k == "type")
  )

  /** The table's branches and tags; a table without `refs` has `main` at its current snapshot */
  private def refs(m: JSONObject): Map[String, JSONObject] =
    m.get("refs") match
      case Some(JSONObject(rs)) =>
        CollisionSafeMap.from(
          rs.collect { case (k, o: JSONObject) =>
            k -> o
          }
        )
      case _ =>
        num(m, "current-snapshot-id")
          .filter(_ >= 0)
          .map(id =>
            "main" -> JSONObject(Seq("snapshot-id" -> JSONLong(id), "type" -> JSONString("branch")))
          )
          .toMap

  private def properties(m: JSONObject): Map[String, String] =
    m.get("properties") match
      case Some(o: JSONObject) =>
        IcebergRestStorage.stringMap(o)
      case _ =>
        Map.empty

  private def update(action: String, fields: (String, JSONValue)*): JSONObject = JSONObject(
    ("action" -> JSONString(action)) +: fields
  )

  private def requirement(tpe: String, fields: (String, JSONValue)*): JSONObject = JSONObject(
    ("type" -> JSONString(tpe)) +: fields
  )

  private def str(o: JSONObject, key: String): Option[String] = o
    .get(key)
    .collect { case JSONString(s) =>
      s
    }

  private def num(o: JSONObject, key: String): Option[Long] = o
    .get(key)
    .collect { case n: JSONNumber =>
      IcebergRestStorage.toLong(n)
    }

  private def objects(o: JSONObject, key: String): IndexedSeq[JSONObject] =
    o.get(key) match
      case Some(JSONArray(vs)) =>
        vs.collect { case x: JSONObject =>
          x
        }
      case _ =>
        IndexedSeq.empty

end IcebergRestCommit
