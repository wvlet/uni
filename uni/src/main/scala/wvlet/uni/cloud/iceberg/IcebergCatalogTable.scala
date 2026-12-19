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
import wvlet.uni.json.JSON.JSONObject

/**
  * An Iceberg table whose metadata a catalog owns: the writer loads the current metadata from it
  * and commits new metadata through it, instead of reading and creating `metadata/vN.metadata.json`
  */
private[cloud] trait IcebergCatalogTable:
  /** The table's name, for messages */
  def name: String

  /** The current metadata location and metadata, or none when the catalog has no such table */
  def load(): Option[(String, JSONObject)]

  /** Commits `metadata` over `base` (none for a staged create) */
  def commit(base: Option[JSONObject], metadata: JSONObject): IcebergCatalogTable.Outcome

private[cloud] object IcebergCatalogTable:
  enum Outcome:
    /** The catalog committed the change; the new metadata is at `metadataLocation` */
    case Committed(metadataLocation: String)

    /** A requirement failed: another writer committed first (409) */
    case Conflict

    /** The catalog didn't say whether the commit landed (500, 502, 504, or a lost response) */
    case Unknown(error: CommitStateUnknown)

  /**
    * The commit may or may not have landed. Its files are kept, because deleting them could break a
    * committed snapshot; a later check of the table tells which.
    */
  final class CommitStateUnknown(message: String, cause: Throwable = null)
      extends ParquetException(message, cause)

end IcebergCatalogTable
