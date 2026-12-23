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
package wvlet.uni.util

private[uni] object ExceptionUtil:

  /**
    * Add the other errors to `first` as suppressed ones, and return it. The same exception may come
    * twice or be reported again, but `addSuppressed` rejects the exception itself and keeps
    * duplicates. Call this outside operator locks, since it locks the exception.
    */
  def combineErrors(first: Throwable, others: Seq[Throwable]): Throwable =
    others.foreach { e =>
      if (e ne first) && !first.getSuppressed.exists(_ eq e) then
        first.addSuppressed(e)
    }
    first

end ExceptionUtil
