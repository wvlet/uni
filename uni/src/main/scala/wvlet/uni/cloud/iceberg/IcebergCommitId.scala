package wvlet.uni.cloud.iceberg

import wvlet.uni.util.Sha256

import java.nio.charset.StandardCharsets

/**
  * Names one commit of files to an Iceberg table, so that several processes can send it and the
  * table takes it once; see [[IcebergFileCommit.newCommitId]]. It has only strings and a number, so
  * it can be stored before the commit is sent, for a process that goes on after a crash
  *
  * @param key
  *   the property of the snapshot's summary that holds `value`
  * @param value
  *   unique among the commits to the table
  * @param tableUuid
  *   the table that the commit is for: another table of the same name refuses it. None for a table
  *   that the commit creates
  * @param sinceSequence
  *   the table's last sequence number at some time before the commit was first sent, 0 for a table
  *   that it creates. When a snapshot made after it has expired, no process can tell anymore
  *   whether the commit landed
  */
case class IcebergCommitId(
    key: String,
    value: String,
    tableUuid: Option[String] = None,
    sinceSequence: Long = 0L
):
  require(key.nonEmpty && value.nonEmpty, "The key and value of a commit ID can't be empty")
  require(!IcebergCommitId.isReserved(key), s"${key} is a field of Iceberg's own snapshot summary")

  def withTableUuid(uuid: String): IcebergCommitId = copy(tableUuid = Some(uuid))
  def noTableUuid(): IcebergCommitId               = copy(tableUuid = None)

  def withSinceSequence(sequence: Long): IcebergCommitId = copy(sinceSequence = sequence)

  /**
    * The ID of the commit's snapshot, the same in every process: a catalog may drop summary
    * properties that it doesn't know, but none changes this
    */
  private[iceberg] val snapshotId: Long =
    val hash = Sha256.digest(s"${key}=${value}".getBytes(StandardCharsets.UTF_8))
    hash.take(8).foldLeft(0L)((n, b) => (n << 8) | (b & 0xff)) & Long.MaxValue

end IcebergCommitId

private object IcebergCommitId:
  private val ReservedPrefixes = Seq("added-", "deleted-", "removed-", "total-")

  private def isReserved(key: String): Boolean =
    key == "operation" || key == "changed-partition-count" ||
      ReservedPrefixes.exists(key.startsWith)
