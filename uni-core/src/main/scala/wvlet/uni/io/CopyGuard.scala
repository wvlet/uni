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
package wvlet.uni.io

/**
  * Stops a recursive copy, which follows links, before it runs without end. Real paths have no
  * links in them.
  */
private[io] class CopyGuard(source: IOPath, target: IOPath, realSource: String, realTarget: String):
  import CopyGuard.isWithin

  /** Fails when the copy would enter the folder it writes to, which grows as it copies */
  def checkTarget(realFolder: String): Unit =
    // A source below the target is fine: it can be copied into its parent
    val inSource = isWithin(realSource, realTarget) && isWithin(realFolder, realSource)
    if realFolder == realTarget || (isWithin(realFolder, realTarget) && !inSource) then
      throw IOOperationException(
        s"Can't copy ${source} to ${target}: the copy would include files of the target"
      )

  /**
    * Fails when a move, which deletes the source after the copy, would write into the source. The
    * target gets there through a link, or because the source is a folder of the target.
    */
  def checkMoveTarget(folder: String, realFolder: String): Unit =
    if isWithin(realFolder, realSource) then
      throw IOOperationException(
        s"Can't move ${source} to ${target}: ${folder} leads to a folder of the source"
      )

  def linkCycle(folder: String): IOOperationException = IOOperationException(
    s"Can't copy ${folder}: it links to a folder that contains it"
  )

  /** Checks a folder to copy, given the real paths of the folders the copy is in */
  def checkFolder(folder: String, realFolder: String, entered: List[String]): Unit =
    checkTarget(realFolder)
    if entered.contains(realFolder) then
      throw linkCycle(folder)

end CopyGuard

private[uni] object CopyGuard:
  /** Whether a real path is a folder or below it */
  def isWithin(path: String, folder: String): Boolean =
    path.startsWith(folder) &&
      (path.length == folder.length || isSeparator(folder.last) || isSeparator(path(folder.length)))

  private def isSeparator(c: Char): Boolean = c == '/' || c == '\\'

end CopyGuard
