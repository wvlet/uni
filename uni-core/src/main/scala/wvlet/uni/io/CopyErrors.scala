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

/** Failures of a recursive copy, which follows links, that would otherwise never end */
private[io] object CopyErrors:

  def linkCycle(folder: String): IOOperationException = IOOperationException(
    s"Can't copy ${folder}: it links to a folder that contains it"
  )

  def targetInside(source: String, target: String): IOOperationException = IOOperationException(
    s"Can't copy ${source} to ${target}: the target is the source or a folder in it"
  )

  /**
    * Checks a folder that a copy is about to enter, by its real path: it may be neither a folder
    * the copy is already in nor the target
    */
  def checkEntering(
      folder: String,
      realFolder: String,
      entered: List[String],
      source: String,
      target: String,
      realTarget: String
  ): Unit =
    if realFolder == realTarget then
      throw targetInside(source, target)
    if entered.contains(realFolder) then
      throw linkCycle(folder)

end CopyErrors
