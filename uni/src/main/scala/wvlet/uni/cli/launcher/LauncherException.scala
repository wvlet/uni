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
package wvlet.uni.cli.launcher

/**
  * The command line names a command that doesn't exist
  *
  * @param commandPath
  *   The names that lead to the group without this command, e.g., Seq("server", "job")
  * @param name
  *   The unknown name
  */
class UnknownCommandException(message: String, val commandPath: Seq[String], val name: String)
    extends IllegalArgumentException(message)

/**
  * The command line has an option or argument that its command doesn't take. Thrown only with
  * `withRejectUnknownArgs(true)`
  *
  * @param commandPath
  *   The names that lead to the command, e.g., Seq("server", "job", "list")
  * @param argument
  *   The unexpected argument, or the name of the unknown option without its value
  */
class UnknownArgumentException(message: String, val commandPath: Seq[String], val argument: String)
    extends IllegalArgumentException(message)
